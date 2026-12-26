/*
 * path.c - 命名空间翻译
 *
 * 目标：让 rootfs 里的绝对路径 `/etc/passwd` 落到 <rootfs>/etc/passwd，
 * 同时把 Android 侧必须走真实根的节点（/proc /sys /dev）桥接出去。
 */
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <unistd.h>
#include <errno.h>
#include <fcntl.h>
#include "wsl1.h"
#include "log.h"

struct wsl1_config g_cfg;

/* 精确重定向表：Android 上不可读/不可信的 /proc 文件用我们合成的版本替换 */
static const struct { const char *from; const char *suffix; } g_redir[] = {
    { "/proc/version",            "proc_version"     },
    { "/proc/cpuinfo",            "proc_cpuinfo"     },
    { "/proc/meminfo",            "proc_meminfo"     },
    { "/proc/filesystems",        "proc_filesystems" },
    { "/proc/mounts",             "proc_mounts"      },
    { "/proc/self/mounts",        "proc_mounts"      },
    { "/proc/thread-self/mounts", "proc_mounts"      },
    { "/proc/self/mountinfo",     "proc_mountinfo"   },
    { "/proc/thread-self/mountinfo", "proc_mountinfo" },
    { NULL, NULL }
};

static int has_prefix(const char *s, const char *p)
{
    return strncmp(s, p, strlen(p)) == 0;
}

/* 前缀拼接：热路径上不做 snprintf（格式解析比两次 memcpy 贵一个数量级） */
static void join2(const char *a, const char *b, char *out, size_t cap)
{
    size_t al = strlen(a), bl = strlen(b);
    if (al + bl + 1 > cap) { if (cap) out[0] = 0; return; }
    memcpy(out, a, al);
    memcpy(out + al, b, bl + 1);
}

static void copy_str(const char *s, char *out, size_t cap)
{
    size_t n = strlen(s);
    if (n + 1 > cap) n = cap ? cap - 1 : 0;
    if (cap) { memcpy(out, s, n); out[n] = 0; }
}

/* 词法规范化：折叠 //, /./, /../，结果总是以 / 开头的绝对路径 */
void wpath_canon(const char *in, char *out, size_t cap)
{
    char buf[WSL1_MAXPATH];
    size_t n = 0;
    const char *p = in;

    if (!in || !*in) { copy_str("/", out, cap); return; }
    if (in[0] != '/') { /* 相对路径先加根，调用方保证语义 */
        buf[n++] = '/';
    }
    for (; *p && n < sizeof(buf) - 1; p++) {
        if (*p == '/') {
            /* 压缩连续斜杠 */
            if (n && buf[n - 1] != '/') buf[n++] = '/';
            if (!n) buf[n++] = '/';
            continue;
        }
        buf[n++] = *p;
    }
    buf[n] = 0;
    if (n == 0) { copy_str("/", out, cap); return; }

    /* 第二遍：处理 . 和 .. */
    char tmp[WSL1_MAXPATH];
    size_t tn = 0;
    tmp[tn++] = '/';
    const char *s = buf;
    while (*s) {
        while (*s == '/') s++;
        if (!*s) break;
        const char *e = s;
        while (*e && *e != '/') e++;
        size_t len = (size_t)(e - s);
        if (len == 1 && s[0] == '.') {
            /* skip */
        } else if (len == 2 && s[0] == '.' && s[1] == '.') {
            /* pop：把最后一段砍掉，回到上一层的分隔符处 */
            if (tn > 1) {
                int k = (int)tn - 1;
                while (k > 0 && tmp[k] != '/') k--;
                tn = (k == 0) ? 1 : (size_t)k;
            }
        } else {
            if (tn > 1) tmp[tn++] = '/';
            memcpy(tmp + tn, s, len);
            tn += len;
        }
        s = e;
    }
    tmp[tn] = 0;
    if (tn == 0) { tmp[tn++] = '/'; tmp[tn] = 0; }
    copy_str(tmp, out, cap);
}

