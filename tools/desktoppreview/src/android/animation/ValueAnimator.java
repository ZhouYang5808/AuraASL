package android.animation;

public class ValueAnimator {
    public interface AnimatorUpdateListener {
        void onAnimationUpdate(ValueAnimator animation);
    }

    private AnimatorUpdateListener listener;
    private Object value;

    public static ValueAnimator ofFloat(float... values) {
        ValueAnimator a = new ValueAnimator();
        a.value = values.length > 0 ? values[values.length - 1] : 0f;
        return a;
    }

    public ValueAnimator setDuration(long ms) { return this; }
    public void setInterpolator(TimeInterpolator i) {}
    public void addUpdateListener(AnimatorUpdateListener l) { listener = l; }
    public void start() { if (listener != null) listener.onAnimationUpdate(this); }
    public void cancel() {}
    public Object getAnimatedValue() { return value; }
}
