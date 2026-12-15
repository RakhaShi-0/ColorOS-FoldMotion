package android.view;

import android.graphics.Insets;

public final class WindowInsets {
    public static final class Type {
        public static int systemBars() { return 0; }
        public static int displayCutout() { return 0; }
    }
    public Insets getInsets(int typeMask) { return new Insets(); }
    public int getSystemWindowInsetTop() { return 0; }
    public int getSystemWindowInsetBottom() { return 0; }
}