/*
 * 手机共享目录直通。
 *
 * 1.22 的 SAF RootfsProvider 能在系统「文件」里浏览 rootfs，但那是文档提供者，
 * 手机端其它 App / USB / 文件管理器拖拽还是不方便。这里把手机真实的
 * 「内部存储/AuraASL」直接映射成 guest 的 /mnt/phone（交换文件夹），
 * 并把整个「内部存储」映射成 /sdcard（等价 /storage/emulated/0）。
 * 两个路径都直通真实目录，不复制、不占双份空间，手机上放进 AuraASL
 * 文件夹的文件 Linux 里立刻就能看到，反之亦然。
 *
 * 安全边界：先按 guest 的词法规范化（.. 钳制在虚拟 /），再做前缀匹配。
 * 因此 /mnt/phone/../../etc 会变成 guest 的 /etc（rootfs/etc），
 * 而不是宿主的 /etc；/mnt/phone2、/sdcard2 也不会被前缀误匹配。
 */
static int path_at(const char *s, const char *prefix, const char **rest)
{
    size_t n = strlen(prefix);
    if (strncmp(s, prefix, n) != 0) return 0;
    if (s[n] != 0 && s[n] != '/') return 0;
    *rest = s + n;
    return 1;
}

/* 热路径快筛：只有这些前缀才值得做规范化，其余路径保持零额外开销 */
static int external_candidate(const char *in)
{
    if (in[1] == 'm' && !strncmp(in, "/mnt/", 5)) return 1;
    if (in[1] == 's' && (!strncmp(in, "/sdcard", 7)
                         || !strncmp(in, "/storage/emulated/0", 19)
                         || !strncmp(in, "/storage/self/primary", 21))) return 1;
    return 0;
}

static int external_map(const char *in, char *out, size_t cap)
{
    char canon[WSL1_MAXPATH];
    const char *rest = NULL;
    const char *base = NULL;

    if (!g_cfg.shared[0] && !g_cfg.extstorage[0]) return 0;
    wpath_canon(in, canon, sizeof(canon));

    if (g_cfg.shared[0] && path_at(canon, "/mnt/phone", &rest)) {
        base = g_cfg.shared;
    } else if (g_cfg.extstorage[0]) {
        if (path_at(canon, "/sdcard", &rest)
            || path_at(canon, "/mnt/sdcard", &rest)
            || path_at(canon, "/storage/emulated/0", &rest)
            || path_at(canon, "/storage/self/primary", &rest)) {
            base = g_cfg.extstorage;
        }
    }
    if (!base) return 0;

    if (!rest || !*rest) {
        copy_str(base, out, cap);
        return 1;
    }
    join2(base, rest, out, cap);     /* rest 以 '/' 开头 */
    return 1;
}

/* 反向映射：宿主真实路径 -> guest 虚拟路径（用于 dirfd 相对 ".." 与 getcwd） */
static int external_virtual(const char *real, char *out, size_t cap)
{
    const char *rest = NULL;

    if (g_cfg.shared[0] && path_at(real, g_cfg.shared, &rest)) {
        snprintf(out, cap, "/mnt/phone%s", rest ? rest : "");
        return 1;
    }
    if (g_cfg.extstorage[0] && path_at(real, g_cfg.extstorage, &rest)) {
        snprintf(out, cap, "/storage/emulated/0%s", rest ? rest : "");
        return 1;
    }
    return 0;
}

