/*
 * F510S Head Unit (Android arm64) XG10 v1 Full-Screen MJPEG Streamer on TCP 10010
 *
 * Usage:
 *   host_stream_10010 --dir /data/local/tmp/mjpeg_frames [--port 10010] [--fps 25] [--seconds 15] [--watchdog-test]
 *   host_stream_10010 --stdin [--port 10010] [--want-ack]
 *
 * --dir mode:
 *   Preloads all *.jpg (sorted) from directory into RAM, waits for IC (192.168.2.100)
 *   to connect, sends START_SESSION, streams at target FPS while printing live FPS/MBps/heap,
 *   then sends STOP_SESSION (or waits 4s in --watchdog-test mode to verify 3s auto-restore).
 *
 * --stdin mode:
 *   Reads [uint32_le frame_len][jpeg_bytes] continuously from stdin and forwards as MSG_VIDEO_MJPEG.
 */

#include <arpa/inet.h>
#include <dirent.h>
#include <errno.h>
#include <netinet/in.h>
#include <netinet/tcp.h>
#include <signal.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/select.h>
#include <sys/socket.h>
#include <sys/time.h>
#include <unistd.h>

#define XG10_MAGIC          0x30314758U
#define XG10_VERSION        1U
#define MSG_HELLO_TELEMETRY 0x01U
#define MSG_START_SESSION   0x10U
#define MSG_STOP_SESSION    0x11U
#define MSG_PING            0x12U
#define MSG_SET_GATE        0x14U
#define MSG_VIDEO_MJPEG     0x21U
#define MSG_ACK             0x81U
#define SET_GATE_MAGIC      0x00CCFFEEU
#define FLAG_WANT_ACK       0x0004U
#define MAX_JPEG_SIZE       393216U

typedef struct __attribute__((packed)) {
    uint32_t magic;
    uint8_t  version;
    uint8_t  msg_type;
    uint16_t flags;
    uint32_t seq;
    uint32_t payload_len;
    uint32_t crc32;
} xg10_hdr_t;

typedef struct __attribute__((packed)) {
    uint16_t screen_w;
    uint16_t screen_h;
    uint32_t caps;
    uint32_t free_heap;
    uint32_t min_ever_heap;
    uint32_t alloc_count;
    uint32_t free_count;
    uint32_t uptime_ticks;
    uint32_t vbuf0_addr;
    uint32_t vbuf0_state;
    uint32_t vbuf1_addr;
    uint32_t vbuf1_state;
    uint32_t reconnects;
    uint32_t decoded_frames;
    uint8_t  anim_done;
    uint8_t  active_mode;
    uint16_t err_frames;
} xg10_telemetry_t;

typedef struct __attribute__((packed)) {
    uint8_t  req_type;
    uint8_t  err_code;
    uint16_t reserved;
    uint32_t free_heap;
    uint32_t min_ever_heap;
    uint32_t uptime_ticks;
} xg10_ack_t;

typedef struct __attribute__((packed)) {
    uint16_t x;
    uint16_t y;
    uint8_t  keep_layer1;
    uint8_t  l1_alpha;
    uint8_t  l0_alpha;
    uint8_t  flags;
    uint32_t blend_reg;
} xg10_start_cfg_t;

typedef struct __attribute__((packed)) {
    uint32_t magic;
    uint8_t  enable;
    uint8_t  play_splash;
    uint16_t reserved;
} xg10_set_gate_t;

typedef struct {
    uint8_t *data;
    uint32_t len;
    char     name[64];
} frame_t;

static volatile sig_atomic_t g_stop = 0;
static void on_sig(int s) { (void)s; g_stop = 1; }

static uint64_t now_us(void) {
    struct timeval tv;
    gettimeofday(&tv, NULL);
    return (uint64_t)tv.tv_sec * 1000000ULL + (uint64_t)tv.tv_usec;
}

