/*
 * test_elf.c - 1.33 exec 计划构建的正确性测试（host，需要 ptrace）
 *
 * 覆盖：
 *   - probe_exec：一次 open 同时判 shebang / 动态 ELF 的 PT_INTERP；
 *   - plan_dynamic：字符串池一次写入 + argv 指针数组 + plan.path_addr；
 *   - plan_script：动态解释器（外层套 ld.so）与缺失解释器（静态分支）；
 *   - argv 字符串总长 > 48KB 时回退逐串写入仍然成功；
 *   - translate_libpath 的 rootfs 缓存（连续两次得到同一路径串）。
 *
 * 用宿主自己的动态 ELF（/bin/true 与 ld-linux）构造一个假 rootfs；
 * probe_exec 只看 ELF 结构，不看架构。
 */
#define _GNU_SOURCE
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <stdint.h>
#include <unistd.h>
#include <errno.h>
#include <fcntl.h>
#include <elf.h>
#include <sys/mman.h>
#include <sys/stat.h>
#include <sys/ptrace.h>
#include <sys/wait.h>
#include "wsl1.h"

#pragma GCC diagnostic ignored "-Wformat-truncation"

int wsl1_tty_path(pid_t tid, char *out, size_t cap)
{
    (void)tid; (void)out; (void)cap;
    return 0;
}

static int fails;

static void check(int cond, const char *msg)
{
    if (!cond) { fails++; printf("FAIL: %s\n", msg); }
}

static int mkdir_p(const char *path)
{
    char tmp[PATH_MAX];
    snprintf(tmp, sizeof(tmp), "%s", path);
    for (char *p = tmp + 1; *p; p++) {
        if (*p == '/') {
            *p = 0;
            if (mkdir(tmp, 0755) && errno != EEXIST) return -1;
            *p = '/';
        }
    }
    if (mkdir(tmp, 0755) && errno != EEXIST) return -1;
    return 0;
}

static int copy_file(const char *src, const char *dst)
{
    int in = open(src, O_RDONLY);
    int out;
    char buf[65536];
    ssize_t n;

    if (in < 0) return -1;
    out = open(dst, O_WRONLY | O_CREAT | O_TRUNC, 0755);
    if (out < 0) { close(in); return -1; }
    while ((n = read(in, buf, sizeof(buf))) > 0) {
        ssize_t off = 0;
        while (off < n) {
            ssize_t w = write(out, buf + off, (size_t)(n - off));
            if (w <= 0) { close(in); close(out); return -1; }
            off += w;
        }
    }
    close(in);
    close(out);
    return n < 0 ? -1 : 0;
}

static int write_text(const char *path, const char *s)
{
    int fd = open(path, O_WRONLY | O_CREAT | O_TRUNC, 0755);
    size_t n = strlen(s);
    if (fd < 0) return -1;
    if (write(fd, s, n) != (ssize_t)n) { close(fd); return -1; }
    close(fd);
    return 0;
}

static int find_interp(const char *path, char *out, size_t cap)
{
    int fd = open(path, O_RDONLY);
    Elf64_Ehdr eh;
    Elf64_Phdr ph[64];
    int num, ret = -1;

    if (fd < 0) return -1;
    if (pread(fd, &eh, sizeof(eh), 0) != (ssize_t)sizeof(eh)) { close(fd); return -1; }
    num = eh.e_phnum > 64 ? 64 : eh.e_phnum;
    if (num <= 0 ||
        pread(fd, ph, (size_t)num * sizeof(ph[0]), (off_t)eh.e_phoff)
            != (ssize_t)((size_t)num * sizeof(ph[0]))) {
        close(fd);
        return -1;
    }
    for (int i = 0; i < num; i++) {
        if (ph[i].p_type == PT_INTERP && ph[i].p_filesz > 0 &&
            ph[i].p_filesz < cap &&
            pread(fd, out, ph[i].p_filesz, (off_t)ph[i].p_offset) == (ssize_t)ph[i].p_filesz) {
            out[ph[i].p_filesz] = 0;
            ret = 0;
            break;
        }
    }
    close(fd);
    return ret;
}

static int read_arg(pid_t pid, uintptr_t addr, char *out, size_t cap)
{
    return wmem_readstr(pid, addr, out, cap);
}

