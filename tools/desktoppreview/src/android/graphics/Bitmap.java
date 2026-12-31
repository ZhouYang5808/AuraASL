package android.graphics;

import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.awt.image.BufferedImage;

public class Bitmap {
    public enum Config { ARGB_8888 }

    public BufferedImage img;

    private Bitmap(BufferedImage img) { this.img = img; }

    public static Bitmap createBitmap(int w, int h, Config c) {
        return new Bitmap(new BufferedImage(w, h, BufferedImage.TYPE_INT_ARGB));
    }

    /** Android: Bitmap.createBitmap(int[] colors, int width, int height, Config)（ARGB 整数） */
    public static Bitmap createBitmap(int[] colors, int width, int height, Config c) {
        BufferedImage bi = new BufferedImage(width, height, BufferedImage.TYPE_INT_ARGB);
        bi.setRGB(0, 0, width, height, colors, 0, width);
        return new Bitmap(bi);
    }

    public static Bitmap createScaledBitmap(Bitmap src, int dstW, int dstH, boolean filter) {
        BufferedImage out = new BufferedImage(dstW, dstH, BufferedImage.TYPE_INT_ARGB);
        Graphics2D g = out.createGraphics();
        if (filter) {
            g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR);
        }
        g.drawImage(src.img, 0, 0, dstW, dstH, null);
        g.dispose();
        return new Bitmap(out);
    }

    public void setPixels(int[] pixels, int offset, int stride, int x, int y, int width, int height) {
        img.setRGB(x, y, width, height, pixels, offset, stride);
    }

    public void recycle() {}
    public int getWidth() { return img.getWidth(); }
    public int getHeight() { return img.getHeight(); }
}
