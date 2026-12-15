package android.widget;
import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.drawable.Drawable;
import android.view.View;
public class ImageView extends View {
    public enum ScaleType { FIT_XY, CENTER_CROP, FIT_CENTER }
    public ImageView(Context ctx) { super(ctx); }
    public void setImageBitmap(Bitmap bm) {}
    public void setImageDrawable(Drawable drawable) {}
    public Drawable getDrawable() { return null; }
    public void setScaleType(ScaleType scaleType) {}
}
