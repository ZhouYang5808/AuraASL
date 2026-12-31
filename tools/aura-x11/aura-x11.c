/*
 * aura-x11 —— AuraASL 图形应用桥（1.35）
 *
 * 把 Xvfb 虚拟显示里的 Linux 图形程序（VS Code 等）投到 AuraASL 桌面的“外部像素窗口”：
 *   - 连接本机 x11vnc 的 RFB(VNC) 端口，只请求 Raw 编码；
 *     收到 FramebufferUpdate 后把 RGBA 像素按 256×256 分块，用显示服务的
 *     PIXELRECT 局部更新推给桌面（避免整帧 base64 + Binder 大事务超限）；
 *   - 从显示服务读 INPUT 事件（指针 0/1/2、按键 3），转成 RFB PointerEvent / KeyEvent：
 *     单个字符按 Unicode keysym、键名（Enter/Backspace/Left…）按 X keysym、
 *     Ctrl+X / Alt+X 组合键按“修饰键按下 → 键 → 修饰键抬起”发送；
 *   - 桌面点窗口 ×（收到 CLOSED）或任一端断开时退出，由 aura-gui 脚本负责收尾。
 *
 * 不依赖 Android API，可以在宿主 Linux 上编译跑协议单测（tools/aura-x11/test_bridge.py）。
 *
 * 用法：
 *   aura-x11 --vnc-port <端口> --width <宽> --height <高> [--title <标题>]
 *            [--name <客户端名>] [--timeout <秒>] [-p <显示服务端口>]
 */
#define _GNU_SOURCE
#include <arpa/inet.h>
#include <errno.h>
#include <fcntl.h>
#include <netinet/in.h>
#include <netinet/tcp.h>
#include <poll.h>
#include <signal.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <strings.h>
#include <sys/socket.h>
#include <sys/stat.h>
#include <sys/time.h>
#include <time.h>
#include <unistd.h>

#define MAX_FRAME_PIXELS 2000000L
#define TILE 256

static int g_aura_fd = -1;
static int g_vnc_fd = -1;
static int g_win_id = 0;
static int g_w = 0, g_h = 0;          /* 桌面窗口（客户像素）尺寸 */
static int g_screen_w = 0, g_screen_h = 0;   /* Xvfb 实际屏幕尺寸（ServerInit） */
static int g_buttons = 0;             /* 当前按下的鼠标键掩码（RFB button-mask） */
static int g_running = 1;

static unsigned char *g_rect = NULL;
static size_t g_rect_cap = 0;
static unsigned char *g_tile = NULL;
static size_t g_tile_cap = 0;
static char *g_b64 = NULL;
static size_t g_b64_cap = 0;

/* ---------------- 通用 ---------------- */

static int write_all(int fd, const void *buf, size_t n) {
    const unsigned char *p = (const unsigned char *) buf;
    while (n > 0) {
        ssize_t w = write(fd, p, n);
        if (w < 0) {
            if (errno == EINTR) continue;
            return -1;
        }
        if (w == 0) return -1;
        p += (size_t) w;
        n -= (size_t) w;
    }
    return 0;
}

static int read_full(int fd, void *buf, size_t n) {
    unsigned char *p = (unsigned char *) buf;
    while (n > 0) {
        ssize_t r = read(fd, p, n);
        if (r < 0) {
            if (errno == EINTR) continue;
            return -1;
        }
        if (r == 0) return -1;
        p += (size_t) r;
        n -= (size_t) r;
    }
    return 0;
}

static void sleep_ms(int ms) {
    struct timespec ts;
    ts.tv_sec = ms / 1000;
    ts.tv_nsec = (long) (ms % 1000) * 1000000L;
    while (nanosleep(&ts, &ts) != 0 && errno == EINTR) {
    }
}

static int connect_local(int port) {
    int fd = socket(AF_INET, SOCK_STREAM, 0);
    if (fd < 0) return -1;
    int one = 1;
    setsockopt(fd, IPPROTO_TCP, TCP_NODELAY, &one, sizeof(one));
    struct sockaddr_in a;
    memset(&a, 0, sizeof(a));
    a.sin_family = AF_INET;
    a.sin_port = htons((uint16_t) port);
    a.sin_addr.s_addr = htonl(INADDR_LOOPBACK);
    if (connect(fd, (struct sockaddr *) &a, sizeof(a)) != 0) {
        close(fd);
        return -1;
    }
    return fd;
}

