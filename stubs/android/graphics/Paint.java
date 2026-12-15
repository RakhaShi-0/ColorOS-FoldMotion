package android.graphics;

public class Paint {
    public static final int ANTI_ALIAS_FLAG = 1;
    public static final int FILTER_BITMAP_FLAG = 2;
    public enum Style { FILL, STROKE, FILL_AND_STROKE }
    public enum Cap { BUTT, ROUND, SQUARE }
    public enum Align { LEFT, CENTER, RIGHT }
    public Paint() {}
    public Paint(int flags) {}
    public void setColor(int color) {}
    public void setAlpha(int a) {}
    public void setStyle(Style style) {}
    public void setStrokeWidth(float width) {}
    public void setStrokeCap(Cap cap) {}
    public void setAntiAlias(boolean aa) {}
    public void setTextSize(float textSize) {}
    public void setTextAlign(Align align) {}
    public Typeface setTypeface(Typeface typeface) { return typeface; }
    public Shader setShader(Shader shader) { return shader; }
}
