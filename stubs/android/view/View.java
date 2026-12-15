package android.view;

import android.content.Context;
import android.content.res.Resources;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Rect;
import android.graphics.drawable.Drawable;

public class View {
    public static final int VISIBLE = 0;
    public static final int INVISIBLE = 4;
    public static final int GONE = 8;
    public static final int LAYER_TYPE_NONE = 0;
    public static final int LAYER_TYPE_HARDWARE = 2;

    public interface OnClickListener {
        void onClick(View v);
    }

    public interface OnApplyWindowInsetsListener {
        WindowInsets onApplyWindowInsets(View v, WindowInsets insets);
    }

    public static class MeasureSpec {
        public static final int UNSPECIFIED = 0;
        public static final int EXACTLY = 1 << 30;
        public static final int AT_MOST = 2 << 30;
        public static int getSize(int measureSpec) { return measureSpec & 0x3FFFFFFF; }
        public static int getMode(int measureSpec) { return measureSpec & 0xC0000000; }
    }

    public View(Context ctx) {}
    public Context getContext() { return null; }
    public Resources getResources() { return null; }
    public int getWidth() { return 0; }
    public int getHeight() { return 0; }
    public View getRootView() { return null; }
    public ViewParent getParent() { return null; }
    public void getLocationOnScreen(int[] outLocation) {}
    public void setCameraDistance(float distance) {}
    public void setPivotX(float pivotX) {}
    public void setPivotY(float pivotY) {}
    public void setRotation(float rotation) {}
    public void setRotationX(float rotationX) {}
    public void setRotationY(float rotationY) {}
    public void setScaleX(float scaleX) {}
    public void setScaleY(float scaleY) {}
    public void setTranslationX(float translationX) {}
    public void setTranslationY(float translationY) {}
    public void setAlpha(float alpha) {}
    public void setClipToOutline(boolean clipToOutline) {}
    public void setClipBounds(Rect clipBounds) {}
    public void setBackground(Drawable background) {}
    public void setLayerType(int layerType, Paint paint) {}
    public void setElevation(float elevation) {}
    public void setVisibility(int visibility) {}
    public void setClickable(boolean clickable) {}
    public void setFocusable(boolean focusable) {}
    public void setEnabled(boolean enabled) {}
    public void bringToFront() {}
    public boolean post(Runnable action) { return false; }
    public boolean postDelayed(Runnable action, long delayMillis) { return false; }
    public ViewPropertyAnimator animate() { return new ViewPropertyAnimator(); }
    public void setPadding(int left, int top, int right, int bottom) {}
    public void setLayoutParams(ViewGroup.LayoutParams params) {}
    public ViewGroup.LayoutParams getLayoutParams() { return null; }
    public void setOnClickListener(OnClickListener l) {}
    public void setOnApplyWindowInsetsListener(OnApplyWindowInsetsListener listener) {}
    public void invalidate() {}
    public void postInvalidateOnAnimation() {}
    protected void onDraw(Canvas canvas) {}
    public boolean onTouchEvent(MotionEvent event) { return false; }
    protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {}
    protected final void setMeasuredDimension(int measuredWidth, int measuredHeight) {}
    public static int resolveSize(int size, int measureSpec) { return size; }
}