static void ensure_buf(unsigned char **buf, size_t *cap, size_t need) {
    if (*cap >= need) return;
    size_t n = *cap ? *cap : 4096;
    while (n < need) n *= 2;
    unsigned char *nb = (unsigned char *) realloc(*buf, n);
    if (!nb) {
        fprintf(stderr, "aura-x11: 内存不足（需要 %zu 字节）\n", n);
        exit(1);
    }
    *buf = nb;
    *cap = n;
}

static int be16(const unsigned char *p) {
    return ((int) p[0] << 8) | (int) p[1];
}

static uint32_t be32(const unsigned char *p) {
    return ((uint32_t) p[0] << 24) | ((uint32_t) p[1] << 16) | ((uint32_t) p[2] << 8) | (uint32_t) p[3];
}

/* ---------------- base64 ---------------- */

static const char B64T[] = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/";

static size_t b64_encode(const unsigned char *in, size_t n, char *out) {
    size_t i = 0, j = 0;
    while (i + 3 <= n) {
        uint32_t v = ((uint32_t) in[i] << 16) | ((uint32_t) in[i + 1] << 8) | in[i + 2];
        out[j++] = B64T[(v >> 18) & 63];
        out[j++] = B64T[(v >> 12) & 63];
        out[j++] = B64T[(v >> 6) & 63];
        out[j++] = B64T[v & 63];
        i += 3;
    }
    if (i < n) {
        uint32_t v = (uint32_t) in[i] << 16;
        if (i + 1 < n) v |= (uint32_t) in[i + 1] << 8;
        out[j++] = B64T[(v >> 18) & 63];
        out[j++] = B64T[(v >> 12) & 63];
        out[j++] = (i + 1 < n) ? B64T[(v >> 6) & 63] : '=';
        out[j++] = '=';
    }
    out[j] = 0;
    return j;
}

static int b64_val(int c) {
    if (c >= 'A' && c <= 'Z') return c - 'A';
    if (c >= 'a' && c <= 'z') return c - 'a' + 26;
    if (c >= '0' && c <= '9') return c - '0' + 52;
    if (c == '+') return 62;
    if (c == '/') return 63;
    return -1;
}

/* 解码到 out（上限 outcap-1 字节），返回字节数；非法输入返回 -1 */
static int b64_decode(const char *in, char *out, size_t outcap) {
    size_t n = 0;
    int acc = 0, bits = 0;
    for (const char *p = in; *p; p++) {
        int c = (unsigned char) *p;
        if (c == '=') break;
        if (c == '\r' || c == '\n' || c == ' ') continue;
        int v = b64_val(c);
        if (v < 0) return -1;
        acc = (acc << 6) | v;
        bits += 6;
        if (bits >= 8) {
            bits -= 8;
            if (n + 1 >= outcap) return -1;
            out[n++] = (char) ((acc >> bits) & 0xFF);
        }
    }
    out[n] = 0;
    return (int) n;
}

/* ---------------- AuraASL 显示服务协议 ---------------- */

static int read_port_file(const char *path) {
    int fd = open(path, O_RDONLY);
    if (fd < 0) return 0;
    char b[32];
    ssize_t n = read(fd, b, sizeof(b) - 1);
    close(fd);
    if (n <= 0) return 0;
    b[n] = 0;
    return atoi(b);
}

static int resolve_display_port(int opt_port) {
    if (opt_port > 0) return opt_port;
    const char *env = getenv("AURA_DISPLAY_PORT");
    if (env && *env) return atoi(env);
    const char *files[] = {
            "/run/aura/display.port",
            "/tmp/.aura-display-port",
            "/tmp/aura-display.port",
    };
    for (size_t i = 0; i < sizeof(files) / sizeof(files[0]); i++) {
        int p = read_port_file(files[i]);
        if (p > 0) return p;
    }
    return 0;
}

static int aura_send(const char *line) {
    if (write_all(g_aura_fd, line, strlen(line)) != 0) return -1;
    return write_all(g_aura_fd, "\n", 1);
}

