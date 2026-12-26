package android.view;

public class MotionEvent {
    public static final int ACTION_DOWN = 0;
    public static final int ACTION_UP = 1;
    public static final int ACTION_MOVE = 2;
    public static final int ACTION_CANCEL = 3;
    public static final int ACTION_POINTER_DOWN = 5;
    public static final int ACTION_POINTER_UP = 6;

    private int action;
    private int actionIndex;
    private int[] ids;
    private float[] xs, ys;

    public static MotionEvent obtain(int action, float x, float y) {
        return obtainMulti(action, 0, new int[]{0}, new float[]{x}, new float[]{y});
    }

    public static MotionEvent obtainMulti(int action, int actionIndex, int[] ids, float[] xs, float[] ys) {
        MotionEvent e = new MotionEvent();
        e.action = action;
        e.actionIndex = actionIndex;
        e.ids = ids.clone();
        e.xs = xs.clone();
        e.ys = ys.clone();
        return e;
    }

    public int getActionMasked() { return action; }
    public int getActionIndex() { return actionIndex; }
    public int getPointerCount() { return ids.length; }
    public int getPointerId(int i) { return ids[i]; }
    public float getX() { return xs[0]; }
    public float getY() { return ys[0]; }
    public float getX(int i) { return xs[i]; }
    public float getY(int i) { return ys[i]; }
}
