package android.widget;

import android.content.Context;
import android.graphics.Typeface;
import android.graphics.drawable.Drawable;
import android.view.View;

public class TextView extends View {
    public TextView(Context ctx) { super(ctx); }
    public Drawable[] getCompoundDrawables() { return null; }
    public void setText(CharSequence text) {}
    public void setTextColor(int color) {}
    public void setTextSize(float size) {}
    public void setTextSize(int unit, float size) {}
    public void setTypeface(Typeface tf) {}
    public void setLetterSpacing(float letterSpacing) {}
    public void setGravity(int gravity) {}
    public void setMaxLines(int maxLines) {}
    public void setSingleLine(boolean singleLine) {}
    public void setAllCaps(boolean allCaps) {}
    public void setLineSpacing(float add, float mult) {}
}