/* 握手阶段逐字节读一行（短应答），不含 \r\n；连接断开返回 -1 */
static int aura_read_line_blocking(char *buf, size_t cap) {
    size_t n = 0;
    for (;;) {
        char c;
        ssize_t r = read(g_aura_fd, &c, 1);
        if (r <= 0) {
            if (r < 0 && errno == EINTR) continue;
            return -1;
        }
        if (c == '\n') {
            if (n > 0 && buf[n - 1] == '\r') n--;
            buf[n] = 0;
            return (int) n;
        }
        if (n + 1 < cap) buf[n++] = c;
    }
}

/* ---------------- RFB / VNC 客户端 ---------------- */

static int rfb_write_pointer(int mask, int x, int y) {
    unsigned char m[6];
    if (x < 0) x = 0;
    if (y < 0) y = 0;
    if (x > 65535) x = 65535;
    if (y > 65535) y = 65535;
    m[0] = 5;
    m[1] = (unsigned char) (mask & 0xFF);
    m[2] = (unsigned char) (x >> 8);
    m[3] = (unsigned char) (x & 0xFF);
    m[4] = (unsigned char) (y >> 8);
    m[5] = (unsigned char) (y & 0xFF);
    return write_all(g_vnc_fd, m, sizeof(m));
}

static int rfb_write_key(int down, uint32_t keysym) {
    unsigned char m[8];
    m[0] = 4;
    m[1] = (unsigned char) (down ? 1 : 0);
    m[2] = 0;
    m[3] = 0;
    m[4] = (unsigned char) (keysym >> 24);
    m[5] = (unsigned char) ((keysym >> 16) & 0xFF);
    m[6] = (unsigned char) ((keysym >> 8) & 0xFF);
    m[7] = (unsigned char) (keysym & 0xFF);
    return write_all(g_vnc_fd, m, sizeof(m));
}

static int rfb_request_update(int incremental) {
    unsigned char m[10];
    m[0] = 3;
    m[1] = (unsigned char) (incremental ? 1 : 0);
    m[2] = 0;
    m[3] = 0;
    m[4] = 0;
    m[5] = 0;
    m[6] = (unsigned char) (g_screen_w >> 8);
    m[7] = (unsigned char) (g_screen_w & 0xFF);
    m[8] = (unsigned char) (g_screen_h >> 8);
    m[9] = (unsigned char) (g_screen_h & 0xFF);
    return write_all(g_vnc_fd, m, sizeof(m));
}

