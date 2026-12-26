/*
 * F510S Head Unit (Android arm64) TCP 10011 Live Vehicle Telemetry Receiver & Diff Probe
 *
 * Listens on 0.0.0.0:10011 for F510S V1.12 veh10011_task (192.168.2.100 -> 192.168.2.99:10011).
 * Prints decoded vehicle signals (speed, gear, SOC, range, power, ODO/Trip, TPMS, doors/lamps,
 * clock, MCU version) plus live byte-level diff on every change (<= 20 Hz) and 1s heartbeat.
 *
 * Usage:
 *   host_veh_10011 [--port 10011] [--seconds 0] [--dump-init]
 */

#include <arpa/inet.h>
#include <ctype.h>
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

#define XG10_MAGIC        0x30314758U
#define MSG_VEHICLE_STATE 0x02U
#define VEH_PKT10_LEN     112U
#define VEH_PKT11_LEN     56U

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
    uint32_t uptime_ticks;
    uint32_t seq_changes;
    uint8_t  allow_disp;
    uint8_t  cur_page;
    uint8_t  disp_mode;
    uint8_t  flags;
    uint16_t pkt10_len;
    uint16_t pkt11_len;
    uint8_t  pkt10[VEH_PKT10_LEN];
    uint8_t  pkt11[VEH_PKT11_LEN];
} xg10_vehicle_t;

static volatile sig_atomic_t g_stop = 0;
static void on_sig(int s) { (void)s; g_stop = 1; }

static uint64_t now_ms(void) {
    struct timeval tv;
    gettimeofday(&tv, NULL);
    return (uint64_t)tv.tv_sec * 1000ULL + (uint64_t)(tv.tv_usec / 1000);
}

static uint16_t rd_u16(const uint8_t *p, size_t off) {
    return (uint16_t)p[off] | ((uint16_t)p[off + 1] << 8);
}

static uint32_t rd_u32(const uint8_t *p, size_t off) {
    return (uint32_t)p[off] | ((uint32_t)p[off + 1] << 8) |
           ((uint32_t)p[off + 2] << 16) | ((uint32_t)p[off + 3] << 24);
}

static int recv_exact(int fd, void *buf, size_t len, int timeout_ms) {
    uint8_t *p = (uint8_t *)buf;
    size_t off = 0;
    while (off < len && !g_stop) {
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
        if (sr == 0) return 0;
        ssize_t r = recv(fd, p + off, len - off, 0);
        if (r <= 0) return -1;
        off += (size_t)r;
    }
    return g_stop ? -1 : 1;
}

static void dump_hex(const char *tag, const uint8_t *b, size_t n) {
    printf("[%s %zuB]\n", tag, n);
    for (size_t i = 0; i < n; i += 16) {
        printf("  +0x%02zx:", i);
        for (size_t j = 0; j < 16 && i + j < n; j++) {
            printf(" %02x", b[i + j]);
        }
        printf("  |");
        for (size_t j = 0; j < 16 && i + j < n; j++) {
            uint8_t c = b[i + j];
            putchar((c >= 32 && c < 127) ? (int)c : '.');
        }
        printf("|\n");
    }
}

static void print_decoded(const xg10_hdr_t *h, const xg10_vehicle_t *v) {
    const uint8_t *p10 = v->pkt10;
    const uint8_t *p11 = v->pkt11;
    uint8_t  vtype    = p10[0x01];
    uint32_t doors    = rd_u32(p10, 0x10);
    uint32_t odo      = rd_u32(p10, 0x14);
    uint32_t trip10   = rd_u32(p10, 0x18);
    uint16_t speed    = rd_u16(p10, 0x1C);
    /* pkt10[+0x20]: 0.1 kW/LSB, biased by 1020 (102.0 kW). */
    int32_t  pwr_deci_kw = (int32_t)(rd_u16(p10, 0x20) & 0x7FFFU) - 1020;
    double   pwr_kw      = (double)pwr_deci_kw / 10.0;
    uint16_t bat_rng  = rd_u16(p10, 0x26);
    uint8_t  soc      = p10[0x2A];
    uint16_t fuel_rng = rd_u16(p10, 0x38);
    uint8_t  fuel_bar = p10[0x3A];
    uint8_t  drv_mode = p10[0x3B];
    uint8_t  gear     = p10[0x3C];
    int      pwr_pct  = (int)p10[0x3E] - 100;
    uint8_t  tp_lf    = p10[0x4A], tp_rf = p10[0x4B], tp_lr = p10[0x4C], tp_rr = p10[0x4D];
    uint8_t  hh       = p11[0x08], mm = p11[0x09], ss = p11[0x0A];
    uint32_t hev_odo  = rd_u32(p11, 0x2C);
    uint8_t  theme    = p10[0x68] & 0x3FU;
    char     gch      = (gear >= 32 && gear < 127) ? (char)gear : '?';
    static const char *const kDispNames[] = {"OEM", "SPLASH", "FULL", "PIP", "HUD"};
    const char *dname = (v->disp_mode < 5) ? kDispNames[v->disp_mode] : "?";

    printf("[VEH #%u fl=0x%02x chg=%u t=%u] type=%s theme=%s spd=%ukm/h gear=%c(0x%02x) drv=%u pwr=%+.1fkW(%+d%%) "
           "SOC=%u%% batRng=%ukm fuelBar=%u fuelRng=%ukm ODO=%ukm Trip=%.1fkm "
           "TPMS=[%u,%u,%u,%u]kPa doors=0x%08x clk=%02u:%02u:%02u hevOdo=%u page=%u allow=%u disp=%u(%s)\n",
           h->seq, v->flags, v->seq_changes, v->uptime_ticks,
           (vtype == 0) ? "EV" : ((vtype == 1) ? "PHEV" : "?"),
           (theme == 1) ? "DARK" : "LIGHT",
           speed, gch, gear, drv_mode, pwr_kw, pwr_pct,
           soc, bat_rng, fuel_bar, fuel_rng, odo, trip10 / 10.0,
           (tp_lf * 137U + 50U) / 100U, (tp_rf * 137U + 50U) / 100U,
           (tp_lr * 137U + 50U) / 100U, (tp_rr * 137U + 50U) / 100U,
           doors, hh, mm, ss, hev_odo,
           v->cur_page, v->allow_disp, v->disp_mode, dname);
}

