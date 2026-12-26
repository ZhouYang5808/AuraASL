package android.content.res;

import android.util.DisplayMetrics;

public class Resources {
    private final DisplayMetrics dm = new DisplayMetrics();

    public Resources(float density) { dm.density = density; }

    public DisplayMetrics getDisplayMetrics() { return dm; }
}
