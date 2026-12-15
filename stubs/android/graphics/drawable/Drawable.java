package android.graphics.drawable;
import android.graphics.Canvas;
import android.graphics.Rect;
public abstract class Drawable {
    public int getIntrinsicWidth() { return 0; }
    public int getIntrinsicHeight() { return 0; }
    public Rect copyBounds() { return new Rect(); }
    public void setBounds(int left, int top, int right, int bottom) {}
    public void setBounds(Rect bounds) {}
    public void draw(Canvas canvas) {}
}