static void print_diff(const char *tag, const uint8_t *prev, const uint8_t *cur, size_t n) {
    int any = 0;
    for (size_t i = 0; i < n; i++) {
        if (prev[i] != cur[i]) {
            if (!any) {
                printf("  [DIFF %s]", tag);
                any = 1;
            }
            printf(" +0x%02zx:%02x->%02x(xor=%02x)", i, prev[i], cur[i], (unsigned)(prev[i] ^ cur[i]));
        }
    }
    if (any) printf("\n");
}

int main(int argc, char **argv) {
    int port = 10011;
    int seconds = 0;
    int dump_init = 1;

    for (int i = 1; i < argc; i++) {
        if (strcmp(argv[i], "--port") == 0 && i + 1 < argc) port = atoi(argv[++i]);
        else if (strcmp(argv[i], "--seconds") == 0 && i + 1 < argc) seconds = atoi(argv[++i]);
        else if (strcmp(argv[i], "--no-dump") == 0) dump_init = 0;
    }

    signal(SIGINT, on_sig);
    signal(SIGTERM, on_sig);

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
    printf("[VEH-WAIT] Listening on 0.0.0.0:%d for F510S cluster vehicle telemetry...\n", port);
    fflush(stdout);

    uint64_t deadline = (seconds > 0) ? (now_ms() + (uint64_t)seconds * 1000ULL) : UINT64_MAX;
    while (!g_stop && now_ms() < deadline) {
        fd_set rfds;
        FD_ZERO(&rfds);
        FD_SET(srv, &rfds);
        struct timeval tv = {0, 500000};
        int sr = select(srv + 1, &rfds, NULL, NULL, &tv);
        if (sr <= 0) continue;

        struct sockaddr_in peer;
        socklen_t plen = sizeof(peer);
        int cli = accept(srv, (struct sockaddr *)&peer, &plen);
        if (cli < 0) continue;
        setsockopt(cli, IPPROTO_TCP, TCP_NODELAY, &one, sizeof(one));
        printf("[VEH-CONN] Connected from %s:%u\n", inet_ntoa(peer.sin_addr), ntohs(peer.sin_port));
        fflush(stdout);

        uint8_t prev10[VEH_PKT10_LEN];
        uint8_t prev11[VEH_PKT11_LEN];
        int has_prev = 0;

        while (!g_stop && now_ms() < deadline) {
            xg10_hdr_t h;
            int r = recv_exact(cli, &h, sizeof(h), 500);
            if (r == 0) continue;
            if (r < 0) break;
            if (h.magic != XG10_MAGIC || h.payload_len > 2048) break;
            uint8_t body[2048];
            if (h.payload_len > 0) {
                if (recv_exact(cli, body, h.payload_len, 1000) <= 0) break;
            }
            if (h.msg_type == MSG_VEHICLE_STATE && h.payload_len == sizeof(xg10_vehicle_t)) {
                xg10_vehicle_t v;
                memcpy(&v, body, sizeof(v));
                print_decoded(&h, &v);
                if (!has_prev) {
                    if (dump_init) {
                        dump_hex("INIT pkt10 @0x2207DF78", v.pkt10, VEH_PKT10_LEN);
                        dump_hex("INIT pkt11 @0x2207E4AC", v.pkt11, VEH_PKT11_LEN);
                    }
                    has_prev = 1;
                } else {
                    print_diff("pkt10", prev10, v.pkt10, VEH_PKT10_LEN);
                    print_diff("pkt11", prev11, v.pkt11, VEH_PKT11_LEN);
                }
                memcpy(prev10, v.pkt10, VEH_PKT10_LEN);
                memcpy(prev11, v.pkt11, VEH_PKT11_LEN);
                fflush(stdout);
            }
        }
        close(cli);
        if (!g_stop && now_ms() < deadline) {
            printf("[VEH-CONN] Disconnected; waiting for reconnect...\n");
            fflush(stdout);
        }
    }

    close(srv);
    return 0;
}
