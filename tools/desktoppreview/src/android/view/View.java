package android.view;

import android.content.Context;
import android.content.res.Resources;
import android.graphics.Canvas;

public class View {
    private final Context ctx;

    public View(Context c) { ctx = c; }

    public Context getContext() { return ctx; }
    public Resources getResources() { return ctx.getResources(); }
    public void setFocusable(boolean b) {}
    public void setClickable(boolean b) {}
    public void invalidate() {}
    public void postInvalidate() {}

    protected void onSizeChanged(int w, int h, int ow, int oh) {}
    protected void onDraw(Canvas c) {}
    protected void onAttachedToWindow() {}
    protected void onDetachedFromWindow() {}
    public boolean onTouchEvent(MotionEvent e) { return false; }

    public final void shimResize(int w, int h) { onSizeChanged(w, h, 0, 0); }
    public final void shimDraw(Canvas c) { onDraw(c); }
}
