package android.graphics;

public class RadialGradient extends Shader {
    public final float cx, cy, radius;
    public final int[] colors;
    public final float[] pos;

    public RadialGradient(float cx, float cy, float radius, int[] colors, float[] pos, TileMode tile) {
        this.cx = cx; this.cy = cy; this.radius = radius;
        this.colors = colors; this.pos = pos;
    }
}