static int check_argv(pid_t pid, const struct exec_plan *plan, const char *what,
                      const char *const *expect, int n)
{
    uintptr_t arr[64];
    char got[64][512];
    int ok = 1;

    if (plan->argc != n) {
        printf("FAIL: %s argc=%d，期望 %d\n", what, plan->argc, n);
        return 0;
    }
    if (n + 1 > (int)(sizeof(arr) / sizeof(arr[0]))) return 0;
    if (wmem_read(pid, plan->argv_addr, arr, (size_t)(n + 1) * sizeof(uintptr_t))) {
        printf("FAIL: %s 读 argv 指针数组失败\n", what);
        return 0;
    }
    for (int i = 0; i < n; i++) {
        if (!arr[i]) { printf("FAIL: %s argv[%d] 为 NULL\n", what, i); ok = 0; continue; }
        if (read_arg(pid, arr[i], got[i], sizeof(got[i]))) {
            printf("FAIL: %s 读 argv[%d] 失败\n", what, i);
            ok = 0;
            continue;
        }
        if (strcmp(got[i], expect[i])) {
            printf("FAIL: %s argv[%d]=[%s] 期望 [%s]\n", what, i, got[i], expect[i]);
            ok = 0;
        }
    }
    if (arr[n] != 0) { printf("FAIL: %s argv 未以 NULL 结尾\n", what); ok = 0; }
    return ok;
}

