package android.graphics;

/** 预览机最小 Rect 桩（drawBitmap 的源 / 目标矩形） */
public class Rect {
    public int left, top, right, bottom;

    public Rect() {}

    public Rect(int left, int top, int right, int bottom) {
        this.left = left;
        this.top = top;
        this.right = right;
        this.bottom = bottom;
    }
}