int wpath_redirect(pid_t tid, const char *in, char *out, size_t cap)
{
    size_t i;

    if (!in || in[0] != '/') return 0;

    /* 手机共享目录：/mnt/phone、/sdcard、/storage/emulated/0 ... 直通宿主真实目录 */
    if (external_candidate(in) && external_map(in, out, cap)) return 1;

    /* 按首字母分派：绝大多数路径是 /usr /etc /home，走不到任何比较 */
    if (in[1] == 'p' && !strncmp(in, "/proc", 5) && (in[5] == 0 || in[5] == '/')) {
        /*
         * 重定向表里只有 9 个精确路径，首字母分别是 v/c/m/f/s/t。
         * /proc/self/maps、/proc/self/status 这些高频读走得很频繁，
         * 先用首字母把它们挡在 strcmp 循环之外。
         */
        char k0 = in[5] ? in[6] : 0;   /* "/proc/" 之后的第一个字符 */
        if (k0 == 'v' || k0 == 'c' || k0 == 'm' || k0 == 'f'
            || k0 == 's' || k0 == 't') {
            for (i = 0; g_redir[i].from; i++) {
                if (!strcmp(in, g_redir[i].from)) {
                    snprintf(out, cap, "%s/%s", g_cfg.fakedir, g_redir[i].suffix);
                    return 1;
                }
            }
        }

        /*
         * /proc/sys：Android 上是只读的，sysctl -w 必然 EACCES。
         * 我们在 rootfs 里生成一份同名文件树，读走它、写也落它，
         * 于是 sysctl、/etc/sysctl.d 之类能"正常"工作（值不真生效）。
         */
        if (!strncmp(in + 5, "/sys", 4) && (in[9] == 0 || in[9] == '/')) {
            char cand[PATH_MAX * 2];
            snprintf(cand, sizeof(cand), "%s/sys%s", g_cfg.fakedir, in + 9);
            if (access(cand, F_OK) == 0) { copy_str(cand, out, cap); return 1; }
            /* 没有仿真文件就穿透到真机（只读也能用），绝不能落到 rootfs 里 */
            copy_str(in, out, cap);
            return 1;
        }

        /* Android 的 /proc 是真实资源，直接穿透 */
        copy_str(in, out, cap);
        return 1;
    }

    if (in[1] == 's' && !strncmp(in, "/sys", 4) && (in[4] == 0 || in[4] == '/')) {
        copy_str(in, out, cap);
        return 1;
    }

    /*
     * Android 自己的系统分区：只读穿透。
     *
     * 这一条是为了让会话能直接从「/system/bin/sh」启动（Android 自带的
     * mksh）。它是宿主原生二进制，内核自己就能加载（linker64 在真实根），
     * 完全绕开"guest 的 bash 能不能进交互模式"这个死结：
     *   - 行编辑、历史、作业控制、Ctrl-C 全都有；
     *   - fork 出来的子进程照常被我们跟踪，路径翻译照常生效；
     *   - apt / dpkg 这些 guest 程序由它 exec，走翻译层。
     * 只读暴露 /system 是可接受的代价（WSL1 也把宿主 C 盘挂进来）。
     */
    if (in[1] == 's' && !strncmp(in, "/system", 7) && (in[7] == 0 || in[7] == '/')) {
        copy_str(in, out, cap);
        return 1;
    }
    if (in[1] == 'v' && !strncmp(in, "/vendor", 7) && (in[7] == 0 || in[7] == '/')) {
        copy_str(in, out, cap);
        return 1;
    }
    if (in[1] == 'a' && !strncmp(in, "/apex", 5) && (in[5] == 0 || in[5] == '/')) {
        copy_str(in, out, cap);
        return 1;
    }
    if (in[1] == 'o' && !strncmp(in, "/odm", 4) && (in[4] == 0 || in[4] == '/')) {
        copy_str(in, out, cap);
        return 1;
    }
    if (in[1] == 'p' && !strncmp(in, "/product", 8) && (in[8] == 0 || in[8] == '/')) {
        copy_str(in, out, cap);
        return 1;
    }

    /*
     * 动态链接器的配置目录（Android 12+ 由 linkerconfig 生成）。
     *
     * 宿主的 /system/bin/sh、/system/bin/linker64 一启动就会读
     * /linkerconfig/ld.config.txt。不穿透的话它被翻译到 rootfs 里（那里
     * 当然没有），linker 只好退回内置默认配置，屏幕上多两行
     * "failed to find generated linker configuration"，然后按默认命名空间
     * 去开库。只读穿透，代价为零，顺手把这层噪声消掉。
     */
    if (in[1] == 'l' && !strncmp(in, "/linkerconfig", 13)
        && (in[13] == 0 || in[13] == '/')) {
        copy_str(in, out, cap);
        return 1;
    }

    if (in[1] == 'd' && !strncmp(in, "/dev", 4) && (in[4] == 0 || in[4] == '/')) {
        /* /dev/shm、/dev/mqueue 必须是可写的真实目录 -> 放回 rootfs 里 */
        if (!strncmp(in + 4, "/shm", 4) && (in[8] == 0 || in[8] == '/')) {
            join2(g_cfg.rootfs, in, out, cap);
            return 1;
        }
        if (!strncmp(in + 4, "/mqueue", 7) && (in[11] == 0 || in[11] == '/')) {
            join2(g_cfg.rootfs, in, out, cap);
            return 1;
        }

        /*
         * /dev/tty：Android 里它是 tty_device，app 打不开（EACCES），
         * 而同一台终端的从设备 /dev/pts/N 是 devpts，app 可以读写。
         * 直接指到本会话的 pts 上 —— less/man/top/ssh 这些"要一个终端"
         * 的程序才正常；拿不到会话时退回 /proc/self/fd/0（通常是同一个）。
         */
        if (in[4] == '/' && !strcmp(in + 4, "/tty")) {
            if (wsl1_tty_path(tid, out, cap)) return 1;
            copy_str("/proc/self/fd/0", out, cap);
            return 1;
        }

        /*
         * /dev/stdin|stdout|stderr|fd：Ubuntu 的 /dev 里它们是符号链接，
         * 但 rootfs 的 /dev 只是个空目录（设备节点走宿主），顺着 /dev 穿透
         * 到 Android 也不存在这些东西。它们本来就等价于 /proc/self/fd
         * 下面的编号项，直接映射过去，脚本里的 cat /dev/stdin、
         * diff <(...) 才成立。
         */
        if (!strcmp(in, "/dev/stdin"))  { copy_str("/proc/self/fd/0", out, cap); return 1; }
        if (!strcmp(in, "/dev/stdout")) { copy_str("/proc/self/fd/1", out, cap); return 1; }
        if (!strcmp(in, "/dev/stderr")) { copy_str("/proc/self/fd/2", out, cap); return 1; }
        if (!strncmp(in, "/dev/fd", 7) && (in[7] == 0 || in[7] == '/')) {
            snprintf(out, cap, "/proc/self/fd%s", in + 7);
            return 1;
        }

        copy_str(in, out, cap);
        return 1;
    }
    return 0;
}

