package android.view.animation;

public class DecelerateInterpolator implements android.animation.TimeInterpolator {
    public DecelerateInterpolator() {}
    @Override public float getInterpolation(float input) { return (float) (1.0 - Math.pow(1.0 - input, 2)); }
}
