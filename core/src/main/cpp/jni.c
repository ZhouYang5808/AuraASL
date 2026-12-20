/*
 * jni.c - 给 CoreService 用的 JNI 桥
 */
#include <jni.h>
#include <stdlib.h>
#include <string.h>
#include "wsl1.h"
#include "log.h"

static char **to_cstr_array(JNIEnv *env, jobjectArray arr, int *out_n)
{
    int n = arr ? (*env)->GetArrayLength(env, arr) : 0;
    char **v = calloc((size_t)n + 1, sizeof(char *));
    if (!v) return NULL;
    for (int i = 0; i < n; i++) {
        jstring s = (jstring)(*env)->GetObjectArrayElement(env, arr, i);
        const char *c = s ? (*env)->GetStringUTFChars(env, s, NULL) : NULL;
        v[i] = c ? strdup(c) : NULL;
        if (c) (*env)->ReleaseStringUTFChars(env, s, c);
        if (s) (*env)->DeleteLocalRef(env, s);
    }
    v[n] = NULL;
    *out_n = n;
    return v;
}

static void free_cstr_array(char **v, int n)
{
    if (!v) return;
    for (int i = 0; i < n; i++) free(v[i]);
    free(v);
}

JNIEXPORT jint JNICALL
Java_com_auraasl_core_Native_startSession(JNIEnv *env, jclass cls,
                                       jstring rootfs, jstring fakedir,
                                       jstring shared, jstring extstorage,
                                       jobjectArray argv, jobjectArray envp,
                                       jint cols, jint rows,
                                       jint fake_root, jint verbose,
                                       jintArray out)
{
    const char *r = (*env)->GetStringUTFChars(env, rootfs, NULL);
    const char *f = (*env)->GetStringUTFChars(env, fakedir, NULL);
    const char *sh = shared ? (*env)->GetStringUTFChars(env, shared, NULL) : NULL;
    const char *ex = extstorage ? (*env)->GetStringUTFChars(env, extstorage, NULL) : NULL;
    int an = 0, en = 0;
    char **av = to_cstr_array(env, argv, &an);
    char **ev = to_cstr_array(env, envp, &en);
    int master = -1;
    int id = -1;

    (void)cls;
    if (r && f && av && an > 0) {
        id = session_spawn(r, f, sh, ex, av, ev, cols, rows, fake_root, verbose, &master);
    }
    if (id >= 0 && out) {
        jint v[1] = { (jint)id };
        (*env)->SetIntArrayRegion(env, out, 0, 1, v);
    }

    free_cstr_array(av, an);
    free_cstr_array(ev, en);
    if (r) (*env)->ReleaseStringUTFChars(env, rootfs, r);
    if (f) (*env)->ReleaseStringUTFChars(env, fakedir, f);
    if (sh) (*env)->ReleaseStringUTFChars(env, shared, sh);
    if (ex) (*env)->ReleaseStringUTFChars(env, extstorage, ex);
    return (jint)master;
}

JNIEXPORT void JNICALL
Java_com_auraasl_core_Native_closeSession(JNIEnv *env, jclass cls, jint id)
{
    (void)env; (void)cls;
    session_close((int)id);
}

/*
 * 返回进程内环形缓冲区里的最近日志。
 * 终端在"连接成功但没有任何输出"时会把这段直接打到屏幕上，
 * 这样不带 adb 也能看出是哪一步卡住了。
 */
JNIEXPORT jstring JNICALL
Java_com_auraasl_core_Native_logTail(JNIEnv *env, jclass cls)
{
    static char buf[16384];
    (void)cls;
    wsl1_log_tail(buf, sizeof(buf));
    return (*env)->NewStringUTF(env, buf);
}

/*
 * 让核心立刻转储一次现场（state/wchan/syscall），随后 Java 侧再取 logTail()
 * 就能看到"此刻每个访客进程停在哪儿"。以前只能等看门狗，而看门狗有去抖，
 * 报过一次就不再报，apt 那种每 10 秒抖一下的场景根本等不到。
 */
JNIEXPORT jint JNICALL
Java_com_auraasl_core_Native_coreProbe(JNIEnv *env, jclass cls)
{
    (void)env; (void)cls;
    wsl1_probe();
    return 0;
}

/*
 * 终端「自检」：返回一段可直接贴到屏幕上的结论。
 * 一次回答两个问题——PTY 现在是 raw 还是 canonical（bash 有没有进交互模式），
 * 以及绕过 Java 从 master 直接写命令能不能到达 guest。
 */
JNIEXPORT jstring JNICALL
Java_com_auraasl_core_Native_coreSelftest(JNIEnv *env, jclass cls, jint id)
{
    char buf[1024];
    (void)cls;
    buf[0] = 0;
    session_selftest((int)id, buf, sizeof(buf));
    return (*env)->NewStringUTF(env, buf);
}

/* Java 侧写一行到核心环形日志（截图里就能看到开会话时选的命令/状态） */
JNIEXPORT void JNICALL
Java_com_auraasl_core_Native_log(JNIEnv *env, jclass cls, jstring msg)
{
    (void)cls;
    if (!msg) return;
    const char *s = (*env)->GetStringUTFChars(env, msg, NULL);
    if (s) {
        WLOG("%s", s);
        (*env)->ReleaseStringUTFChars(env, msg, s);
    }
}

JNIEXPORT jstring JNICALL
Java_com_auraasl_core_Native_version(JNIEnv *env, jclass cls)
{
    (void)cls;
    /*
     * 带编译时间：终端上点「诊断」第一行就是它。
     * 之前版本串是个常量，装没装上、装的是哪一版根本看不出来
     * （这次就是靠 "err=95" 这种日志格式才反推出设备上跑的是旧核心）。
     */
    return (*env)->NewStringUTF(env,
        "AuraASL/1.31 (built " __DATE__ " " __TIME__ ")");
}
