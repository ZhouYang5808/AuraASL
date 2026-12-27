/*
 * aura-display —— rootfs 里的最小窗口协议客户端（静态链接，aarch64，bionic）
 *
 * 用法：
 *   aura-display text   [列数] [行数] [标题...]    开一个文本网格窗口（示例内容 + 打印输入事件）
 *   aura-display pixels [宽]   [高]   [标题...]    开一个像素窗口，推一帧测试图后持续打印输入事件
 *   aura-display listen                             只打印事件
 *   端口读取顺序：-p/--port <端口>、环境变量 AURA_DISPLAY_PORT、
 *                /run/aura/display.port、/tmp/.aura-display-port、/tmp/aura-display.port
 *
 * 协议见 core/src/main/java/com/auraasl/core/DisplayBridge.java。
 * 第三方程序（如将来的 VS Code 适配层）照这个文件里的 send_line/read_event 实现即可。
 */
#define _GNU_SOURCE
#include <errno.h>
#include <fcntl.h>
#include <signal.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/socket.h>
#include <sys/time.h>
#include <netinet/in.h>
#include <arpa/inet.h>
#include <unistd.h>

static int g_sock = -1;

static void on_sig(int sig) {
    (void) sig;
    /* 进程退出 → 核心读到 EOF，会自动把本连接创建的窗口从桌面清掉 */
    _exit(0);
}

/* ---------------- base64（标准编码，带填充） ---------------- */
static char *b64_encode(const unsigned char *in, size_t n) {
    static const char *T = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/";
    size_t out_n = ((n + 2) / 3) * 4;
    char *out = (char *) malloc(out_n + 1);
    if (!out) return NULL;
    size_t i = 0, j = 0;
    while (i + 3 <= n) {
        uint32_t v = ((uint32_t) in[i] << 16) | ((uint32_t) in[i + 1] << 8) | in[i + 2];
        out[j++] = T[(v >> 18) & 63];
        out[j++] = T[(v >> 12) & 63];
        out[j++] = T[(v >> 6) & 63];
        out[j++] = T[v & 63];
        i += 3;
    }
    if (i < n) {
        uint32_t v = (uint32_t) in[i] << 16;
        if (i + 1 < n) v |= (uint32_t) in[i + 1] << 8;
        out[j++] = T[(v >> 18) & 63];
        out[j++] = T[(v >> 12) & 63];
        out[j++] = (i + 1 < n) ? T[(v >> 6) & 63] : '=';
        out[j++] = '=';
    }
    out[j] = 0;
    return out;
}

static int write_all(const char *p, size_t n) {
    while (n > 0) {
        ssize_t w = write(g_sock, p, n);
        if (w <= 0) {
            if (w < 0 && errno == EINTR) continue;
            return -1;
        }
        p += w;
        n -= (size_t) w;
    }
    return 0;
}

static int send_line(const char *line) {
    if (write_all(line, strlen(line)) != 0) return -1;
    return write_all("\n", 1);
}

static int send_b64_cmd(const char *prefix, int id, const char *data, size_t n) {
    char *b = b64_encode((const unsigned char *) data, n);
    if (!b) return -1;
    char head[64];
    snprintf(head, sizeof(head), "%s %d ", prefix, id);
    int ok = write_all(head, strlen(head));
    if (ok == 0) ok = write_all(b, strlen(b));
    if (ok == 0) ok = write_all("\n", 1);
    free(b);
    return ok;
}

