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

    public static final int CAP_MAT44 = 1 << 0;
    public static final int CAP_WARP = 1 << 1;
    public static final int CAP_CORNER_EXT = 1 << 2;
    public static final int CAP_CORNER = 1 << 3;
    public static final int CAP_ALPHA = 1 << 4;
    public static final int CAP_MATRIX = 1 << 5;
    public static final int CAP_POS = 1 << 6;
    public static final int CAP_CROP = 1 << 7;
    public static final int CAP_TX_POOL = 1 << 8;
    public static final int CAP_REPARENT = 1 << 9;
    public static final int CAP_LAYER = 1 << 10;

    public static final int RES_TILTED = 1 << 0;
    public static final int RES_WARPED = 1 << 1;
    public static final int RES_DIRECT_USED = 1 << 2;

    public static final int KIND_WIN = 1;
    public static final int KIND_ICON = 2;

    private static volatile int sDirectGuiCaps = 0;

    public static int initDirectGui() {
        if (!sLoaded) return 0;
        try {
            int caps = nativeInitDirectGui();
            sDirectGuiCaps = caps;
            return caps;
        } catch (Throwable ignored) {
            return 0;
        }
    }

    public static int getDirectGuiCaps() {
        return sDirectGuiCaps;
    }

    public static native int nativeInitDirectGui();

    public static native int nativeComputeAndApplyDirect(
            long txPtr, long scPtr,
            float p, float cardCx, float cardCy, float screenW, float screenH,
            int isOpen, float weight, float tiltScale, float warpScale,
            float openEndP, float uncurlSpeed, int cleanFunnel,
            float pivX, float pivY, float invD, float extentW, float extentH,
            float kScale, float conjPivY, int wantM16, int wantWarp,
            int kind, long nowNs, float winAlpha);

    public static native int nativeApplyDirectAlpha(long txPtr, long scPtr, float alpha);

    public static native int nativeApplyDirectCorner(
            long txPtr, long scPtr, float r, float w, int ver, int useExt);

    public static native int nativeApplyDirectMatrixPos(
            long txPtr, long scPtr,
            float dsdx, float dtdx, float dtdy, float dsdy, float px, float py);

    public static native int nativeApplyDirectCrop(
            long txPtr, long scPtr, int l, int t, int r, int b);

    public static native int nativeApplyDirectReset(
            long txPtr, long scPtr, int resetTilt, int resetWarp);

    public static native int nativeQueryIconSync(
            long iconScPtr, float iconCx, float iconCy, float normSpan,
            int isOpen, long nowNs, long[] outLongs4, float[] outFloats4);

    public static native void nativeRecordWinFade(
            long winScPtr, float cx, float cy, int isOpen,
            long fadeStartNs, long visStartNs, long opaqueNs,
            float closeAlpha, float openSx, long nowNs);

    public static native int nativeReadSurfaceFx(long scPtr, float[] out42);

    public static native void nativeClearSurfaceSlot(long scPtr);

    public static native long nativeStepSpringClock(int animId, long realMs, float animRate);

    public static native int nativeCommitResetSurface(long scPtr, int resetTilt, int resetWarp);

    public static native int nativeCommitThumbHandoff(
            long thumbPtr, long parentPtr, int screenW, int screenH);

    public static native int nativeCommitThumbAlpha(
            long thumbPtr, float alpha, int hideAndDetach);

    public static native int nativeCommitReparent(long scPtr, long parentPtr);

    public static native int nativeCommitPillTx(
            long txPtr, long scPtr, int flags, int layerOrder,
            float m00, float m10, float m01, float m11,
            float posX, float posY, float alpha, float corner);

    public static native int nativeComputeAndApplyFrame(
            float p, float cardCx, float cardCy, float screenW, float screenH,
            int isOpen, float weight, float tiltScale, float warpScale,
            float openEndP, float uncurlSpeed, int cleanFunnel,
            float pivX, float pivY, float invD, float extentW, float extentH,
            float kScale, float conjPivY, int wantM16, int wantWarp,
            Object props, Object txStObj, Object sc, float[] m16Buf, float[] warp24Buf);
}
