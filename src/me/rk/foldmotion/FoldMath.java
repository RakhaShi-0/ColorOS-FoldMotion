package me.rk.foldmotion;

/**
 * Pure-Java JNI bridge for libfoldmotion_rs.so.
 * Safe to load from both com.android.launcher (Xposed) and FoldMotion SettingsActivity.
 */
public final class FoldMath {
    private static volatile boolean sLoaded = false;

    private static volatile boolean sHooksRegistered = false;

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

    public static boolean areHooksRegistered() {
        return sHooksRegistered;
    }

    public static void registerNativeHooks(
            java.lang.reflect.Method mSetM4x4,
            java.lang.reflect.Method mSetWarp,
            java.lang.reflect.Field fPropsOuter,
            java.lang.reflect.Field fTxMTransaction,
            java.lang.reflect.Method mPropsCorner3,
            java.lang.reflect.Method mPropsAlpha) {
        if (!sLoaded || sHooksRegistered) return;
        synchronized (FoldMath.class) {
            if (sHooksRegistered) return;
            try {
                nativeRegisterHooks(
                        mSetM4x4, (mSetM4x4 == null || mSetM4x4.getReturnType() == Void.TYPE) ? 1 : 0,
                        mSetWarp, (mSetWarp == null || mSetWarp.getReturnType() == Void.TYPE) ? 1 : 0,
                        fPropsOuter, fTxMTransaction,
                        mPropsCorner3, (mPropsCorner3 == null || mPropsCorner3.getReturnType() == Void.TYPE) ? 1 : 0,
                        mPropsAlpha, (mPropsAlpha == null || mPropsAlpha.getReturnType() == Void.TYPE) ? 1 : 0);
                sHooksRegistered = true;
            } catch (Throwable ignored) {}
        }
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
            float pivX, float pivY, float invD, float extentW, float extentH,
            int computeM16, float[] out43);

    public static native int nativeComputeIconCropH(float p, int width, int fullH, float openEndP);

    public static native void nativeComputeIconCornerSync(
            float p, float endCornerP, float r, float targetR, float w0, float targetW, float[] out3);

    private static native void nativeRegisterHooks(
            java.lang.reflect.Method mSetM4x4, int voidM4x4,
            java.lang.reflect.Method mSetWarp, int voidWarp,
            java.lang.reflect.Field fPropsOuter, java.lang.reflect.Field fTxMTransaction,
            java.lang.reflect.Method mPropsCorner3, int voidCorner3,
            java.lang.reflect.Method mPropsAlpha, int voidAlpha);

    public static native int nativeInvokeSetMatrix4x4(Object props, float[] m16);

    public static native int nativeInvokeSetWarp(
            Object txOrProps, int fromProps, Object sc, int enable, float[] warp24);

    public static native int nativeInvokePropsAlpha(Object props, float alpha);

    public static native int nativeInvokePropsCorner3(Object props, float r, float w, int ver);

    public static native int nativeComputeAndApplyFrame(
            float p, float cardCx, float cardCy, float screenW, float screenH,
            int isOpen, float weight, float tiltScale, float warpScale,
            float openEndP, float uncurlSpeed, int cleanFunnel,
            float pivX, float pivY, float invD, float extentW, float extentH,
            float kScale, float conjPivY, int wantM16, int wantWarp,
            Object props, Object txStObj, Object sc, float[] m16Buf, float[] warp24Buf);
}
