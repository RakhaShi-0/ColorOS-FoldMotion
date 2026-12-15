package android.view;

import android.content.Context;

public abstract class ViewGroup extends View implements ViewParent {
    public static class LayoutParams {
        public static final int MATCH_PARENT = -1;
        public static final int WRAP_CONTENT = -2;
        public int width;
        public int height;
        public LayoutParams(int width, int height) {
            this.width = width;
            this.height = height;
        }
    }

    public static class MarginLayoutParams extends LayoutParams {
        public int leftMargin;
        public int topMargin;
        public int rightMargin;
        public int bottomMargin;
        public MarginLayoutParams(int width, int height) { super(width, height); }
        public void setMargins(int left, int top, int right, int bottom) {
            this.leftMargin = left;
            this.topMargin = top;
            this.rightMargin = right;
            this.bottomMargin = bottom;
        }
    }

    public ViewGroup(Context ctx) { super(ctx); }
    public void addView(View child) {}
    public void addView(View child, LayoutParams params) {}
    public void removeView(View view) {}
    public int getChildCount() { return 0; }
    public View getChildAt(int index) { return null; }
    public void setClipChildren(boolean clipChildren) {}
    public void setClipToPadding(boolean clipToPadding) {}
    @Override
    public void requestDisallowInterceptTouchEvent(boolean disallowIntercept) {}
}
