package me.rk.foldmotion;

import android.animation.ValueAnimator;
import android.content.ComponentName;
import android.content.Context;
import android.content.pm.PackageManager;
import android.content.res.Configuration;
import android.content.res.Resources;
import android.graphics.Canvas;
import android.graphics.Matrix;
import android.graphics.Path;
import android.graphics.Rect;
import android.graphics.RectF;
import android.graphics.drawable.Drawable;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.DisplayMetrics;
import android.util.TypedValue;
import android.view.SurfaceControl;
import android.view.View;

import java.lang.ref.WeakReference;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.WeakHashMap;
import java.util.concurrent.ConcurrentHashMap;

import de.robv.android.xposed.IXposedHookLoadPackage;
import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.callbacks.XC_LoadPackage;

/**
 * FoldMotion LSPosed Hook Engine v1.1.3 for ColorOS 16.1 (com.android.launcher).
 * - Rock-solid v1.1.0 core (single-thread deterministic math, zero cross-thread race conditions).
 * - Suppresses Recents Apps card launches (composeRecentsLaunchAnimator + open sx > 0.36f).
 * - Prevents navpill holdSettled re-arming during Floating Window (ZoomWindow) / Recents drop.
 * - Single-thread deterministic C1 smoothstep corner & crop morphing to match icon silhouette.
 * - Animation Rate control for both ValueAnimator & MultiDynamicAnimation springs.
 */
public class FoldHook implements IXposedHookLoadPackage {

    private static final String TAG = "FoldMotion";
    private static final float CAM_DIST_DP = 365f;

    private static final float[] IDENTITY_16 = new float[]{
            1f, 0f, 0f, 0f,
            0f, 1f, 0f, 0f,
            0f, 0f, 1f, 0f,
            0f, 0f, 0f, 1f
    };

    private static final float[] IDENTITY_WARP_24 = new float[]{
            -1f, 1f, 1f, 1f, 1f, -1f, -1f, -1f,
            -1f / 3f, 1f, 1f / 3f, 1f,
            1f, 1f / 3f, 1f, -1f / 3f,
            1f / 3f, -1f, -1f / 3f, -1f,
            -1f, -1f / 3f, -1f, 1f / 3f
    };

    private static volatile boolean sMatrix4x4Checked = false;
    private static volatile boolean sMatrix4x4Supported = false;
    private static volatile boolean sWarpChecked = false;
    private static volatile boolean sWarpSupported = false;

    private static volatile Method mSetMatrix4x4 = null;
    private static volatile Method mTxSetMatrix4x4 = null;
    private static volatile Method mSetWarpEffect = null;
    private static volatile Method mForSurface = null;
    private static volatile Method mPropsSetAlpha = null;
    private static volatile Method mPropsSetLayer = null;
    private static volatile Field fMSurface = null;
    private static volatile Field fPropsOuter = null;
    private static volatile Field fTxMTransaction = null;

    private static volatile float sScreenW = 1080f;
    private static volatile float sScreenH = 2408f;
    private static volatile float sDensity = 3.0f;
    private static volatile long sLastMetricsCheckMs = 0L;

    private static float getScreenCamDist(float sw, float sh) {
        return Math.max(320f, Math.min(sw, sh) * 1.02f);
    }

    // FloatingIconView reflection
    private static volatile Field fMClipIconView = null;
    private static volatile Field fMIsOpening = null;
    private static volatile Field fMOriginalIcon = null;

    // IconLayerUpdater reflection
    private static volatile Field fIconLayerW = null;
    private static volatile Field fIconLayerH = null;
    private static volatile Field fIconIsOpen = null;

    // RemoteAnimationTargets reflection
    private static volatile Field fTargetsApps = null;
    private static volatile Field fTargetLeash = null;

    private static volatile Handler sMainHandler = null;

    private static Handler getMainHandler() {
        Handler h = sMainHandler;
        if (h == null) {
            Looper lp = Looper.getMainLooper();
            if (lp != null) {
                h = new Handler(lp);
                sMainHandler = h;
            }
        }
        return h;
    }

    private static final ThreadLocal<Boolean> TL_IN_TASK_SIM = new ThreadLocal<Boolean>() {
        @Override protected Boolean initialValue() { return Boolean.FALSE; }
    };
    private static final ThreadLocal<Boolean> TL_IN_ICON_UPDATER = new ThreadLocal<Boolean>() {
        @Override protected Boolean initialValue() { return Boolean.FALSE; }
    };
    private static final ThreadLocal<Integer> TL_IN_TRANSITION = new ThreadLocal<Integer>() {
        @Override protected Integer initialValue() { return Integer.valueOf(0); }
    };
    private static final ThreadLocal<Boolean> TL_IN_CLIP_DRAW = new ThreadLocal<Boolean>() {
        @Override protected Boolean initialValue() { return Boolean.FALSE; }
    };
    private static final ThreadLocal<Integer> TL_CLIP_SAVE = new ThreadLocal<Integer>() {
        @Override protected Integer initialValue() { return Integer.valueOf(-1); }
    };
    private static final ThreadLocal<Boolean> TL_IN_BQL_PRESTART = new ThreadLocal<Boolean>() {
        @Override protected Boolean initialValue() { return Boolean.FALSE; }
    };

    private static final ThreadLocal<Object> TL_TASK_PROPS = new ThreadLocal<Object>();
    private static final ThreadLocal<SurfaceControl> TL_TASK_SC = new ThreadLocal<SurfaceControl>();
    private static final ThreadLocal<float[]> TL_TASK_V9 = new ThreadLocal<float[]>() {
        @Override protected float[] initialValue() { return new float[9]; }
    };
    private static final ThreadLocal<Boolean> TL_TASK_HAS_FRAME = new ThreadLocal<Boolean>() {
        @Override protected Boolean initialValue() { return Boolean.FALSE; }
    };

    private static final ThreadLocal<Boolean> TL_IN_FLOAT_ANIM = new ThreadLocal<Boolean>() {
        @Override protected Boolean initialValue() { return Boolean.FALSE; }
    };
    private static final ThreadLocal<Float> TL_FLOAT_PROGRESS = new ThreadLocal<Float>() {
        @Override protected Float initialValue() { return Float.valueOf(0f); }
    };
    private static final ThreadLocal<RectF> TL_FLOAT_RECT = new ThreadLocal<RectF>() {
        @Override protected RectF initialValue() { return new RectF(); }
    };

    private static volatile long sRecentsSettleUntilNs = 0L;
    private static volatile long sLastFivIconNs = 0L;
    private static volatile long sLastIconLaunchNs = 0L;
    private static volatile long sLastRecentsLaunchNs = 0L;
    private static volatile long sLastFlatHoldNs = 0L;
    private static volatile boolean sGestureTargetIsHome = true;
    private static volatile boolean sZoomWindowPending = false;
    private static volatile boolean sSwipeGestureActive = false;
    private static volatile boolean sBreakOpenActive = false;
    private static volatile boolean sMotionPauseActive = false;
    private static volatile Method mIsAnimToZoom = null;
    private static volatile long sIconCloseStartNs = 0L;
    private static volatile boolean sIconCloseRamping = false;
    private static volatile long sIconOpenStartNs = 0L;
    private static volatile long sIconLastUpdateNs = 0L;
    private static volatile long sFivCloseStartNs = 0L;
    private static volatile boolean sFivCloseRamping = false;
    private static volatile long sFivOpenStartNs = 0L;
    private static volatile long sFivLastUpdateNs = 0L;

    private static volatile float sLastIconAspect = 1.0f;
    private static volatile int sLastIconCropW = 0;
    private static volatile float sLastIconCornerRatio = 0.25f;
    private static volatile float sLastIconCornerWeight = 0.6f;
    private static volatile int sLastIconCornerVersion = 1;
    private static volatile long sLastIconCaptureNs = 0L;

    private static volatile float sLastCloseRx = 0f;
    private static volatile float sLastCloseRy = 0f;
    private static volatile long sLastCloseNs = 0L;

    // HyperOS-style Instant Cold Launch state (native ColorOS PreStart pipeline)
    private static volatile Object sPreStartIntent = null;
    private static volatile String sPreStartPkg = null;
    private static volatile long sPreStartCaptureMs = 0L;
    private static volatile WeakReference<Context> sLauncherCtxRef = null;
    private static volatile WeakReference<Drawable> sPreStartIconRef = null;
    // Strong refs prevent ART GC from collecting OplusLauncherAppTransitionHelperV2's WeakReferences
    private static volatile Object sPreStartAnimSetStrong = null;
    private static volatile Object sPreStartRunnerStrong = null;
    private static final Object sPaintLock = new Object();
    private static volatile java.util.concurrent.ExecutorService sSplashExecutor = null;
    private static volatile boolean sColdPreStartPrepared = false;
    private static volatile boolean sColdPreStartActive = false;
    private static volatile boolean sPreStartShownForTap = false;
    private static volatile long sColdPreStartShowMs = 0L;
    private static volatile long sPreStartHandoffUntilNs = 0L;
    private static volatile Method mGetThumbSc = null;
    private static volatile Method mShowThumbSurface = null;
    private static volatile Method mForceReleaseThumb = null;
    private static volatile Method mIsPreStartFromDown = null;
    private static volatile Field fForceReleaseRunnable = null;
    private static volatile Handler sOplusMainHandler = null;
    private static volatile Method mHelperGetLauncher = null;
    private static volatile Field fCallbackHelperRef = null;
    private static volatile Field fCallbackPkg = null;
    private static volatile Constructor<?> ctorSurfaceFromSc = null;
    private static volatile Method mSurfaceLockCanvas = null;
    private static volatile Method mSurfaceUnlockAndPost = null;
    private static volatile Method mSurfaceRelease = null;
    private static volatile Method mCanvasGetWidth = null;
    private static volatile Method mCanvasGetHeight = null;
    private static volatile boolean sSurfaceApiInit = false;
    private static volatile boolean sSurfaceApiOk = false;

    // RectTransformHelper lockstep mirror & reparent reflection (for cold apps with bufferless Task leash)
    private static volatile Field fRthAnimType = null;
    private static volatile Field fRthClipRect = null;
    private static volatile Method mRthUpdateCrop = null;
    private static volatile Method mTpGetScale = null;
    private static volatile Method mTpGetX = null;
    private static volatile Method mTpGetY = null;
    private static volatile Method mTpGetAlpha = null;
    private static volatile Method mTpGetRadius = null;
    private static volatile Method mTpGetRadiusWeight = null;
    private static volatile Method mTpGetCornerVer = null;
    private static volatile Method mPropsSetMatrix = null;
    private static volatile Method mPropsSetCrop = null;
    private static volatile Method mPropsSetCorner3 = null;
    private static volatile Method mPropsReparent = null;
    private static volatile Method mPropsSetShow = null;
    private static volatile Field fRatMode = null;
    private static volatile Field fRatLeash = null;
    private static volatile Field fRatTaskLeash = null;
    private static volatile SurfaceControl sColdThumbAttachedSc = null;
    private static volatile SurfaceControl sColdShowDirectParent = null;
    private static volatile ValueAnimator sColdFadeAnim = null;
    private static volatile Runnable sColdFadeStartRun = null;
    private static volatile boolean sRthMirrorOk = false;
    private static final ThreadLocal<Matrix> TL_THUMB_MAT = new ThreadLocal<Matrix>() {
        @Override protected Matrix initialValue() { return new Matrix(); }
    };
    private static final ConcurrentHashMap<String, Drawable> sIconDrawableCache =
            new ConcurrentHashMap<String, Drawable>();

    private static final WeakHashMap<View, float[]> sIconOut26 = new WeakHashMap<View, float[]>();

    private static final class SpringClock {
        long lastRealMs = 0L;
        long virtualMs = 0L;
        double fracRem = 0.0;
    }
    private static final WeakHashMap<Object, SpringClock> sSpringClocks =
            new WeakHashMap<Object, SpringClock>();

    private static final class SurfState {
        float prevSx;
        float dir = 1f;
        boolean seenFirstFrame = false;
        boolean suppressThisTransition = false;
        boolean isFloatingDrop = false;
        boolean isIconSurface = false;
        boolean isTilted = false;
        boolean isWarped = false;
        boolean layerPushed = false;
        int origLayer = 1;
        float curWeight = 0f;
        boolean openRampInit = false;
        long openStartNs = 0L;
        boolean inNavpillSession = false;
        boolean holdSettled = false;
        float holdAnchorSx = 1f;
        float minSx = 1f;
        int lastCropLeft = 0;
        int lastCropTop = 0;
        int lastCropW = 0;
        int lastCropH = 0;
        long lastActiveDragNs = 0L;
        long lastActiveEffectNs = 0L;
        boolean watchdogArmed = false;
        boolean lastWasOpen = true;
        boolean loggedStart = false;
        boolean loggedClamp = false;
        WeakReference<SurfaceControl> scRef;
        Runnable watchdogTask;
    }

    private static final WeakHashMap<SurfaceControl, SurfState> sSurfaceState =
            new WeakHashMap<SurfaceControl, SurfState>();

    private static final ThreadLocal<float[]> TL_M9 = new ThreadLocal<float[]>() {
        @Override protected float[] initialValue() { return new float[9]; }
    };
    private static final ThreadLocal<float[]> TL_M16 = new ThreadLocal<float[]>() {
        @Override protected float[] initialValue() { return new float[16]; }
    };
    private static final ThreadLocal<float[]> TL_OUT26 = new ThreadLocal<float[]>() {
        @Override protected float[] initialValue() { return new float[26]; }
    };
    private static final ThreadLocal<float[]> TL_OUT43 = new ThreadLocal<float[]>() {
        @Override protected float[] initialValue() { return new float[43]; }
    };
    private static final ThreadLocal<float[]> TL_WARP24 = new ThreadLocal<float[]>() {
        @Override protected float[] initialValue() { return new float[24]; }
    };
    private static final ThreadLocal<Rect> TL_CROP_TMP = new ThreadLocal<Rect>() {
        @Override protected Rect initialValue() { return new Rect(); }
    };
    private static final ThreadLocal<float[]> TL_ICON_SRC = new ThreadLocal<float[]>() {
        @Override protected float[] initialValue() { return new float[8]; }
    };
    private static final ThreadLocal<float[]> TL_ICON_DST = new ThreadLocal<float[]>() {
        @Override protected float[] initialValue() { return new float[8]; }
    };
    private static final ThreadLocal<Matrix> TL_ICON_POLY = new ThreadLocal<Matrix>() {
        @Override protected Matrix initialValue() { return new Matrix(); }
    };
    private static final ThreadLocal<Path> TL_ICON_PATH = new ThreadLocal<Path>() {
        @Override protected Path initialValue() { return new Path(); }
    };

    @Override
    public void handleLoadPackage(XC_LoadPackage.LoadPackageParam lpparam) {
        if (!"com.android.launcher".equals(lpparam.packageName)) return;

        final ClassLoader cl = lpparam.classLoader;

        // 1) Hook FloatingIconView + ClipIconView/OplusClipIconView
        try {
            Class<?> fivCls = cl.loadClass("com.android.launcher3.views.FloatingIconView");
            fMClipIconView = findFieldInHierarchy(fivCls, "mClipIconView");
            fMIsOpening = findFieldInHierarchy(fivCls, "mIsOpening");
            fMOriginalIcon = findFieldInHierarchy(fivCls, "mOriginalIcon");

            XposedBridge.hookAllMethods(fivCls, "update", new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    if (fMClipIconView == null || param.args == null) return;
                    RectF rect = null;
                    for (int i = 0; i < param.args.length; i++) {
                        if (param.args[i] instanceof RectF) {
                            rect = (RectF) param.args[i];
                            break;
                        }
                    }
                    if (rect == null) return;

                    View clipView;
                    boolean isOpen = true;
                    try {
                        Object cv = fMClipIconView.get(param.thisObject);
                        if (!(cv instanceof View)) return;
                        clipView = (View) cv;
                        if (fMIsOpening != null) isOpen = fMIsOpening.getBoolean(param.thisObject);
                    } catch (Throwable ignored) {
                        return;
                    }

                    if (!FoldConfig.sEnabled || !FoldConfig.sIconSync) {
                        clearClipIconWarp(clipView);
                        clipView.setRotationX(0f);
                        clipView.setRotationY(0f);
                        clipView.setRotation(0f);
                        return;
                    }

                    int cw = clipView.getWidth();
                    int ch = clipView.getHeight();
                    if (cw <= 0 || ch <= 0) return;

                    initRuntimeOnce();

                    float sw = sScreenW;
                    float sh = sScreenH;
                    float sx = rect.width() / sw;
                    float p = Math.max(0f, Math.min(1f, (sx - 0.14f) / 0.852f));

                    float weight = 1.0f;
                    long nowNs = System.nanoTime();
                    boolean isWidgetOrig = false;
                    if (fMOriginalIcon != null) {
                        try {
                            Object orig = fMOriginalIcon.get(param.thisObject);
                            if (orig != null && orig.getClass().getName().contains("Widget")) {
                                isWidgetOrig = true;
                            }
                        } catch (Throwable ignored) {}
                    }
                    if (isWidgetOrig) {
                        sLastFivIconNs = 0L;
                    } else {
                        sLastFivIconNs = nowNs;
                    }
                    if (!isOpen) {
                        if (!sFivCloseRamping && (nowNs - sLastFlatHoldNs) < 450_000_000L && p > 0.12f) {
                            sFivCloseRamping = true;
                            sFivCloseStartNs = nowNs;
                        } else if (p >= 0.90f) {
                            sFivCloseRamping = false;
                        }
                        if (sFivCloseRamping) {
                            float ramp = Math.min(1f, 0.12f + (nowNs - sFivCloseStartNs) / 150_000_000f);
                            weight *= ramp;
                        }
                    } else {
                        sFivCloseRamping = false;
                    }

                    float[] out26 = TL_OUT26.get();
                    int active = computeWarpAndTilt(
                            p, rect.centerX(), rect.centerY(), sw, sh, isOpen, weight, out26);

                    float iconCamDist = Math.max(220f, Math.max(cw, ch) * 2.2f);
                    clipView.setCameraDistance(iconCamDist);
                    clipView.setPivotX(cw * 0.5f);
                    clipView.setPivotY(ch * 0.5f);
                    if (active == 0) {
                        clearClipIconWarp(clipView);
                        clipView.setRotationX(0f);
                        clipView.setRotationY(0f);
                    } else {
                        saveClipIconWarp(clipView, out26);
                        clipView.setRotationX(out26[0]);
                        clipView.setRotationY(out26[1]);
                        clipView.invalidate();
                        if (!isOpen) {
                            sLastCloseRx = out26[0];
                            sLastCloseRy = out26[1];
                            sLastCloseNs = System.nanoTime();
                        }
                    }
                    clipView.setRotation(0f);
                }
            });

