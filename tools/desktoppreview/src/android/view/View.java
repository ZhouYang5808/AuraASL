package android.view;

import android.content.Context;
import android.content.res.Resources;
import android.graphics.Canvas;

public class View {
    private static final class Pending {
        Runnable r;
        long due;
    }

    private static final java.util.ArrayList<Pending> PENDING = new java.util.ArrayList<>();

    private final Context ctx;

    public View(Context c) { ctx = c; }

    public Context getContext() { return ctx; }
    public Resources getResources() { return ctx.getResources(); }
    public void setFocusable(boolean b) {}
    public void setClickable(boolean b) {}
    public void invalidate() {}
    public void postInvalidate() {}
    public boolean performHapticFeedback(int effect) { return false; }

    public boolean post(Runnable r) {
        if (r != null) r.run();
        return true;
    }

    public boolean postDelayed(Runnable r, long delayMs) {
        Pending p = new Pending();
        p.r = r;
        p.due = System.currentTimeMillis() + delayMs;
        PENDING.add(p);
        return true;
    }

    public void removeCallbacks(Runnable r) {
        for (int i = PENDING.size() - 1; i >= 0; i--) {
            if (PENDING.get(i).r == r) PENDING.remove(i);
        }
    }

    /** 预览机用：把到期的延时任务跑一遍（模拟 UI 线程定时回调） */
    public final void shimRunPending() {
        long now = System.currentTimeMillis();
        java.util.ArrayList<Pending> due = new java.util.ArrayList<>();
        for (Pending p : PENDING) if (p.due <= now) due.add(p);
        for (Pending p : due) {
            PENDING.remove(p);
            p.r.run();
        }
    }

    protected void onSizeChanged(int w, int h, int ow, int oh) {}
    protected void onDraw(Canvas c) {}
    protected void onAttachedToWindow() {}
    protected void onDetachedFromWindow() {}
    public boolean onTouchEvent(MotionEvent e) { return false; }

    public final void shimResize(int w, int h) { onSizeChanged(w, h, 0, 0); }
    public final void shimDraw(Canvas c) { onDraw(c); }
}
