package me.rk.foldmotion;

import android.content.ComponentName;
import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Rect;
import android.os.Looper;
import android.os.SystemClock;
import android.view.SurfaceControl;

import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadFactory;

import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;

/**
 * Zero-Latency App Launch Pipeline for ColorOS 16 OplusLauncher (com.android.launcher).
 *
 * Cuts tap-to-first-frame and tap-to-window-reveal latency without altering blur or
 * animation curves:
 *  1) Tightens OplusItemClickHandler.isFastClick / isFastDownForPreStart from 200ms -> 55ms
 *     so rapid parallel switching never drops taps or skips PreStart3.
 *  2) Restores ACTION_DOWN OplusActivityManager.startProcess(pkg, userId) asynchronously
 *     on anim_level=2 (60-90ms head start before finger lift), deduped 400ms per package.
 *  3) Renders live warm TaskSnapshot (HardwareBuffer zero-copy setBuffer or bounded low-res
 *     CPU lockCanvas fallback) into LauncherThumbSurface when preStartResult returns false
 *     for a fullscreen warm app, giving 0ms WMS-wait launch on ACTION_UP without cold-hold.
 *  4) Enables CustomRectFSpringAnim.setDoFirstFrameOnCurrentThread(true) on main-thread open
 *     launches to skip the 1-VSync (11-16ms) initial frame wait.
 *  5) Elevates com.android.launcher main UI thread priority to nice=-8 only if currently
 *     worse than -8 (never downgrades -10 TOP_APP_BOOST).
 */
final class LaunchLatencyBooster {
    private static final String TAG = "FoldMotion.Latency";

    static final int SNAPSHOT_REJECT = 0;
    static final int SNAPSHOT_ZERO_COPY = 1;
    static final int SNAPSHOT_SCALED_CPU = 2;

    // HardwareBuffer.USAGE_PROTECTED_CONTENT = 1L << 14
    private static final long USAGE_PROTECTED_CONTENT = 0x4000L;
    // Cap CPU readback fallback to low-res snapshots (~540x1204 = 650K px) to avoid 10-15MB stalls
    private static final long MAX_CPU_FALLBACK_PIXELS = 1_500_000L;

    private static final long FAST_CLICK_DEBOUNCE_MS = 55L;
    private static final long PREWAKE_DEDUPE_MS = 400L;
    private static final long WARM_TASK_CACHE_MS = 250L;
    private static final long PRIORITY_REAPPLY_MS = 15_000L;

    static final class WarmTaskInfo {
        final String pkg;
        final int taskId;
        final boolean isWarm;
        final long uptimeMs;

        WarmTaskInfo(String pkg, int taskId, boolean isWarm, long uptimeMs) {
            this.pkg = pkg;
            this.taskId = taskId;
            this.isWarm = isWarm;
            this.uptimeMs = uptimeMs;
        }
    }

    // Debounce timestamps (monotonic uptimeMillis)
    private static volatile long sLastFastClickMs = 0L;
    private static volatile long sLastFastDownMs = 0L;

    // Pre-wake dedupe & background worker
    private static volatile String sLastPreWakePkg = null;
    private static volatile long sLastPreWakeMs = 0L;
    private static volatile ExecutorService sPreWakeExec = null;

    // Atomic warm taskId lookup cache & safely-published RunningTaskInfo reflection
    private static volatile Object sCachedActivityManager = null;
    private static volatile Method mCtxGetSystemService = null;
    private static volatile Method mAmGetRunningTasks = null;
    private static volatile boolean sRtiFieldsInit = false;
    private static volatile Field fRtiTaskId = null;
    private static volatile Field fRtiTopActivity = null;
    private static volatile Field fRtiBaseActivity = null;
    private static volatile Field fRtiNumRunning = null;
    private static volatile Field fRtiConfiguration = null;
    private static volatile Field fCfgWindowConfiguration = null;
    private static volatile Method mWinCfgGetWindowingMode = null;
    private static volatile Method mRtiGetWindowingMode = null;
    private static volatile WarmTaskInfo sWarmCache = null;

    // OplusActivityManager.startProcess reflection
    private static volatile boolean sOamInit = false;
    private static volatile Object sOamInstance = null;
    private static volatile Method mOamStartProcess = null;
    private static volatile int sMyUserId = 0;

    // android.os.Process priority reflection
    private static volatile boolean sProcessInit = false;
    private static volatile Method mProcMyPid = null;
    private static volatile Method mProcMyUid = null;
    private static volatile Method mProcGetThreadPriority = null;
    private static volatile Method mProcSetThreadPriority = null;
    private static volatile long sLastPriorityBoostMs = 0L;