/* RFB 握手：版本协商 → 无密码认证 → ClientInit → ServerInit → 设像素格式 / 仅 Raw 编码 / 请求整屏 */
static int rfb_handshake(int fd) {
    char ver[16];
    if (read_full(fd, ver, 12) != 0) return -1;
    ver[12] = 0;
    int maj = 0, min = 0;
    if (sscanf(ver, "RFB %3d.%3d", &maj, &min) != 2 || maj != 3 || min < 3) {
        fprintf(stderr, "aura-x11: 无法识别的 RFB 版本：%s\n", ver);
        return -1;
    }
    int use8 = min >= 8;
    const char *reply = use8 ? "RFB 003.008\n" : "RFB 003.003\n";
    if (write_all(fd, reply, 12) != 0) return -1;

    if (use8) {
        unsigned char n = 0;
        if (read_full(fd, &n, 1) != 0) return -1;
        if (n == 0) {
            unsigned char lb[4];
            if (read_full(fd, lb, 4) == 0) {
                uint32_t l = be32(lb);
                if (l > 4096) l = 4096;
                char reason[4097];
                if (l > 0 && read_full(fd, reason, l) == 0) {
                    reason[l] = 0;
                    fprintf(stderr, "aura-x11: x11vnc 拒绝连接：%s\n", reason);
                }
            }
            return -1;
        }
        unsigned char types[255];
        if (read_full(fd, types, n) != 0) return -1;
        int has_none = 0;
        for (int i = 0; i < n; i++) if (types[i] == 1) has_none = 1;
        if (!has_none) {
            fprintf(stderr, "aura-x11: x11vnc 要求密码认证（请用 -nopw 启动）\n");
            return -1;
        }
        unsigned char pick = 1;
        if (write_all(fd, &pick, 1) != 0) return -1;
        unsigned char res[4];
        if (read_full(fd, res, 4) != 0) return -1;
        if (be32(res) != 0) {
            fprintf(stderr, "aura-x11: RFB 认证失败（code=%u）\n", be32(res));
            return -1;
        }
    } else {
        unsigned char sec[4];
        if (read_full(fd, sec, 4) != 0) return -1;
        if (be32(sec) != 1) {
            fprintf(stderr, "aura-x11: x11vnc 要求不支持的认证方式（%u）\n", be32(sec));
            return -1;
        }
    }

    unsigned char shared = 1;
    if (write_all(fd, &shared, 1) != 0) return -1;

    unsigned char si[24];
    if (read_full(fd, si, sizeof(si)) != 0) return -1;
    g_screen_w = be16(si);
    g_screen_h = be16(si + 2);
    uint32_t name_len = be32(si + 20);
    if (g_screen_w < 1 || g_screen_h < 1 || (long) g_screen_w * g_screen_h > MAX_FRAME_PIXELS) {
        fprintf(stderr, "aura-x11: x11vnc 屏幕尺寸异常（%dx%d）\n", g_screen_w, g_screen_h);
        return -1;
    }
    if (name_len > 0) {
        if (name_len > 4096) name_len = 4096;
        char *nm = (char *) malloc(name_len + 1);
        if (nm) {
            if (read_full(fd, nm, name_len) == 0) {
                nm[name_len] = 0;
                fprintf(stderr, "aura-x11: 已连接 VNC「%s」%dx%d\n", nm, g_screen_w, g_screen_h);
            } else {
                free(nm);
                return -1;
            }
            free(nm);
        }
    }
    if (g_screen_w != g_w || g_screen_h != g_h) {
        fprintf(stderr, "aura-x11: 提示：VNC 屏幕 %dx%d 与窗口 %dx%d 不一致，超出部分会被裁掉\n",
                g_screen_w, g_screen_h, g_w, g_h);
    }

    /* SetPixelFormat：32bpp / 24 深度 / 小端 / true-color，红 16 绿 8 蓝 0（内存序 B,G,R,X） */
    unsigned char spf[20];
    memset(spf, 0, sizeof(spf));
    spf[4] = 32;    /* bits-per-pixel */
    spf[5] = 24;    /* depth */
    spf[6] = 0;     /* big-endian-flag */
    spf[7] = 1;     /* true-colour-flag */
    spf[8] = 0; spf[9] = 255;     /* red-max */
    spf[10] = 0; spf[11] = 255;   /* green-max */
    spf[12] = 0; spf[13] = 255;   /* blue-max */
    spf[14] = 16;   /* red-shift */
    spf[15] = 8;    /* green-shift */
    spf[16] = 0;    /* blue-shift */
    if (write_all(fd, spf, sizeof(spf)) != 0) return -1;

    /* SetEncodings：只要 Raw(0) */
    unsigned char se[8];
    se[0] = 2; se[1] = 0;
    se[2] = 0; se[3] = 1;
    se[4] = 0; se[5] = 0; se[6] = 0; se[7] = 0;
    if (write_all(fd, se, sizeof(se)) != 0) return -1;

    return rfb_request_update(0);
}

/* ---------------- 像素转发：RFB Raw 矩形 → 分块 PIXELRECT ---------------- */

static int send_rect_to_aura(int rx, int ry, int rw, int rh, const unsigned char *raw) {
    /* 裁到窗口范围内（理论上 VNC 屏幕与窗口一致，不裁也不该越界） */
    int x0 = rx, y0 = ry, x1 = rx + rw, y1 = ry + rh;
    if (x0 < 0) x0 = 0;
    if (y0 < 0) y0 = 0;
    if (x1 > g_w) x1 = g_w;
    if (y1 > g_h) y1 = g_h;
    if (x1 <= x0 || y1 <= y0) return 0;

    for (int ty = y0; ty < y1; ty += TILE) {
        int th = y1 - ty;
        if (th > TILE) th = TILE;
        for (int tx = x0; tx < x1; tx += TILE) {
            int tw = x1 - tx;
            if (tw > TILE) tw = TILE;
            size_t bytes = (size_t) tw * (size_t) th * 4;
            ensure_buf(&g_tile, &g_tile_cap, bytes);
            ensure_buf((unsigned char **) &g_b64, &g_b64_cap, (bytes + 2) / 3 * 4 + 1);
            for (int row = 0; row < th; row++) {
                const unsigned char *s = raw + ((size_t) (ty - ry + row) * (size_t) rw + (size_t) (tx - rx)) * 4;
                unsigned char *d = g_tile + (size_t) row * (size_t) tw * 4;
                for (int col = 0; col < tw; col++, s += 4, d += 4) {
                    d[0] = s[2];   /* R */
                    d[1] = s[1];   /* G */
                    d[2] = s[0];   /* B */
                    d[3] = 255;
                }
            }
            size_t blen = b64_encode(g_tile, bytes, g_b64);
            char head[128];
            int hl = snprintf(head, sizeof(head), "PIXELRECT %d %d %d %d %d ", g_win_id, tx, ty, tw, th);
            if (hl <= 0) return -1;
            if (write_all(g_aura_fd, head, (size_t) hl) != 0) return -1;
            if (write_all(g_aura_fd, g_b64, blen) != 0) return -1;
            if (write_all(g_aura_fd, "\n", 1) != 0) return -1;
        }
    }
    return 0;
}

