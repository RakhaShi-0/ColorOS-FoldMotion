package me.rk.foldmotion;

import android.animation.ValueAnimator;
import android.content.Context;
import android.content.res.Resources;
import android.graphics.Canvas;
import android.graphics.Matrix;
import android.graphics.Path;
import android.graphics.Rect;
import android.graphics.RectF;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.DisplayMetrics;
import android.view.SurfaceControl;
import android.view.View;

import java.lang.ref.WeakReference;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.WeakHashMap;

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
    private static volatile long sLastWidgetNs = 0L;
    private static volatile long sLastFivIconNs = 0L;
    private static volatile long sLastCreateHomeNs = 0L;
    private static volatile long sLastFlatHoldNs = 0L;
    private static volatile boolean sGestureTargetIsHome = true;
    private static volatile boolean sZoomWindowPending = false;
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
                    sLastWidgetNs = 0L;
                    sLastCreateHomeNs = 0L;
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

                    float iconCamDist = getScreenCamDist(sw, sh);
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
                        sLastWidgetNs = 0L;
                        sLastCreateHomeNs = 0L;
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
                        if (Math.abs(iw - ih) > Math.max(8, Math.min(iw, ih) / 10)
                                || (!isOpen && (nowNs - sLastFivIconNs) > 350_000_000L)) {
                            float uW = Math.max(0f, Math.min(1f, (p - 0.38f) / 0.24f));
                            weight *= uW * uW * (3f - 2f * uW);
                        }

                        boolean wantM16 = (sMatrix4x4Supported && props != null);
                        float iconScale = curRect.height() / Math.max(1f, (float) ih);
                        float invD = (-1.0f / getScreenCamDist(sw, sh)) * iconScale;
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

            XposedBridge.log(TAG + ": Hooked v1.0.2 SmoothCore + RustFrame"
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

    private static void markSuppressOnTargets(Object remoteAnimTargets) {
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
                        st.suppressThisTransition = true;
                    }
                }
            }
        } catch (Throwable ignored) {}
    }

    private static void hookRecentsAndZoomGuards(ClassLoader cl) {
        // 1) Suppress FoldMotion when tapping a card in Recent Apps
        XC_MethodHook recentsLaunchHook = new XC_MethodHook() {
            @Override
            protected void beforeHookedMethod(MethodHookParam param) {
                if (param.args == null) return;
                for (int i = 0; i < param.args.length; i++) {
                    if (param.args[i] != null && param.args[i].getClass().getName().endsWith("RemoteAnimationTargets")) {
                        markSuppressOnTargets(param.args[i]);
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
                    sLastCreateHomeNs = System.nanoTime();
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
        } catch (Throwable t) {
            XposedBridge.log(TAG + ": [WARN] OplusBaseSwipeUpHandler hook failed: " + t.getMessage());
        }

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
            // Suppress Recent Apps card launches (always start open at sx > 0.36f without TaskViewSimulator)
            if (!st.seenFirstFrame) {
                st.seenFirstFrame = true;
                if (!inTaskSim && delta >= 0f && sx > 0.36f && sx < 0.85f) {
                    st.suppressThisTransition = true;
                }
            }
            if (st.suppressThisTransition) {
                resetSurfaceProps(st, props, sc);
                st.curWeight = 0f;
                return;
            }

            if (inTaskSim && !st.inNavpillSession) {
                if (st.dir > 0f && st.curWeight > 0.06f) {
                    st.curWeight *= 0.62f;
                    if (st.curWeight <= 0.06f) {
                        st.inNavpillSession = true;
                        st.dir = -1f;
                        st.holdSettled = false;
                        st.holdAnchorSx = sx;
                        st.minSx = sx;
                        st.lastActiveDragNs = nowNs;
                    }
                } else {
                    st.inNavpillSession = true;
                    st.dir = -1f;
                    st.holdSettled = false;
                    st.holdAnchorSx = sx;
                    st.minSx = sx;
                    st.lastActiveDragNs = nowNs;
                }
            }

            float holdWeight = 1f;
            if (st.inNavpillSession) {
                st.dir = -1f;
                if (inTaskSim) {
                    if (!st.holdSettled) {
                        if (sx < st.minSx - 0.018f && sx > 0.44f) {
                            st.minSx = sx;
                            st.lastActiveDragNs = nowNs;
                        }
                        if (nowNs < sRecentsSettleUntilNs || sZoomWindowPending) {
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
                    if (!st.holdSettled && delta > 0.008f) {
                        st.inNavpillSession = false;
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
            if (inTaskSim && !st.inNavpillSession && st.dir > 0f) {
                targetWeight = 0f;
            }

            if (inTaskSim || st.inNavpillSession) {
                float smooth = inTaskSim ? 0.24f : 0.20f;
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

            FoldConfig.initInHookedApp(appCtx, getMainHandler());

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
}
