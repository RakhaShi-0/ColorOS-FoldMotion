package android.view;

public abstract class Window {
    public static final int FEATURE_NO_TITLE = 1;
    public void setStatusBarColor(int color) {}
    public void setNavigationBarColor(int color) {}
    public void setDecorFitsSystemWindows(boolean decorFitsSystemWindows) {}
    public View getDecorView() { return null; }
    public void addFlags(int flags) {}
}
