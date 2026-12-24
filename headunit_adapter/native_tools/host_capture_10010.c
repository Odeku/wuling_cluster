/*
 * F510S Head Unit (Android arm64 / Linux host) XG10 v1 On-Demand Layer 1 Capture Tool on TCP 10010
 *
 * Usage:
 *   host_capture_10010 --out <file.tga> [--ppm <file.ppm>] [--raw <file.bgra>]
 *                      [--port 10010] [--bind 0.0.0.0] [--timeout 15]
 *
 * Listens on TCP 10010 for the F510S cluster, checks HELLO_TELEMETRY.caps & 0x80 (CAP_FB_CAPTURE),
 * sends a single MSG_CAPTURE_REQ (0x15, 0-byte payload), pauses all other writes on the socket,
 * validates all 120 MSG_CAPTURE_DATA (0x82) chunks (1280x480 BGRA, 4 rows/chunk) plus the terminal
 * matching MSG_ACK (0x81, req_type=0x15, err=0), and writes an uncompressed 32-bit top-left BGRA TGA
 * preserving the real-time PiP/HUD alpha cutout channel.
 *
 * Semantics:
 *   Best-effort read of the most recently pushed Layer 1 framebuffer (non-atomic; AWTK triple-buffer
 *   is not locked). CAPTURE_FLAG_REFRESHED (0x0001) indicates a push occurred during capture.
 *
 * Build examples:
 *   gcc -O2 -Wall -Wextra -o host_capture_10010 host_capture_10010.c
 *   aarch64-linux-android28-clang -O2 -Wall -Wextra -o host_capture_10010 host_capture_10010.c
 */

#ifndef _POSIX_C_SOURCE
#define _POSIX_C_SOURCE 200809L
#endif

#include <arpa/inet.h>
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
#include <time.h>
#include <unistd.h>

#ifndef MSG_NOSIGNAL
#define MSG_NOSIGNAL 0
#endif

#define XG10_MAGIC                  0x30314758U
#define XG10_VERSION                1U
#define MSG_HELLO_TELEMETRY         0x01U
#define MSG_CAPTURE_REQ             0x15U
#define MSG_ACK                     0x81U
#define MSG_CAPTURE_DATA            0x82U

#define CAP_FB_CAPTURE              0x00000080U
#define ERR_OK                      0U

#define CAPTURE_W                   1280U
#define CAPTURE_H                   480U
#define CAPTURE_BPP                 4U
#define CAPTURE_CHUNK_ROWS          4U
#define CAPTURE_TOTAL_CHUNKS        120U
#define CAPTURE_FLAG_REFRESHED      0x0001U
#define CAPTURE_CHUNK_PIX_BYTES     (CAPTURE_CHUNK_ROWS * CAPTURE_W * CAPTURE_BPP) /* 20,480 */
#define CAPTURE_CHUNK_PAYLOAD_BYTES (8U + CAPTURE_CHUNK_PIX_BYTES)                 /* 20,488 */
#define CAPTURE_FB_BYTES            (CAPTURE_W * CAPTURE_H * CAPTURE_BPP)          /* 2,457,600 */
#define MAX_SKIP_PAYLOAD            4096U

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
    uint16_t chunk_idx;
    uint16_t chunk_y;
    uint16_t chunk_rows;
    uint16_t flags;
} xg10_capture_chunk_t;

typedef char check_hdr_size[sizeof(xg10_hdr_t) == 20 ? 1 : -1];
typedef char check_telem_size[sizeof(xg10_telemetry_t) == 56 ? 1 : -1];
typedef char check_ack_size[sizeof(xg10_ack_t) == 16 ? 1 : -1];
typedef char check_chunk_size[sizeof(xg10_capture_chunk_t) == 8 ? 1 : -1];
typedef char check_chunk_total[CAPTURE_TOTAL_CHUNKS * CAPTURE_CHUNK_ROWS == CAPTURE_H ? 1 : -1];