static int rfb_handle_message(int fd) {
    unsigned char type;
    if (read_full(fd, &type, 1) != 0) return -1;
    switch (type) {
        case 0: {   /* FramebufferUpdate */
            unsigned char hdr[3];
            if (read_full(fd, hdr, 3) != 0) return -1;
            int nrects = be16(hdr + 1);
            for (int i = 0; i < nrects; i++) {
                unsigned char rh[12];
                if (read_full(fd, rh, 12) != 0) return -1;
                int rx = be16(rh);
                int ry = be16(rh + 2);
                int rw = be16(rh + 4);
                int rhh = be16(rh + 6);
                uint32_t enc = be32(rh + 8);
                if (enc != 0) {
                    fprintf(stderr, "aura-x11: 收到未请求的编码 %u，无法继续\n", enc);
                    return -1;
                }
                if (rw < 1 || rhh < 1 || (long) rw * rhh > MAX_FRAME_PIXELS) {
                    fprintf(stderr, "aura-x11: 矩形尺寸异常（%dx%d）\n", rw, rhh);
                    return -1;
                }
                size_t bytes = (size_t) rw * (size_t) rhh * 4;
                ensure_buf(&g_rect, &g_rect_cap, bytes);
                if (read_full(fd, g_rect, bytes) != 0) return -1;
                if (send_rect_to_aura(rx, ry, rw, rhh, g_rect) != 0) return -1;
            }
            return rfb_request_update(1);
        }
        case 1: {   /* SetColourMapEntries */
            unsigned char cm[5];
            if (read_full(fd, cm, 5) != 0) return -1;
            int count = be16(cm + 3);
            for (int i = 0; i < count; i++) {
                unsigned char rgb[6];
                if (read_full(fd, rgb, 6) != 0) return -1;
            }
            return 0;
        }
        case 2:     /* Bell */
            return 0;
        case 3: {   /* ServerCutText */
            unsigned char ct[7];
            if (read_full(fd, ct, 7) != 0) return -1;
            uint32_t len = be32(ct + 3);
            if (len > (1u << 20)) return -1;
            for (uint32_t i = 0; i < len; i++) {
                unsigned char b;
                if (read_full(fd, &b, 1) != 0) return -1;
            }
            return 0;
        }
        default:
            fprintf(stderr, "aura-x11: 未知 RFB 消息类型 %u\n", (unsigned) type);
            return -1;
    }
}

/* ---------------- Aura INPUT → RFB 事件 ---------------- */

static uint32_t keysym_named(const char *s) {
    static const struct { const char *n; uint32_t k; } T[] = {
            {"Backspace", 0xff08}, {"BackSpace", 0xff08}, {"Delete", 0xffff}, {"Tab", 0xff09},
            {"Enter", 0xff0d}, {"Return", 0xff0d}, {"Escape", 0xff1b}, {"Left", 0xff51},
            {"Up", 0xff52}, {"Right", 0xff53}, {"Down", 0xff54}, {"Home", 0xff50},
            {"End", 0xff57}, {"PageUp", 0xff55}, {"PageDown", 0xff56}, {"Insert", 0xff63},
            {"Space", 0x20}, {"Ctrl", 0xffe3}, {"Alt", 0xffe9}, {"Shift", 0xffe1},
    };
    for (size_t i = 0; i < sizeof(T) / sizeof(T[0]); i++) {
        if (strcasecmp(s, T[i].n) == 0) return T[i].k;
    }
    return 0;
}