    // ActivityTaskManager.getTaskSnapshot + HardwareBuffer + Surface/Transaction reflection
    private static volatile boolean sSnapApiInit = false;
    private static volatile boolean sSnapApiOk = false;
    private static volatile Object sAtmService = null;
    private static volatile Method mAtmGetTaskSnapshot2 = null;
    private static volatile Method mAtmGetTaskSnapshot3 = null;
    private static volatile Method mSnapGetHardwareBuffer = null;
    private static volatile Method mSnapGetColorSpace = null;
    private static volatile Method mSnapContainsSecureLayers = null;
    private static volatile Method mSnapGetOrientation = null;
    private static volatile Method mHwBufGetWidth = null;
    private static volatile Method mHwBufGetHeight = null;
    private static volatile Method mHwBufGetUsage = null;
    private static volatile Method mHwBufClose = null;
    private static volatile Method mTxSetBuffer = null;
    private static volatile Method mTxSetColorSpace = null;
    private static volatile Method mBmpWrapHwBuf = null;
    private static volatile Method mBmpCopy = null;
    private static volatile Method mBmpRecycle = null;
    private static volatile Object sConfigArgb8888 = null;
    private static volatile Constructor<?> ctorSurfaceFromSc = null;
    private static volatile Method mSurfaceLockCanvas = null;
    private static volatile Method mSurfaceUnlockAndPost = null;
    private static volatile Method mSurfaceRelease = null;
    private static volatile Method mCanvasGetWidth = null;
    private static volatile Method mCanvasGetHeight = null;
    private static volatile Method mCanvasDrawBitmapRect = null;
    private static final Paint sFilterPaint = new Paint(Paint.FILTER_BITMAP_FLAG);

    // CustomRectFSpringAnim.setDoFirstFrameOnCurrentThread reflection
    private static volatile Method mCrsaSetDoFirstFrame = null;
    private static volatile boolean sCrsaFirstFrameMissing = false;
    private static volatile Thread sMainThread = null;

    private LaunchLatencyBooster() {}

    // -------------------------------------------------------------------------
    // Pure decision helpers (unit-tested directly on JVM)
    // -------------------------------------------------------------------------

    static boolean shouldDebounce(long lastMs, long nowMs, long thresholdMs) {
        if (lastMs <= 0L) return false;
        long delta = Math.abs(nowMs - lastMs);
        return delta <= thresholdMs;
    }

    static boolean shouldDispatchPreWake(
            String pkg, String lastPkg, long lastMs, long nowMs, long dedupeMs) {
        if (pkg == null || pkg.isEmpty() || "com.android.launcher".equals(pkg)) {
            return false;
        }
        if (pkg.equals(lastPkg) && lastMs > 0L) {
            long elapsed = nowMs - lastMs;
            if (elapsed >= 0L && elapsed <= dedupeMs) {
                return false;
            }
        }
        return true;
    }

    static int classifySnapshotMode(int bufW, int bufH, int screenW, int screenH) {
        if (bufW <= 0 || bufH <= 0 || screenW <= 0 || screenH <= 0) {
            return SNAPSHOT_REJECT;
        }
        boolean bufLandscape = bufW > bufH;
        boolean scrLandscape = screenW > screenH;
        if (bufLandscape != scrLandscape) {
            return SNAPSHOT_REJECT;
        }
        float bufRatio = (float) bufW / (float) bufH;
        float scrRatio = (float) screenW / (float) screenH;
        float relDiff = Math.abs(bufRatio - scrRatio) / Math.max(0.001f, scrRatio);
        if (relDiff > 0.25f) {
            return SNAPSHOT_REJECT;
        }
        if (bufW == screenW && bufH == screenH) {
            return SNAPSHOT_ZERO_COPY;
        }
        if ((long) bufW * (long) bufH <= MAX_CPU_FALLBACK_PIXELS) {
            return SNAPSHOT_SCALED_CPU;
        }
        return SNAPSHOT_REJECT;
    }

    static int classifySecureSnapshotMode(
            boolean containsSecureLayers, long hwUsage, int snapOrientation,
            int bufW, int bufH, int screenW, int screenH) {
        if (containsSecureLayers || (hwUsage & USAGE_PROTECTED_CONTENT) != 0L) {
            return SNAPSHOT_REJECT;
        }
        if (screenW <= 0 || screenH <= 0) {
            return SNAPSHOT_REJECT;
        }
        if (snapOrientation == 1 || snapOrientation == 2) {
            int expectedOrientation = (screenW > screenH) ? 2 : 1;
            if (snapOrientation != expectedOrientation) {
                return SNAPSHOT_REJECT;
            }
        }
        return classifySnapshotMode(bufW, bufH, screenW, screenH);
    }

    static boolean isFullscreenWindowingMode(int windowingMode) {
        // 0 = WINDOWING_MODE_UNDEFINED, 1 = WINDOWING_MODE_FULLSCREEN
        return windowingMode == 0 || windowingMode == 1;
    }