int main(void)
{
    char tmp[] = "/tmp/auraasl_elf_XXXXXX";
    char root[PATH_MAX], libs[WSL1_MAXPATH * 2];
    char p1[PATH_MAX], p2[PATH_MAX], p3[PATH_MAX], p4[PATH_MAX], p5[PATH_MAX];
    struct exec_plan plan;

    if (!mkdtemp(tmp)) { perror("mkdtemp"); return 1; }
    snprintf(root, sizeof(root), "%s/rootfs", tmp);

    snprintf(p1, sizeof(p1), "%s/usr/bin", root);
    snprintf(p2, sizeof(p2), "%s/lib64", root);
    snprintf(p3, sizeof(p3), "%s/bin", root);
    if (mkdir_p(p1) || mkdir_p(p2) || mkdir_p(p3)) {
        perror("mkdir_p");
        return 1;
    }

    char host_interp[512], interp_dir[PATH_MAX], ld_dst[PATH_MAX];
    const char *env_src = "/usr/bin/env";
    if (find_interp("/bin/true", host_interp, sizeof(host_interp))) {
        printf("FAIL: 无法从 /bin/true 读 PT_INTERP\n");
        return 1;
    }
    if (access(env_src, R_OK)) env_src = "/bin/env";

    snprintf(p1, sizeof(p1), "%s/usr/bin/hello", root);
    if (copy_file("/bin/true", p1)) { perror("copy true"); return 1; }
    snprintf(p2, sizeof(p2), "%s/usr/bin/env", root);
    if (copy_file(env_src, p2)) { perror("copy env"); return 1; }
    snprintf(interp_dir, sizeof(interp_dir), "%s", host_interp);
    {
        char *sl = strrchr(interp_dir, '/');
        if (!sl) { printf("FAIL: 奇怪的 PT_INTERP: %s\n", host_interp); return 1; }
        *sl = 0;
        snprintf(ld_dst, sizeof(ld_dst), "%s%s", root, interp_dir);
        if (mkdir_p(ld_dst)) { perror("mkdir interp dir"); return 1; }
    }
    snprintf(ld_dst, sizeof(ld_dst), "%s%s", root, host_interp);
    if (copy_file(host_interp, ld_dst)) { perror("copy ld"); return 1; }
    snprintf(p4, sizeof(p4), "%s/usr/bin/script", root);
    if (write_text(p4, "#!/usr/bin/env sh\necho hi\n")) { perror("write script"); return 1; }
    snprintf(p5, sizeof(p5), "%s/usr/bin/miss", root);
    if (write_text(p5, "#!/bin/missing arg1\n")) { perror("write miss"); return 1; }

    g_cfg.fake_root = 1;
    g_cfg.fake_uname = 1;
    g_cfg.seccomp = 1;
    snprintf(g_cfg.rootfs, sizeof(g_cfg.rootfs), "%s", root);
    snprintf(g_cfg.fakedir, sizeof(g_cfg.fakedir), "%s/.auraasl", root);
    g_cfg.shared[0] = 0;
    g_cfg.extstorage[0] = 0;

    /* 子进程：建一块可写的“栈”区域，停住等父进程读写 */
    pid_t pid = fork();
    if (pid < 0) { perror("fork"); return 1; }
    if (pid == 0) {
        void *m = mmap((void *)0x50000000UL, 0x20000, PROT_READ | PROT_WRITE,
                       MAP_PRIVATE | MAP_ANONYMOUS | MAP_FIXED, -1, 0);
        if (m == MAP_FAILED) _exit(1);
        if (ptrace(PTRACE_TRACEME, 0, 0, 0)) _exit(2);
        raise(SIGSTOP);
        for (;;) pause();
    }
    int st = 0;
    if (waitpid(pid, &st, 0) < 0 || !WIFSTOPPED(st)) {
        printf("FAIL: 子进程没有停下\n");
        return 1;
    }
    uintptr_t scratch_top = 0x50000000UL + 0x20000;

    /* ---- A) 动态 ELF：ld.so --library-path [--argv0] realpath args ---- */
    {
        char *av[] = { "/usr/bin/hello", "alpha", "beta", NULL };
        char real[PATH_MAX], ldreal[PATH_MAX];
        char libexp[WSL1_MAXPATH * 2];
        char *expect[12];
        int n = 0;

        snprintf(real, sizeof(real), "%s/usr/bin/hello", root);
        snprintf(ldreal, sizeof(ldreal), "%s%s", root, host_interp);
        snprintf(libexp, sizeof(libexp),
                 "%s/usr/local/lib:%s/lib/aarch64-linux-gnu:%s/usr/lib/aarch64-linux-gnu:%s/lib:%s/usr/lib",
                 root, root, root, root, root);

        memset(&plan, 0, sizeof(plan));
        wmem_scratch_reset_at(pid, scratch_top);
        check(exec_build_plan(pid, "/usr/bin/hello", real, av, &plan) == 0,
              "动态 ELF plan 构建返回 0");
        check(plan.valid == 1, "动态 ELF plan.valid = 1");
        check(strcmp(plan.path, ldreal) == 0, "动态 ELF plan.path = 翻译后的 ld.so");
        /* 1.37：/proc/self/exe 要回报逻辑程序路径，而不是 ld.so */
        check(strcmp(plan.exe, "/usr/bin/hello") == 0, "动态 ELF plan.exe = 逻辑程序路径");
        check(plan.path_addr != 0, "动态 ELF plan.path_addr 非 0");
        if (plan.path_addr) {
            char got[PATH_MAX];
            check(wmem_readstr(pid, plan.path_addr, got, sizeof(got)) == 0 &&
                  strcmp(got, plan.path) == 0, "plan.path_addr 指向同一字符串");
        }

        expect[n++] = host_interp;
        expect[n++] = "--library-path";
        expect[n++] = libexp;
        expect[n++] = "--argv0";
        expect[n++] = "/usr/bin/hello";
        expect[n++] = real;
        expect[n++] = "alpha";
        expect[n++] = "beta";
        check_argv(pid, &plan, "动态 ELF", (const char *const *)expect, n);
        snprintf(libs, sizeof(libs), "%s", libexp);

        /* 第二次：translate_libpath 走缓存，结果必须完全一致 */
        memset(&plan, 0, sizeof(plan));
        wmem_scratch_reset_at(pid, scratch_top);
        check(exec_build_plan(pid, "/usr/bin/hello", real, av, &plan) == 0 && plan.valid,
              "第二次动态 ELF plan 成功（libpath 缓存）");
        char gotlib[WSL1_MAXPATH * 2];
        if (plan.argc == n && plan.argv_addr) {
            uintptr_t p[3];
            check(wmem_read(pid, plan.argv_addr, p, sizeof(p)) == 0 &&
                  wmem_readstr(pid, p[2], gotlib, sizeof(gotlib)) == 0 &&
                  strcmp(gotlib, libs) == 0, "libpath 缓存后输出一致");
        }
    }

    /* ---- B) 脚本 + 动态解释器：外层再套一层 ld.so ---- */
    {
        char *av[] = { "/usr/bin/script", "arg1", NULL };
        char real[PATH_MAX], envreal[PATH_MAX], ldreal[PATH_MAX];
        char libexp[WSL1_MAXPATH * 2];
        char *expect[16];
        int n = 0;

        snprintf(real, sizeof(real), "%s/usr/bin/script", root);
        snprintf(envreal, sizeof(envreal), "%s/usr/bin/env", root);
        snprintf(ldreal, sizeof(ldreal), "%s%s", root, host_interp);
        snprintf(libexp, sizeof(libexp),
                 "%s/usr/local/lib:%s/lib/aarch64-linux-gnu:%s/usr/lib/aarch64-linux-gnu:%s/lib:%s/usr/lib",
                 root, root, root, root, root);

        memset(&plan, 0, sizeof(plan));
        wmem_scratch_reset_at(pid, scratch_top);
        check(exec_build_plan(pid, "/usr/bin/script", real, av, &plan) == 0,
              "脚本 plan 构建返回 0");
        check(plan.valid == 1, "脚本 plan.valid = 1");
        check(strcmp(plan.path, ldreal) == 0, "脚本 plan.path = ld.so 真实路径");
        check(strcmp(plan.exe, "/usr/bin/env") == 0, "脚本 plan.exe = 解释器路径");
        expect[n++] = host_interp;
        expect[n++] = "--library-path";
        expect[n++] = libexp;
        expect[n++] = "--argv0";
        expect[n++] = host_interp;
        expect[n++] = envreal;
        expect[n++] = "sh";
        expect[n++] = "/usr/bin/script";
        expect[n++] = "arg1";
        check_argv(pid, &plan, "脚本动态解释器", (const char *const *)expect, n);
    }

    /* ---- C) 脚本 + 缺失解释器：静态分支，直接 exec 解释器 ---- */
    {
        char *av[] = { "/usr/bin/miss", NULL };
        char real[PATH_MAX], itrans[PATH_MAX];
        char *expect[8];
        int n = 0;

        snprintf(real, sizeof(real), "%s/usr/bin/miss", root);
        snprintf(itrans, sizeof(itrans), "%s/bin/missing", root);

        memset(&plan, 0, sizeof(plan));
        wmem_scratch_reset_at(pid, scratch_top);
        check(exec_build_plan(pid, "/usr/bin/miss", real, av, &plan) == 0,
              "缺失解释器脚本 plan 返回 0");
        check(plan.valid == 1, "缺失解释器脚本 plan.valid = 1");
        check(strcmp(plan.path, itrans) == 0, "缺失解释器脚本 plan.path = 翻译后的解释器");
        check(strcmp(plan.exe, "/bin/missing") == 0, "缺失解释器脚本 plan.exe = 解释器虚拟路径");
        expect[n++] = "/bin/missing";
        expect[n++] = "arg1";
        expect[n++] = "/usr/bin/miss";
        check_argv(pid, &plan, "脚本静态分支", (const char *const *)expect, n);
    }

    /* ---- D) 超长 argv：字符串池 > 48KB 回退逐串写入仍必须成功 ---- */
    {
        char big[2048];
        char *av[34];
        char real[PATH_MAX];
        int i;

        memset(big, 'x', sizeof(big) - 1);
        big[sizeof(big) - 1] = 0;
        av[0] = "/usr/bin/hello";
        for (i = 1; i <= 30; i++) av[i] = big;
        av[31] = NULL;

        snprintf(real, sizeof(real), "%s/usr/bin/hello", root);
        memset(&plan, 0, sizeof(plan));
        wmem_scratch_reset_at(pid, scratch_top);
        check(exec_build_plan(pid, "/usr/bin/hello", real, av, &plan) == 0,
              "超长 argv plan 构建返回 0");
        check(plan.valid == 1, "超长 argv plan.valid = 1");
        check(plan.argc == 6 + 30, "超长 argv argc = 36");
        if (plan.argv_addr) {
            uintptr_t arr[40], last;
            char got[2048];
            check(wmem_read(pid, plan.argv_addr, arr, sizeof(arr)) == 0 &&
                  arr[36] == 0, "超长 argv 以 NULL 结尾");
            last = arr[35];
            check(last && wmem_readstr(pid, last, got, sizeof(got)) == 0 &&
                  strcmp(got, big) == 0, "超长 argv 最后一个参数完整");
        }
    }

    /* ---- E) 不存在的文件 / 目录：返回 -1 ---- */
    {
        char *av[] = { "/nope", NULL };
        char real[PATH_MAX];
        snprintf(real, sizeof(real), "%s/nope", root);
        memset(&plan, 0, sizeof(plan));
        wmem_scratch_reset_at(pid, scratch_top);
        check(exec_build_plan(pid, "/nope", real, av, &plan) == -1, "不存在的目标返回 -1");
        snprintf(real, sizeof(real), "%s/usr", root);
        check(exec_build_plan(pid, "/usr", real, av, &plan) == -1, "目录目标返回 -1");
    }

    ptrace(PTRACE_KILL, pid, 0, 0);
    waitpid(pid, NULL, 0);

    /* 清理临时树（失败也无所谓，/tmp 下） */
    {
        char cmd[PATH_MAX + 32];
        snprintf(cmd, sizeof(cmd), "rm -rf '%s'", tmp);
        if (system(cmd) != 0) { /* ignore */ }
    }

    if (fails) {
        printf("ELF PLAN: %d FAILED\n", fails);
        return 1;
    }
    printf("ELF PLAN PASS\n");
    return 0;
}
