/*
 * pty.c - 桌面终端只需要一个 native 能力：给跨进程拿到的 PTY master 改窗口大小。
 * android.system.Os 没有导出 ioctl，所以走一小段 JNI。
 */
#include <jni.h>
#include <termios.h>
#include <sys/ioctl.h>
#include <unistd.h>

JNIEXPORT jint JNICALL
Java_com_AuraASL_desktop_Pty_nativeResize(JNIEnv *env, jclass cls, jint fd, jint cols, jint rows)
{
    struct winsize ws;
    (void)env; (void)cls;
    ws.ws_row = (unsigned short)(rows > 0 ? rows : 24);
    ws.ws_col = (unsigned short)(cols > 0 ? cols : 80);
    ws.ws_xpixel = 0;
    ws.ws_ypixel = 0;
    return ioctl(fd, TIOCSWINSZ, &ws) == 0 ? 0 : -1;
}