/* 读一行（不含 \r\n），返回长度；连接关闭返回 -1 */
static int read_line(char *buf, size_t cap) {
    size_t n = 0;
    for (;;) {
        char c;
        ssize_t r = read(g_sock, &c, 1);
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

/* 等待指定前缀的应答，期间把异步事件（INPUT/CLOSED）打印出来 */
static int wait_reply(char *buf, size_t cap, const char *want) {
    for (;;) {
        int n = read_line(buf, cap);
        if (n < 0) {
            fprintf(stderr, "aura-display: 与核心的连接已断开\n");
            return -1;
        }
        if (strncmp(buf, "INPUT ", 6) == 0 || strncmp(buf, "CLOSED ", 7) == 0) {
            printf("[event] %s\n", buf);
            fflush(stdout);
            continue;
        }
        if (strncmp(buf, want, strlen(want)) == 0) return n;
        fprintf(stderr, "aura-display: 核心返回 %s\n", buf);
        return -1;
    }
}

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

static int resolve_port(int argc, char **argv) {
    for (int i = 1; i + 1 < argc; i++) {
        if (strcmp(argv[i], "-p") == 0 || strcmp(argv[i], "--port") == 0) {
            return atoi(argv[i + 1]);
        }
    }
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

static int connect_core(int port) {
    int fd = socket(AF_INET, SOCK_STREAM, 0);
    if (fd < 0) {
        perror("socket");
        return -1;
    }
    struct sockaddr_in a;
    memset(&a, 0, sizeof(a));
    a.sin_family = AF_INET;
    a.sin_port = htons((uint16_t) port);
    a.sin_addr.s_addr = htonl(INADDR_LOOPBACK);
    if (connect(fd, (struct sockaddr *) &a, sizeof(a)) != 0) {
        fprintf(stderr, "aura-display: 连接 127.0.0.1:%d 失败: %s\n", port, strerror(errno));
        close(fd);
        return -1;
    }
    g_sock = fd;
    return fd;
}

static int create_window(const char *kind, int w, int h, const char *title, char *reply, size_t cap) {
    char line[1024];
    snprintf(line, sizeof(line), "CREATE %s %d %d %s", kind, w, h, title ? title : "");
    if (send_line(line) != 0) return -1;
    if (wait_reply(reply, cap, "OK ") < 0) return -1;
    return atoi(reply + 3);
}

static void print_events_forever(void) {
    char buf[65536];
    for (;;) {
        int n = read_line(buf, sizeof(buf));
        if (n < 0) {
            printf("[event] 连接已关闭\n");
            return;
        }
        if (strncmp(buf, "INPUT ", 6) == 0 || strncmp(buf, "CLOSED ", 7) == 0) {
            printf("[event] %s\n", buf);
            fflush(stdout);
        }
    }
}

static void run_demo_text(int cols, int rows, const char *title) {
    char reply[128];
    int id = create_window("TEXT", cols, rows, title, reply, sizeof(reply));
    if (id <= 0) return;
    printf("[aura-display] 已创建文本窗口 #%d（%dx%d），在桌面上点按窗口或键盘输入即可看到事件\n", id, cols, rows);
    char text[8192];
    int n = snprintf(text, sizeof(text),
                     "AuraASL Display Service · 文本网格示例\n"
                     "窗口 #%d   网格 %dx%d\n"
                     "----------------------------------------\n"
                     "这是 rootfs 里的 aura-display 客户端推送到桌面的文本。\n"
                     "桌面负责渲染，并把指针 / 键盘事件回传到这里：\n"
                     "  点按 → INPUT <id> 0|x|y\n"
                     "  按键 → INPUT <id> 3|键名\n"
                     "  关闭 → CLOSED <id>\n"
                     "Ctrl+C 退出本程序（会关闭窗口）\n",
                     id, cols, rows);
    if (n > 0 && send_b64_cmd("TEXT", id, text, (size_t) n) == 0) {
        if (wait_reply(reply, sizeof(reply), "OK") < 0) return;
    }
    print_events_forever();
}

static void run_demo_pixels(int w, int h, const char *title) {
    char reply[128];
    int id = create_window("PIXELS", w, h, title, reply, sizeof(reply));
    if (id <= 0) return;
    printf("[aura-display] 已创建像素窗口 #%d（%dx%d），推一帧测试图后等待事件\n", id, w, h);
    unsigned char *rgba = (unsigned char *) malloc((size_t) w * h * 4);
    if (!rgba) return;
    for (int y = 0; y < h; y++) {
        for (int x = 0; x < w; x++) {
            unsigned char *p = rgba + ((size_t) y * w + x) * 4;
            /* 渐变背景 + 上部彩条 + 边框，方便一眼确认缩放与坐标 */
            int bar = x < w / 4 ? 0 : (x < w / 2 ? 1 : (x < (w * 3) / 4 ? 2 : 3));
            if (y < h / 6) {
                p[0] = (unsigned char) (bar == 0 ? 233 : bar == 1 ? 60 : bar == 2 ? 80 : 240);
                p[1] = (unsigned char) (bar == 0 ? 84 : bar == 1 ? 200 : bar == 2 ? 90 : 200);
                p[2] = (unsigned char) (bar == 0 ? 32 : bar == 1 ? 120 : bar == 2 ? 230 : 80);
                p[3] = 255;
            } else if (x < 3 || y < 3 || x >= w - 3 || y >= h - 3) {
                p[0] = 255; p[1] = 255; p[2] = 255; p[3] = 255;
            } else {
                p[0] = (unsigned char) (x * 255 / (w > 1 ? w - 1 : 1));
                p[1] = (unsigned char) (y * 255 / (h > 1 ? h - 1 : 1));
                p[2] = 40;
                p[3] = 255;
            }
        }
    }
    if (send_b64_cmd("PIXELS", id, (const char *) rgba, (size_t) w * h * 4) != 0) {
        free(rgba);
        return;
    }
    free(rgba);
    if (wait_reply(reply, sizeof(reply), "OK") < 0) return;
    print_events_forever();
}

int main(int argc, char **argv) {
    /* 去掉 -p/--port 选项，剩下的位置参数从 argv[pos...] 取 */
    char *pos[64];
    int np = 0;
    for (int i = 1; i < argc && np < 64; i++) {
        if ((strcmp(argv[i], "-p") == 0 || strcmp(argv[i], "--port") == 0) && i + 1 < argc) {
            i++;
            continue;
        }
        pos[np++] = argv[i];
    }
    if (np < 1 || strcmp(pos[0], "-h") == 0 || strcmp(pos[0], "--help") == 0) {
        printf("用法: aura-display text [列数] [行数] [标题...]\n"
               "      aura-display pixels [宽] [高] [标题...]\n"
               "      aura-display listen\n"
               "      aura-display [-p 端口] <子命令>\n");
        return 0;
    }
    int port = resolve_port(argc, argv);
    if (port <= 0) {
        fprintf(stderr, "aura-display: 找不到显示端口（先打开 AuraASL 桌面）\n");
        return 1;
    }
    if (connect_core(port) < 0) return 1;
    signal(SIGINT, on_sig);
    signal(SIGTERM, on_sig);
    signal(SIGPIPE, SIG_IGN);

    char reply[128];
    if (send_line("HELLO aura-display") != 0) return 1;
    if (wait_reply(reply, sizeof(reply), "OK aura-display") < 0) return 1;

    const char *cmd = pos[0];
    if (strcmp(cmd, "text") == 0) {
        int cols = np > 1 ? atoi(pos[1]) : 56;
        int rows = np > 2 ? atoi(pos[2]) : 14;
        if (cols < 1) cols = 56;
        if (rows < 1) rows = 14;
        const char *title = np > 3 ? pos[3] : "aura-display 文本窗口";
        run_demo_text(cols, rows, title);
    } else if (strcmp(cmd, "pixels") == 0) {
        int w = np > 1 ? atoi(pos[1]) : 640;
        int h = np > 2 ? atoi(pos[2]) : 400;
        if (w < 1) w = 640;
        if (h < 1) h = 400;
        const char *title = np > 3 ? pos[3] : "aura-display 像素窗口";
        run_demo_pixels(w, h, title);
    } else if (strcmp(cmd, "listen") == 0) {
        print_events_forever();
    } else {
        fprintf(stderr, "aura-display: 未知子命令 %s\n", cmd);
        return 2;
    }
    if (g_sock >= 0) close(g_sock);
    return 0;
}