static int send_all(int fd, const void *buf, size_t len) {
    const uint8_t *p = (const uint8_t *)buf;
    size_t off = 0;
    while (off < len) {
        ssize_t r = send(fd, p + off, len - off, MSG_NOSIGNAL);
        if (r <= 0) {
            if (r < 0 && errno == EINTR) continue;
            return -1;
        }
        off += (size_t)r;
    }
    return 0;
}

static int recv_exact(int fd, void *buf, size_t len, int timeout_ms) {
    uint8_t *p = (uint8_t *)buf;
    size_t off = 0;
    while (off < len) {
        fd_set rfds;
        FD_ZERO(&rfds);
        FD_SET(fd, &rfds);
        struct timeval tv;
        tv.tv_sec = timeout_ms / 1000;
        tv.tv_usec = (timeout_ms % 1000) * 1000;
        int sr = select(fd + 1, &rfds, NULL, NULL, &tv);
        if (sr < 0) {
            if (errno == EINTR) continue;
            return -1;
        }
        if (sr == 0) return 0; /* timeout */
        ssize_t r = recv(fd, p + off, len - off, 0);
        if (r <= 0) return -1;
        off += (size_t)r;
    }
    return 1;
}

static int send_pkt(int fd, uint8_t msg_type, uint16_t flags, uint32_t seq,
                    const void *payload, uint32_t plen) {
    xg10_hdr_t h;
    h.magic = XG10_MAGIC;
    h.version = XG10_VERSION;
    h.msg_type = msg_type;
    h.flags = flags;
    h.seq = seq;
    h.payload_len = plen;
    h.crc32 = 0;
    if (send_all(fd, &h, sizeof(h)) < 0) return -1;
    if (plen > 0 && payload != NULL) {
        if (send_all(fd, payload, plen) < 0) return -1;
    }
    return 0;
}

static int g_last_allow = 0;
static int g_last_page = -1;
static int g_last_anim = 0;

static int load_persist_state(const char *path) {
    if (!path) return 0;
    FILE *fp = fopen(path, "r");
    if (!fp) return 0;
    int val = 0;
    if (fscanf(fp, "%d", &val) != 1) val = 0;
    fclose(fp);
    return (val != 0) ? 1 : 0;
}

static void save_persist_state(const char *path, int val) {
    if (!path) return;
    FILE *fp = fopen(path, "w");
    if (!fp) return;
    fprintf(fp, "%d\n", val ? 1 : 0);
    fflush(fp);
    fclose(fp);
}

