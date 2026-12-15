package android.graphics;

public class Canvas {
    public Canvas(Bitmap bitmap) {}
    public void drawColor(int color) {}
    public void drawRoundRect(RectF rect, float rx, float ry, Paint paint) {}
    public void drawRoundRect(float left, float top, float right, float bottom, float rx, float ry, Paint paint) {}
    public void drawRect(float left, float top, float right, float bottom, Paint paint) {}
    public void drawPath(Path path, Paint paint) {}
    public void drawLine(float startX, float startY, float stopX, float stopY, Paint paint) {}
    public void drawCircle(float cx, float cy, float radius, Paint paint) {}
    public void drawText(String text, float x, float y, Paint paint) {}
    public int save() { return 0; }
    public void restore() {}
    public void restoreToCount(int saveCount) {}
    public void concat(Matrix matrix) {}
    public boolean clipPath(Path path) { return true; }
}