static uint32_t utf8_next(const unsigned char **pp) {
    const unsigned char *p = *pp;
    uint32_t cp;
    if (p[0] < 0x80) {
        cp = p[0];
        *pp = p + 1;
        return cp;
    }
    if ((p[0] & 0xE0) == 0xC0 && p[1]) {
        cp = ((uint32_t) (p[0] & 0x1F) << 6) | (uint32_t) (p[1] & 0x3F);
        *pp = p + 2;
        return cp;
    }
    if ((p[0] & 0xF0) == 0xE0 && p[1] && p[2]) {
        cp = ((uint32_t) (p[0] & 0x0F) << 12) | ((uint32_t) (p[1] & 0x3F) << 6) | (uint32_t) (p[2] & 0x3F);
        *pp = p + 3;
        return cp;
    }
    if ((p[0] & 0xF8) == 0xF0 && p[1] && p[2] && p[3]) {
        cp = ((uint32_t) (p[0] & 0x07) << 18) | ((uint32_t) (p[1] & 0x3F) << 12)
             | ((uint32_t) (p[2] & 0x3F) << 6) | (uint32_t) (p[3] & 0x3F);
        *pp = p + 4;
        return cp;
    }
    *pp = p + 1;
    return 0xFFFD;
}

static uint32_t keysym_for_char(uint32_t cp) {
    if (cp >= 0x20 && cp <= 0x7E) return cp;
    if (cp >= 0xA0 && cp <= 0xFF) return cp;
    return 0x01000000u | (cp & 0xFFFFFFu);
}

static void rfb_send_text(const char *s) {
    const unsigned char *p = (const unsigned char *) s;
    while (*p) {
        uint32_t cp = utf8_next(&p);
        uint32_t ks = keysym_for_char(cp);
        rfb_write_key(1, ks);
        rfb_write_key(0, ks);
    }
}

static void handle_key_token(const char *tok) {
    uint32_t mods[4];
    int nmods = 0;
    const char *p = tok;
    for (;;) {
        if (strncasecmp(p, "Ctrl+", 5) == 0) {
            if (nmods < 4) mods[nmods++] = 0xffe3;
            p += 5;
        } else if (strncasecmp(p, "Alt+", 4) == 0) {
            if (nmods < 4) mods[nmods++] = 0xffe9;
            p += 4;
        } else if (strncasecmp(p, "Shift+", 6) == 0) {
            if (nmods < 4) mods[nmods++] = 0xffe1;
            p += 6;
        } else {
            break;
        }
    }
    if (!*p) return;
    uint32_t named = keysym_named(p);
    if (named) {
        for (int i = 0; i < nmods; i++) rfb_write_key(1, mods[i]);
        rfb_write_key(1, named);
        rfb_write_key(0, named);
        for (int i = nmods - 1; i >= 0; i--) rfb_write_key(0, mods[i]);
        return;
    }
    if (nmods > 0) {
        /* 组合键：只取首字符，字母转小写，避免服务端再按 Shift 变成 Ctrl+Shift+X */
        const unsigned char *q = (const unsigned char *) p;
        uint32_t cp = utf8_next(&q);
        if (cp >= 'A' && cp <= 'Z') cp += 32;
        uint32_t ks = keysym_for_char(cp);
        for (int i = 0; i < nmods; i++) rfb_write_key(1, mods[i]);
        rfb_write_key(1, ks);
        rfb_write_key(0, ks);
        for (int i = nmods - 1; i >= 0; i--) rfb_write_key(0, mods[i]);
        return;
    }
    rfb_send_text(p);
}

