package android.view;
public final class SurfaceControl {
    public boolean isValid() { return false; }
    public static class Transaction {
        public Transaction() {}
        public Transaction show(SurfaceControl sc) { return this; }
        public Transaction hide(SurfaceControl sc) { return this; }
        public Transaction setAlpha(SurfaceControl sc, float alpha) { return this; }
        public Transaction setPosition(SurfaceControl sc, float x, float y) { return this; }
        public Transaction setMatrix(SurfaceControl sc, float dsdx, float dtdx, float dtdy, float dsdy) { return this; }
        public Transaction setCornerRadius(SurfaceControl sc, float cornerRadius) { return this; }
        public void apply() {}
        public void close() {}
    }
}
