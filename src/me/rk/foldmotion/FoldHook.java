package me.rk.foldmotion;

import android.animation.ValueAnimator;
import android.content.ComponentName;
import android.content.Context;
import android.content.pm.PackageManager;
import android.content.res.Configuration;
import android.content.res.Resources;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Matrix;
import android.graphics.Paint;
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
import android.view.ViewGroup;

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

    private static final Float FLOAT_ZERO = Float.valueOf(0f);
    private static final Float FLOAT_ONE = Float.valueOf(1f);
    private static final Integer INT_ZERO = Integer.valueOf(0);
    private static final Boolean BOOL_TRUE = Boolean.TRUE;
    private static final Boolean BOOL_FALSE = Boolean.FALSE;

    private static float fastLog2(float x) {
        if (x <= 0f) return -126f;
        int vx = Float.floatToRawIntBits(x);
        float mx = Float.intBitsToFloat((vx & 0x007FFFFF) | 0x3F000000);
        float y = vx * 1.1920929e-7f;
        return y - 124.22552f - 1.4980303f * mx - 1.72588f / (0.3520887f + mx);
    }

    private static float fastPow2(float p) {
        float offset = (p < 0f) ? 1f : 0f;
        float clipp = (p < -126f) ? -126f : p;
        int w = (int) clipp;
        float z = clipp - w + offset;
        float v = (1 << 23) * (clipp + 121.274055f + 27.728024f / (4.8425255f - z) - 1.4901291f * z);
        return Float.intBitsToFloat((int) v);
    }

    private static float fastExp(float p) {
        return fastPow2(1.442695f * p);
    }

    private static float fastPow(float a, float b) {
        if (a <= 0f) return 0f;
        float r = fastPow2(b * fastLog2(a));
        return (a <= 1f && r > 1f) ? 1f : r;
    }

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
    private static volatile Field fScNativeObject = null;
    private static volatile Field fTxNativeObject = null;

    private static volatile float sScreenW = 1080f;
    private static volatile float sScreenH = 2408f;
    private static volatile float sDensity = 3.0f;
    private static volatile long sLastMetricsCheckMs = 0L;
    private static volatile int sLastConfigOrient = -1;

    private static float getScreenCamDist(float sw, float sh) {
        float minDim = Math.min(sw, sh);
        float maxDim = Math.max(sw, sh);
        // Preserve crisp portrait camera depth while widening proportionally on wide
        // landscape surfaces (e.g. 2408x1080) to avoid aggressive perspective foreshortening.
        float target = (sw > sh) ? Math.max(minDim * 1.02f, maxDim * 0.72f) : (minDim * 1.02f);
        return Math.max(320f, target);
    }

    // FloatingIconView reflection
    private static volatile Field fMClipIconView = null;
    private static volatile Field fMIsOpening = null;
    private static volatile Field fMOriginalIcon = null;

    // IconLayerUpdater reflection
    private static volatile Field fIconLayerW = null;
    private static volatile Field fIconLayerH = null;
    private static volatile Field fIconIsOpen = null;
    private static volatile Field fIconLayerCrop = null;
    private static volatile Field fIconLayerMatrix = null;
    private static volatile Method mTpGetWsScrollOffset = null;
    private static volatile Method mTpGetDrawerYOffset = null;

    // RemoteAnimationTargets & RectTransformHelper reflection
    private static volatile Field fTargetsApps = null;
    private static volatile Field fTargetsUnfiltered = null;
    private static volatile Field fTargetLeash = null;
    private static volatile Field fTargetTaskLeash2 = null;
    private static volatile Field fTargetRotChange = null;
    private static volatile Field fTargetLocalBounds = null;
    private static volatile Field fTargetScreenBounds = null;
    private static volatile Field fTargetSourceBounds = null;
    private static volatile Field fTargetTaskInfo = null;
    private static volatile Field fTargetWinCfg = null;
    private static volatile Field fTaskTopActInfo = null;
    private static volatile Field fTaskCfg = null;
    private static volatile Field fActScreenOrient = null;
    private static volatile Field fCfgOrient = null;
    private static volatile Field fCfgWinCfg = null;
    private static volatile Field fRthClipRectField = null;
    private static volatile Field fQtm9Targets = null;
    private static volatile Field fQtm9Crop = null;
    private static volatile Field fQtm9RotChange = null;
    private static volatile Method mWinCfgGetBounds = null;
    private static volatile Method mWinCfgGetRotation = null;
    private static volatile boolean sTargetFieldsProbed = false;
    private static volatile boolean sTaskFieldsProbed = false;
    private static volatile boolean sWinCfgMethodsProbed = false;
    private static volatile int sDisplayRot = 0;
    private static volatile Method mDispGetRotation = null;
    private static final SurfStateRing.Qtm9Ring sQtm9Ring = new SurfStateRing.Qtm9Ring();
    private static final ThreadLocal<Object[]> TL_CURRENT_RTH_TARGETS = new ThreadLocal<Object[]>();

    private static long extractScPtr(SurfaceControl sc) {
        if (sc == null || !sc.isValid()) return 0L;
        try {
            Field f = fScNativeObject;
            if (f == null) {
                f = findFieldInHierarchy(SurfaceControl.class, "mNativeObject");
                if (f == null) return 0L;
                fScNativeObject = f;
            }
            return f.getLong(sc);
        } catch (Throwable ignored) {
            return 0L;
        }
    }

    private static long extractTxPtr(Object txOrSt) {
        if (txOrSt == null) return 0L;
        try {
            SurfaceControl.Transaction tx = (txOrSt instanceof SurfaceControl.Transaction)
                    ? (SurfaceControl.Transaction) txOrSt
                    : getNativeTx(txOrSt);
            if (tx == null) return 0L;
            Field f = fTxNativeObject;
            if (f == null) {
                f = findFieldInHierarchy(SurfaceControl.Transaction.class, "mNativeObject");
                if (f == null) return 0L;
                fTxNativeObject = f;
            }
            return f.getLong(tx);
        } catch (Throwable ignored) {
            return 0L;
        }
    }

    private static long extractTxPtrFromProps(Object props) {
        if (props == null) return 0L;
        try {
            SurfaceControl.Transaction tx = getNativeTxFromProps(props);
            if (tx == null) return 0L;
            Field f = fTxNativeObject;
            if (f == null) {
                f = findFieldInHierarchy(SurfaceControl.Transaction.class, "mNativeObject");
                if (f == null) return 0L;
                fTxNativeObject = f;
            }
            return f.getLong(tx);
        } catch (Throwable ignored) {
            return 0L;
        }
    }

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
    private static volatile Field fMOutline = null;
    private static volatile boolean sOutlineFieldProbed = false;
    private static final ThreadLocal<float[]> TL_IN_FIT4 = new ThreadLocal<float[]>() {
        @Override protected float[] initialValue() { return new float[4]; }
    };
    private static final ThreadLocal<Boolean> TL_IN_COVER_SCALE = new ThreadLocal<Boolean>() {
        @Override protected Boolean initialValue() { return Boolean.FALSE; }
    };

    /** Compute inscribed axis-aligned bounds of a 24-float warp mesh: {inW, inH, centerNormX, centerNormY}. */
    private static void computeWarpInscribed(float[] w, float[] out4) {
        float leftMid = (w[0] + 3f * w[22] + 3f * w[20] + w[6]) * 0.125f;
        float rightMid = (w[2] + 3f * w[12] + 3f * w[14] + w[4]) * 0.125f;
        float topMid = (w[1] + 3f * w[9] + 3f * w[11] + w[3]) * 0.125f;
        float botMid = (w[7] + 3f * w[19] + 3f * w[17] + w[5]) * 0.125f;
        float inL = Math.max(Math.max(w[0], w[6]), leftMid);
        float inR = Math.min(Math.min(w[2], w[4]), rightMid);
        float inT = Math.min(Math.min(w[1], w[3]), topMid);
        float inB = Math.max(Math.max(w[7], w[5]), botMid);
        out4[0] = Math.max(0.28f, Math.min(1f, (inR - inL) * 0.5f));
        out4[1] = Math.max(0.28f, Math.min(1f, (inT - inB) * 0.5f));
        out4[2] = (inL + inR) * 0.5f;
        out4[3] = (inT + inB) * 0.5f;
    }

    private static volatile long sWinLastCropNs = 0L;
    private static volatile long sWinFadeStartNs = 0L;
    private static volatile long sWinVisibleStartNs = 0L;
    private static volatile float sLastOpenSx = 0f;
    private static volatile long sLastOpenSxNs = 0L;
    private static volatile float sOpenTailSx = 0f;
    private static volatile long sOpenTailNs = 0L;
    private static volatile boolean sOpenTailIsOpen = false;
    private static volatile boolean sIconClosingDown = false;
    private static final float CLOSE_CORNER_FALLBACK_RATIO = 0.250f;
    private static final Runnable sForceFinishCloseRunnable = new Runnable() {
        @Override
        public void run() {
            sCloseTailSkipPosted = false;
            forceFinishActiveCloseNow();
        }
    };
    private static volatile float sIconCloseCornerR = -1f;
    private static volatile long sIconCloseCornerNs = 0L;
    private static volatile SurfaceControl sWinFadeSc = null;
    private static volatile float sWinLastAlpha = 0f;
    private static volatile long sWinAlphaSetNs = 0L;
    private static volatile long sWinOpaqueNs = 0L;
    private static volatile float sWinCloseAlpha = 1f;
    private static volatile long sWinCloseAlphaNs = 0L;
    private static volatile float sLastIconNormSpan = 0f;
    private static volatile long sLastIconSpanNs = 0L;
    private static volatile float sIconStartSpan = 0.14f;
    private static volatile boolean sIconIsWidgetSession = false;
    private static volatile boolean sIconGrowingOpen = false;
    private static volatile boolean sLastWinIsOpen = false;
    private static volatile long sLastWinDirNs = 0L;

    private static void noteOpenWinFrame(SurfaceControl sc, int cropW, int cropH, float sx, long nowNs) {
        if ((cropW > 4 && cropH > 4) || sx > 0.58f) {
            boolean freshSession = (sWinFadeStartNs <= 0L)
                    || (nowNs - sWinLastCropNs) > 180_000_000L
                    || (nowNs - sWinFadeStartNs) > 1_200_000_000L;
            sWinLastCropNs = nowNs;
            sWinFadeSc = sc;
            if (freshSession) {
                sWinFadeStartNs = nowNs;
                sWinVisibleStartNs = 0L;
                sWinLastAlpha = 0f;
                sWinAlphaSetNs = 0L;
                sWinOpaqueNs = 0L;
                sWinCloseAlpha = 1f;
                sWinCloseAlphaNs = 0L;
            }
        }
    }

    private static void noteOpenWinAlpha(float outA, long nowNs) {
        sWinLastAlpha = outA;
        sWinAlphaSetNs = nowNs;
        if (outA >= 0.90f && sWinOpaqueNs == 0L) {
            sWinOpaqueNs = nowNs;
        }
    }

    private static void clearOpenWinFadeIfMatch(SurfaceControl sc) {
        if (sc != null && sc == sWinFadeSc) {
            sWinFadeSc = null;
            sWinFadeStartNs = 0L;
            sWinVisibleStartNs = 0L;
            sWinLastCropNs = 0L;
            sWinLastAlpha = 0f;
            sWinAlphaSetNs = 0L;
            sWinOpaqueNs = 0L;
        }
    }

    /** Compute envelope weight for resizing WIN over the home icon layer while the icon is visible behind it. */
    private static float computeIconCoverWeight(boolean isOpen, float p, long nowNs) {
        if (isOpen) {
            if (sWinFadeStartNs <= 0L || (nowNs - sWinLastCropNs) > 180_000_000L) {
                return (p < 0.85f) ? 1f : 0f;
            }
            if (sWinOpaqueNs <= 0L) {
                // Keep cover concentric while WIN is still fading in at slow anim_rate
                return 1f;
            }
            float opaqueMs = (nowNs - sWinOpaqueNs) / 1_000_000f;
            if (opaqueMs <= 15f) return 1f;
            if (opaqueMs >= 120f) return 0f;
            float t = (opaqueMs - 15f) / 105f;
            return 1f - t * t * (3f - 2f * t);
        }
        if (p <= 0.24f) return 1f;
        if (p >= 0.44f) return 0f;
        float t = (0.44f - p) / 0.20f;
        return t * t * (3f - 2f * t);
    }

    /** Compute concentric WIN scale margin so warped/tilted WIN encloses warped ILU cleanly without oversized halo. */
    private static float computeWinCoverScale(
            float inW, float inH, boolean wantM16, float[] m16, float extW, float extH, float coverW) {
        if (coverW <= 0.002f) return 1f;
        float tiltMag = wantM16
                ? Math.min(1f, Math.max(Math.abs(m16[12] * extW), Math.abs(m16[13] * extH)) * 1.5f)
                : 0f;
        if (inW > 0.996f && inH > 0.996f && tiltMag < 0.02f) return 1f;
        float pinchMag = Math.max(0f, 1f - Math.min(inW, inH));
        float target = 1.035f + Math.min(0.065f, pinchMag * 0.09f + tiltMag * 0.04f);
        return 1f + (target - 1f) * coverW;
    }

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
    private static volatile float sLastIconCornerWeight = 0.90f;
    private static volatile int sLastIconCornerVersion = 1;
    private static volatile long sLastIconCornerNs = 0L;
    private static volatile float sCurIconSpanForCorner = 1f;
    private static volatile long sLastIconCaptureNs = 0L;
    private static volatile float sSysIconCornerRatio = 0f;
    private static volatile float sSysIconCornerWeight = 0.95f;
    private static volatile boolean sSpringClockEverScaled = false;
    private static volatile long sSysIconConfigMs = 0L;
    private static final ThreadLocal<Boolean> TL_IN_CORNER_HOOK = new ThreadLocal<Boolean>() {
        @Override protected Boolean initialValue() { return Boolean.FALSE; }
    };

    private static final ThreadLocal<float[]> TL_CORNER_3ARG = new ThreadLocal<float[]>() {
        @Override protected float[] initialValue() { return new float[4]; }
    };
    private static volatile Method mSecureGetString = null;

    private static float extractJsonFloat(String json, String key, float defVal) {
        if (json == null) return defVal;
        int idx = json.indexOf("\"" + key + "\"");
        if (idx < 0) return defVal;
        int colon = json.indexOf(':', idx + key.length() + 2);
        if (colon < 0) return defVal;
        int len = json.length();
        int s = colon + 1;
        while (s < len && (json.charAt(s) == ' ' || json.charAt(s) == '\t')) s++;
        int e = s;
        while (e < len) {
            char c = json.charAt(e);
            if ((c >= '0' && c <= '9') || c == '.' || c == '-' || c == '+') e++;
            else break;
        }
        if (e <= s) return defVal;
        try {
            return Float.parseFloat(json.substring(s, e));
        } catch (Throwable ignored) {
            return defVal;
        }
    }

    private static volatile boolean sSysIconConfigInFlight = false;

    private static void refreshSystemIconConfig(final Context ctx) {
        long nowMs = SystemClock.uptimeMillis();
        if (sSysIconConfigMs > 0L && (nowMs - sSysIconConfigMs) < 30000L) return;
        final boolean firstLoad = (sSysIconConfigMs == 0L);
        sSysIconConfigMs = nowMs;
        if (!firstLoad) {
            if (sSysIconConfigInFlight) return;
            sSysIconConfigInFlight = true;
            try {
                getSplashExecutor().execute(new Runnable() {
                    @Override
                    public void run() {
                        try {
                            refreshSystemIconConfigSync(ctx);
                        } finally {
                            sSysIconConfigInFlight = false;
                        }
                    }
                });
                return;
            } catch (Throwable ignored) {
                sSysIconConfigInFlight = false;
            }
        }
        refreshSystemIconConfigSync(ctx);
    }

    private static void refreshSystemIconConfigSync(Context ctx) {
        try {
            if (ctx == null && sLauncherCtxRef != null) ctx = sLauncherCtxRef.get();
            if (ctx == null) ctx = sCachedAppCtx;
            if (ctx == null) {
                Object app = Class.forName("android.app.ActivityThread")
                        .getMethod("currentApplication").invoke(null);
                if (app instanceof Context) {
                    ctx = (Context) app;
                    sCachedAppCtx = ctx;
                }
            }
            if (ctx == null) return;
            if (sCachedAppCtx == null) sCachedAppCtx = ctx;
            android.content.ContentResolver cr = ctx.getContentResolver();
            if (cr == null) return;
            if (mSecureGetString == null) {
                mSecureGetString = android.provider.Settings.Secure.class.getMethod(
                        "getString", android.content.ContentResolver.class, String.class);
            }
            Object cfgObj = mSecureGetString.invoke(null, cr, "com.oplus.icons.icon_config");
            if (cfgObj instanceof String && !((String) cfgObj).isEmpty()) {
                String cfg = (String) cfgObj;
                float sc = extractJsonFloat(cfg, "smooth_corner", -1f);
                float sw = extractJsonFloat(cfg, "smooth_weight", 0.95f);
                if (sc >= 0f) {
                    float layoutSize = android.provider.Settings.System.getFloat(cr, "layout_icon_size", -1f);
                    if (layoutSize >= 40f) {
                        sSysIconCornerRatio = Math.max(0.0f, Math.min(0.50f, sc / layoutSize));
                    }
                }
                if (sw >= 0f && sw <= 1.2f) {
                    sSysIconCornerWeight = sw;
                }
            }
        } catch (Throwable ignored) {}
    }

    private static volatile float sLastCloseRx = 0f;
    private static volatile float sLastCloseRy = 0f;
    private static volatile long sLastCloseNs = 0L;

    // HyperOS-style Instant Cold Launch state (native ColorOS PreStart pipeline)
    private static volatile Object sPreStartIntent = null;
    private static volatile String sPreStartPkg = null;
    private static volatile boolean sPreStartIsWidget = false;
    private static volatile long sPreStartCaptureMs = 0L;
    private static volatile WeakReference<Context> sLauncherCtxRef = null;
    private static volatile WeakReference<Drawable> sPreStartIconRef = null;
    // Strong refs prevent ART GC from collecting OplusLauncherAppTransitionHelperV2's WeakReferences
    private static volatile Object sPreStartAnimSetStrong = null;
    private static volatile Object sPreStartRunnerStrong = null;
    private static final Object sPaintLock = new Object();
    private static volatile java.util.concurrent.ExecutorService sSplashExecutor = null;
    private static volatile boolean sColdPreStartPrepared = false;
    private static volatile boolean sWarmPreStartPrepared = false;
    private static final java.util.concurrent.atomic.AtomicLong sPreStartTapGen =
            new java.util.concurrent.atomic.AtomicLong(0L);
    private static volatile long sScreenSizePacked = LaunchLatencyBooster.packScreenSize(1080, 2408);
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
    private static volatile Method mHandlerRemoveCallbacks = null;
    private static volatile Method mHelperGetLauncher = null;
    private static volatile Field fCallbackHelperRef = null;
    private static volatile Field fCallbackPkg = null;
    private static volatile Constructor<?> ctorSurfaceFromSc = null;
    private static volatile Method mSurfaceLockCanvas = null;
    private static volatile Method mSurfaceUnlockAndPost = null;
    private static volatile Method mSurfaceRelease = null;
    private static volatile Method mCanvasGetWidth = null;
    private static volatile Method mCanvasGetHeight = null;
    private static volatile Method mCanvasDrawBitmap = null;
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
    private static final ConcurrentHashMap<String, Bitmap> sSplashIconBmpCache =
            new ConcurrentHashMap<String, Bitmap>();
    private static volatile Class<?> cAppWidgetHostView = null;
    private static volatile Method mViewGetParent = null;
    private static volatile Method mViewGetTag = null;
    private static volatile boolean sWidgetCheckInit = false;
    private static volatile Field fItemSpanX = null;
    private static volatile Field fItemSpanY = null;
    private static volatile boolean sItemSpanChecked = false;
    private static volatile float sActiveWidgetCloseEndSx = 0.14f;
    private static volatile long sWidgetCloseSetNs = 0L;
    private static volatile float sActiveWidgetOpenEndSx = 0.14f;
    private static volatile long sWidgetOpenSetNs = 0L;

    private static boolean isActiveWidgetSession(boolean isOpen, long nowNs) {
        if (isOpen) {
            return (sActiveWidgetOpenEndSx > 0.18f && (nowNs - sWidgetOpenSetNs) < 2_500_000_000L)
                    || (sPreStartIsWidget && (nowNs - sWidgetOpenSetNs) < 2_500_000_000L);
        }
        return sActiveWidgetCloseEndSx > 0.18f && (nowNs - sWidgetCloseSetNs) < 2_500_000_000L;
    }

    private static void clearActiveWidgetSession() {
        sPreStartIsWidget = false;
        sActiveWidgetOpenEndSx = 0.14f;
        sWidgetOpenSetNs = 0L;
        sActiveWidgetCloseEndSx = 0.14f;
        sWidgetCloseSetNs = 0L;
    }
    private static volatile Method mGetRemoteTargetHandles = null;
    private static volatile Method mHandleGetTransformParams = null;
    private static volatile Method mTransformGetTargetSet = null;

    private static final WeakHashMap<View, float[]> sIconOut26 = new WeakHashMap<View, float[]>();

    private static final ThreadLocal<Integer> TL_IN_CLOSE_TRANS = new ThreadLocal<Integer>() {
        @Override protected Integer initialValue() { return Integer.valueOf(0); }
    };
    private static final WeakHashMap<ValueAnimator, Boolean> sActiveCloseValAnims =
            new WeakHashMap<ValueAnimator, Boolean>();
    private static volatile long sCloseSessionStartNs = 0L;
    private static volatile long sLastOpenStartNs = 0L;
    private static volatile boolean sClosePhysicallyLanded = false;
    private static volatile long sCloseObscuredStartNs = 0L;
    private static volatile boolean sCloseTailSkipPosted = false;
    private static volatile WeakReference<Object> sActiveCloseSpringAnim = null;
    private static volatile WeakReference<Object> sActiveCloseMultiSet = null;
    private static volatile WeakReference<Object> sActiveCloseIlu = null;
    private static volatile WeakReference<Object> sLastCloseIlu = null;
    private static volatile long sDrawerOpenUntilNs = 0L;
    private static volatile Method mCrsaSkipToEnd = null;
    private static volatile Method mCrsaIsAppCloseType = null;
    private static volatile Method mCrsaIsReverseToOpen = null;
    private static volatile Method mCrsaIsRunning = null;
    private static volatile Method mCrsaIsEnded = null;
    private static volatile Method mCrsaHasCanceled = null;
    private static volatile Method mCrsaGetEndRect = null;
    private static volatile Method mMultiSetIsClose = null;
    private static volatile Method mMultiSetIsOpen = null;
    private static volatile Method mMultiSetGetAnimType = null;
    private static volatile Method mMultiSetIsRunning = null;
    private static volatile Method mMultiSetGetAnimId = null;
    private static volatile Method mMultiSetEnd = null;
    private static volatile Method mMultiSetGetRectFSpring = null;
    private static volatile Method mIluGetIconHolder = null;
    private static volatile Method mIconHolderFastFinish = null;
    private static volatile Method mIconHolderGetFloatingSurface = null;

    private static void beginCloseSession(Object springAnim) {
        sCloseSessionStartNs = System.nanoTime();
        sClosePhysicallyLanded = false;
        sCloseObscuredStartNs = 0L;
        sCloseTailSkipPosted = false;
        sDrawerOpenUntilNs = 0L;
        sOpenTailIsOpen = false;
        sOpenTailSx = 0f;
        sOpenTailNs = 0L;
        if (springAnim != null) {
            sActiveCloseSpringAnim = new WeakReference<Object>(springAnim);
        }
    }

    private static void markOpenLaunchStarted() {
        sLastOpenStartNs = System.nanoTime();
        sDrawerOpenUntilNs = 0L;
        sLastCloseIlu = null;
        clearCloseSession();
    }

    private static void clearCloseSession() {
        sCloseSessionStartNs = 0L;
        sClosePhysicallyLanded = false;
        sCloseObscuredStartNs = 0L;
        sCloseTailSkipPosted = false;
        sActiveCloseSpringAnim = null;
        sActiveCloseMultiSet = null;
        sActiveCloseIlu = null;
        synchronized (sActiveCloseValAnims) {
            sActiveCloseValAnims.clear();
        }
    }

    private static float computeCloseObscuredFade(long nowNs) {
        long obsNs = sCloseObscuredStartNs;
        if (obsNs == 0L || sLastOpenStartNs >= sCloseSessionStartNs) {
            return 1.0f;
        }
        float ms = (nowNs - obsNs) * 1e-6f;
        if (ms <= 0f) return 1.0f;
        float t = Math.max(0f, Math.min(1f, ms / 110f));
        return 1f - t * t * (3f - 2f * t);
    }

    private static void handleCloseObscuredOrFinish() {
        long nowNs = System.nanoTime();
        if (sCloseSessionStartNs == 0L || (nowNs - sCloseSessionStartNs) > 4_000_000_000L) {
            return;
        }
        if (sLastOpenStartNs >= sCloseSessionStartNs) {
            return;
        }
        if (sClosePhysicallyLanded) {
            finishActiveCloseTailNow();
        } else if (sCloseObscuredStartNs == 0L) {
            sCloseObscuredStartNs = nowNs;
        }
    }

    private static void handleCloseWorkspaceDragStart() {
        long nowNs = System.nanoTime();
        if (sCloseSessionStartNs == 0L || (nowNs - sCloseSessionStartNs) > 4_000_000_000L) {
            return;
        }
        if (sLastOpenStartNs >= sCloseSessionStartNs) {
            return;
        }
        if (sClosePhysicallyLanded) {
            finishActiveCloseTailNow();
        }
    }

    private static void noteCloseIluUpdate(Object ilu, float p, RectF curRect) {
        long nowNs = System.nanoTime();
        // If a Parallel Open launch started after or right alongside this Close, never finish it early.
        if (sLastOpenStartNs > 0L && (sLastOpenStartNs >= sCloseSessionStartNs || (nowNs - sLastOpenStartNs) < 800_000_000L)) {
            return;
        }
        if (ilu != null) {
            WeakReference<Object> prevIluRef = sActiveCloseIlu;
            if (prevIluRef == null || prevIluRef.get() != ilu) {
                sActiveCloseIlu = new WeakReference<Object>(ilu);
            }
        }
        if (sCloseSessionStartNs == 0L) {
            sCloseSessionStartNs = nowNs;
        }
        float errPx = (p <= 0.012f) ? 1.5f : 50f;
        WeakReference<Object> saRef = sActiveCloseSpringAnim;
        Object sa = (saRef != null) ? saRef.get() : null;
        if (sa != null && curRect != null) {
            try {
                if (mCrsaGetEndRect == null) mCrsaGetEndRect = findNoArgMethod(sa.getClass(), "getEndRect");
                Object erObj = (mCrsaGetEndRect != null) ? mCrsaGetEndRect.invoke(sa) : null;
                if (erObj instanceof RectF) {
                    RectF endR = (RectF) erObj;
                    float dx = Math.abs(curRect.centerX() - endR.centerX());
                    float dy = Math.abs(curRect.centerY() - endR.centerY());
                    float dw = Math.abs(curRect.width() - endR.width());
                    errPx = Math.max(dx, Math.max(dy, dw));
                }
            } catch (Throwable ignored) {}
        }
        if (errPx <= 2.0f) {
            sClosePhysicallyLanded = true;
        }
        if (errPx <= 0.6f && FoldConfig.sAnimRate < 0.75f
                && !sCloseTailSkipPosted && !sSwipeGestureActive) {
            sCloseTailSkipPosted = true;
            Handler h = getMainHandler();
            if (h != null) {
                h.post(new Runnable() {
                    @Override
                    public void run() {
                        sCloseTailSkipPosted = false;
                        finishActiveCloseTailNow();
                    }
                });
            }
        }
    }

    private static void finishActiveCloseTailNow() {
        finishActiveCloseInternal(true);
    }

    private static void forceFinishActiveCloseNow() {
        finishActiveCloseInternal(false);
    }

    private static void finishActiveCloseInternal(boolean requireLanded) {
        long nowNs = System.nanoTime();
        if (requireLanded) {
            if (sCloseSessionStartNs == 0L || (nowNs - sCloseSessionStartNs) > 12_000_000_000L) {
                return;
            }
            if (sLastOpenStartNs >= sCloseSessionStartNs || !sClosePhysicallyLanded) {
                return;
            }
        } else if (sCloseSessionStartNs > 0L && sLastOpenStartNs >= sCloseSessionStartNs) {
            return;
        }
        WeakReference<Object> saRef = sActiveCloseSpringAnim;
        Object sa = (saRef != null) ? saRef.get() : null;
        WeakReference<Object> msRef = sActiveCloseMultiSet;
        Object ms = (msRef != null) ? msRef.get() : null;
        WeakReference<Object> iluRef = sActiveCloseIlu;
        Object ilu = (iluRef != null) ? iluRef.get() : null;
        if (ilu == null && !requireLanded) {
            WeakReference<Object> lastRef = sLastCloseIlu;
            ilu = (lastRef != null) ? lastRef.get() : null;
        }
        sLastCloseIlu = null;

        clearCloseSession();

        if (sa != null) {
            try {
                if (mCrsaIsRunning == null) mCrsaIsRunning = findNoArgMethod(sa.getClass(), "isRunning");
                if (mCrsaIsEnded == null) mCrsaIsEnded = findNoArgMethod(sa.getClass(), "isEnded");
                if (mCrsaHasCanceled == null) mCrsaHasCanceled = findNoArgMethod(sa.getClass(), "hasCanceled");
                if (mCrsaSkipToEnd == null) mCrsaSkipToEnd = findNoArgMethod(sa.getClass(), "skipToEnd");
                boolean running = mCrsaIsRunning != null && Boolean.TRUE.equals(mCrsaIsRunning.invoke(sa));
                boolean ended = mCrsaIsEnded != null && Boolean.TRUE.equals(mCrsaIsEnded.invoke(sa));
                boolean canceled = mCrsaHasCanceled != null && Boolean.TRUE.equals(mCrsaHasCanceled.invoke(sa));
                if (running && !ended && !canceled && mCrsaSkipToEnd != null) {
                    mCrsaSkipToEnd.invoke(sa);
                }
            } catch (Throwable ignored) {}
        }
        if (ms != null) {
            try {
                if (mMultiSetIsRunning == null) mMultiSetIsRunning = findNoArgMethod(ms.getClass(), "isRunning");
                if (mMultiSetGetAnimId == null) mMultiSetGetAnimId = findNoArgMethod(ms.getClass(), "getAnimationId");
                if (mMultiSetEnd == null) mMultiSetEnd = ms.getClass().getMethod("end", int.class);
                boolean running = mMultiSetIsRunning != null && Boolean.TRUE.equals(mMultiSetIsRunning.invoke(ms));
                if (running && mMultiSetEnd != null) {
                    int animId = (mMultiSetGetAnimId != null)
                            ? ((Integer) mMultiSetGetAnimId.invoke(ms)).intValue() : 0;
                    mMultiSetEnd.invoke(ms, Integer.valueOf(animId));
                }
            } catch (Throwable ignored) {}
        }
        ValueAnimator[] vas = null;
        synchronized (sActiveCloseValAnims) {
            if (!sActiveCloseValAnims.isEmpty()) {
                vas = sActiveCloseValAnims.keySet().toArray(new ValueAnimator[0]);
                sActiveCloseValAnims.clear();
            }
        }
        if (vas != null) {
            for (int i = 0; i < vas.length; i++) {
                ValueAnimator va = vas[i];
                if (va != null) {
                    try {
                        Method mIsRun = findNoArgMethod(va.getClass(), "isRunning");
                        Method mEnd = findNoArgMethod(va.getClass(), "end");
                        if (mIsRun != null && mEnd != null
                                && Boolean.TRUE.equals(mIsRun.invoke(va))) {
                            mEnd.invoke(va);
                        }
                    } catch (Throwable ignored) {}
                }
            }
        }
        if (ilu != null) {
            try {
                if (mIluGetIconHolder == null) {
                    mIluGetIconHolder = findNoArgMethod(ilu.getClass(), "getIconLayerHolder");
                }
                Object holder = (mIluGetIconHolder != null) ? mIluGetIconHolder.invoke(ilu) : null;
                if (holder != null) {
                    if (mIconHolderGetFloatingSurface == null) {
                        mIconHolderGetFloatingSurface = findNoArgMethod(holder.getClass(), "getCurrentFloatingIconSurface");
                    }
                    Object surf = (mIconHolderGetFloatingSurface != null)
                            ? mIconHolderGetFloatingSurface.invoke(holder) : null;
                    if (surf != null) {
                        if (mIconHolderFastFinish == null) {
                            mIconHolderFastFinish = findNoArgMethod(holder.getClass(), "fastFinish");
                        }
                        if (mIconHolderFastFinish != null) {
                            mIconHolderFastFinish.invoke(holder);
                        }
                    }
                }
            } catch (Throwable ignored) {}
        }
    }

    private static float smoothCloseLandingWeight(float p, float baseWeight) {
        if (p <= 0.02f) return 0f;
        if (p >= 0.14f) return baseWeight;
        float wf = (p - 0.02f) / 0.12f;
        return baseWeight * wf * wf * (3f - 2f * wf);
    }

    private static float computeSmoothCloseCornerR(
            float r, float span, float baseW, float prevR, long prevNs, long nowNs, float closeTargetRatio) {
        float targetR = Math.max(r, baseW * Math.min(0.50f, closeTargetRatio));
        float s = Math.max(0f, Math.min(1f, (span - 0.16f) / 0.44f));
        float u = 1f - s * s * (3f - 2f * s);
        float wantR = r + (targetR - r) * u;
        float outR;
        if (prevNs == 0L || prevR < 0f || (nowNs - prevNs) > 220_000_000L) {
            outR = wantR;
        } else {
            float dtMs = Math.max(1f, Math.min(80f, (nowNs - prevNs) / 1_000_000f));
            float alpha = dtMs / (dtMs + 36f);
            outR = prevR + (wantR - prevR) * alpha;
        }
        return Math.max(r, outR);
    }

    private static final class SurfState {
        float prevSx;
        float dir = 1f;
        boolean seenFirstFrame = false;
        volatile boolean suppressThisTransition = false;
        boolean isFloatingDrop = false;
        boolean isIconSurface = false;
        volatile boolean isTilted = false;
        volatile boolean isWarped = false;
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
        int capH = 0;
        long capNs = 0L;
        int targetRotChange = 0;
        int targetBoundsW = 0;
        int targetBoundsH = 0;
        boolean targetCrossOrientation = false;
        boolean metaSeeded = false;
        boolean isWidgetTarget = false;
        float targetCloseEndSx = 0.14f;
        boolean widgetTargetFresh = false;
        float closeCornerR = -1f;
        float closeCornerW = -1f;
        long closeCornerNs = 0L;
        long lastActiveDragNs = 0L;
        volatile long lastActiveEffectNs = 0L;
        volatile boolean watchdogArmed = false;
        boolean lastWasOpen = true;
        WeakReference<SurfaceControl> scRef;
        Runnable watchdogTask;
        long winLastCropNs = 0L;
        long winFadeStartNs = 0L;
        long winVisibleStartNs = 0L;
        long winOpaqueNs = 0L;
        float winLastAlpha = 0f;
        long winAlphaSetNs = 0L;
        float winCloseAlpha = 1f;
        long winCloseAlphaNs = 0L;
        float lastCx = 0f;
        float lastCy = 0f;
        float lastOpenSx = 0f;
    }

    private static final SurfStateRing<SurfState> sSurfaceRing = new SurfStateRing<SurfState>(64);
    private static final WeakHashMap<SurfaceControl, SurfState> sSurfaceState =
            new WeakHashMap<SurfaceControl, SurfState>();

    private static SurfState getSurfState(SurfaceControl sc) {
        if (sc == null) return null;
        long scPtr = extractScPtr(sc);
        if (scPtr != 0L) {
            return sSurfaceRing.getFast(scPtr, sc);
        }
        synchronized (sSurfaceState) {
            return sSurfaceState.get(sc);
        }
    }

    private static SurfState getOrCreateSurfState(
            final SurfaceControl sc, final float initPrevSx, final float initDir, final boolean applyDir) {
        if (sc == null) return null;
        long scPtr = extractScPtr(sc);
        if (scPtr != 0L) {
            SurfState fast = sSurfaceRing.getFast(scPtr, sc);
            if (fast != null) {
                return fast;
            }
            return sSurfaceRing.putOrGet(scPtr, sc, new SurfStateRing.Factory<SurfState>() {
                @Override
                public SurfState create() {
                    SurfState st = new SurfState();
                    st.prevSx = initPrevSx;
                    if (applyDir) st.dir = initDir;
                    st.isIconSurface = sc.toString().contains("iconViewSurface");
                    return st;
                }
            });
        }
        synchronized (sSurfaceState) {
            SurfState st = sSurfaceState.get(sc);
            if (st == null) {
                st = new SurfState();
                st.prevSx = initPrevSx;
                if (applyDir) st.dir = initDir;
                st.isIconSurface = sc.toString().contains("iconViewSurface");
                sSurfaceState.put(sc, st);
            }
            return st;
        }
    }

    private static void resetIconLayerEffectsIfNeeded(Object tx, Object props, SurfaceControl sc) {
        if (sc == null) return;
        SurfState st = getSurfState(sc);
        if (st == null || (!st.isTilted && !st.isWarped)) {
            return;
        }
        boolean needTilt = st.isTilted;
        boolean needWarp = st.isWarped;
        long scPtr = extractScPtr(sc);
        if (scPtr != 0L && FoldMath.isLoaded()) {
            FoldMath.nativeClearSurfaceSlot(scPtr);
            long txPtr = (tx != null) ? extractTxPtr(tx) : ((props != null) ? extractTxPtrFromProps(props) : 0L);
            if (txPtr != 0L) {
                int done = FoldMath.nativeApplyDirectReset(txPtr, scPtr, needTilt ? 1 : 0, needWarp ? 1 : 0);
                if ((done & 1) != 0) {
                    st.isTilted = false;
                    needTilt = false;
                }
                if ((done & 2) != 0) {
                    st.isWarped = false;
                    needWarp = false;
                }
            }
        }
        if (needTilt) {
            if (sMatrix4x4Supported) {
                Object pObj = props;
                if (pObj == null && tx != null && mForSurface != null) {
                    try { pObj = mForSurface.invoke(tx, sc); } catch (Throwable ignored) {}
                }
                if (pObj != null) invokeSetMatrix4x4(pObj, IDENTITY_16);
            }
            st.isTilted = false;
        }
        if (needWarp) {
            if (sWarpSupported && tx != null) {
                invokeSetWarpEffectFromTx(tx, sc, false, IDENTITY_WARP_24);
            }
            st.isWarped = false;
        }
    }

    private static Object applyIconAlphaDirectOrProps(
            long txPtr, long scPtr, Object tx, Object props, SurfaceControl sc, float alpha) {
        float clamped = (alpha <= 0f) ? 0f : ((alpha >= 1f) ? 1f : alpha);
        if (txPtr != 0L && scPtr != 0L && (FoldMath.getDirectGuiCaps() & FoldMath.CAP_ALPHA) != 0) {
            if (FoldMath.nativeApplyDirectAlpha(txPtr, scPtr, clamped) > 0) {
                return props;
            }
        }
        if (props == null && tx != null && mForSurface != null) {
            try { props = mForSurface.invoke(tx, sc); } catch (Throwable ignored) {}
        }
        if (props != null) {
            invokePropsAlphaFast(props, clamped);
        }
        return props;
    }

    private static Object applyIconMatrixPosDirectOrProps(
            long txPtr, long scPtr, Object tx, Object props, SurfaceControl sc,
            float dsdx, float dtdx, float dtdy, float dsdy, float px, float py, float[] mv) {
        int caps = FoldMath.getDirectGuiCaps();
        if (txPtr != 0L && scPtr != 0L
                && (caps & (FoldMath.CAP_MATRIX | FoldMath.CAP_POS)) == (FoldMath.CAP_MATRIX | FoldMath.CAP_POS)) {
            if (FoldMath.nativeApplyDirectMatrixPos(txPtr, scPtr, dsdx, dtdx, dtdy, dsdy, px, py) > 0) {
                return props;
            }
        }
        if (mPropsSetMatrix != null) {
            if (props == null && tx != null && mForSurface != null) {
                try { props = mForSurface.invoke(tx, sc); } catch (Throwable ignored) {}
            }
            if (props != null) {
                mv[0] = dsdx;
                mv[1] = dtdx;
                mv[2] = px;
                mv[3] = dtdy;
                mv[4] = dsdy;
                mv[5] = py;
                mv[6] = 0f;
                mv[7] = 0f;
                mv[8] = 1f;
                Matrix adj = TL_ICON_POLY.get();
                adj.setValues(mv);
                try { mPropsSetMatrix.invoke(props, adj); } catch (Throwable ignored) {}
            }
        }
        return props;
    }

    private static final ThreadLocal<long[]> TL_ICON_SYNC_LONGS = new ThreadLocal<long[]>() {
        @Override protected long[] initialValue() { return new long[4]; }
    };
    private static final ThreadLocal<float[]> TL_ICON_SYNC_FLOATS = new ThreadLocal<float[]>() {
        @Override protected float[] initialValue() { return new float[4]; }
    };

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

        // 1) Hook FloatingIconView + ClipIconView/OplusClipIconView (fallback when ColorOS uses View icons)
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

                    if (!sOutlineFieldProbed) {
                        sOutlineFieldProbed = true;
                        fMOutline = findFieldInHierarchy(clipView.getClass(), "mOutline");
                    }

                    initRuntimeOnce();

                    float sw = sScreenW;
                    float sh = sScreenH;
                    float curSpan = (sw > sh) ? (rect.height() / sh) : (rect.width() / sw);
                    float p = Math.max(0f, Math.min(1f, (curSpan - 0.14f) / 0.852f));

                    float weight = 1.0f;
                    long nowNs = System.nanoTime();
                    boolean isWidgetOrig = false;
                    if (fMOriginalIcon != null) {
                        try {
                            Object orig = fMOriginalIcon.get(param.thisObject);
                            if (orig != null) {
                                String oname = orig.getClass().getName();
                                if (oname.contains("Widget")
                                        || (orig instanceof View && isWidgetView((View) orig))) {
                                    isWidgetOrig = true;
                                }
                            }
                        } catch (Throwable ignored) {}
                    }
                    if (isWidgetOrig) {
                        sLastFivIconNs = 0L;
                    } else {
                        sLastFivIconNs = nowNs;
                    }
                    if (isWidgetOrig) {
                        weight = 0f;
                        sFivCloseRamping = false;
                    } else if (!isOpen) {
                        weight = smoothCloseLandingWeight(p, weight);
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

                    float ox = 0f, oy = 0f, ow = cw, oh = ch;
                    if (fMOutline != null) {
                        try {
                            Object olObj = fMOutline.get(clipView);
                            if (olObj instanceof Rect) {
                                Rect ol = (Rect) olObj;
                                if (ol.width() > 4 && ol.height() > 4) {
                                    ox = ol.left;
                                    oy = ol.top;
                                    ow = ol.width();
                                    oh = ol.height();
                                }
                            }
                        } catch (Throwable ignored) {}
                    }

                    float[] out26 = TL_OUT26.get();
                    int active = computeWarpAndTilt(
                            p, rect.centerX(), rect.centerY(), sw, sh, isOpen, weight, out26);

                    float iconCamDist = Math.max(220f * sDensity, Math.max(ow, oh) * 1.1f * sDensity);
                    clipView.setCameraDistance(iconCamDist);
                    clipView.setPivotX(ox + ow * 0.5f);
                    clipView.setPivotY(oy + oh * 0.5f);
                    if (active == 0) {
                        clearClipIconWarp(clipView);
                        clipView.setRotationX(0f);
                        clipView.setRotationY(0f);
                    } else {
                        saveClipIconWarp(clipView, out26, ox, oy, ow, oh);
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

                    if (!isOpen && orig != null && FoldConfig.sEnabled && FoldConfig.sIconSync
                            && !isWidgetView(orig)) {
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

                    float ox = 0f, oy = 0f, ow = cw, oh = ch;
                    if (data.length >= 31 && data[29] > 4f && data[30] > 4f) {
                        ox = data[27];
                        oy = data[28];
                        ow = data[29];
                        oh = data[30];
                    }

                    Canvas canvas = (Canvas) param.args[0];
                    TL_IN_CLIP_DRAW.set(Boolean.TRUE);
                    int sc = canvas.save();
                    TL_CLIP_SAVE.set(Integer.valueOf(sc));

                    float[] src = TL_ICON_SRC.get();
                    src[0] = ox;      src[1] = oy;
                    src[2] = ox + ow; src[3] = oy;
                    src[4] = ox + ow; src[5] = oy + oh;
                    src[6] = ox;      src[7] = oy + oh;

                    float[] dst = TL_ICON_DST.get();
                    for (int i = 0; i < 4; i++) {
                        dst[i * 2] = ox + ndcX(data[2 + i * 2], ow);
                        dst[i * 2 + 1] = oy + ndcY(data[2 + i * 2 + 1], oh);
                    }

                    Path pth = TL_ICON_PATH.get();
                    pth.reset();
                    pth.moveTo(dst[0], dst[1]);
                    pth.cubicTo(
                            ox + ndcX(data[10], ow), oy + ndcY(data[11], oh),
                            ox + ndcX(data[12], ow), oy + ndcY(data[13], oh),
                            dst[2], dst[3]);
                    pth.cubicTo(
                            ox + ndcX(data[14], ow), oy + ndcY(data[15], oh),
                            ox + ndcX(data[16], ow), oy + ndcY(data[17], oh),
                            dst[4], dst[5]);
                    pth.cubicTo(
                            ox + ndcX(data[18], ow), oy + ndcY(data[19], oh),
                            ox + ndcX(data[20], ow), oy + ndcY(data[21], oh),
                            dst[6], dst[7]);
                    pth.cubicTo(
                            ox + ndcX(data[22], ow), oy + ndcY(data[23], oh),
                            ox + ndcX(data[24], ow), oy + ndcY(data[25], oh),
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
            fIconLayerCrop = findFieldInHierarchy(iluCls, "mIconLayerCrop");
            fIconLayerMatrix = findFieldInHierarchy(iluCls, "mMatrix");

            Class<?> stCls = cl.loadClass("com.android.quickstep.util.SurfaceTransaction");
            mForSurface = stCls.getMethod("forSurface", SurfaceControl.class);
            if (mPropsSetMatrix == null) {
                try {
                    Class<?> spCls = cl.loadClass("com.android.quickstep.util.SurfaceTransaction$SurfaceProperties");
                    mPropsSetMatrix = spCls.getMethod("setMatrix", Matrix.class);
                } catch (Throwable ignored) {}
            }

            try {
                XposedBridge.hookAllMethods(iluCls, "update", new XC_MethodHook() {
                    @Override protected void beforeHookedMethod(MethodHookParam param) {
                        TL_IN_ICON_UPDATER.set(BOOL_TRUE);
                    }
                    @Override protected void afterHookedMethod(MethodHookParam param) {
                        TL_IN_ICON_UPDATER.set(BOOL_FALSE);
                    }
                });
            } catch (Throwable ignored) {}

            XposedBridge.hookAllMethods(iluCls, "updateIconLayer", new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    TL_IN_ICON_UPDATER.set(BOOL_TRUE);
                    try {
                        if (fIconLayerW != null && param.thisObject != null) {
                            int iw = fIconLayerW.getInt(param.thisObject);
                            if (iw > 16) sLastIconCropW = iw;
                        }
                        if (param.args != null && param.args.length >= 3 && param.args[2] instanceof RectF) {
                            RectF rect = (RectF) param.args[2];
                            float sw = sScreenW;
                            float sh = sScreenH;
                            sCurIconSpanForCorner = (sw > sh)
                                    ? (rect.height() / Math.max(1f, sh))
                                    : (rect.width() / Math.max(1f, sw));
                        }
                    } catch (Throwable ignored) {}
                }

                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    TL_IN_ICON_UPDATER.set(BOOL_TRUE);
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

                        int wsScrollOffset = 0;
                        float drawerYOffset = 0f;
                        Object tpObj = param.args[0];
                        if (tpObj != null) {
                            try {
                                if (mTpGetWsScrollOffset == null) {
                                    mTpGetWsScrollOffset = findNoArgMethod(tpObj.getClass(), "getWorkspaceScrollOffset");
                                }
                                if (mTpGetDrawerYOffset == null) {
                                    mTpGetDrawerYOffset = findNoArgMethod(tpObj.getClass(), "getDrawerTranslateYOffset");
                                }
                                if (mTpGetWsScrollOffset != null) {
                                    Object so = mTpGetWsScrollOffset.invoke(tpObj);
                                    if (so instanceof Integer) wsScrollOffset = ((Integer) so).intValue();
                                }
                                if (mTpGetDrawerYOffset != null) {
                                    Object dy = mTpGetDrawerYOffset.invoke(tpObj);
                                    if (dy instanceof Float) drawerYOffset = ((Float) dy).floatValue();
                                }
                            } catch (Throwable ignored) {}
                        }

                        int iw = (fIconLayerW != null) ? fIconLayerW.getInt(param.thisObject) : 160;
                        int ih = (fIconLayerH != null) ? fIconLayerH.getInt(param.thisObject) : 160;
                        if (iw <= 0 || ih <= 0) return;

                        initRuntimeOnce();
                        long txPtr = extractTxPtr(tx);
                        long scPtr = extractScPtr(sc);
                        int caps = FoldMath.getDirectGuiCaps();
                        Object props = null;

                        if (!FoldConfig.sEnabled || !FoldConfig.sIconSync) {
                            resetIconLayerEffectsIfNeeded(tx, props, sc);
                            return;
                        }

                        boolean isOpen = (fIconIsOpen == null) || fIconIsOpen.getBoolean(param.thisObject);
                        if (!isOpen) {
                            long curNs = System.nanoTime();
                            WeakReference<Object> lastRef = sLastCloseIlu;
                            if (lastRef == null || lastRef.get() != param.thisObject) {
                                sLastCloseIlu = new WeakReference<Object>(param.thisObject);
                            }
                            if (sCloseSessionStartNs > 0L && sLastOpenStartNs < sCloseSessionStartNs) {
                                WeakReference<Object> prevIluRef = sActiveCloseIlu;
                                if (prevIluRef == null || prevIluRef.get() != param.thisObject) {
                                    sActiveCloseIlu = sLastCloseIlu;
                                }
                            }
                            boolean drawerActive = Math.abs(drawerYOffset) > 2f || curNs < sDrawerOpenUntilNs;
                            boolean noNewOpen = sLastOpenStartNs <= 0L || (curNs - sLastOpenStartNs) > 250_000_000L;
                            if (drawerActive && noNewOpen) {
                                props = applyIconAlphaDirectOrProps(txPtr, scPtr, tx, props, sc, 0f);
                                resetIconLayerEffectsIfNeeded(tx, props, sc);
                                if (!sCloseTailSkipPosted) {
                                    sCloseTailSkipPosted = true;
                                    Handler h = getMainHandler();
                                    if (h != null) {
                                        h.post(sForceFinishCloseRunnable);
                                    }
                                }
                                return;
                            }
                        }

                        float sw = sScreenW;
                        float sh = sScreenH;
                        float normSpan = (sw > sh)
                                ? (curRect.height() / Math.max(1f, sh))
                                : (curRect.width() / Math.max(1f, sw));
                        long nowNs = System.nanoTime();
                        float queryIconCx = curRect.centerX() + wsScrollOffset;
                        float queryIconCy = curRect.centerY() + drawerYOffset;

                        boolean usedRustIconSync = FoldMath.isLoaded() && scPtr != 0L;
                        long winFadeStart = 0L;
                        long winVisStart = 0L;
                        long winOpaque = 0L;
                        long winLastCrop = 0L;
                        float winCloseAlpha = 1.0f;
                        long winCloseAlphaNs = 0L;
                        boolean matchedWinSlab = false;
                        boolean iconWidgetSession;
                        float iconStartSpan = normSpan;
                        boolean freshIconSession = false;

                        if (usedRustIconSync) {
                            long[] sLongs = TL_ICON_SYNC_LONGS.get();
                            float[] sFloats = TL_ICON_SYNC_FLOATS.get();
                            int growBit = FoldMath.nativeQueryIconSync(
                                    scPtr, queryIconCx, queryIconCy, normSpan, isOpen ? 1 : 0, nowNs, sLongs, sFloats);
                            if (!isOpen && growBit != 0) {
                                isOpen = true;
                            }
                            if (sLongs[0] > 0L || sLongs[1] > 0L || sLongs[2] > 0L) {
                                winFadeStart = sLongs[0];
                                winVisStart = sLongs[1];
                                winOpaque = sLongs[2];
                                winLastCrop = nowNs;
                                matchedWinSlab = true;
                            }
                            if (sFloats[0] < 0.999f) {
                                winCloseAlpha = sFloats[0];
                                winCloseAlphaNs = nowNs;
                            }
                            SurfState stMeta = getOrCreateSurfState(sc, normSpan, isOpen ? 1f : -1f, false);
                            if (stMeta != null) {
                                freshIconSession = (nowNs - stMeta.lastActiveEffectNs) > 220_000_000L;
                                if (freshIconSession) {
                                    stMeta.holdAnchorSx = normSpan;
                                    stMeta.isWidgetTarget = false;
                                }
                                stMeta.lastActiveEffectNs = nowNs;
                                iconStartSpan = stMeta.holdAnchorSx;
                                boolean recentOpenW = isOpen && sActiveWidgetOpenEndSx > 0.18f
                                        && (nowNs - sWidgetOpenSetNs) < 2_500_000_000L;
                                boolean recentCloseW = !isOpen && sActiveWidgetCloseEndSx > 0.18f
                                        && (nowNs - sWidgetCloseSetNs) < 2_500_000_000L;
                                float screenSignedAsp = sw / Math.max(1f, sh);
                                float bufSignedAsp = (ih > 0) ? (((float) iw) / (float) ih) : 0f;
                                boolean isScreenAspectBuf = iw > 0 && ih > 0
                                        && Math.abs(bufSignedAsp - screenSignedAsp) <= 0.08f;
                                boolean nonSquareBuf = iw > 0 && ih > 0 && !isScreenAspectBuf
                                        && Math.abs(iw - ih) > Math.max(8, Math.min(iw, ih) / 8);
                                int widgetBufMin = Math.round(Math.min(sw, sh) * 0.28f);
                                int widgetBufMax = Math.round(Math.min(sw, sh) * 0.72f);
                                boolean squareWidgetBuf = !isScreenAspectBuf && iw > widgetBufMin && ih > widgetBufMin
                                        && Math.min(iw, ih) < widgetBufMax
                                        && (isOpen ? (iconStartSpan > 0.25f) : (normSpan > 0.22f));
                                if (recentOpenW || recentCloseW || isActiveWidgetSession(isOpen, nowNs)
                                        || nonSquareBuf || squareWidgetBuf) {
                                    stMeta.isWidgetTarget = true;
                                }
                                iconWidgetSession = stMeta.isWidgetTarget;
                            } else {
                                iconWidgetSession = isActiveWidgetSession(isOpen, nowNs);
                            }
                        } else {
                            winFadeStart = sWinFadeStartNs;
                            winVisStart = sWinVisibleStartNs;
                            winOpaque = sWinOpaqueNs;
                            winLastCrop = sWinLastCropNs;
                            winCloseAlpha = sWinCloseAlpha;
                            winCloseAlphaNs = sWinCloseAlphaNs;
                            freshIconSession = (nowNs - sLastIconSpanNs) > 220_000_000L;
                            if (freshIconSession) {
                                sIconGrowingOpen = false;
                                sIconStartSpan = normSpan;
                                sIconIsWidgetSession = false;
                            } else if (normSpan > sLastIconNormSpan + 0.0012f) {
                                sIconGrowingOpen = true;
                            } else if (normSpan < sLastIconNormSpan - 0.0012f) {
                                sIconGrowingOpen = false;
                            }
                            sLastIconNormSpan = normSpan;
                            sLastIconSpanNs = nowNs;
                            if (!isOpen && (sIconGrowingOpen
                                    || ((nowNs - sLastWinDirNs) < 120_000_000L && sLastWinIsOpen))) {
                                isOpen = true;
                            }
                            boolean recentOpenW = isOpen && sActiveWidgetOpenEndSx > 0.18f
                                    && (nowNs - sWidgetOpenSetNs) < 2_500_000_000L;
                            boolean recentCloseW = !isOpen && sActiveWidgetCloseEndSx > 0.18f
                                    && (nowNs - sWidgetCloseSetNs) < 2_500_000_000L;
                            float screenSignedAsp = sw / Math.max(1f, sh);
                            float bufSignedAsp = (ih > 0) ? (((float) iw) / (float) ih) : 0f;
                            boolean isScreenAspectBuf = iw > 0 && ih > 0
                                    && Math.abs(bufSignedAsp - screenSignedAsp) <= 0.08f;
                            boolean nonSquareBuf = iw > 0 && ih > 0 && !isScreenAspectBuf
                                    && Math.abs(iw - ih) > Math.max(8, Math.min(iw, ih) / 8);
                            int widgetBufMin = Math.round(Math.min(sw, sh) * 0.28f);
                            int widgetBufMax = Math.round(Math.min(sw, sh) * 0.72f);
                            boolean squareWidgetBuf = !isScreenAspectBuf && iw > widgetBufMin && ih > widgetBufMin
                                    && Math.min(iw, ih) < widgetBufMax
                                    && (isOpen ? (sIconStartSpan > 0.25f) : (normSpan > 0.22f));
                            if (recentOpenW || recentCloseW || isActiveWidgetSession(isOpen, nowNs)
                                    || nonSquareBuf || squareWidgetBuf) {
                                sIconIsWidgetSession = true;
                            }
                            iconWidgetSession = sIconIsWidgetSession;
                        }

                        boolean largeWidgetLayer = iconWidgetSession;
                        if (largeWidgetLayer) {
                            resetIconLayerEffectsIfNeeded(tx, props, sc);
                            return;
                        }
                        float iconEndSx = 0.14f;
                        float p = Math.max(0f, Math.min(1f, (normSpan - iconEndSx) / Math.max(0.12f, 0.992f - iconEndSx)));
                        if (freshIconSession) {
                            refreshSystemIconConfig(null);
                        }
                        if (!largeWidgetLayer && iw > 16) {
                            sLastIconCropW = iw;
                            sLastIconCaptureNs = nowNs;
                        }
                        if (curRect.width() > 1f) {
                            float rawAsp = curRect.height() / curRect.width();
                            sLastIconAspect = (!largeWidgetLayer && Math.abs(iw - ih) <= 8)
                                    ? Math.max(1.0f, Math.min(1.26f, rawAsp))
                                    : Math.max(1.0f, Math.min(2.4f, rawAsp));
                        }

                        float weight = 1.0f;
                        if (freshIconSession || isOpen) {
                            sIconClosingDown = false;
                            sIconCloseCornerR = -1f;
                            sIconCloseCornerNs = 0L;
                        } else if (p > 0.32f) {
                            sIconClosingDown = true;
                        }
                        if (!isOpen) {
                            if (sIconClosingDown) {
                                weight = smoothCloseLandingWeight(p, weight);
                            }
                            if (largeWidgetLayer && p < 0.22f) {
                                float wf = p / 0.22f;
                                weight *= wf * wf * (3f - 2f * wf);
                            }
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
                        boolean screenAspectRampSkip = ih > 0
                                && Math.abs((((float) iw) / (float) ih) - (sw / Math.max(1f, sh))) <= 0.08f;
                        if (!screenAspectRampSkip && Math.abs(iw - ih) > Math.max(8, Math.min(iw, ih) / 10)) {
                            float uW = Math.max(0f, Math.min(1f, (p - 0.38f) / 0.24f));
                            weight *= uW * uW * (3f - 2f * uW);
                        }

                        float extW = iw;
                        float extH = ih;
                        float pivX = iw * 0.5f;
                        float pivY = ih * 0.5f;
                        if (fIconLayerCrop != null) {
                            try {
                                Object cObj = fIconLayerCrop.get(param.thisObject);
                                if (cObj instanceof Rect) {
                                    Rect crop = (Rect) cObj;
                                    if (!crop.isEmpty() && crop.width() > 4 && crop.height() > 4) {
                                        extW = crop.width();
                                        extH = crop.height();
                                        pivX = crop.left + extW * 0.5f;
                                        pivY = crop.top + extH * 0.5f;
                                    }
                                }
                            } catch (Throwable ignored) {}
                        }

                        boolean directM16Ready = (txPtr != 0L && scPtr != 0L && (caps & FoldMath.CAP_MAT44) != 0);
                        boolean directWarpReady = (txPtr != 0L && scPtr != 0L && (caps & FoldMath.CAP_WARP) != 0);
                        boolean wantTilt = FoldConfig.sTiltScale > 0.002f;
                        boolean wantWarp = FoldConfig.sWarpScale > 0.002f;
                        boolean wantM16 = (sMatrix4x4Supported && wantTilt && (directM16Ready || mForSurface != null));
                        boolean wantWarpCall = (sWarpSupported && wantWarp);
                        if (!wantM16 && !wantWarpCall) {
                            resetIconLayerEffectsIfNeeded(tx, props, sc);
                            return;
                        }

                        if (!usedRustIconSync) {
                            if (isOpen && (nowNs - sWinLastCropNs) > 180_000_000L) {
                                sWinFadeStartNs = 0L;
                                sWinVisibleStartNs = 0L;
                                sWinFadeSc = null;
                                sWinLastAlpha = 0f;
                                sWinAlphaSetNs = 0L;
                                sWinOpaqueNs = 0L;
                            }
                            winFadeStart = sWinFadeStartNs;
                            winVisStart = sWinVisibleStartNs;
                            winOpaque = sWinOpaqueNs;
                            winLastCrop = sWinLastCropNs;
                            winCloseAlpha = sWinCloseAlpha;
                            winCloseAlphaNs = sWinCloseAlphaNs;
                        }
                        boolean winReady = isOpen && (winVisStart > 0L || winFadeStart > 0L)
                                && (nowNs - winLastCrop) < 180_000_000L;
                        if (isOpen && winReady && winOpaque == 0L
                                && (nowNs - winFadeStart) > 220_000_000L
                                && (matchedWinSlab || sWinAlphaSetNs <= 0L || (nowNs - sWinAlphaSetNs) > 180_000_000L)) {
                            winOpaque = nowNs;
                            if (!matchedWinSlab) sWinOpaqueNs = nowNs;
                        }
                        float opaqueMs = (isOpen && winOpaque > 0L)
                                ? ((nowNs - winOpaque) / 1_000_000f) : 0f;
                        boolean closeWinFading = !isOpen && winCloseAlpha < 0.97f
                                && (nowNs - winCloseAlphaNs) < 180_000_000L;

                        boolean canSyncPortrait = isOpen && FoldConfig.sIconSync && !largeWidgetLayer
                                && Math.abs(iw - ih) <= 8 && sh >= sw && curRect.width() > 1f;
                        float K = 1.0f;
                        if (canSyncPortrait) {
                            int syncedWinH = computeIconSyncedCropH(p, Math.round(sw), Math.round(sh));
                            K = Math.max(1.0f, syncedWinH / Math.max(1f, sw));
                        }
                        float effCx = queryIconCx;
                        float effCy = (canSyncPortrait
                                ? (curRect.top + (curRect.width() * K) * 0.5f)
                                : curRect.centerY()) + drawerYOffset;
                        float calcExtW = extW;
                        float calcExtH = canSyncPortrait ? (extW * K) : extH;
                        float calcPivX = pivX;
                        float calcPivY = canSyncPortrait
                                ? ((pivY - extH * 0.5f) * K + calcExtH * 0.5f)
                                : pivY;

                        float sxIcon = curRect.width() / Math.max(1f, extW);
                        float perspScale = Math.max(0.05f, Math.min(1f, sxIcon));
                        float invD = (-1.0f / getScreenCamDist(sw, sh)) * perspScale;
                        float[] warp24 = TL_WARP24.get();
                        float[] m16 = TL_M16.get();
                        int active;
                        boolean appliedInNative = false;

                        boolean canDirectAll = FoldMath.isLoaded() && txPtr != 0L && scPtr != 0L
                                && (!wantM16 || directM16Ready) && (!wantWarpCall || directWarpReady);
                        if (canDirectAll) {
                            int res = FoldMath.nativeComputeAndApplyDirect(
                                    txPtr, scPtr,
                                    p, effCx, effCy, sw, sh,
                                    isOpen ? 1 : 0, weight,
                                    FoldConfig.sTiltScale, FoldConfig.sWarpScale, FoldConfig.sOpenEndP,
                                    FoldConfig.sUncurlSpeed, FoldConfig.sCleanFunnel ? 1 : 0,
                                    calcPivX, calcPivY, invD, calcExtW, calcExtH,
                                    canSyncPortrait ? K : 1.0f, pivY,
                                    wantM16 ? 1 : 0, wantWarpCall ? 1 : 0,
                                    FoldMath.KIND_ICON, nowNs, -1f);
                            active = (res != 0) ? 1 : 0;
                            appliedInNative = ((res & FoldMath.RES_DIRECT_USED) != 0);
                        } else if (FoldMath.areHooksRegistered()) {
                            if (props == null && mForSurface != null) props = mForSurface.invoke(tx, sc);
                            int res = FoldMath.nativeComputeAndApplyFrame(
                                    p, effCx, effCy, sw, sh,
                                    isOpen ? 1 : 0, weight,
                                    FoldConfig.sTiltScale, FoldConfig.sWarpScale, FoldConfig.sOpenEndP,
                                    FoldConfig.sUncurlSpeed, FoldConfig.sCleanFunnel ? 1 : 0,
                                    calcPivX, calcPivY, invD, calcExtW, calcExtH,
                                    canSyncPortrait ? K : 1.0f, pivY,
                                    wantM16 ? 1 : 0, wantWarpCall ? 1 : 0,
                                    props, tx, sc, m16, warp24);
                            active = res & 1;
                            appliedInNative = (active != 0);
                            if ((res & 2) != 0) sMatrix4x4Supported = false;
                            if ((res & 4) != 0) sWarpSupported = false;
                        } else if (FoldMath.isLoaded()) {
                            float[] out43 = TL_OUT43.get();
                            active = FoldMath.nativeComputeFrame(
                                    p, effCx, effCy, sw, sh,
                                    isOpen ? 1 : 0, weight,
                                    FoldConfig.sTiltScale, wantWarpCall ? FoldConfig.sWarpScale : 0f, FoldConfig.sOpenEndP,
                                    FoldConfig.sUncurlSpeed, FoldConfig.sCleanFunnel ? 1 : 0,
                                    calcPivX, calcPivY, invD, calcExtW, calcExtH,
                                    wantM16 ? 1 : 0, out43);
                            if (active != 0) {
                                if (wantWarpCall) {
                                    System.arraycopy(out43, 2, warp24, 0, 24);
                                }
                                if (wantM16) {
                                    System.arraycopy(out43, 26, m16, 0, 16);
                                }
                            }
                        } else {
                            float[] out26 = TL_OUT26.get();
                            active = computeWarpAndTilt(
                                    p, effCx, effCy, sw, sh, isOpen, weight, out26);
                            if (active != 0) {
                                if (wantWarpCall) {
                                    System.arraycopy(out26, 2, warp24, 0, 24);
                                }
                                if (wantM16) {
                                    buildLocalRowMajorTilt4x4(
                                            m16, calcPivX, calcPivY, calcExtW, calcExtH,
                                            out26[0], out26[1], invD);
                                }
                            }
                        }

                        if (!appliedInNative && active != 0 && wantM16 && canSyncPortrait && Math.abs(K - 1f) > 0.002f) {
                            float m0 = m16[0];
                            float m1 = m16[1] * K;
                            float m4 = m16[4] / K;
                            float m5 = m16[5];
                            float m8 = m16[8];
                            float m9 = m16[9] * K;
                            float m12 = m16[12];
                            float m13 = m16[13] * K;
                            m16[0] = m0;
                            m16[1] = m1;
                            m16[3] = pivX - pivX * m0 - pivY * m1;
                            m16[4] = m4;
                            m16[5] = m5;
                            m16[6] = m16[6] / K;
                            m16[7] = pivY - pivX * m4 - pivY * m5;
                            m16[8] = m8;
                            m16[9] = m9;
                            m16[11] = -pivX * m8 - pivY * m9;
                            m16[12] = m12;
                            m16[13] = m13;
                            m16[15] = 1f - pivX * m12 - pivY * m13;
                        }

                        if (FoldConfig.sIconSync) {
                            if (isOpen) {
                                if (p >= 0.85f) {
                                    props = applyIconAlphaDirectOrProps(txPtr, scPtr, tx, props, sc, 0f);
                                } else if (!winReady || winOpaque <= 0L) {
                                    props = applyIconAlphaDirectOrProps(txPtr, scPtr, tx, props, sc, 1f);
                                } else if (opaqueMs < 30f) {
                                    float t = Math.max(0f, Math.min(1f, opaqueMs / 30f));
                                    float fade = 1f - t * t * (3f - 2f * t);
                                    props = applyIconAlphaDirectOrProps(txPtr, scPtr, tx, props, sc, fade);
                                } else {
                                    props = applyIconAlphaDirectOrProps(txPtr, scPtr, tx, props, sc, 0f);
                                }
                            } else {
                                float obsFade = computeCloseObscuredFade(nowNs);
                                if (p > 0.085f || closeWinFading) {
                                    if (!closeWinFading && p >= 0.44f) {
                                        props = applyIconAlphaDirectOrProps(txPtr, scPtr, tx, props, sc, 0f);
                                    } else if (p <= 0.24f) {
                                        props = applyIconAlphaDirectOrProps(txPtr, scPtr, tx, props, sc, obsFade);
                                    } else {
                                        float t = Math.max(0f, Math.min(1f, (0.44f - p) / 0.20f));
                                        float fadeIn = t * t * (3f - 2f * t);
                                        if (closeWinFading) {
                                            float wBoost = Math.max(0f, Math.min(1f, (0.98f - winCloseAlpha) * 16f));
                                            fadeIn = Math.max(fadeIn, wBoost);
                                        }
                                        props = applyIconAlphaDirectOrProps(txPtr, scPtr, tx, props, sc, fadeIn * obsFade);
                                    }
                                } else if (sCloseObscuredStartNs > 0L) {
                                    props = applyIconAlphaDirectOrProps(txPtr, scPtr, tx, props, sc, obsFade);
                                }
                            }

                            boolean iconVisible = isOpen
                                    ? (p < 0.85f && (!winReady || winOpaque <= 0L || opaqueMs < 35f))
                                    : (p < 0.44f || closeWinFading);
                            if (!isOpen) {
                                noteCloseIluUpdate(param.thisObject, p, curRect);
                            }
                            if (iconVisible && isOpen && canSyncPortrait && fIconLayerMatrix != null) {
                                Object matObj = fIconLayerMatrix.get(param.thisObject);
                                if (matObj instanceof Matrix) {
                                    float[] mv = TL_M9.get();
                                    ((Matrix) matObj).getValues(mv);
                                    if (Math.abs(mv[1]) < 0.002f && Math.abs(mv[3]) < 0.002f && mv[0] > 0.01f) {
                                        float cropLeft = pivX - extW * 0.5f;
                                        float cropTop = pivY - extH * 0.5f;
                                        float origSx = curRect.width() / Math.max(1f, extW);
                                        float margin;
                                        if (winReady) {
                                            margin = 0.955f;
                                        } else {
                                            float mT = Math.max(0f, Math.min(1f, (p - 0.06f) / 0.08f));
                                            margin = 1.0f - 0.045f * mT * mT * (3f - 2f * mT);
                                        }
                                        float targetSx = origSx * margin;
                                        float targetSy = origSx * K * margin;
                                        float targetLeft = curRect.left + wsScrollOffset
                                                + curRect.width() * 0.5f * (1f - margin);
                                        float targetTop = curRect.top + drawerYOffset
                                                + (curRect.width() * K) * 0.5f * (1f - margin);
                                        float px = targetLeft - targetSx * cropLeft;
                                        float py = targetTop - targetSy * cropTop;
                                        props = applyIconMatrixPosDirectOrProps(
                                                txPtr, scPtr, tx, props, sc,
                                                targetSx, 0f, 0f, targetSy, px, py, mv);
                                    }
                                }
                            }
                        }

                        if (active == 0) {
                            resetIconLayerEffectsIfNeeded(tx, props, sc);
                            return;
                        }

                        SurfState stIcon = getOrCreateSurfState(sc, normSpan, isOpen ? 1f : -1f, false);
                        if (wantM16) {
                            if (!appliedInNative) {
                                if (props == null && mForSurface != null) props = mForSurface.invoke(tx, sc);
                                if (props != null) invokeSetMatrix4x4(props, m16);
                            }
                            if (stIcon != null) stIcon.isTilted = true;
                        } else if (sMatrix4x4Supported && stIcon != null && stIcon.isTilted) {
                            if (props == null && mForSurface != null) props = mForSurface.invoke(tx, sc);
                            if (props != null) invokeSetMatrix4x4(props, IDENTITY_16);
                            stIcon.isTilted = false;
                        }
                        if (wantWarpCall) {
                            if (!appliedInNative) invokeSetWarpEffectFromTx(tx, sc, true, warp24);
                            if (stIcon != null) stIcon.isWarped = true;
                        } else if (sWarpSupported && stIcon != null && stIcon.isWarped) {
                            invokeSetWarpEffectFromTx(tx, sc, false, IDENTITY_WARP_24);
                            stIcon.isWarped = false;
                        }
                    } catch (Throwable ignored) {
                    } finally {
                        TL_IN_ICON_UPDATER.set(BOOL_FALSE);
                    }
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
                    TL_IN_TASK_SIM.set(BOOL_TRUE);
                    TL_TASK_HAS_FRAME.set(BOOL_FALSE);
                    TL_TASK_PROPS.set(null);
                    TL_TASK_SC.set(null);
                    if (param.args != null && param.args.length >= 2 && param.args[1] != null) {
                        seedSingleTarget(param.args[1], null, false, false, 0);
                    }
                }

                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    TL_IN_TASK_SIM.set(BOOL_FALSE);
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
                        TL_TASK_HAS_FRAME.set(BOOL_FALSE);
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
                mPropsSetCorner3 = propsCls.getMethod("setCornerRadius", float.class, float.class, int.class);
            } catch (Throwable ignored) {}
            try {
                fPropsOuter = propsCls.getDeclaredField("this$0");
                fPropsOuter.setAccessible(true);
            } catch (Throwable ignored) {
                for (Field f : propsCls.getDeclaredFields()) {
                    if (f.getType().getName().endsWith("SurfaceTransaction")) {
                        f.setAccessible(true);
                        fPropsOuter = f;
                        break;
                    }
                }
            }
            try {
                Class<?> stCls = cl.loadClass("com.android.quickstep.util.SurfaceTransaction");
                try {
                    fTxMTransaction = stCls.getDeclaredField("mTransaction");
                    fTxMTransaction.setAccessible(true);
                } catch (Throwable ignored) {
                    for (Field f : stCls.getDeclaredFields()) {
                        if (SurfaceControl.Transaction.class.isAssignableFrom(f.getType())) {
                            f.setAccessible(true);
                            fTxMTransaction = f;
                            break;
                        }
                    }
                }
            } catch (Throwable ignored) {}
            try {
                fMSurface = propsCls.getDeclaredField("mSurface");
                fMSurface.setAccessible(true);
            } catch (Throwable t) {
                XposedBridge.log(TAG + ": [WARN] SurfaceProperties.mSurface missing: " + t.getMessage());
            }
            checkMatrix4x4SupportOnce(cl);
            checkWarpSupportOnce(cl);

            if (XposedBridge.hookAllMethods(propsCls, "setMatrix", new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    if (TL_IN_ICON_UPDATER.get() || TL_IN_COVER_SCALE.get()) return;
                    if (param.args == null || param.args.length != 1 || !(param.args[0] instanceof Matrix)) {
                        return;
                    }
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
                        TL_TASK_HAS_FRAME.set(BOOL_TRUE);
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
                    SurfState st = getSurfState(sc);
                    if (st == null) return;
                    float sx;
                    int cw, ch;
                    boolean isCloseDir;
                    long nowNs = System.nanoTime();
                    synchronized (st) {
                        if (st.isIconSurface || st.suppressThisTransition
                                || st.targetCrossOrientation || ((Math.abs(st.targetRotChange) & 1) == 1)
                                || st.inNavpillSession || st.isFloatingDrop
                                || st.isWidgetTarget) {
                            return;
                        }
                        sx = st.prevSx;
                        cw = st.lastCropW;
                        ch = st.lastCropH;
                        isCloseDir = st.dir < 0f;
                    }
                    if (isActiveWidgetSession(!isCloseDir, nowNs)) {
                        return;
                    }
                    long scPtr = extractScPtr(sc);
                    if (isCloseDir) {
                        float origCloseA = ((Float) param.args[0]).floatValue();
                        float obsFade = computeCloseObscuredFade(nowNs);
                        if (obsFade < 0.999f) {
                            float outCloseA = origCloseA * obsFade;
                            param.args[0] = (outCloseA <= 0f) ? FLOAT_ZERO : Float.valueOf(outCloseA);
                            origCloseA = outCloseA;
                        }
                        if (sx > 0.08f && sx < 0.96f) {
                            sWinCloseAlpha = origCloseA;
                            sWinCloseAlphaNs = nowNs;
                            st.winCloseAlpha = origCloseA;
                            st.winCloseAlphaNs = nowNs;
                            if (scPtr != 0L && FoldMath.isLoaded()) {
                                FoldMath.nativeRecordWinFade(scPtr, st.lastCx, st.lastCy, 0,
                                        st.winFadeStartNs, st.winVisibleStartNs, st.winOpaqueNs,
                                        st.winCloseAlpha, st.lastOpenSx, nowNs);
                            }
                        }
                        return;
                    }
                    if (sx <= 0.08f) return;
                    float origA = ((Float) param.args[0]).floatValue();
                    if (sx >= 0.85f) {
                        if (sWinFadeSc == sc) {
                            noteOpenWinAlpha(origA, nowNs);
                        }
                        st.winLastAlpha = origA;
                        st.winAlphaSetNs = nowNs;
                        if (origA >= 0.90f && st.winOpaqueNs == 0L) st.winOpaqueNs = nowNs;
                        if (scPtr != 0L && FoldMath.isLoaded()) {
                            FoldMath.nativeRecordWinFade(scPtr, st.lastCx, st.lastCy, 1,
                                    st.winFadeStartNs, st.winVisibleStartNs, st.winOpaqueNs,
                                    st.winCloseAlpha, sx, nowNs);
                        }
                        return;
                    }
                    boolean holdZeroAlpha = (cw <= 4 && ch <= 4 && sx < 0.58f)
                            || (sColdPreStartActive ? (origA < 0.08f && sx < 0.70f) : (origA <= 0.002f && sx < 0.55f));
                    if (holdZeroAlpha) {
                        param.args[0] = FLOAT_ZERO;
                        sWinLastAlpha = 0f;
                        sWinAlphaSetNs = nowNs;
                        st.winLastAlpha = 0f;
                        st.winAlphaSetNs = nowNs;
                        if (scPtr != 0L && FoldMath.isLoaded()) {
                            FoldMath.nativeRecordWinFade(scPtr, st.lastCx, st.lastCy, 1,
                                    st.winFadeStartNs, st.winVisibleStartNs, st.winOpaqueNs,
                                    st.winCloseAlpha, sx, nowNs);
                        }
                        return;
                    }
                    noteOpenWinFrame(sc, cw, ch, sx, nowNs);
                    if (sWinVisibleStartNs <= 0L) {
                        sWinVisibleStartNs = nowNs;
                    }
                    if (st.winFadeStartNs <= 0L || (nowNs - st.winLastCropNs) > 180_000_000L
                            || (nowNs - st.winFadeStartNs) > 1_200_000_000L) {
                        st.winFadeStartNs = nowNs;
                        st.winVisibleStartNs = 0L;
                        st.winOpaqueNs = 0L;
                        st.winCloseAlpha = 1f;
                    }
                    st.winLastCropNs = nowNs;
                    if (st.winVisibleStartNs <= 0L) {
                        st.winVisibleStartNs = nowNs;
                    }
                    float visMs = (nowNs - st.winVisibleStartNs) / 1_000_000f;
                    float targetA = 1f;
                    if (visMs < 35f) {
                        float t = Math.max(0f, Math.min(1f, visMs / 35f));
                        targetA = t * t * (3f - 2f * t);
                    }
                    float outA = Math.max(origA, targetA);
                    if (Math.abs(outA - origA) > 0.001f) {
                        param.args[0] = (outA >= 1f) ? FLOAT_ONE : Float.valueOf(outA);
                    }
                    noteOpenWinAlpha(outA, nowNs);
                    st.winLastAlpha = outA;
                    st.winAlphaSetNs = nowNs;
                    if (outA >= 0.90f && st.winOpaqueNs == 0L) st.winOpaqueNs = nowNs;
                    if (scPtr != 0L && FoldMath.isLoaded()) {
                        FoldMath.nativeRecordWinFade(scPtr, st.lastCx, st.lastCy, 1,
                                st.winFadeStartNs, st.winVisibleStartNs, st.winOpaqueNs,
                                st.winCloseAlpha, sx, nowNs);
                    }
                }
            });

            XposedBridge.hookAllMethods(propsCls, "setCornerRadius", new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    if (!FoldConfig.sEnabled || TL_IN_CORNER_HOOK.get()) return;
                    if (param.args == null || param.args.length < 1
                            || !(param.args[0] instanceof Float)) {
                        return;
                    }
                    float r = ((Float) param.args[0]).floatValue();
                    if (TL_IN_ICON_UPDATER.get()) {
                        int iw = sLastIconCropW;
                        long icNow = System.nanoTime();
                        if (iw > 16 && sCurIconSpanForCorner <= 0.28f && r > 1.0f) {
                            sLastIconCornerRatio = Math.max(0.04f, Math.min(0.50f, r / iw));
                            if (param.args.length >= 2 && param.args[1] instanceof Float) {
                                sLastIconCornerWeight = ((Float) param.args[1]).floatValue();
                            }
                            if (param.args.length >= 3 && param.args[2] instanceof Integer) {
                                sLastIconCornerVersion = ((Integer) param.args[2]).intValue();
                            }
                            sLastIconCornerNs = icNow;
                            sLastIconCaptureNs = icNow;
                        }
                        if (sIconClosingDown && iw > 16 && r > 1.0f && sCurIconSpanForCorner < 0.70f) {
                            float closeTargetRatio = Math.max(CLOSE_CORNER_FALLBACK_RATIO, sSysIconCornerRatio);
                            float outIconR = computeSmoothCloseCornerR(
                                    r, sCurIconSpanForCorner, iw,
                                    sIconCloseCornerR, sIconCloseCornerNs, icNow, closeTargetRatio);
                            sIconCloseCornerR = outIconR;
                            sIconCloseCornerNs = icNow;
                            if (outIconR - r > 0.25f) {
                                param.args[0] = Float.valueOf(outIconR);
                            }
                        }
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
                    SurfState st = getSurfState(sc);
                    if (st == null) return;
                    if (r <= 0.5f) {
                        boolean openingFallback = !st.seenFirstFrame
                                && (System.nanoTime() - sLastOpenSxNs) < 120_000_000L
                                && sLastOpenSx > 0.14f;
                        boolean openingWindow = FoldConfig.sIconSync && !st.isIconSurface
                                && st.dir >= 0f && ((st.prevSx > 0.08f && st.prevSx < 0.94f) || openingFallback);
                        if (!openingWindow) return;
                    }
                    boolean override = false;
                    float outR = r;
                    boolean overrideWeight = false;
                    float outW = 0f;
                    boolean overrideVer = false;
                    int outVer = 0;
                    boolean upgradeTo3Arg = false;
                    boolean inFloat = TL_IN_FLOAT_ANIM.get();
                    long nowNs = System.nanoTime();
                    boolean freshCorner = (nowNs - sLastIconCornerNs) < 700_000_000L;
                    synchronized (st) {
                        float rSx = (st.prevSx <= 0.08f && !st.seenFirstFrame && st.dir >= 0f
                                && (nowNs - sLastOpenSxNs) < 120_000_000L && sLastOpenSx > 0.14f)
                                ? sLastOpenSx : st.prevSx;
                        float p = Math.max(0f, Math.min(1f, (rSx - 0.14f) / 0.852f));
                        float endCornerP = Math.max(0.75f, FoldConfig.sOpenEndP);
                        boolean dragActive = sBreakOpenActive || sMotionPauseActive || TL_IN_TASK_SIM.get();
                        if (FoldConfig.sHotParallelFix && !st.isIconSurface && st.dir >= 0f
                                && !st.inNavpillSession && !dragActive
                                && rSx >= 0.9992f) {
                            override = true;
                            outR = 0f;
                            if (param.args.length >= 2 && param.args[1] instanceof Float) {
                                outW = 0f;
                                overrideWeight = true;
                            } else if (mPropsSetCorner3 != null) {
                                outW = 0f;
                                outVer = 0;
                                upgradeTo3Arg = true;
                            }
                            if (param.args.length >= 3 && param.args[2] instanceof Integer) {
                                outVer = 0;
                                overrideVer = true;
                            }
                        } else if (FoldConfig.sIconSync && !st.isIconSurface && st.dir >= 0f
                                && !st.suppressThisTransition
                                && !st.targetCrossOrientation && !st.isWidgetTarget
                                && !isActiveWidgetSession(true, nowNs)
                                && !st.inNavpillSession && !st.isFloatingDrop && !inFloat && !sZoomWindowPending
                                && ((Math.abs(st.targetRotChange) & 1) == 0)
                                && rSx > 0.08f && p < endCornerP) {
                            refreshSystemIconConfig(null);
                            float minDim = Math.min(sScreenW, sScreenH);
                            float baseW = (st.lastCropW > minDim * 0.10f && st.lastCropH > minDim * 0.10f)
                                    ? Math.min(st.lastCropW, st.lastCropH)
                                    : minDim;
                            float ratio = freshCorner
                                    ? sLastIconCornerRatio
                                    : (sSysIconCornerRatio > 0.0f ? sSysIconCornerRatio : 0.265f);
                            float targetR = baseW * ratio;
                            float targetW = freshCorner
                                    ? sLastIconCornerWeight
                                    : (sSysIconCornerWeight > 0.05f ? sSysIconCornerWeight : 0.99f);
                            float w0 = (param.args.length >= 2 && param.args[1] instanceof Float)
                                    ? ((Float) param.args[1]).floatValue()
                                    : 0.60f;
                            targetW = Math.max(w0, targetW);
                            float u;
                            float uW;
                            if (FoldMath.isLoaded()) {
                                float[] c3 = TL_CORNER_3ARG.get();
                                FoldMath.nativeComputeIconCornerSync(p, endCornerP, r, targetR, w0, targetW, c3);
                                if (Math.abs(targetR - r) > 0.5f) {
                                    outR = c3[0];
                                    override = true;
                                }
                                u = c3[2];
                                uW = 0f;
                                if (param.args.length >= 2 && param.args[1] instanceof Float) {
                                    outW = c3[1];
                                    overrideWeight = true;
                                } else if (override && mPropsSetCorner3 != null) {
                                    outW = c3[1];
                                    outVer = Math.max(1, freshCorner ? sLastIconCornerVersion : 1);
                                    upgradeTo3Arg = true;
                                }
                            } else {
                                float k = Math.max(0f, Math.min(1f, p / endCornerP));
                                float cosBase = (float) (0.5 * (1.0 + Math.cos(k * Math.PI)));
                                u = fastPow(cosBase, 0.72f);
                                if (Math.abs(targetR - r) > 0.5f) {
                                    outR = r + (targetR - r) * u;
                                    override = true;
                                }
                                uW = fastPow(u, 0.65f);
                                if (param.args.length >= 2 && param.args[1] instanceof Float) {
                                    outW = w0 + (targetW - w0) * uW;
                                    overrideWeight = true;
                                } else if (override && mPropsSetCorner3 != null) {
                                    outW = 0.60f + (targetW - 0.60f) * uW;
                                    outVer = Math.max(1, freshCorner ? sLastIconCornerVersion : 1);
                                    upgradeTo3Arg = true;
                                }
                            }
                            if (freshCorner && u > 0.15f && param.args.length >= 3 && param.args[2] instanceof Integer) {
                                int curVer = ((Integer) param.args[2]).intValue();
                                if (sLastIconCornerVersion > curVer) {
                                    outVer = sLastIconCornerVersion;
                                    overrideVer = true;
                                }
                            }
                            st.closeCornerNs = 0L;
                            st.closeCornerR = -1f;
                            st.closeCornerW = -1f;
                        } else if (FoldConfig.sIconSync && !st.isIconSurface && st.dir < 0f
                                && !st.suppressThisTransition
                                && !st.targetCrossOrientation && !st.isWidgetTarget
                                && !isActiveWidgetSession(false, nowNs)
                                && !st.inNavpillSession && !dragActive
                                && !st.isFloatingDrop && !inFloat && !sZoomWindowPending
                                && ((Math.abs(st.targetRotChange) & 1) == 0)
                                && rSx > 0.08f) {
                            refreshSystemIconConfig(null);
                            float minDim = Math.min(sScreenW, sScreenH);
                            float baseW = (st.lastCropW > minDim * 0.10f && st.lastCropH > minDim * 0.10f)
                                    ? Math.min(st.lastCropW, st.lastCropH)
                                    : minDim;
                            float closeTargetRatio = (freshCorner && sLastIconCornerRatio > 0.21f)
                                    ? sLastIconCornerRatio
                                    : Math.max(CLOSE_CORNER_FALLBACK_RATIO, sSysIconCornerRatio);
                            float w0 = (param.args.length >= 2 && param.args[1] instanceof Float)
                                    ? ((Float) param.args[1]).floatValue()
                                    : -1f;
                            float newR = computeSmoothCloseCornerR(
                                    r, rSx, baseW, st.closeCornerR, st.closeCornerNs, nowNs, closeTargetRatio);
                            if (w0 >= 0f) {
                                if (st.closeCornerNs == 0L || st.closeCornerW < 0f
                                        || (nowNs - st.closeCornerNs) > 220_000_000L) {
                                    st.closeCornerW = w0;
                                } else {
                                    float dtMs = Math.max(1f, Math.min(80f, (nowNs - st.closeCornerNs) / 1_000_000f));
                                    st.closeCornerW += (w0 - st.closeCornerW) * (dtMs / (dtMs + 36f));
                                }
                            }
                            st.closeCornerR = newR;
                            st.closeCornerNs = nowNs;
                            if (newR - r > 0.25f) {
                                outR = newR;
                                override = true;
                            }
                            if (w0 >= 0f && st.closeCornerW >= 0f
                                    && Math.abs(st.closeCornerW - w0) > 0.005f) {
                                outW = st.closeCornerW;
                                overrideWeight = true;
                            }
                        }
                    }
                    if (upgradeTo3Arg) {
                        float[] c3 = TL_CORNER_3ARG.get();
                        c3[0] = outR;
                        c3[1] = outW;
                        c3[2] = (float) outVer;
                        c3[3] = 1f;
                    }
                    if (override) {
                        param.args[0] = (outR == 0f) ? FLOAT_ZERO : Float.valueOf(outR);
                    }
                    if (overrideWeight) {
                        param.args[1] = (outW == 0f) ? FLOAT_ZERO : Float.valueOf(outW);
                    }
                    if (overrideVer) {
                        param.args[2] = (outVer == 0) ? INT_ZERO : Integer.valueOf(outVer);
                    }
                }

                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    if (!FoldConfig.sEnabled || TL_IN_CORNER_HOOK.get()) return;
                    float[] c3 = TL_CORNER_3ARG.get();
                    if (c3[3] < 0.5f) return;
                    c3[3] = 0f;
                    int caps = FoldMath.getDirectGuiCaps();
                    if (FoldMath.isLoaded() && (caps & (FoldMath.CAP_CORNER_EXT | FoldMath.CAP_CORNER)) != 0
                            && fMSurface != null) {
                        try {
                            Object obj = fMSurface.get(param.thisObject);
                            long txPtr = extractTxPtrFromProps(param.thisObject);
                            long scPtr = (obj instanceof SurfaceControl) ? extractScPtr((SurfaceControl) obj) : 0L;
                            if (txPtr != 0L && scPtr != 0L) {
                                int ver = Math.round(c3[2]);
                                int useExt = (caps & FoldMath.CAP_CORNER_EXT) != 0 ? 1 : 0;
                                if (FoldMath.nativeApplyDirectCorner(txPtr, scPtr, c3[0], c3[1], ver, useExt) > 0) {
                                    return;
                                }
                            }
                        } catch (Throwable ignored) {}
                    }
                    if (mPropsSetCorner3 == null) return;
                    TL_IN_CORNER_HOOK.set(BOOL_TRUE);
                    try {
                        invokePropsCorner3Fast(param.thisObject, c3[0], c3[1], Math.round(c3[2]));
                    } catch (Throwable ignored) {
                    } finally {
                        TL_IN_CORNER_HOOK.set(BOOL_FALSE);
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
                    SurfState st = getSurfState(sc);
                    if (st == null) return;

                    int origLeft = r.left;
                    int origTop = r.top;
                    int origW = r.width();
                    int origH = r.height();

                    float sx;
                    boolean seenFirst;
                    boolean skipCrop;
                    int rotChange;
                    boolean inFloat = TL_IN_FLOAT_ANIM.get();
                    boolean notifyReady = false;
                    long nowNs = System.nanoTime();
                    boolean widgetOpen = isActiveWidgetSession(true, nowNs);
                    synchronized (st) {
                        st.lastCropLeft = origLeft;
                        st.lastCropTop = origTop;
                        st.lastCropW = origW;
                        st.lastCropH = origH;
                        sx = st.prevSx;
                        seenFirst = st.seenFirstFrame;
                        rotChange = st.targetRotChange;
                        notifyReady = FoldConfig.sIconSync && st.dir >= 0f && !st.isIconSurface
                                && !st.suppressThisTransition && !st.targetCrossOrientation
                                && !st.isWidgetTarget && !widgetOpen
                                && !st.inNavpillSession && !st.isFloatingDrop && !inFloat
                                && !sZoomWindowPending && ((Math.abs(rotChange) & 1) == 0);
                        skipCrop = !notifyReady || origLeft > 40 || origW >= origH;
                    }
                    if (notifyReady && origW > 4 && origH > 4) {
                        noteOpenWinFrame(sc, origW, origH, sx, nowNs);
                        if ((origW > 4 && origH > 4) || sx > 0.58f) {
                            boolean freshWin = (st.winFadeStartNs <= 0L)
                                    || (nowNs - st.winLastCropNs) > 180_000_000L
                                    || (nowNs - st.winFadeStartNs) > 1_200_000_000L;
                            st.winLastCropNs = nowNs;
                            if (freshWin) {
                                st.winFadeStartNs = nowNs;
                                st.winVisibleStartNs = 0L;
                                st.winOpaqueNs = 0L;
                                st.winLastAlpha = 0f;
                                st.winAlphaSetNs = 0L;
                                st.winCloseAlpha = 1f;
                                st.winCloseAlphaNs = 0L;
                            }
                            long scPtr = extractScPtr(sc);
                            if (scPtr != 0L && FoldMath.isLoaded()) {
                                FoldMath.nativeRecordWinFade(scPtr, st.lastCx, st.lastCy, 1,
                                        st.winFadeStartNs, st.winVisibleStartNs, st.winOpaqueNs,
                                        st.winCloseAlpha, sx, nowNs);
                            }
                        }
                    }
                    float fallbackSx = ((nowNs - sLastOpenSxNs) < 120_000_000L && sLastOpenSx > 0.14f)
                            ? sLastOpenSx : 0.14f;
                    float cropSx = (sx <= 0.08f && !seenFirst && st.dir >= 0f) ? fallbackSx : sx;
                    if (skipCrop || cropSx <= 0.08f || cropSx >= 0.97f) {
                        return;
                    }

                    float p = Math.max(0f, Math.min(1f, (cropSx - 0.14f) / 0.852f));
                    float endMorphP = Math.max(0.78f, FoldConfig.sOpenEndP);
                    if (p >= endMorphP) {
                        return;
                    }

                    initRuntimeOnce();
                    if (sScreenW > sScreenH) return;
                    int fullH = Math.max(origH, Math.round(sScreenH));
                    int capH = computeIconSyncedCropH(p, origW, fullH);
                    if (capH > Math.round(sScreenW * 0.10f) && origH > capH) {
                        // Top-aligned crop matching RectTransformHelper's postTranslate(x, y): zero vertical shift
                        Rect tmp = TL_CROP_TMP.get();
                        tmp.set(origLeft, origTop, r.right, Math.min(r.bottom, origTop + capH));
                        synchronized (st) {
                            st.lastCropTop = tmp.top;
                            st.lastCropH = tmp.height();
                            st.capH = tmp.height();
                            st.capNs = nowNs;
                        }
                        param.args[0] = tmp;
                    }
                }
            });

            OplusLauncherPerfHooks.install(cl);
            LaunchLatencyBooster.install(cl);
            ParallelLaunchUnlocker.install(cl);

            XposedBridge.log(TAG + ": Hooked v1.0.7 SmoothCore + RustFrame"
                    + (fMSurface == null ? " [WARN: mSurface=null]" : ""));
            Handler h = getMainHandler();
            if (h != null) {
                h.postDelayed(new Runnable() {
                    @Override public void run() {
                        initRuntimeOnce();
                        LaunchLatencyBooster.refreshThreadPrioritiesAsync();
                    }
                }, 600L);
            }
        } catch (Throwable t) {
            XposedBridge.log(TAG + ": Hook err: " + t.getMessage());
        }
    }

    private static int computeIconSyncedCropH(float p, int width, int fullH) {
        if (FoldMath.isLoaded()) {
            return FoldMath.nativeComputeIconCropH(p, width, fullH, FoldConfig.sOpenEndP);
        }
        if (width <= 0 || fullH <= width) return fullH;
        int iconBoxH = Math.round(width * 1.12f);
        float endMorphP = Math.max(0.78f, FoldConfig.sOpenEndP);
        if (p <= 0.06f) return Math.min(fullH, iconBoxH);
        if (p >= endMorphP) return fullH;
        float u = (p - 0.06f) / Math.max(0.20f, endMorphP - 0.06f);
        float smooth = u * u * (3f - 2f * u);
        float ease = fastPow(u, 1.15f) * (0.85f + 0.15f * smooth);
        return Math.min(fullH, Math.round(iconBoxH + (fullH - iconBoxH) * ease));
    }

    private static float computeOpenRamp(long startNs, long nowNs) {
        if (startNs <= 0L || nowNs <= startNs) return 0.14f;
        float rampMs = 95f / Math.max(0.25f, FoldConfig.sAnimRate);
        float t = Math.min(1f, (nowNs - startNs) / (rampMs * 1_000_000f));
        float smooth = t * t * (3f - 2f * t);
        return 0.14f + 0.86f * smooth;
    }

    private static void seedSurfaceMetadata(
            SurfaceControl sc, int rotChange, int bw, int bh, Rect clipRect,
            boolean crossOrient, boolean setSuppress, boolean suppress) {
        if (sc == null) return;
        SurfState st = getOrCreateSurfState(sc, 0f, 0f, false);
        synchronized (st) {
            if (rotChange != 0 || st.targetRotChange == 0) {
                st.targetRotChange = rotChange;
            }
            if (bw > 0 && bh > 0) {
                st.targetBoundsW = bw;
                st.targetBoundsH = bh;
            }
            if (!st.metaSeeded) {
                st.targetCrossOrientation = crossOrient;
            } else if (crossOrient) {
                st.targetCrossOrientation = true;
            }
            st.metaSeeded = true;
            if (clipRect != null && !clipRect.isEmpty() && !st.isIconSurface) {
                st.lastCropLeft = clipRect.left;
                st.lastCropTop = clipRect.top;
                st.lastCropW = clipRect.width();
                st.lastCropH = clipRect.height();
            }
            if (setSuppress && !st.isIconSurface) {
                st.suppressThisTransition = suppress;
            }
        }
    }

    private static void seedTargetsCropOnly(Object[] targets, Rect clipRect) {
        if (targets == null || clipRect == null || clipRect.isEmpty() || fTargetLeash == null) return;
        int cl = clipRect.left;
        int ct = clipRect.top;
        int cw = clipRect.width();
        int ch = clipRect.height();
        for (int i = 0; i < targets.length; i++) {
            Object t = targets[i];
            if (t == null) continue;
            try {
                Object l = fTargetLeash.get(t);
                if (!(l instanceof SurfaceControl)) continue;
                SurfState st = getSurfState((SurfaceControl) l);
                if (st == null || st.isIconSurface) continue;
                synchronized (st) {
                    st.lastCropLeft = cl;
                    st.lastCropTop = ct;
                    st.lastCropW = cw;
                    st.lastCropH = ch;
                }
            } catch (Throwable ignored) {}
        }
    }

    private static boolean isBoundsCrossScreen(Rect b, boolean screenIsPort, boolean screenIsLand) {
        if (b == null || b.isEmpty()) return false;
        int w = b.width();
        int h = b.height();
        if (w <= 0 || h <= 0) return false;
        return (screenIsPort && w > Math.round(h * 1.2f))
                || (screenIsLand && h > Math.round(w * 1.2f));
    }

    private static boolean isWinCfgCrossScreen(Object wc, boolean screenIsPort, boolean screenIsLand) {
        if (wc == null) return false;
        try {
            if (!sWinCfgMethodsProbed) {
                sWinCfgMethodsProbed = true;
                Class<?> wcCls = wc.getClass();
                mWinCfgGetBounds = findNoArgMethod(wcCls, "getBounds");
                mWinCfgGetRotation = findNoArgMethod(wcCls, "getRotation");
            }
            if (mWinCfgGetBounds != null) {
                Object b = mWinCfgGetBounds.invoke(wc);
                if (b instanceof Rect && isBoundsCrossScreen((Rect) b, screenIsPort, screenIsLand)) {
                    return true;
                }
            }
            if (mWinCfgGetRotation != null) {
                Object r = mWinCfgGetRotation.invoke(wc);
                if (r instanceof Integer) {
                    int wcRot = ((Integer) r).intValue();
                    if (wcRot >= 0 && ((Math.abs(wcRot - sDisplayRot) & 1) == 1)) {
                        return true;
                    }
                }
            }
        } catch (Throwable ignored) {}
        return false;
    }

    /**
     * Detects landscape/portrait orientation mismatches including FixedRotation tasks where
     * RemoteAnimationTarget leash bounds and rotationChange remain 0 until display rotation completes.
     */
    private static boolean detectTargetCrossOrientation(Object t, int rotChange, int bw, int bh) {
        if ((Math.abs(rotChange) & 1) == 1) return true;
        boolean screenIsPort = sScreenH > sScreenW * 1.2f;
        boolean screenIsLand = sScreenW > sScreenH * 1.2f;
        if (!screenIsPort && !screenIsLand) return false;

        if (bw > 0 && bh > 0 && ((screenIsPort && bw > Math.round(bh * 1.2f))
                || (screenIsLand && bh > Math.round(bw * 1.2f)))) {
            return true;
        }
        try {
            if (fTargetScreenBounds != null) {
                Object sb = fTargetScreenBounds.get(t);
                if (sb instanceof Rect && isBoundsCrossScreen((Rect) sb, screenIsPort, screenIsLand)) {
                    return true;
                }
            }
            if (fTargetSourceBounds != null) {
                Object scb = fTargetSourceBounds.get(t);
                if (scb instanceof Rect && isBoundsCrossScreen((Rect) scb, screenIsPort, screenIsLand)) {
                    return true;
                }
            }
            if (fTargetWinCfg != null) {
                if (isWinCfgCrossScreen(fTargetWinCfg.get(t), screenIsPort, screenIsLand)) {
                    return true;
                }
            }
            if (fTargetTaskInfo != null) {
                Object ti = fTargetTaskInfo.get(t);
                if (ti != null) {
                    if (!sTaskFieldsProbed) {
                        sTaskFieldsProbed = true;
                        Class<?> tiCls = ti.getClass();
                        fTaskTopActInfo = findFieldInHierarchy(tiCls, "topActivityInfo");
                        fTaskCfg = findFieldInHierarchy(tiCls, "configuration");
                    }
                    if (fTaskTopActInfo != null) {
                        Object ai = fTaskTopActInfo.get(ti);
                        if (ai != null) {
                            if (fActScreenOrient == null) {
                                fActScreenOrient = findFieldInHierarchy(ai.getClass(), "screenOrientation");
                            }
                            if (fActScreenOrient != null) {
                                int so = fActScreenOrient.getInt(ai);
                                // 0=LANDSCAPE, 6=SENSOR_LANDSCAPE, 8=REVERSE_LANDSCAPE, 11=USER_LANDSCAPE
                                // 1=PORTRAIT, 7=SENSOR_PORTRAIT, 9=REVERSE_PORTRAIT, 12=USER_PORTRAIT
                                boolean reqLand = (so == 0 || so == 6 || so == 8 || so == 11);
                                boolean reqPort = (so == 1 || so == 7 || so == 9 || so == 12);
                                if ((screenIsPort && reqLand) || (screenIsLand && reqPort)) {
                                    return true;
                                }
                            }
                        }
                    }
                    if (fTaskCfg != null) {
                        Object cfg = fTaskCfg.get(ti);
                        if (cfg != null) {
                            if (fCfgOrient == null) {
                                fCfgOrient = findFieldInHierarchy(cfg.getClass(), "orientation");
                            }
                            if (fCfgOrient != null) {
                                int co = fCfgOrient.getInt(cfg); // 2=LANDSCAPE, 1=PORTRAIT
                                if ((screenIsPort && co == 2) || (screenIsLand && co == 1)) {
                                    return true;
                                }
                            }
                            if (fCfgWinCfg == null) {
                                fCfgWinCfg = findFieldInHierarchy(cfg.getClass(), "windowConfiguration");
                            }
                            if (fCfgWinCfg != null && isWinCfgCrossScreen(
                                    fCfgWinCfg.get(cfg), screenIsPort, screenIsLand)) {
                                return true;
                            }
                        }
                    }
                }
            }
        } catch (Throwable ignored) {}
        return false;
    }

    private static void seedSingleTarget(
            Object t, Rect clipRect, boolean setSuppress, boolean suppress, int rotOverride) {
        if (t == null) return;
        try {
            if (!sTargetFieldsProbed) {
                Class<?> tc = t.getClass();
                fTargetLeash = findFieldInHierarchy(tc, "leash");
                fTargetTaskLeash2 = findFieldInHierarchy(tc, "taskLeash");
                fTargetRotChange = findFieldInHierarchy(tc, "rotationChange");
                fTargetLocalBounds = findFieldInHierarchy(tc, "localBounds");
                fTargetScreenBounds = findFieldInHierarchy(tc, "screenSpaceBounds");
                fTargetSourceBounds = findFieldInHierarchy(tc, "sourceContainerBounds");
                fTargetTaskInfo = findFieldInHierarchy(tc, "taskInfo");
                fTargetWinCfg = findFieldInHierarchy(tc, "windowConfiguration");
                sTargetFieldsProbed = true;
            }

            SurfaceControl mainSc = null;
            if (fTargetLeash != null) {
                Object l = fTargetLeash.get(t);
                if (l instanceof SurfaceControl) mainSc = (SurfaceControl) l;
            }
            SurfaceControl taskSc = null;
            if (fTargetTaskLeash2 != null) {
                Object tl = fTargetTaskLeash2.get(t);
                if (tl instanceof SurfaceControl && tl != mainSc) taskSc = (SurfaceControl) tl;
            }
            if (mainSc == null && taskSc == null) return;

            if (!setSuppress && mainSc != null) {
                SurfState fastSt = getSurfState(mainSc);
                if (fastSt != null) {
                    boolean alreadySeeded;
                    synchronized (fastSt) {
                        alreadySeeded = fastSt.metaSeeded
                                && (rotOverride == 0 || fastSt.targetRotChange != 0);
                        if (alreadySeeded && clipRect != null && !clipRect.isEmpty() && !fastSt.isIconSurface) {
                            fastSt.lastCropLeft = clipRect.left;
                            fastSt.lastCropTop = clipRect.top;
                            fastSt.lastCropW = clipRect.width();
                            fastSt.lastCropH = clipRect.height();
                        }
                    }
                    if (alreadySeeded) {
                        if (taskSc == null) return;
                        SurfState fastTaskSt = getSurfState(taskSc);
                        if (fastTaskSt != null) {
                            boolean taskSeeded;
                            synchronized (fastTaskSt) {
                                taskSeeded = fastTaskSt.metaSeeded
                                        && (rotOverride == 0 || fastTaskSt.targetRotChange != 0);
                                if (taskSeeded && clipRect != null && !clipRect.isEmpty() && !fastTaskSt.isIconSurface) {
                                    fastTaskSt.lastCropLeft = clipRect.left;
                                    fastTaskSt.lastCropTop = clipRect.top;
                                    fastTaskSt.lastCropW = clipRect.width();
                                    fastTaskSt.lastCropH = clipRect.height();
                                }
                            }
                            if (taskSeeded) return;
                        }
                    }
                }
            }

            int rotChange = 0;
            if (fTargetRotChange != null) {
                try { rotChange = fTargetRotChange.getInt(t); } catch (Throwable ignored) {}
            }
            if (rotChange == 0 && rotOverride != 0) {
                rotChange = rotOverride;
            }
            int bw = 0, bh = 0;
            try {
                Rect srcB = null;
                if (fTargetLocalBounds != null) {
                    Object lb = fTargetLocalBounds.get(t);
                    if (lb instanceof Rect && !((Rect) lb).isEmpty()) srcB = (Rect) lb;
                }
                if (srcB == null && fTargetScreenBounds != null) {
                    Object sb = fTargetScreenBounds.get(t);
                    if (sb instanceof Rect && !((Rect) sb).isEmpty()) srcB = (Rect) sb;
                }
                if (srcB == null && fTargetSourceBounds != null) {
                    Object scb = fTargetSourceBounds.get(t);
                    if (scb instanceof Rect && !((Rect) scb).isEmpty()) srcB = (Rect) scb;
                }
                if (srcB != null) {
                    bw = srcB.width();
                    bh = srcB.height();
                }
            } catch (Throwable ignored) {}

            boolean crossOrient = detectTargetCrossOrientation(t, rotChange, bw, bh);

            if (mainSc != null) {
                seedSurfaceMetadata(mainSc, rotChange, bw, bh, clipRect, crossOrient, setSuppress, suppress);
            }
            if (taskSc != null) {
                seedSurfaceMetadata(taskSc, rotChange, bw, bh, clipRect, crossOrient, setSuppress, suppress);
            }
        } catch (Throwable ignored) {}
    }

    private static void seedTargetsArray(
            Object[] targets, Rect clipRect, boolean setSuppress, boolean suppress, int rotOverride) {
        if (targets == null) return;
        for (int i = 0; i < targets.length; i++) {
            if (targets[i] != null) {
                seedSingleTarget(targets[i], clipRect, setSuppress, suppress, rotOverride);
            }
        }
    }

    private static void seedTargetsFromContainer(
            Object remoteAnimTargets, Rect clipRect, boolean setSuppress, boolean suppress, int rotOverride) {
        if (remoteAnimTargets == null) return;
        try {
            if (fTargetsApps == null) {
                fTargetsApps = findFieldInHierarchy(remoteAnimTargets.getClass(), "apps");
            }
            if (fTargetsUnfiltered == null) {
                fTargetsUnfiltered = findFieldInHierarchy(remoteAnimTargets.getClass(), "unfilteredApps");
            }
            if (fTargetsApps != null) {
                Object arr = fTargetsApps.get(remoteAnimTargets);
                if (arr instanceof Object[]) {
                    seedTargetsArray((Object[]) arr, clipRect, setSuppress, suppress, rotOverride);
                }
            }
            if (fTargetsUnfiltered != null) {
                Object uarr = fTargetsUnfiltered.get(remoteAnimTargets);
                if (uarr instanceof Object[]) {
                    seedTargetsArray((Object[]) uarr, clipRect, setSuppress, suppress, rotOverride);
                }
            }
        } catch (Throwable ignored) {}
    }

    private static void markSuppressOnTargets(Object remoteAnimTargets, boolean suppress) {
        seedTargetsFromContainer(remoteAnimTargets, null, true, suppress, 0);
    }

    private static Method findNoArgMethod(Class<?> cls, String name) {
        if (cls == null || name == null) return null;
        try {
            Method m = cls.getMethod(name);
            m.setAccessible(true);
            return m;
        } catch (Throwable ignored) {}
        Class<?> c = cls;
        while (c != null) {
            try {
                Method m = c.getDeclaredMethod(name);
                m.setAccessible(true);
                return m;
            } catch (Throwable ignored) {
                c = c.getSuperclass();
            }
        }
        return null;
    }

    private static void seedWidgetOnSurface(SurfaceControl targetSc, boolean isWidget, float closeEndSx) {
        if (targetSc == null) return;
        SurfState st = getOrCreateSurfState(targetSc, 1f, 0f, false);
        synchronized (st) {
            if (!st.isIconSurface) {
                st.isWidgetTarget = isWidget;
                st.targetCloseEndSx = closeEndSx;
                st.widgetTargetFresh = isWidget;
            }
        }
    }

    private static void seedWidgetOnTarget(Object t, boolean isWidget, float closeEndSx) {
        if (t == null) return;
        try {
            if (fTargetLeash == null) {
                fTargetLeash = findFieldInHierarchy(t.getClass(), "leash");
            }
            if (fTargetTaskLeash2 == null) {
                fTargetTaskLeash2 = findFieldInHierarchy(t.getClass(), "taskLeash");
            }
            SurfaceControl sc = (fTargetLeash != null && fTargetLeash.get(t) instanceof SurfaceControl)
                    ? (SurfaceControl) fTargetLeash.get(t) : null;
            SurfaceControl tsc = (fTargetTaskLeash2 != null && fTargetTaskLeash2.get(t) instanceof SurfaceControl)
                    ? (SurfaceControl) fTargetTaskLeash2.get(t) : null;
            seedWidgetOnSurface(sc, isWidget, closeEndSx);
            if (tsc != sc) {
                seedWidgetOnSurface(tsc, isWidget, closeEndSx);
            }
        } catch (Throwable ignored) {}
    }

    private static void seedTargetsWidgetInfo(
            Object remoteAnimTargets, boolean isWidget, float closeEndSx) {
        if (remoteAnimTargets == null) return;
        try {
            if (fTargetsApps == null) {
                fTargetsApps = findFieldInHierarchy(remoteAnimTargets.getClass(), "apps");
            }
            if (fTargetsUnfiltered == null) {
                fTargetsUnfiltered = findFieldInHierarchy(remoteAnimTargets.getClass(), "unfilteredApps");
            }
            Object[] arr = (fTargetsApps != null && fTargetsApps.get(remoteAnimTargets) instanceof Object[])
                    ? (Object[]) fTargetsApps.get(remoteAnimTargets) : null;
            Object[] uarr = (fTargetsUnfiltered != null && fTargetsUnfiltered.get(remoteAnimTargets) instanceof Object[])
                    ? (Object[]) fTargetsUnfiltered.get(remoteAnimTargets) : null;
            Object[][] lists = new Object[][]{arr, uarr};
            for (int li = 0; li < lists.length; li++) {
                Object[] list = lists[li];
                if (list == null) continue;
                for (int i = 0; i < list.length; i++) {
                    if (list[i] != null) {
                        seedWidgetOnTarget(list[i], isWidget, closeEndSx);
                    }
                }
            }
        } catch (Throwable ignored) {}
    }

    private static void seedSurfaceDir(SurfaceControl targetSc, float dir) {
        if (targetSc == null) return;
        SurfState st = getOrCreateSurfState(targetSc, (dir < 0f) ? 1f : 0f, dir, true);
        synchronized (st) {
            if (!st.isIconSurface) {
                st.dir = dir;
            }
        }
    }

    private static void seedTargetsDir(Object remoteAnimTargets, float dir) {
        if (remoteAnimTargets == null) return;
        try {
            if (fTargetsApps == null) {
                fTargetsApps = findFieldInHierarchy(remoteAnimTargets.getClass(), "apps");
            }
            if (fTargetsUnfiltered == null) {
                fTargetsUnfiltered = findFieldInHierarchy(remoteAnimTargets.getClass(), "unfilteredApps");
            }
            Object[] arr = (fTargetsApps != null && fTargetsApps.get(remoteAnimTargets) instanceof Object[])
                    ? (Object[]) fTargetsApps.get(remoteAnimTargets) : null;
            Object[] uarr = (fTargetsUnfiltered != null && fTargetsUnfiltered.get(remoteAnimTargets) instanceof Object[])
                    ? (Object[]) fTargetsUnfiltered.get(remoteAnimTargets) : null;
            Object[][] lists = new Object[][]{arr, uarr};
            for (int li = 0; li < lists.length; li++) {
                Object[] list = lists[li];
                if (list == null) continue;
                for (int i = 0; i < list.length; i++) {
                    Object t = list[i];
                    if (t == null) continue;
                    if (fTargetLeash == null) fTargetLeash = findFieldInHierarchy(t.getClass(), "leash");
                    if (fTargetTaskLeash2 == null) fTargetTaskLeash2 = findFieldInHierarchy(t.getClass(), "taskLeash");
                    SurfaceControl sc = (fTargetLeash != null && fTargetLeash.get(t) instanceof SurfaceControl)
                            ? (SurfaceControl) fTargetLeash.get(t) : null;
                    SurfaceControl tsc = (fTargetTaskLeash2 != null && fTargetTaskLeash2.get(t) instanceof SurfaceControl)
                            ? (SurfaceControl) fTargetTaskLeash2.get(t) : null;
                    seedSurfaceDir(sc, dir);
                    if (tsc != sc) seedSurfaceDir(tsc, dir);
                }
            }
        } catch (Throwable ignored) {}
    }

    private static void seedTargetsMetadata(Object remoteAnimTargets, Rect clipRect, int rotOverride) {
        seedTargetsFromContainer(remoteAnimTargets, clipRect, false, false, rotOverride);
    }

    private static void hookRecentsAndZoomGuards(ClassLoader cl) {
        // 0) Seed target bounds, rotationChange, and mClipRect BEFORE setMatrix runs in RectTransformHelper
        try {
            Class<?> rthCls = cl.loadClass("com.android.quickstep.util.animation.RectTransformHelper");
            fRthClipRectField = findFieldInHierarchy(rthCls, "mClipRect");
            XposedBridge.hookAllMethods(rthCls, "applySurfaceParams", new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    if (param.args != null && param.args.length >= 2 && param.args[1] instanceof Object[]) {
                        Object[] targets = (Object[]) param.args[1];
                        TL_CURRENT_RTH_TARGETS.set(targets);
                        Rect clip = null;
                        try {
                            if (fRthClipRectField != null && param.thisObject != null) {
                                Object c = fRthClipRectField.get(param.thisObject);
                                if (c instanceof Rect) clip = (Rect) c;
                            }
                        } catch (Throwable ignored) {}
                        seedTargetsArray(targets, clip, false, false, 0);
                    }
                }

                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    TL_CURRENT_RTH_TARGETS.set(null);
                }
            });
            XposedBridge.hookAllMethods(rthCls, "updateWindowCropRect", new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    Object[] targets = TL_CURRENT_RTH_TARGETS.get();
                    if (targets == null || fRthClipRectField == null || param.thisObject == null) return;
                    try {
                        Object c = fRthClipRectField.get(param.thisObject);
                        if (c instanceof Rect) {
                            seedTargetsCropOnly(targets, (Rect) c);
                        }
                    } catch (Throwable ignored) {}
                }
            });
        } catch (Throwable ignored) {}

        // 0b) Seed QuickstepTransitionManager$9 spring frames ONCE per animator instance BEFORE setMatrix
        try {
            Class<?> qtm9Cls = cl.loadClass("com.android.launcher3.QuickstepTransitionManager$9");
            fQtm9Targets = findFieldInHierarchy(qtm9Cls, "val$targets");
            fQtm9Crop = findFieldInHierarchy(qtm9Cls, "val$crop");
            fQtm9RotChange = findFieldInHierarchy(qtm9Cls, "val$rotationChange");
            XposedBridge.hookAllMethods(qtm9Cls, "onUpdate", new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    Object self = param.thisObject;
                    if (self == null) return;
                    if (sQtm9Ring.containsOrAdd(self)) return;
                    try {
                        Object targets = (fQtm9Targets != null) ? fQtm9Targets.get(self) : null;
                        Rect crop = (fQtm9Crop != null && fQtm9Crop.get(self) instanceof Rect)
                                ? (Rect) fQtm9Crop.get(self) : null;
                        int rot = 0;
                        if (fQtm9RotChange != null) {
                            try { rot = fQtm9RotChange.getInt(self); } catch (Throwable ignored) {}
                        }
                        if (targets != null) {
                            seedTargetsMetadata(targets, crop, rot);
                        }
                    } catch (Throwable ignored) {}
                }
            });
        } catch (Throwable ignored) {}

        // 1) Distinguish Recent Apps card launches (suppress) from Workspace/Dock/Parallel icon launches & close anims
        XC_MethodHook recentsLaunchHook = new XC_MethodHook() {
            @Override
            protected void beforeHookedMethod(MethodHookParam param) {
                sLastRecentsLaunchNs = System.nanoTime();
                markOpenLaunchStarted();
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
                if (param.args == null || param.args.length < 1) return;
                boolean isTaskView = param.args[0] != null
                        && param.args[0].getClass().getName().endsWith("TaskView");
                if (isTaskView) {
                    sLastRecentsLaunchNs = System.nanoTime();
                    markOpenLaunchStarted();
                } else {
                    sLastIconLaunchNs = System.nanoTime();
                    markOpenLaunchStarted();
                    sSwipeGestureActive = false;
                    sBreakOpenActive = false;
                    sMotionPauseActive = false;
                    sZoomWindowPending = false;
                }
                View targetView = null;
                RectF targetRect = null;
                for (int i = 0; i < param.args.length; i++) {
                    Object a = param.args[i];
                    if (a instanceof View && targetView == null) {
                        targetView = (View) a;
                    } else if (a instanceof RectF && targetRect == null) {
                        targetRect = (RectF) a;
                    }
                }
                boolean isW = (targetView != null) && isWidgetView(targetView);
                float openEndSx = 0.14f;
                long nowNs = System.nanoTime();
                if (!isTaskView) {
                    if (isW) {
                        initRuntimeOnce();
                        float sw = Math.max(1f, sScreenW);
                        float vw = (targetRect != null && targetRect.width() > 1f)
                                ? targetRect.width()
                                : getWidgetWidthPx(targetView);
                        if (vw > 1f) {
                            openEndSx = Math.max(0.20f, Math.min(0.88f, vw / sw));
                        } else {
                            openEndSx = (sActiveWidgetOpenEndSx > 0.18f && (nowNs - sWidgetOpenSetNs) < 1_500_000_000L)
                                    ? sActiveWidgetOpenEndSx : 0.42f;
                        }
                        sActiveWidgetOpenEndSx = openEndSx;
                        sWidgetOpenSetNs = nowNs;
                    } else if (sPreStartIsWidget && (nowNs - sWidgetOpenSetNs) < 1_500_000_000L
                            && sActiveWidgetOpenEndSx > 0.18f) {
                        isW = true;
                        openEndSx = sActiveWidgetOpenEndSx;
                    } else {
                        clearActiveWidgetSession();
                    }
                }
                for (int i = 0; i < param.args.length; i++) {
                    if (param.args[i] != null && param.args[i].getClass().getName().endsWith("RemoteAnimationTargets")) {
                        markSuppressOnTargets(param.args[i], isTaskView);
                        seedTargetsWidgetInfo(param.args[i], isW, openEndSx);
                        if (!isTaskView) {
                            seedTargetsDir(param.args[i], 1f);
                        }
                    }
                }
            }
        };
        XC_MethodHook closeAnimTargetsHook = new XC_MethodHook() {
            @Override
            protected void beforeHookedMethod(MethodHookParam param) {
                if (param.args == null) return;
                sZoomWindowPending = false;
                beginCloseSession(null);
                View targetView = null;
                RectF targetRect = null;
                Object targetsObj = null;
                for (int i = 0; i < param.args.length; i++) {
                    Object a = param.args[i];
                    if (a == null) continue;
                    String clsName = a.getClass().getName();
                    if (clsName.endsWith("RemoteAnimationTargets")) {
                        targetsObj = a;
                        markSuppressOnTargets(a, false);
                    } else if (clsName.endsWith("MultiAnimatorSet")) {
                        sActiveCloseMultiSet = new WeakReference<Object>(a);
                    } else if (a instanceof View) {
                        targetView = (View) a;
                    } else if (a instanceof RectF) {
                        targetRect = (RectF) a;
                    }
                }
                if (targetsObj != null) {
                    boolean isW = (targetView != null) && isWidgetView(targetView);
                    float endSx = 0.14f;
                    if (isW) {
                        initRuntimeOnce();
                        float sw = Math.max(1f, sScreenW);
                        float vw = (targetRect != null && targetRect.width() > 1f)
                                ? targetRect.width()
                                : getWidgetWidthPx(targetView);
                        if (vw > 1f) {
                            endSx = Math.max(0.20f, Math.min(0.88f, vw / sw));
                        } else {
                            endSx = 0.44f;
                        }
                        sActiveWidgetCloseEndSx = endSx;
                        sWidgetCloseSetNs = System.nanoTime();
                    } else {
                        sActiveWidgetCloseEndSx = 0.14f;
                        sWidgetCloseSetNs = 0L;
                    }
                    seedTargetsWidgetInfo(targetsObj, isW, endSx);
                    seedTargetsDir(targetsObj, -1f);
                }
            }
        };
        XC_MethodHook seedTargetsOnlyHook = new XC_MethodHook() {
            @Override
            protected void beforeHookedMethod(MethodHookParam param) {
                if (param.args == null) return;
                sLastIconLaunchNs = System.nanoTime();
                markOpenLaunchStarted();
                sZoomWindowPending = false;
                View targetView = null;
                for (int i = 0; i < param.args.length; i++) {
                    if (param.args[i] instanceof View && targetView == null) {
                        targetView = (View) param.args[i];
                    }
                }
                long nowNs = System.nanoTime();
                boolean isW = (targetView != null && isWidgetView(targetView));
                float openEndSx = 0.14f;
                if (isW) {
                    initRuntimeOnce();
                    float vw = getWidgetWidthPx(targetView);
                    openEndSx = (vw > 1f) ? Math.max(0.20f, Math.min(0.88f, vw / Math.max(1f, sScreenW))) : 0.42f;
                    sActiveWidgetOpenEndSx = openEndSx;
                    sWidgetOpenSetNs = nowNs;
                } else if (targetView != null) {
                    clearActiveWidgetSession();
                } else if (sPreStartIsWidget && sActiveWidgetOpenEndSx > 0.18f
                        && (nowNs - sWidgetOpenSetNs) < 1_500_000_000L) {
                    isW = true;
                    openEndSx = sActiveWidgetOpenEndSx;
                }
                for (int i = 0; i < param.args.length; i++) {
                    if (param.args[i] != null && param.args[i].getClass().getName().endsWith("RemoteAnimationTargets")) {
                        seedTargetsMetadata(param.args[i], null, 0);
                        seedTargetsWidgetInfo(param.args[i], isW, openEndSx);
                        seedTargetsDir(param.args[i], 1f);
                    }
                }
            }
        };
        try {
            Class<?> c1 = cl.loadClass("com.android.launcher3.OplusQuickstepTransitionManagerImpl");
            XposedBridge.hookAllMethods(c1, "composeRecentsLaunchAnimator", recentsLaunchHook);
            XposedBridge.hookAllMethods(c1, "startAppCloseAnimator", closeAnimTargetsHook);
            XposedBridge.hookAllMethods(c1, "startIconLaunchAnimator", seedTargetsOnlyHook);
        } catch (Throwable ignored) {}
        try {
            Class<?> c2 = cl.loadClass("com.android.launcher3.QuickstepTransitionManager");
            XposedBridge.hookAllMethods(c2, "composeRecentsLaunchAnimator", recentsLaunchHook);
            XposedBridge.hookAllMethods(c2, "startAppCloseAnimator", closeAnimTargetsHook);
            XposedBridge.hookAllMethods(c2, "startIconLaunchAnimator", seedTargetsOnlyHook);
        } catch (Throwable ignored) {}
        try {
            Class<?> h1 = cl.loadClass("com.android.launcher3.anim.OplusLauncherAppTransitionHelper");
            XposedBridge.hookAllMethods(h1, "startAppLaunchWindowAnim", iconOrTaskLaunchHook);
            XposedBridge.hookAllMethods(h1, "updateAppLaunchWindowAnim", iconOrTaskLaunchHook);
            XposedBridge.hookAllMethods(h1, "startTaskViewLaunchWindowAnim", recentsLaunchHook);
            XposedBridge.hookAllMethods(h1, "startAppCloseWindowAnim", closeAnimTargetsHook);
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
                    beginCloseSession(null);
                    abortColdLaunchIfSuperseded();

                    if (param.args == null) return;
                    Object factory = (param.args.length >= 3) ? param.args[2] : null;
                    Object closingTarget = (param.args.length >= 4) ? param.args[3] : null;
                    if (factory == null) return;
                    try {
                        initRuntimeOnce();
                        Method mGetWsView = findNoArgMethod(factory.getClass(), "getWorkspaceView");
                        Method mGetWinRect = findNoArgMethod(factory.getClass(), "getWindowTargetRect");
                        Method mIsW = findNoArgMethod(factory.getClass(), "isWidget");

                        View targetView = null;
                        if (mGetWsView != null) {
                            Object vo = mGetWsView.invoke(factory);
                            if (vo instanceof View) {
                                targetView = (View) vo;
                            }
                        }
                        RectF targetRect = null;
                        if (mGetWinRect != null) {
                            Object ro = mGetWinRect.invoke(factory);
                            if (ro instanceof RectF) targetRect = (RectF) ro;
                        }
                        boolean factoryIsW = false;
                        if (mIsW != null) {
                            factoryIsW = Boolean.TRUE.equals(mIsW.invoke(factory));
                        }
                        boolean viewIsW = (targetView != null) && isWidgetView(targetView);
                        boolean isW = factoryIsW || viewIsW;

                        float endSx = 0.14f;
                        if (isW) {
                            float sw = Math.max(1f, sScreenW);
                            float vw = (targetRect != null && targetRect.width() > 1f)
                                    ? targetRect.width()
                                    : (targetView != null ? (float) targetView.getWidth() : 0f);
                            endSx = (vw > 1f) ? Math.max(0.14f, Math.min(0.88f, vw / sw)) : 0.44f;
                            sActiveWidgetCloseEndSx = endSx;
                            sWidgetCloseSetNs = System.nanoTime();
                        } else {
                            sActiveWidgetCloseEndSx = 0.14f;
                            sWidgetCloseSetNs = 0L;
                        }

                        if (closingTarget != null) {
                            seedWidgetOnTarget(closingTarget, isW, endSx);
                        }
                        if (param.thisObject != null) {
                            if (mGetRemoteTargetHandles == null) {
                                mGetRemoteTargetHandles = findNoArgMethod(param.thisObject.getClass(), "getRemoteTargetHandles");
                            }
                            if (mGetRemoteTargetHandles != null) {
                                Object handlesObj = mGetRemoteTargetHandles.invoke(param.thisObject);
                                if (handlesObj instanceof Object[]) {
                                    Object[] handles = (Object[]) handlesObj;
                                    for (int i = 0; i < handles.length; i++) {
                                        Object h = handles[i];
                                        if (h == null) continue;
                                        if (mHandleGetTransformParams == null) {
                                            mHandleGetTransformParams = findNoArgMethod(h.getClass(), "getTransformParams");
                                        }
                                        Object tp = (mHandleGetTransformParams != null) ? mHandleGetTransformParams.invoke(h) : null;
                                        if (tp == null) continue;
                                        if (mTransformGetTargetSet == null) {
                                            mTransformGetTargetSet = findNoArgMethod(tp.getClass(), "getTargetSet");
                                        }
                                        Object ts = (mTransformGetTargetSet != null) ? mTransformGetTargetSet.invoke(tp) : null;
                                        if (ts != null) {
                                            seedTargetsWidgetInfo(ts, isW, endSx);
                                        }
                                    }
                                }
                            }
                        }
                    } catch (Throwable ignored) {}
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
                    sZoomWindowPending = false;
                    abortColdLaunchIfSuperseded();
                }
            });
            XposedBridge.hookAllMethods(suhCls, "createBreakAppOpenAnim", new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    sSwipeGestureActive = true;
                    sBreakOpenActive = true;
                    abortColdLaunchIfSuperseded();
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
                if (!FoldConfig.sEnabled) return;
                float rate = FoldConfig.sAnimRate;
                if (rate < 0.99f && sOpenTailIsOpen && sOpenTailSx >= 0.88f
                        && (sCloseSessionStartNs == 0L || sLastOpenStartNs > sCloseSessionStartNs)
                        && (System.nanoTime() - sOpenTailNs) < 450_000_000L) {
                    float t = Math.max(0f, Math.min(1f, (sOpenTailSx - 0.88f) / 0.105f));
                    float smooth = t * t * t * (t * (t * 6f - 15f) + 10f);
                    rate = rate + (1.95f - rate) * smooth;
                }
                if (Math.abs(rate - 1.0f) < 0.01f) {
                    if (!sSpringClockEverScaled) return;
                } else {
                    sSpringClockEverScaled = true;
                }
                initRuntimeOnce();
                if (param.args == null || param.args.length < 1 || !(param.args[0] instanceof Long)) return;

                long realMs = ((Long) param.args[0]).longValue();
                if (realMs == 0L || !FoldMath.isLoaded()) return;
                long vMs = FoldMath.nativeStepSpringClock(System.identityHashCode(param.thisObject), realMs, rate);
                if (vMs != realMs) {
                    param.args[0] = Long.valueOf(vMs);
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
                if (param.method != null && param.method.getName().contains("Close")) {
                    TL_IN_CLOSE_TRANS.set(Integer.valueOf(TL_IN_CLOSE_TRANS.get() + 1));
                }
            }

            @Override
            protected void afterHookedMethod(MethodHookParam param) {
                int c = TL_IN_TRANSITION.get() - 1;
                TL_IN_TRANSITION.set(Integer.valueOf(Math.max(0, c)));
                if (param.method != null && param.method.getName().contains("Close")) {
                    int cc = TL_IN_CLOSE_TRANS.get() - 1;
                    TL_IN_CLOSE_TRANS.set(Integer.valueOf(Math.max(0, cc)));
                }
            }
        };
        String[] transMethods = new String[]{
                "com.android.launcher3.OplusQuickstepTransitionManagerImpl", "startIconLaunchAnimator",
                "com.android.launcher3.OplusQuickstepTransitionManagerImpl", "startAppCloseAnimator",
                "com.android.launcher3.OplusQuickstepTransitionManagerImpl", "composeRecentsLaunchAnimator",
                "com.android.launcher3.anim.OplusLauncherAppTransitionHelper", "startTaskViewLaunchWindowAnim",
                "com.android.launcher3.anim.OplusLauncherAppTransitionHelper", "startTaskViewLaunchViewAnim",
                "com.android.launcher3.anim.OplusLauncherAppTransitionHelper", "startAppLaunchWindowAnim",
                "com.android.launcher3.anim.OplusLauncherAppTransitionHelper", "startAppCloseWindowAnim",
                "com.android.launcher3.anim.OplusLauncherAppTransitionHelperV2", "startAppLaunchWindowAnim",
                "com.android.launcher3.anim.OplusLauncherAppTransitionHelperV2", "startIconSurfaceAnim",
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
                    if (TL_IN_CLOSE_TRANS.get() > 0 && param.thisObject instanceof ValueAnimator) {
                        synchronized (sActiveCloseValAnims) {
                            sActiveCloseValAnims.put((ValueAnimator) param.thisObject, Boolean.TRUE);
                        }
                    }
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

        hookCloseLifecycleAndInterruptions(cl);
    }

    private static void hookCloseLifecycleAndInterruptions(ClassLoader cl) {
        try {
            Class<?> crsaCls = cl.loadClass("com.android.quickstep.util.animation.CustomRectFSpringAnim");
            XposedBridge.hookAllMethods(crsaCls, "start", new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    if (param.thisObject == null) return;
                    try {
                        if (mCrsaIsAppCloseType == null) {
                            mCrsaIsAppCloseType = findNoArgMethod(param.thisObject.getClass(), "isAppCloseType");
                        }
                        if (mCrsaIsReverseToOpen == null) {
                            mCrsaIsReverseToOpen = findNoArgMethod(param.thisObject.getClass(), "isReverseToOpen");
                        }
                        boolean isClose = mCrsaIsAppCloseType != null
                                && Boolean.TRUE.equals(mCrsaIsAppCloseType.invoke(param.thisObject));
                        boolean isRevOpen = mCrsaIsReverseToOpen != null
                                && Boolean.TRUE.equals(mCrsaIsReverseToOpen.invoke(param.thisObject));
                        long nowNs = System.nanoTime();
                        if (isClose && !isRevOpen) {
                            beginCloseSession(param.thisObject);
                        } else if (!isRevOpen && sCloseSessionStartNs > 0L
                                && (nowNs - sCloseSessionStartNs) < 120_000_000L
                                && sLastOpenStartNs < sCloseSessionStartNs) {
                            // SWIPE_TO_HOME starts via createAnimateToHome / MultiAnimatorSet right before CustomRectFSpringAnim.start()
                            sActiveCloseSpringAnim = new WeakReference<Object>(param.thisObject);
                        } else {
                            markOpenLaunchStarted();
                            if (!isRevOpen && FoldConfig.sEnabled && FoldConfig.sInstantLaunch) {
                                LaunchLatencyBooster.enableFirstFrameOnCurrentThread(param.thisObject);
                            }
                        }
                    } catch (Throwable ignored) {}
                }
            });
            XC_MethodHook crsaEndHook = new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    WeakReference<Object> ref = sActiveCloseSpringAnim;
                    if (ref != null && ref.get() == param.thisObject) {
                        clearCloseSession();
                    }
                }
            };
            XposedBridge.hookAllMethods(crsaCls, "onAnimationEnded", crsaEndHook);
            XposedBridge.hookAllMethods(crsaCls, "cancel", crsaEndHook);
            XposedBridge.hookAllMethods(crsaCls, "reverseToOpen", new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    markOpenLaunchStarted();
                }
            });
        } catch (Throwable ignored) {}

        try {
            Class<?> msCls = cl.loadClass("com.android.quickstep.util.animation.MultiAnimatorSet");
            XposedBridge.hookAllMethods(msCls, "start", new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    if (param.thisObject == null) return;
                    try {
                        if (mMultiSetIsClose == null) {
                            mMultiSetIsClose = findNoArgMethod(param.thisObject.getClass(), "isAppCloseType");
                        }
                        if (mMultiSetIsOpen == null) {
                            mMultiSetIsOpen = findNoArgMethod(param.thisObject.getClass(), "isAppOpenType");
                        }
                        if (mMultiSetGetAnimType == null) {
                            mMultiSetGetAnimType = findNoArgMethod(param.thisObject.getClass(), "getAnimType");
                        }
                        if (mMultiSetGetRectFSpring == null) {
                            mMultiSetGetRectFSpring = findNoArgMethod(param.thisObject.getClass(), "getRectFSpringAnim");
                        }
                        String animTypeStr = (mMultiSetGetAnimType != null)
                                ? String.valueOf(mMultiSetGetAnimType.invoke(param.thisObject)) : "";
                        boolean isClose = (mMultiSetIsClose != null
                                && Boolean.TRUE.equals(mMultiSetIsClose.invoke(param.thisObject)))
                                || animTypeStr.contains("_TO_HOME");
                        boolean isOpenType = (mMultiSetIsOpen != null
                                && Boolean.TRUE.equals(mMultiSetIsOpen.invoke(param.thisObject)))
                                || animTypeStr.contains("OPEN");
                        if (isClose) {
                            Object sa = (mMultiSetGetRectFSpring != null)
                                    ? mMultiSetGetRectFSpring.invoke(param.thisObject) : null;
                            beginCloseSession(sa);
                            sActiveCloseMultiSet = new WeakReference<Object>(param.thisObject);
                        } else if (isOpenType) {
                            markOpenLaunchStarted();
                        }
                    } catch (Throwable ignored) {}
                }
            });
            XposedBridge.hookAllMethods(msCls, "maybeOnEnd", new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    WeakReference<Object> ref = sActiveCloseMultiSet;
                    if (ref != null && ref.get() == param.thisObject) {
                        try {
                            if (mMultiSetIsRunning == null) {
                                mMultiSetIsRunning = findNoArgMethod(param.thisObject.getClass(), "isRunning");
                            }
                            if (mMultiSetIsRunning != null
                                    && !Boolean.TRUE.equals(mMultiSetIsRunning.invoke(param.thisObject))) {
                                clearCloseSession();
                            }
                        } catch (Throwable ignored) {}
                    }
                }
            });
        } catch (Throwable ignored) {}

        XC_MethodHook folderOpenHook = new XC_MethodHook() {
            @Override
            protected void beforeHookedMethod(MethodHookParam param) {
                handleCloseObscuredOrFinish();
            }
        };
        try {
            Class<?> fCls = cl.loadClass("com.android.launcher3.folder.Folder");
            XposedBridge.hookAllMethods(fCls, "animateOpen", folderOpenHook);
        } catch (Throwable ignored) {}
        try {
            Class<?> ofCls = cl.loadClass("com.android.launcher3.folder.OplusFolder");
            XposedBridge.hookAllMethods(ofCls, "animateOpen", folderOpenHook);
        } catch (Throwable ignored) {}

        try {
            Class<?> smCls = cl.loadClass("com.android.launcher3.statemanager.StateManager");
            final Object[] stateHolder = new Object[3]; // [0]=resolved, [1]=NORMAL, [2]=ALL_APPS
            XC_MethodHook stateChangeHook = new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    if (param.args == null || param.args.length < 1 || param.args[0] == null) return;
                    Object stObj = param.args[0];
                    if (stateHolder[0] == null) {
                        stateHolder[0] = Boolean.TRUE;
                        try {
                            Class<?> lsCls = cl.loadClass("com.android.launcher3.LauncherState");
                            stateHolder[1] = lsCls.getField("NORMAL").get(null);
                            stateHolder[2] = lsCls.getField("ALL_APPS").get(null);
                        } catch (Throwable ignored) {}
                    }
                    Object normalStateObj = stateHolder[1];
                    Object allAppsStateObj = stateHolder[2];
                    String stFallback = (normalStateObj == null || allAppsStateObj == null)
                            ? (stObj.toString() + "|" + stObj.getClass().getSimpleName())
                            : null;
                    boolean isNormal = (normalStateObj != null)
                            ? (stObj == normalStateObj)
                            : stFallback.contains("NORMAL");
                    boolean isAllApps = (allAppsStateObj != null)
                            ? (stObj == allAppsStateObj)
                            : stFallback.contains("ALL_APPS");
                    if (isAllApps) {
                        sDrawerOpenUntilNs = System.nanoTime() + 800_000_000L;
                        forceFinishActiveCloseNow();
                    } else if (isNormal) {
                        sDrawerOpenUntilNs = 0L;
                    } else if (sCloseSessionStartNs != 0L) {
                        handleCloseObscuredOrFinish();
                    }
                }
            };
            XposedBridge.hookAllMethods(smCls, "goToState", stateChangeHook);
            XposedBridge.hookAllMethods(smCls, "goToStateAnimated", stateChangeHook);
            XposedBridge.hookAllMethods(smCls, "onStateTransitionStart", stateChangeHook);
        } catch (Throwable ignored) {}

        try {
            Class<?> allAppsCls = cl.loadClass("com.android.launcher3.allapps.OplusLauncherAllAppsContainerView");
            XposedBridge.hookAllMethods(allAppsCls, "setVisibility", new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    if (param.args == null || param.args.length < 1 || !(param.args[0] instanceof Integer)) return;
                    int vis = ((Integer) param.args[0]).intValue();
                    if (vis == 0 /* View.VISIBLE */) {
                        long nowNs = System.nanoTime();
                        boolean recentClose = (sCloseSessionStartNs > 0L && sLastOpenStartNs < sCloseSessionStartNs)
                                || (sLastCloseIlu != null && (sLastOpenStartNs <= 0L || (nowNs - sLastOpenStartNs) > 250_000_000L));
                        if (recentClose) {
                            sDrawerOpenUntilNs = nowNs + 800_000_000L;
                            forceFinishActiveCloseNow();
                        }
                    } else {
                        sDrawerOpenUntilNs = 0L;
                    }
                }
            });
        } catch (Throwable ignored) {}

        XC_MethodHook wsDragHook = new XC_MethodHook() {
            @Override
            protected void beforeHookedMethod(MethodHookParam param) {
                if (param.thisObject != null && param.thisObject.getClass().getName().contains("Workspace")) {
                    handleCloseWorkspaceDragStart();
                }
            }
        };
        try {
            Class<?> pvCls = cl.loadClass("com.android.launcher3.PagedView");
            XposedBridge.hookAllMethods(pvCls, "determineScrollingStart", wsDragHook);
        } catch (Throwable ignored) {}
        try {
            Class<?> owCls = cl.loadClass("com.android.launcher3.OplusWorkspace");
            XposedBridge.hookAllMethods(owCls, "startDragWorkspace", wsDragHook);
            XposedBridge.hookAllMethods(owCls, "determineScrollingStart", wsDragHook);
        } catch (Throwable ignored) {}
    }

    private static float ndcX(float nx, float w) {
        return (nx * 0.5f + 0.5f) * w;
    }

    private static float ndcY(float ny, float h) {
        return (0.5f - ny * 0.5f) * h;
    }

    private static void saveClipIconWarp(View v, float[] out26, float ox, float oy, float ow, float oh) {
        synchronized (sIconOut26) {
            float[] buf = sIconOut26.get(v);
            if (buf == null || buf.length < 31) {
                buf = new float[31];
                sIconOut26.put(v, buf);
            }
            System.arraycopy(out26, 0, buf, 0, 26);
            buf[26] = 1f;
            buf[27] = ox;
            buf[28] = oy;
            buf[29] = ow;
            buf[30] = oh;
        }
    }

    private static void clearClipIconWarp(View v) {
        synchronized (sIconOut26) {
            float[] buf = sIconOut26.get(v);
            if (buf != null) buf[26] = 0f;
        }
    }

    private static void resetSurfaceProps(SurfState st, Object props, SurfaceControl sc) {
        if (!st.isTilted && !st.isWarped) return;
        boolean wasActive = false;
        boolean wasOpen = true;
        float lastSx = 0f;
        boolean needTilt = false;
        boolean needWarp = false;
        synchronized (st) {
            wasActive = st.isTilted || st.isWarped;
            wasOpen = st.dir >= 0f;
            lastSx = st.prevSx;
            needTilt = st.isTilted;
            needWarp = st.isWarped;
            st.isTilted = false;
            st.isWarped = false;
        }
        if (wasActive) {
            long scPtr = extractScPtr(sc);
            if (scPtr != 0L && FoldMath.isLoaded()) {
                FoldMath.nativeClearSurfaceSlot(scPtr);
                long txPtr = (props != null) ? extractTxPtrFromProps(props) : 0L;
                if (txPtr != 0L) {
                    int done = FoldMath.nativeApplyDirectReset(
                            txPtr, scPtr, needTilt ? 1 : 0, needWarp ? 1 : 0);
                    if ((done & 1) != 0) needTilt = false;
                    if ((done & 2) != 0) needWarp = false;
                }
            }
            if (needTilt && sMatrix4x4Supported && mSetMatrix4x4 != null && props != null) {
                invokeSetMatrix4x4(props, IDENTITY_16);
            }
            if (needWarp && sWarpSupported) {
                invokeSetWarpEffectFromProps(props, sc, false, IDENTITY_WARP_24);
            }
            if (FoldConfig.sHotParallelFix && !st.isIconSurface && wasOpen && lastSx >= 0.9992f) {
                invokeSetCornerRadiusFromProps(props, sc, 0f);
            }
        }
    }

    private static void armWatchdog(final SurfState st, SurfaceControl sc, long nowNs) {
        st.lastActiveEffectNs = nowNs;
        if (st.watchdogArmed && st.scRef != null && st.scRef.get() == sc) {
            return;
        }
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
                                wasOpen = st.lastWasOpen;
                                target = (st.scRef != null) ? st.scRef.get() : null;
                                doClear = true;
                            } else {
                                remainingMs = Math.max(120L, (140_000_000L - idleNs) / 1_000_000L);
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
        if (sc == null || !sc.isValid()) return;
        long scPtr = extractScPtr(sc);
        if (scPtr != 0L && FoldMath.isLoaded()) {
            FoldMath.nativeClearSurfaceSlot(scPtr);
            if (!clearCorner && (FoldMath.getDirectGuiCaps() & FoldMath.CAP_TX_POOL) != 0) {
                if (FoldMath.nativeCommitResetSurface(scPtr, 1, 1) > 0) {
                    return;
                }
            }
        }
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

        SurfState st = getOrCreateSurfState(sc, sx, 0f, false);

        if (sc == sColdThumbAttachedSc) {
            st.prevSx = sx;
            resetSurfaceProps(st, props, sc);
            st.curWeight = 0f;
            return;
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
            st.metaSeeded = false;
            st.targetCrossOrientation = false;
            st.isWidgetTarget = false;
            st.targetCloseEndSx = 0.14f;
            st.widgetTargetFresh = false;
            st.suppressThisTransition = false;
            return;
        }

        if (sx <= 0.08f || sx >= 0.988f || sy <= 0.08f || sy >= 0.988f
                || Math.abs(skx) > 0.002f || Math.abs(sky) > 0.002f) {
            boolean openSettledFullscreen = !st.isIconSurface && st.dir >= 0f && sx >= 0.988f && sy >= 0.988f
                    && !inTaskSim && !sBreakOpenActive && !sMotionPauseActive
                    && Math.abs(skx) <= 0.002f && Math.abs(sky) <= 0.002f;
            if (openSettledFullscreen) {
                long settleNs = System.nanoTime();
                sOpenTailIsOpen = true;
                sOpenTailSx = sx;
                sOpenTailNs = settleNs;
            }
            st.prevSx = sx;
            resetSurfaceProps(st, props, sc);
            if (openSettledFullscreen && FoldConfig.sHotParallelFix && !st.inNavpillSession) {
                invokeSetCornerRadiusFromProps(props, sc, 0f);
            }
            clearOpenWinFadeIfMatch(sc);
            long scPtr = extractScPtr(sc);
            if (scPtr != 0L && FoldMath.isLoaded()) {
                FoldMath.nativeClearSurfaceSlot(scPtr);
            }
            st.winLastCropNs = 0L;
            st.winFadeStartNs = 0L;
            st.winVisibleStartNs = 0L;
            st.winOpaqueNs = 0L;
            st.winLastAlpha = 0f;
            st.winAlphaSetNs = 0L;
            st.winCloseAlpha = 1f;
            st.winCloseAlphaNs = 0L;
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
            st.metaSeeded = false;
            st.closeCornerR = -1f;
            st.closeCornerW = -1f;
            st.closeCornerNs = 0L;
            st.targetCrossOrientation = false;
            if (!st.widgetTargetFresh) {
                st.isWidgetTarget = false;
                st.targetCloseEndSx = 0.14f;
            }
            st.suppressThisTransition = false;
            return;
        }

        if (st.suppressThisTransition && !inTaskSim && sx >= 0.28f) {
            st.prevSx = sx;
            resetSurfaceProps(st, props, sc);
            st.curWeight = 0f;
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
        float minScreen = Math.min(sw, sh);

        int rotChange;
        int tbW, tbH;
        int cropL, cropT, cropW, cropH;
        boolean isWidgetTarget;
        float closeEndSx;
        boolean crossOrientation;
        boolean navSession = false;
        boolean suppressTrans = false;
        synchronized (st) {
            st.widgetTargetFresh = false;
            rotChange = st.targetRotChange;
            tbW = st.targetBoundsW;
            tbH = st.targetBoundsH;
            cropL = st.lastCropLeft;
            cropT = st.lastCropTop;
            cropW = st.lastCropW;
            cropH = st.lastCropH;
            if (st.capH > 4 && (nowNs - st.capNs) < 80_000_000L && st.capH < cropH) {
                cropH = st.capH;
            }
            isWidgetTarget = st.isWidgetTarget;
            closeEndSx = st.targetCloseEndSx;
            crossOrientation = st.targetCrossOrientation || ((Math.abs(rotChange) & 1) == 1);
            navSession = st.inNavpillSession;
            suppressTrans = st.suppressThisTransition;
        }
        boolean boundsOrRotCross = ((Math.abs(rotChange) & 1) == 1);
        if (!boundsOrRotCross && tbW > 0 && tbH > 0) {
            boolean targetIsLand = tbW > Math.round(tbH * 1.2f);
            boolean targetIsPort = tbH > Math.round(tbW * 1.2f);
            boolean screenIsLand = sw > sh * 1.2f;
            boolean screenIsPort = sh > sw * 1.2f;
            if ((targetIsLand && screenIsPort) || (targetIsPort && screenIsLand)) {
                boundsOrRotCross = true;
            }
        }
        if (boundsOrRotCross) {
            st.prevSx = sx;
            resetSurfaceProps(st, props, sc);
            st.curWeight = 0f;
            return;
        }
        boolean fixedRotTiltOnly = crossOrientation;
        if (!st.isIconSurface && FoldConfig.sIconSync && st.dir >= 0f && delta >= -0.002f
                && !inFloat && !inTaskSim && !navSession && !suppressTrans
                && !fixedRotTiltOnly && !isWidgetTarget && !sZoomWindowPending
                && sh >= sw && sx > 0.08f && sx < 0.97f) {
            float estP = Math.max(0f, Math.min(1f, (sx - 0.14f) / 0.852f));
            float endMorphP = Math.max(0.78f, FoldConfig.sOpenEndP);
            if (estP < endMorphP) {
                int cwUse = (cropW > Math.round(minScreen * 0.10f)) ? cropW : Math.round(sw);
                int syncedH = computeIconSyncedCropH(estP, cwUse, Math.round(sh));
                if (syncedH > Math.round(sw * 0.10f)) {
                    cropH = syncedH;
                }
            }
        }

        float extentW = sw;
        float extentH = sh;
        if (!st.isIconSurface) {
            if (cropW > 0 && cropH > 0) {
                extentW = Math.max(extentW, cropL + cropW);
                extentH = Math.max(extentH, cropT + cropH);
            }
            if (tbW > 0 && tbH > 0) {
                extentW = Math.max(extentW, (float) tbW);
                extentH = Math.max(extentH, (float) tbH);
            }
        }

        float pivX, pivY;
        if (st.isIconSurface) {
            if (cropW > 0 && cropH > 0) {
                pivX = cropL + cropW * 0.5f;
                pivY = cropT + cropH * 0.5f;
            } else {
                pivX = sw * 0.5f;
                pivY = minScreen * 0.5f;
            }
        } else if (cropW > minScreen * 0.10f && cropH > minScreen * 0.10f) {
            pivX = cropL + cropW * 0.5f;
            pivY = cropT + cropH * 0.5f;
        } else if (!st.inNavpillSession && !inFloat && sx < 0.72f) {
            float estP = Math.max(0f, Math.min(1f, (sx - 0.14f) / 0.852f));
            boolean freshIcon = (nowNs - sLastIconCaptureNs) < 450_000_000L;
            int estH;
            if (sw > sh) {
                estH = Math.round(sh);
            } else if (freshIcon && estP < 0.55f) {
                estH = Math.min(Math.round(sh), Math.round(sw * Math.max(1.0f, sLastIconAspect)));
            } else {
                estH = computeIconSyncedCropH(estP, Math.round(sw), Math.round(sh));
            }
            pivX = sw * 0.5f;
            pivY = estH * 0.5f;
        } else {
            pivX = extentW * 0.5f;
            pivY = extentH * 0.5f;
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
                boolean recentIconLaunch = (nowNs - sLastIconLaunchNs) <= 1_400_000_000L
                        && sLastIconLaunchNs >= sLastRecentsLaunchNs;
                boolean recentWidgetLaunch = isWidgetTarget
                        || (sPreStartIsWidget && (nowNs - sWidgetOpenSetNs) < 2_500_000_000L);
                if (!inTaskSim && !recentIconLaunch && !recentWidgetLaunch
                        && delta >= 0f && sx > 0.36f && sx < 0.85f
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
                if (delta > 0.0005f && (st.dir >= 0f || sx >= 0.30f || delta > 0.015f)) st.dir = 1f;
                else if (delta < -0.0005f) st.dir = -1f;
            }

            isOpen = (st.dir >= 0f);
            if (!st.isIconSurface && !inTaskSim && !inFloat && !st.inNavpillSession) {
                sOpenTailIsOpen = isOpen;
                if (isOpen) {
                    sOpenTailSx = sx;
                    sOpenTailNs = nowNs;
                }
            }
            if (isWidgetTarget || (!st.isIconSurface && isActiveWidgetSession(isOpen, nowNs))) {
                resetSurfaceProps(st, props, sc);
                st.curWeight = 0f;
                return;
            }
            float effectiveEndSx = 0.14f;
            float pSpan = Math.max(0.12f, 0.992f - effectiveEndSx);
            p = Math.max(0f, Math.min(1f, (sx - effectiveEndSx) / pSpan));
            float maxActiveP = isOpen ? Math.min(0.992f, FoldConfig.sOpenEndP + 0.01f) : 0.986f;

            float targetWeight = 0f;
            if (p > 0.002f && p < maxActiveP && holdWeight > 0.01f) {
                targetWeight = st.inNavpillSession ? (0.78f * holdWeight) : 1.0f;
                if (!isOpen && !inDragSession && !st.inNavpillSession) {
                    targetWeight = smoothCloseLandingWeight(p, targetWeight);
                }
            }
            if (inDragSession && !st.inNavpillSession && st.dir > 0f) {
                targetWeight = 0f;
            }

            if (inDragSession || st.inNavpillSession) {
                float smooth = inDragSession ? 0.24f : 0.20f;
                if (isWidgetTarget && !isOpen && p < 0.24f) {
                    smooth = Math.max(smooth, 0.55f);
                } else if (st.curWeight < 0.20f && p > 0.12f && p < 0.90f && st.inNavpillSession) {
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

        long scPtr = extractScPtr(sc);
        st.lastCx = cx;
        st.lastCy = cy;
        if (!st.isIconSurface && FoldConfig.sIconSync && !inTaskSim && !inFloat
                && !st.inNavpillSession && !st.suppressThisTransition && !fixedRotTiltOnly) {
            sLastWinIsOpen = isOpen;
            sLastWinDirNs = nowNs;
            if (isOpen && p < 0.85f) {
                sLastOpenSx = sx;
                sLastOpenSxNs = nowNs;
                st.lastOpenSx = sx;
                noteOpenWinFrame(sc, cropW, cropH, sx, nowNs);
                if ((cropW > 4 && cropH > 4) || sx > 0.58f) {
                    boolean freshWin = (st.winFadeStartNs <= 0L)
                            || (nowNs - st.winLastCropNs) > 180_000_000L
                            || (nowNs - st.winFadeStartNs) > 1_200_000_000L;
                    st.winLastCropNs = nowNs;
                    if (freshWin) {
                        st.winFadeStartNs = nowNs;
                        st.winVisibleStartNs = 0L;
                        st.winOpaqueNs = 0L;
                        st.winLastAlpha = 0f;
                        st.winAlphaSetNs = 0L;
                        st.winCloseAlpha = 1f;
                        st.winCloseAlphaNs = 0L;
                    }
                    if (scPtr != 0L && FoldMath.isLoaded()) {
                        FoldMath.nativeRecordWinFade(scPtr, cx, cy, 1,
                                st.winFadeStartNs, st.winVisibleStartNs, st.winOpaqueNs,
                                st.winCloseAlpha, sx, nowNs);
                    }
                }
            } else if (!isOpen) {
                clearOpenWinFadeIfMatch(sc);
            }
        }

        long txPtr = (props != null) ? extractTxPtrFromProps(props) : 0L;
        int caps = FoldMath.getDirectGuiCaps();
        boolean directM16Ready = (txPtr != 0L && scPtr != 0L && (caps & FoldMath.CAP_MAT44) != 0);
        boolean directWarpReady = (txPtr != 0L && scPtr != 0L && (caps & FoldMath.CAP_WARP) != 0);
        boolean wantTilt = FoldConfig.sTiltScale > 0.002f;
        boolean wantWarp = !fixedRotTiltOnly && FoldConfig.sWarpScale > 0.002f;
        boolean wantM16 = (sMatrix4x4Supported && (directM16Ready || mSetMatrix4x4 != null) && wantTilt);
        boolean wantWarpCall = (sWarpSupported && wantWarp);
        if (!wantM16 && !wantWarpCall) {
            resetSurfaceProps(st, props, sc);
            return;
        }
        float calcExtW = extentW;
        float calcExtH = extentH;
        if (sh >= sw) {
            calcExtH = Math.max(extentW, (cropH > 4) ? (float) cropH : extentW);
        } else {
            calcExtW = Math.max(extentH, (cropW > 4) ? (float) cropW : extentH);
        }
        float avgScale = (sx + sy) * 0.5f;
        float invD = (-1.0f / getScreenCamDist(sw, sh)) * avgScale;
        float[] warp24 = TL_WARP24.get();
        float[] m16 = TL_M16.get();
        int active;
        boolean appliedInNative = false;

        boolean canDirectAll = FoldMath.isLoaded() && txPtr != 0L && scPtr != 0L
                && (!wantM16 || directM16Ready) && (!wantWarpCall || directWarpReady);
        if (canDirectAll) {
            int res = FoldMath.nativeComputeAndApplyDirect(
                    txPtr, scPtr,
                    p, cx, cy, sw, sh, isOpen ? 1 : 0, st.curWeight,
                    FoldConfig.sTiltScale, FoldConfig.sWarpScale, FoldConfig.sOpenEndP,
                    FoldConfig.sUncurlSpeed, FoldConfig.sCleanFunnel ? 1 : 0,
                    pivX, pivY, invD, calcExtW, calcExtH,
                    1.0f, pivY, wantM16 ? 1 : 0, wantWarpCall ? 1 : 0,
                    FoldMath.KIND_WIN, nowNs, -1f);
            active = (res != 0) ? 1 : 0;
            if (active == 0) {
                resetSurfaceProps(st, props, sc);
                return;
            }
            appliedInNative = ((res & FoldMath.RES_DIRECT_USED) != 0);
        } else if (FoldMath.areHooksRegistered()) {
            int res = FoldMath.nativeComputeAndApplyFrame(
                    p, cx, cy, sw, sh, isOpen ? 1 : 0, st.curWeight,
                    FoldConfig.sTiltScale, FoldConfig.sWarpScale, FoldConfig.sOpenEndP,
                    FoldConfig.sUncurlSpeed, FoldConfig.sCleanFunnel ? 1 : 0,
                    pivX, pivY, invD, calcExtW, calcExtH,
                    1.0f, pivY, wantM16 ? 1 : 0, wantWarpCall ? 1 : 0,
                    props, null, sc, m16, warp24);
            active = res & 1;
            if (active == 0) {
                resetSurfaceProps(st, props, sc);
                return;
            }
            appliedInNative = true;
            if ((res & 2) != 0) sMatrix4x4Supported = false;
            if ((res & 4) != 0) sWarpSupported = false;
        } else if (FoldMath.isLoaded()) {
            float[] out43 = TL_OUT43.get();
            active = FoldMath.nativeComputeFrame(
                    p, cx, cy, sw, sh, isOpen ? 1 : 0, st.curWeight,
                    FoldConfig.sTiltScale, wantWarpCall ? FoldConfig.sWarpScale : 0f, FoldConfig.sOpenEndP,
                    FoldConfig.sUncurlSpeed, FoldConfig.sCleanFunnel ? 1 : 0,
                    pivX, pivY, invD, calcExtW, calcExtH, wantM16 ? 1 : 0, out43);
            if (active == 0) {
                resetSurfaceProps(st, props, sc);
                return;
            } else {
                if (wantWarpCall) {
                    System.arraycopy(out43, 2, warp24, 0, 24);
                }
                if (wantM16) {
                    System.arraycopy(out43, 26, m16, 0, 16);
                }
            }
        } else {
            float[] out26 = TL_OUT26.get();
            active = computeWarpAndTilt(p, cx, cy, sw, sh, isOpen, st.curWeight, out26);
            if (active == 0) {
                resetSurfaceProps(st, props, sc);
                return;
            } else {
                if (wantWarpCall) {
                    System.arraycopy(out26, 2, warp24, 0, 24);
                }
                if (wantM16) {
                    buildLocalRowMajorTilt4x4(
                            m16, pivX, pivY, calcExtW, calcExtH, out26[0], out26[1], invD);
                }
            }
        }

        if (active != 0) {
            synchronized (st) {
                st.lastWasOpen = isOpen;
                if (wantM16) {
                    st.isTilted = true;
                    if (!appliedInNative) invokeSetMatrix4x4(props, m16);
                } else if (st.isTilted) {
                    st.isTilted = false;
                    if (sMatrix4x4Supported && mSetMatrix4x4 != null) {
                        invokeSetMatrix4x4(props, IDENTITY_16);
                    }
                }

                if (wantWarpCall) {
                    st.isWarped = true;
                    if (!appliedInNative) invokeSetWarpEffectFromProps(props, sc, true, warp24);
                } else if (st.isWarped) {
                    st.isWarped = false;
                    if (sWarpSupported) {
                        invokeSetWarpEffectFromProps(props, sc, false, IDENTITY_WARP_24);
                    }
                }
            }
        }

        armWatchdog(st, sc, nowNs);
    }

    private static float softCap(float raw, float knee, float cap) {
        if (raw <= 0f) return 0f;
        if (raw <= knee) return raw;
        float span = Math.max(0.01f, cap - knee);
        return knee + span * (1f - fastExp(-(raw - knee) / span));
    }

    private static float signedPow(float v, float exp) {
        if (v == 0f) return 0f;
        if (exp == 0.5f) return Math.copySign((float) Math.sqrt(Math.abs(v)), v);
        return Math.copySign(fastPow(Math.abs(v), exp), v);
    }

    private static float lerpF(float a, float b, float t) {
        return a + (b - a) * t;
    }

    private static void warpCornerJava(
            float cx, float cy, float ix, float iy, float w, boolean clean, float[] outXY) {
        float ixEff = signedPow(ix, 0.55f);
        float iyEff = signedPow(iy, 0.65f);
        float oppX = 0.5f * (1f - cx * ixEff);
        float nearX = 1f - oppX;
        float nyRaw = 0.5f * (1f + cy * iyEff);
        float nearY = fastPow(nyRaw, 1.65f);

        float rawDx = clean
                ? ((0.98f * oppX * nearY + 0.10f * nearX * nearY) * w)
                : ((0.88f * oppX * nearY + 0.08f * nearX * nearY) * w);
        float rawDy = clean
                ? ((0.07f * oppX * nearY + 0.05f * nearX * nearY) * w)
                : ((0.09f * oppX * nearY + 0.05f * nearX * nearY) * w);

        float dxIn = softCap(rawDx, 0.62f, 1.04f);
        float dyIn = softCap(rawDy, 0.09f, 0.20f);
        outXY[0] = Math.max(-1f, Math.min(1f, cx - cx * dxIn));
        outXY[1] = Math.max(-1f, Math.min(1f, cy - cy * dyIn));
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
        float spd = Math.max(0.15f, Math.min(2.50f, FoldConfig.sUncurlSpeed));
        float bell;
        if (isOpen) {
            float endP = Math.max(0.75f, Math.min(0.99f, FoldConfig.sOpenEndP));
            float u = Math.max(0f, Math.min(1f, pc / endP));
            float delay = 0.13f;
            float peak = 0.40f;
            if (u <= delay || u >= 1f) bell = 0f;
            else if (u < peak) {
                float k = (u - delay) / (peak - delay);
                bell = k * k * (3f - 2f * k);
            } else {
                bell = (float) Math.pow(0.5 * (1.0 + Math.cos(((u - peak) / (1f - peak)) * Math.PI)), 0.85f * spd);
            }
        } else {
            float u = Math.max(0f, Math.min(1f, (pc - 0.085f) / 0.900f));
            if (u <= 0f || u >= 1f) bell = 0f;
            else if (u < 0.36f) bell = (float) (0.5 * (1.0 - Math.cos((u / 0.36f) * Math.PI)));
            else bell = (float) Math.pow(0.5 * (1.0 + Math.cos(((u - 0.36f) / 0.64f) * Math.PI)), 1.30f * spd);
        }
        float envW = Math.max(0f, Math.min(1.25f, bell * weight));
        float nx = Math.max(-1f, Math.min(1f, ((cx / sw) - 0.5f) * 2f));
        float ny = Math.max(-1f, Math.min(1f, ((cy / sh) - 0.5f) * 2f));
        float rEdge = Math.max(0f, Math.min(1f, (float) Math.sqrt((nx * nx + ny * ny) * 0.5f)));
        float edgeGain = 0.74f + 0.52f * (float) Math.pow(rEdge, 0.85);
        float tiltEff = softCap(Math.max(0f, FoldConfig.sTiltScale), 1.0f, 1.32f);
        float warpEff = softCap(Math.max(0f, FoldConfig.sWarpScale), 1.0f, 1.72f);
        float wt = Math.max(0f, Math.min(1.35f, envW * tiltEff));
        float wWarp = Math.max(0f, Math.min(1.85f, envW * warpEff * edgeGain));
        float wBez = softCap(wWarp, 1.0f, 1.42f);
        if (wt < 0.004f && wWarp < 0.004f) {
            out26[0] = 0f;
            out26[1] = 0f;
            System.arraycopy(IDENTITY_WARP_24, 0, out26, 2, 24);
            return 0;
        }
        boolean clean = FoldConfig.sCleanFunnel;
        float ix = nx;
        float iy = -ny;
        float ixEff = signedPow(ix, 0.55f);
        float iyEff = signedPow(iy, 0.65f);

        out26[0] = -signedPow(ny, 0.45f) * 22.5f * wt;
        out26[1] = -signedPow(nx, 0.50f) * 14.5f * wt;

        float[] cTmp = new float[2];
        warpCornerJava(-1f, 1f, ix, iy, wWarp, clean, cTmp);
        float tlx = cTmp[0], tly = cTmp[1];
        warpCornerJava(1f, 1f, ix, iy, wWarp, clean, cTmp);
        float trx = cTmp[0], try_ = cTmp[1];
        warpCornerJava(1f, -1f, ix, iy, wWarp, clean, cTmp);
        float brx = cTmp[0], bry = cTmp[1];
        warpCornerJava(-1f, -1f, ix, iy, wWarp, clean, cTmp);
        float blx = cTmp[0], bly = cTmp[1];

        out26[2] = tlx; out26[3] = tly;
        out26[4] = trx; out26[5] = try_;
        out26[6] = brx; out26[7] = bry;
        out26[8] = blx; out26[9] = bly;

        float nearTop = 0.5f * (1f + iyEff);
        float nearBot = 0.5f * (1f - iyEff);
        float farRight = 0.5f * (1f - ixEff);
        float farLeft = 0.5f * (1f + ixEff);
        float topArch = clean
                ? ((-0.015f * nearTop - 0.010f * nearBot) * wBez)
                : ((-0.030f * nearTop - 0.012f * nearBot) * wBez);
        float botArch = clean
                ? ((0.015f * nearBot + 0.010f * nearTop) * wBez)
                : ((0.030f * nearBot + 0.012f * nearTop) * wBez);

        out26[10] = Math.max(-1f, Math.min(1f, lerpF(tlx, trx, 1f / 3f)));
        out26[11] = Math.max(-1f, Math.min(1f, lerpF(tly, try_, 1f / 3f) + topArch * (0.4f + 0.6f * farLeft)));
        out26[12] = Math.max(-1f, Math.min(1f, lerpF(tlx, trx, 2f / 3f)));
        out26[13] = Math.max(-1f, Math.min(1f, lerpF(tly, try_, 2f / 3f) + topArch * (0.4f + 0.6f * farRight)));

        out26[18] = Math.max(-1f, Math.min(1f, lerpF(brx, blx, 1f / 3f)));
        out26[19] = Math.max(-1f, Math.min(1f, lerpF(bry, bly, 1f / 3f) + botArch * (0.4f + 0.6f * farRight)));
        out26[20] = Math.max(-1f, Math.min(1f, lerpF(brx, blx, 2f / 3f)));
        out26[21] = Math.max(-1f, Math.min(1f, lerpF(bry, bly, 2f / 3f) + botArch * (0.4f + 0.6f * farLeft)));

        float c = Math.max(0f, Math.min(1f, wBez));
        float aNeck = lerpF(1f / 3f, 0.04f, c);
        float aSweep = lerpF(2f / 3f, 0.26f, c);

        float rSt = lerpF(trx, brx, 1f / 3f);
        float rSb = lerpF(trx, brx, 2f / 3f);
        float rNear = lerpF(brx, trx, aNeck) * nearBot + lerpF(trx, brx, aNeck) * nearTop;
        float rFar = lerpF(brx, trx, aSweep) * nearBot + lerpF(trx, brx, aSweep) * nearTop;
        out26[14] = Math.max(-1f, Math.min(1f, lerpF(rSt, rFar * nearBot + rNear * nearTop, farRight)));
        out26[15] = Math.max(-1f, Math.min(1f, lerpF(try_, bry, 1f / 3f)));
        out26[16] = Math.max(-1f, Math.min(1f, lerpF(rSb, rNear * nearBot + rFar * nearTop, farRight)));
        out26[17] = Math.max(-1f, Math.min(1f, lerpF(try_, bry, 2f / 3f)));

        float lSt = lerpF(tlx, blx, 1f / 3f);
        float lSb = lerpF(tlx, blx, 2f / 3f);
        float lNear = lerpF(blx, tlx, aNeck) * nearBot + lerpF(tlx, blx, aNeck) * nearTop;
        float lFar = lerpF(blx, tlx, aSweep) * nearBot + lerpF(tlx, blx, aSweep) * nearTop;
        out26[22] = Math.max(-1f, Math.min(1f, lerpF(lSb, lNear * nearBot + lFar * nearTop, farLeft)));
        out26[23] = Math.max(-1f, Math.min(1f, lerpF(bly, tly, 1f / 3f)));
        out26[24] = Math.max(-1f, Math.min(1f, lerpF(lSt, lFar * nearBot + lNear * nearTop, farLeft)));
        out26[25] = Math.max(-1f, Math.min(1f, lerpF(bly, tly, 2f / 3f)));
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

    private static void invokePropsAlphaFast(Object props, float alpha) {
        if (props == null || mPropsSetAlpha == null) return;
        if (FoldMath.areHooksRegistered()) {
            int r = FoldMath.nativeInvokePropsAlpha(props, alpha);
            if (r > 0) return;
        }
        try {
            mPropsSetAlpha.invoke(props, (alpha <= 0f) ? FLOAT_ZERO : ((alpha >= 1f) ? FLOAT_ONE : Float.valueOf(alpha)));
        } catch (Throwable ignored) {}
    }

    private static void invokePropsCorner3Fast(Object props, float r, float w, int ver) {
        if (props == null || mPropsSetCorner3 == null) return;
        if (FoldMath.areHooksRegistered()) {
            int res = FoldMath.nativeInvokePropsCorner3(props, r, w, ver);
            if (res > 0) return;
        }
        try {
            mPropsSetCorner3.invoke(props,
                    (r == 0f) ? FLOAT_ZERO : Float.valueOf(r),
                    (w == 0f) ? FLOAT_ZERO : Float.valueOf(w),
                    (ver == 0) ? INT_ZERO : Integer.valueOf(ver));
        } catch (Throwable ignored) {}
    }

    private static void invokeSetMatrix4x4(Object props, float[] m16) {
        if (FoldMath.areHooksRegistered()) {
            int r = FoldMath.nativeInvokeSetMatrix4x4(props, m16);
            if (r > 0) return;
            if (r < 0) {
                sMatrix4x4Supported = false;
                return;
            }
        }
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
        int caps = FoldMath.getDirectGuiCaps();
        if (FoldMath.isLoaded() && (caps & (FoldMath.CAP_CORNER_EXT | FoldMath.CAP_CORNER)) != 0
                && props != null && sc != null && sc.isValid()) {
            long txPtr = extractTxPtrFromProps(props);
            long scPtr = extractScPtr(sc);
            if (txPtr != 0L && scPtr != 0L) {
                int useExt = (caps & FoldMath.CAP_CORNER_EXT) != 0 ? 1 : 0;
                if (FoldMath.nativeApplyDirectCorner(txPtr, scPtr, radius, 0f, 0, useExt) > 0) {
                    return;
                }
            }
        }
        if (props != null && radius <= 0.01f && mPropsSetCorner3 != null && !TL_IN_CORNER_HOOK.get()) {
            TL_IN_CORNER_HOOK.set(BOOL_TRUE);
            try {
                invokePropsCorner3Fast(props, 0f, 0f, 0);
            } catch (Throwable ignored) {
            } finally {
                TL_IN_CORNER_HOOK.set(BOOL_FALSE);
            }
        }
        try {
            SurfaceControl.Transaction scTx = getNativeTxFromProps(props);
            if (scTx != null && sc != null && sc.isValid()) {
                scTx.setCornerRadius(sc, radius);
            }
        } catch (Throwable ignored) {}
    }

    private static void invokeSetWarpEffectFromProps(
            Object props, SurfaceControl sc, boolean enable, float[] warp24) {
        if (!sWarpSupported || mSetWarpEffect == null || sc == null || !sc.isValid()) return;
        if (FoldMath.areHooksRegistered()) {
            int r = FoldMath.nativeInvokeSetWarp(props, 1, sc, enable ? 1 : 0, warp24);
            if (r > 0) return;
            if (r < 0) {
                sWarpSupported = false;
                return;
            }
        }
        try {
            SurfaceControl.Transaction scTx = getNativeTxFromProps(props);
            if (scTx != null) {
                mSetWarpEffect.invoke(scTx, sc, enable ? BOOL_TRUE : BOOL_FALSE, warp24);
            }
        } catch (Throwable t) {
            Throwable cause = (t.getCause() != null) ? t.getCause() : t;
            if (cause instanceof NoSuchMethodException || cause instanceof UnsatisfiedLinkError
                    || cause instanceof SecurityException) {
                sWarpSupported = false;
                XposedBridge.log(TAG + ": setWarpEffect(props) disabled: " + cause.getMessage());
            }
        }
    }

    private static void invokeSetWarpEffectFromTx(
            Object stObj, SurfaceControl sc, boolean enable, float[] warp24) {
        if (!sWarpSupported || mSetWarpEffect == null || sc == null || !sc.isValid()) return;
        if (FoldMath.areHooksRegistered()) {
            int r = FoldMath.nativeInvokeSetWarp(stObj, 0, sc, enable ? 1 : 0, warp24);
            if (r > 0) return;
            if (r < 0) {
                sWarpSupported = false;
                return;
            }
        }
        try {
            SurfaceControl.Transaction scTx = getNativeTx(stObj);
            if (scTx != null) {
                mSetWarpEffect.invoke(scTx, sc, enable ? BOOL_TRUE : BOOL_FALSE, warp24);
            }
        } catch (Throwable t) {
            Throwable cause = (t.getCause() != null) ? t.getCause() : t;
            if (cause instanceof NoSuchMethodException || cause instanceof UnsatisfiedLinkError
                    || cause instanceof SecurityException) {
                sWarpSupported = false;
                XposedBridge.log(TAG + ": setWarpEffect(tx) disabled: " + cause.getMessage());
            }
        }
    }

    private static void buildLocalRowMajorTilt4x4(
            float[] m, float px, float py, float extentW, float extentH,
            float rotXDeg, float rotYDeg, float invD) {
        double radX = Math.toRadians(rotXDeg);
        double radY = Math.toRadians(rotYDeg);
        float cosX = (float) Math.cos(radX);
        float sinX = (float) Math.sin(radX);
        float cosY = (float) Math.cos(radY);
        float sinY = (float) Math.sin(radY);

        float r00 = cosY;
        float r01 = sinY * sinX;
        float r02 = sinY * cosX;

        float r10 = 0f;
        float r11 = cosX;
        float r12 = -sinX;

        float r20 = -sinY;
        float r21 = cosY * sinX;
        float r22 = cosY * cosX;

        float ew = Math.max(1f, extentW);
        float eh = Math.max(1f, extentH);
        float a = invD * r20;
        float b = invD * r21;
        float minU = Math.min(a * (-px), a * (ew - px)) + Math.min(b * (-py), b * (eh - py));
        float safeInvD = (minU < -0.72f) ? (invD * (0.72f / (-minU))) : invD;

        float m00 = r00 + px * safeInvD * r20;
        float m01 = r01 + px * safeInvD * r21;
        float m02 = r02 + px * safeInvD * r22;
        m[0] = m00;
        m[1] = m01;
        m[2] = m02;
        m[3] = px - px * m00 - py * m01;

        float m10 = r10 + py * safeInvD * r20;
        float m11 = r11 + py * safeInvD * r21;
        float m12 = r12 + py * safeInvD * r22;
        m[4] = m10;
        m[5] = m11;
        m[6] = m12;
        m[7] = py - px * m10 - py * m11;

        m[8]  = r20;
        m[9]  = r21;
        m[10] = r22;
        m[11] = -px * r20 - py * r21;

        float m30 = safeInvD * r20;
        float m31 = safeInvD * r21;
        float m32 = safeInvD * r22;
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
    private static volatile Context sCachedAppCtx = null;
    private static volatile Resources sCachedAppRes = null;
    private static volatile Object sCachedDisplay = null;
    private static volatile Method mDispGetRealMetrics = null;
    private static final DisplayMetrics sReusableDm = new DisplayMetrics();
    private static volatile boolean sConfigInitDone = false;
    private static volatile boolean sRuntimeReady = false;

    private static void initRuntimeOnce() {
        long nowMs = SystemClock.uptimeMillis();
        if (sRuntimeReady && (nowMs - sLastMetricsCheckMs) < 1000L) {
            return;
        }
        try {
            Context appCtx = sCachedAppCtx;
            Resources res = sCachedAppRes;
            if (appCtx == null) {
                Class<?> at = Class.forName("android.app.ActivityThread");
                Object app = at.getMethod("currentApplication").invoke(null);
                if (!(app instanceof Context)) return;
                appCtx = (Context) app;
                res = appCtx.getResources();
                sCachedAppCtx = appCtx;
                sCachedAppRes = res;
            }

            DisplayMetrics rdm = (res != null) ? res.getDisplayMetrics() : null;
            int confOrient = -1;
            if (rdm != null && rdm.widthPixels > 0 && rdm.heightPixels > 0) {
                confOrient = (rdm.widthPixels > rdm.heightPixels) ? 2 : 1;
            }
            boolean orientChanged = (confOrient != -1 && confOrient != sLastConfigOrient);
            long recheckMs = (sLastMetricsCheckMs == 0L) ? 0L : (sConfigInitDone && sScreenW > 0f ? 30000L : 1500L);
            boolean needMetrics = (sLastMetricsCheckMs == 0L) || orientChanged || ((nowMs - sLastMetricsCheckMs) >= recheckMs);
            if (!needMetrics && FoldMath.isLoaded() && sConfigInitDone) {
                return;
            }

            if (needMetrics) {
                sLastMetricsCheckMs = nowMs;
                if (confOrient != -1) sLastConfigOrient = confOrient;
                boolean gotReal = false;
                try {
                    Object disp = sCachedDisplay;
                    Method mReal = mDispGetRealMetrics;
                    if (disp == null || mReal == null) {
                        Object wmObj = appCtx.getClass().getMethod("getSystemService", String.class)
                                .invoke(appCtx, "window");
                        if (wmObj != null) {
                            disp = wmObj.getClass().getMethod("getDefaultDisplay").invoke(wmObj);
                            if (disp != null) {
                                mReal = disp.getClass().getMethod("getRealMetrics", DisplayMetrics.class);
                                mDispGetRotation = disp.getClass().getMethod("getRotation");
                                sCachedDisplay = disp;
                                mDispGetRealMetrics = mReal;
                            }
                        }
                    }
                    synchronized (sReusableDm) {
                        try {
                            if (disp != null && mReal != null) {
                                mReal.invoke(disp, sReusableDm);
                                gotReal = (sReusableDm.widthPixels > 0 && sReusableDm.heightPixels > 0);
                                if (mDispGetRotation != null) {
                                    Object r = mDispGetRotation.invoke(disp);
                                    if (r instanceof Integer) {
                                        sDisplayRot = ((Integer) r).intValue();
                                    }
                                }
                            }
                        } catch (Throwable ignored) {}
                        if (gotReal) {
                            int rw = sReusableDm.widthPixels;
                            int rh = sReusableDm.heightPixels;
                            sScreenW = rw;
                            sScreenH = rh;
                            sDensity = sReusableDm.density;
                            sScreenSizePacked = LaunchLatencyBooster.packScreenSize(rw, rh);
                        } else if (rdm != null && rdm.widthPixels > 0 && rdm.heightPixels > 0) {
                            int rw = rdm.widthPixels;
                            int rh = rdm.heightPixels;
                            sScreenW = rw;
                            sScreenH = rh;
                            sDensity = rdm.density;
                            sScreenSizePacked = LaunchLatencyBooster.packScreenSize(rw, rh);
                        }
                    }
                } catch (Throwable ignored) {}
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

            if (FoldMath.isLoaded()) {
                if (!FoldMath.areHooksRegistered()) {
                    FoldMath.registerNativeHooks(
                            mSetMatrix4x4, mSetWarpEffect,
                            fPropsOuter, fTxMTransaction,
                            mPropsSetCorner3, mPropsSetAlpha);
                }
                FoldMath.initDirectGui();
                if (System.getProperties().get("oplus.surface_fx.reader") == null) {
                    System.getProperties().put("oplus.surface_fx.reader",
                            SurfStateRing.createSurfaceFxReader(new SurfStateRing.FxReaderDelegate() {
                                @Override
                                public int readFx(long scPtr, float[] out42) {
                                    return FoldMath.nativeReadSurfaceFx(scPtr, out42);
                                }
                            }));
                }
                if (System.getProperties().get("oplus.surface_fx.commit") == null) {
                    System.getProperties().put("oplus.surface_fx.commit",
                            SurfStateRing.createSurfaceFxCommitter(new SurfStateRing.FxCommitDelegate() {
                                @Override
                                public int commit(
                                        long txPtr, long scPtr, int flags, int layerOrder,
                                        float m00, float m10, float m01, float m11,
                                        float posX, float posY, float alpha, float corner) {
                                    return FoldMath.nativeCommitPillTx(
                                            txPtr, scPtr, flags, layerOrder,
                                            m00, m10, m01, m11, posX, posY, alpha, corner);
                                }
                            }));
                }
            }

            if (!sConfigInitDone) {
                FoldConfig.initInHookedApp(appCtx, getMainHandler(), XposedBridge.class.getClassLoader());
                sConfigInitDone = true;
            }
            sRuntimeReady = FoldMath.isLoaded() && FoldMath.areHooksRegistered() && sConfigInitDone && sScreenW > 0f;

            if (!sRuntimeDiagLogged) {
                sRuntimeDiagLogged = true;
                if (!FoldMath.isLoaded()) {
                    XposedBridge.log(TAG + ": [WARN] Native library libfoldmotion_rs.so failed to load (screen="
                            + Math.round(sScreenW) + "x" + Math.round(sScreenH) + "@" + sDensity + ")");
                } else {
                    XposedBridge.log(TAG + ": Runtime ready screen="
                            + Math.round(sScreenW) + "x" + Math.round(sScreenH)
                            + "@" + sDensity + " rust=true jni=" + FoldMath.areHooksRegistered()
                            + " directGui=0x" + Integer.toHexString(FoldMath.getDirectGuiCaps()));
                }
            }
        } catch (Throwable t) {
            XposedBridge.log(TAG + ": [WARN] initRuntimeOnce err: " + t.getMessage());
        }
    }

    // -------------------------------------------------------------------------
    // HyperOS-style Instant Cold Launch (via ColorOS 16 native PreStart engine)
    // -------------------------------------------------------------------------

    private static final java.util.ArrayList<WeakReference<SurfaceControl>> sTrackedColdThumbs =
            new java.util.ArrayList<WeakReference<SurfaceControl>>();
    private static volatile Method mTxSetLayer = null;
    private static volatile Method mAmGetRunningTasks = null;

    private static void trackColdThumbSc(SurfaceControl sc) {
        if (sc == null || !sc.isValid()) return;
        synchronized (sTrackedColdThumbs) {
            for (int i = sTrackedColdThumbs.size() - 1; i >= 0; i--) {
                SurfaceControl existing = sTrackedColdThumbs.get(i).get();
                if (existing == null || !existing.isValid()) {
                    sTrackedColdThumbs.remove(i);
                } else if (existing == sc) {
                    return;
                }
            }
            sTrackedColdThumbs.add(new WeakReference<SurfaceControl>(sc));
        }
    }

    private static volatile Field fRtiTopActivity = null;
    private static volatile Field fRtiBaseActivity = null;
    private static volatile Field fRtiNumRunning = null;

    private static volatile Method mCtxGetSystemService = null;
    private static volatile Object sCachedActivityManager = null;
    private static volatile String sWarmCheckPkg = null;
    private static volatile boolean sWarmCheckResult = false;
    private static volatile long sWarmCheckUptimeMs = 0L;

    private static boolean isAppWarmForPreStart(Context ctx, String pkg) {
        if (ctx == null || pkg == null || pkg.isEmpty()) return false;
        return LaunchLatencyBooster.lookupWarmTask(ctx, pkg).isWarm;
    }

    private static long computeColdPreStartHoldMs() {
        float rate = Math.max(0.25f, FoldConfig.sAnimRate);
        long scaled = Math.round(750.0 / rate);
        return Math.min(1800L, Math.max(950L, scaled));
    }

    private static void cancelColdThumbFade() {
        Runnable r = sColdFadeStartRun;
        sColdFadeStartRun = null;
        if (r != null) {
            try {
                Handler h = (sOplusMainHandler instanceof Handler) ? (Handler) sOplusMainHandler : getMainHandler();
                if (h != null) {
                    Method rm = mHandlerRemoveCallbacks;
                    if (rm == null) {
                        rm = Handler.class.getMethod("removeCallbacks", Runnable.class);
                        mHandlerRemoveCallbacks = rm;
                    }
                    rm.invoke(h, r);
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
        synchronized (sPaintLock) {
            cancelColdThumbFade();
            SurfaceControl prevAttached = sColdThumbAttachedSc;
            sPreStartTapGen.incrementAndGet();
            sColdPreStartActive = false;
            sColdPreStartPrepared = false;
            sWarmPreStartPrepared = false;
            sPreStartShownForTap = false;
            sColdThumbAttachedSc = null;
            sColdShowDirectParent = null;

            SurfaceControl curThumb = null;
            if (mGetThumbSc != null) {
                try {
                    Object obj = mGetThumbSc.invoke(null);
                    if (obj instanceof SurfaceControl) curThumb = (SurfaceControl) obj;
                } catch (Throwable ignored) {}
            }

            java.util.ArrayList<SurfaceControl> cleanList = new java.util.ArrayList<SurfaceControl>();
            if (prevAttached != null && prevAttached.isValid()) cleanList.add(prevAttached);
            synchronized (sTrackedColdThumbs) {
                for (int i = 0; i < sTrackedColdThumbs.size(); i++) {
                    SurfaceControl sc = sTrackedColdThumbs.get(i).get();
                    if (sc != null && sc.isValid() && sc != prevAttached) {
                        cleanList.add(sc);
                    }
                }
                sTrackedColdThumbs.clear();
            }

            if (mForceReleaseThumb != null) {
                try {
                    mForceReleaseThumb.invoke(null);
                } catch (Throwable ignored) {}
            }
            if (!cleanList.isEmpty()) {
                SurfaceControl.Transaction tx = null;
                try {
                    tx = new SurfaceControl.Transaction();
                    for (int i = 0; i < cleanList.size(); i++) {
                        SurfaceControl sc = cleanList.get(i);
                        if (sc == null || !sc.isValid()) continue;
                        clearColdThumbSurfState(sc);
                        if (sWarpSupported && mSetWarpEffect != null) {
                            try { mSetWarpEffect.invoke(tx, sc, false, IDENTITY_WARP_24); } catch (Throwable ignored) {}
                        }
                        if (sMatrix4x4Supported && mTxSetMatrix4x4 != null) {
                            try { mTxSetMatrix4x4.invoke(tx, sc, IDENTITY_16); } catch (Throwable ignored) {}
                        }
                        tx.hide(sc);
                        if (sc != curThumb) {
                            tx.remove(sc);
                        }
                    }
                    tx.apply();
                } catch (Throwable ignored) {
                } finally {
                    if (tx != null) {
                        try { tx.close(); } catch (Throwable ignored) {}
                    }
                }
            }
        }
    }

    private static void abortColdLaunchIfSuperseded() {
        long startRef = Math.max(sPreStartCaptureMs, sColdPreStartShowMs);
        if (startRef <= 0L) return;
        long ageMs = SystemClock.uptimeMillis() - startRef;
        if (ageMs <= 40L) return;
        if (sColdPreStartActive || sColdPreStartPrepared || ageMs < 1500L) {
            sPreStartShownForTap = true;
            sPreStartCaptureMs = 0L;
            releaseColdThumbSurfaceNow();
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
                        if ((!sColdPreStartPrepared && !sWarmPreStartPrepared) || mIsPreStartFromDown == null) return;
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
                        boolean coldActive = sColdPreStartActive;
                        boolean phonePending = !coldActive && isPhonePreStartPending();
                        if ((!coldActive && !phonePending) || !sRthMirrorOk
                                || mGetThumbSc == null || mForSurface == null) {
                            return;
                        }
                        if (sColdThumbAttachedSc != null && sColdThumbAttachedSc.isValid()) {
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
                                    if (!sColdPreStartActive && phonePending) {
                                        promoteColdThumbActive();
                                    }
                                    sColdThumbAttachedSc = thumbSc;
                                    SurfState stParent = getOrCreateSurfState(animLeash, 0.14f, 1f, true);
                                    if (stParent != null) {
                                        synchronized (stParent) {
                                            stParent.isIconSurface = false;
                                            stParent.dir = 1f;
                                            stParent.suppressThisTransition = false;
                                        }
                                    }
                                    return;
                                }
                            }
                            if (!sColdPreStartActive) return;

                            // Fallback: lockstep mirror + full FoldMotion warp/tilt directly on thumbSc until animLeash exists
                            mRthUpdateCrop.invoke(param.thisObject, tp, (RectF) rectObj);
                            Object clipObj = fRthClipRect.get(param.thisObject);
                            if (!(clipObj instanceof Rect)) return;
                            Rect clip = (Rect) clipObj;

                            float scale = ((Float) mTpGetScale.invoke(tp)).floatValue();
                            float x = ((Float) mTpGetX.invoke(tp)).floatValue();
                            float y = ((Float) mTpGetY.invoke(tp)).floatValue();
                            float alpha = ((Float) mTpGetAlpha.invoke(tp)).floatValue();
                            if (alpha <= 0f) return;

                            SurfState stThumb = getOrCreateSurfState(thumbSc, scale, 1f, true);
                            if (stThumb != null) {
                                synchronized (stThumb) {
                                    stThumb.isIconSurface = false;
                                    stThumb.dir = 1f;
                                    stThumb.suppressThisTransition = false;
                                    stThumb.isWidgetTarget = sPreStartIsWidget;
                                    stThumb.lastCropLeft = clip.left;
                                    stThumb.lastCropTop = clip.top;
                                    stThumb.lastCropW = clip.width();
                                    stThumb.lastCropH = clip.height();
                                }
                            }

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
                            applyAppWindowEffects(props, thumbSc, mv, false);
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
                    if (sColdPreStartActive || sColdPreStartPrepared || sWarmPreStartPrepared
                            || sColdThumbAttachedSc != null) {
                        releaseColdThumbSurfaceNow();
                    }
                    sPreStartTapGen.incrementAndGet();
                    sColdPreStartPrepared = false;
                    sWarmPreStartPrepared = false;
                    sPreStartShownForTap = false;
                    sColdThumbAttachedSc = null;
                    sColdShowDirectParent = null;
                    sPreStartIconRef = null;
                    sPreStartIsWidget = false;
                    sWarmCheckPkg = null;
                    LaunchLatencyBooster.invalidateWarmCache();
                    sZoomWindowPending = false;
                    sActiveWidgetOpenEndSx = 0.14f;
                    sWidgetOpenSetNs = 0L;
                    sActiveWidgetCloseEndSx = 0.14f;
                    sWidgetCloseSetNs = 0L;
                    if (param.args == null || param.args.length < 4) return;
                    Object intentObj = param.args[0];
                    sPreStartAnimSetStrong = param.args[1];
                    sPreStartRunnerStrong = param.args[3];
                    sPreStartIntent = intentObj;
                    sPreStartPkg = extractPackageFromIntent(intentObj);
                    sPreStartCaptureMs = SystemClock.uptimeMillis();
                    Context ctx = null;
                    boolean isWidget = false;
                    if (param.args[2] instanceof View) {
                        View v = (View) param.args[2];
                        ctx = v.getContext();
                        isWidget = isWidgetView(v);
                        if (isWidget) {
                            initRuntimeOnce();
                            float vw = getWidgetWidthPx(v);
                            float openSx = (vw > 1f)
                                    ? Math.max(0.20f, Math.min(0.88f, vw / Math.max(1f, sScreenW)))
                                    : 0.42f;
                            sActiveWidgetOpenEndSx = openSx;
                            sWidgetOpenSetNs = System.nanoTime();
                            sLastIconLaunchNs = System.nanoTime();
                        } else {
                            sLastIconLaunchNs = System.nanoTime();
                            markOpenLaunchStarted();
                            Drawable icon = extractIconFromView(v);
                            if (icon != null) {
                                sPreStartIconRef = new WeakReference<Drawable>(icon);
                            }
                        }
                    } else {
                        sLastIconLaunchNs = System.nanoTime();
                        markOpenLaunchStarted();
                    }
                    sPreStartIsWidget = isWidget;
                    if (ctx == null && mHelperGetLauncher != null && param.thisObject != null) {
                        try {
                            Object l = mHelperGetLauncher.invoke(param.thisObject);
                            if (l instanceof Context) ctx = (Context) l;
                        } catch (Throwable ignored) {}
                    }
                    if (ctx != null) {
                        sLauncherCtxRef = new WeakReference<Context>(ctx);
                    }
                    if (!isWidget && sPreStartPkg != null) {
                        LaunchLatencyBooster.onPreStartTouchDown(ctx, sPreStartPkg);
                    }
                }
            });

            // 1b) Track created LauncherThumbSurface & warm software PackageManager icon cache asynchronously
            XposedBridge.hookAllMethods(thumbCls, "createThumbSurface", new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    if (param.getResult() instanceof SurfaceControl) {
                        trackColdThumbSc((SurfaceControl) param.getResult());
                    }
                    if (!FoldConfig.sEnabled || !FoldConfig.sInstantLaunch || sPreStartIsWidget) return;
                    final String pkg = sPreStartPkg;
                    if (pkg == null || pkg.isEmpty() || "com.android.launcher".equals(pkg)) return;
                    if (sIconDrawableCache.containsKey(pkg) || sSplashIconBmpCache.containsKey(pkg)) return;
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
            //    and start clean fadeout when showAppWindowDirectly shows the real window!
            XposedBridge.hookAllMethods(helperV2Cls, "updateAppLaunchWindowAnim", new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    sPreStartHandoffUntilNs = System.nanoTime() + 1_200_000_000L;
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
                        handoffColdThumbToTaskLeashNow();
                        scheduleColdThumbAutoRelease();
                    }
                }
            });

            // 3) Intercept preStartResult(false) on genuinely cold launches ONLY (skip warm running apps!):
            XposedBridge.hookAllMethods(cbCls, "preStartResult", new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    if (!FoldConfig.sEnabled || !FoldConfig.sInstantLaunch) return;
                    if (param.args == null || param.args.length < 1) return;
                    String cbPkg = null;
                    try {
                        if (fCallbackPkg != null) {
                            Object p = fCallbackPkg.get(param.thisObject);
                            if (p instanceof String) cbPkg = (String) p;
                        }
                    } catch (Throwable ignored) {}
                    if (sColdPreStartActive && cbPkg != null && cbPkg.equals(sPreStartPkg)
                            && (SystemClock.uptimeMillis() - sColdPreStartShowMs) < 600L) {
                        param.setResult(null);
                        return;
                    }
                    if (!Boolean.FALSE.equals(param.args[0])) return;
                    if (mGetThumbSc == null) return;

                    final long tapGen = sPreStartTapGen.get();
                    String pkg = cbPkg;
                    if (pkg == null || pkg.isEmpty() || "com.android.launcher".equals(pkg)) return;

                    initRuntimeOnce();
                    SurfaceControl thumbSc;
                    try {
                        Object obj = mGetThumbSc.invoke(null);
                        if (!(obj instanceof SurfaceControl)) return;
                        thumbSc = (SurfaceControl) obj;
                        if (!thumbSc.isValid()) return;
                        trackColdThumbSc(thumbSc);
                    } catch (Throwable ignored) {
                        return;
                    }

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

                    LaunchLatencyBooster.WarmTaskInfo warm = LaunchLatencyBooster.lookupWarmTask(ctx, pkg);
                    if (warm.isWarm) {
                        long capAge = SystemClock.uptimeMillis() - sPreStartCaptureMs;
                        if (!sPreStartIsWidget && warm.taskId > 0
                                && LaunchLatencyBooster.isPreStartCallbackCurrent(
                                        tapGen, sPreStartTapGen.get(), pkg, sPreStartPkg,
                                        sPreStartShownForTap, sColdPreStartActive, capAge)) {
                            synchronized (sPaintLock) {
                                long capAgeLocked = SystemClock.uptimeMillis() - sPreStartCaptureMs;
                                if (LaunchLatencyBooster.isPreStartCallbackCurrent(
                                        tapGen, sPreStartTapGen.get(), pkg, sPreStartPkg,
                                        sPreStartShownForTap, sColdPreStartActive, capAgeLocked)
                                        && LaunchLatencyBooster.tryDrawWarmTaskSnapshot(
                                                thumbSc, warm.taskId, sScreenSizePacked)) {
                                    long capAgeAfter = SystemClock.uptimeMillis() - sPreStartCaptureMs;
                                    if (LaunchLatencyBooster.isPreStartCallbackCurrent(
                                            tapGen, sPreStartTapGen.get(), pkg, sPreStartPkg,
                                            sPreStartShownForTap, sColdPreStartActive, capAgeAfter)) {
                                        sWarmPreStartPrepared = true;
                                        param.args[0] = Boolean.TRUE;
                                    }
                                }
                            }
                        }
                        return;
                    }
                    boolean drawn = false;
                    boolean skipIcon = false;
                    if (ctx != null) {
                        Object intentObj = null;
                        Drawable viewIcon = null;
                        long capAge = SystemClock.uptimeMillis() - sPreStartCaptureMs;
                        if (capAge < 1000L) {
                            if (pkg.equals(sPreStartPkg)) {
                                intentObj = sPreStartIntent;
                                skipIcon = sPreStartIsWidget;
                                if (!skipIcon) {
                                    viewIcon = (sPreStartIconRef != null) ? sPreStartIconRef.get() : null;
                                }
                            } else if (sPreStartIsWidget && sPreStartPkg == null) {
                                skipIcon = true;
                            }
                        }
                        drawn = ensureColdSplashPrepared(thumbSc, ctx, intentObj, pkg, viewIcon, skipIcon);
                    }

                    if (drawn) {
                        param.args[0] = Boolean.TRUE;
                    }
                }
            });

            // 4) Promote prepared -> active only when PreStart animation actually starts showing.
            //    Only promote ColorOS-native PreStart thumbs (preStartResult=true) for Phone/Contacts
            //    (com.android.contacts) so normal apps are never held 950ms during parallel switches!
            XposedBridge.hookAllMethods(thumbCls, "showThumbSurface", new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    if (Boolean.TRUE.equals(param.getResult())) {
                        sPreStartShownForTap = true;
                        if (!sPreStartIsWidget) {
                            sLastIconLaunchNs = System.nanoTime();
                            sPreStartHandoffUntilNs = sLastIconLaunchNs + 1_200_000_000L;
                        }
                        boolean wasWarmPrepared = sWarmPreStartPrepared;
                        sWarmPreStartPrepared = false;
                        if (mGetThumbSc != null) {
                            try {
                                Object obj = mGetThumbSc.invoke(null);
                                if (obj instanceof SurfaceControl) trackColdThumbSc((SurfaceControl) obj);
                            } catch (Throwable ignored) {}
                        }
                        boolean isPhoneNativePreStart = isPhonePreStartPending();
                        if ((!wasWarmPrepared && sColdPreStartPrepared) || isPhoneNativePreStart) {
                            promoteColdThumbActive();
                        }
                    }
                }
            });

            // 5) Keep LauncherThumbSurface alive briefly across mid-flight swap (needApply==false),
            //    and start smooth fadeout when needApply==true (never freeze opaque indefinitely!).
            XposedBridge.hookAllMethods(thumbCls, "removeThumbSurfaceIfNeeded", new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    if (!sColdPreStartActive) return;
                    long elapsed = SystemClock.uptimeMillis() - sColdPreStartShowMs;
                    long holdMs = computeColdPreStartHoldMs();
                    if (elapsed >= 0L && elapsed < holdMs) {
                        boolean needApply = param.args != null && param.args.length >= 3 && Boolean.TRUE.equals(param.args[2]);
                        if (needApply) {
                            snapColdThumbFullscreen(param.args[1]);
                            if (mGetThumbSc != null) {
                                try {
                                    Object obj = mGetThumbSc.invoke(null);
                                    if (obj instanceof SurfaceControl && ((SurfaceControl) obj).isValid()) {
                                        startColdThumbFadeOut((SurfaceControl) obj);
                                    }
                                } catch (Throwable ignored) {}
                            }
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
                    sWarmPreStartPrepared = false;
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
                    sPreStartTapGen.incrementAndGet();
                    sColdPreStartActive = false;
                    sColdPreStartPrepared = false;
                    sWarmPreStartPrepared = false;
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

            // 8) Allow Instant Cold Launch when only an app-transition is finishing,
            //    and guard onResume against tearing down a freshly-started cold launch!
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
                    Class<?> qtmBaseCls = cl.loadClass("com.android.launcher3.QuickstepTransitionManager");
                    XposedBridge.hookAllMethods(qtmBaseCls, "isAppTransitionAnimRunning", allowParallelPreStart);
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
                                Context ctx = (sLauncherCtxRef != null) ? sLauncherCtxRef.get() : null;
                                if (ctx == null || isAppWarmForPreStart(ctx, sPreStartPkg)) {
                                    return;
                                }
                                Object scObj = mGetThumbSc.invoke(null);
                                if (scObj instanceof SurfaceControl && ((SurfaceControl) scObj).isValid()) {
                                    SurfaceControl thumbSc = (SurfaceControl) scObj;
                                    trackColdThumbSc(thumbSc);
                                    boolean skipIcon = sPreStartIsWidget;
                                    Drawable viewIcon = (!skipIcon && sPreStartIconRef != null) ? sPreStartIconRef.get() : null;
                                    if (ensureColdSplashPrepared(
                                            thumbSc, ctx, sPreStartIntent, sPreStartPkg, viewIcon, skipIcon)) {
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
                        if ((sColdPreStartActive || sColdPreStartPrepared) && sinceStartMs <= 100L) {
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
                        synchronized (sPaintLock) {
                            if (!sColdPreStartActive || sColdFadeAnim != va || !thumbSc.isValid()) {
                                anim.cancel();
                                return;
                            }
                            float a = ((Float) anim.getAnimatedValue()).floatValue();
                            long thumbPtr = extractScPtr(thumbSc);
                            if (thumbPtr != 0L && FoldMath.isLoaded()
                                    && (FoldMath.getDirectGuiCaps() & FoldMath.CAP_TX_POOL) != 0) {
                                if (FoldMath.nativeCommitThumbAlpha(thumbPtr, a, 0) > 0) {
                                    return;
                                }
                            }
                            SurfaceControl.Transaction tx = new SurfaceControl.Transaction();
                            try {
                                tx.setAlpha(thumbSc, a);
                                tx.apply();
                            } catch (Throwable ignored) {
                            } finally {
                                tx.close();
                            }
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
        if (mGetThumbSc == null) return;
        SurfaceControl thumbSc = null;
        try {
            synchronized (sPaintLock) {
                Object scObj = mGetThumbSc.invoke(null);
                if (!(scObj instanceof SurfaceControl)) return;
                thumbSc = (SurfaceControl) scObj;
                if (!thumbSc.isValid()) {
                    releaseColdThumbSurfaceNow();
                    return;
                }
                trackColdThumbSc(thumbSc);
                SurfaceControl taskLeash = sColdShowDirectParent;
                thumbSc = fallbackJavaHandoff(thumbSc, taskLeash);
            }
            if (thumbSc != null) {
                startColdThumbFadeOut(thumbSc);
            }
        } catch (Throwable ignored) {}
    }

    private static SurfaceControl fallbackJavaHandoff(SurfaceControl thumbSc, SurfaceControl taskLeash) {
        SurfaceControl.Transaction tx = new SurfaceControl.Transaction();
        try {
            if (taskLeash != null && taskLeash.isValid()) {
                tx.reparent(thumbSc, taskLeash);
                try {
                    if (mTxSetLayer == null) {
                        mTxSetLayer = SurfaceControl.Transaction.class
                                .getMethod("setLayer", SurfaceControl.class, int.class);
                    }
                    mTxSetLayer.invoke(tx, thumbSc, Integer.valueOf(Integer.MAX_VALUE));
                } catch (Throwable ignored) {}
            }
            tx.setMatrix(thumbSc, 1f, 0f, 0f, 1f);
            if (sMatrix4x4Supported && mTxSetMatrix4x4 != null) {
                try { mTxSetMatrix4x4.invoke(tx, thumbSc, IDENTITY_16); } catch (Throwable ignored) {}
            }
            if (sWarpSupported && mSetWarpEffect != null) {
                try { mSetWarpEffect.invoke(tx, thumbSc, false, IDENTITY_WARP_24); } catch (Throwable ignored) {}
            }
            clearColdThumbSurfState(thumbSc);
            tx.setPosition(thumbSc, 0f, 0f);
            tx.setWindowCrop(thumbSc, Math.max(1, Math.round(sScreenW)), Math.max(1, Math.round(sScreenH)));
            tx.setCornerRadius(thumbSc, 0f);
            tx.setAlpha(thumbSc, 1f);
            tx.show(thumbSc);
            tx.apply();
            return thumbSc;
        } finally {
            tx.close();
        }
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

    private static void clearColdThumbSurfState(SurfaceControl thumbSc) {
        if (thumbSc == null) return;
        long scPtr = extractScPtr(thumbSc);
        if (scPtr != 0L && FoldMath.isLoaded()) {
            FoldMath.nativeClearSurfaceSlot(scPtr);
        }
        SurfState st = getSurfState(thumbSc);
        if (st != null) {
            synchronized (st) {
                st.isTilted = false;
                st.isWarped = false;
                st.curWeight = 0f;
            }
        }
    }

    private static void clearColdThumbWarpProps(Object props, SurfaceControl thumbSc) {
        if (props == null || thumbSc == null) return;
        if (sMatrix4x4Supported && mSetMatrix4x4 != null) {
            invokeSetMatrix4x4(props, IDENTITY_16);
        }
        if (sWarpSupported) {
            invokeSetWarpEffectFromProps(props, thumbSc, false, IDENTITY_WARP_24);
        }
        clearColdThumbSurfState(thumbSc);
    }

    private static void resetThumbSurfaceFullscreenProps(Object props, SurfaceControl thumbSc) throws Throwable {
        Matrix mat = TL_THUMB_MAT.get();
        float[] mv = TL_M9.get();
        mv[0] = 1f; mv[1] = 0f; mv[2] = 0f;
        mv[3] = 0f; mv[4] = 1f; mv[5] = 0f;
        mv[6] = 0f; mv[7] = 0f; mv[8] = 1f;
        mat.setValues(mv);
        mPropsSetMatrix.invoke(props, mat);
        clearColdThumbWarpProps(props, thumbSc);
        Rect crop = TL_CROP_TMP.get();
        crop.set(0, 0, Math.max(1, Math.round(sScreenW)), Math.max(1, Math.round(sScreenH)));
        mPropsSetCrop.invoke(props, crop);
        if (mPropsSetAlpha != null) {
            mPropsSetAlpha.invoke(props, Float.valueOf(1f));
        }
        mPropsSetCorner3.invoke(props, Float.valueOf(0f), Float.valueOf(0f), Integer.valueOf(0));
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
            resetThumbSurfaceFullscreenProps(props, thumbSc);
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
            resetThumbSurfaceFullscreenProps(props, thumbSc);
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

    private static volatile Class<?> sCachedCompCls = null;
    private static volatile Method sCachedCompMethod = null;
    private static volatile Class<?> sCachedIconMethodCls = null;
    private static volatile Method sCachedIconMethod = null;
    private static volatile Class<?> sCachedCsDrawableCls = null;
    private static volatile Method sCachedCsMethod = null;
    private static volatile Class<?> sCachedCsCls = null;
    private static volatile Method sCachedNewDrawableMethod = null;

    private static Drawable extractIconFromView(View v) {
        if (v == null) return null;
        Class<?> vc = v.getClass();
        try {
            // Fast path: BubbleTextView / TextView compound top drawable (already loaded in RAM!)
            Method mComp = (vc == sCachedCompCls) ? sCachedCompMethod : null;
            if (mComp == null) {
                mComp = vc.getMethod("getCompoundDrawables");
                sCachedCompMethod = mComp;
                sCachedCompCls = vc;
            }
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
            Method mIcon = (vc == sCachedIconMethodCls) ? sCachedIconMethod : null;
            if (mIcon == null) {
                mIcon = vc.getMethod("getIcon");
                sCachedIconMethod = mIcon;
                sCachedIconMethodCls = vc;
            }
            Object res = mIcon.invoke(v);
            if (res instanceof Drawable) return cloneDrawableSafe((Drawable) res);
        } catch (Throwable ignored) {}
        return null;
    }

    private static Drawable cloneDrawableSafe(Drawable d) {
        if (d == null) return null;
        try {
            Class<?> dc = d.getClass();
            Method mCs = (dc == sCachedCsDrawableCls) ? sCachedCsMethod : null;
            if (mCs == null) {
                mCs = dc.getMethod("getConstantState");
                sCachedCsMethod = mCs;
                sCachedCsDrawableCls = dc;
            }
            Object cs = mCs.invoke(d);
            if (cs != null) {
                Class<?> csc = cs.getClass();
                Method mNew = (csc == sCachedCsCls) ? sCachedNewDrawableMethod : null;
                if (mNew == null) {
                    mNew = csc.getMethod("newDrawable");
                    sCachedNewDrawableMethod = mNew;
                    sCachedCsCls = csc;
                }
                Object nd = mNew.invoke(cs);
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
            try {
                mCanvasDrawBitmap = Canvas.class.getMethod("drawBitmap", Bitmap.class, float.class, float.class, Paint.class);
            } catch (Throwable ignored) {
                mCanvasDrawBitmap = null;
            }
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

    private static Bitmap renderDrawableToBitmap(Drawable d, int size) {
        if (d == null || size <= 0) return null;
        Bitmap bmp = null;
        Rect prevBounds = null;
        try {
            prevBounds = d.copyBounds();
            bmp = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888);
            Canvas c = new Canvas(bmp);
            d.setBounds(0, 0, size, size);
            d.draw(c);
            return bmp;
        } catch (Throwable ignored) {
            if (bmp != null) {
                try { bmp.recycle(); } catch (Throwable ignored2) {}
            }
            return null;
        } finally {
            if (prevBounds != null && !prevBounds.isEmpty()) {
                try { d.setBounds(prevBounds); } catch (Throwable ignored3) {}
            }
        }
    }

    private static Bitmap getOrBuildSplashBitmap(
            Context ctx, Object intentObj, String pkg, Drawable viewIcon, int iconSize) {
        if (pkg == null || pkg.isEmpty() || iconSize <= 0) return null;
        Bitmap cachedBmp = sSplashIconBmpCache.get(pkg);
        if (cachedBmp != null && !cachedBmp.isRecycled() && cachedBmp.getWidth() == iconSize) {
            return cachedBmp;
        }
        Bitmap bmp = renderDrawableToBitmap(viewIcon, iconSize);
        if (bmp == null) {
            Drawable cachedDrw = sIconDrawableCache.get(pkg);
            if (cachedDrw == null) {
                cachedDrw = resolvePackageManagerIcon(ctx, intentObj, pkg);
            }
            bmp = renderDrawableToBitmap(cachedDrw, iconSize);
        }
        if (bmp != null) {
            if (sSplashIconBmpCache.size() >= 8) {
                java.util.Iterator<String> it = sSplashIconBmpCache.keySet().iterator();
                if (it.hasNext()) {
                    String evictKey = it.next();
                    if (!pkg.equals(evictKey)) {
                        sSplashIconBmpCache.remove(evictKey);
                    }
                }
            }
            sSplashIconBmpCache.put(pkg, bmp);
        }
        return bmp;
    }

    private static boolean isPhonePreStartPending() {
        return ("com.android.contacts".equals(sPreStartPkg)
                || "com.google.android.dialer".equals(sPreStartPkg))
                && FoldConfig.sEnabled && FoldConfig.sInstantLaunch
                && !sPreStartIsWidget && !sColdPreStartActive
                && (SystemClock.uptimeMillis() - sPreStartCaptureMs) < 1200L;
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

    private static void ensureWidgetMethodsInit() {
        if (sWidgetCheckInit) return;
        try {
            cAppWidgetHostView = Class.forName("android.appwidget.AppWidgetHostView");
        } catch (Throwable ignored) {}
        try {
            mViewGetParent = View.class.getMethod("getParent");
        } catch (Throwable ignored) {}
        try {
            mViewGetTag = View.class.getMethod("getTag");
        } catch (Throwable ignored) {}
        sWidgetCheckInit = true;
    }

    private static Object getViewTagSafe(Object v) {
        if (!(v instanceof View)) return null;
        ensureWidgetMethodsInit();
        if (mViewGetTag == null) return null;
        try {
            return mViewGetTag.invoke(v);
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static float getWidgetWidthPx(View v) {
        if (v == null) return 0f;
        float bestW = v.getWidth();
        try {
            ensureWidgetMethodsInit();
            Object cur = v;
            for (int i = 0; i < 10 && cur instanceof View; i++) {
                View cv = (View) cur;
                String clsName = cv.getClass().getName();
                int w = cv.getWidth();
                if (w > bestW) {
                    bestW = w;
                }
                if ((cAppWidgetHostView != null && cAppWidgetHostView.isInstance(cv))
                        || clsName.contains("AppWidget")
                        || clsName.contains("LauncherCard")
                        || clsName.contains("GroupCard")
                        || clsName.contains("USCard")
                        || clsName.contains("CardHost")) {
                    if (w > 1f) return (float) w;
                }
                cur = (mViewGetParent != null) ? mViewGetParent.invoke(cv) : null;
            }
        } catch (Throwable ignored) {}
        return bestW;
    }

    private static boolean isWidgetView(View v) {
        if (v == null) return false;
        try {
            ensureWidgetMethodsInit();
            if (v.getWidth() > 0 && v.getHeight() > 0
                    && v.getWidth() > Math.round(v.getHeight() * 1.45f)) {
                return true;
            }
            Object cur = v;
            for (int i = 0; i < 10 && cur != null; i++) {
                String clsName = cur.getClass().getName();
                if ((cAppWidgetHostView != null && cAppWidgetHostView.isInstance(cur))
                        || clsName.contains("AppWidget")
                        || clsName.contains("LauncherCard")
                        || clsName.contains("GroupCard")
                        || clsName.contains("USCard")
                        || clsName.contains("CardHost")) {
                    return true;
                }
                Object tag = getViewTagSafe(cur);
                if (tag != null) {
                    String tagName = tag.getClass().getName();
                    if (tagName.contains("LauncherCardInfo") || tagName.contains("AppWidget")) {
                        return true;
                    }
                    if (!sItemSpanChecked && (tagName.contains("ItemInfo") || tagName.contains("ShortcutInfo"))) {
                        fItemSpanX = findFieldInHierarchy(tag.getClass(), "spanX");
                        fItemSpanY = findFieldInHierarchy(tag.getClass(), "spanY");
                        sItemSpanChecked = true;
                    }
                    if (fItemSpanX != null && fItemSpanY != null) {
                        try {
                            if (fItemSpanX.getDeclaringClass().isInstance(tag)) {
                                int sx = fItemSpanX.getInt(tag);
                                int sy = fItemSpanY.getInt(tag);
                                if (sx > 1 || sy > 1) {
                                    return true;
                                }
                            }
                        } catch (Throwable ignored) {}
                    }
                }
                cur = (mViewGetParent != null) ? mViewGetParent.invoke(cur) : null;
            }
        } catch (Throwable ignored) {}
        return false;
    }

    private static boolean ensureColdSplashPrepared(
            SurfaceControl thumbSc, Context ctx, Object intentObj, String pkg,
            Drawable viewIcon, boolean skipIcon) {
        synchronized (sPaintLock) {
            if (sColdPreStartActive || sPreStartShownForTap) return false;
            if (sColdPreStartPrepared) return true;
            if (drawColdPreStartSplash(thumbSc, ctx, intentObj, pkg, viewIcon, skipIcon)) {
                sColdPreStartPrepared = true;
                return true;
            }
            return false;
        }
    }

    private static boolean drawColdPreStartSplash(
            SurfaceControl thumbSc, Context ctx, Object intentObj, String pkg,
            Drawable viewIcon, boolean skipIcon) {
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

        int estIconSize = Math.max(48, Math.round(Math.min(sScreenW, sScreenH) * 0.25f));
        Bitmap preBmp = skipIcon ? null : getOrBuildSplashBitmap(ctx, intentObj, pkg, viewIcon, estIconSize);

        Object surface = null;
        Canvas canvas = null;
        try {
            if (!thumbSc.isValid()) return false;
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
            if (!skipIcon) {
                int iconSize = Math.max(48, Math.round(Math.min(w, h) * 0.25f));
                Bitmap bmp = (preBmp != null && !preBmp.isRecycled() && preBmp.getWidth() == iconSize)
                        ? preBmp
                        : getOrBuildSplashBitmap(ctx, intentObj, pkg, viewIcon, iconSize);
                boolean drewIcon = false;
                if (bmp != null && !bmp.isRecycled() && mCanvasDrawBitmap != null) {
                    try {
                        int left = (w - iconSize) / 2;
                        int top = (h - iconSize) / 2;
                        mCanvasDrawBitmap.invoke(canvas, bmp, Float.valueOf((float) left), Float.valueOf((float) top), null);
                        drewIcon = true;
                    } catch (Throwable ignored) {}
                }
                if (!drewIcon) {
                    Drawable fallback = (viewIcon != null) ? viewIcon : resolvePackageManagerIcon(ctx, intentObj, pkg);
                    if (fallback != null) {
                        try {
                            drawIconCentered(fallback, canvas, w, h);
                        } catch (Throwable ignored) {}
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