/*
 * 这条路径是不是**已经**落在 rootfs 里了？
 *
 * 为什么必须有这一条：从 1.8 起，exec 动态程序时传给 ld.so 的是 rootfs 里的
 * 真实路径（见 elf.c 顶部注释 a）。于是 ld.so 之后所有 open("/data/user/0/
 * com.auraasl.core/files/rootfs/bin/sh") 都会再进一次翻译 —— 如果不认账，就会被
 * 前缀第二次，变成
 *   /data/.../rootfs/data/.../rootfs/bin/sh
 * 内核回 ENOENT，ld.so 报
 *   <rootfs>/bin/sh: error while loading shared libraries: <rootfs>/bin/sh:
 *   cannot open shared object file
 * 真机截图里 apt 的 127 就是这么来的（apt 是 #!/bin/sh 脚本，sh 一起就死）。
 *
 * 判据必须按**路径边界**：rootfs 是 /a/b/rootfs 时，/a/b/rootfs2 不算。
 */
static int already_in_rootfs(const char *in)
{
    size_t rl = strlen(g_cfg.rootfs);
    if (rl == 0 || !in) return 0;
    if (strncmp(in, g_cfg.rootfs, rl) != 0) return 0;
    return in[rl] == 0 || in[rl] == '/';
}

/*
 * 读 tracee 的 dirfd（AT_FDCWD 则是 cwd）指向的目录，转成 rootfs 内的
 * "虚拟"绝对路径。
 *
 * 返回：1 = 在 rootfs 内，buf 是虚拟路径（"/" 开头）
 *       0 = 不在 rootfs 内，buf 是真实路径
 *      -1 = 读不到（进程已退出/permission）
 *
 * 为什么不直接用 cwd 代替 dirfd：fts（rm -rf）在 FTS_CWDFD 模式下会
 * 对已经打开的目录 fd 做 openat(fd, "..") / fstatat(fd, "..")。以前
 * 所有含 ".." 的相对路径都拿 /proc/<tid>/cwd 去拼，于是 dirfd 在
 * /usr/local/lib 里、cwd 在 / 时，".." 被算成 / 的父目录（还是 /），
 * 与期望的 /usr/local/lib/.. 完全对不上；fts 的 dev/ino 校验失败后
 * 故意把 errno 设成 ENOENT，rm 就报
 *   rm: fts_read failed: No such file or directory
 * 而目录其实完全正常。
 */