            XC_MethodHook settleHook = new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    sFivCloseRamping = false;
                    boolean isOpen = true;
                    View orig = null;
                    try {
                        if (fMClipIconView != null) {
                            Object cv = fMClipIconView.get(param.thisObject);
                            if (cv instanceof View) {
                                View clipView = (View) cv;
                                clearClipIconWarp(clipView);
                                clipView.setRotationX(0f);
                                clipView.setRotationY(0f);
                                clipView.setRotation(0f);
                            }
                        }
                        if (fMIsOpening != null) isOpen = fMIsOpening.getBoolean(param.thisObject);
                        if (fMOriginalIcon != null) {
                            Object ov = fMOriginalIcon.get(param.thisObject);
                            if (ov instanceof View) orig = (View) ov;
                        }
                    } catch (Throwable ignored) {}

                    if (!isOpen && orig != null && FoldConfig.sEnabled && FoldConfig.sIconSync) {
                        long ageNs = System.nanoTime() - sLastCloseNs;
                        float mag = Math.abs(sLastCloseRx) + Math.abs(sLastCloseRy);
                        if (ageNs < 120_000_000L && mag > 2.0f) {
                            int ow = orig.getWidth();
                            int oh = orig.getHeight();
                            if (ow > 0 && oh > 0) {
                                orig.animate().cancel();
                                orig.setCameraDistance(Math.max(120f, Math.max(ow, oh) * 1.85f));
                                orig.setPivotX(ow * 0.5f);
                                orig.setPivotY(oh * 0.5f);
                                orig.setRotationX(sLastCloseRx * 0.38f);
                                orig.setRotationY(sLastCloseRy * 0.38f);
                                final View targetOrig = orig;
                                orig.animate().rotationX(0f).rotationY(0f).setDuration(115L).start();
                                orig.postDelayed(new Runnable() {
                                    @Override public void run() {
                                        targetOrig.setRotationX(0f);
                                        targetOrig.setRotationY(0f);
                                    }
                                }, 140L);
                            }
                            sLastCloseRx = 0f;
                            sLastCloseRy = 0f;
                        }
                    }
                }
            };
            XposedBridge.hookAllMethods(fivCls, "recycle", settleHook);
            XposedBridge.hookAllMethods(fivCls, "fastFinish", settleHook);

            XC_MethodHook clipDrawHook = new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    if (TL_IN_CLIP_DRAW.get()) return;
                    if (!FoldConfig.sEnabled || !FoldConfig.sIconSync) return;
                    if (param.args == null || param.args.length < 1 || !(param.args[0] instanceof Canvas)) return;
                    if (!(param.thisObject instanceof View)) return;

                    View v = (View) param.thisObject;
                    float[] data;
                    synchronized (sIconOut26) {
                        data = sIconOut26.get(v);
                    }
                    if (data == null || data[26] < 0.5f) return;

                    int cw = v.getWidth();
                    int ch = v.getHeight();
                    if (cw <= 4 || ch <= 4) return;

                    Canvas canvas = (Canvas) param.args[0];
                    TL_IN_CLIP_DRAW.set(Boolean.TRUE);
                    int sc = canvas.save();
                    TL_CLIP_SAVE.set(Integer.valueOf(sc));

                    float[] src = TL_ICON_SRC.get();
                    src[0] = 0f; src[1] = 0f;
                    src[2] = cw; src[3] = 0f;
                    src[4] = cw; src[5] = ch;
                    src[6] = 0f; src[7] = ch;

                    float[] dst = TL_ICON_DST.get();
                    for (int i = 0; i < 4; i++) {
                        dst[i * 2] = (data[2 + i * 2] * 0.5f + 0.5f) * cw;
                        dst[i * 2 + 1] = (0.5f - data[2 + i * 2 + 1] * 0.5f) * ch;
                    }

                    Path pth = TL_ICON_PATH.get();
                    pth.reset();
                    pth.moveTo(dst[0], dst[1]);
                    pth.cubicTo(
                            ndcX(data[10], cw), ndcY(data[11], ch),
                            ndcX(data[12], cw), ndcY(data[13], ch),
                            dst[2], dst[3]);
                    pth.cubicTo(
                            ndcX(data[14], cw), ndcY(data[15], ch),
                            ndcX(data[16], cw), ndcY(data[17], ch),
                            dst[4], dst[5]);
                    pth.cubicTo(
                            ndcX(data[18], cw), ndcY(data[19], ch),
                            ndcX(data[20], cw), ndcY(data[21], ch),
                            dst[6], dst[7]);
                    pth.cubicTo(
                            ndcX(data[22], cw), ndcY(data[23], ch),
                            ndcX(data[24], cw), ndcY(data[25], ch),
                            dst[0], dst[1]);
                    pth.close();
                    canvas.clipPath(pth);

                    Matrix poly = TL_ICON_POLY.get();
                    if (poly.setPolyToPoly(src, 0, dst, 0, 4)) {
                        canvas.concat(poly);
                    }
                }

                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    if (!TL_IN_CLIP_DRAW.get()) return;
                    int sc = TL_CLIP_SAVE.get();
                    if (sc >= 0 && param.args != null && param.args.length >= 1 && param.args[0] instanceof Canvas) {
                        ((Canvas) param.args[0]).restoreToCount(sc);
                    }
                    TL_CLIP_SAVE.set(Integer.valueOf(-1));
                    TL_IN_CLIP_DRAW.set(Boolean.FALSE);
                }
            };
            try {
                Class<?> ocivCls = cl.loadClass("com.android.launcher3.views.OplusClipIconView");
                XposedBridge.hookAllMethods(ocivCls, "draw", clipDrawHook);
            } catch (Throwable ignored) {}
            try {
                Class<?> civCls = cl.loadClass("com.android.launcher3.views.ClipIconView");
                XposedBridge.hookAllMethods(civCls, "draw", clipDrawHook);
            } catch (Throwable ignored) {}
        } catch (Throwable t) {
            XposedBridge.log(TAG + ": FloatingIconView warn: " + t.getMessage());
        }

        // 2) Hook IconLayerUpdater (pure v1.1.0 hardware IconSurface sync)
        try {
            Class<?> iluCls = cl.loadClass("com.android.quickstep.util.animation.IconLayerUpdater");
            fIconLayerW = findFieldInHierarchy(iluCls, "mIconLayerWidth");
            fIconLayerH = findFieldInHierarchy(iluCls, "mIconLayerHeight");
            fIconIsOpen = findFieldInHierarchy(iluCls, "mIsOpenTypeAnim");

            Class<?> stCls = cl.loadClass("com.android.quickstep.util.SurfaceTransaction");
            mForSurface = stCls.getMethod("forSurface", SurfaceControl.class);

            XposedBridge.hookAllMethods(iluCls, "updateIconLayer", new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    TL_IN_ICON_UPDATER.set(Boolean.TRUE);
                }

                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    TL_IN_ICON_UPDATER.set(Boolean.FALSE);
                    try {
                        checkMatrix4x4SupportOnce(cl);
                        checkWarpSupportOnce(cl);
                        if (!sMatrix4x4Supported && !sWarpSupported) return;
                        if (param.args == null || param.args.length < 5) return;
                        if (!(param.args[2] instanceof RectF) || !(param.args[3] instanceof SurfaceControl)) return;

                        RectF curRect = (RectF) param.args[2];
                        SurfaceControl sc = (SurfaceControl) param.args[3];
                        Object tx = param.args[4];
                        if (tx == null || !sc.isValid()) return;

                        int iw = (fIconLayerW != null) ? fIconLayerW.getInt(param.thisObject) : 160;
                        int ih = (fIconLayerH != null) ? fIconLayerH.getInt(param.thisObject) : 160;
                        if (iw <= 0 || ih <= 0) return;

                        Object props = (mForSurface != null) ? mForSurface.invoke(tx, sc) : null;
                        initRuntimeOnce();
                        if (!FoldConfig.sEnabled || !FoldConfig.sIconSync) {
                            if (sMatrix4x4Supported && props != null) {
                                invokeSetMatrix4x4(props, IDENTITY_16);
                            }
                            if (sWarpSupported) {
                                invokeSetWarpEffectFromTx(tx, sc, false, IDENTITY_WARP_24);
                            }
                            return;
                        }

                        boolean isOpen = (fIconIsOpen == null) || fIconIsOpen.getBoolean(param.thisObject);

                        float sw = sScreenW;
                        float sh = sScreenH;
                        float p = Math.max(0f, Math.min(1f, (curRect.width() / sw - 0.14f) / 0.852f));
                        if (curRect.width() > 1f) {
                            sLastIconAspect = Math.max(1.0f, Math.min(2.4f, curRect.height() / curRect.width()));
                        }

                        float weight = 1.0f;
                        long nowNs = System.nanoTime();
                        if (!isOpen) {
                            if (!sIconCloseRamping && (nowNs - sLastFlatHoldNs) < 450_000_000L && p > 0.12f) {
                                sIconCloseRamping = true;
                                sIconCloseStartNs = nowNs;
                            } else if (p >= 0.90f) {
                                sIconCloseRamping = false;
                            }
                            if (sIconCloseRamping) {
                                float ramp = Math.min(1f, 0.12f + (nowNs - sIconCloseStartNs) / 150_000_000f);
                                weight *= ramp;
                            }
                        } else {
                            sIconCloseRamping = false;
                        }
                        if (Math.abs(iw - ih) > Math.max(8, Math.min(iw, ih) / 10)) {
                            float uW = Math.max(0f, Math.min(1f, (p - 0.38f) / 0.24f));
                            weight *= uW * uW * (3f - 2f * uW);
                        }

                        boolean wantM16 = (sMatrix4x4Supported && props != null);
                        float iconScale = curRect.height() / Math.max(1f, (float) ih);
                        float perspScale = Math.min(1f, iconScale * 2.2f + 0.28f);
                        float invD = (-1.0f / getScreenCamDist(sw, sh)) * perspScale;
                        float pivX = iw * 0.5f;
                        float pivY = ih * 0.5f;
                        float[] warp24 = TL_WARP24.get();
                        float[] m16 = TL_M16.get();
                        int active;

                        if (FoldMath.isLoaded()) {
                            float[] out43 = TL_OUT43.get();
                            active = FoldMath.nativeComputeFrame(
                                    p, curRect.centerX(), curRect.centerY(), sw, sh,
                                    isOpen ? 1 : 0, weight,
                                    FoldConfig.sTiltScale, FoldConfig.sWarpScale, FoldConfig.sOpenEndP,
                                    FoldConfig.sUncurlSpeed, FoldConfig.sCleanFunnel ? 1 : 0,
                                    pivX, pivY, invD, wantM16 ? 1 : 0, out43);
                            if (active != 0) {
                                System.arraycopy(out43, 2, warp24, 0, 24);
                                if (wantM16) {
                                    System.arraycopy(out43, 26, m16, 0, 16);
                                }
                            }
                        } else {
                            float[] out26 = TL_OUT26.get();
                            active = computeWarpAndTilt(
                                    p, curRect.centerX(), curRect.centerY(), sw, sh, isOpen, weight, out26);
                            if (active != 0) {
                                System.arraycopy(out26, 2, warp24, 0, 24);
                                if (wantM16) {
                                    buildLocalRowMajorTilt4x4(m16, pivX, pivY, out26[0], out26[1], invD);
                                }
                            }
                        }

                        if (active == 0) {
                            if (wantM16) {
                                invokeSetMatrix4x4(props, IDENTITY_16);
                            }
                            if (sWarpSupported) {
                                invokeSetWarpEffectFromTx(tx, sc, false, IDENTITY_WARP_24);
                            }
                            return;
                        }

                        if (isOpen && FoldConfig.sIconSync && props != null && mPropsSetAlpha != null) {
                            if (p <= 0.18f) {
                                mPropsSetAlpha.invoke(props, Float.valueOf(1f));
                            } else if (p < 0.34f) {
                                float fade = (0.34f - p) / 0.16f;
                                fade = fade * fade * (3f - 2f * fade);
                                mPropsSetAlpha.invoke(props, Float.valueOf(fade));
                            } else {
                                mPropsSetAlpha.invoke(props, Float.valueOf(0f));
                            }
                        }

                        if (wantM16) {
                            invokeSetMatrix4x4(props, m16);
                        }
                        if (sWarpSupported) {
                            invokeSetWarpEffectFromTx(tx, sc, true, warp24);
                        }
                    } catch (Throwable ignored) {}
                }
            });
        } catch (Throwable t) {
            XposedBridge.log(TAG + ": IconLayerUpdater warn: " + t.getMessage());
        }

        // 2b) Hook Recents app launch & SwipeUpHandler endTarget/ZoomWindow (per-target, no global timers)
        hookRecentsAndZoomGuards(cl);

        // 3) Hook Animation Rate
        hookAnimationRate(cl);

        // 3b) Hook HyperOS-style Instant Cold Launch via native ColorOS PreStart pipeline
        hookInstantColdLaunch(cl);

        // 4) Hook TaskViewSimulator so navpill drag / Recents applies Warp + Matrix4x4 ONCE per frame
        try {
            Class<?> tvsCls = cl.loadClass("com.android.quickstep.util.TaskViewSimulator");
            XposedBridge.hookAllMethods(tvsCls, "onBuildTargetParams", new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    TL_IN_TASK_SIM.set(Boolean.TRUE);
                    TL_TASK_HAS_FRAME.set(Boolean.FALSE);
                    TL_TASK_PROPS.set(null);
                    TL_TASK_SC.set(null);
                }

                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    TL_IN_TASK_SIM.set(Boolean.FALSE);
                    try {
                        if (TL_TASK_HAS_FRAME.get()) {
                            Object props = TL_TASK_PROPS.get();
                            SurfaceControl sc = TL_TASK_SC.get();
                            float[] v9 = TL_TASK_V9.get();
                            if (props != null && sc != null && sc.isValid()) {
                                applyAppWindowEffects(props, sc, v9, true);
                            }
                        }
                    } finally {
                        TL_TASK_HAS_FRAME.set(Boolean.FALSE);
                        TL_TASK_PROPS.set(null);
                        TL_TASK_SC.set(null);
                    }
                }
            });
            XposedBridge.hookAllMethods(tvsCls, "addAppToOverviewAnim", new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    sRecentsSettleUntilNs = System.nanoTime() + 700_000_000L;
                }
            });
        } catch (Throwable t) {
            XposedBridge.log(TAG + ": TaskViewSimulator warn: " + t.getMessage());
        }

        // 5) Hook SurfaceTransaction$SurfaceProperties.setMatrix, setCornerRadius & setWindowCrop
        try {
            final Class<?> propsCls = cl.loadClass(
                    "com.android.quickstep.util.SurfaceTransaction$SurfaceProperties");
            try {
                mSetMatrix4x4 = propsCls.getMethod("setMatrix4x4", float[].class);
            } catch (Throwable t) {
                XposedBridge.log(TAG + ": [WARN] SurfaceProperties.setMatrix4x4 missing: " + t.getMessage());
            }
            try {
                mPropsSetAlpha = propsCls.getMethod("setAlpha", float.class);
            } catch (Throwable t) {
                XposedBridge.log(TAG + ": [WARN] SurfaceProperties.setAlpha missing: " + t.getMessage());
            }
            try {
                mPropsSetLayer = propsCls.getMethod("setLayer", int.class);
            } catch (Throwable ignored) {}
            try {
                fMSurface = propsCls.getDeclaredField("mSurface");
                fMSurface.setAccessible(true);
            } catch (Throwable t) {
                XposedBridge.log(TAG + ": [WARN] SurfaceProperties.mSurface missing: " + t.getMessage());
            }

            if (XposedBridge.hookAllMethods(propsCls, "setMatrix", new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    if (TL_IN_ICON_UPDATER.get()) return;
                    if (param.args == null || param.args.length != 1 || !(param.args[0] instanceof Matrix)) {
                        return;
                    }
                    checkMatrix4x4SupportOnce(cl);
                    checkWarpSupportOnce(cl);
                    if ((!sMatrix4x4Supported && !sWarpSupported) || fMSurface == null) return;

                    SurfaceControl sc;
                    try {
                        Object obj = fMSurface.get(param.thisObject);
                        if (!(obj instanceof SurfaceControl)) return;
                        sc = (SurfaceControl) obj;
                        if (!sc.isValid()) return;
                    } catch (Throwable ignored) {
                        return;
                    }

                    Matrix src = (Matrix) param.args[0];

                    if (TL_IN_TASK_SIM.get()) {
                        src.getValues(TL_TASK_V9.get());
                        TL_TASK_PROPS.set(param.thisObject);
                        TL_TASK_SC.set(sc);
                        TL_TASK_HAS_FRAME.set(Boolean.TRUE);
                        return;
                    }

                    float[] v9 = TL_M9.get();
                    src.getValues(v9);
                    applyAppWindowEffects(param.thisObject, sc, v9, false);
                }
            }).isEmpty()) {
                XposedBridge.log(TAG + ": [WARN] SurfaceProperties.setMatrix returned 0 hooks");
            }

            XposedBridge.hookAllMethods(propsCls, "setAlpha", new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    if (!FoldConfig.sEnabled || !FoldConfig.sIconSync) return;
                    if (TL_IN_ICON_UPDATER.get() || TL_IN_FLOAT_ANIM.get() || sZoomWindowPending) return;
                    if (fMSurface == null || param.args == null || param.args.length < 1
                            || !(param.args[0] instanceof Float)) {
                        return;
                    }
                    SurfaceControl sc;
                    try {
                        Object obj = fMSurface.get(param.thisObject);
                        if (!(obj instanceof SurfaceControl)) return;
                        sc = (SurfaceControl) obj;
                    } catch (Throwable ignored) {
                        return;
                    }
                    SurfState st;
                    synchronized (sSurfaceState) {
                        st = sSurfaceState.get(sc);
                    }
                    if (st == null) return;
                    float sx;
                    synchronized (st) {
                        // Open app ONLY: close app behaves cleanly like before
                        if (st.isIconSurface || st.suppressThisTransition
                                || st.inNavpillSession || st.isFloatingDrop || st.dir < 0f) {
                            return;
                        }
                        sx = st.prevSx;
                    }
                    if (sx <= 0.08f || sx >= 0.72f) return;
                    float p = Math.max(0f, Math.min(1f, (sx - 0.14f) / 0.852f));
                    float origA = ((Float) param.args[0]).floatValue();
                    float mult = 1f;
                    if (p <= 0.18f) mult = 0f;
                    else if (p < 0.34f) {
                        float t = (p - 0.18f) / 0.16f;
                        mult = t * t * (3f - 2f * t);
                    }
                    if (mult < 0.999f) {
                        param.args[0] = Float.valueOf(origA * mult);
                    }
                }
            });

            XposedBridge.hookAllMethods(propsCls, "setCornerRadius", new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    if (!FoldConfig.sEnabled) return;
                    if (param.args == null || param.args.length < 1
                            || !(param.args[0] instanceof Float)) {
                        return;
                    }
                    float r = ((Float) param.args[0]).floatValue();
                    if (TL_IN_ICON_UPDATER.get()) {
                        int iw = sLastIconCropW;
                        if (iw > 16) {
                            sLastIconCornerRatio = Math.max(0.05f, Math.min(0.55f, r / iw));
                        }
                        if (param.args.length >= 2 && param.args[1] instanceof Float) {
                            sLastIconCornerWeight = ((Float) param.args[1]).floatValue();
                        }
                        if (param.args.length >= 3 && param.args[2] instanceof Integer) {
                            sLastIconCornerVersion = ((Integer) param.args[2]).intValue();
                        }
                        sLastIconCaptureNs = System.nanoTime();
                        return;
                    }
                    if (fMSurface == null) return;
                    SurfaceControl sc;
                    try {
                        Object obj = fMSurface.get(param.thisObject);
                        if (!(obj instanceof SurfaceControl)) return;
                        sc = (SurfaceControl) obj;
                    } catch (Throwable ignored) {
                        return;
                    }
                    SurfState st;
                    synchronized (sSurfaceState) {
                        st = sSurfaceState.get(sc);
                    }
                    if (st == null) return;
                    boolean override = false;
                    float outR = r;
                    boolean overrideWeight = false;
                    float outW = 0f;
                    boolean overrideVer = false;
                    int outVer = 0;
                    boolean inFloat = TL_IN_FLOAT_ANIM.get();
                    boolean freshIcon = (System.nanoTime() - sLastIconCaptureNs) < 450_000_000L;
                    synchronized (st) {
                        if (FoldConfig.sHotParallelFix && st.dir >= 0f && st.prevSx >= 0.945f && r > 0.5f) {
                            override = true;
                            outR = 0f;
                            st.loggedClamp = true;
                        } else if (FoldConfig.sIconSync && st.dir >= 0f && !st.isIconSurface && !st.suppressThisTransition
                                && !st.inNavpillSession && !st.isFloatingDrop && !inFloat && !sZoomWindowPending
                                && st.prevSx > 0.08f && st.prevSx < 0.72f) {
                            float p = Math.max(0f, Math.min(1f, (st.prevSx - 0.14f) / 0.852f));
                            if (p < 0.52f) {
                                float u = (0.52f - p) / 0.52f;
                                u = u * u * (3f - 2f * u);
                                float baseW = (st.lastCropW > sScreenW * 0.10f) ? st.lastCropW : sScreenW;
                                float ratio = freshIcon ? Math.max(0.265f, sLastIconCornerRatio) : 0.265f;
                                float targetR = baseW * ratio;
                                if (targetR > r) {
                                    outR = r + (targetR - r) * u;
                                    override = true;
                                }
                                if (freshIcon && param.args.length >= 2 && param.args[1] instanceof Float) {
                                    float w0 = ((Float) param.args[1]).floatValue();
                                    outW = w0 + (sLastIconCornerWeight - w0) * u;
                                    overrideWeight = true;
                                }
                                if (freshIcon && u > 0.25f && param.args.length >= 3 && param.args[2] instanceof Integer) {
                                    outVer = sLastIconCornerVersion;
                                    overrideVer = true;
                                }
                            }
                        }
                    }
                    if (override) {
                        param.args[0] = Float.valueOf(outR);
                    }
                    if (overrideWeight) {
                        param.args[1] = Float.valueOf(outW);
                    }
                    if (overrideVer) {
                        param.args[2] = Integer.valueOf(outVer);
                    }
                }
            });

            XposedBridge.hookAllMethods(propsCls, "setWindowCrop", new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    if (!FoldConfig.sEnabled) return;
                    if (param.args == null || param.args.length < 1
                            || !(param.args[0] instanceof Rect)) {
                        return;
                    }
                    Rect r = (Rect) param.args[0];
                    if (r.isEmpty()) return;
                    if (TL_IN_ICON_UPDATER.get()) {
                        int iw = r.width();
                        if (iw > Math.round(sScreenW * 0.015f)) sLastIconCropW = iw;
                        return;
                    }
                    if (fMSurface == null) return;
                    SurfaceControl sc;
                    try {
                        Object obj = fMSurface.get(param.thisObject);
                        if (!(obj instanceof SurfaceControl)) return;
                        sc = (SurfaceControl) obj;
                    } catch (Throwable ignored) {
                        return;
                    }
                    SurfState st;
                    synchronized (sSurfaceState) {
                        st = sSurfaceState.get(sc);
                    }
                    if (st == null) return;

                    int origLeft = r.left;
                    int origTop = r.top;
                    int origW = r.width();
                    int origH = r.height();

                    float sx;
                    boolean skipCrop;
                    boolean inFloat = TL_IN_FLOAT_ANIM.get();
                    synchronized (st) {
                        st.lastCropLeft = origLeft;
                        st.lastCropTop = origTop;
                        st.lastCropW = origW;
                        st.lastCropH = origH;
                        sx = st.prevSx;
                        skipCrop = !FoldConfig.sIconSync || st.dir < 0f || st.isIconSurface || st.suppressThisTransition
                                || st.inNavpillSession || st.isFloatingDrop || inFloat || sZoomWindowPending;
                    }
                    if (skipCrop) return;
                    if (sx <= 0.08f || sx >= 0.72f) return;

                    float p = Math.max(0f, Math.min(1f, (sx - 0.14f) / 0.852f));
                    if (p >= 0.62f) return;

                    initRuntimeOnce();
                    int fullH = Math.max(origH, Math.round(sScreenH));
                    boolean freshIcon = (System.nanoTime() - sLastIconCaptureNs) < 450_000_000L;
                    int capH = (freshIcon && p < 0.55f)
                            ? Math.round(origW * Math.max(1.0f, sLastIconAspect))
                            : computeIconSyncedCropH(p, origW, fullH);
                    if (capH > Math.round(sScreenW * 0.10f) && origH > capH) {
                        // Top-aligned crop matching RectTransformHelper's postTranslate(x, y): zero vertical shift
                        Rect tmp = TL_CROP_TMP.get();
                        tmp.set(origLeft, origTop, r.right, Math.min(r.bottom, origTop + capH));
                        synchronized (st) {
                            st.lastCropTop = tmp.top;
                            st.lastCropH = tmp.height();
                        }
                        param.args[0] = tmp;
                    }
                }
            });

            XposedBridge.log(TAG + ": Hooked v1.0.4 SmoothCore + RustFrame"
                    + (fMSurface == null ? " [WARN: mSurface=null]" : ""));
            Handler h = getMainHandler();
            if (h != null) {
                h.postDelayed(new Runnable() {
                    @Override public void run() {
                        initRuntimeOnce();
                    }
                }, 600L);
            }
        } catch (Throwable t) {
            XposedBridge.log(TAG + ": Hook err: " + t.getMessage());
        }
    }

    private static int computeIconSyncedCropH(float p, int width, int fullH) {
        if (FoldMath.isLoaded()) {
            return FoldMath.nativeComputeIconCropH(p, width, fullH);
        }
        if (width <= 0 || fullH <= width) return fullH;
        if (p <= 0.14f) return width;
        if (p >= 0.62f) return fullH;
        float t = (p - 0.14f) / 0.48f;
        t = t * t * (3f - 2f * t);
        float ease = t * (0.35f + 0.65f * t);
        return Math.round(width + (fullH - width) * ease);
    }

    private static float computeOpenRamp(long startNs, long nowNs) {
        if (startNs <= 0L || nowNs <= startNs) return 0.14f;
        float rampMs = 95f / Math.max(0.25f, FoldConfig.sAnimRate);
        float t = Math.min(1f, (nowNs - startNs) / (rampMs * 1_000_000f));
        float smooth = t * t * (3f - 2f * t);
        return 0.14f + 0.86f * smooth;
    }

    private static void markSuppressOnTargets(Object remoteAnimTargets, boolean suppress) {
        if (remoteAnimTargets == null) return;
        try {
            if (fTargetsApps == null) {
                fTargetsApps = findFieldInHierarchy(remoteAnimTargets.getClass(), "apps");
            }
            if (fTargetsApps == null) return;
            Object arr = fTargetsApps.get(remoteAnimTargets);
            if (!(arr instanceof Object[])) return;
            Object[] targets = (Object[]) arr;
            for (int i = 0; i < targets.length; i++) {
                Object t = targets[i];
                if (t == null) continue;
                if (fTargetLeash == null) {
                    fTargetLeash = findFieldInHierarchy(t.getClass(), "leash");
                }
                if (fTargetLeash == null) continue;
                Object l = fTargetLeash.get(t);
                if (l instanceof SurfaceControl) {
                    SurfaceControl sc = (SurfaceControl) l;
                    synchronized (sSurfaceState) {
                        SurfState st = sSurfaceState.get(sc);
                        if (st == null) {
                            st = new SurfState();
                            st.isIconSurface = sc.toString().contains("iconViewSurface");
                            sSurfaceState.put(sc, st);
                        }
                        if (!st.isIconSurface) {
                            st.suppressThisTransition = suppress;
                        }
                    }
                }
            }
        } catch (Throwable ignored) {}
    }

    private static void hookRecentsAndZoomGuards(ClassLoader cl) {
        // 1) Distinguish Recent Apps card launches (suppress) from Workspace/Dock/Parallel icon launches (unsuppress)
        XC_MethodHook recentsLaunchHook = new XC_MethodHook() {
            @Override
            protected void beforeHookedMethod(MethodHookParam param) {
                sLastRecentsLaunchNs = System.nanoTime();
                if (param.args == null) return;
                for (int i = 0; i < param.args.length; i++) {
                    if (param.args[i] != null && param.args[i].getClass().getName().endsWith("RemoteAnimationTargets")) {
                        markSuppressOnTargets(param.args[i], true);
                    }
                }
            }
        };
        XC_MethodHook iconOrTaskLaunchHook = new XC_MethodHook() {
            @Override
            protected void beforeHookedMethod(MethodHookParam param) {
                if (param.args == null || param.args.length < 1 || param.args[0] == null) return;
                boolean isTaskView = param.args[0].getClass().getName().endsWith("TaskView");
                if (isTaskView) {
                    sLastRecentsLaunchNs = System.nanoTime();
                } else {
                    sLastIconLaunchNs = System.nanoTime();
                    sSwipeGestureActive = false;
                    sBreakOpenActive = false;
                    sMotionPauseActive = false;
                }
                for (int i = 1; i < param.args.length; i++) {
                    if (param.args[i] != null && param.args[i].getClass().getName().endsWith("RemoteAnimationTargets")) {
                        markSuppressOnTargets(param.args[i], isTaskView);
                    }
                }
            }
        };
        try {
            Class<?> c1 = cl.loadClass("com.android.launcher3.OplusQuickstepTransitionManagerImpl");
            XposedBridge.hookAllMethods(c1, "composeRecentsLaunchAnimator", recentsLaunchHook);
        } catch (Throwable ignored) {}
        try {
            Class<?> c2 = cl.loadClass("com.android.launcher3.QuickstepTransitionManager");
            XposedBridge.hookAllMethods(c2, "composeRecentsLaunchAnimator", recentsLaunchHook);
        } catch (Throwable ignored) {}
        try {
            Class<?> h1 = cl.loadClass("com.android.launcher3.anim.OplusLauncherAppTransitionHelper");
            XposedBridge.hookAllMethods(h1, "startAppLaunchWindowAnim", iconOrTaskLaunchHook);
            XposedBridge.hookAllMethods(h1, "updateAppLaunchWindowAnim", iconOrTaskLaunchHook);
            XposedBridge.hookAllMethods(h1, "startTaskViewLaunchWindowAnim", recentsLaunchHook);
        } catch (Throwable ignored) {}
        try {
            Class<?> h2 = cl.loadClass("com.android.launcher3.anim.OplusLauncherAppTransitionHelperV2");
            XposedBridge.hookAllMethods(h2, "startAppLaunchWindowAnim", iconOrTaskLaunchHook);
            XposedBridge.hookAllMethods(h2, "updateAppLaunchWindowAnim", iconOrTaskLaunchHook);
        } catch (Throwable ignored) {}

        // 2) Track SwipeUpHandler end target & Floating Window (ZoomWindow) transitions
        try {
            Class<?> suhCls = cl.loadClass("com.oplus.quickstep.gesture.OplusBaseSwipeUpHandler");
            try {
                mIsAnimToZoom = suhCls.getMethod("isAnimatingToZoomWindow");
            } catch (Throwable ignored) {}

            XposedBridge.hookAllMethods(suhCls, "onWindowAnimationStart", new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    boolean animatingZoom = false;
                    if (mIsAnimToZoom != null && param.thisObject != null) {
                        try {
                            animatingZoom = Boolean.TRUE.equals(mIsAnimToZoom.invoke(param.thisObject));
                        } catch (Throwable ignored) {}
                    }
                    if (!animatingZoom && !sZoomWindowPending) {
                        sGestureTargetIsHome = true;
                        sZoomWindowPending = false;
                    }
                }
            });
            XposedBridge.hookAllMethods(suhCls, "setEndTarget", new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    if (param.args != null && param.args.length >= 1 && param.args[0] != null) {
                        String name = param.args[0].toString();
                        sGestureTargetIsHome = "HOME".equals(name);
                    }
                }
            });
            XposedBridge.hookAllMethods(suhCls, "createAnimateToHome", new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    sZoomWindowPending = false;
                    sGestureTargetIsHome = true;
                    sBreakOpenActive = false;
                    sMotionPauseActive = false;
                    sSwipeGestureActive = false;
                }
            });
            XC_MethodHook zoomHook = new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    sZoomWindowPending = true;
                    sGestureTargetIsHome = false;
                }
            };
            XposedBridge.hookAllMethods(suhCls, "createAnimateToFloatOrMiniWindow", zoomHook);
            XposedBridge.hookAllMethods(suhCls, "finishRecentsControllerToZoom", zoomHook);
            XposedBridge.hookAllMethods(suhCls, "setNotifyHideZoomWindow", new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    if (param.args != null && param.args.length >= 1
                            && Boolean.TRUE.equals(param.args[0])) {
                        sZoomWindowPending = true;
                        sGestureTargetIsHome = false;
                    }
                }
            });
            XposedBridge.hookAllMethods(suhCls, "onGestureStarted", new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    sSwipeGestureActive = true;
                    sBreakOpenActive = false;
                    sMotionPauseActive = false;
                }
            });
            XposedBridge.hookAllMethods(suhCls, "createBreakAppOpenAnim", new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    sSwipeGestureActive = true;
                    sBreakOpenActive = true;
                }
            });
            XC_MethodHook gestureEndReset = new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    sSwipeGestureActive = false;
                    sBreakOpenActive = false;
                    sMotionPauseActive = false;
                }
            };
            XposedBridge.hookAllMethods(suhCls, "onWindowAnimationEnd", gestureEndReset);
            XposedBridge.hookAllMethods(suhCls, "cancelBreakOpenAnimIfNeeded", gestureEndReset);
        } catch (Throwable t) {
            XposedBridge.log(TAG + ": [WARN] OplusBaseSwipeUpHandler hook failed: " + t.getMessage());
        }

        try {
            Class<?> mpCls = cl.loadClass("com.android.quickstep.AbsSwipeUpHandler$5");
            XposedBridge.hookAllMethods(mpCls, "onMotionPauseDetected", new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    sMotionPauseActive = true;
                    sRecentsSettleUntilNs = Math.max(
                            sRecentsSettleUntilNs, System.nanoTime() + 900_000_000L);
                }
            });
            XposedBridge.hookAllMethods(mpCls, "onMotionPauseChanged", new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    Object p = (param.args != null && param.args.length > 0) ? param.args[0] : null;
                    if (Boolean.TRUE.equals(p)) {
                        sMotionPauseActive = true;
                        sRecentsSettleUntilNs = Math.max(
                                sRecentsSettleUntilNs, System.nanoTime() + 900_000_000L);
                    }
                }
            });
        } catch (Throwable ignored) {}

        try {
            Class<?> floatUpdateCls = cl.loadClass(
                    "com.oplus.quickstep.gesture.OplusBaseSwipeUpHandler$createAnimateToFloatOrMiniWindow$1");
            XposedBridge.hookAllMethods(floatUpdateCls, "onUpdate", new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    if (param.args != null && param.args.length >= 2
                            && (param.args[0] instanceof RectF)
                            && (param.args[1] instanceof Float)) {
                        sZoomWindowPending = true;
                        sGestureTargetIsHome = false;
                        TL_FLOAT_RECT.get().set((RectF) param.args[0]);
                        TL_FLOAT_PROGRESS.set((Float) param.args[1]);
                        TL_IN_FLOAT_ANIM.set(Boolean.TRUE);
                    }
                }

                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    TL_IN_FLOAT_ANIM.set(Boolean.FALSE);
                }
            });
        } catch (Throwable ignored) {}

        try {
            Class<?> floatAnimCls = cl.loadClass(
                    "com.oplus.quickstep.gesture.OplusBaseSwipeUpHandler$createAnimateToFloatOrMiniWindow$2");
            XposedBridge.hookAllMethods(floatAnimCls, "onAnimationStart", new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    sZoomWindowPending = true;
                    sGestureTargetIsHome = false;
                }
            });
            XC_MethodHook endReset = new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    sZoomWindowPending = false;
                }
            };
            XposedBridge.hookAllMethods(floatAnimCls, "onAnimationEnd", endReset);
            XposedBridge.hookAllMethods(floatAnimCls, "onAnimationCancel", endReset);
        } catch (Throwable ignored) {}
    }

    private static void hookAnimationRate(ClassLoader cl) {
        XC_MethodHook springFrameHook = new XC_MethodHook() {
            @Override
            protected void beforeHookedMethod(MethodHookParam param) {
                initRuntimeOnce();
                if (!FoldConfig.sEnabled) return;
                float rate = FoldConfig.sAnimRate;
                if (Math.abs(rate - 1.0f) < 0.01f) return;
                if (param.args == null || param.args.length < 1 || !(param.args[0] instanceof Long)) return;

                long realMs = ((Long) param.args[0]).longValue();
                SpringClock clk;
                synchronized (sSpringClocks) {
                    clk = sSpringClocks.get(param.thisObject);
                    if (clk == null) {
                        clk = new SpringClock();
                        sSpringClocks.put(param.thisObject, clk);
                    }
                }
                synchronized (clk) {
                    if (clk.lastRealMs == 0L || realMs <= clk.lastRealMs || (realMs - clk.lastRealMs) > 120L) {
                        clk.lastRealMs = realMs;
                        clk.virtualMs = realMs;
                        clk.fracRem = 0.0;
                    } else {
                        double scaled = (realMs - clk.lastRealMs) * (double) rate + clk.fracRem;
                        long step = Math.max(1L, (long) Math.floor(scaled));
                        clk.fracRem = Math.max(0.0, scaled - step);
                        clk.lastRealMs = realMs;
                        clk.virtualMs += step;
                        param.args[0] = Long.valueOf(clk.virtualMs);
                    }
                }
            }
        };
        int springHooks = 0;
        try {
            Class<?> mdaCls = cl.loadClass("com.android.quickstep.util.animation.MultiDynamicAnimation");
            springHooks += XposedBridge.hookAllMethods(mdaCls, "doAnimationFrame", springFrameHook).size();
        } catch (Throwable ignored) {}
        boolean dynHooked = false;
        try {
            Class<?> dynCls = cl.loadClass("androidx.dynamicanimation.animation.DynamicAnimation");
            int n = XposedBridge.hookAllMethods(dynCls, "doAnimationFrame", springFrameHook).size();
            springHooks += n;
            dynHooked = (n > 0);
        } catch (Throwable ignored) {}
        if (!dynHooked) {
            try {
                Class<?> adynCls = cl.loadClass("androidx.dynamicanimation.animation.e");
                springHooks += XposedBridge.hookAllMethods(adynCls, "doAnimationFrame", springFrameHook).size();
            } catch (Throwable ignored) {}
        }
        if (springHooks == 0) {
            XposedBridge.log(TAG + ": [WARN] No spring doAnimationFrame hooks attached");
        }

        try {
            Class<?> oltvaCls = cl.loadClass("com.android.launcher3.OplusLauncherAppTransitionValueAnimator");
            XC_MethodHook scaleLongReturn = new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    initRuntimeOnce();
                    if (!FoldConfig.sEnabled) return;
                    float rate = FoldConfig.sAnimRate;
                    if (Math.abs(rate - 1.0f) < 0.01f) return;
                    Object res = param.getResult();
                    if (res instanceof Long) {
                        long dur = ((Long) res).longValue();
                        if (dur > 0L) {
                            param.setResult(Long.valueOf(Math.max(40L, Math.round(dur / rate))));
                        }
                    }
                }
            };
            XposedBridge.hookAllMethods(oltvaCls, "getAppLaunchAnimDuration", scaleLongReturn);
            XposedBridge.hookAllMethods(oltvaCls, "getAppLaunchContentAnimDuration", scaleLongReturn);
            XposedBridge.hookAllMethods(oltvaCls, "getAppLaunchDepthAnimDuration", scaleLongReturn);
        } catch (Throwable ignored) {}

        try {
            final Class<?> atvaCls = cl.loadClass("com.oplus.quickstep.taskviewremoteanim.common.AppTransitionValueAnimator");
            final Field fAnim = findFieldInHierarchy(atvaCls, "mAnimator");
            XposedBridge.hookAllConstructors(atvaCls, new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    if (!FoldConfig.sEnabled || fAnim == null) return;
                    float rate = FoldConfig.sAnimRate;
                    if (Math.abs(rate - 1.0f) < 0.01f) return;
                    try {
                        Object obj = fAnim.get(param.thisObject);
                        if (obj instanceof ValueAnimator) {
                            ValueAnimator va = (ValueAnimator) obj;
                            long dur = va.getDuration();
                            if (dur > 0L) {
                                va.setDuration(Math.max(40L, Math.round(dur / rate)));
                            }
                        }
                    } catch (Throwable ignored) {}
                }
            });
        } catch (Throwable ignored) {}

        XC_MethodHook transScopeHook = new XC_MethodHook() {
            @Override
            protected void beforeHookedMethod(MethodHookParam param) {
                TL_IN_TRANSITION.set(Integer.valueOf(TL_IN_TRANSITION.get() + 1));
            }

            @Override
            protected void afterHookedMethod(MethodHookParam param) {
                int c = TL_IN_TRANSITION.get() - 1;
                TL_IN_TRANSITION.set(Integer.valueOf(Math.max(0, c)));
            }
        };
        String[] transMethods = new String[]{
                "com.android.launcher3.OplusQuickstepTransitionManagerImpl", "startIconLaunchAnimator",
                "com.android.launcher3.OplusQuickstepTransitionManagerImpl", "startAppCloseAnimator",
                "com.android.launcher3.OplusQuickstepTransitionManagerImpl", "composeRecentsLaunchAnimator",
                "com.android.launcher3.anim.OplusLauncherAppTransitionHelper", "startTaskViewLaunchWindowAnim",
                "com.android.launcher3.anim.OplusLauncherAppTransitionHelper", "startTaskViewLaunchViewAnim",
                "com.android.launcher3.anim.OplusLauncherAppTransitionHelperV2", "updateAppLaunchWindowAnim"
        };
        for (int i = 0; i < transMethods.length; i += 2) {
            try {
                Class<?> c = cl.loadClass(transMethods[i]);
                XposedBridge.hookAllMethods(c, transMethods[i + 1], transScopeHook);
            } catch (Throwable ignored) {}
        }

        try {
            XposedBridge.hookAllMethods(ValueAnimator.class, "setDuration", new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    if (TL_IN_TRANSITION.get() <= 0 || !FoldConfig.sEnabled) return;
                    float rate = FoldConfig.sAnimRate;
                    if (Math.abs(rate - 1.0f) < 0.01f) return;
                    if (param.args != null && param.args.length == 1 && param.args[0] instanceof Long) {
                        long dur = ((Long) param.args[0]).longValue();
                        if (dur > 0L) {
                            param.args[0] = Long.valueOf(Math.max(40L, Math.round(dur / rate)));
                        }
                    }
                }
            });
        } catch (Throwable ignored) {}
    }

    private static float ndcX(float nx, float w) {
        return (nx * 0.5f + 0.5f) * w;
    }

    private static float ndcY(float ny, float h) {
        return (0.5f - ny * 0.5f) * h;
    }

    private static void saveClipIconWarp(View v, float[] out26) {
        synchronized (sIconOut26) {
            float[] buf = sIconOut26.get(v);
            if (buf == null) {
                buf = new float[27];
                sIconOut26.put(v, buf);
            }
            System.arraycopy(out26, 0, buf, 0, 26);
            buf[26] = 1f;
        }
    }

    private static void clearClipIconWarp(View v) {
        synchronized (sIconOut26) {
            float[] buf = sIconOut26.get(v);
            if (buf != null) buf[26] = 0f;
        }
    }

    private static void resetSurfaceProps(SurfState st, Object props, SurfaceControl sc) {
        boolean wasActive = false;
        boolean wasOpen = true;
        float lastSx = 0f;
        synchronized (st) {
            wasActive = st.isTilted || st.isWarped;
            wasOpen = st.dir >= 0f;
            lastSx = st.prevSx;
            if (st.isTilted) {
                st.isTilted = false;
                if (sMatrix4x4Supported && mSetMatrix4x4 != null) {
                    invokeSetMatrix4x4(props, IDENTITY_16);
                }
            }
            if (st.isWarped) {
                st.isWarped = false;
                if (sWarpSupported) {
                    invokeSetWarpEffectFromProps(props, sc, false, IDENTITY_WARP_24);
                }
            }
            if (wasActive) {
                st.loggedStart = false;
                st.loggedClamp = false;
            }
        }
        if (wasActive) {
            if (FoldConfig.sHotParallelFix && wasOpen && lastSx >= 0.945f) {
                invokeSetCornerRadiusFromProps(props, sc, 0f);
            }
        }
    }

    private static void armWatchdog(final SurfState st, SurfaceControl sc, long nowNs) {
        synchronized (st) {
            st.lastActiveEffectNs = nowNs;
            if (st.scRef == null || st.scRef.get() != sc) {
                st.scRef = new WeakReference<SurfaceControl>(sc);
            }
            if (st.watchdogTask == null) {
                st.watchdogTask = new Runnable() {
                    @Override
                    public void run() {
                        SurfaceControl target = null;
                        boolean doClear = false;
                        boolean wasOpen = true;
                        long remainingMs = 0L;
                        synchronized (st) {
                            if (!st.isTilted && !st.isWarped) {
                                st.watchdogArmed = false;
                                return;
                            }
                            long idleNs = System.nanoTime() - st.lastActiveEffectNs;
                            if (idleNs >= 135_000_000L) {
                                st.isTilted = false;
                                st.isWarped = false;
                                st.curWeight = 0f;
                                st.watchdogArmed = false;
                                st.loggedStart = false;
                                st.loggedClamp = false;
                                wasOpen = st.lastWasOpen;
                                target = (st.scRef != null) ? st.scRef.get() : null;
                                doClear = true;
                            } else {
                                remainingMs = Math.max(40L, (140_000_000L - idleNs) / 1_000_000L);
                            }
                        }
                        if (doClear) {
                            if (target != null && target.isValid()) {
                                forceResetSurfaceDirect(target, wasOpen && FoldConfig.sHotParallelFix);
                            }
                        } else {
                            Handler h = getMainHandler();
                            if (h != null) {
                                h.postDelayed(this, remainingMs);
                            }
                        }
                    }
                };
            }
            if (!st.watchdogArmed) {
                Handler h = getMainHandler();
                if (h != null) {
                    st.watchdogArmed = true;
                    h.postDelayed(st.watchdogTask, 150L);
                }
            }
        }
    }

    private static void forceResetSurfaceDirect(SurfaceControl sc, boolean clearCorner) {
        SurfaceControl.Transaction tx = null;
        try {
            tx = new SurfaceControl.Transaction();
            boolean changed = false;
            if (sWarpSupported && mSetWarpEffect != null) {
                mSetWarpEffect.invoke(tx, sc, false, IDENTITY_WARP_24);
                changed = true;
            }
            if (sMatrix4x4Supported && mTxSetMatrix4x4 != null) {
                mTxSetMatrix4x4.invoke(tx, sc, IDENTITY_16);
                changed = true;
            }
            if (clearCorner) {
                tx.setCornerRadius(sc, 0f);
                changed = true;
            }
            if (changed) {
                tx.apply();
            }
        } catch (Throwable ignored) {
        } finally {
            if (tx != null) {
                try { tx.close(); } catch (Throwable ignored) {}
            }
        }
    }

    private static void applyAppWindowEffects(
            Object props, SurfaceControl sc, float[] v9, boolean inTaskSim) {
        initRuntimeOnce();

        float sx = v9[0];
        float skx = v9[1];
        float tx = v9[2];
        float sky = v9[3];
        float sy = v9[4];
        float ty = v9[5];

        SurfState st;
        synchronized (sSurfaceState) {
            st = sSurfaceState.get(sc);
            if (st == null) {
                st = new SurfState();
                st.prevSx = sx;
                st.isIconSurface = sc.toString().contains("iconViewSurface");
                sSurfaceState.put(sc, st);
            }
        }

        if (!FoldConfig.sEnabled) {
            st.prevSx = sx;
            resetSurfaceProps(st, props, sc);
            st.curWeight = 0f;
            st.openRampInit = false;
            st.openStartNs = 0L;
            st.inNavpillSession = false;
            st.holdSettled = false;
            st.isFloatingDrop = false;
            st.seenFirstFrame = false;
            st.suppressThisTransition = false;
            return;
        }

        if (sx <= 0.08f || sx >= 0.988f || sy <= 0.08f || sy >= 0.988f
                || Math.abs(skx) > 0.002f || Math.abs(sky) > 0.002f) {
            st.prevSx = sx;
            resetSurfaceProps(st, props, sc);
            st.curWeight = 0f;
            st.openRampInit = false;
            st.openStartNs = 0L;
            st.inNavpillSession = false;
            st.holdSettled = false;
            st.isFloatingDrop = false;
            st.lastCropLeft = 0;
            st.lastCropTop = 0;
            st.lastCropW = 0;
            st.lastCropH = 0;
            st.holdAnchorSx = 1f;
            st.minSx = 1f;
            st.seenFirstFrame = false;
            st.suppressThisTransition = false;
            return;
        }

        long nowNs = System.nanoTime();
        float delta = sx - st.prevSx;
        st.prevSx = sx;

        boolean inFloat = TL_IN_FLOAT_ANIM.get();
        if (inFloat) {
            st.isFloatingDrop = true;
            st.suppressThisTransition = false;
            st.seenFirstFrame = true;
        } else if (st.isFloatingDrop) {
            // Keep settled once floating-window handoff completes
            resetSurfaceProps(st, props, sc);
            st.curWeight = 0f;
            return;
        }

        float p;
        boolean isOpen;
        float cx, cy;
        float sw = sScreenW;
        float sh = sScreenH;
        float pivX, pivY;

        if (st.isIconSurface) {
            if (st.lastCropW > 0 && st.lastCropH > 0) {
                pivX = st.lastCropLeft + st.lastCropW * 0.5f;
                pivY = st.lastCropTop + st.lastCropH * 0.5f;
            } else {
                pivX = sw * 0.5f;
                pivY = sw * 0.5f;
            }
        } else if (st.lastCropW > sw * 0.10f && st.lastCropH > sw * 0.10f) {
            pivX = st.lastCropLeft + st.lastCropW * 0.5f;
            pivY = st.lastCropTop + st.lastCropH * 0.5f;
        } else if (!st.inNavpillSession && !inFloat && sx < 0.72f) {
            float estP = Math.max(0f, Math.min(1f, (sx - 0.14f) / 0.852f));
            int estH = computeIconSyncedCropH(estP, Math.round(sw), Math.round(sh));
            pivX = sw * 0.5f;
            pivY = estH * 0.5f;
        } else {
            pivX = sw * 0.5f;
            pivY = sh * 0.5f;
        }

        if (inFloat) {
            float fp = TL_FLOAT_PROGRESS.get();
            if (fp >= 0.84f) {
                resetSurfaceProps(st, props, sc);
                st.curWeight = 0f;
                return;
            }
            float u = Math.max(0f, Math.min(1f, fp / 0.84f));
            float fadeIn = Math.min(1f, u / 0.22f);
            fadeIn = fadeIn * fadeIn * (3f - 2f * fadeIn);
            float fadeOut = (u <= 0.42f) ? 1f : Math.max(0f, (1f - u) / 0.58f);
            fadeOut = fadeOut * fadeOut * (3f - 2f * fadeOut);
            float weight = 0.88f * fadeIn * fadeOut;
            st.curWeight = weight;
            if (weight < 0.008f) {
                resetSurfaceProps(st, props, sc);
                return;
            }
            st.dir = -1f;
            isOpen = false;
            p = 0.85f - 0.70f * u;
            RectF fRect = TL_FLOAT_RECT.get();
            cx = (fRect.width() > 1f) ? fRect.centerX() : (tx + sx * pivX);
            cy = (fRect.height() > 1f) ? fRect.centerY() : (ty + sy * pivY);
        } else {
            // Suppress Recent Apps card launches (always start open at sx > 0.36f without TaskViewSimulator),
            // but never suppress genuine workspace/dock/parallel icon launches.
            if (!st.seenFirstFrame) {
                st.seenFirstFrame = true;
                boolean recentIconLaunch = (nowNs - sLastIconLaunchNs) <= 800_000_000L
                        && sLastIconLaunchNs >= sLastRecentsLaunchNs;
                if (!inTaskSim && !recentIconLaunch && delta >= 0f && sx > 0.36f && sx < 0.85f
                        && !sColdPreStartActive && nowNs >= sPreStartHandoffUntilNs) {
                    st.suppressThisTransition = true;
                }
            } else if (st.suppressThisTransition && !inTaskSim && delta > 0.008f && sx < 0.28f) {
                st.suppressThisTransition = false;
            }
            if (st.suppressThisTransition) {
                resetSurfaceProps(st, props, sc);
                st.curWeight = 0f;
                return;
            }

            boolean inDragSession = inTaskSim || sBreakOpenActive || sMotionPauseActive;
            if (inDragSession && !st.inNavpillSession) {
                if (st.dir > 0f && st.curWeight > 0.06f) {
                    st.curWeight *= 0.62f;
                    if (st.curWeight <= 0.06f) {
                        st.inNavpillSession = true;
                        st.dir = -1f;
                        st.holdSettled = sMotionPauseActive || (sBreakOpenActive && delta >= -0.005f);
                        st.holdAnchorSx = sx;
                        st.minSx = sx;
                        st.lastActiveDragNs = nowNs;
                    }
                } else {
                    st.inNavpillSession = true;
                    st.dir = -1f;
                    st.holdSettled = sMotionPauseActive;
                    st.holdAnchorSx = sx;
                    st.minSx = sx;
                    st.lastActiveDragNs = nowNs;
                }
            }

            float holdWeight = 1f;
            if (st.inNavpillSession) {
                st.dir = -1f;
                if (inDragSession) {
                    if (!st.holdSettled) {
                        if (!sMotionPauseActive && sx < st.minSx - 0.018f && sx > 0.44f) {
                            st.minSx = sx;
                            st.lastActiveDragNs = nowNs;
                        }
                        if (sMotionPauseActive || nowNs < sRecentsSettleUntilNs || sZoomWindowPending) {
                            holdWeight = 0f;
                            st.holdSettled = true;
                            st.holdAnchorSx = sx;
                        } else {
                            long elapsedMs = (nowNs - st.lastActiveDragNs) / 1_000_000L;
                            if (elapsedMs > 95L) {
                                holdWeight = Math.max(0f, 1f - (elapsedMs - 95L) / 135f);
                                if (holdWeight <= 0.03f) {
                                    st.holdSettled = true;
                                    st.holdAnchorSx = sx;
                                }
                            }
                        }
                    }
                    if (st.holdSettled) {
                        holdWeight = 0f;
                        sLastFlatHoldNs = nowNs;
                    }
                } else {
                    if (delta > 0.008f && !sZoomWindowPending) {
                        st.inNavpillSession = false;
                        st.holdSettled = false;
                        st.dir = 1f;
                    } else if (st.holdSettled) {
                        // Only re-arm warp if genuinely heading Home (endTarget == HOME & not ZoomWindow)
                        if (sGestureTargetIsHome && !sZoomWindowPending
                                && delta < -0.010f && sx < st.holdAnchorSx - 0.025f) {
                            st.holdSettled = false;
                            holdWeight = 1f;
                        } else {
                            holdWeight = 0f;
                            sLastFlatHoldNs = nowNs;
                        }
                    }
                }
            } else {
                if (delta > 0.0005f) st.dir = 1f;
                else if (delta < -0.0005f) st.dir = -1f;
            }

            isOpen = (st.dir >= 0f);
            p = Math.max(0f, Math.min(1f, (sx - 0.14f) / 0.852f));
            float maxActiveP = isOpen ? Math.min(0.992f, FoldConfig.sOpenEndP + 0.01f) : 0.986f;

            float targetWeight = 0f;
            if (p > 0.002f && p < maxActiveP && holdWeight > 0.01f) {
                targetWeight = st.inNavpillSession ? (0.78f * holdWeight) : 1.0f;
            }
            if (inDragSession && !st.inNavpillSession && st.dir > 0f) {
                targetWeight = 0f;
            }

            if (inDragSession || st.inNavpillSession) {
                float smooth = inDragSession ? 0.24f : 0.20f;
                if (st.curWeight < 0.20f && p > 0.12f && p < 0.90f && st.inNavpillSession) {
                    smooth = Math.min(smooth, 0.15f);
                }
                st.curWeight += (targetWeight - st.curWeight) * smooth;
            } else {
                st.curWeight = targetWeight;
            }

            if (st.curWeight < 0.008f) {
                resetSurfaceProps(st, props, sc);
                return;
            }

            cx = tx + sx * pivX;
            cy = ty + sy * pivY;
        }

        boolean wantM16 = (sMatrix4x4Supported && mSetMatrix4x4 != null);
        float avgScale = (sx + sy) * 0.5f;
        float invD = (-1.0f / getScreenCamDist(sw, sh)) * avgScale;
        float[] warp24 = TL_WARP24.get();
        float[] m16 = TL_M16.get();
        int active;

        if (FoldMath.isLoaded()) {
            float[] out43 = TL_OUT43.get();
            active = FoldMath.nativeComputeFrame(
                    p, cx, cy, sw, sh, isOpen ? 1 : 0, st.curWeight,
                    FoldConfig.sTiltScale, FoldConfig.sWarpScale, FoldConfig.sOpenEndP,
                    FoldConfig.sUncurlSpeed, FoldConfig.sCleanFunnel ? 1 : 0,
                    pivX, pivY, invD, wantM16 ? 1 : 0, out43);
            if (active == 0) {
                resetSurfaceProps(st, props, sc);
                return;
            }
            System.arraycopy(out43, 2, warp24, 0, 24);
            if (wantM16) {
                System.arraycopy(out43, 26, m16, 0, 16);
            }
        } else {
            float[] out26 = TL_OUT26.get();
            active = computeWarpAndTilt(p, cx, cy, sw, sh, isOpen, st.curWeight, out26);
            if (active == 0) {
                resetSurfaceProps(st, props, sc);
                return;
            }
            System.arraycopy(out26, 2, warp24, 0, 24);
            if (wantM16) {
                buildLocalRowMajorTilt4x4(m16, pivX, pivY, out26[0], out26[1], invD);
            }
        }

        synchronized (st) {
            st.lastWasOpen = isOpen;
            st.loggedStart = true;
            if (wantM16) {
                st.isTilted = true;
                invokeSetMatrix4x4(props, m16);
            }

            if (sWarpSupported) {
                st.isWarped = true;
                invokeSetWarpEffectFromProps(props, sc, true, warp24);
            }
        }
        armWatchdog(st, sc, nowNs);
    }

    private static int computeWarpAndTilt(
            float p, float cx, float cy, float sw, float sh, boolean isOpen, float weight, float[] out26) {
        if (FoldMath.isLoaded()) {
            return FoldMath.nativeComputeWarpAndTilt(
                    p, cx, cy, sw, sh, isOpen ? 1 : 0, weight,
                    FoldConfig.sTiltScale, FoldConfig.sWarpScale, FoldConfig.sOpenEndP,
                    FoldConfig.sUncurlSpeed, FoldConfig.sCleanFunnel ? 1 : 0, out26);
        }
        float pc = Math.max(0f, Math.min(1f, p));
        float bell;
        if (isOpen) {
            float endP = Math.max(0.75f, Math.min(0.99f, FoldConfig.sOpenEndP));
            float u = Math.max(0f, Math.min(1f, pc / endP));
            if (u <= 0f || u >= 1f) bell = 0f;
            else if (u < 0.34f) bell = (float) (0.5 * (1.0 - Math.cos((u / 0.34f) * Math.PI)));
            else bell = (float) Math.pow(0.5 * (1.0 + Math.cos(((u - 0.34f) / 0.66f) * Math.PI)), 0.82);
        } else {
            float u = Math.max(0f, Math.min(1f, (pc - 0.006f) / 0.979f));
            if (u <= 0f || u >= 1f) bell = 0f;
            else if (u < 0.38f) bell = (float) (0.5 * (1.0 - Math.cos((u / 0.38f) * Math.PI)));
            else bell = (float) Math.pow(0.5 * (1.0 + Math.cos(((u - 0.38f) / 0.62f) * Math.PI)), 1.30);
        }
        float wt = Math.max(0f, Math.min(1.85f, bell * weight * FoldConfig.sTiltScale));
        if (wt < 0.004f) {
            out26[0] = 0f;
            out26[1] = 0f;
            System.arraycopy(IDENTITY_WARP_24, 0, out26, 2, 24);
            return 0;
        }
        float nx = Math.max(-1f, Math.min(1f, ((cx / sw) - 0.5f) * 2f));
        float ny = Math.max(-1f, Math.min(1f, ((cy / sh) - 0.5f) * 2f));
        out26[0] = -Math.copySign((float) Math.pow(Math.abs(ny), 0.45), ny) * 25.5f * wt;
        out26[1] = -Math.copySign((float) Math.pow(Math.abs(nx), 0.50), nx) * 15.5f * wt;
        System.arraycopy(IDENTITY_WARP_24, 0, out26, 2, 24);
        return 1;
    }

    private static Field findFieldInHierarchy(Class<?> cls, String name) {
        Class<?> cur = cls;
        while (cur != null && cur != Object.class) {
            try {
                Field f = cur.getDeclaredField(name);
                f.setAccessible(true);
                return f;
            } catch (NoSuchFieldException e) {
                cur = cur.getSuperclass();
            }
        }
        return null;
    }

    private static void invokeSetMatrix4x4(Object props, float[] m16) {
        try {
            mSetMatrix4x4.invoke(props, (Object) m16);
        } catch (Throwable t) {
            sMatrix4x4Supported = false;
            XposedBridge.log(TAG + ": setMatrix4x4 disabled: " + t.getMessage());
        }
    }

    private static SurfaceControl.Transaction getNativeTx(Object stObj) throws Throwable {
        if (stObj == null) return null;
        if (fTxMTransaction == null) {
            Class<?> stCls = stObj.getClass();
            try {
                fTxMTransaction = stCls.getDeclaredField("mTransaction");
            } catch (NoSuchFieldException ignored) {
                for (Field f : stCls.getDeclaredFields()) {
                    if (SurfaceControl.Transaction.class.isAssignableFrom(f.getType())) {
                        fTxMTransaction = f;
                        break;
                    }
                }
            }
            if (fTxMTransaction != null) fTxMTransaction.setAccessible(true);
        }
        if (fTxMTransaction == null) return null;
        Object tx = fTxMTransaction.get(stObj);
        return (tx instanceof SurfaceControl.Transaction) ? (SurfaceControl.Transaction) tx : null;
    }

    private static SurfaceControl.Transaction getNativeTxFromProps(Object props) throws Throwable {
        if (props == null) return null;
        if (fPropsOuter == null) {
            Class<?> pCls = props.getClass();
            try {
                fPropsOuter = pCls.getDeclaredField("this$0");
            } catch (NoSuchFieldException ignored) {
                for (Field f : pCls.getDeclaredFields()) {
                    if (f.getType().getName().endsWith("SurfaceTransaction")) {
                        fPropsOuter = f;
                        break;
                    }
                }
            }
            if (fPropsOuter != null) fPropsOuter.setAccessible(true);
        }
        if (fPropsOuter == null) return null;
        return getNativeTx(fPropsOuter.get(props));
    }

    private static void invokeSetCornerRadiusFromProps(
            Object props, SurfaceControl sc, float radius) {
        try {
            SurfaceControl.Transaction scTx = getNativeTxFromProps(props);
            if (scTx != null) {
                scTx.setCornerRadius(sc, radius);
            }
        } catch (Throwable ignored) {}
    }

    private static void invokeSetWarpEffectFromProps(
            Object props, SurfaceControl sc, boolean enable, float[] warp24) {
        if (!sWarpSupported || mSetWarpEffect == null) return;
        try {
            SurfaceControl.Transaction scTx = getNativeTxFromProps(props);
            if (scTx != null) {
                mSetWarpEffect.invoke(scTx, sc, enable, warp24);
            }
        } catch (Throwable t) {
            sWarpSupported = false;
            XposedBridge.log(TAG + ": setWarpEffect(props) disabled: " + t.getMessage());
        }
    }

    private static void invokeSetWarpEffectFromTx(
            Object stObj, SurfaceControl sc, boolean enable, float[] warp24) {
        if (!sWarpSupported || mSetWarpEffect == null) return;
        try {
            SurfaceControl.Transaction scTx = getNativeTx(stObj);
            if (scTx != null) {
                mSetWarpEffect.invoke(scTx, sc, enable, warp24);
            }
        } catch (Throwable t) {
            sWarpSupported = false;
            XposedBridge.log(TAG + ": setWarpEffect(tx) disabled: " + t.getMessage());
        }
    }

    private static void buildLocalRowMajorTilt4x4(
            float[] m, float px, float py, float rotXDeg, float rotYDeg, float invD) {
        double radX = Math.toRadians(rotXDeg);
        double radY = Math.toRadians(rotYDeg);
        float cosX = (float) Math.cos(radX);
        float sinX = (float) Math.sin(radX);
        float cosY = (float) Math.cos(radY);
        float sinY = (float) Math.sin(radY);

        float r00 = cosY;
        float r01 = 0f;
        float r02 = sinY;

        float r10 = sinX * sinY;
        float r11 = cosX;
        float r12 = -sinX * cosY;

        float r20 = -cosX * sinY;
        float r21 = sinX;
        float r22 = cosX * cosY;

        float m00 = r00 + px * invD * r20;
        float m01 = r01 + px * invD * r21;
        float m02 = r02 + px * invD * r22;
        m[0] = m00;
        m[1] = m01;
        m[2] = m02;
        m[3] = px - px * m00 - py * m01;

        float m10 = r10 + py * invD * r20;
        float m11 = r11 + py * invD * r21;
        float m12 = r12 + py * invD * r22;
        m[4] = m10;
        m[5] = m11;
        m[6] = m12;
        m[7] = py - px * m10 - py * m11;

        m[8]  = r20;
        m[9]  = r21;
        m[10] = r22;
        m[11] = -px * r20 - py * r21;

        float m30 = invD * r20;
        float m31 = invD * r21;
        float m32 = invD * r22;
        m[12] = m30;
        m[13] = m31;
        m[14] = m32;
        m[15] = 1.0f - px * m30 - py * m31;
    }

    private static void checkMatrix4x4SupportOnce(ClassLoader cl) {
        if (sMatrix4x4Checked) return;
        sMatrix4x4Checked = true;
        try {
            Class<?> refCls = cl.loadClass("com.android.quickstep.util.TransactionSetMatrix4x4Refactor");
            Field fAvail = refCls.getDeclaredField("sSetMatrix4x4MethodAvailable");
            fAvail.setAccessible(true);
            sMatrix4x4Supported = fAvail.getBoolean(null);
        } catch (Throwable ignored) {
            try {
                Class<?> wCls = cl.loadClass("com.oplus.wrapper.view.SurfaceControl$Transaction");
                wCls.getMethod("setTransformationMatrix4x4",
                        SurfaceControl.Transaction.class,
                        SurfaceControl.class,
                        float[].class);
                sMatrix4x4Supported = true;
            } catch (Throwable ignored2) {
                sMatrix4x4Supported = false;
            }
        }
        try {
            Method tm = SurfaceControl.Transaction.class.getDeclaredMethod(
                    "setTransformationMatrix4x4", SurfaceControl.class, float[].class);
            tm.setAccessible(true);
            mTxSetMatrix4x4 = tm;
        } catch (Throwable ignored) {}
    }

    private static void checkWarpSupportOnce(ClassLoader cl) {
        if (sWarpChecked) return;
        sWarpChecked = true;
        try {
            Method m = SurfaceControl.Transaction.class.getDeclaredMethod(
                    "setWarpEffect", SurfaceControl.class, boolean.class, float[].class);
            m.setAccessible(true);
            mSetWarpEffect = m;
            sWarpSupported = true;
        } catch (Throwable t) {
            sWarpSupported = false;
        }
    }

    private static volatile boolean sRuntimeDiagLogged = false;

    private static void initRuntimeOnce() {
        long nowMs = SystemClock.uptimeMillis();
        if (sLastMetricsCheckMs != 0L && (nowMs - sLastMetricsCheckMs) < 1000L && FoldMath.isLoaded()) {
            return;
        }
        try {
            Class<?> at = Class.forName("android.app.ActivityThread");
            Object app = at.getMethod("currentApplication").invoke(null);
            if (!(app instanceof Context)) return;
            Context appCtx = (Context) app;

            if (sLastMetricsCheckMs == 0L || (nowMs - sLastMetricsCheckMs) >= 1000L) {
                sLastMetricsCheckMs = nowMs;
                DisplayMetrics dm = new DisplayMetrics();
                boolean gotReal = false;
                try {
                    Object wmObj = appCtx.getClass().getMethod("getSystemService", String.class)
                            .invoke(appCtx, "window");
                    if (wmObj != null) {
                        Object disp = wmObj.getClass().getMethod("getDefaultDisplay").invoke(wmObj);
                        if (disp != null) {
                            disp.getClass().getMethod("getRealMetrics", DisplayMetrics.class).invoke(disp, dm);
                            gotReal = (dm.widthPixels > 0 && dm.heightPixels > 0);
                        }
                    }
                } catch (Throwable ignored) {}
                if (gotReal) {
                    sScreenW = dm.widthPixels;
                    sScreenH = dm.heightPixels;
                    sDensity = dm.density;
                } else {
                    Resources res = appCtx.getResources();
                    DisplayMetrics rdm = (res != null) ? res.getDisplayMetrics() : null;
                    if (rdm != null && rdm.widthPixels > 0 && rdm.heightPixels > 0) {
                        sScreenW = rdm.widthPixels;
                        sScreenH = rdm.heightPixels;
                        sDensity = rdm.density;
                    }
                }
            }

            if (!FoldMath.isLoaded()) {
                Object pm = appCtx.getPackageManager();
                if (pm != null) {
                    Object ai = pm.getClass().getMethod("getApplicationInfo", String.class, int.class)
                            .invoke(pm, FoldConfig.PKG_NAME, 0);
                    if (ai != null) {
                        String dir = (String) ai.getClass().getField("nativeLibraryDir").get(ai);
                        FoldMath.ensureLoadedFromPath(dir);
                    }
                }
            }

            FoldConfig.initInHookedApp(appCtx, getMainHandler(), XposedBridge.class.getClassLoader());

            if (!sRuntimeDiagLogged) {
                sRuntimeDiagLogged = true;
                if (!FoldMath.isLoaded()) {
                    XposedBridge.log(TAG + ": [WARN] Native library libfoldmotion_rs.so failed to load (screen="
                            + Math.round(sScreenW) + "x" + Math.round(sScreenH) + "@" + sDensity + ")");
                } else {
                    XposedBridge.log(TAG + ": Runtime ready screen="
                            + Math.round(sScreenW) + "x" + Math.round(sScreenH)
                            + "@" + sDensity + " rust=true");
                }
            }
        } catch (Throwable t) {
            XposedBridge.log(TAG + ": [WARN] initRuntimeOnce err: " + t.getMessage());
        }
    }

    // -------------------------------------------------------------------------
    // HyperOS-style Instant Cold Launch (via ColorOS 16 native PreStart engine)
    // -------------------------------------------------------------------------

    private static long computeColdPreStartHoldMs() {
        float rate = Math.max(0.25f, FoldConfig.sAnimRate);
        long scaled = Math.round(1400.0 / rate);
        return Math.min(3500L, Math.max(2400L, scaled));
    }

    private static void cancelColdThumbFade() {
        Runnable r = sColdFadeStartRun;
        sColdFadeStartRun = null;
        if (r != null) {
            try {
                Handler h = (sOplusMainHandler instanceof Handler) ? (Handler) sOplusMainHandler : getMainHandler();
                if (h != null) {
                    Handler.class.getMethod("removeCallbacks", Runnable.class).invoke(h, r);
                }
            } catch (Throwable ignored) {}
        }
        ValueAnimator va = sColdFadeAnim;
        if (va != null) {
            sColdFadeAnim = null;
            try {
                va.cancel();
            } catch (Throwable ignored) {}
        }
    }

    private static void releaseColdThumbSurfaceNow() {
        cancelColdThumbFade();
        if (!sColdPreStartActive && !sColdPreStartPrepared) return;
        sColdPreStartActive = false;
        sColdPreStartPrepared = false;
        sColdThumbAttachedSc = null;
        sColdShowDirectParent = null;
        if (mForceReleaseThumb != null) {
            try {
                mForceReleaseThumb.invoke(null);
            } catch (Throwable ignored) {}
        }
    }

    private static void hookInstantColdLaunch(ClassLoader cl) {
        try {
            Class<?> thumbCls = cl.loadClass("com.android.launcher3.anim.ThumbSurfaceControlUtils");
            mGetThumbSc = thumbCls.getMethod("getSAppThumbSurfaceControl");
            try {
                mShowThumbSurface = thumbCls.getMethod("showThumbSurface");
            } catch (Throwable ignored) {
                mShowThumbSurface = null;
            }
            mForceReleaseThumb = thumbCls.getMethod("forceReleaseThumbSurfaceIfNeeded");
            mIsPreStartFromDown = thumbCls.getMethod("isPreStartFromDown");
            fForceReleaseRunnable = findFieldInHierarchy(thumbCls, "forceReleaseThumbSurfaceRunnable");
            // Fix OPPO race condition: if ACTION_UP already ran executePreStartRunnable() (setting
            // isPreStartFromDown=false) while addPreStartRunnable's main-thread lambda was in queue,
            // execute the runnable immediately instead of orphaning it in preStartRunnableList!
            try {
                XposedBridge.hookAllMethods(thumbCls, "addPreStartRunnable$lambda$9", new XC_MethodHook() {
                    @Override
                    protected void beforeHookedMethod(MethodHookParam param) {
                        if (!sColdPreStartPrepared || mIsPreStartFromDown == null) return;
                        if (param.args == null || param.args.length < 1 || !(param.args[0] instanceof Runnable)) {
                            return;
                        }
                        try {
                            if (Boolean.FALSE.equals(mIsPreStartFromDown.invoke(null))) {
                                ((Runnable) param.args[0]).run();
                                param.setResult(null);
                            }
                        } catch (Throwable ignored) {}
                    }
                });
            } catch (Throwable ignored) {}
            try {
                Class<?> execCls = cl.loadClass("com.oplus.basecommon.thread.Executors");
                Field fMainExec = execCls.getDeclaredField("MAIN_EXECUTOR");
                fMainExec.setAccessible(true);
                Object mainExec = fMainExec.get(null);
                if (mainExec != null) {
                    Object h = mainExec.getClass().getMethod("getHandler").invoke(mainExec);
                    if (h instanceof Handler) {
                        sOplusMainHandler = (Handler) h;
                    }
                }
            } catch (Throwable ignored) {}

            Class<?> helperV2Cls = cl.loadClass("com.android.launcher3.anim.OplusLauncherAppTransitionHelperV2");
            try {
                mHelperGetLauncher = helperV2Cls.getMethod("getMLauncher");
            } catch (Throwable ignored) {}

            Class<?> cbCls = cl.loadClass(
                    "com.android.launcher3.anim.OplusLauncherAppTransitionHelperV2$CustomIOplusPreStartCallback");
            fCallbackHelperRef = findFieldInHierarchy(cbCls, "oplusBaseAppTransitionHelperRef");
            fCallbackPkg = findFieldInHierarchy(cbCls, "packageName");

            // Cache RectTransformHelper + SurfaceProperties reparent/mirror methods
            try {
                Class<?> rthCls = cl.loadClass("com.android.quickstep.util.animation.RectTransformHelper");
                Class<?> tpCls = cl.loadClass("com.android.quickstep.util.animation.RectTransformHelper$TransformParams");
                Class<?> spCls = cl.loadClass("com.android.quickstep.util.SurfaceTransaction$SurfaceProperties");
                Class<?> ratCls = cl.loadClass("com.android.systemui.shared.system.RemoteAnimationTargetCompat");
                fRthAnimType = findFieldInHierarchy(rthCls, "mAnimType");
                fRthClipRect = findFieldInHierarchy(rthCls, "mClipRect");
                mRthUpdateCrop = rthCls.getMethod("updateWindowCropRect", tpCls, RectF.class);
                mTpGetScale = tpCls.getMethod("getScale");
                mTpGetX = tpCls.getMethod("getX");
                mTpGetY = tpCls.getMethod("getY");
                mTpGetAlpha = tpCls.getMethod("getAlpha");
                mTpGetRadius = tpCls.getMethod("getRadius");
                mTpGetRadiusWeight = tpCls.getMethod("getWindowRadiusWeight");
                mTpGetCornerVer = tpCls.getMethod("getWindowCornerVersion");
                mPropsSetMatrix = spCls.getMethod("setMatrix", Matrix.class);
                mPropsSetCrop = spCls.getMethod("setWindowCrop", Rect.class);
                mPropsSetCorner3 = spCls.getMethod("setCornerRadius", float.class, float.class, int.class);
                try { mPropsReparent = spCls.getMethod("reparent", SurfaceControl.class); } catch (Throwable ignored) {}
                try { mPropsSetLayer = spCls.getMethod("setLayer", int.class); } catch (Throwable ignored) {}
                try { mPropsSetShow = spCls.getMethod("setShow"); } catch (Throwable ignored) {}
                fRatMode = findFieldInHierarchy(ratCls, "mode");
                fRatLeash = findFieldInHierarchy(ratCls, "leash");
                fRatTaskLeash = findFieldInHierarchy(ratCls, "taskLeash");
                sRthMirrorOk = (fRthClipRect != null && mRthUpdateCrop != null
                        && mPropsSetMatrix != null && mPropsSetCrop != null && mPropsSetCorner3 != null);

                // Reparent LauncherThumbSurface into the opening app's taskLeash/leash at z=-1
                // inside the EXACT same SurfaceTransaction! That detaches it from Launcher's
                // closing fade-out (alpha->0) and makes it inherit 100% of FoldMotion 3D warp,
                // corners, crop, and scale directly from the opening app leash until the app draws!
                XposedBridge.hookAllMethods(rthCls, "applySurfaceParams", new XC_MethodHook() {
                    @Override
                    protected void beforeHookedMethod(MethodHookParam param) {
                        if (!sColdPreStartActive || !sRthMirrorOk || mGetThumbSc == null || mForSurface == null) {
                            return;
                        }
                        if (param.args == null || param.args.length < 6) return;
                        Object tp = param.args[0];
                        Object stObj = param.args[3];
                        Object rectObj = param.args[5];
                        if (tp == null || stObj == null || !(rectObj instanceof RectF)) return;
                        try {
                            if (fRthAnimType != null) {
                                Object at = fRthAnimType.get(param.thisObject);
                                if (at != null && !at.toString().contains("OPEN")) return;
                            }
                            Object scObj = mGetThumbSc.invoke(null);
                            if (!(scObj instanceof SurfaceControl)) return;
                            SurfaceControl thumbSc = (SurfaceControl) scObj;
                            if (!thumbSc.isValid()) return;

                            // Already attached to the opening app's animated leash: inherits all FoldMotion transforms!
                            if (sColdThumbAttachedSc == thumbSc) return;

                            if (param.args[1] instanceof Object[] && mPropsReparent != null && mPropsSetLayer != null) {
                                Object[] arr = (Object[]) param.args[1];
                                SurfaceControl animLeash = findOpeningAppParentSc(arr, false);
                                SurfaceControl taskLeash = findOpeningAppParentSc(arr, true);
                                if (taskLeash != null && taskLeash != animLeash) {
                                    sColdShowDirectParent = taskLeash;
                                }
                                if (animLeash != null && attachColdThumbToParent(stObj, thumbSc, animLeash)) {
                                    sColdThumbAttachedSc = thumbSc;
                                    return;
                                }
                            }

                            // Fallback: lockstep mirror if opening parent leash is unavailable
                            mRthUpdateCrop.invoke(param.thisObject, tp, (RectF) rectObj);
                            Object clipObj = fRthClipRect.get(param.thisObject);
                            if (!(clipObj instanceof Rect)) return;
                            Rect clip = (Rect) clipObj;

                            float scale = ((Float) mTpGetScale.invoke(tp)).floatValue();
                            float x = ((Float) mTpGetX.invoke(tp)).floatValue();
                            float y = ((Float) mTpGetY.invoke(tp)).floatValue();
                            float alpha = ((Float) mTpGetAlpha.invoke(tp)).floatValue();
                            if (alpha <= 0f) return;

                            Matrix mat = TL_THUMB_MAT.get();
                            float[] mv = TL_M9.get();
                            mv[0] = scale; mv[1] = 0f; mv[2] = x - clip.left * scale;
                            mv[3] = 0f; mv[4] = scale; mv[5] = y;
                            mv[6] = 0f; mv[7] = 0f; mv[8] = 1f;
                            mat.setValues(mv);

                            Object props = mForSurface.invoke(stObj, thumbSc);
                            if (props == null) return;
                            mPropsSetMatrix.invoke(props, mat);
                            mPropsSetCrop.invoke(props, clip);
                            if (mPropsSetAlpha != null) {
                                mPropsSetAlpha.invoke(props, Float.valueOf(alpha));
                            }
                            float rad = ((Float) mTpGetRadius.invoke(tp)).floatValue();
                            float rw = ((Float) mTpGetRadiusWeight.invoke(tp)).floatValue();
                            int cv = ((Integer) mTpGetCornerVer.invoke(tp)).intValue();
                            mPropsSetCorner3.invoke(props, Float.valueOf(rad), Float.valueOf(rw), Integer.valueOf(cv));
                        } catch (Throwable ignored) {}
                    }
                });
            } catch (Throwable t) {
                XposedBridge.log(TAG + ": [WARN] RTH mirror hook failed: " + t.getMessage());
            }

            // 1) Capture tapped intent, icon drawable (already in RAM on UI thread!), launcher context,
            //    and STRONG refs to MultiAnimatorSet + Runnable so ART GC cannot collect WeakReferences!
            XposedBridge.hookAllMethods(helperV2Cls, "startIconSurfaceAnim", new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    sColdPreStartPrepared = false;
                    sPreStartShownForTap = false;
                    sColdThumbAttachedSc = null;
                    sColdShowDirectParent = null;
                    sPreStartIconRef = null;
                    if (param.args == null || param.args.length < 4) return;
                    Object intentObj = param.args[0];
                    sPreStartAnimSetStrong = param.args[1];
                    sPreStartRunnerStrong = param.args[3];
                    sPreStartIntent = intentObj;
                    sPreStartPkg = extractPackageFromIntent(intentObj);
                    sPreStartCaptureMs = SystemClock.uptimeMillis();
                    Context ctx = null;
                    if (param.args[2] instanceof View) {
                        View v = (View) param.args[2];
                        ctx = v.getContext();
                        Drawable icon = extractIconFromView(v);
                        if (icon != null) {
                            sPreStartIconRef = new WeakReference<Drawable>(icon);
                        }
                    }
                    if (ctx == null && mHelperGetLauncher != null && param.thisObject != null) {
                        try {
                            Object l = mHelperGetLauncher.invoke(param.thisObject);
                            if (l instanceof Context) ctx = (Context) l;
                        } catch (Throwable ignored) {}
                    }
                    if (ctx != null) {
                        sLauncherCtxRef = new WeakReference<Context>(ctx);
                    }
                }
            });

            // 1b) Warm software PackageManager icon cache asynchronously without touching
            //     LauncherThumbSurface prematurely (avoids races with system_server warm captures).
            XposedBridge.hookAllMethods(thumbCls, "createThumbSurface", new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    if (!FoldConfig.sEnabled || !FoldConfig.sInstantLaunch) return;
                    final String pkg = sPreStartPkg;
                    if (pkg == null || pkg.isEmpty() || "com.android.launcher".equals(pkg)) return;
                    if (sIconDrawableCache.containsKey(pkg)) return;
                    final Context ctx = (sLauncherCtxRef != null) ? sLauncherCtxRef.get() : null;
                    if (ctx == null) return;
                    final Object intentObj = sPreStartIntent;
                    getSplashExecutor().execute(new Runnable() {
                        @Override
                        public void run() {
                            resolvePackageManagerIcon(ctx, intentObj, pkg);
                        }
                    });
                }
            });

            // 2) Guard mid-air PreStart -> real app handoff so FoldMotion never snaps flat
            //    Re-arm delayed auto-release so splash card holds cleanly at fullscreen until app draws!
            XposedBridge.hookAllMethods(helperV2Cls, "updateAppLaunchWindowAnim", new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    sPreStartHandoffUntilNs = System.nanoTime() + 450_000_000L;
                    if (sColdPreStartActive) {
                        scheduleColdThumbAutoRelease();
                    }
                }
            });
            XposedBridge.hookAllMethods(helperV2Cls, "showAppWindowDirectly", new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    if (sColdPreStartActive) {
                        if (param.args != null && param.args.length >= 1 && param.args[0] instanceof Object[]) {
                            sColdShowDirectParent = findOpeningAppParentSc((Object[]) param.args[0], true);
                        }
                        scheduleColdThumbAutoRelease();
                    }
                }
            });

            // 3) Intercept preStartResult(false) on cold launches: paint software splash synchronously
            //    on the single owner path (preStartResult) and flip result -> true!
            XposedBridge.hookAllMethods(cbCls, "preStartResult", new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    if (!FoldConfig.sEnabled || !FoldConfig.sInstantLaunch) return;
                    if (sColdPreStartActive && (SystemClock.uptimeMillis() - sColdPreStartShowMs) < 600L) {
                        // StartIconLaunchAnimator already promoted our cold splash; ignore late callback
                        // so Runnable$1 cannot run forceReleaseThumbSurfaceIfNeeded().
                        param.setResult(null);
                        return;
                    }
                    if (param.args == null || param.args.length < 1) return;
                    if (!Boolean.FALSE.equals(param.args[0])) return;
                    if (mGetThumbSc == null) return;

                    initRuntimeOnce();
                    SurfaceControl thumbSc;
                    try {
                        Object obj = mGetThumbSc.invoke(null);
                        if (!(obj instanceof SurfaceControl)) return;
                        thumbSc = (SurfaceControl) obj;
                        if (!thumbSc.isValid()) return;
                    } catch (Throwable ignored) {
                        return;
                    }

                    String pkg = null;
                    try {
                        if (fCallbackPkg != null) {
                            Object p = fCallbackPkg.get(param.thisObject);
                            if (p instanceof String) pkg = (String) p;
                        }
                    } catch (Throwable ignored) {}
                    if (pkg == null || pkg.isEmpty() || "com.android.launcher".equals(pkg)) return;

                    Context ctx = (sLauncherCtxRef != null) ? sLauncherCtxRef.get() : null;
                    if (ctx == null && fCallbackHelperRef != null && mHelperGetLauncher != null) {
                        try {
                            Object ref = fCallbackHelperRef.get(param.thisObject);
                            if (ref instanceof WeakReference) {
                                Object helper = ((WeakReference<?>) ref).get();
                                if (helper != null) {
                                    Object l = mHelperGetLauncher.invoke(helper);
                                    if (l instanceof Context) ctx = (Context) l;
                                }
                            }
                        } catch (Throwable ignored) {}
                    }
                    boolean drawn = false;
                    if (ctx != null) {
                        Object intentObj = null;
                        Drawable viewIcon = null;
                        if (pkg.equals(sPreStartPkg)
                                && (SystemClock.uptimeMillis() - sPreStartCaptureMs) < 1000L) {
                            intentObj = sPreStartIntent;
                            viewIcon = (sPreStartIconRef != null) ? sPreStartIconRef.get() : null;
                        }
                        drawn = ensureColdSplashPrepared(thumbSc, ctx, intentObj, pkg, viewIcon);
                    }

                    if (drawn) {
                        param.args[0] = Boolean.TRUE;
                    }
                }
            });

            // 4) Promote prepared -> active only when PreStart animation actually starts showing
            XposedBridge.hookAllMethods(thumbCls, "showThumbSurface", new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    if (Boolean.TRUE.equals(param.getResult())) {
                        sPreStartShownForTap = true;
                        if (sColdPreStartPrepared) {
                            promoteColdThumbActive();
                        }
                    }
                }
            });

            // 5) Keep LauncherThumbSurface alive across BOTH mid-flight swap (needApply==false)
            //    and showAppWindowDirectly/onAnimationEnd (needApply==true) during active cold hold
            //    window so bufferless cold apps (e.g. Phone) never flash the homescreen before drawing!
            XposedBridge.hookAllMethods(thumbCls, "removeThumbSurfaceIfNeeded", new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    if (!sColdPreStartActive) return;
                    long elapsed = SystemClock.uptimeMillis() - sColdPreStartShowMs;
                    long holdMs = computeColdPreStartHoldMs();
                    if (elapsed >= 0L && elapsed < holdMs) {
                        if (param.args != null && param.args.length >= 3 && Boolean.TRUE.equals(param.args[2])) {
                            snapColdThumbFullscreen(param.args[1]);
                            scheduleColdThumbAutoRelease();
                        }
                        param.setResult(null);
                    }
                }

                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    if (sColdPreStartActive) {
                        long elapsed = SystemClock.uptimeMillis() - sColdPreStartShowMs;
                        if (elapsed >= 0L && elapsed < computeColdPreStartHoldMs()) {
                            return;
                        }
                    }
                    sColdPreStartActive = false;
                    sColdPreStartPrepared = false;
                    sColdThumbAttachedSc = null;
                    sColdShowDirectParent = null;
                    sPreStartAnimSetStrong = null;
                    sPreStartRunnerStrong = null;
                }
            });

            XposedBridge.hookAllMethods(thumbCls, "forceReleaseThumbSurfaceIfNeeded", new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    cancelColdThumbFade();
                    sColdPreStartActive = false;
                    sColdPreStartPrepared = false;
                    sColdThumbAttachedSc = null;
                    sColdShowDirectParent = null;
                    sPreStartAnimSetStrong = null;
                    sPreStartRunnerStrong = null;
                }
            });

            // 6) Extend delayed thumb release timeout during slow cold launch / slow-mo playback
            XposedBridge.hookAllMethods(thumbCls, "forceReleaseThumbSurfaceDelayed", new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    if (sColdPreStartActive) {
                        scheduleColdThumbAutoRelease();
                    }
                }
            });

            // 7) Keep ColorOS's <1200ms fullscreen splash hold synced across onAnimationEnd
            //    even after startIconLaunchAnimator resets lastPreStartAppTimeMillis to 0!
            try {
                Class<?> tsCls = cl.loadClass("com.android.systemui.shared.system.AnimSeqTimeStamp");
                XposedBridge.hookAllMethods(tsCls, "getTimeGapToLastPreStartAppTime", new XC_MethodHook() {
                    @Override
                    protected void afterHookedMethod(MethodHookParam param) {
                        if (!sColdPreStartActive) return;
                        long elapsed = SystemClock.uptimeMillis() - sColdPreStartShowMs;
                        long holdMs = computeColdPreStartHoldMs();
                        if (elapsed >= 0L && elapsed < holdMs) {
                            param.setResult(Long.valueOf(1000L));
                        }
                    }
                });
            } catch (Throwable ignored) {}

            // 7b) Stage 3 landing handoff: when the opening spring reaches 100% (onAnimationEnd),
            //     transition-leash is about to be destroyed by system_server. Move thumbSc from
            //     animated leash -> persistent taskLeash (z=Integer.MAX_VALUE, fullscreen) so cold
            //     apps that have not drawn their first frame yet still never flash the homescreen,
            //     then crossfade alpha 1->0 smoothly into the real app window!
            try {
                Class<?> endCls = cl.loadClass("com.android.launcher3.anim.OplusLauncherAppTransitionHelper$startAppLaunchWindowAnim$9");
                XposedBridge.hookAllMethods(endCls, "onAnimationEnd", new XC_MethodHook() {
                    @Override
                    protected void beforeHookedMethod(MethodHookParam param) {
                        if (!sColdPreStartActive) return;
                        handoffColdThumbToTaskLeashNow();
                        scheduleColdThumbAutoRelease();
                    }
                });
            } catch (Throwable ignored) {}

            // 8) Allow Instant Cold Launch even when previous app's close animation is still running
            //    in parallel, and guard onResume against tearing down a freshly-started cold launch!
            try {
                XC_MethodHook allowParallelPreStart = new XC_MethodHook() {
                    @Override
                    protected void afterHookedMethod(MethodHookParam param) {
                        if (Boolean.TRUE.equals(TL_IN_BQL_PRESTART.get())
                                && FoldConfig.sEnabled && FoldConfig.sInstantLaunch) {
                            param.setResult(Boolean.FALSE);
                        }
                    }
                };
                try {
                    Class<?> rvaCls = cl.loadClass("com.oplus.quickstep.utils.RecentsViewAnimUtil");
                    XposedBridge.hookAllMethods(rvaCls, "isRecentsAnimationRunning", allowParallelPreStart);
                } catch (Throwable ignored) {}
                try {
                    Class<?> qtmBaseCls = cl.loadClass("com.android.launcher3.QuickstepTransitionManager");
                    XposedBridge.hookAllMethods(qtmBaseCls, "isAppTransitionAnimRunning", allowParallelPreStart);
                } catch (Throwable ignored) {}
                try {
                    Class<?> lbaCls = cl.loadClass("com.android.quickstep.LauncherBackAnimationController");
                    XposedBridge.hookAllMethods(lbaCls, "isAnimaRunning", allowParallelPreStart);
                } catch (Throwable ignored) {}

                Class<?> bqlCls = cl.loadClass("com.android.launcher3.BaseQuickstepLauncher");
                XposedBridge.hookAllMethods(bqlCls, "preStartActivity", new XC_MethodHook() {
                    @Override
                    protected void beforeHookedMethod(MethodHookParam param) {
                        TL_IN_BQL_PRESTART.set(Boolean.TRUE);
                    }
                    @Override
                    protected void afterHookedMethod(MethodHookParam param) {
                        TL_IN_BQL_PRESTART.set(Boolean.FALSE);
                    }
                });
                XposedBridge.hookAllMethods(bqlCls, "onResume", new XC_MethodHook() {
                    @Override
                    protected void beforeHookedMethod(MethodHookParam param) {
                        long sinceStartMs = SystemClock.uptimeMillis() - Math.max(sPreStartCaptureMs, sColdPreStartShowMs);
                        if ((sColdPreStartActive || sColdPreStartPrepared) && sinceStartMs > 500L) {
                            releaseColdThumbSurfaceNow();
                        }
                    }
                });
            } catch (Throwable ignored) {}
            try {
                Class<?> qtmCls = cl.loadClass("com.android.launcher3.OplusQuickstepTransitionManagerImpl");
                XposedBridge.hookAllMethods(qtmCls, "startIconLaunchAnimator", new XC_MethodHook() {
                    @Override
                    protected void beforeHookedMethod(MethodHookParam param) {
                        if (FoldConfig.sEnabled && FoldConfig.sInstantLaunch
                                && !sPreStartShownForTap && !sColdPreStartActive
                                && mGetThumbSc != null && mShowThumbSurface != null
                                && sPreStartPkg != null && !sPreStartPkg.isEmpty()
                                && !"com.android.launcher".equals(sPreStartPkg)
                                && (SystemClock.uptimeMillis() - sPreStartCaptureMs) < 1000L) {
                            initRuntimeOnce();
                            try {
                                Object scObj = mGetThumbSc.invoke(null);
                                if (scObj instanceof SurfaceControl && ((SurfaceControl) scObj).isValid()) {
                                    SurfaceControl thumbSc = (SurfaceControl) scObj;
                                    Context ctx = (sLauncherCtxRef != null) ? sLauncherCtxRef.get() : null;
                                    Drawable viewIcon = (sPreStartIconRef != null) ? sPreStartIconRef.get() : null;
                                    if (ctx != null && ensureColdSplashPrepared(
                                            thumbSc, ctx, sPreStartIntent, sPreStartPkg, viewIcon)) {
                                        mShowThumbSurface.invoke(null);
                                    }
                                }
                            } catch (Throwable ignored) {}
                        }
                    }
                });
                XposedBridge.hookAllMethods(qtmCls, "startAppCloseAnimator", new XC_MethodHook() {
                    @Override
                    protected void beforeHookedMethod(MethodHookParam param) {
                        long sinceStartMs = SystemClock.uptimeMillis() - Math.max(sPreStartCaptureMs, sColdPreStartShowMs);
                        if ((sColdPreStartActive || sColdPreStartPrepared) && sinceStartMs <= 350L) {
                            return;
                        }
                        releaseColdThumbSurfaceNow();
                    }
                });
            } catch (Throwable ignored) {}

            XposedBridge.log(TAG + ": Instant Cold Launch hooked (mirror=" + sRthMirrorOk + ", reparent=" + (mPropsReparent != null) + ")");
        } catch (Throwable t) {
            XposedBridge.log(TAG + ": [WARN] Instant Cold Launch hook failed: " + t.getMessage());
        }
    }

    private static void startColdThumbFadeOut(final SurfaceControl thumbSc) {
        if (thumbSc == null || !thumbSc.isValid()) return;
        Handler h = (sOplusMainHandler instanceof Handler) ? (Handler) sOplusMainHandler : getMainHandler();
        if (h == null) return;
        cancelColdThumbFade();
        float rate = Math.max(0.45f, Math.min(1.5f, FoldConfig.sAnimRate));
        long delayMs = Math.min(160L, Math.max(70L, Math.round(75.0 / rate)));
        final long durMs = Math.min(340L, Math.max(150L, Math.round(170.0 / rate)));
        final Runnable startFade = new Runnable() {
            @Override
            public void run() {
                if (sColdFadeStartRun != this || !sColdPreStartActive || !thumbSc.isValid()) return;
                sColdFadeStartRun = null;
                final ValueAnimator va = ValueAnimator.ofFloat(1f, 0f);
                va.setDuration(durMs);
                va.addUpdateListener(new ValueAnimator.AnimatorUpdateListener() {
                    @Override
                    public void onAnimationUpdate(ValueAnimator anim) {
                        if (!sColdPreStartActive || sColdFadeAnim != va || !thumbSc.isValid()) {
                            anim.cancel();
                            return;
                        }
                        float a = ((Float) anim.getAnimatedValue()).floatValue();
                        SurfaceControl.Transaction tx = new SurfaceControl.Transaction();
                        try {
                            tx.setAlpha(thumbSc, a);
                            tx.apply();
                        } catch (Throwable ignored) {
                        } finally {
                            tx.close();
                        }
                    }
                });
                va.addListener(new android.animation.AnimatorListenerAdapter() {
                    @Override
                    public void onAnimationEnd(android.animation.Animator animation) {
                        if (sColdFadeAnim == va) {
                            sColdFadeAnim = null;
                            releaseColdThumbSurfaceNow();
                        }
                    }
                });
                sColdFadeAnim = va;
                va.start();
            }
        };
        sColdFadeStartRun = startFade;
        h.postDelayed(startFade, delayMs);
    }

    private static void handoffColdThumbToTaskLeashNow() {
        SurfaceControl taskLeash = sColdShowDirectParent;
        if (taskLeash == null || !taskLeash.isValid() || mGetThumbSc == null) return;
        try {
            Object scObj = mGetThumbSc.invoke(null);
            if (!(scObj instanceof SurfaceControl)) return;
            SurfaceControl thumbSc = (SurfaceControl) scObj;
            if (!thumbSc.isValid()) return;
            SurfaceControl.Transaction tx = new SurfaceControl.Transaction();
            try {
                tx.reparent(thumbSc, taskLeash);
                try {
                    SurfaceControl.Transaction.class
                            .getMethod("setLayer", SurfaceControl.class, int.class)
                            .invoke(tx, thumbSc, Integer.valueOf(Integer.MAX_VALUE));
                } catch (Throwable ignored) {}
                tx.setMatrix(thumbSc, 1f, 0f, 0f, 1f);
                tx.setPosition(thumbSc, 0f, 0f);
                tx.setWindowCrop(thumbSc, Math.max(1, Math.round(sScreenW)), Math.max(1, Math.round(sScreenH)));
                tx.setCornerRadius(thumbSc, 0f);
                tx.setAlpha(thumbSc, 1f);
                tx.show(thumbSc);
                tx.apply();
            } finally {
                tx.close();
            }
            startColdThumbFadeOut(thumbSc);
        } catch (Throwable ignored) {}
    }

    private static SurfaceControl findOpeningAppParentSc(Object[] targets, boolean preferTaskLeash) {
        if (targets == null || fRatMode == null || fRatLeash == null) return null;
        SurfaceControl fallback = null;
        for (int i = 0; i < targets.length; i++) {
            Object t = targets[i];
            if (t == null) continue;
            try {
                if (fRatMode.getInt(t) != 0) continue; // MODE_OPENING = 0
                SurfaceControl leash = null;
                SurfaceControl taskLeash = null;
                Object l = fRatLeash.get(t);
                if (l instanceof SurfaceControl && ((SurfaceControl) l).isValid()) {
                    leash = (SurfaceControl) l;
                }
                if (fRatTaskLeash != null) {
                    Object tl = fRatTaskLeash.get(t);
                    if (tl instanceof SurfaceControl && ((SurfaceControl) tl).isValid()) {
                        taskLeash = (SurfaceControl) tl;
                    }
                }
                if (preferTaskLeash) {
                    if (taskLeash != null) return taskLeash;
                    if (leash != null) fallback = leash;
                } else {
                    if (leash != null) return leash;
                    if (taskLeash != null) fallback = taskLeash;
                }
            } catch (Throwable ignored) {}
        }
        return fallback;
    }

    private static boolean attachColdThumbToParent(Object surfaceTxObj, SurfaceControl thumbSc, SurfaceControl parentSc) {
        if (surfaceTxObj == null || thumbSc == null || parentSc == null
                || mForSurface == null || mPropsReparent == null || mPropsSetLayer == null) {
            return false;
        }
        try {
            Object props = mForSurface.invoke(surfaceTxObj, thumbSc);
            if (props == null) return false;
            mPropsReparent.invoke(props, parentSc);
            mPropsSetLayer.invoke(props, Integer.valueOf(Integer.MAX_VALUE));
            Matrix mat = TL_THUMB_MAT.get();
            float[] mv = TL_M9.get();
            mv[0] = 1f; mv[1] = 0f; mv[2] = 0f;
            mv[3] = 0f; mv[4] = 1f; mv[5] = 0f;
            mv[6] = 0f; mv[7] = 0f; mv[8] = 1f;
            mat.setValues(mv);
            mPropsSetMatrix.invoke(props, mat);
            mPropsSetCrop.invoke(props, new Rect(0, 0, Math.max(1, Math.round(sScreenW)), Math.max(1, Math.round(sScreenH))));
            if (mPropsSetAlpha != null) {
                mPropsSetAlpha.invoke(props, Float.valueOf(1f));
            }
            mPropsSetCorner3.invoke(props, Float.valueOf(0f), Float.valueOf(0f), Integer.valueOf(0));
            if (mPropsSetShow != null) {
                mPropsSetShow.invoke(props);
            }
            return true;
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static void snapColdThumbFullscreen(Object surfaceTxObj) {
        if (surfaceTxObj == null || !sRthMirrorOk || mGetThumbSc == null || mForSurface == null) return;
        try {
            Object scObj = mGetThumbSc.invoke(null);
            if (!(scObj instanceof SurfaceControl)) return;
            SurfaceControl thumbSc = (SurfaceControl) scObj;
            if (!thumbSc.isValid()) return;
            SurfaceControl parentSc = sColdShowDirectParent;
            if (parentSc != null && parentSc.isValid()) {
                if (attachColdThumbToParent(surfaceTxObj, thumbSc, parentSc)) {
                    sColdThumbAttachedSc = thumbSc;
                    return;
                }
            }
            Object props = mForSurface.invoke(surfaceTxObj, thumbSc);
            if (props == null) return;
            Matrix mat = TL_THUMB_MAT.get();
            float[] mv = TL_M9.get();
            mv[0] = 1f; mv[1] = 0f; mv[2] = 0f;
            mv[3] = 0f; mv[4] = 1f; mv[5] = 0f;
            mv[6] = 0f; mv[7] = 0f; mv[8] = 1f;
            mat.setValues(mv);
            mPropsSetMatrix.invoke(props, mat);
            mPropsSetCrop.invoke(props, new Rect(0, 0, Math.max(1, Math.round(sScreenW)), Math.max(1, Math.round(sScreenH))));
            if (mPropsSetAlpha != null) {
                mPropsSetAlpha.invoke(props, Float.valueOf(1f));
            }
            mPropsSetCorner3.invoke(props, Float.valueOf(0f), Float.valueOf(0f), Integer.valueOf(0));
        } catch (Throwable ignored) {}
    }

    private static void scheduleColdThumbAutoRelease() {
        if (fForceReleaseRunnable == null || sOplusMainHandler == null) return;
        try {
            Object rObj = fForceReleaseRunnable.get(null);
            if (rObj instanceof Runnable) {
                Runnable r = (Runnable) rObj;
                long holdMs = computeColdPreStartHoldMs();
                try {
                    Handler.class.getMethod("removeCallbacks", Runnable.class)
                            .invoke(sOplusMainHandler, r);
                } catch (Throwable ignored) {}
                sOplusMainHandler.postDelayed(r, holdMs);
            }
        } catch (Throwable ignored) {}
    }

    private static java.util.concurrent.ExecutorService getSplashExecutor() {
        java.util.concurrent.ExecutorService ex = sSplashExecutor;
        if (ex == null) {
            synchronized (sPaintLock) {
                ex = sSplashExecutor;
                if (ex == null) {
                    ex = java.util.concurrent.Executors.newSingleThreadExecutor();
                    sSplashExecutor = ex;
                }
            }
        }
        return ex;
    }

    private static Drawable extractIconFromView(View v) {
        if (v == null) return null;
        try {
            // Fast path: BubbleTextView / TextView compound top drawable (already loaded in RAM!)
            Method mComp = v.getClass().getMethod("getCompoundDrawables");
            Object res = mComp.invoke(v);
            if (res instanceof Drawable[]) {
                Drawable[] arr = (Drawable[]) res;
                if (arr.length > 1 && arr[1] != null) return cloneDrawableSafe(arr[1]);
                for (int i = 0; i < arr.length; i++) {
                    if (arr[i] != null) return cloneDrawableSafe(arr[i]);
                }
            }
        } catch (Throwable ignored) {}
        try {
            // Alternate BubbleTextView getter: getIcon()
            Method mIcon = v.getClass().getMethod("getIcon");
            Object res = mIcon.invoke(v);
            if (res instanceof Drawable) return cloneDrawableSafe((Drawable) res);
        } catch (Throwable ignored) {}
        return null;
    }

    private static Drawable cloneDrawableSafe(Drawable d) {
        if (d == null) return null;
        try {
            Object cs = d.getClass().getMethod("getConstantState").invoke(d);
            if (cs != null) {
                Object nd = cs.getClass().getMethod("newDrawable").invoke(cs);
                if (nd instanceof Drawable) return (Drawable) nd;
            }
        } catch (Throwable ignored) {}
        return d;
    }

    private static String extractPackageFromIntent(Object intentObj) {
        if (intentObj == null) return null;
        try {
            Object comp = intentObj.getClass().getMethod("getComponent").invoke(intentObj);
            if (comp instanceof ComponentName) {
                String p = ((ComponentName) comp).getPackageName();
                if (p != null && !p.isEmpty()) return p;
            }
            Object p = intentObj.getClass().getMethod("getPackage").invoke(intentObj);
            if (p instanceof String && !((String) p).isEmpty()) return (String) p;
        } catch (Throwable ignored) {}
        return null;
    }

    private static void initSurfaceApisOnce() {
        if (sSurfaceApiInit) return;
        sSurfaceApiInit = true;
        try {
            Class<?> surfCls = Class.forName("android.view.Surface");
            ctorSurfaceFromSc = surfCls.getConstructor(SurfaceControl.class);
            mSurfaceLockCanvas = surfCls.getMethod("lockCanvas", Rect.class);
            mSurfaceUnlockAndPost = surfCls.getMethod("unlockCanvasAndPost", Canvas.class);
            mSurfaceRelease = surfCls.getMethod("release");
            mCanvasGetWidth = Canvas.class.getMethod("getWidth");
            mCanvasGetHeight = Canvas.class.getMethod("getHeight");
            sSurfaceApiOk = true;
        } catch (Throwable t) {
            sSurfaceApiOk = false;
            XposedBridge.log(TAG + ": [WARN] Surface canvas API unavailable: " + t.getMessage());
        }
    }

    private static Drawable resolvePackageManagerIcon(Context ctx, Object intentObj, String pkg) {
        if (ctx == null || pkg == null) return null;
        try {
            PackageManager pm = ctx.getPackageManager();
            if (pm == null) return null;
            ComponentName comp = null;
            if (intentObj != null) {
                try {
                    Object c = intentObj.getClass().getMethod("getComponent").invoke(intentObj);
                    if (c instanceof ComponentName) comp = (ComponentName) c;
                } catch (Throwable ignored) {}
            }
            Drawable icon = null;
            if (comp != null) {
                try { icon = pm.getActivityIcon(comp); } catch (Throwable ignored) {}
            }
            if (icon == null) {
                try { icon = pm.getApplicationIcon(pkg); } catch (Throwable ignored) {}
            }
            if (icon != null) {
                if (sIconDrawableCache.size() > 80) sIconDrawableCache.clear();
                sIconDrawableCache.put(pkg, icon);
            }
            return icon;
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static void drawIconCentered(Drawable icon, Canvas canvas, int w, int h) {
        Rect prevBounds = icon.copyBounds();
        int iconSize = Math.round(Math.min(w, h) * 0.25f);
        int left = (w - iconSize) / 2;
        int top = (h - iconSize) / 2;
        try {
            icon.setBounds(left, top, left + iconSize, top + iconSize);
            icon.draw(canvas);
        } finally {
            if (prevBounds != null && !prevBounds.isEmpty()) {
                icon.setBounds(prevBounds);
            }
        }
    }

    private static void promoteColdThumbActive() {
        cancelColdThumbFade();
        sColdPreStartActive = true;
        sColdPreStartShowMs = SystemClock.uptimeMillis();
        sColdPreStartPrepared = false;
        sColdThumbAttachedSc = null;
        sColdShowDirectParent = null;
        sPreStartShownForTap = true;
    }

    private static boolean ensureColdSplashPrepared(
            SurfaceControl thumbSc, Context ctx, Object intentObj, String pkg, Drawable viewIcon) {
        synchronized (sPaintLock) {
            if (sColdPreStartActive || sPreStartShownForTap) return false;
            if (sColdPreStartPrepared) return true;
            if (drawColdPreStartSplash(thumbSc, ctx, intentObj, pkg, viewIcon)) {
                sColdPreStartPrepared = true;
                return true;
            }
            return false;
        }
    }

    private static boolean drawColdPreStartSplash(
            SurfaceControl thumbSc, Context ctx, Object intentObj, String pkg, Drawable viewIcon) {
        initSurfaceApisOnce();
        if (!sSurfaceApiOk || thumbSc == null || !thumbSc.isValid()) return false;

        boolean isDark = false;
        try {
            Resources res = ctx.getResources();
            if (res != null && res.getConfiguration() != null) {
                isDark = (res.getConfiguration().uiMode & Configuration.UI_MODE_NIGHT_MASK)
                        == Configuration.UI_MODE_NIGHT_YES;
            }
        } catch (Throwable ignored) {}
        int bgColor = isDark ? 0xFF101012 : 0xFFFFFFFF;

        Drawable cached = (pkg != null) ? sIconDrawableCache.get(pkg) : null;
        Drawable icon = (viewIcon != null) ? viewIcon : cached;
        if (icon == null) {
            icon = resolvePackageManagerIcon(ctx, intentObj, pkg);
        }

        Object surface = null;
        Canvas canvas = null;
        try {
            surface = ctorSurfaceFromSc.newInstance(thumbSc);
            // Always use synchronous CPU lockCanvas: lockHardwareCanvas attaches an async
            // RenderThread CanvasContext that SIGABRTs if thumbSc is released mid-frame.
            canvas = (Canvas) mSurfaceLockCanvas.invoke(surface, new Object[]{null});
            if (canvas == null) return false;

            int w = Math.max(1, Math.round(sScreenW));
            int h = Math.max(1, Math.round(sScreenH));
            try {
                int cw = ((Integer) mCanvasGetWidth.invoke(canvas)).intValue();
                int ch = ((Integer) mCanvasGetHeight.invoke(canvas)).intValue();
                if (cw > 0 && ch > 0) {
                    w = cw;
                    h = ch;
                }
            } catch (Throwable ignored) {}

            canvas.drawColor(bgColor);
            if (icon != null) {
                try {
                    drawIconCentered(icon, canvas, w, h);
                } catch (Throwable swFallbackErr) {
                    // View icon may wrap a HARDWARE bitmap unsupported by software Canvas;
                    // clear background and fall back to PackageManager's software drawable.
                    canvas.drawColor(bgColor);
                    Drawable pmIcon = (cached != null && cached != icon)
                            ? cached
                            : resolvePackageManagerIcon(ctx, intentObj, pkg);
                    if (pmIcon != null) {
                        try {
                            drawIconCentered(pmIcon, canvas, w, h);
                        } catch (Throwable ignored2) {}
                    }
                }
            }
            mSurfaceUnlockAndPost.invoke(surface, canvas);
            canvas = null;
            return true;
        } catch (Throwable t) {
            XposedBridge.log(TAG + ": [WARN] Cold splash draw err=" + t + " cause=" + t.getCause());
            if (surface != null && canvas != null) {
                try { mSurfaceUnlockAndPost.invoke(surface, canvas); } catch (Throwable ignored) {}
            }
            return false;
        } finally {
            if (surface != null) {
                try { mSurfaceRelease.invoke(surface); } catch (Throwable ignored) {}
            }
        }
    }
}