    static boolean isPreStartCallbackCurrent(
            long tapGen, long currentTapGen, String cbPkg, String currentPkg,
            boolean shownForTap, boolean coldActive, long capAgeMs) {
        if (tapGen != currentTapGen) return false;
        if (shownForTap || coldActive) return false;
        if (cbPkg == null || currentPkg == null || !cbPkg.equals(currentPkg)) return false;
        return capAgeMs >= 0L && capAgeMs < 1000L;
    }

    static boolean shouldElevateThreadPriority(int currentNice, int targetNice) {
        // Lower numerical nice = higher priority; never downgrade (e.g., -10 -> -8)
        return currentNice > targetNice;
    }

    static boolean isWarmCacheEntryValid(
            WarmTaskInfo entry, String pkg, long nowMs, long ttlMs) {
        if (entry == null || pkg == null || !pkg.equals(entry.pkg)) return false;
        long age = nowMs - entry.uptimeMs;
        return age >= 0L && age < ttlMs;
    }

    static long packScreenSize(int width, int height) {
        return (((long) Math.max(1, width)) << 32) | (Math.max(1, height) & 0xFFFFFFFFL);
    }

    static int unpackScreenWidth(long packed) {
        return (int) (packed >>> 32);
    }

    static int unpackScreenHeight(long packed) {
        return (int) (packed & 0xFFFFFFFFL);
    }

    // -------------------------------------------------------------------------
    // Installation & hooks
    // -------------------------------------------------------------------------

    static void install(ClassLoader cl) {
        try {
            Looper ml = Looper.getMainLooper();
            if (ml != null) {
                Object th = ml.getClass().getMethod("getThread").invoke(ml);
                if (th instanceof Thread) sMainThread = (Thread) th;
            }
        } catch (Throwable ignored) {}
        if (sMainThread == null) sMainThread = Thread.currentThread();

        int hooked = 0;

        // 1) Tighten 200ms click & PreStart debounce -> 55ms for rapid parallel switching
        try {
            Class<?> clickCls = cl.loadClass("com.android.launcher3.touch.OplusItemClickHandler");
            hooked += XposedBridge.hookAllMethods(clickCls, "isFastClick", new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    if (!FoldConfig.sEnabled) return;
                    long now = SystemClock.uptimeMillis();
                    if (shouldDebounce(sLastFastClickMs, now, FAST_CLICK_DEBOUNCE_MS)) {
                        param.setResult(Boolean.TRUE);
                    } else {
                        sLastFastClickMs = now;
                        param.setResult(Boolean.FALSE);
                    }
                }
            }).isEmpty() ? 0 : 1;