/* 处理一行显示服务消息；返回 -1 表示窗口已关闭/连接断开，应退出 */
static int process_aura_line(const char *line) {
    if (strncmp(line, "INPUT ", 6) == 0) {
        int id = 0, type = -1, x = 0, y = 0;
        char b64[4096];
        b64[0] = 0;
        /* 指针事件的 text 字段为空，行尾可能只剩一个空格（base64("") 是空串） */
        int got = sscanf(line + 6, "%d %d %d %d %4095s", &id, &type, &x, &y, b64);
        if (got < 4) return 0;
        if (id != g_win_id) return 0;
        if (type == 0) {
            g_buttons = 1;
            if (rfb_write_pointer(g_buttons, x, y) != 0) return -1;
        } else if (type == 1) {
            if (rfb_write_pointer(g_buttons, x, y) != 0) return -1;
        } else if (type == 2) {
            g_buttons = 0;
            if (rfb_write_pointer(0, x, y) != 0) return -1;
        } else if (type == 3) {
            char text[2048];
            int n = b64_decode(b64, text, sizeof(text));
            if (n >= 0) handle_key_token(text);
        }
        return 0;
    }
    if (strncmp(line, "CLOSED ", 7) == 0) {
        int id = atoi(line + 7);
        if (id == g_win_id) return -1;
        return 0;
    }
    if (strncmp(line, "ERR ", 4) == 0) {
        fprintf(stderr, "aura-x11: 显示服务提示：%s\n", line);
        return 0;
    }
    /* OK / PONG 等应答：忽略 */
    return 0;
}

/* ---------------- main ---------------- */

static void usage(void) {
    printf("用法: aura-x11 --vnc-port <端口> --width <宽> --height <高> [--title <标题>]\n"
           "               [--name <客户端名>] [--timeout <秒>] [-p <显示服务端口>]\n"
           "\n"
           "把本机 x11vnc 的画面投到 AuraASL 桌面的外部像素窗口，并回传指针 / 键盘事件。\n"
           "一般由 aura-gui 启动：aura-gui code .\n");
}

