package android.graphics;

import java.awt.image.BufferedImage;

public class Bitmap {
    public enum Config { ARGB_8888 }

    public BufferedImage img;

    private Bitmap(BufferedImage img) { this.img = img; }

    public static Bitmap createBitmap(int w, int h, Config c) {
        return new Bitmap(new BufferedImage(w, h, BufferedImage.TYPE_INT_ARGB));
    }

    public void recycle() {}
    public int getWidth() { return img.getWidth(); }
    public int getHeight() { return img.getHeight(); }
}
