#ifndef WSL1_LOG_H
#define WSL1_LOG_H

/*
 * 日志同时写两个地方：
 *   1) logcat（adb 调试）
 *   2) 进程内的环形缓冲区（jni 的 logTail() 读它）
 * 第二项是为了"没带电脑也能排查"：终端静默时把最近几十行直接打到屏幕上。
 */
#ifdef __ANDROID__

#include <android/log.h>
#include <stddef.h>

void wsl1_log_emit(int prio, const char *fmt, ...);
void wsl1_log_tail(char *out, size_t cap);
void wsl1_log_clear(void);

#define WLOG(...) wsl1_log_emit(ANDROID_LOG_INFO,  __VA_ARGS__)
#define WERR(...) wsl1_log_emit(ANDROID_LOG_ERROR, __VA_ARGS__)
#define WDBG(...) do { if (g_cfg.verbose) wsl1_log_emit(ANDROID_LOG_DEBUG, __VA_ARGS__); } while (0)

#else

#include <stdio.h>

#define WLOG(...) do { fprintf(stderr, "[AuraASL] "); fprintf(stderr, __VA_ARGS__); fputc('\n', stderr); } while (0)
#define WERR(...) do { fprintf(stderr, "[AuraASL!] "); fprintf(stderr, __VA_ARGS__); fputc('\n', stderr); } while (0)
#define WDBG(...) do { if (g_cfg.verbose) { fprintf(stderr, "[AuraASL.] "); fprintf(stderr, __VA_ARGS__); fputc('\n', stderr); } } while (0)

#endif

#endif