            hooked += XposedBridge.hookAllMethods(clickCls, "isFastDownForPreStart", new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    if (!FoldConfig.sEnabled) return;
                    long now = SystemClock.uptimeMillis();
                    if (shouldDebounce(sLastFastDownMs, now, FAST_CLICK_DEBOUNCE_MS)) {
                        param.setResult(Boolean.TRUE);
                    } else {
                        sLastFastDownMs = now;
                        param.setResult(Boolean.FALSE);
                    }
                }
            }).isEmpty() ? 0 : 1;
        } catch (Throwable ignored) {}

        // 2) Elevate com.android.launcher main UI thread priority (only if worse than -8)
        int effNice = elevateLauncherUiPriority(true);

        // 3) Pre-warm OplusActivityManager & TaskSnapshot reflection on background thread
        getPreWakeExecutor().execute(new Runnable() {
            @Override
            public void run() {
                initOamStartProcessOnce();
                initSnapshotApisOnce();
            }
        });

        XposedBridge.log(TAG + ": Zero-latency launch hooks active (debounce=" + hooked
                + ", uiNice=" + effNice + ")");
    }

    static void onPreStartTouchDown(Context ctx, final String pkg) {
        if (!FoldConfig.sEnabled || !FoldConfig.sInstantLaunch) return;
        long now = SystemClock.uptimeMillis();

        final boolean needPrioRefresh = (now - sLastPriorityBoostMs) >= PRIORITY_REAPPLY_MS;
        final boolean doPreWake = shouldDispatchPreWake(
                pkg, sLastPreWakePkg, sLastPreWakeMs, now, PREWAKE_DEDUPE_MS);
        if (!doPreWake && !needPrioRefresh) return;

        if (doPreWake) {
            sLastPreWakePkg = pkg;
            sLastPreWakeMs = now;
        }

        getPreWakeExecutor().execute(new Runnable() {
            @Override
            public void run() {
                if (needPrioRefresh) {
                    elevateLauncherUiPriority(false);
                }
                if (doPreWake) {
                    initOamStartProcessOnce();
                    Object oam = sOamInstance;
                    Method m = mOamStartProcess;
                    if (oam != null && m != null) {
                        try {
                            m.invoke(oam, pkg, Integer.valueOf(sMyUserId));
                        } catch (Throwable ignored) {}
                    }
                }
            }
        });
    }

    static WarmTaskInfo lookupWarmTask(Context ctx, String pkg) {
        long now = SystemClock.uptimeMillis();
        if (ctx == null || pkg == null || pkg.isEmpty()) {
            return new WarmTaskInfo("", -1, false, now);
        }
        WarmTaskInfo cached = sWarmCache;
        if (isWarmCacheEntryValid(cached, pkg, now, WARM_TASK_CACHE_MS)) {
            return cached;
        }
        int foundTaskId = -1;
        boolean foundWarm = false;
        try {
            Object am = sCachedActivityManager;
            if (am == null) {
                synchronized (LaunchLatencyBooster.class) {
                    am = sCachedActivityManager;
                    if (am == null) {
                        if (mCtxGetSystemService == null) {
                            mCtxGetSystemService = ctx.getClass().getMethod("getSystemService", String.class);
                        }
                        am = mCtxGetSystemService.invoke(ctx, "activity");
                        if (am != null) sCachedActivityManager = am;
                    }
                }
            }
            if (am == null) {
                return new WarmTaskInfo(pkg, -1, false, now);
            }
            Method getTasksM = mAmGetRunningTasks;
            if (getTasksM == null) {
                synchronized (LaunchLatencyBooster.class) {
                    getTasksM = mAmGetRunningTasks;
                    if (getTasksM == null) {
                        getTasksM = am.getClass().getMethod("getRunningTasks", int.class);
                        mAmGetRunningTasks = getTasksM;
                    }
                }
            }
            Object listObj = getTasksM.invoke(am, Integer.valueOf(12));
            if (!(listObj instanceof List)) {
                return new WarmTaskInfo(pkg, -1, false, now);
            }
            List<?> list = (List<?>) listObj;
            for (int i = 0; i < list.size(); i++) {
                Object rti = list.get(i);
                if (rti == null) continue;
                try {
                    initRtiFieldsOnce(rti.getClass());
                    if (fRtiNumRunning != null && fRtiNumRunning.getInt(rti) <= 0) {
                        continue;
                    }
                    Object topObj = (fRtiTopActivity != null) ? fRtiTopActivity.get(rti) : null;
                    Object baseObj = (fRtiBaseActivity != null) ? fRtiBaseActivity.get(rti) : null;
                    String topPkg = (topObj instanceof ComponentName)
                            ? ((ComponentName) topObj).getPackageName() : null;
                    String basePkg = (baseObj instanceof ComponentName)
                            ? ((ComponentName) baseObj).getPackageName() : null;
                    if (pkg.equals(topPkg) || pkg.equals(basePkg)) {
                        foundWarm = true;
                        int winMode = extractWindowingMode(rti);
                        if (isFullscreenWindowingMode(winMode) && fRtiTaskId != null) {
                            int tid = fRtiTaskId.getInt(rti);
                            if (tid > 0) {
                                foundTaskId = tid;
                            }
                        }
                        break;
                    }
                } catch (Throwable ignored) {}
            }
        } catch (Throwable ignored) {}
        WarmTaskInfo result = new WarmTaskInfo(pkg, foundTaskId, foundWarm, now);
        sWarmCache = result;
        return result;
    }

    static void invalidateWarmCache() {
        sWarmCache = null;
    }

    static boolean tryDrawWarmTaskSnapshot(
            SurfaceControl thumbSc, int taskId, long packedScreenSize) {
        if (thumbSc == null || taskId <= 0 || !thumbSc.isValid()) return false;
        initSnapshotApisOnce();
        if (!sSnapApiOk || sAtmService == null) return false;

        Object snapshot = fetchTaskSnapshot(taskId, false);
        Object hwBuf = extractHardwareBufferQuietly(snapshot);
        if (hwBuf == null) {
            snapshot = fetchTaskSnapshot(taskId, true);
            hwBuf = extractHardwareBufferQuietly(snapshot);
        }
        if (snapshot == null || hwBuf == null) return false;

        try {
            boolean containsSecure = false;
            if (mSnapContainsSecureLayers != null) {
                try {
                    containsSecure = Boolean.TRUE.equals(mSnapContainsSecureLayers.invoke(snapshot));
                } catch (Throwable ignored) {}
            }
            long hwUsage = 0L;
            if (mHwBufGetUsage != null) {
                try {
                    Object u = mHwBufGetUsage.invoke(hwBuf);
                    if (u instanceof Long) hwUsage = ((Long) u).longValue();
                } catch (Throwable ignored) {}
            }
            int snapOrientation = 0;
            if (mSnapGetOrientation != null) {
                try {
                    Object o = mSnapGetOrientation.invoke(snapshot);
                    if (o instanceof Integer) snapOrientation = ((Integer) o).intValue();
                } catch (Throwable ignored) {}
            }

            int bufW = ((Integer) mHwBufGetWidth.invoke(hwBuf)).intValue();
            int bufH = ((Integer) mHwBufGetHeight.invoke(hwBuf)).intValue();
            int w = unpackScreenWidth(packedScreenSize);
            int h = unpackScreenHeight(packedScreenSize);
            int mode = classifySecureSnapshotMode(
                    containsSecure, hwUsage, snapOrientation, bufW, bufH, w, h);
            if (mode == SNAPSHOT_REJECT) {
                return false;
            }
            Object colorSpace = (mSnapGetColorSpace != null)
                    ? mSnapGetColorSpace.invoke(snapshot) : null;

            // Fast zero-copy GPU path: exact 1:1 buffer dimensions -> Transaction.setBuffer
            if (mode == SNAPSHOT_ZERO_COPY && mTxSetBuffer != null) {
                return submitZeroCopyBuffer(thumbSc, hwBuf, colorSpace);
            }

            // Bounded low-res synchronous CPU lockCanvas fallback (never lockHardwareCanvas:
            // avoids RenderThread CanvasContext SIGABRT if thumbSc is released mid-frame)
            if (mode == SNAPSHOT_SCALED_CPU) {
                return drawScaledCpuSnapshot(thumbSc, hwBuf, colorSpace, w, h);
            }
            return false;
        } catch (Throwable ignored) {
            return false;
        } finally {
            closeHardwareBufferQuietly(hwBuf);
        }
    }

    static void enableFirstFrameOnCurrentThread(Object crsa) {
        if (crsa == null || sCrsaFirstFrameMissing) return;
        // Only enable synchronous first-frame step when start() is invoked on Launcher's main thread
        Thread mainT = sMainThread;
        if (mainT == null || Thread.currentThread() != mainT) {
            return;
        }
        try {
            Method m = mCrsaSetDoFirstFrame;
            if (m == null) {
                m = crsa.getClass().getMethod("setDoFirstFrameOnCurrentThread", boolean.class);
                mCrsaSetDoFirstFrame = m;
            }
            m.invoke(crsa, Boolean.TRUE);
        } catch (NoSuchMethodException e) {
            sCrsaFirstFrameMissing = true;
        } catch (Throwable ignored) {}
    }

    // -------------------------------------------------------------------------
    // Internal helpers
    // -------------------------------------------------------------------------

    private static void initRtiFieldsOnce(Class<?> rc) {
        if (sRtiFieldsInit) return;
        synchronized (LaunchLatencyBooster.class) {
            if (sRtiFieldsInit) return;
            fRtiTopActivity = findFieldInHierarchy(rc, "topActivity");
            fRtiBaseActivity = findFieldInHierarchy(rc, "baseActivity");
            fRtiNumRunning = findFieldInHierarchy(rc, "numRunning");
            Field tidF = findFieldInHierarchy(rc, "taskId");
            if (tidF == null) tidF = findFieldInHierarchy(rc, "id");
            fRtiTaskId = tidF;
            fRtiConfiguration = findFieldInHierarchy(rc, "configuration");
            try {
                mRtiGetWindowingMode = rc.getMethod("getWindowingMode");
            } catch (Throwable ignored) {}
            if (fRtiConfiguration != null) {
                try {
                    Class<?> cfgCls = fRtiConfiguration.getType();
                    fCfgWindowConfiguration = findFieldInHierarchy(cfgCls, "windowConfiguration");
                    if (fCfgWindowConfiguration != null) {
                        mWinCfgGetWindowingMode = fCfgWindowConfiguration.getType().getMethod("getWindowingMode");
                    }
                } catch (Throwable ignored) {}
            }
            sRtiFieldsInit = true;
        }
    }

    private static int extractWindowingMode(Object rti) {
        try {
            if (mRtiGetWindowingMode != null) {
                Object v = mRtiGetWindowingMode.invoke(rti);
                if (v instanceof Integer) return ((Integer) v).intValue();
            }
            if (fRtiConfiguration != null && fCfgWindowConfiguration != null && mWinCfgGetWindowingMode != null) {
                Object cfg = fRtiConfiguration.get(rti);
                if (cfg != null) {
                    Object wcfg = fCfgWindowConfiguration.get(cfg);
                    if (wcfg != null) {
                        Object v = mWinCfgGetWindowingMode.invoke(wcfg);
                        if (v instanceof Integer) return ((Integer) v).intValue();
                    }
                }
            }
        } catch (Throwable ignored) {}
        return 0;
    }

    private static ExecutorService getPreWakeExecutor() {
        ExecutorService exec = sPreWakeExec;
        if (exec == null) {
            synchronized (LaunchLatencyBooster.class) {
                exec = sPreWakeExec;
                if (exec == null) {
                    exec = Executors.newSingleThreadExecutor(new ThreadFactory() {
                        @Override
                        public Thread newThread(Runnable r) {
                            Thread t = new Thread(r, "FoldPreWake");
                            t.setDaemon(true);
                            t.setPriority(Thread.NORM_PRIORITY);
                            return t;
                        }
                    });
                    sPreWakeExec = exec;
                }
            }
        }
        return exec;
    }

    private static void initProcessApisOnce() {
        if (sProcessInit) return;
        synchronized (LaunchLatencyBooster.class) {
            if (sProcessInit) return;
            try {
                Class<?> procCls = Class.forName("android.os.Process");
                mProcMyPid = procCls.getMethod("myPid");
                mProcMyUid = procCls.getMethod("myUid");
                mProcGetThreadPriority = procCls.getMethod("getThreadPriority", int.class);
                mProcSetThreadPriority = procCls.getMethod("setThreadPriority", int.class, int.class);
                Object uidObj = mProcMyUid.invoke(null);
                if (uidObj instanceof Integer) {
                    sMyUserId = Math.max(0, ((Integer) uidObj).intValue() / 100000);
                }
            } catch (Throwable ignored) {}
            sProcessInit = true;
        }
    }

    private static final int MAIN_UI_NICE = -8;
    private static final int RENDER_THREAD_NICE = -10;
    private static final int HWUI_TASK_NICE = -8;

    static int classifyThreadTargetNice(String comm) {
        if (comm == null || comm.isEmpty()) return 0;
        if ("RenderThread".equals(comm)) return RENDER_THREAD_NICE;
        if (comm.startsWith("hwuiTask") || comm.endsWith(".raster")) return HWUI_TASK_NICE;
        return 0;
    }

    static void refreshThreadPrioritiesAsync() {
        if (!FoldConfig.sEnabled) return;
        try {
            getPreWakeExecutor().execute(new Runnable() {
                @Override
                public void run() {
                    elevateLauncherUiPriority(true);
                }
            });
        } catch (Throwable ignored) {}
    }

    private static int elevateThreadNiceIfNeeded(int tid, int targetNice) {
        if (tid <= 0 || mProcSetThreadPriority == null || targetNice >= 0) return 0;
        try {
            int curNice = 0;
            if (mProcGetThreadPriority != null) {
                Object curObj = mProcGetThreadPriority.invoke(null, Integer.valueOf(tid));
                if (curObj instanceof Integer) {
                    curNice = ((Integer) curObj).intValue();
                }
            }
            if (shouldElevateThreadPriority(curNice, targetNice)) {
                mProcSetThreadPriority.invoke(null, Integer.valueOf(tid), Integer.valueOf(targetNice));
                return targetNice;
            }
            return curNice;
        } catch (Throwable ignored) {
            return 0;
        }
    }

    private static void elevateRenderAndHwuiThreads() {
        if (mProcSetThreadPriority == null) return;
        try {
            java.io.File taskDir = new java.io.File("/proc/self/task");
            java.io.File[] tids = taskDir.listFiles();
            if (tids == null) return;
            byte[] buf = new byte[48];
            for (int i = 0; i < tids.length; i++) {
                java.io.File td = tids[i];
                String tidName = td.getName();
                int tid;
                try {
                    tid = Integer.parseInt(tidName);
                } catch (Throwable ignored) {
                    continue;
                }
                java.io.File commFile = new java.io.File(td, "comm");
                String comm = null;
                java.io.FileInputStream fis = null;
                try {
                    fis = new java.io.FileInputStream(commFile);
                    int n = fis.read(buf);
                    if (n > 0) {
                        int end = n;
                        while (end > 0 && (buf[end - 1] == '\n' || buf[end - 1] == '\r' || buf[end - 1] == 0)) {
                            end--;
                        }
                        if (end > 0) {
                            comm = new String(buf, 0, end);
                        }
                    }
                } catch (Throwable ignored) {
                } finally {
                    if (fis != null) {
                        try { fis.close(); } catch (Throwable ignored) {}
                    }
                }
                int target = classifyThreadTargetNice(comm);
                if (target < 0) {
                    elevateThreadNiceIfNeeded(tid, target);
                }
            }
        } catch (Throwable ignored) {}
    }

    private static int elevateLauncherUiPriority(boolean force) {
        initProcessApisOnce();
        if (mProcMyPid == null || mProcSetThreadPriority == null) return 0;
        long now = SystemClock.uptimeMillis();
        if (!force && (now - sLastPriorityBoostMs) < PRIORITY_REAPPLY_MS) {
            return MAIN_UI_NICE;
        }
        sLastPriorityBoostMs = now;
        int mainNice = 0;
        try {
            Object pidObj = mProcMyPid.invoke(null);
            if (pidObj instanceof Integer) {
                mainNice = elevateThreadNiceIfNeeded(((Integer) pidObj).intValue(), MAIN_UI_NICE);
            }
        } catch (Throwable ignored) {}
        elevateRenderAndHwuiThreads();
        return mainNice;
    }

    private static void initOamStartProcessOnce() {
        if (sOamInit) return;
        synchronized (LaunchLatencyBooster.class) {
            if (sOamInit) return;
            initProcessApisOnce();
            try {
                Class<?> oamCls = Class.forName("android.app.OplusActivityManager");
                Method getInst = oamCls.getDeclaredMethod("getInstance");
                getInst.setAccessible(true);
                Object inst = getInst.invoke(null);
                Method sp = oamCls.getMethod("startProcess", String.class, int.class);
                if (inst != null && sp != null) {
                    sOamInstance = inst;
                    mOamStartProcess = sp;
                }
            } catch (Throwable ignored) {}
            sOamInit = true;
        }
    }

    private static void initSnapshotApisOnce() {
        if (sSnapApiInit) return;
        synchronized (LaunchLatencyBooster.class) {
            if (sSnapApiInit) return;
            try {
                Class<?> atmCls = Class.forName("android.app.ActivityTaskManager");
                Method getSvc = atmCls.getMethod("getService");
                Object svc = getSvc.invoke(null);
                if (svc != null) {
                    sAtmService = svc;
                    Class<?> svcCls = svc.getClass();
                    try {
                        mAtmGetTaskSnapshot2 = svcCls.getMethod(
                                "getTaskSnapshot", int.class, boolean.class);
                    } catch (Throwable ignored) {}
                    try {
                        mAtmGetTaskSnapshot3 = svcCls.getMethod(
                                "getTaskSnapshot", int.class, boolean.class, boolean.class);
                    } catch (Throwable ignored) {}
                }

                Class<?> snapCls = Class.forName("android.window.TaskSnapshot");
                mSnapGetHardwareBuffer = snapCls.getMethod("getHardwareBuffer");
                try {
                    mSnapGetColorSpace = snapCls.getMethod("getColorSpace");
                } catch (Throwable ignored) {}
                try {
                    mSnapContainsSecureLayers = snapCls.getMethod("containsSecureLayers");
                } catch (Throwable ignored) {}
                try {
                    mSnapGetOrientation = snapCls.getMethod("getOrientation");
                } catch (Throwable ignored) {}

                Class<?> hwBufCls = Class.forName("android.hardware.HardwareBuffer");
                mHwBufGetWidth = hwBufCls.getMethod("getWidth");
                mHwBufGetHeight = hwBufCls.getMethod("getHeight");
                try {
                    mHwBufGetUsage = hwBufCls.getMethod("getUsage");
                } catch (Throwable ignored) {}
                mHwBufClose = hwBufCls.getMethod("close");

                Class<?> csCls = null;
                try {
                    csCls = Class.forName("android.graphics.ColorSpace");
                } catch (Throwable ignored) {}

                try {
                    mTxSetBuffer = SurfaceControl.Transaction.class.getMethod(
                            "setBuffer", SurfaceControl.class, hwBufCls);
                } catch (Throwable ignored) {}
                if (csCls != null) {
                    try {
                        mTxSetColorSpace = SurfaceControl.Transaction.class.getMethod(
                                "setColorSpace", SurfaceControl.class, csCls);
                    } catch (Throwable ignored) {}
                    try {
                        mBmpWrapHwBuf = Bitmap.class.getMethod(
                                "wrapHardwareBuffer", hwBufCls, csCls);
                    } catch (Throwable ignored) {}
                }

                try {
                    Class<?> cfgCls = Class.forName("android.graphics.Bitmap$Config");
                    Field fArgb = cfgCls.getField("ARGB_8888");
                    sConfigArgb8888 = fArgb.get(null);
                    mBmpCopy = Bitmap.class.getMethod("copy", cfgCls, boolean.class);
                    mBmpRecycle = Bitmap.class.getMethod("recycle");
                } catch (Throwable ignored) {}

                try {
                    Class<?> surfCls = Class.forName("android.view.Surface");
                    ctorSurfaceFromSc = surfCls.getConstructor(SurfaceControl.class);
                    mSurfaceLockCanvas = surfCls.getMethod("lockCanvas", Rect.class);
                    mSurfaceUnlockAndPost = surfCls.getMethod("unlockCanvasAndPost", Canvas.class);
                    mSurfaceRelease = surfCls.getMethod("release");
                    mCanvasGetWidth = Canvas.class.getMethod("getWidth");
                    mCanvasGetHeight = Canvas.class.getMethod("getHeight");
                    mCanvasDrawBitmapRect = Canvas.class.getMethod(
                            "drawBitmap", Bitmap.class, Rect.class, Rect.class, Paint.class);
                } catch (Throwable ignored) {}

                sSnapApiOk = (sAtmService != null
                        && (mAtmGetTaskSnapshot2 != null || mAtmGetTaskSnapshot3 != null)
                        && mSnapGetHardwareBuffer != null
                        && mHwBufGetWidth != null && mHwBufGetHeight != null
                        && (mTxSetBuffer != null || (mBmpWrapHwBuf != null && ctorSurfaceFromSc != null)));
            } catch (Throwable ignored) {
                sSnapApiOk = false;
            }
            sSnapApiInit = true;
        }
    }

    private static Object fetchTaskSnapshot(int taskId, boolean isLowResolution) {
        try {
            if (mAtmGetTaskSnapshot2 != null) {
                return mAtmGetTaskSnapshot2.invoke(
                        sAtmService, Integer.valueOf(taskId), Boolean.valueOf(isLowResolution));
            }
            if (mAtmGetTaskSnapshot3 != null) {
                return mAtmGetTaskSnapshot3.invoke(
                        sAtmService, Integer.valueOf(taskId),
                        Boolean.valueOf(isLowResolution), Boolean.FALSE);
            }
        } catch (Throwable ignored) {}
        return null;
    }

    private static Object extractHardwareBufferQuietly(Object snapshot) {
        if (snapshot == null || mSnapGetHardwareBuffer == null) return null;
        try {
            return mSnapGetHardwareBuffer.invoke(snapshot);
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static boolean submitZeroCopyBuffer(
            SurfaceControl thumbSc, Object hwBuf, Object colorSpace) {
        if (!thumbSc.isValid() || mTxSetBuffer == null) return false;
        SurfaceControl.Transaction tx = null;
        try {
            tx = new SurfaceControl.Transaction();
            mTxSetBuffer.invoke(tx, thumbSc, hwBuf);
            if (colorSpace != null && mTxSetColorSpace != null) {
                try {
                    mTxSetColorSpace.invoke(tx, thumbSc, colorSpace);
                } catch (Throwable ignored) {}
            }
            tx.apply();
            return true;
        } catch (Throwable ignored) {
            return false;
        } finally {
            if (tx != null) {
                try { tx.close(); } catch (Throwable ignored) {}
            }
        }
    }

    private static boolean drawScaledCpuSnapshot(
            SurfaceControl thumbSc, Object hwBuf, Object colorSpace, int w, int h) {
        if (mBmpWrapHwBuf == null || mBmpCopy == null || sConfigArgb8888 == null
                || ctorSurfaceFromSc == null || mSurfaceLockCanvas == null
                || mSurfaceUnlockAndPost == null || mCanvasDrawBitmapRect == null) {
            return false;
        }
        Bitmap hwBmp = null;
        Bitmap swBmp = null;
        Object surface = null;
        Canvas canvas = null;
        try {
            Object wrapped = mBmpWrapHwBuf.invoke(null, hwBuf, colorSpace);
            if (!(wrapped instanceof Bitmap)) return false;
            hwBmp = (Bitmap) wrapped;
            Object copied = mBmpCopy.invoke(hwBmp, sConfigArgb8888, Boolean.FALSE);
            recycleQuietly(hwBmp);
            hwBmp = null;
            if (!(copied instanceof Bitmap)) return false;
            swBmp = (Bitmap) copied;

            if (!thumbSc.isValid()) return false;
            surface = ctorSurfaceFromSc.newInstance(thumbSc);
            canvas = (Canvas) mSurfaceLockCanvas.invoke(surface, new Object[]{null});
            if (canvas == null) return false;

            int cw = w;
            int ch = h;
            try {
                int gw = ((Integer) mCanvasGetWidth.invoke(canvas)).intValue();
                int gh = ((Integer) mCanvasGetHeight.invoke(canvas)).intValue();
                if (gw > 0 && gh > 0) {
                    cw = gw;
                    ch = gh;
                }
            } catch (Throwable ignored) {}

            mCanvasDrawBitmapRect.invoke(canvas, swBmp, null, new Rect(0, 0, cw, ch), sFilterPaint);
            mSurfaceUnlockAndPost.invoke(surface, canvas);
            canvas = null;
            return true;
        } catch (Throwable ignored) {
            if (surface != null && canvas != null) {
                try { mSurfaceUnlockAndPost.invoke(surface, canvas); } catch (Throwable ignored2) {}
            }
            return false;
        } finally {
            recycleQuietly(hwBmp);
            recycleQuietly(swBmp);
            if (surface != null && mSurfaceRelease != null) {
                try { mSurfaceRelease.invoke(surface); } catch (Throwable ignored) {}
            }
        }
    }

    private static void closeHardwareBufferQuietly(Object hwBuf) {
        if (hwBuf != null && mHwBufClose != null) {
            try { mHwBufClose.invoke(hwBuf); } catch (Throwable ignored) {}
        }
    }

    private static void recycleQuietly(Bitmap bmp) {
        if (bmp != null && mBmpRecycle != null) {
            try { mBmpRecycle.invoke(bmp); } catch (Throwable ignored) {}
        }
    }

    private static Field findFieldInHierarchy(Class<?> cls, String name) {
        Class<?> cur = cls;
        while (cur != null && cur != Object.class) {
            try {
                Field f = cur.getDeclaredField(name);
                f.setAccessible(true);
                return f;
            } catch (NoSuchFieldException ignored) {
                cur = cur.getSuperclass();
            }
        }
        return null;
    }
}
