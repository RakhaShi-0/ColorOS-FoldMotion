package me.rk.foldmotion;

/**
 * Pure-Java JNI bridge for libfoldmotion_rs.so.
 * Safe to load from both com.android.launcher (Xposed) and FoldMotion SettingsActivity.
 */
public final class FoldMath {
    private static volatile boolean sLoaded = false;

    private FoldMath() {}

    public static void ensureLoadedFromPath(String nativeDir) {
        if (sLoaded) return;
        synchronized (FoldMath.class) {
            if (sLoaded) return;
            try {
                if (nativeDir != null) {
                    System.load(nativeDir + "/libfoldmotion_rs.so");
                    sLoaded = true;
                    return;
                }
            } catch (Throwable ignored) {}
            try {
                System.loadLibrary("foldmotion_rs");
                sLoaded = true;
            } catch (Throwable ignored) {}
        }
    }

    public static boolean isLoaded() {
        return sLoaded;
    }

    public static native long nativePackRotXY(
            float p, float cardCx, float cardCy, float screenW, float screenH,
            int isOpen, float tiltScale, float openEndP);

    public static native int nativeComputeWarpAndTilt(
            float p, float cardCx, float cardCy, float screenW, float screenH,
            int isOpen, float weight, float tiltScale, float warpScale,
            float openEndP, float uncurlSpeed, int cleanFunnel, float[] out26);

    public static native int nativeComputeFrame(
            float p, float cardCx, float cardCy, float screenW, float screenH,
            int isOpen, float weight, float tiltScale, float warpScale,
            float openEndP, float uncurlSpeed, int cleanFunnel,
            float pivX, float pivY, float invD, int computeM16, float[] out43);

    public static native int nativeComputeIconCropH(float p, int width, int fullH);
}
