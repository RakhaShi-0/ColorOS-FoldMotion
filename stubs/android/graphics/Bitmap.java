package android.graphics;
public final class Bitmap {
    public enum Config { ARGB_8888, RGB_565 }
    public int getWidth() { return 0; }
    public int getHeight() { return 0; }
    public boolean isRecycled() { return false; }
    public void recycle() {}
    public static Bitmap createBitmap(int width, int height, Config config) { return null; }
    public static Bitmap createScaledBitmap(Bitmap src, int dstWidth, int dstHeight, boolean filter) { return src; }
}
