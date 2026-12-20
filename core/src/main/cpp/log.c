/*
 * log.c - logcat + 进程内环形缓冲区
 *
 * 真机上出问题时最常见的情况是：终端一片空白，用户手上没有 adb。
 * 所以把最近 16KB 日志留在内存里，由 jni 的 logTail() 交给终端显示。
 */
#ifdef __ANDROID__

#include <stdio.h>
#include <string.h>
#include <stdarg.h>
#include <time.h>
#include <pthread.h>
#include <android/log.h>
#include "log.h"

#define RING_SIZE (16 * 1024)

static char  g_ring[RING_SIZE];
static size_t g_used;
static pthread_mutex_t g_lock = PTHREAD_MUTEX_INITIALIZER;

static char prio_char(int p)
{
    switch (p) {
    case ANDROID_LOG_VERBOSE: return 'V';
    case ANDROID_LOG_DEBUG:   return 'D';
    case ANDROID_LOG_WARN:    return 'W';
    case ANDROID_LOG_ERROR:   return 'E';
    default:                  return 'I';
    }
}

void wsl1_log_emit(int prio, const char *fmt, ...)
{
    char line[512];
    char msg[384];
    va_list ap;
    int n, head;

    va_start(ap, fmt);
    vsnprintf(msg, sizeof(msg), fmt, ap);
    va_end(ap);

    __android_log_write(prio, "AuraASL", msg);

    struct timespec ts;
    clock_gettime(CLOCK_MONOTONIC, &ts);
    head = (int)(ts.tv_sec % 100000);
    n = snprintf(line, sizeof(line), "%5d.%03d %c %s\n",
                 head, (int)(ts.tv_nsec / 1000000), prio_char(prio), msg);
    if (n <= 0) return;
    if (n >= (int)sizeof(line)) n = (int)sizeof(line) - 1;

    pthread_mutex_lock(&g_lock);
    /* 放不下就丢掉最早的一半：日志只要"最近发生了什么"，不需要全量 */
    if (g_used + (size_t)n > RING_SIZE) {
        size_t drop = g_used / 2;
        memmove(g_ring, g_ring + drop, g_used - drop);
        g_used -= drop;
        if (g_used + (size_t)n > RING_SIZE) g_used = 0;
    }
    memcpy(g_ring + g_used, line, (size_t)n);
    g_used += (size_t)n;
    pthread_mutex_unlock(&g_lock);
}

void wsl1_log_tail(char *out, size_t cap)
{
    if (!out || cap == 0) return;
    pthread_mutex_lock(&g_lock);
    size_t n = g_used < cap - 1 ? g_used : cap - 1;
    /* 从尾部取，尽量不从半行开始 */
    size_t start = g_used - n;
    if (start > 0) {
        char *nl = memchr(g_ring + start, '\n', n);
        if (nl) {
            size_t adv = (size_t)(nl - (g_ring + start)) + 1;
            start += adv;
            n -= adv;
        }
    }
    memcpy(out, g_ring + start, n);
    out[n] = 0;
    pthread_mutex_unlock(&g_lock);
}

void wsl1_log_clear(void)
{
    pthread_mutex_lock(&g_lock);
    g_used = 0;
    pthread_mutex_unlock(&g_lock);
}

#endif /* __ANDROID__ */
