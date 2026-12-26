package android.graphics;

public class LinearGradient extends Shader {
    public final float x0, y0, x1, y1;
    public final int[] colors;
    public final float[] pos;

    public LinearGradient(float x0, float y0, float x1, float y1, int[] colors, float[] pos, TileMode tile) {
        this.x0 = x0; this.y0 = y0; this.x1 = x1; this.y1 = y1;
        this.colors = colors; this.pos = pos;
    }
}