static volatile sig_atomic_t g_stop = 0;
static void on_sig(int s) { (void)s; g_stop = 1; }

static uint64_t now_us(void) {
    struct timespec ts;
    if (clock_gettime(CLOCK_MONOTONIC, &ts) != 0) {
        return 0;
    }
    return (uint64_t)ts.tv_sec * 1000000ULL + (uint64_t)(ts.tv_nsec / 1000L);
}

static int parse_int_range(const char *s, int min_v, int max_v, int *out) {
    if (!s || !*s) return -1;
    char *end = NULL;
    errno = 0;
    long v = strtol(s, &end, 10);
    if (errno != 0 || end == s || *end != '\0' || v < min_v || v > max_v) {
        return -1;
    }
    *out = (int)v;
    return 0;
}

static int send_all(int fd, const void *buf, size_t len) {
    const uint8_t *p = (const uint8_t *)buf;
    size_t off = 0;
    while (off < len) {
        if (g_stop) return -1;
        ssize_t r = send(fd, p + off, len - off, MSG_NOSIGNAL);
        if (r <= 0) {
            if (r < 0 && errno == EINTR) continue;
            return -1;
        }
        off += (size_t)r;
    }
    return 0;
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

/* Returns: 1 = ok, 0 = timeout, -1 = socket/EOF error, -2 = interrupted by signal */
static int recv_exact_deadline(int fd, void *buf, size_t len, uint64_t deadline_us) {
    uint8_t *p = (uint8_t *)buf;
    size_t off = 0;
    while (off < len) {
        if (g_stop) return -2;
        uint64_t now = now_us();
        if (now >= deadline_us) return 0;
        uint64_t rem_us = deadline_us - now;
        fd_set rfds;
        FD_ZERO(&rfds);
        FD_SET(fd, &rfds);
        struct timeval tv;
        tv.tv_sec = (time_t)(rem_us / 1000000ULL);
        tv.tv_usec = (suseconds_t)(rem_us % 1000000ULL);
        int sr = select(fd + 1, &rfds, NULL, NULL, &tv);
        if (sr < 0) {
            if (errno == EINTR) {
                if (g_stop) return -2;
                continue;
            }
            return -1;
        }
        if (sr == 0) return 0;
        ssize_t r = recv(fd, p + off, len - off, 0);
        if (r < 0) {
            if (errno == EINTR) continue;
            if (errno == EAGAIN || errno == EWOULDBLOCK) continue;
            return -1;
        }
        if (r == 0) return -1;
        off += (size_t)r;
    }
    return 1;
}

/* Returns: 1 = accepted client fd, 0 = timeout, -1 = error, -2 = interrupted by signal */
static int accept_with_timeout(int srv, int timeout_sec, struct sockaddr_in *peer_out, int *cli_out) {
    uint64_t deadline_us = now_us() + (uint64_t)timeout_sec * 1000000ULL;
    for (;;) {
        if (g_stop) return -2;
        uint64_t now = now_us();
        if (now >= deadline_us) return 0;
        uint64_t rem_us = deadline_us - now;
        fd_set rfds;
        FD_ZERO(&rfds);
        FD_SET(srv, &rfds);
        struct timeval tv;
        tv.tv_sec = (time_t)(rem_us / 1000000ULL);
        tv.tv_usec = (suseconds_t)(rem_us % 1000000ULL);
        int sr = select(srv + 1, &rfds, NULL, NULL, &tv);
        if (sr < 0) {
            if (errno == EINTR) {
                if (g_stop) return -2;
                continue;
            }
            perror("select(accept)");
            return -1;
        }
        if (sr == 0) return 0;
        socklen_t plen = (socklen_t)sizeof(*peer_out);
        int cli = accept(srv, (struct sockaddr *)peer_out, &plen);
        if (cli < 0) {
            if (errno == EINTR) continue;
            perror("accept");
            return -1;
        }
        *cli_out = cli;
        return 1;
    }
}

static void print_telemetry(uint32_t seq, const xg10_telemetry_t *t) {
    int disp_mode = t->active_mode & 0x03;
    int page = (t->active_mode >> 3) & 0x0F;
    int allow = (t->active_mode >> 7) & 0x01;
    printf("[TELEM] seq=%u %ux%u caps=0x%08x mode=%d allow=%d page=%d anim=%u free=%.2fMB(%u) min=%.2fMB dec=%u err=%u\n",
           seq, t->screen_w, t->screen_h, t->caps, disp_mode, allow, page, t->anim_done,
           t->free_heap / 1048576.0, t->free_heap, t->min_ever_heap / 1048576.0,
           t->decoded_frames, t->err_frames);
    fflush(stdout);
}

static int write_tga_bgra32(const char *path, const uint8_t *bgra, uint32_t w, uint32_t h) {
    FILE *fp = fopen(path, "wb");
    if (!fp) {
        perror("fopen(--out)");
        return -1;
    }
    uint8_t hdr[18];
    memset(hdr, 0, sizeof(hdr));
    hdr[2] = 2; /* uncompressed true-color */
    hdr[12] = (uint8_t)(w & 0xFFU);
    hdr[13] = (uint8_t)((w >> 8) & 0xFFU);
    hdr[14] = (uint8_t)(h & 0xFFU);
    hdr[15] = (uint8_t)((h >> 8) & 0xFFU);
    hdr[16] = 32;   /* 32-bit BGRA */
    hdr[17] = 0x28; /* bit 5: top-left origin, bits 3..0: 8-bit alpha channel */

    size_t pix_bytes = (size_t)w * (size_t)h * 4U;
    int rc = 0;
    if (fwrite(hdr, 1, sizeof(hdr), fp) != sizeof(hdr) ||
        fwrite(bgra, 1, pix_bytes, fp) != pix_bytes) {
        perror("fwrite(--out)");
        rc = -1;
    }
    if (fclose(fp) != 0 && rc == 0) {
        perror("fclose(--out)");
        rc = -1;
    }
    return rc;
}

static int write_ppm_rgb24(const char *path, const uint8_t *bgra, uint32_t w, uint32_t h) {
    FILE *fp = fopen(path, "wb");
    if (!fp) {
        perror("fopen(--ppm)");
        return -1;
    }
    int rc = 0;
    if (fprintf(fp, "P6\n%u %u\n255\n", w, h) < 0) {
        perror("fprintf(--ppm)");
        fclose(fp);
        return -1;
    }
    uint8_t row[CAPTURE_W * 3U];
    for (uint32_t y = 0; y < h; y++) {
        const uint8_t *src = bgra + (size_t)y * (size_t)w * 4U;
        for (uint32_t x = 0; x < w; x++) {
            row[x * 3U + 0U] = src[x * 4U + 2U]; /* R */
            row[x * 3U + 1U] = src[x * 4U + 1U]; /* G */
            row[x * 3U + 2U] = src[x * 4U + 0U]; /* B */
        }
        size_t row_bytes = (size_t)w * 3U;
        if (fwrite(row, 1, row_bytes, fp) != row_bytes) {
            perror("fwrite(--ppm)");
            rc = -1;
            break;
        }
    }
    if (fclose(fp) != 0 && rc == 0) {
        perror("fclose(--ppm)");
        rc = -1;
    }
    return rc;
}

static int write_raw_bgra(const char *path, const uint8_t *bgra, size_t nbytes) {
    FILE *fp = fopen(path, "wb");
    if (!fp) {
        perror("fopen(--raw)");
        return -1;
    }
    int rc = 0;
    if (fwrite(bgra, 1, nbytes, fp) != nbytes) {
        perror("fwrite(--raw)");
        rc = -1;
    }
    if (fclose(fp) != 0 && rc == 0) {
        perror("fclose(--raw)");
        rc = -1;
    }
    return rc;
}

static void print_usage(const char *prog) {
    fprintf(stderr,
            "Usage: %s --out <file.tga> [--ppm <file.ppm>] [--raw <file.bgra>] "
            "[--port 10010] [--bind 0.0.0.0] [--timeout 15]\n",
            prog);
}

int main(int argc, char **argv) {
    const char *out_tga = NULL;
    const char *out_ppm = NULL;
    const char *out_raw = NULL;
    const char *bind_ip = "0.0.0.0";
    int port = 10010;
    int timeout_sec = 15;

    for (int i = 1; i < argc; i++) {
        if (strcmp(argv[i], "--out") == 0 && i + 1 < argc) {
            out_tga = argv[++i];
        } else if (strcmp(argv[i], "--ppm") == 0 && i + 1 < argc) {
            out_ppm = argv[++i];
        } else if (strcmp(argv[i], "--raw") == 0 && i + 1 < argc) {
            out_raw = argv[++i];
        } else if (strcmp(argv[i], "--bind") == 0 && i + 1 < argc) {
            bind_ip = argv[++i];
        } else if (strcmp(argv[i], "--port") == 0 && i + 1 < argc) {
            if (parse_int_range(argv[++i], 1, 65535, &port) < 0) {
                fprintf(stderr, "Invalid --port value\n");
                return 2;
            }
        } else if (strcmp(argv[i], "--timeout") == 0 && i + 1 < argc) {
            if (parse_int_range(argv[++i], 1, 3600, &timeout_sec) < 0) {
                fprintf(stderr, "Invalid --timeout value (expected 1..3600)\n");
                return 2;
            }
        } else if (strcmp(argv[i], "--help") == 0 || strcmp(argv[i], "-h") == 0) {
            print_usage(argv[0]);
            return 0;
        } else {
            fprintf(stderr, "Unknown or incomplete argument: %s\n", argv[i]);
            print_usage(argv[0]);
            return 2;
        }
    }

    if (!out_tga || !*out_tga) {
        fprintf(stderr, "Missing required --out <file.tga>\n");
        print_usage(argv[0]);
        return 2;
    }
    if ((out_ppm && *out_ppm && strcmp(out_tga, out_ppm) == 0) ||
        (out_raw && *out_raw && strcmp(out_tga, out_raw) == 0) ||
        (out_ppm && *out_ppm && out_raw && *out_raw && strcmp(out_ppm, out_raw) == 0)) {
        fprintf(stderr, "Output paths (--out, --ppm, --raw) must be distinct\n");
        return 2;
    }

    struct sockaddr_in sa;
    memset(&sa, 0, sizeof(sa));
    sa.sin_family = AF_INET;
    sa.sin_port = htons((uint16_t)port);
    if (inet_pton(AF_INET, bind_ip, &sa.sin_addr) != 1) {
        fprintf(stderr, "Invalid --bind IPv4 address: %s\n", bind_ip);
        return 2;
    }

    signal(SIGINT, on_sig);
    signal(SIGTERM, on_sig);

    int srv = socket(AF_INET, SOCK_STREAM, 0);
    if (srv < 0) {
        perror("socket");
        return 1;
    }
    int one = 1;
    setsockopt(srv, SOL_SOCKET, SO_REUSEADDR, &one, sizeof(one));
    if (bind(srv, (struct sockaddr *)&sa, sizeof(sa)) < 0 || listen(srv, 2) < 0) {
        perror("bind/listen");
        close(srv);
        return 1;
    }

    printf("[WAIT] Listening on %s:%d for F510S cluster (timeout=%ds)...\n",
           bind_ip, port, timeout_sec);
    fflush(stdout);

    struct sockaddr_in peer;
    memset(&peer, 0, sizeof(peer));
    int cli = -1;
    int ar = accept_with_timeout(srv, timeout_sec, &peer, &cli);
    if (ar == 0) {
        fprintf(stderr, "[ERR] Timed out waiting for cluster connection after %ds\n", timeout_sec);
        close(srv);
        return 1;
    }
    if (ar < 0) {
        fprintf(stderr, "[ERR] %s\n", (ar == -2) ? "Interrupted while waiting for connection" : "Failed to accept connection");
        close(srv);
        return 1;
    }

    setsockopt(cli, IPPROTO_TCP, TCP_NODELAY, &one, sizeof(one));
    int rcvbuf = 524288;
    setsockopt(cli, SOL_SOCKET, SO_RCVBUF, &rcvbuf, sizeof(rcvbuf));

    char peer_ip[INET_ADDRSTRLEN];
    if (!inet_ntop(AF_INET, &peer.sin_addr, peer_ip, sizeof(peer_ip))) {
        strncpy(peer_ip, "unknown", sizeof(peer_ip) - 1);
        peer_ip[sizeof(peer_ip) - 1] = '\0';
    }
    printf("[CONN] Connected from %s:%u\n", peer_ip, ntohs(peer.sin_port));
    fflush(stdout);

    int rc = 1;
    uint8_t *fb = NULL;
    uint8_t skip_buf[MAX_SKIP_PAYLOAD];
    uint64_t deadline_us = now_us() + (uint64_t)timeout_sec * 1000000ULL;

    /* 1. Receive initial HELLO_TELEMETRY (0x01) and verify CAP_FB_CAPTURE (0x80) */
    xg10_telemetry_t hello;
    memset(&hello, 0, sizeof(hello));
    int got_hello = 0;
    while (!got_hello) {
        xg10_hdr_t h;
        int rr = recv_exact_deadline(cli, &h, sizeof(h), deadline_us);
        if (rr <= 0) {
            fprintf(stderr, "[ERR] Failed waiting for HELLO_TELEMETRY (rr=%d)\n", rr);
            goto cleanup;
        }
        if (h.magic != XG10_MAGIC || h.version != XG10_VERSION) {
            fprintf(stderr, "[ERR] Invalid XG10 header (magic=0x%08x ver=%u)\n", h.magic, h.version);
            goto cleanup;
        }
        if (h.msg_type == MSG_HELLO_TELEMETRY) {
            if (h.payload_len != sizeof(xg10_telemetry_t)) {
                fprintf(stderr, "[ERR] Unexpected HELLO_TELEMETRY length: %u (expected %u)\n",
                        h.payload_len, (unsigned)sizeof(xg10_telemetry_t));
                goto cleanup;
            }
            rr = recv_exact_deadline(cli, &hello, sizeof(hello), deadline_us);
            if (rr <= 0) {
                fprintf(stderr, "[ERR] Failed reading HELLO_TELEMETRY payload (rr=%d)\n", rr);
                goto cleanup;
            }
            print_telemetry(h.seq, &hello);
            got_hello = 1;
        } else {
            if (h.payload_len > MAX_SKIP_PAYLOAD) {
                fprintf(stderr, "[ERR] Unexpected oversized frame before HELLO (type=0x%02x len=%u)\n",
                        h.msg_type, h.payload_len);
                goto cleanup;
            }
            if (h.payload_len > 0) {
                rr = recv_exact_deadline(cli, skip_buf, h.payload_len, deadline_us);
                if (rr <= 0) {
                    fprintf(stderr, "[ERR] Failed skipping pre-HELLO frame (rr=%d)\n", rr);
                    goto cleanup;
                }
            }
            printf("[SKIP] Pre-HELLO frame type=0x%02x seq=%u len=%u\n", h.msg_type, h.seq, h.payload_len);
            fflush(stdout);
        }
    }

    if ((hello.caps & CAP_FB_CAPTURE) == 0U) {
        fprintf(stderr,
                "[ERR] Cluster firmware does not advertise CAP_FB_CAPTURE (0x%08x) in caps=0x%08x; "
                "V1.16+ firmware required.\n",
                CAP_FB_CAPTURE, hello.caps);
        rc = 3;
        goto cleanup;
    }
    if (hello.screen_w != CAPTURE_W || hello.screen_h != CAPTURE_H) {
        fprintf(stderr, "[ERR] Unsupported screen geometry %ux%u (expected %ux%u)\n",
                hello.screen_w, hello.screen_h, CAPTURE_W, CAPTURE_H);
        goto cleanup;
    }

    fb = (uint8_t *)calloc(1, CAPTURE_FB_BYTES);
    if (!fb) {
        perror("calloc(fb)");
        goto cleanup;
    }

    /* 2. Send MSG_CAPTURE_REQ (0x15, 0 B payload) then enter pure read loop */
    uint32_t req_seq = 1U;
    uint64_t t_req_start = now_us();
    printf("[CMD]  Sending CAPTURE_REQ (0x15, seq=%u, payload_len=0)...\n", req_seq);
    fflush(stdout);
    if (send_pkt(cli, MSG_CAPTURE_REQ, 0, req_seq, NULL, 0) < 0) {
        fprintf(stderr, "[ERR] Failed sending CAPTURE_REQ\n");
        goto cleanup;
    }

    uint32_t expected_idx = 0;
    uint32_t refreshed_chunks = 0;
    uint64_t total_wire_bytes = 0;
    int got_done_ack = 0;

    while (!got_done_ack) {
        xg10_hdr_t h;
        int rr = recv_exact_deadline(cli, &h, sizeof(h), deadline_us);
        if (rr == 0) {
            fprintf(stderr, "[ERR] Timed out waiting for capture completion (received %u/%u chunks)\n",
                    expected_idx, CAPTURE_TOTAL_CHUNKS);
            goto cleanup;
        }
        if (rr < 0) {
            fprintf(stderr, "[ERR] Connection closed or interrupted during capture (rr=%d, received %u/%u chunks)\n",
                    rr, expected_idx, CAPTURE_TOTAL_CHUNKS);
            goto cleanup;
        }
        if (h.magic != XG10_MAGIC || h.version != XG10_VERSION) {
            fprintf(stderr, "[ERR] Invalid XG10 header during capture (magic=0x%08x ver=%u)\n",
                    h.magic, h.version);
            goto cleanup;
        }
        total_wire_bytes += (uint64_t)sizeof(h) + (uint64_t)h.payload_len;

        if (h.msg_type == MSG_HELLO_TELEMETRY) {
            if (h.payload_len == sizeof(xg10_telemetry_t)) {
                xg10_telemetry_t t;
                rr = recv_exact_deadline(cli, &t, sizeof(t), deadline_us);
                if (rr <= 0) {
                    fprintf(stderr, "[ERR] Failed reading interleaved HELLO_TELEMETRY (rr=%d)\n", rr);
                    goto cleanup;
                }
                print_telemetry(h.seq, &t);
            } else if (h.payload_len <= MAX_SKIP_PAYLOAD) {
                if (h.payload_len > 0 && recv_exact_deadline(cli, skip_buf, h.payload_len, deadline_us) <= 0) {
                    fprintf(stderr, "[ERR] Failed skipping HELLO_TELEMETRY payload\n");
                    goto cleanup;
                }
                printf("[SKIP] Interleaved HELLO_TELEMETRY with unexpected len=%u\n", h.payload_len);
                fflush(stdout);
            } else {
                fprintf(stderr, "[ERR] Oversized HELLO_TELEMETRY payload: %u\n", h.payload_len);
                goto cleanup;
            }
        } else if (h.msg_type == MSG_CAPTURE_DATA) {
            if (h.seq != req_seq) {
                fprintf(stderr, "[ERR] CAPTURE_DATA seq mismatch: got %u expected %u\n", h.seq, req_seq);
                goto cleanup;
            }
            if (h.payload_len != CAPTURE_CHUNK_PAYLOAD_BYTES) {
                fprintf(stderr, "[ERR] CAPTURE_DATA payload_len mismatch: got %u expected %u\n",
                        h.payload_len, CAPTURE_CHUNK_PAYLOAD_BYTES);
                goto cleanup;
            }
            xg10_capture_chunk_t ch;
            rr = recv_exact_deadline(cli, &ch, sizeof(ch), deadline_us);
            if (rr <= 0) {
                fprintf(stderr, "[ERR] Failed reading CAPTURE_DATA chunk header (rr=%d)\n", rr);
                goto cleanup;
            }
            if (expected_idx >= CAPTURE_TOTAL_CHUNKS || ch.chunk_idx != (uint16_t)expected_idx) {
                fprintf(stderr, "[ERR] CAPTURE_DATA chunk_idx mismatch: got %u expected %u\n",
                        ch.chunk_idx, expected_idx);
                goto cleanup;
            }
            if (ch.chunk_rows != CAPTURE_CHUNK_ROWS) {
                fprintf(stderr, "[ERR] CAPTURE_DATA chunk_rows mismatch: got %u expected %u (chunk=%u)\n",
                        ch.chunk_rows, CAPTURE_CHUNK_ROWS, ch.chunk_idx);
                goto cleanup;
            }
            if (ch.chunk_y != (uint16_t)(ch.chunk_idx * CAPTURE_CHUNK_ROWS)) {
                fprintf(stderr, "[ERR] CAPTURE_DATA chunk_y mismatch: got %u expected %u (chunk=%u)\n",
                        ch.chunk_y, (unsigned)(ch.chunk_idx * CAPTURE_CHUNK_ROWS), ch.chunk_idx);
                goto cleanup;
            }
            uint8_t *dst = fb + (size_t)ch.chunk_idx * CAPTURE_CHUNK_PIX_BYTES;
            rr = recv_exact_deadline(cli, dst, CAPTURE_CHUNK_PIX_BYTES, deadline_us);
            if (rr <= 0) {
                fprintf(stderr, "[ERR] Failed reading CAPTURE_DATA pixels (chunk=%u rr=%d)\n", ch.chunk_idx, rr);
                goto cleanup;
            }
            if ((ch.flags & CAPTURE_FLAG_REFRESHED) != 0U) {
                refreshed_chunks++;
            }
            expected_idx++;
        } else if (h.msg_type == MSG_ACK) {
            if (h.payload_len != sizeof(xg10_ack_t)) {
                fprintf(stderr, "[ERR] Unexpected ACK payload_len=%u (expected %u)\n",
                        h.payload_len, (unsigned)sizeof(xg10_ack_t));
                goto cleanup;
            }
            xg10_ack_t a;
            rr = recv_exact_deadline(cli, &a, sizeof(a), deadline_us);
            if (rr <= 0) {
                fprintf(stderr, "[ERR] Failed reading ACK payload (rr=%d)\n", rr);
                goto cleanup;
            }
            printf("[ACK]  seq=%u req=0x%02x err=%u free=%.2fMB(%u) min=%.2fMB ticks=%u\n",
                   h.seq, a.req_type, a.err_code, a.free_heap / 1048576.0, a.free_heap,
                   a.min_ever_heap / 1048576.0, a.uptime_ticks);
            fflush(stdout);
            if (h.seq == req_seq && a.req_type == MSG_CAPTURE_REQ) {
                if (a.err_code != ERR_OK) {
                    fprintf(stderr, "[ERR] CAPTURE_REQ failed with err_code=%u (received %u/%u chunks)\n",
                            a.err_code, expected_idx, CAPTURE_TOTAL_CHUNKS);
                    goto cleanup;
                }
                if (expected_idx != CAPTURE_TOTAL_CHUNKS) {
                    fprintf(stderr, "[ERR] Incomplete capture at terminal ACK: got %u/%u chunks\n",
                            expected_idx, CAPTURE_TOTAL_CHUNKS);
                    goto cleanup;
                }
                got_done_ack = 1;
            }
        } else {
            if (h.payload_len > MAX_SKIP_PAYLOAD) {
                fprintf(stderr, "[ERR] Oversized unknown frame during capture (type=0x%02x len=%u)\n",
                        h.msg_type, h.payload_len);
                goto cleanup;
            }
            if (h.payload_len > 0 && recv_exact_deadline(cli, skip_buf, h.payload_len, deadline_us) <= 0) {
                fprintf(stderr, "[ERR] Failed skipping unknown frame payload (type=0x%02x)\n", h.msg_type);
                goto cleanup;
            }
            printf("[SKIP] Unknown frame type=0x%02x seq=%u len=%u\n", h.msg_type, h.seq, h.payload_len);
            fflush(stdout);
        }
    }

    uint64_t t_end = now_us();
    uint64_t dt_us = (t_end > t_req_start) ? (t_end - t_req_start) : 1ULL;
    double elapsed_ms = (double)dt_us / 1000.0;
    double elapsed_s = (double)dt_us / 1000000.0;
    double pix_mbps = ((double)CAPTURE_FB_BYTES / 1048576.0) / elapsed_s;
    double wire_mbps = ((double)total_wire_bytes / 1048576.0) / elapsed_s;

    /* 3. Compute alpha transparency stats (BGRA memory order: byte 3 is A) */
    uint32_t total_pixels = CAPTURE_W * CAPTURE_H;
    uint32_t alpha_zero = 0;
    uint32_t alpha_partial = 0;
    for (uint32_t i = 0; i < total_pixels; i++) {
        uint8_t a = fb[(size_t)i * 4U + 3U];
        if (a == 0U) {
            alpha_zero++;
        } else if (a < 255U) {
            alpha_partial++;
        }
    }

    /* 4. Write requested outputs */
    if (write_tga_bgra32(out_tga, fb, CAPTURE_W, CAPTURE_H) < 0) {
        goto cleanup;
    }
    printf("[SAVE] TGA BGRA32: %s (%u bytes)\n", out_tga, (unsigned)(18U + CAPTURE_FB_BYTES));

    if (out_ppm && *out_ppm) {
        if (write_ppm_rgb24(out_ppm, fb, CAPTURE_W, CAPTURE_H) < 0) {
            goto cleanup;
        }
        printf("[SAVE] PPM RGB24:  %s\n", out_ppm);
    }

    if (out_raw && *out_raw) {
        if (write_raw_bgra(out_raw, fb, CAPTURE_FB_BYTES) < 0) {
            goto cleanup;
        }
        printf("[SAVE] RAW BGRA:   %s (%u bytes)\n", out_raw, CAPTURE_FB_BYTES);
    }

    printf("[DONE] %ux%u | chunks=%u/%u | time=%.1fms | pix=%.2fMB/s | wire=%.2fMB/s | "
           "alpha0=%u (%.2f%%) alpha_mid=%u | refreshed_chunks=%u\n",
           CAPTURE_W, CAPTURE_H, expected_idx, CAPTURE_TOTAL_CHUNKS, elapsed_ms, pix_mbps, wire_mbps,
           alpha_zero, (double)alpha_zero * 100.0 / (double)total_pixels, alpha_partial, refreshed_chunks);
    if (refreshed_chunks > 0U) {
        printf("[WARN] %u/%u chunks reported CAPTURE_FLAG_REFRESHED (0x0001): "
               "AWTK pushed during non-atomic read; dynamic regions may show tearing.\n",
               refreshed_chunks, CAPTURE_TOTAL_CHUNKS);
    }
    fflush(stdout);
    rc = 0;

cleanup:
    free(fb);
    close(cli);
    close(srv);
    return rc;
}