static int drain_rx_nonblock(int fd, int wait_ms, int wait_ack_type, uint8_t *out_err) {
    uint64_t deadline = now_us() + (uint64_t)wait_ms * 1000ULL;
    for (;;) {
        int rem_ms = 0;
        if (wait_ms > 0) {
            uint64_t t = now_us();
            if (t >= deadline) return (wait_ack_type >= 0) ? 0 : 1;
            rem_ms = (int)((deadline - t) / 1000ULL);
            if (rem_ms <= 0) rem_ms = 1;
        }
        fd_set rfds;
        FD_ZERO(&rfds);
        FD_SET(fd, &rfds);
        struct timeval tv;
        tv.tv_sec = rem_ms / 1000;
        tv.tv_usec = (rem_ms % 1000) * 1000;
        int sr = select(fd + 1, &rfds, NULL, NULL, &tv);
        if (sr < 0) {
            if (errno == EINTR) continue;
            return -1;
        }
        if (sr == 0) {
            return (wait_ack_type >= 0) ? 0 : 1;
        }
        xg10_hdr_t h;
        int rr = recv_exact(fd, &h, sizeof(h), 1000);
        if (rr <= 0) return -1;
        if (h.magic != XG10_MAGIC || h.payload_len > 4096) return -1;
        uint8_t body[4096];
        if (h.payload_len > 0) {
            if (recv_exact(fd, body, h.payload_len, 1000) <= 0) return -1;
        }
        if (h.msg_type == MSG_HELLO_TELEMETRY && h.payload_len == sizeof(xg10_telemetry_t)) {
            xg10_telemetry_t t;
            memcpy(&t, body, sizeof(t));
            int disp_mode = t.active_mode & 0x03;
            int page = (t.active_mode >> 3) & 0x0F;
            int allow = (t.active_mode >> 7) & 0x01;
            int allow_changed = (allow != g_last_allow);
            g_last_allow = allow;
            g_last_page = page;
            g_last_anim = t.anim_done ? 1 : 0;
            printf("[TELEM] seq=%u %ux%u caps=0x%x mode=%d allow=%d page=%d anim=%u free=%.2fMB(%u) min=%.2fMB dec=%u err=%u vbuf=[0x%08x:%u, 0x%08x:%u]\n",
                   h.seq, t.screen_w, t.screen_h, t.caps, disp_mode, allow, page, t.anim_done,
                   t.free_heap / 1048576.0, t.free_heap, t.min_ever_heap / 1048576.0,
                   t.decoded_frames, t.err_frames, t.vbuf0_addr, t.vbuf0_state, t.vbuf1_addr, t.vbuf1_state);
            fflush(stdout);
            if (wait_ack_type == -2 && allow_changed) {
                return 1;
            }
        } else if (h.msg_type == MSG_ACK && h.payload_len == sizeof(xg10_ack_t)) {
            xg10_ack_t a;
            memcpy(&a, body, sizeof(a));
            printf("[ACK]   seq=%u req=0x%02x err=%u free=%.2fMB(%u) min=%.2fMB ticks=%u\n",
                   h.seq, a.req_type, a.err_code, a.free_heap / 1048576.0, a.free_heap,
                   a.min_ever_heap / 1048576.0, a.uptime_ticks);
            fflush(stdout);
            if (wait_ack_type >= 0 && a.req_type == (uint8_t)wait_ack_type) {
                if (out_err) *out_err = a.err_code;
                return 1;
            }
        }
        if (wait_ms == 0) continue;
    }
}

static int cmp_frame(const void *a, const void *b) {
    return strcmp(((const frame_t *)a)->name, ((const frame_t *)b)->name);
}

static int load_frames(const char *dir, frame_t **out_arr) {
    DIR *d = opendir(dir);
    if (!d) {
        perror("opendir");
        return -1;
    }
    int cap = 64, n = 0;
    frame_t *arr = (frame_t *)calloc((size_t)cap, sizeof(frame_t));
    struct dirent *de;
    while ((de = readdir(d)) != NULL) {
        size_t nl = strlen(de->d_name);
        if (nl < 5 || strcmp(de->d_name + nl - 4, ".jpg") != 0) continue;
        char path[512];
        snprintf(path, sizeof(path), "%s/%s", dir, de->d_name);
        FILE *fp = fopen(path, "rb");
        if (!fp) continue;
        fseek(fp, 0, SEEK_END);
        long sz = ftell(fp);
        fseek(fp, 0, SEEK_SET);
        if (sz <= 16 || sz > (long)MAX_JPEG_SIZE) {
            fclose(fp);
            continue;
        }
        if (n >= cap) {
            cap *= 2;
            arr = (frame_t *)realloc(arr, (size_t)cap * sizeof(frame_t));
        }
        arr[n].data = (uint8_t *)malloc((size_t)sz);
        if (fread(arr[n].data, 1, (size_t)sz, fp) == (size_t)sz) {
            arr[n].len = (uint32_t)sz;
            strncpy(arr[n].name, de->d_name, sizeof(arr[n].name) - 1);
            n++;
        } else {
            free(arr[n].data);
        }
        fclose(fp);
    }
    closedir(d);
    qsort(arr, (size_t)n, sizeof(frame_t), cmp_frame);
    *out_arr = arr;
    return n;
}