static int tracee_dir(pid_t tid, int dirfd, char *buf, size_t cap)
{
    char link[64];
    ssize_t n;

    if (dirfd == AT_FDCWD || dirfd < 0)
        snprintf(link, sizeof(link), "/proc/%d/cwd", (int)tid);
    else
        snprintf(link, sizeof(link), "/proc/%d/fd/%d", (int)tid, dirfd);
    n = readlink(link, buf, cap - 1);
    if (n <= 0) return -1;
    buf[n] = 0;

    size_t rl = strlen(g_cfg.rootfs);
    if (rl && has_prefix(buf, g_cfg.rootfs) &&
        (buf[rl] == 0 || buf[rl] == '/')) {
        if (buf[rl] == 0) { buf[0] = '/'; buf[1] = 0; }
        else memmove(buf, buf + rl, strlen(buf + rl) + 1);
        return 1;
    }
    return 0;
}

/*
 * 路径翻译主入口。
 *  - 绝对路径：rootfs 前缀 + 词法规范化
 *  - 相对路径：不含 ".." 时不需要处理（dirfd 本身已是 rootfs 里的真实目录）
 *              含 ".." 时相对 dirfd 解析，再按 chroot 语义钳在 rootfs 根内
 */
void wpath_translate_at(pid_t tid, int dirfd, const char *in, char *out, size_t cap)
{
    char canon[WSL1_MAXPATH];

    if (!in || !*in) { copy_str(in ? in : "", out, cap); return; }

    /*
     * 幂等：已经是真实路径就原样放行。
     * 必须在 wpath_redirect 之前判断 —— 真实路径不可能命中 /proc /system
     * 这些虚拟前缀，但把它放在最前面能让这条规则先于其它一切生效，
     * 也避免热路径上做两次无用的比较。
     */
    if (in[0] == '/' && already_in_rootfs(in)) { copy_str(in, out, cap); return; }

    if (wpath_redirect(tid, in, out, cap)) return;

    if (in[0] == '/') {
        wpath_canon(in, canon, sizeof(canon));
        /* 规范化之后可能才暴露成 /proc/... 之类的重定向目标 */
        if (strcmp(canon, in) && wpath_redirect(tid, canon, out, cap)) return;
        join2(g_cfg.rootfs, canon, out, cap);
        return;
    }

    if (!strstr(in, "..")) {
        copy_str(in, out, cap);
        return;
    }

    char vdir[WSL1_MAXPATH];
    int inside = tracee_dir(tid, dirfd, vdir, sizeof(vdir));
    if (inside < 0) {
        copy_str(in, out, cap);
        return;
    }
    if (inside == 0) {
        /*
         * dirfd 在共享目录/内部存储里：先还原成虚拟路径，再按 guest 的 ".."
         * 语义规范化后重新翻译。否则 `cd /mnt/phone && cd ..` 会落到宿主的
         * /storage/emulated/0 而不是 Linux 的 /mnt，且 openat(fd, "../../../..")
         * 能绕出映射根（宿主 .. 不受控制）。普通宿主目录（/system、/proc 等）
         * 仍然原样交给内核按真实 dirfd 解析。
         */
        char virt[WSL1_MAXPATH], joined[WSL1_MAXPATH * 2];
        if (external_virtual(vdir, virt, sizeof(virt))) {
            snprintf(joined, sizeof(joined), "%s/%s", virt, in);
            wpath_canon(joined, canon, sizeof(canon));
            if (wpath_redirect(tid, canon, out, cap)) return;
            join2(g_cfg.rootfs, canon, out, cap);
            return;
        }
        copy_str(in, out, cap);
        return;
    }
    char joined[WSL1_MAXPATH * 2];
    snprintf(joined, sizeof(joined), "%s/%s", vdir, in);
    wpath_canon(joined, canon, sizeof(canon));
    if (wpath_redirect(tid, canon, out, cap)) return;
    join2(g_cfg.rootfs, canon, out, cap);
}

