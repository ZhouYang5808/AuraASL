package android.view;

public class MotionEvent {
    public static final int ACTION_DOWN = 0;
    public static final int ACTION_UP = 1;
    public static final int ACTION_MOVE = 2;
    public static final int ACTION_CANCEL = 3;
    public static final int ACTION_POINTER_DOWN = 5;
    public static final int ACTION_POINTER_UP = 6;

    private int action;
    private float x, y;

    public static MotionEvent obtain(int action, float x, float y) {
        MotionEvent e = new MotionEvent();
        e.action = action;
        e.x = x;
        e.y = y;
        return e;
    }

    public int getActionMasked() { return action; }
    public int getActionIndex() { return 0; }
    public int getPointerCount() { return 1; }
    public int getPointerId(int i) { return 0; }
    public float getX() { return x; }
    public float getY() { return y; }
    public float getX(int i) { return x; }
    public float getY(int i) { return y; }
}
