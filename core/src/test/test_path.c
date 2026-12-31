/* host 侧单元测试：编译 core/src/main/cpp/path.c 并校验路径翻译语义 */
#include <stdio.h>
#include <string.h>
#include <stdlib.h>
#include <sys/stat.h>
#include <fcntl.h>
#include <unistd.h>
#include <assert.h>
#include "wsl1.h"

/*
 * host 上只编 path.c，没有会话层：这里给个桩，/dev/tty 一律退回 fd 0。
 * 真机上这个函数由 super.c 提供（查 tid -> 会话 -> ptsname）。
 */
int wsl1_tty_path(pid_t tid, char *out, size_t cap)
{
    (void)tid; (void)out; (void)cap;
    return 0;
}

static int fails;
#define CHECK(expr, fmt, ...) do { \
    if (!(expr)) { fails++; printf("  FAIL: " fmt "\n", ##__VA_ARGS__); } \
} while (0)

static void expect(const char *in, const char *want) {
    char out[WSL1_MAXPATH * 2];
    wpath_translate(0, in, out, sizeof(out));
    CHECK(strcmp(out, want) == 0, "translate(%s) = %s, want %s", in, out, want);
}

int main(void) {
    strcpy(g_cfg.rootfs, "/data/rootfs");
    strcpy(g_cfg.fakedir, "/data/rootfs/.auraasl");

    printf("[abs]\n");
    expect("/etc/passwd", "/data/rootfs/etc/passwd");
    expect("/", "/data/rootfs/");
    expect("//usr//lib/", "/data/rootfs/usr/lib");   /* 尾部斜杠被折叠，语义等价 */
    expect("/usr/bin/../lib/gcc", "/data/rootfs/usr/lib/gcc");
    expect("/a/b/../../../etc", "/data/rootfs/etc");
    expect("/./x", "/data/rootfs/x");

    printf("[sysctl]\n");
    {
        char out[WSL1_MAXPATH * 2];
        /* 没造仿真文件时应穿透到真机 */
        wpath_translate(0, "/proc/sys/vm/swappiness", out, sizeof(out));
        CHECK(strcmp(out, "/proc/sys/vm/swappiness") == 0, "sysctl 穿透 -> %s", out);

        if (system("mkdir -p /tmp/wsl1test/sys/vm /tmp/wsl1test/sys/net/ipv4") != 0)
            fprintf(stderr, "mkdir 准备失败，后续用例可能不准\n");
        FILE *f = fopen("/tmp/wsl1test/sys/vm/swappiness", "w");
        if (f) { fputs("60\n", f); fclose(f); }
        strcpy(g_cfg.fakedir, "/tmp/wsl1test");
        wpath_translate(0, "/proc/sys/vm/swappiness", out, sizeof(out));
        CHECK(strcmp(out, "/tmp/wsl1test/sys/vm/swappiness") == 0, "sysctl 重定向 -> %s", out);
        wpath_translate(0, "/proc/sys", out, sizeof(out));
        CHECK(strcmp(out, "/tmp/wsl1test/sys") == 0, "/proc/sys 目录 -> %s", out);
        strcpy(g_cfg.fakedir, "/data/rootfs/.auraasl");
    }

    printf("[host-passthrough]\n");
    {
        char out[WSL1_MAXPATH * 2];
        /*
         * 宿主分区必须原样穿透。默认会话命令就是 /system/bin/sh（Android 自带的
         * mksh）：一旦它被加上 rootfs 前缀，execve 立刻 ENOENT，终端白屏，
         * 而且屏幕上不会留下任何解释。
         */
        wpath_translate(0, "/system/bin/sh", out, sizeof(out));
        CHECK(strcmp(out, "/system/bin/sh") == 0, "/system/bin/sh -> %s", out);
        wpath_translate(0, "/system/bin/linker64", out, sizeof(out));
        CHECK(strcmp(out, "/system/bin/linker64") == 0, "linker64 -> %s", out);
        wpath_translate(0, "/vendor/lib64/libc.so", out, sizeof(out));
        CHECK(strcmp(out, "/vendor/lib64/libc.so") == 0, "/vendor -> %s", out);
        wpath_translate(0, "/apex/com.android.runtime/bin/x", out, sizeof(out));
        CHECK(strcmp(out, "/apex/com.android.runtime/bin/x") == 0, "/apex -> %s", out);
        /*
         * 动态链接器的配置目录也必须穿透：宿主的 /system/bin/sh 一起来就读
         * /linkerconfig/ld.config.txt，翻译到 rootfs 里就不存在，linker 只好
         * 退回默认配置（屏幕上多两行 WARNING，然后按默认命名空间开库）。
         */
        wpath_translate(0, "/linkerconfig/ld.config.txt", out, sizeof(out));
        CHECK(strcmp(out, "/linkerconfig/ld.config.txt") == 0, "/linkerconfig -> %s", out);
        /* 前缀必须整段匹配：s 开头的普通路径不能被带歪 */
        wpath_translate(0, "/linkerconfiguration", out, sizeof(out));
        CHECK(strcmp(out, "/data/rootfs/linkerconfiguration") == 0, "/linkerconfiguration -> %s", out);
        /* 但 /sys 不能被 /system 的规则带歪 */
        wpath_translate(0, "/sys/kernel", out, sizeof(out));
        CHECK(strcmp(out, "/sys/kernel") == 0, "/sys -> %s", out);
        /* /system 以外的 s 开头路径仍然进 rootfs */
        wpath_translate(0, "/srv/www", out, sizeof(out));
        CHECK(strcmp(out, "/data/rootfs/srv/www") == 0, "/srv -> %s", out);
    }

    printf("[external shared]\n");
    {
        char out[WSL1_MAXPATH * 2];
        strcpy(g_cfg.shared, "/storage/emulated/0/AuraASL");
        strcpy(g_cfg.extstorage, "/storage/emulated/0");
        expect("/mnt/phone/doc.txt", "/storage/emulated/0/AuraASL/doc.txt");
        expect("/mnt/phone", "/storage/emulated/0/AuraASL");
        expect("/mnt/phone/", "/storage/emulated/0/AuraASL");
        expect("/sdcard/Download/a.apk", "/storage/emulated/0/Download/a.apk");
        expect("/sdcard", "/storage/emulated/0");
        expect("/mnt/sdcard/DCIM/1.jpg", "/storage/emulated/0/DCIM/1.jpg");
        expect("/storage/emulated/0/x", "/storage/emulated/0/x");
        expect("/storage/self/primary/x", "/storage/emulated/0/x");

        /* ".." 按 guest 虚拟根钳制：绝不能拿到宿主 /etc，而是 guest 的 /etc */
        expect("/mnt/phone/../../etc/passwd", "/data/rootfs/etc/passwd");
        expect("/sdcard/../etc/passwd", "/data/rootfs/etc/passwd");
        /* .. 回到虚拟 / 后落到 /sdcard，仍映射到手机内部存储 */
        expect("/mnt/phone/../sdcard/a", "/storage/emulated/0/a");
        /* 前缀按路径边界匹配 */
        expect("/mnt/phone2/x", "/data/rootfs/mnt/phone2/x");
        expect("/sdcard2/x", "/data/rootfs/sdcard2/x");
        expect("/mnt/phones/x", "/data/rootfs/mnt/phones/x");
        /* 幂等：翻译后的真实路径再翻一次不变 */
        wpath_translate(0, "/storage/emulated/0/AuraASL/a", out, sizeof(out));
        CHECK(strcmp(out, "/storage/emulated/0/AuraASL/a") == 0, "idempotent -> %s", out);

        /* 未授权存储权限（路径为空）：退回 rootfs 内空目录，不崩 */
        g_cfg.shared[0] = 0;
        g_cfg.extstorage[0] = 0;
        expect("/mnt/phone/a", "/data/rootfs/mnt/phone/a");
        expect("/sdcard/a", "/data/rootfs/sdcard/a");
    }

    printf("[external dirfd]\n");
    {
        char out[WSL1_MAXPATH * 2];
        const char *ext = "/tmp/auraasl_exttest";
        char sh[256], sub[256];
        snprintf(sh, sizeof(sh), "%s/AuraASL", ext);
        snprintf(sub, sizeof(sub), "%s/AuraASL/sub", ext);
        if (system("rm -rf /tmp/auraasl_exttest && mkdir -p /tmp/auraasl_exttest/AuraASL/sub /tmp/auraasl_exttest/Download/x") != 0)
            fprintf(stderr, "mkdir 准备失败\n");
        strcpy(g_cfg.shared, sh);
        strcpy(g_cfg.extstorage, ext);

        int shfd = open(sh, O_RDONLY | O_DIRECTORY);
        int subfd = open(sub, O_RDONLY | O_DIRECTORY);
        int dlfd = open("/tmp/auraasl_exttest/Download", O_RDONLY | O_DIRECTORY);
        CHECK(shfd >= 0 && subfd >= 0 && dlfd >= 0, "打开临时目录失败");

        /* 共享目录里 cd .. 回到 guest 的 /mnt，而不是宿主内部存储 */
        wpath_translate_at(getpid(), shfd, "..", out, sizeof(out));
        CHECK(strcmp(out, "/data/rootfs/mnt") == 0, "shared dirfd .. -> %s", out);
        wpath_translate_at(getpid(), subfd, "..", out, sizeof(out));
        CHECK(strcmp(out, sh) == 0, "shared subdir .. -> %s (want %s)", out, sh);
        wpath_translate_at(getpid(), subfd, "../..", out, sizeof(out));
        CHECK(strcmp(out, "/data/rootfs/mnt") == 0, "shared subdir ../.. -> %s", out);
        /* 连续的 .. 不能绕到宿主根 */
        wpath_translate_at(getpid(), subfd, "../../../../../../etc/passwd", out, sizeof(out));
        CHECK(strcmp(out, "/data/rootfs/etc/passwd") == 0, "shared escape clamped -> %s", out);

        /* 内部存储里 .. 仍映射回真实内部存储 */
        wpath_translate_at(getpid(), dlfd, "..", out, sizeof(out));
        CHECK(strcmp(out, ext) == 0, "ext dirfd .. -> %s (want %s)", out, ext);
        wpath_translate_at(getpid(), dlfd, "x", out, sizeof(out));
        CHECK(strcmp(out, "x") == 0, "ext dirfd plain rel -> %s", out);

        if (shfd >= 0) close(shfd);
        if (subfd >= 0) close(subfd);
        if (dlfd >= 0) close(dlfd);
        g_cfg.shared[0] = 0;
        g_cfg.extstorage[0] = 0;
        if (system("rm -rf /tmp/auraasl_exttest") != 0) { }
    }

    printf("[rel]\n");
    expect("usr/lib", "usr/lib");
    expect("", "");

    /*
     * 幂等：exec 动态程序时传给 ld.so 的是真实路径，ld.so 随后 open() 它
     * 会再走一次翻译。如果不认账，就会被前缀第二次，变成
     * /data/rootfs/data/rootfs/bin/sh -> ENOENT，屏幕上就是
     * "cannot open shared object file"（apt 的 127 就是这么来的）。
     */
    printf("[idempotent]\n");
    {
        char out[WSL1_MAXPATH * 2];
        wpath_translate(0, "/data/rootfs/bin/sh", out, sizeof(out));
        CHECK(strcmp(out, "/data/rootfs/bin/sh") == 0, "真实路径 -> %s", out);
        wpath_translate(0, "/data/rootfs", out, sizeof(out));
        CHECK(strcmp(out, "/data/rootfs") == 0, "rootfs 本身 -> %s", out);
        /* 边界：rootfs2 不是 rootfs 里的东西，仍要加前缀 */
        wpath_translate(0, "/data/rootfs2/x", out, sizeof(out));
        CHECK(strcmp(out, "/data/rootfs/data/rootfs2/x") == 0, "rootfs2 -> %s", out);
        /* 连按两次翻译，结果必须和一次相同 */
        char once[WSL1_MAXPATH * 2], twice[WSL1_MAXPATH * 2];
        wpath_translate(0, "/lib/aarch64-linux-gnu/libc.so.6", once, sizeof(once));
        wpath_translate(0, once, twice, sizeof(twice));
        CHECK(strcmp(once, twice) == 0, "二次翻译漂移：%s != %s", once, twice);
    }

    printf("[redirect]\n");
    {
        char out[WSL1_MAXPATH * 2];
        wpath_translate(0, "/proc/version", out, sizeof(out));
        CHECK(strcmp(out, "/data/rootfs/.auraasl/proc_version") == 0, "/proc/version -> %s", out);
        wpath_translate(0, "/proc/self/status", out, sizeof(out));
        CHECK(strcmp(out, "/proc/self/status") == 0, "/proc 穿透 -> %s", out);
        wpath_translate(0, "/dev/null", out, sizeof(out));
        CHECK(strcmp(out, "/dev/null") == 0, "/dev 穿透 -> %s", out);
        wpath_translate(0, "/dev/shm/x", out, sizeof(out));
        CHECK(strcmp(out, "/data/rootfs/dev/shm/x") == 0, "/dev/shm -> %s", out);

        /*
         * /dev 里这四个在 Android 上不存在（/dev/tty 是 tty_device，app 打不开），
         * 全部映射到 /proc/self/fd。tid=0 没有会话，/dev/tty 退回 fd 0。
         */
        wpath_translate(0, "/dev/stdin", out, sizeof(out));
        CHECK(strcmp(out, "/proc/self/fd/0") == 0, "/dev/stdin -> %s", out);
        wpath_translate(0, "/dev/stdout", out, sizeof(out));
        CHECK(strcmp(out, "/proc/self/fd/1") == 0, "/dev/stdout -> %s", out);
        wpath_translate(0, "/dev/stderr", out, sizeof(out));
        CHECK(strcmp(out, "/proc/self/fd/2") == 0, "/dev/stderr -> %s", out);
        wpath_translate(0, "/dev/fd/3", out, sizeof(out));
        CHECK(strcmp(out, "/proc/self/fd/3") == 0, "/dev/fd/3 -> %s", out);
        wpath_translate(0, "/dev/fd", out, sizeof(out));
        CHECK(strcmp(out, "/proc/self/fd") == 0, "/dev/fd -> %s", out);
        wpath_translate(0, "/dev/tty", out, sizeof(out));
        CHECK(strcmp(out, "/proc/self/fd/0") == 0, "/dev/tty -> %s", out);
        wpath_translate(0, "/proc/mounts", out, sizeof(out));
        CHECK(strcmp(out, "/data/rootfs/.auraasl/proc_mounts") == 0, "/proc/mounts -> %s", out);
    }

    printf("[detranslate]\n");
    {
        char b[256];
        strcpy(b, "/data/rootfs/etc/passwd");
        wpath_detranslate(b);
        CHECK(strcmp(b, "/etc/passwd") == 0, "detranslate = %s", b);
        strcpy(b, "/data/rootfs");
        wpath_detranslate(b);
        CHECK(strcmp(b, "/") == 0, "detranslate root = %s", b);
        strcpy(b, "/proc/1");
        wpath_detranslate(b);
        CHECK(strcmp(b, "/proc/1") == 0, "detranslate noop = %s", b);
    }

    printf("[relativize symlink]\n");
    {
        char out[512];
        CHECK(wpath_relativize("/data/rootfs/etc/alternatives/awk", "/usr/bin/mawk", out, sizeof(out)),
              "relativize should succeed");
        CHECK(strcmp(out, "../../usr/bin/mawk") == 0, "awk -> %s", out);

        CHECK(wpath_relativize("/data/rootfs/lib64", "/lib", out, sizeof(out)), "relativize lib64");
        CHECK(strcmp(out, "lib") == 0, "lib64 -> %s", out);

        CHECK(wpath_relativize("/data/rootfs/a/b/c", "/a/d", out, sizeof(out)), "relativize deep");
        CHECK(strcmp(out, "../d") == 0, "a/b/c -> %s", out);   /* 从 /a/b 到 /a/d */

        /*
         * 1.36：目标在 rootfs 之外（共享目录 / 内部存储 / /proc 穿透）时，
         * 必须写翻译后的真实绝对路径 —— 相对路径爬不出 rootfs。
         * 真机复现：apt 把 /mnt/phone/Download/code_..._arm64.deb 软链进
         * /tmp/apt-dpkg-install-XXXXXX/096-code_...deb，dpkg stat 报 ENOENT。
         */
        strcpy(g_cfg.shared, "/storage/emulated/0/AuraASL");
        strcpy(g_cfg.extstorage, "/storage/emulated/0");
        CHECK(wpath_relativize("/data/rootfs/tmp/apt-dpkg-install-P0IiE1/096-code.deb",
                               "/mnt/phone/Download/code.deb", out, sizeof(out)),
              "relativize shared target should succeed");
        CHECK(strcmp(out, "/storage/emulated/0/AuraASL/Download/code.deb") == 0,
              "apt tmp symlink -> %s", out);
        CHECK(wpath_relativize("/data/rootfs/tmp/l", "/sdcard/Download/a.deb", out, sizeof(out)),
              "relativize sdcard target");
        CHECK(strcmp(out, "/storage/emulated/0/Download/a.deb") == 0, "sdcard symlink -> %s", out);
        CHECK(wpath_relativize("/data/rootfs/tmp/l", "/proc/self/fd/0", out, sizeof(out)),
              "relativize proc target");
        CHECK(strcmp(out, "/proc/self/fd/0") == 0, "proc symlink -> %s", out);
        /* rootfs 内的目标仍写相对路径（chroot 语义不变） */
        CHECK(wpath_relativize("/data/rootfs/tmp/l", "/usr/bin/mawk", out, sizeof(out)),
              "relativize rootfs target");
        CHECK(strcmp(out, "../usr/bin/mawk") == 0, "rootfs symlink still relative -> %s", out);
        /* /dev/shm 重定向回 rootfs 内：仍按相对路径走，不能把真实路径写进链接 */
        CHECK(wpath_relativize("/data/rootfs/tmp/l", "/dev/shm/x", out, sizeof(out)),
              "relativize dev/shm target");
        CHECK(strcmp(out, "../dev/shm/x") == 0, "/dev/shm symlink -> %s", out);
        g_cfg.shared[0] = 0;
        g_cfg.extstorage[0] = 0;
    }

    printf("[relativize symlink resolves]\n");
    {
        /*
         * 端到端：按 wpath_relativize 产出的目标在宿主上真建软链，内核必须能
         * stat 到共享目录里的文件（apt 的 /tmp/apt-dpkg-install-xxx/nnn-*.deb 就是这样）。
         */
        char out[WSL1_MAXPATH * 2];
        const char *base = "/tmp/auraasl_symtest";
        if (system("rm -rf /tmp/auraasl_symtest && mkdir -p /tmp/auraasl_symtest/rootfs/tmp /tmp/auraasl_symtest/shared/Download") != 0)
            fprintf(stderr, "mkdir 准备失败\n");
        FILE *f = fopen("/tmp/auraasl_symtest/shared/Download/code.deb", "wb");
        if (f) { fputs("debdata", f); fclose(f); }
        strcpy(g_cfg.rootfs, "/tmp/auraasl_symtest/rootfs");
        strcpy(g_cfg.shared, "/tmp/auraasl_symtest/shared");
        strcpy(g_cfg.extstorage, "/tmp/auraasl_symtest");
        CHECK(wpath_relativize("/tmp/auraasl_symtest/rootfs/tmp/096-code.deb",
                               "/mnt/phone/Download/code.deb", out, sizeof(out)),
              "relativize shared target");
        CHECK(strcmp(out, "/tmp/auraasl_symtest/shared/Download/code.deb") == 0,
              "shared symlink target -> %s", out);
        CHECK(symlink(out, "/tmp/auraasl_symtest/rootfs/tmp/096-code.deb") == 0, "symlink 创建失败");
        struct stat st;
        CHECK(stat("/tmp/auraasl_symtest/rootfs/tmp/096-code.deb", &st) == 0 && st.st_size == 7,
              "dpkg 视角 stat 软链应成功（ENOENT 即真机那个报错）");
        /* 相对路径写法确实会 ENOENT（反证修复有效） */
        CHECK(symlink("../../mnt/phone/Download/code.deb", "/tmp/auraasl_symtest/rootfs/tmp/096-old.deb") == 0,
              "旧写法 symlink");
        CHECK(stat("/tmp/auraasl_symtest/rootfs/tmp/096-old.deb", &st) != 0,
              "旧写法相对路径应找不到文件");
        strcpy(g_cfg.rootfs, "/data/rootfs");
        g_cfg.shared[0] = 0;
        g_cfg.extstorage[0] = 0;
        if (system("rm -rf /tmp/auraasl_symtest") != 0) { }
    }

    /*
     * renameat 的两个参数都是路径，必须各自独立翻译。
     * 旧实现把第一个参数当成 symlinkat 的"链接目标"做了 relative 化，
     * 产出 "pkgcache.bin.HloXl3" 这种相对路径，内核按真实 cwd 解析 -> ENOENT，
     * 于是 apt 写 pkgcache 永远失败（"The package cache file is corrupted"）。
     */
    printf("[rename-paths]\n");
    {
        char a[WSL1_MAXPATH * 2], b[WSL1_MAXPATH * 2];
        char da[WSL1_MAXPATH * 2], db[WSL1_MAXPATH * 2];
        wpath_translate(0, "/var/cache/apt/pkgcache.bin.HloXl3", a, sizeof(a));
        wpath_translate(0, "/var/cache/apt/pkgcache.bin", b, sizeof(b));

        CHECK(a[0] == '/' && b[0] == '/', "rename 两端都必须是绝对路径: [%s] [%s]", a, b);
        CHECK(strstr(a, "/var/cache/apt/") != NULL, "rename src 没被翻译: %s", a);
        CHECK(strstr(b, "/var/cache/apt/") != NULL, "rename dst 没被翻译: %s", b);

        snprintf(da, sizeof(da), "%s", a);
        snprintf(db, sizeof(db), "%s", b);
        char *sa = strrchr(da, '/'), *sb = strrchr(db, '/');
        if (sa) *sa = 0;
        if (sb) *sb = 0;
        CHECK(strcmp(da, db) == 0, "rename 两端落在不同目录: [%s] vs [%s]", da, db);
    }

    /*
     * 相对路径里的 ".." 必须相对 dirfd 解析（fts 用 openat(dirfd, "..")）。
     * 以前一律拿 /proc/<pid>/cwd 拼，dirfd 在 /usr/local 而 cwd 在 / 时
     * 结果会算到根上，fts 的 dev/ino 校验失败后把 errno 设成 ENOENT，
     * rm -rf 于是报 "fts_read failed: No such file or directory"。
     */
    printf("[dirfd relative]\n");
    {
        char out[WSL1_MAXPATH * 2];
        strcpy(g_cfg.rootfs, "/tmp/wsl1testroot");
        if (system("mkdir -p /tmp/wsl1testroot/usr/local /tmp/wsl1testroot/usr/lib /tmp/wsl1testroot/etc /tmp/wsl1outside") != 0)
            fprintf(stderr, "mkdir 准备失败\n");
        int rootfd = open("/tmp/wsl1testroot", O_RDONLY | O_DIRECTORY);
        int localfd = open("/tmp/wsl1testroot/usr/local", O_RDONLY | O_DIRECTORY);
        int outfd = open("/tmp/wsl1outside", O_RDONLY | O_DIRECTORY);

        CHECK(rootfd >= 0 && localfd >= 0 && outfd >= 0, "测试目录打开失败");
        if (rootfd >= 0 && localfd >= 0) {
            wpath_translate_at(getpid(), localfd, "../lib/gcc", out, sizeof(out));
            CHECK(strcmp(out, "/tmp/wsl1testroot/usr/lib/gcc") == 0,
                  "dirfd=usr/local, \"../lib/gcc\" -> %s", out);

            /* .. 不能爬出 rootfs 根 */
            wpath_translate_at(getpid(), rootfd, "../../../etc", out, sizeof(out));
            CHECK(strcmp(out, "/tmp/wsl1testroot/etc") == 0,
                  "dirfd=rootfs, \"../../../etc\" -> %s", out);

            /* 不含 .. 的相对路径交给内核按真实 dirfd 解析，保持原样 */
            wpath_translate_at(getpid(), localfd, "bin", out, sizeof(out));
            CHECK(strcmp(out, "bin") == 0, "无 .. 相对路径 -> %s", out);

            /* AT_FDCWD 也走真实 cwd（这里就是 host 进程自己的 cwd） */
            wpath_translate_at(getpid(), AT_FDCWD, "rel/x", out, sizeof(out));
            CHECK(strcmp(out, "rel/x") == 0, "AT_FDCWD 无 .. -> %s", out);
        }
        if (outfd >= 0) {
            /* rootfs 外的 dirfd 原样放行，不套 rootfs 前缀 */
            wpath_translate_at(getpid(), outfd, "../etc/hostname", out, sizeof(out));
            CHECK(strcmp(out, "../etc/hostname") == 0,
                  "rootfs 外 dirfd 相对路径 -> %s", out);
        }
        if (outfd >= 0) close(outfd);
        if (localfd >= 0) close(localfd);
        if (rootfd >= 0) close(rootfd);
        strcpy(g_cfg.rootfs, "/data/rootfs");
    }

    printf("[clean-fast-path]\n");
    {
        char out[WSL1_MAXPATH * 2], canon[WSL1_MAXPATH], expectb[WSL1_MAXPATH * 2];
        static const char *cases[] = {
            "/", "/etc", "/etc/passwd", "/usr/lib/aarch64-linux-gnu/libc.so.6",
            "/a/./b", "/a/../b", "/a//b", "/a/b/", "/a/b/..", "/...", "/.hidden",
            "/a/.hidden/..", "/..", "/.", "/a/../../b", "//", "/a/b//c", "/a/.../..",
        };
        for (size_t k = 0; k < sizeof(cases) / sizeof(cases[0]); k++) {
            wpath_canon(cases[k], canon, sizeof(canon));
            snprintf(expectb, sizeof(expectb), "%s%s", g_cfg.rootfs, canon);
            wpath_translate(0, cases[k], out, sizeof(out));
            CHECK(strcmp(out, expectb) == 0, "clean/不规则路径 %s -> %s (want %s)",
                  cases[k], out, expectb);
        }
        /* 随机路径：干净快通道与"先 canon 再拼"逐条一致 */
        unsigned rng = 12345u;
        for (int it = 0; it < 5000; it++) {
            char path[512];
            size_t o = 0;
            path[o++] = '/';
            int nseg = 1 + (int)(rng % 6);
            for (int sg = 0; sg < nseg; sg++) {
                rng = rng * 1103515245u + 12345u;
                static const char *names[] = { "aa", "bb", "cc", "dd", ".", "..", "e.txt", "" };
                const char *nm = names[(rng >> 8) % 8];
                size_t l = strlen(nm);
                if (o + l + 2 >= sizeof(path)) break;
                memcpy(path + o, nm, l); o += l;
                if (sg + 1 < nseg) path[o++] = '/';
            }
            path[o] = 0;
            wpath_canon(path, canon, sizeof(canon));
            snprintf(expectb, sizeof(expectb), "%s%s", g_cfg.rootfs, canon);
            wpath_translate(0, path, out, sizeof(out));
            if (strcmp(out, expectb) != 0) {
                CHECK(0, "随机路径 %s -> %s (want %s)", path, out, expectb);
                break;
            }
        }
        /* detranslate 共享目录（1.33 改成原地右移，不再经过临时缓冲） */
        strcpy(g_cfg.shared, "/storage/emulated/0/AuraASL");
        {
            char sb[256];
            strcpy(sb, "/storage/emulated/0/AuraASL/Documents/x.txt");
            wpath_detranslate(sb);
            CHECK(strcmp(sb, "/mnt/phone/Documents/x.txt") == 0, "detranslate shared -> %s", sb);
            strcpy(sb, "/storage/emulated/0/AuraASL");
            wpath_detranslate(sb);
            CHECK(strcmp(sb, "/mnt/phone") == 0, "detranslate shared root -> %s", sb);
        }
        g_cfg.shared[0] = 0;
    }

    printf("[canon]\n");
    {
        char out[512];
        wpath_canon("/x/y/../../z", out, sizeof(out));
        CHECK(strcmp(out, "/z") == 0, "canon = %s", out);
        wpath_canon("../../a", out, sizeof(out));
        CHECK(strcmp(out, "/a") == 0, "canon clamp = %s", out);
    }

    if (fails == 0) printf("\nALL PASS\n");
    else printf("\n%d FAILED\n", fails);
    return fails != 0;
}
