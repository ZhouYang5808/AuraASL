#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""
check_syscalls.py —— 翻译表 syscall 号的构建期体检

为什么需要它
------------
1.9 那一版把整个终端打穿，起因只有一行：

    #ifndef __NR_lchown
    #define __NR_lchown 56      # aarch64 上 56 其实是 openat
    #endif

于是 g_spec 里 openat(56, K_PATH) 和 lchown(56, K_FAKE0) 撞号，后者把前者
顶掉 —— 所有 open() 都返回 fd 0，ld.so 打不开配置和 libc，/system/bin/sh
直接 "Bad file descriptor"，静态探针的 stdin 被 close 掉，屏幕上就是
"fstat 失败 errno=9" 加上回车没反应。三个看起来无关的故障，一个原因。

这个脚本把这类错误变成"构建失败"：拿真实的 asm-generic/unistd.h 把
super.c 里 g_spec 的每一条翻译成号，然后检查

  1. 用到的每个 __NR_xxx 在编译器眼里确实存在（不存在就必须被 #ifdef 包住，
     否则说明有人又手写了常数）；
  2. 没有任何两个条目落在同一个号上；
  3. 几条地基调用的号与预期一致（openat=56, newfstatat=79, execve=221,
     faccessat2=439）—— 防止拿错架构的头文件。
"""

import re
import sys

# 只认 aarch64（asm-generic）必须成立的几条：号错了，整层翻译就是空的
EXPECT = {
    "openat": 56,
    "newfstatat": 79,
    "execve": 221,
    "execveat": 281,
    "faccessat2": 439,
    "readlinkat": 78,
    "renameat": 38,
    "mkdirat": 34,
    "unlinkat": 35,
    "fchownat": 54,
    "socket": 198,
}

ENTRY = re.compile(r"^\s*(P|P2|S2|E|F|S0)\(\s*__NR_(\w+)\s*(?:,\s*(-?\d+)\s*)?(?:,\s*(-?\d+)\s*)?\)")

# 不带宏的裸条目：{ (long)__NR_readlinkat, 1, -1, K_READLINK }。
# 以前这个正则只认 P/P2/S2/E/F，裸条目根本没被体检到 —— socket 这次就是
# 写成裸条目才漏掉的（记 42 条不变，其实表里已经 51 条）。
RAW = re.compile(r"^\s*\{\s*\(long\)\s*__NR_(\w+)\s*,")


def load_numbers(dump):
    """
    直接吃 `clang -dM -E` 的宏转储，而不是自己去解析头文件。

    头文件里的 newfstatat / truncate / statfs 是 __SC_3264() 生成的别名
    （#define __NR_newfstatat __NR3264_fstatat），手工解析必然漏；而编译器
    看到的才是真的。别名在这里做一层解析。
    """
    raw = {}
    for line in open(dump, encoding="utf-8", errors="replace"):
        m = re.match(r"#define\s+__NR_?(\w+)\s+(\S+)\s*$", line)
        if m:
            raw[m.group(1)] = m.group(2)

    nums = {}
    for name in raw:
        seen = set()
        cur = name
        while cur in raw and cur not in seen:
            seen.add(cur)
            val = raw[cur]
            if val.isdigit():
                nums[name] = int(val)
                break
            if val.startswith("__NR_"):
                cur = val[5:]
            elif val.startswith("__NR"):
                cur = val[4:]
            else:
                cur = None
    return nums


def scan_table(source):
    """返回 [(name, lineno, guarded)], guarded=该行是否在 #ifdef __NR_<name> 里"""
    out = []
    guard = []
    for i, line in enumerate(open(source, encoding="utf-8"), 1):
        g = re.match(r"\s*#\s*if(n?def)\s+__NR_(\w+)", line)
        if g:
            # #ifdef / #ifndef 都算"被宏保护"：具体走哪一支由编译器决定
            guard.append((True, g.group(2)))
            continue
        if re.match(r"\s*#\s*endif", line) and guard:
            guard.pop()
            continue
        if re.match(r"\s*#\s*if", line):
            guard.append((False, ""))
            continue
        m = ENTRY.match(line) or RAW.match(line)
        if m:
            name = m.group(2) if m.re is ENTRY else m.group(1)
            g = guard[-1] if guard else (False, "")
            out.append((name, i, g[0] and g[1] == name))
    return out


def main():
    if len(sys.argv) < 3:
        print("用法: check_syscalls.py <宏转储> <super.c>\n"
              "  宏转储这样生成：\n"
              "  $NDK/toolchains/llvm/prebuilt/*/bin/aarch64-linux-android*-clang \\\n"
              "      -dM -E -include asm/unistd.h - </dev/null > /tmp/nr.dump")
        return 2
    header, source = sys.argv[1], sys.argv[2]
    nums = load_numbers(header)
    if not nums:
        print("!! 无法从 %s 解析出 syscall 号" % header)
        return 2

    entries = scan_table(source)
    if len(entries) < 30:
        print("!! 只从 %s 解析到 %d 条翻译表，解析规则可能已失效" % (source, len(entries)))
        return 2

    bad = []
    seen = {}
    for name, line, guarded in entries:
        if name not in nums:
            if not guarded:
                bad.append("第 %d 行 __NR_%s 在头文件里不存在，且没有被 #ifdef 包住"
                           "（很可能是手写常数，1.9 的事故就是它）" % (line, name))
            continue
        nr = nums[name]
        if nr in seen:
            pname, pline = seen[nr]
            bad.append("syscall %d 撞号：第 %d 行 %s 与第 %d 行 %s"
                       % (nr, pline, pname, line, name))
            continue
        seen[nr] = (name, line)

    for name, want in EXPECT.items():
        got = nums.get(name)
        if got != want:
            bad.append("%s 的号是 %s，预期 %d（拿错架构的头文件了？）" % (name, got, want))

    if bad:
        print("!! syscall 翻译表体检失败：")
        for b in bad:
            print("   - " + b)
        return 1

    print("   syscall 翻译表 OK：%d 条，无撞号，号码与 asm-generic 一致" % len(seen))
    return 0


if __name__ == "__main__":
    sys.exit(main())