int main(int argc, char **argv) {
    int vnc_port = 0, opt_port = 0, timeout_s = 20;
    const char *title = "图形应用";
    const char *name = "aura-gui";
    g_w = 1280;
    g_h = 800;

    for (int i = 1; i < argc; i++) {
        const char *a = argv[i];
        if (strcmp(a, "-h") == 0 || strcmp(a, "--help") == 0) {
            usage();
            return 0;
        } else if ((strcmp(a, "--vnc-port") == 0) && i + 1 < argc) {
            vnc_port = atoi(argv[++i]);
        } else if ((strcmp(a, "--width") == 0) && i + 1 < argc) {
            g_w = atoi(argv[++i]);
        } else if ((strcmp(a, "--height") == 0) && i + 1 < argc) {
            g_h = atoi(argv[++i]);
        } else if ((strcmp(a, "--title") == 0) && i + 1 < argc) {
            title = argv[++i];
        } else if ((strcmp(a, "--name") == 0) && i + 1 < argc) {
            name = argv[++i];
        } else if ((strcmp(a, "--timeout") == 0) && i + 1 < argc) {
            timeout_s = atoi(argv[++i]);
        } else if ((strcmp(a, "-p") == 0 || strcmp(a, "--port") == 0) && i + 1 < argc) {
            opt_port = atoi(argv[++i]);
        } else {
            fprintf(stderr, "aura-x11: 未知参数 %s\n", a);
            usage();
            return 2;
        }
    }
    if (vnc_port <= 0) {
        fprintf(stderr, "aura-x11: 缺少 --vnc-port\n");
        return 2;
    }
    if (g_w < 1 || g_h < 1 || (long) g_w * g_h > MAX_FRAME_PIXELS) {
        fprintf(stderr, "aura-x11: 窗口尺寸超出范围（1..%ld 像素）\n", MAX_FRAME_PIXELS);
        return 2;
    }
    if (timeout_s < 1) timeout_s = 1;

    signal(SIGPIPE, SIG_IGN);

    int aura_port = resolve_display_port(opt_port);
    if (aura_port <= 0) {
        fprintf(stderr, "aura-x11: 找不到显示服务端口（请先在手机上打开 AuraASL 桌面）\n");
        return 1;
    }
    g_aura_fd = connect_local(aura_port);
    if (g_aura_fd < 0) {
        fprintf(stderr, "aura-x11: 连接显示服务 127.0.0.1:%d 失败：%s\n", aura_port, strerror(errno));
        return 1;
    }

    char line[4096];
    char hello[256];
    snprintf(hello, sizeof(hello), "HELLO %s", name);
    if (aura_send(hello) != 0 || aura_read_line_blocking(line, sizeof(line)) < 0
        || strncmp(line, "OK ", 3) != 0) {
        fprintf(stderr, "aura-x11: 显示服务握手失败：%s\n", line);
        return 1;
    }

    /* 标题不能带换行（协议按行分隔） */
    char clean_title[512];
    size_t ti = 0;
    for (size_t i = 0; title[i] && ti + 1 < sizeof(clean_title); i++) {
        char c = title[i];
        clean_title[ti++] = (c == '\n' || c == '\r') ? ' ' : c;
    }
    clean_title[ti] = 0;

    snprintf(line, sizeof(line), "CREATE PIXELS %d %d %s", g_w, g_h, clean_title);
    if (aura_send(line) != 0 || aura_read_line_blocking(line, sizeof(line)) < 0) {
        fprintf(stderr, "aura-x11: 创建窗口无应答\n");
        return 1;
    }
    if (strncmp(line, "OK ", 3) != 0) {
        fprintf(stderr, "aura-x11: 创建窗口失败：%s\n", line + (strncmp(line, "ERR ", 4) == 0 ? 4 : 0));
        return 1;
    }
    g_win_id = atoi(line + 3);
    if (g_win_id <= 0) {
        fprintf(stderr, "aura-x11: 显示服务返回了无效窗口 id：%s\n", line);
        return 1;
    }

    /* 等 x11vnc 端口就绪（脚本里刚拉起，可能还要几百毫秒） */
    int waited = 0;
    for (;;) {
        g_vnc_fd = connect_local(vnc_port);
        if (g_vnc_fd >= 0) break;
        if (waited >= timeout_s * 1000) {
            fprintf(stderr, "aura-x11: 连接本机 VNC 127.0.0.1:%d 失败：%s\n", vnc_port, strerror(errno));
            return 1;
        }
        sleep_ms(100);
        waited += 100;
    }
    if (rfb_handshake(g_vnc_fd) != 0) {
        fprintf(stderr, "aura-x11: RFB 握手失败\n");
        return 1;
    }

    /* 处理显示服务发来的行（握手阶段可能已经缓冲了一点，逐行用 poll 读） */
    static char abuf[65536];
    size_t alen = 0;
    while (g_running) {
        struct pollfd pfds[2];
        pfds[0].fd = g_aura_fd;
        pfds[0].events = POLLIN;
        pfds[0].revents = 0;
        pfds[1].fd = g_vnc_fd;
        pfds[1].events = POLLIN;
        pfds[1].revents = 0;
        int r = poll(pfds, 2, 1000);
        if (r < 0) {
            if (errno == EINTR) continue;
            break;
        }
        if (r == 0) continue;

        if (pfds[0].revents & (POLLIN | POLLHUP | POLLERR)) {
            if (alen >= sizeof(abuf) - 1) {
                fprintf(stderr, "aura-x11: 显示服务消息过长\n");
                break;
            }
            ssize_t n = read(g_aura_fd, abuf + alen, sizeof(abuf) - 1 - alen);
            if (n <= 0) {
                if (n < 0 && errno == EINTR) continue;
                break;
            }
            alen += (size_t) n;
            abuf[alen] = 0;
            char *start = abuf;
            char *nl;
            int stop = 0;
            while ((nl = (char *) memchr(start, '\n', (size_t) (abuf + alen - start))) != NULL) {
                *nl = 0;
                size_t ll = (size_t) (nl - start);
                if (ll > 0 && start[ll - 1] == '\r') start[ll - 1] = 0;
                if (process_aura_line(start) != 0) {
                    stop = 1;
                    break;
                }
                start = nl + 1;
            }
            size_t used = (size_t) (start - abuf);
            if (used > 0) {
                memmove(abuf, start, alen - used);
                alen -= used;
            } else {
                alen = 0;
            }
            if (stop) break;
        }
        if (!g_running) break;

        if (pfds[1].revents & (POLLIN | POLLHUP | POLLERR)) {
            if (rfb_handle_message(g_vnc_fd) != 0) break;
        }
    }

    if (g_vnc_fd >= 0) close(g_vnc_fd);
    if (g_aura_fd >= 0) close(g_aura_fd);
    free(g_rect);
    free(g_tile);
    free(g_b64);
    return 0;
}