int main(int argc, char **argv) {
    const char *dir = NULL;
    int port = 10010;
    int fps = 25;
    int seconds = 10;
    int use_stdin = 0;
    int watchdog_test = 0;
    int want_ack = 0;
    int wait_allow = 0;
    int daemon_mode = 0;
    const char *persist_path = NULL;
    int restore_splash = 1;
    int has_cfg = 0;
    xg10_start_cfg_t cfg;
    memset(&cfg, 0, sizeof(cfg));

    for (int i = 1; i < argc; i++) {
        if (strcmp(argv[i], "--dir") == 0 && i + 1 < argc) dir = argv[++i];
        else if (strcmp(argv[i], "--port") == 0 && i + 1 < argc) port = atoi(argv[++i]);
        else if (strcmp(argv[i], "--fps") == 0 && i + 1 < argc) fps = atoi(argv[++i]);
        else if (strcmp(argv[i], "--seconds") == 0 && i + 1 < argc) seconds = atoi(argv[++i]);
        else if (strcmp(argv[i], "--stdin") == 0) use_stdin = 1;
        else if (strcmp(argv[i], "--watchdog-test") == 0) watchdog_test = 1;
        else if (strcmp(argv[i], "--want-ack") == 0) want_ack = 1;
        else if (strcmp(argv[i], "--wait-allow") == 0) wait_allow = 1;
        else if (strcmp(argv[i], "--daemon") == 0) { daemon_mode = 1; wait_allow = 1; }
        else if (strcmp(argv[i], "--persist") == 0 && i + 1 < argc) { persist_path = argv[++i]; }
        else if (strcmp(argv[i], "--restore-splash") == 0 && i + 1 < argc) { restore_splash = atoi(argv[++i]) ? 1 : 0; }
        else if (strcmp(argv[i], "--x") == 0 && i + 1 < argc) { cfg.x = (uint16_t)atoi(argv[++i]); has_cfg = 1; }
        else if (strcmp(argv[i], "--y") == 0 && i + 1 < argc) { cfg.y = (uint16_t)atoi(argv[++i]); has_cfg = 1; }
        else if (strcmp(argv[i], "--keep-l1") == 0) { cfg.keep_layer1 = 1; has_cfg = 1; }
        else if (strcmp(argv[i], "--luma-key") == 0 && i + 1 < argc) {
            cfg.keep_layer1 = 2;
            cfg.l0_alpha = (uint8_t)atoi(argv[++i]);
            has_cfg = 1;
        }
        else if (strcmp(argv[i], "--l1-alpha") == 0 && i + 1 < argc) { cfg.l1_alpha = (uint8_t)atoi(argv[++i]); has_cfg = 1; }
        else if (strcmp(argv[i], "--l0-alpha") == 0 && i + 1 < argc) { cfg.l0_alpha = (uint8_t)atoi(argv[++i]); has_cfg = 1; }
        else if (strcmp(argv[i], "--blend") == 0 && i + 1 < argc) {
            cfg.blend_reg = (uint32_t)strtoul(argv[++i], NULL, 0);
            cfg.flags |= 0x01;
            has_cfg = 1;
        }
    }

    if (!dir && !use_stdin) {
        fprintf(stderr, "Usage: %s --dir <jpg_dir> [--fps 25] [--seconds 10] [--watchdog-test] | --stdin\n", argv[0]);
        return 2;
    }

    signal(SIGINT, on_sig);
    signal(SIGTERM, on_sig);

    frame_t *frames = NULL;
    int nframes = 0;
    if (dir) {
        nframes = load_frames(dir, &frames);
        if (nframes <= 0) {
            fprintf(stderr, "No valid .jpg frames in %s\n", dir);
            return 1;
        }
        uint64_t total_b = 0;
        for (int i = 0; i < nframes; i++) total_b += frames[i].len;
        printf("[INIT] Loaded %d JPEG frames from %s (avg %.1f KB/frame)\n",
               nframes, dir, (double)total_b / nframes / 1024.0);
    }

    int srv = socket(AF_INET, SOCK_STREAM, 0);
    int one = 1;
    setsockopt(srv, SOL_SOCKET, SO_REUSEADDR, &one, sizeof(one));
    struct sockaddr_in sa;
    memset(&sa, 0, sizeof(sa));
    sa.sin_family = AF_INET;
    sa.sin_port = htons((uint16_t)port);
    sa.sin_addr.s_addr = INADDR_ANY;
    if (bind(srv, (struct sockaddr *)&sa, sizeof(sa)) < 0 || listen(srv, 2) < 0) {
        perror("bind/listen");
        return 1;
    }
    printf("[WAIT] Listening on 0.0.0.0:%d for F510S cluster%s...\n",
           port, daemon_mode ? " (seamless --daemon mode)" : "");
    fflush(stdout);

    int rc = 0;
    uint32_t seq = 1;
    while (!g_stop) {
        struct sockaddr_in peer;
        socklen_t plen = sizeof(peer);
        int cli = accept(srv, (struct sockaddr *)&peer, &plen);
        if (cli < 0) {
            if (errno == EINTR && g_stop) break;
            perror("accept");
            rc = 1;
            break;
        }
        setsockopt(cli, IPPROTO_TCP, TCP_NODELAY, &one, sizeof(one));
        int sndbuf = 524288;
        setsockopt(cli, SOL_SOCKET, SO_SNDBUF, &sndbuf, sizeof(sndbuf));
        g_last_allow = 0;
        g_last_page = -1;
        g_last_anim = 0;
        printf("[CONN] Connected from %s:%u\n", inet_ntoa(peer.sin_addr), ntohs(peer.sin_port));
        fflush(stdout);

        /* Wait for initial HELLO/TELEM */
        if (drain_rx_nonblock(cli, 500, -1, NULL) < 0) {
            close(cli);
            if (!daemon_mode) { rc = 1; break; }
            continue;
        }

        int conn_alive = 1;
        /* Host-side persistence: if last saved state was ON (1) and cluster cold-booted to allow=0,
         * wait until OEM boot animation finishes (anim=1) then restore via MSG_SET_GATE (0x14).
         */
        if (persist_path && load_persist_state(persist_path) == 1 && g_last_allow == 0) {
            while (!g_stop && conn_alive && g_last_anim == 0) {
                printf("[PERSIST] Waiting for OEM boot animation to finish (anim=0)...\n");
                fflush(stdout);
                if (drain_rx_nonblock(cli, 500, -1, NULL) < 0) { conn_alive = 0; break; }
            }
            if (!g_stop && conn_alive && g_last_allow == 0) {
                xg10_set_gate_t sg;
                sg.magic = SET_GATE_MAGIC;
                sg.enable = 1;
                sg.play_splash = (uint8_t)restore_splash;
                sg.reserved = 0;
                printf("[PERSIST] Restoring saved state ON via MSG_SET_GATE (play_splash=%u)...\n", sg.play_splash);
                fflush(stdout);
                if (send_pkt(cli, MSG_SET_GATE, 0, seq++, &sg, (uint32_t)sizeof(sg)) < 0) {
                    conn_alive = 0;
                } else {
                    uint8_t gerr = 0xFF;
                    int gr = drain_rx_nonblock(cli, 5000, MSG_SET_GATE, &gerr);
                    if (gr < 0) {
                        conn_alive = 0;
                    } else if (gr > 0 && gerr == 0) {
                        g_last_allow = 1;
                        printf("[PERSIST] Gate restored ON (err=0)! Resuming stream...\n");
                        fflush(stdout);
                    } else {
                        printf("[PERSIST] MSG_SET_GATE returned err=%u; staying in wait mode.\n", gerr);
                        fflush(stdout);
                    }
                }
            }
        }

        while (!g_stop && conn_alive) {
            if (wait_allow && g_last_allow == 0) {
                printf("[GATE] Display gate OFF (allow=0, page=%d). Keeping TCP alive; fast 5 pages (<=2.5s) to ENABLE...\n",
                       g_last_page);
                fflush(stdout);
                while (!g_stop && g_last_allow == 0) {
                    if (drain_rx_nonblock(cli, 200, -2, NULL) < 0) {
                        conn_alive = 0;
                        break;
                    }
                }
                if (g_stop || !conn_alive) break;
                save_persist_state(persist_path, 1);
                printf("[GATE] Display gate ENABLED (allow=1, page=%d, persisted=1)! Instant resume on same socket...\n",
                       g_last_page);
                fflush(stdout);
            }

            uint8_t err = 0xFF;
            if (has_cfg) {
                printf("[CMD]  Sending START_SESSION (x=%u y=%u keep_l1=%u l1_a=%u l0_a=%u blend=0x%08x[set=%u])...\n",
                       cfg.x, cfg.y, cfg.keep_layer1, cfg.l1_alpha, cfg.l0_alpha, cfg.blend_reg, cfg.flags & 1);
            } else {
                printf("[CMD]  Sending START_SESSION (fullscreen)...\n");
            }
            fflush(stdout);
            if (send_pkt(cli, MSG_START_SESSION, 0, seq++, has_cfg ? &cfg : NULL, has_cfg ? (uint32_t)sizeof(cfg) : 0) < 0) {
                conn_alive = 0;
                break;
            }
            int ack_r = drain_rx_nonblock(cli, 3000, MSG_START_SESSION, &err);
            if (ack_r < 0) {
                conn_alive = 0;
                break;
            }
            if (ack_r == 0 || err != 0) {
                fprintf(stderr, "START_SESSION failed (err=%u)\n", err);
                if (daemon_mode && err == 10) {
                    /* Gate flipped back to 0 right before START_SESSION arrived */
                    g_last_allow = 0;
                    continue;
                }
                conn_alive = 0;
                if (!daemon_mode) rc = 1;
                break;
            }

            int gated_off = 0;
            if (use_stdin) {
                uint8_t *jbuf = (uint8_t *)malloc(MAX_JPEG_SIZE);
                uint32_t flen = 0;
                while (!g_stop && fread(&flen, 4, 1, stdin) == 1) {
                    if (flen < 16 || flen > MAX_JPEG_SIZE) break;
                    if (fread(jbuf, 1, flen, stdin) != flen) break;
                    uint16_t fl = want_ack ? FLAG_WANT_ACK : 0;
                    if (send_pkt(cli, MSG_VIDEO_MJPEG, fl, seq++, jbuf, flen) < 0) { conn_alive = 0; break; }
                    if (drain_rx_nonblock(cli, 0, -1, NULL) < 0) { conn_alive = 0; break; }
                }
                free(jbuf);
            } else {
                uint64_t interval_us = (fps > 0) ? (1000000ULL / (uint64_t)fps) : 40000ULL;
                uint64_t t_start = now_us();
                uint64_t t_end = daemon_mode ? UINT64_MAX : (t_start + (uint64_t)seconds * 1000000ULL);
                uint64_t t_next = t_start;
                uint64_t t_stat = t_start;
                uint32_t sent_frames = 0, sec_frames = 0;
                uint64_t sec_bytes = 0;

                while (!g_stop) {
                    uint64_t now = now_us();
                    if (now >= t_end) break;
                    if (now < t_next) {
                        usleep((useconds_t)(t_next - now));
                    }
                    frame_t *fr = &frames[sent_frames % (uint32_t)nframes];
                    /* Request ACK on frame 1 so we verify immediate hardware decode success */
                    uint16_t fl = (sent_frames == 0 || want_ack) ? FLAG_WANT_ACK : 0;
                    if (send_pkt(cli, MSG_VIDEO_MJPEG, fl, seq++, fr->data, fr->len) < 0) {
                        fprintf(stderr, "send frame failed\n");
                        conn_alive = 0;
                        break;
                    }
                    if (sent_frames == 0) {
                        uint8_t ferr = 0xFF;
                        int fr_r = drain_rx_nonblock(cli, 2000, MSG_VIDEO_MJPEG, &ferr);
                        if (fr_r < 0) { conn_alive = 0; break; }
                        if (fr_r == 0 || ferr != 0) {
                            fprintf(stderr, "First frame ACK failed (err=%u)\n", ferr);
                            if (daemon_mode && g_last_allow == 0) { gated_off = 1; break; }
                            conn_alive = 0;
                            break;
                        }
                        printf("[OK]   First frame hardware-decoded & displayed on layer 0!\n");
                        fflush(stdout);
                    } else {
                        if (drain_rx_nonblock(cli, 0, -1, NULL) < 0) { conn_alive = 0; break; }
                        if (wait_allow && g_last_allow == 0) {
                            save_persist_state(persist_path, 0);
                            printf("[GATE] Display gate turned OFF by steering wheel (allow=0, persisted=0)! Pausing on same socket.\n");
                            fflush(stdout);
                            gated_off = 1;
                            break;
                        }
                    }
                    sent_frames++;
                    sec_frames++;
                    sec_bytes += fr->len + sizeof(xg10_hdr_t);
                    t_next += interval_us;
                    uint64_t after = now_us();
                    if (t_next + interval_us < after) t_next = after;
                    if (after - t_stat >= 1000000ULL) {
                        double dt = (double)(after - t_stat) / 1e6;
                        printf("[STAT] %.1f fps | %.2f MB/s | total_sent=%u\n",
                               sec_frames / dt, (sec_bytes / 1048576.0) / dt, sent_frames);
                        fflush(stdout);
                        sec_frames = 0;
                        sec_bytes = 0;
                        t_stat = after;
                    }
                }
            }

            if (daemon_mode) {
                if (gated_off && conn_alive && !g_stop) {
                    /* Cluster already auto-restored OEM UI on allow=0; stay connected & wait for allow=1 */
                    continue;
                }
                if (g_stop && conn_alive && g_last_allow == 1) {
                    printf("[CMD]  Daemon shutting down: sending STOP_SESSION...\n");
                    fflush(stdout);
                    err = 0xFF;
                    if (send_pkt(cli, MSG_STOP_SESSION, 0, seq++, NULL, 0) == 0) {
                        drain_rx_nonblock(cli, 2000, MSG_STOP_SESSION, &err);
                    }
                }
                break;
            } else {
                if (watchdog_test) {
                    printf("[WDT]  Holding connection idle 4.5s (no STOP_SESSION) to verify 3s watchdog auto-restore...\n");
                    fflush(stdout);
                    drain_rx_nonblock(cli, 4500, -1, NULL);
                } else if (conn_alive) {
                    printf("[CMD]  Sending STOP_SESSION (restore original cluster)...\n");
                    fflush(stdout);
                    err = 0xFF;
                    if (send_pkt(cli, MSG_STOP_SESSION, 0, seq++, NULL, 0) == 0) {
                        drain_rx_nonblock(cli, 3000, MSG_STOP_SESSION, &err);
                    }
                    /* Wait 2.2s to capture post-STOP telemetry confirming mode=0 & zero heap leak */
                    drain_rx_nonblock(cli, 2200, -1, NULL);
                }
                break;
            }
        }

        close(cli);
        if (!daemon_mode) break;
        if (!g_stop) {
            printf("[CONN] Cluster disconnected; waiting for reconnect...\n");
            fflush(stdout);
        }
    }

    close(srv);
    if (frames) {
        for (int i = 0; i < nframes; i++) free(frames[i].data);
        free(frames);
    }
    return rc;
}