void wpath_translate(pid_t tid, const char *in, char *out, size_t cap)
{
    wpath_translate_at(tid, AT_FDCWD, in, out, cap);
}

/* /proc/sys 的仿真文件名换算："/proc/sys/vm/swappiness" -> "<fakedir>/sys/vm/swappiness" */
void wpath_sysctl_path(const char *in, char *out, size_t cap)
{
    const char *rel = in;
    if (!strncmp(rel, "/proc/sys", 9)) rel += 9;
    if (*rel == '/') rel++;
    snprintf(out, cap, "%s/sys/%s", g_cfg.fakedir, rel);
}

/* 把 tracee 交回的绝对路径去掉 rootfs 前缀（readlink/getcwd 用） */
void wpath_detranslate(char *buf)
{
    size_t rl;
    size_t sl;

    if (!buf) return;

    /* 共享目录的真实路径还原成 /mnt/phone（pwd / $PWD / readlink 用） */
    sl = strlen(g_cfg.shared);
    if (sl && strncmp(buf, g_cfg.shared, sl) == 0
        && (buf[sl] == 0 || buf[sl] == '/')) {
        char tmp[WSL1_MAXPATH];
        snprintf(tmp, sizeof(tmp), "/mnt/phone%s", buf + sl);
        strcpy(buf, tmp);
        return;
    }

    rl = strlen(g_cfg.rootfs);
    if (rl == 0) return;
    if (strncmp(buf, g_cfg.rootfs, rl) != 0) return;
    if (buf[rl] == 0) { buf[0] = '/'; buf[1] = 0; return; }
    if (buf[rl] == '/') memmove(buf, buf + rl, strlen(buf + rl) + 1);
}

/*
 * 把绝对符号链接目标改成相对目标。
 * 原因：内核解析符号链接时用真实根，绝对目标会跑出 rootfs。
 * 例：link=/etc/alternatives/awk target=/usr/bin/mawk -> ../../usr/bin/mawk
 */
int wpath_relativize(const char *linkpath, const char *target, char *out, size_t cap)
{
    char vlink[WSL1_MAXPATH], vtarget[WSL1_MAXPATH];

    if (!target || target[0] != '/') return 0;

    wpath_canon(linkpath, vlink, sizeof(vlink));
    wpath_detranslate(vlink);
    wpath_canon(target, vtarget, sizeof(vtarget));

    /* 取 link 的目录部分 */
    char *slash = strrchr(vlink, '/');
    if (slash) *slash = 0;
    if (!vlink[0]) snprintf(vlink, sizeof(vlink), "/");

    /* 统计 link 目录深度（相对 /） */
    char li[WSL1_MAXPATH], ti[WSL1_MAXPATH];
    snprintf(li, sizeof(li), "%s", vlink);
    snprintf(ti, sizeof(ti), "%s", vtarget);

    char *lparts[128], *tparts[128];
    int ln = 0, tn = 0;
    for (char *s = strtok(li, "/"); s && ln < 128; s = strtok(NULL, "/")) lparts[ln++] = s;
    for (char *s = strtok(ti, "/"); s && tn < 128; s = strtok(NULL, "/")) tparts[tn++] = s;  /* li 已取完 */

    int i = 0;
    while (i < ln && i < tn && !strcmp(lparts[i], tparts[i])) i++;

    size_t n = 0;
    out[0] = 0;
    for (int k = i; k < ln; k++) {
        n += (size_t)snprintf(out + n, cap > n ? cap - n : 0, "../");
        if (n >= cap) return 0;
    }
    for (int k = i; k < tn; k++) {
        n += (size_t)snprintf(out + n, cap > n ? cap - n : 0, "%s%s", tparts[k], k == tn - 1 ? "" : "/");
        if (n >= cap) return 0;
    }
    if (n == 0) snprintf(out, cap, ".");
    return 1;
}
