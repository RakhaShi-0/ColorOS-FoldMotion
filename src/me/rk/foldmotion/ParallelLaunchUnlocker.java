package me.rk.foldmotion;

import android.content.ComponentName;
import android.os.SystemClock;
import android.view.SurfaceControl;
import android.view.View;
import android.view.ViewGroup;

import java.lang.ref.WeakReference;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.Iterator;
import java.util.List;
import java.util.WeakHashMap;
import java.util.concurrent.Executor;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.Lock;

import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;

/**
 * Unlocks OplusLauncher >2-app parallel ceilings and eliminates per-frame UI thread stalls:
 * 1) Ref-counted LAYER_TYPE_HARDWARE for OplusWorkspace & OplusDragLayer (with 1500ms watchdog)
 * 2) Direct SurfaceControl.Transaction.apply() in OplusDepthController.syncSurfaceTransaction
 * 3) Coalesced off-thread WallpaperManager.setWallpaperZoomOut in OplusDepthController.setZoomOut
 * 4) Skip IconSurfaceProvider.clearSurfaceWhenHidden EGL swap + 16-slot holder pool + live holder protection
 * 5) 16-slot MultiOpenGate backing RemoteToRecentsTransitionHelper & MultiOpenPreStartHelper
 * 6) Suppress OplusDragLayer relayout/invalidate during invisible BlockableListenerView attach/detach
 */
public final class ParallelLaunchUnlocker {

    private static final String TAG = "FoldMotion.Parallel";

    public static final int ICON_POOL_CAPACITY = 16;
    public static final int MULTI_OPEN_MAX_CONCURRENT = 16;

    private static volatile boolean sInstalled = false;

    // =========================================================================
    // Pure Unit-Testable Components (Zero Android / Xposed Runtime Dependencies)
    // =========================================================================

    public static final class HardwareLayerRefCounter {
        public static final long WATCHDOG_TIMEOUT_MS = 1500L;

        private static final class Entry {
            int count;
            long lastEnterMs;
        }

        private final WeakHashMap<Object, Entry> mMap = new WeakHashMap<Object, Entry>();

        /**
         * Returns true if the underlying View.setLayerType(layerType, paint) should execute.
         * Returns false to suppress redundant enter (1 -> 2+) or premature exit (2+ -> 1).
         * Non-hardware/non-none layer types (e.g. LAYER_TYPE_SOFTWARE = 1) pass through untouched.
         */
        public synchronized boolean onSetLayerType(Object view, int layerType, long nowMs) {
            if (view == null || (layerType != 0 && layerType != 2)) return true;
            Entry e = mMap.get(view);
            if (layerType == 2) {
                if (e == null) {
                    e = new Entry();
                    mMap.put(view, e);
                } else if (e.count > 0 && (nowMs - e.lastEnterMs) > WATCHDOG_TIMEOUT_MS) {
                    e.count = 0;
                }
                e.count++;
                e.lastEnterMs = nowMs;
                return e.count == 1;
            }
            if (e == null || e.count <= 0) {
                return true;
            }
            if ((nowMs - e.lastEnterMs) > WATCHDOG_TIMEOUT_MS) {
                e.count = 0;
                return true;
            }
            e.count--;
            if (e.count <= 0) {
                e.count = 0;
                return true;
            }
            return false;
        }

        public synchronized boolean pruneViewIfExpired(Object view, long nowMs) {
            if (view == null) return false;
            Entry e = mMap.get(view);
            if (e != null && e.count > 0 && (nowMs - e.lastEnterMs) > WATCHDOG_TIMEOUT_MS) {
                e.count = 0;
                return true;
            }
            return false;
        }

        public synchronized int pruneExpired(long nowMs) {
            int pruned = 0;
            Iterator<Entry> it = mMap.values().iterator();
            while (it.hasNext()) {
                Entry e = it.next();
                if (e.count > 0 && (nowMs - e.lastEnterMs) > WATCHDOG_TIMEOUT_MS) {
                    e.count = 0;
                    pruned++;
                }
            }
            return pruned;
        }

        public synchronized int getRefCount(Object view) {
            if (view == null) return 0;
            Entry e = mMap.get(view);
            return (e != null) ? e.count : 0;
        }
    }

    public static final class IconSurfacePool {
        public interface EvictListener {
            void onEvict(Object holder);
        }

        private static final class Slot {
            Object holder;
            int width;
            int height;
            long lastTouchSeq;
        }

        private final int mCapacity;
        private final Slot[] mSlots;
        private final EvictListener mEvictListener;
        private int mCount = 0;
        private long mSeq = 0L;

        public IconSurfacePool(int capacity) {
            this(capacity, null);
        }

        public IconSurfacePool(int capacity, EvictListener evictListener) {
            this.mCapacity = Math.max(1, capacity);
            this.mSlots = new Slot[this.mCapacity];
            this.mEvictListener = evictListener;
        }

        public boolean release(Object holder, int width, int height, long nowMs) {
            if (holder == null || width <= 0 || height <= 0) return false;
            Object evicted = null;
            synchronized (this) {
                mSeq++;
                for (int i = 0; i < mCount; i++) {
                    if (mSlots[i].holder == holder) {
                        mSlots[i].width = width;
                        mSlots[i].height = height;
                        mSlots[i].lastTouchSeq = (nowMs > 0L) ? ((nowMs << 16) ^ (mSeq & 0xFFFFL)) : mSeq;
                        return true;
                    }
                }
                if (mCount >= mCapacity) {
                    int oldestIdx = 0;
                    long minSeq = mSlots[0].lastTouchSeq;
                    for (int i = 1; i < mCount; i++) {
                        if (mSlots[i].lastTouchSeq < minSeq) {
                            minSeq = mSlots[i].lastTouchSeq;
                            oldestIdx = i;
                        }
                    }
                    evicted = mSlots[oldestIdx].holder;
                    Slot s = mSlots[oldestIdx];
                    s.holder = holder;
                    s.width = width;
                    s.height = height;
                    s.lastTouchSeq = (nowMs > 0L) ? ((nowMs << 16) ^ (mSeq & 0xFFFFL)) : mSeq;
                } else {
                    Slot s = new Slot();
                    s.holder = holder;
                    s.width = width;
                    s.height = height;
                    s.lastTouchSeq = (nowMs > 0L) ? ((nowMs << 16) ^ (mSeq & 0xFFFFL)) : mSeq;
                    mSlots[mCount++] = s;
                }
            }
            if (evicted != null && mEvictListener != null) {
                mEvictListener.onEvict(evicted);
            }
            return true;
        }

        public synchronized Object acquire(int width, int height) {
            if (width <= 0 || height <= 0 || mCount == 0) return null;
            int bestIdx = -1;
            long bestSeq = Long.MIN_VALUE;
            for (int i = 0; i < mCount; i++) {
                Slot s = mSlots[i];
                if (s.width == width && s.height == height && s.lastTouchSeq >= bestSeq) {
                    bestSeq = s.lastTouchSeq;
                    bestIdx = i;
                }
            }
            if (bestIdx < 0) return null;
            Object holder = mSlots[bestIdx].holder;
            int last = --mCount;
            mSlots[bestIdx] = mSlots[last];
            mSlots[last] = null;
            return holder;
        }

        public synchronized int size() {
            return mCount;
        }

        public void clear() {
            Object[] toEvict = null;
            int n = 0;
            synchronized (this) {
                if (mCount > 0) {
                    toEvict = new Object[mCount];
                    for (int i = 0; i < mCount; i++) {
                        toEvict[n++] = mSlots[i].holder;
                        mSlots[i] = null;
                    }
                    mCount = 0;
                }
            }
            if (toEvict != null && mEvictListener != null) {
                for (int i = 0; i < n; i++) {
                    if (toEvict[i] != null) mEvictListener.onEvict(toEvict[i]);
                }
            }
        }
    }

    public static final class DisplacedHolderTable {
        public static final class Entry {
            public final Object sc;
            public final Object holder;
            public final int width;
            public final int height;
            public final long displacedMs;

            Entry(Object sc, Object holder, int width, int height, long displacedMs) {
                this.sc = sc;
                this.holder = holder;
                this.width = width;
                this.height = height;
                this.displacedMs = displacedMs;
            }
        }

        private final Entry[] mEntries;
        private int mCount = 0;

        public DisplacedHolderTable(int capacity) {
            this.mEntries = new Entry[Math.max(1, capacity)];
        }

        public synchronized void put(Object sc, Object holder, int width, int height, long nowMs) {
            if (sc == null || holder == null) return;
            for (int i = 0; i < mCount; i++) {
                if (mEntries[i].sc == sc) {
                    mEntries[i] = new Entry(sc, holder, width, height, nowMs);
                    return;
                }
            }
            if (mCount >= mEntries.length) {
                int oldestIdx = 0;
                long minMs = mEntries[0].displacedMs;
                for (int i = 1; i < mCount; i++) {
                    if (mEntries[i].displacedMs < minMs) {
                        minMs = mEntries[i].displacedMs;
                        oldestIdx = i;
                    }
                }
                mEntries[oldestIdx] = new Entry(sc, holder, width, height, nowMs);
            } else {
                mEntries[mCount++] = new Entry(sc, holder, width, height, nowMs);
            }
        }

        public synchronized Entry take(Object sc) {
            if (sc == null) return null;
            for (int i = 0; i < mCount; i++) {
                if (mEntries[i].sc == sc) {
                    Entry found = mEntries[i];
                    int last = --mCount;
                    mEntries[i] = mEntries[last];
                    mEntries[last] = null;
                    return found;
                }
            }
            return null;
        }

        public synchronized int size() {
            return mCount;
        }
    }

    public static final class MultiOpenGate {
        public static final long STALE_TIMEOUT_MS = 1200L;

        private final int mMaxConcurrent;
        private final int[] mIds;
        private final long[] mStartMs;
        private int mCount = 0;

        public MultiOpenGate(int maxConcurrent) {
            this.mMaxConcurrent = Math.max(1, maxConcurrent);
            this.mIds = new int[this.mMaxConcurrent];
            this.mStartMs = new long[this.mMaxConcurrent];
        }

        public synchronized boolean tryEnter(
                int transitionId, boolean hasMergedTransition, boolean isHiddenApp, long nowMs) {
            pruneStaleLocked(nowMs);
            if (!hasMergedTransition || isHiddenApp || transitionId <= 0) {
                return false;
            }
            for (int i = 0; i < mCount; i++) {
                if (mIds[i] == transitionId) {
                    mStartMs[i] = nowMs;
                    return true;
                }
            }
            if (mCount >= mMaxConcurrent) {
                return false;
            }
            mIds[mCount] = transitionId;
            mStartMs[mCount] = nowMs;
            mCount++;
            return true;
        }

        public synchronized void seedActiveIfAbsent(int transitionId, long nowMs) {
            if (transitionId <= 0) return;
            pruneStaleLocked(nowMs);
            for (int i = 0; i < mCount; i++) {
                if (mIds[i] == transitionId) {
                    mStartMs[i] = nowMs;
                    return;
                }
            }
            if (mCount < mMaxConcurrent) {
                mIds[mCount] = transitionId;
                mStartMs[mCount] = nowMs;
                mCount++;
            }
        }

        public synchronized void onFinish(int transitionId) {
            for (int i = 0; i < mCount; i++) {
                if (mIds[i] == transitionId) {
                    int last = --mCount;
                    mIds[i] = mIds[last];
                    mStartMs[i] = mStartMs[last];
                    mIds[last] = 0;
                    mStartMs[last] = 0L;
                    return;
                }
            }
        }

        public synchronized int pruneStale(long nowMs) {
            return pruneStaleLocked(nowMs);
        }

        private int pruneStaleLocked(long nowMs) {
            int pruned = 0;
            for (int i = mCount - 1; i >= 0; i--) {
                if ((nowMs - mStartMs[i]) > STALE_TIMEOUT_MS) {
                    int last = --mCount;
                    mIds[i] = mIds[last];
                    mStartMs[i] = mStartMs[last];
                    mIds[last] = 0;
                    mStartMs[last] = 0L;
                    pruned++;
                }
            }
            return pruned;
        }

        public synchronized int activeCount() {
            return mCount;
        }

        public synchronized void clear() {
            mCount = 0;
            for (int i = 0; i < mMaxConcurrent; i++) {
                mIds[i] = 0;
                mStartMs[i] = 0L;
            }
        }
    }

    public static final class ZoomOutCoalescer {
        public interface FloatSink {
            void accept(float value);
        }

        private final Executor mExecutor;
        private final FloatSink mSink;
        private final Object mLock = new Object();
        private boolean mInFlight = false;
        private boolean mHasPending = false;
        private float mPendingValue = 0f;

        private final Runnable mDrainRunnable = new Runnable() {
            @Override
            public void run() {
                while (true) {
                    float val;
                    synchronized (mLock) {
                        if (!mHasPending) {
                            mInFlight = false;
                            return;
                        }
                        val = mPendingValue;
                        mHasPending = false;
                    }
                    try {
                        mSink.accept(val);
                    } catch (Throwable ignored) {}
                }
            }
        };

        public ZoomOutCoalescer(Executor executor, FloatSink sink) {
            this.mExecutor = executor;
            this.mSink = sink;
        }

        public void submit(float value) {
            boolean schedule = false;
            synchronized (mLock) {
                mPendingValue = value;
                mHasPending = true;
                if (!mInFlight) {
                    mInFlight = true;
                    schedule = true;
                }
            }
            if (schedule) {
                mExecutor.execute(mDrainRunnable);
            }
        }
    }

    // =========================================================================
    // Live Hook State
    // =========================================================================

    private static final HardwareLayerRefCounter sLayerRefCounter = new HardwareLayerRefCounter();
    private static final WeakHashMap<Object, int[]> sLayerWatchdogGen = new WeakHashMap<Object, int[]>();
    private static volatile android.os.Handler sMainHandler = null;
    private static final MultiOpenGate sRemoteMultiOpenGate = new MultiOpenGate(MULTI_OPEN_MAX_CONCURRENT);
    private static final MultiOpenGate sPreStartMultiOpenGate = new MultiOpenGate(MULTI_OPEN_MAX_CONCURRENT);
    private static final ThreadLocal<Boolean> TL_EVICTING_ICON = new ThreadLocal<Boolean>() {
        @Override protected Boolean initialValue() { return Boolean.FALSE; }
    };
    private static final ThreadLocal<View> TL_SUPPRESS_DRAGLAYER = new ThreadLocal<View>();

    private static volatile Class<?> cOplusWorkspace = null;
    private static volatile Class<?> cOplusDragLayer = null;
    private static volatile Class<?> cCellLayout = null;
    private static volatile Class<?> cAllAppsView = null;
    private static volatile Class<?> cBlockableListenerView = null;

    // Reflection caches for OplusDepthController
    private static volatile Field fDepthSurface = null;
    private static volatile Field fDepthVal = null;
    private static volatile Field fDepthOverlayProgress = null;
    private static volatile Field fDepthLauncher = null;
    private static volatile Field fDepthWm = null;
    private static volatile Method mEnsureDeps = null;
    private static volatile Method mGetRootView = null;
    private static volatile Method mViewGetWindowToken = null;
    private static volatile Method mBinderIsAlive = null;
    private static volatile Method mWmSetZoomOut = null;
    private static volatile Field fAppFeatureInst = null;
    private static volatile Method mIsDisableZoomOut = null;
    private static volatile Object sAppFeatureInst = null;
    private static volatile Field fLauncherAnimConfigInst = null;
    private static volatile Method mIsLightAnim = null;
    private static volatile Object sLauncherAnimConfigInst = null;
    private static volatile Method mIsSupportZoomOut = null;
    private static volatile Object sLatestWmObj = null;
    private static volatile WeakReference<Object> sLatestZoomTokenRef = null;
    private static volatile ZoomOutCoalescer sZoomCoalescer = null;

    // Reflection caches for IconSurfaceProvider
    private static volatile Field fIspAlpha = null;
    private static volatile Field fIspBeta = null;
    private static volatile Field fIspTemp = null;
    private static volatile Field fScNativeObj = null;
    private static volatile Method mHolderGetSc = null;
    private static volatile Method mHolderIsUsed = null;
    private static volatile Method mHolderSetUsed = null;
    private static volatile Method mScGetWidth = null;
    private static volatile Method mScGetHeight = null;
    private static volatile Method mIspReleaseSc = null;
    private static volatile Method mTxReparent = null;
    private static volatile WeakReference<Object> sIspInstanceRef = null;
    private static volatile IconSurfacePool sIconPool = null;
    private static volatile DisplacedHolderTable sDisplacedHolders = null;

    // Reflection caches for MultiOpenGate
    private static volatile Field fRtrMultiOpenId = null;
    private static volatile Field fMopMultiOpenAnimId = null;
    private static volatile Field fMopLock = null;
    private static volatile Method mRauGetRemoteTransitionId = null;
    private static volatile Method mRauGetMergedTransition = null;
    private static volatile Method mInfoGetChanges = null;
    private static volatile Method mChangeGetTaskInfo = null;
    private static volatile Method mTaskGetActivityType = null;
    private static volatile Field fTaskBaseActivity = null;
    private static volatile Method mCompGetClassName = null;
    private static volatile Field fDpaCompanion = null;
    private static volatile Method mDpaGetHiddenComp = null;
    private static volatile String sHiddenEntryClsName = null;

    private ParallelLaunchUnlocker() {}

    private static android.os.Handler getMainHandler() {
        android.os.Handler h = sMainHandler;
        if (h == null) {
            android.os.Looper looper = android.os.Looper.getMainLooper();
            if (looper != null) {
                h = new android.os.Handler(looper);
                sMainHandler = h;
            }
        }
        return h;
    }

    public static synchronized void install(final ClassLoader cl) {
        if (sInstalled || cl == null) return;
        sInstalled = true;

        boolean layerOk = installLayerRefCountHook(cl);
        boolean[] depthRes = installDepthHooks(cl);
        boolean iconPoolOk = installIconPoolHooks(cl);
        boolean multiOpenOk = installMultiOpenHooks(cl);
        boolean listenerSuppressOk = installDragLayerListenerSuppression(cl);

        XposedBridge.log(TAG + ": ParallelLaunchUnlocker active (layerRefCount=" + layerOk
                + ", depthTx=" + depthRes[0]
                + ", zoomAsync=" + depthRes[1]
                + ", iconPool=" + (iconPoolOk ? ICON_POOL_CAPACITY : 0)
                + ", multiOpen=" + (multiOpenOk ? MULTI_OPEN_MAX_CONCURRENT : 0)
                + ", listenerSuppress=" + listenerSuppressOk + ")");
    }

    private static boolean installDragLayerListenerSuppression(ClassLoader cl) {
        try {
            if (cOplusDragLayer == null) {
                cOplusDragLayer = Class.forName("com.android.launcher3.OplusDragLayer", false, cl);
            }
            cBlockableListenerView = Class.forName(
                    "com.android.launcher3.views.BlockableListenerView", false, cl);
            XC_MethodHook viewOpHook = new XC_MethodHook() {
                private final ThreadLocal<long[]> mState = new ThreadLocal<long[]>() {
                    @Override protected long[] initialValue() { return new long[2]; }
                };

                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    long[] st = mState.get();
                    st[0] = (st[0] << 1);
                    if (!FoldConfig.sEnabled) return;
                    Object self = param.thisObject;
                    if (self == null || self.getClass() != cOplusDragLayer) return;
                    if (param.args == null || param.args.length < 1 || param.args[0] == null) return;
                    if (param.args[0].getClass() != cBlockableListenerView) return;
                    st[0] |= 1L;
                    if (st[1]++ == 0L) {
                        TL_SUPPRESS_DRAGLAYER.set((View) self);
                    }
                }

                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    long[] st = mState.get();
                    if ((st[0] & 1L) != 0L) {
                        if (--st[1] <= 0L) {
                            st[1] = 0L;
                            TL_SUPPRESS_DRAGLAYER.set(null);
                        }
                    }
                    st[0] >>>= 1;
                }
            };
            XposedBridge.hookAllMethods(ViewGroup.class, "addView", viewOpHook);
            XposedBridge.hookAllMethods(ViewGroup.class, "removeView", viewOpHook);

            XC_MethodHook skipRelayoutHook = new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    if (!FoldConfig.sEnabled) return;
                    Object self = param.thisObject;
                    if (self != null && TL_SUPPRESS_DRAGLAYER.get() == self) {
                        param.setResult(null);
                    }
                }
            };
            XposedBridge.hookAllMethods(View.class, "requestLayout", skipRelayoutHook);
            XposedBridge.hookAllMethods(View.class, "invalidate", skipRelayoutHook);
            return true;
        } catch (Throwable t) {
            XposedBridge.log(TAG + ": [WARN] listenerSuppress hook skip: " + t.getMessage());
            return false;
        }
    }

    private static volatile Method sViewGetLayerType = null;

    private static boolean installLayerRefCountHook(ClassLoader cl) {
        try {
            cOplusWorkspace = Class.forName("com.android.launcher3.OplusWorkspace", false, cl);
            cOplusDragLayer = Class.forName("com.android.launcher3.OplusDragLayer", false, cl);
            try {
                cCellLayout = Class.forName("com.android.launcher3.CellLayout", false, cl);
            } catch (Throwable ignored) {}
            try {
                cAllAppsView = Class.forName(
                        "com.android.launcher3.allapps.OplusLauncherAllAppsContainerView", false, cl);
            } catch (Throwable ignored) {}
            try {
                sViewGetLayerType = View.class.getMethod("getLayerType");
            } catch (Throwable ignored) {}
            XposedBridge.hookAllMethods(View.class, "setLayerType", new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    if (!FoldConfig.sEnabled) return;
                    Object self = param.thisObject;
                    if (!(self instanceof View)) return;
                    Class<?> cls = self.getClass();
                    if (cls != cOplusWorkspace && cls != cOplusDragLayer
                            && cls != cCellLayout && cls != cAllAppsView) {
                        return;
                    }
                    if (param.args == null || param.args.length < 1 || !(param.args[0] instanceof Integer)) {
                        return;
                    }
                    int requested = ((Integer) param.args[0]).intValue();
                    if (requested == 1) {
                        cancelLayerWatchdog((View) self);
                        return;
                    }
                    if (requested != 0 && requested != 2) return;
                    long nowMs = SystemClock.uptimeMillis();
                    if (!sLayerRefCounter.onSetLayerType(self, requested, nowMs)) {
                        param.setResult(null);
                    }
                    if (requested == 2) {
                        scheduleLayerWatchdog((View) self);
                    } else if (sLayerRefCounter.getRefCount(self) == 0) {
                        cancelLayerWatchdog((View) self);
                    }
                }
            });
            return true;
        } catch (Throwable t) {
            XposedBridge.log(TAG + ": [WARN] LayerRefCounter hook skip: " + t.getMessage());
            return false;
        }
    }

    private static void cancelLayerWatchdog(View view) {
        if (view == null) return;
        synchronized (sLayerWatchdogGen) {
            int[] box = sLayerWatchdogGen.get(view);
            if (box != null) {
                box[0]++;
            }
        }
    }

    private static void scheduleLayerWatchdog(final View view) {
        if (view == null) return;
        final android.os.Handler h = getMainHandler();
        if (h == null) return;
        final int gen;
        synchronized (sLayerWatchdogGen) {
            int[] box = sLayerWatchdogGen.get(view);
            if (box == null) {
                box = new int[1];
                sLayerWatchdogGen.put(view, box);
            }
            gen = ++box[0];
        }
        final WeakReference<View> viewRef = new WeakReference<View>(view);
        h.postDelayed(new Runnable() {
            @Override
            public void run() {
                View v = viewRef.get();
                if (v == null) return;
                synchronized (sLayerWatchdogGen) {
                    int[] box = sLayerWatchdogGen.get(v);
                    if (box == null || box[0] != gen) return;
                }
                if (sLayerRefCounter.pruneViewIfExpired(v, SystemClock.uptimeMillis())) {
                    try {
                        Method glm = sViewGetLayerType;
                        if (glm != null) {
                            Object curType = glm.invoke(v);
                            if (!(curType instanceof Integer) || ((Integer) curType).intValue() != 2) {
                                return;
                            }
                        }
                        v.setLayerType(0, null);
                    } catch (Throwable ignored) {}
                }
            }
        }, HardwareLayerRefCounter.WATCHDOG_TIMEOUT_MS + 50L);
    }

    private static boolean[] installDepthHooks(ClassLoader cl) {
        boolean depthTxOk = false;
        boolean zoomAsyncOk = false;
        try {
            Class<?> depthCls = cl.loadClass("com.android.launcher3.uioverrides.states.OplusDepthController");
            Class<?> baseDepthCls = depthCls.getSuperclass();
            fDepthSurface = findField(baseDepthCls, "mSurface");
            fDepthVal = findField(baseDepthCls, "mDepth");
            fDepthOverlayProgress = findField(baseDepthCls, "mOverlayScrollProgress");
            fDepthLauncher = findField(baseDepthCls, "mLauncher");
            fDepthWm = findField(baseDepthCls, "mWallpaperManager");
            mEnsureDeps = findNoArgMethod(baseDepthCls, "ensureDependencies");

            if (fDepthSurface != null) {
                XposedBridge.hookAllMethods(depthCls, "syncSurfaceTransaction", new XC_MethodHook() {
                    @Override
                    protected void beforeHookedMethod(MethodHookParam param) {
                        if (!FoldConfig.sEnabled) return;
                        if (param.args == null || param.args.length < 1) return;
                        Object txObj = param.args[0];
                        if (!(txObj instanceof SurfaceControl.Transaction)) return;
                        try {
                            Object scObj = fDepthSurface.get(param.thisObject);
                            if (scObj instanceof SurfaceControl && ((SurfaceControl) scObj).isValid()) {
                                SurfaceControl.Transaction tx = (SurfaceControl.Transaction) txObj;
                                tx.apply();
                                tx.close();
                                param.setResult(null);
                            }
                        } catch (Throwable ignored) {}
                    }
                });
                depthTxOk = true;
            }

            try {
                Class<?> featCls = Class.forName("com.android.common.util.AppFeatureUtils", false, cl);
                fAppFeatureInst = featCls.getField("INSTANCE");
                mIsDisableZoomOut = featCls.getMethod("isDisableWallPaperZoomOut");
            } catch (Throwable ignored) {}

            try {
                Class<?> animCfgCls = Class.forName("com.android.common.util.LauncherAnimConfig", false, cl);
                fLauncherAnimConfigInst = animCfgCls.getField("INSTANCE");
                mIsLightAnim = animCfgCls.getMethod("isAppTransitionByLightAnim");
            } catch (Throwable ignored) {}

            try {
                Class<?> optCls = Class.forName("com.android.common.config.FeatureOption", false, cl);
                mIsSupportZoomOut = optCls.getMethod("getSIsSupportZoomOut");

                Class<?> statefulCls = cl.loadClass("com.android.launcher3.statemanager.StatefulActivity");
                mGetRootView = statefulCls.getMethod("getRootView");

                Class<?> wmCls = Class.forName("android.app.WallpaperManager");
                Class<?> ibCls = Class.forName("android.os.IBinder");
                mBinderIsAlive = ibCls.getMethod("isBinderAlive");
                mViewGetWindowToken = View.class.getMethod("getWindowToken");
                mWmSetZoomOut = wmCls.getMethod("setWallpaperZoomOut", ibCls, float.class);
            } catch (Throwable ignored) {}

            if (fDepthVal != null && fDepthOverlayProgress != null && fDepthLauncher != null
                    && fDepthWm != null && mEnsureDeps != null && mGetRootView != null
                    && mViewGetWindowToken != null && mBinderIsAlive != null
                    && mWmSetZoomOut != null && mIsSupportZoomOut != null) {
                Executor zoomExec = Executors.newSingleThreadExecutor(new ThreadFactory() {
                    @Override
                    public Thread newThread(Runnable r) {
                        Thread t = new Thread(r, "FoldZoomOut");
                        t.setDaemon(true);
                        return t;
                    }
                });
                sZoomCoalescer = new ZoomOutCoalescer(zoomExec, new ZoomOutCoalescer.FloatSink() {
                    @Override
                    public void accept(float val) {
                        Object wm = sLatestWmObj;
                        WeakReference<Object> ref = sLatestZoomTokenRef;
                        Object tok = (ref != null) ? ref.get() : null;
                        if (wm != null && tok != null) {
                            try {
                                if (Boolean.TRUE.equals(mBinderIsAlive.invoke(tok))) {
                                    mWmSetZoomOut.invoke(wm, tok, Float.valueOf(val));
                                }
                            } catch (Throwable ignored) {}
                        }
                    }
                });

                XposedBridge.hookAllMethods(depthCls, "setZoomOut", new XC_MethodHook() {
                    @Override
                    protected void beforeHookedMethod(MethodHookParam param) {
                        if (!FoldConfig.sEnabled || sZoomCoalescer == null) return;
                        if (param.args == null || param.args.length < 1 || !(param.args[0] instanceof Float)) {
                            return;
                        }
                        try {
                            Object afi = sAppFeatureInst;
                            if (afi == null && fAppFeatureInst != null) {
                                try {
                                    afi = fAppFeatureInst.get(null);
                                    sAppFeatureInst = afi;
                                } catch (Throwable ignored) {}
                            }
                            if (afi != null && mIsDisableZoomOut != null
                                    && Boolean.TRUE.equals(mIsDisableZoomOut.invoke(afi))) {
                                param.setResult(Boolean.FALSE);
                                return;
                            }
                            Object laci = sLauncherAnimConfigInst;
                            if (laci == null && fLauncherAnimConfigInst != null) {
                                try {
                                    laci = fLauncherAnimConfigInst.get(null);
                                    sLauncherAnimConfigInst = laci;
                                } catch (Throwable ignored) {}
                            }
                            if (laci != null && mIsLightAnim != null
                                    && Boolean.TRUE.equals(mIsLightAnim.invoke(laci))) {
                                param.setResult(Boolean.FALSE);
                                return;
                            }
                            float raw = ((Float) param.args[0]).floatValue();
                            float bounded = Math.max(0f, Math.min(1f, raw));
                            mEnsureDeps.invoke(param.thisObject);
                            float cur = fDepthVal.getFloat(param.thisObject);
                            if (Float.compare(cur, bounded) == 0) {
                                param.setResult(Boolean.FALSE);
                                return;
                            }
                            fDepthVal.setFloat(param.thisObject, bounded);
                            if (!Boolean.TRUE.equals(mIsSupportZoomOut.invoke(null))) {
                                param.setResult(Boolean.FALSE);
                                return;
                            }
                            float overlayProg = fDepthOverlayProgress.getFloat(param.thisObject);
                            float effective = Math.max(bounded, overlayProg);
                            Object launcher = fDepthLauncher.get(param.thisObject);
                            Object rootView = (launcher != null) ? mGetRootView.invoke(launcher) : null;
                            Object token = (rootView instanceof View) ? mViewGetWindowToken.invoke(rootView) : null;
                            if (token != null && Boolean.TRUE.equals(mBinderIsAlive.invoke(token))) {
                                Object wm = fDepthWm.get(param.thisObject);
                                if (wm != null) {
                                    sLatestWmObj = wm;
                                    WeakReference<Object> curTokRef = sLatestZoomTokenRef;
                                    if (curTokRef == null || curTokRef.get() != token) {
                                        sLatestZoomTokenRef = new WeakReference<Object>(token);
                                    }
                                    float dispatchVal = Float.isNaN(effective) ? 0f : effective;
                                    sZoomCoalescer.submit(dispatchVal);
                                    param.setResult(Boolean.TRUE);
                                    return;
                                }
                            }
                            param.setResult(Boolean.FALSE);
                        } catch (Throwable ignored) {}
                    }
                });
                zoomAsyncOk = true;
            }
        } catch (Throwable t) {
            XposedBridge.log(TAG + ": [WARN] OplusDepthController hook skip: " + t.getMessage());
        }
        return new boolean[]{depthTxOk, zoomAsyncOk};
    }

    private static boolean installIconPoolHooks(ClassLoader cl) {
        try {
            Class<?> ispCls = cl.loadClass("com.android.launcher3.anim.iconsurfacemanager.IconSurfaceProvider");
            Class<?> holderCls = cl.loadClass("com.android.launcher3.anim.iconsurfacemanager.SurfaceControlHolder");

            XposedBridge.hookAllMethods(ispCls, "clearSurfaceWhenHidden", new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    if (FoldConfig.sEnabled) {
                        param.setResult(null);
                    }
                }
            });

            fIspAlpha = findField(ispCls, "surfaceControlHolderAlpha");
            fIspBeta = findField(ispCls, "surfaceControlHolderBeta");
            fIspTemp = findField(ispCls, "tempSurfaceControlHolder");
            mHolderGetSc = holderCls.getMethod("getSc");
            mHolderIsUsed = holderCls.getMethod("isUsed");
            try { mHolderSetUsed = holderCls.getMethod("setUsed", boolean.class); } catch (Throwable ignored) {}
            mIspReleaseSc = ispCls.getMethod("releaseSurfaceControl", SurfaceControl.class);
            fScNativeObj = findField(SurfaceControl.class, "mNativeObject");
            try { mScGetWidth = SurfaceControl.class.getMethod("getWidth"); } catch (Throwable ignored) {}
            try { mScGetHeight = SurfaceControl.class.getMethod("getHeight"); } catch (Throwable ignored) {}
            try {
                mTxReparent = SurfaceControl.Transaction.class.getMethod(
                        "reparent", SurfaceControl.class, SurfaceControl.class);
            } catch (Throwable ignored) {}

            sIconPool = new IconSurfacePool(ICON_POOL_CAPACITY, new IconSurfacePool.EvictListener() {
                @Override
                public void onEvict(Object holder) {
                    releaseHolderSafely(holder);
                }
            });
            sDisplacedHolders = new DisplacedHolderTable(ICON_POOL_CAPACITY);

            if (fIspAlpha != null && fIspBeta != null && mScGetWidth != null && mScGetHeight != null) {
                XposedBridge.hookAllMethods(ispCls, "getSurfaceControlHolder", new XC_MethodHook() {
                    @Override
                    protected void beforeHookedMethod(MethodHookParam param) {
                        if (!FoldConfig.sEnabled || sIconPool == null) return;
                        if (param.args == null || param.args.length < 5) return;
                        sIspInstanceRef = new WeakReference<Object>(param.thisObject);
                        try {
                            int reqW = ((Integer) param.args[1]).intValue();
                            int reqH = ((Integer) param.args[2]).intValue();
                            SurfaceControl reqParent = (param.args[3] instanceof SurfaceControl)
                                    ? (SurfaceControl) param.args[3] : null;
                            boolean isAlpha = Boolean.TRUE.equals(param.args[4]);
                            Field targetField = isAlpha ? fIspAlpha : fIspBeta;
                            Object curHolder = targetField.get(param.thisObject);
                            if (curHolder != null) {
                                SurfaceControl curSc = (SurfaceControl) mHolderGetSc.invoke(curHolder);
                                if (curSc == null || !isScValidAndLive(curSc)) {
                                    targetField.set(param.thisObject, null);
                                } else {
                                    int curW = ((Integer) mScGetWidth.invoke(curSc)).intValue();
                                    int curH = ((Integer) mScGetHeight.invoke(curSc)).intValue();
                                    boolean curUsed = Boolean.TRUE.equals(mHolderIsUsed.invoke(curHolder));
                                    if (!curUsed) {
                                        if (curW == reqW && curH == reqH) {
                                            // Idle exact dimension match already in slot: reuse cleanly
                                            return;
                                        }
                                        sIconPool.release(curHolder, curW, curH, SystemClock.uptimeMillis());
                                        targetField.set(param.thisObject, null);
                                    } else {
                                        // Live animating holder: shield from >4-app overwrite until hideSurfaceControl
                                        if (sDisplacedHolders != null) {
                                            sDisplacedHolders.put(
                                                    curSc, curHolder, curW, curH, SystemClock.uptimeMillis());
                                        }
                                        targetField.set(param.thisObject, null);
                                    }
                                }
                            }

                            Object pooled = acquireValidPooledHolder(reqW, reqH, reqParent);
                            if (pooled != null) {
                                targetField.set(param.thisObject, pooled);
                            }
                        } catch (Throwable ignored) {}
                    }
                });

                XposedBridge.hookAllMethods(ispCls, "hideSurfaceControl", new XC_MethodHook() {
                    @Override
                    protected void beforeHookedMethod(MethodHookParam param) {
                        if (!FoldConfig.sEnabled || sIconPool == null || fIspTemp == null) return;
                        if (param.args == null || param.args.length < 1 || !(param.args[0] instanceof SurfaceControl)) {
                            return;
                        }
                        sIspInstanceRef = new WeakReference<Object>(param.thisObject);
                        SurfaceControl hiddenSc = (SurfaceControl) param.args[0];
                        try {
                            if (sDisplacedHolders != null) {
                                DisplacedHolderTable.Entry displaced = sDisplacedHolders.take(hiddenSc);
                                if (displaced != null && isScValidAndLive(hiddenSc)) {
                                    if (mHolderSetUsed != null) {
                                        try { mHolderSetUsed.invoke(displaced.holder, Boolean.FALSE); } catch (Throwable ignored) {}
                                    }
                                    sIconPool.release(
                                            displaced.holder, displaced.width, displaced.height,
                                            SystemClock.uptimeMillis());
                                }
                            }
                            Object tempHolder = fIspTemp.get(param.thisObject);
                            if (tempHolder == null) return;
                            SurfaceControl tempSc = (SurfaceControl) mHolderGetSc.invoke(tempHolder);
                            if (tempSc != null && tempSc == hiddenSc && isScValidAndLive(tempSc)) {
                                int tw = ((Integer) mScGetWidth.invoke(tempSc)).intValue();
                                int th = ((Integer) mScGetHeight.invoke(tempSc)).intValue();
                                sIconPool.release(tempHolder, tw, th, SystemClock.uptimeMillis());
                                fIspTemp.set(param.thisObject, null);
                            }
                        } catch (Throwable ignored) {}
                    }
                });
            }
            return true;
        } catch (Throwable t) {
            XposedBridge.log(TAG + ": [WARN] IconSurfaceProvider hook skip: " + t.getMessage());
            return false;
        }
    }

    private static boolean installMultiOpenHooks(ClassLoader cl) {
        try {
            Class<?> rtrCls = cl.loadClass("com.oplus.quickstep.utils.RemoteToRecentsTransitionHelper");
            Class<?> mopCls = cl.loadClass("com.oplus.quickstep.utils.MultiOpenPreStartHelper");
            fRtrMultiOpenId = findField(rtrCls, "multiOpenTransitionId");
            fMopMultiOpenAnimId = findField(mopCls, "multiOpenAnimId");
            fMopLock = findField(mopCls, "multiOpenLock");

            try {
                Class<?> rauCls = cl.loadClass("com.oplus.systemui.shared.system.RemoteAnimationUtil");
                Class<?> infoCls = Class.forName("android.window.TransitionInfo");
                mRauGetRemoteTransitionId = rauCls.getMethod("getRemoteTransitionId", infoCls);
                mRauGetMergedTransition = rauCls.getMethod("getMergedTransition", infoCls);
                mInfoGetChanges = infoCls.getMethod("getChanges");
                Class<?> chgCls = Class.forName("android.window.TransitionInfo$Change");
                mChangeGetTaskInfo = chgCls.getMethod("getTaskInfo");
                Class<?> rtiCls = Class.forName("android.app.ActivityManager$RunningTaskInfo");
                mTaskGetActivityType = rtiCls.getMethod("getActivityType");
                fTaskBaseActivity = findField(rtiCls, "baseActivity");
                mCompGetClassName = ComponentName.class.getMethod("getClassName");
                Class<?> dpaCompCls = Class.forName("com.android.launcher.filter.DeepProtectedAppsManager$Companion", false, cl);
                Class<?> dpaCls = Class.forName("com.android.launcher.filter.DeepProtectedAppsManager", false, cl);
                fDpaCompanion = dpaCls.getField("Companion");
                mDpaGetHiddenComp = dpaCompCls.getMethod("getAppHiddenEntryComponent");
            } catch (Throwable ignored) {}

            if (fRtrMultiOpenId != null && mRauGetRemoteTransitionId != null && mRauGetMergedTransition != null) {
                XposedBridge.hookAllMethods(rtrCls, "continueNextRemoteAnimDirectly", new XC_MethodHook() {
                    private final ThreadLocal<int[]> mState = new ThreadLocal<int[]>();

                    @Override
                    protected void beforeHookedMethod(MethodHookParam param) {
                        mState.set(null);
                        if (!FoldConfig.sEnabled) return;
                        if (param.args == null || param.args.length < 2 || param.args[1] == null) return;
                        try {
                            AtomicInteger atom = (AtomicInteger) fRtrMultiOpenId.get(param.thisObject);
                            if (atom == null) return;
                            int curId = atom.get();
                            Object info = param.args[1];
                            int reqId = ((Integer) mRauGetRemoteTransitionId.invoke(null, info)).intValue();
                            Object merged = mRauGetMergedTransition.invoke(null, info);
                            boolean hidden = hasHiddenAppChange(info);
                            long nowMs = SystemClock.uptimeMillis();
                            if (curId == -1) {
                                if (merged != null && !hidden && reqId > 0) {
                                    sRemoteMultiOpenGate.seedActiveIfAbsent(reqId, nowMs);
                                    mState.set(new int[] { -1, reqId });
                                }
                                return;
                            }
                            sRemoteMultiOpenGate.seedActiveIfAbsent(curId, nowMs);
                            if (sRemoteMultiOpenGate.tryEnter(reqId, merged != null, hidden, nowMs)) {
                                mState.set(new int[] { curId, reqId });
                                atom.set(-1);
                            }
                        } catch (Throwable ignored) {}
                    }

                    @Override
                    protected void afterHookedMethod(MethodHookParam param) {
                        int[] st = mState.get();
                        mState.set(null);
                        if (st == null) return;
                        int savedCur = st[0];
                        int enteredReq = st[1];
                        if (!Boolean.TRUE.equals(param.getResult())) {
                            if (enteredReq > 0) {
                                sRemoteMultiOpenGate.onFinish(enteredReq);
                            }
                            if (savedCur != -1) {
                                try {
                                    AtomicInteger atom = (AtomicInteger) fRtrMultiOpenId.get(param.thisObject);
                                    if (atom != null && atom.get() == -1) {
                                        atom.set(savedCur);
                                    }
                                } catch (Throwable ignored) {}
                            }
                        }
                    }
                });

                XposedBridge.hookAllMethods(rtrCls, "setMultiOpenTransitionId", new XC_MethodHook() {
                    @Override
                    protected void beforeHookedMethod(MethodHookParam param) {
                        if (param.args != null && param.args.length >= 1 && param.args[0] instanceof Integer) {
                            int nextId = ((Integer) param.args[0]).intValue();
                            if (nextId == -1) {
                                try {
                                    AtomicInteger atom = (AtomicInteger) fRtrMultiOpenId.get(param.thisObject);
                                    int prevId = (atom != null) ? atom.get() : -1;
                                    if (prevId > 0) sRemoteMultiOpenGate.onFinish(prevId);
                                } catch (Throwable ignored) {}
                                sRemoteMultiOpenGate.pruneStale(SystemClock.uptimeMillis());
                            } else if (nextId > 0) {
                                sRemoteMultiOpenGate.seedActiveIfAbsent(nextId, SystemClock.uptimeMillis());
                            }
                        }
                    }
                });
            }

            if (fMopMultiOpenAnimId != null && fMopLock != null) {
                XposedBridge.hookAllMethods(mopCls, "preStartMultiOpenAnim", new XC_MethodHook() {
                    private final ThreadLocal<int[]> mMopState = new ThreadLocal<int[]>();
                    private final ThreadLocal<Lock> mHeldLock = new ThreadLocal<Lock>();

                    @Override
                    protected void beforeHookedMethod(MethodHookParam param) {
                        mMopState.set(null);
                        mHeldLock.set(null);
                        if (!FoldConfig.sEnabled) return;
                        if (param.args == null || param.args.length < 5) return;
                        Lock lock = null;
                        boolean lockAcquired = false;
                        try {
                            int transId = ((Integer) param.args[0]).intValue();
                            Object targets = param.args[3];
                            boolean hasTargets = (targets instanceof Object[]) && ((Object[]) targets).length > 0;
                            boolean hidden = hasHiddenAppChange(param.args[4]);
                            lock = (Lock) fMopLock.get(param.thisObject);
                            AtomicInteger atom = (AtomicInteger) fMopMultiOpenAnimId.get(param.thisObject);
                            if (lock == null || atom == null) return;
                            lock.lock();
                            lockAcquired = true;
                            mHeldLock.set(lock);
                            long nowMs = SystemClock.uptimeMillis();
                            int cur = atom.get();
                            if (cur == -1) {
                                if (hasTargets && !hidden && transId > 0) {
                                    sPreStartMultiOpenGate.seedActiveIfAbsent(transId, nowMs);
                                    mMopState.set(new int[] { -1, transId });
                                }
                                return;
                            }
                            sPreStartMultiOpenGate.seedActiveIfAbsent(cur, nowMs);
                            if (sPreStartMultiOpenGate.tryEnter(transId, hasTargets, hidden, nowMs)) {
                                mMopState.set(new int[] { cur, transId });
                                atom.set(-1);
                            }
                        } catch (Throwable t) {
                            if (lockAcquired && lock != null) {
                                mHeldLock.set(null);
                                try { lock.unlock(); } catch (Throwable ignored) {}
                            }
                        }
                    }

                    @Override
                    protected void afterHookedMethod(MethodHookParam param) {
                        int[] st = mMopState.get();
                        Lock lock = mHeldLock.get();
                        mMopState.set(null);
                        mHeldLock.set(null);
                        try {
                            if (st != null && !Boolean.TRUE.equals(param.getResult())) {
                                int savedCur = st[0];
                                int enteredId = st[1];
                                if (enteredId > 0) {
                                    sPreStartMultiOpenGate.onFinish(enteredId);
                                }
                                if (savedCur != -1) {
                                    try {
                                        AtomicInteger atom = (AtomicInteger) fMopMultiOpenAnimId.get(param.thisObject);
                                        if (atom != null && atom.get() == -1) {
                                            atom.set(savedCur);
                                        }
                                    } catch (Throwable ignored) {}
                                }
                            }
                        } finally {
                            if (lock != null) {
                                try { lock.unlock(); } catch (Throwable ignored) {}
                            }
                        }
                    }
                });

                XposedBridge.hookAllMethods(mopCls, "abortPreStartMultiOpenAnim", new XC_MethodHook() {
                    @Override
                    protected void afterHookedMethod(MethodHookParam param) {
                        if (param.args != null && param.args.length >= 1 && param.args[0] instanceof Integer) {
                            sPreStartMultiOpenGate.onFinish(((Integer) param.args[0]).intValue());
                        }
                    }
                });
                XposedBridge.hookAllMethods(mopCls, "onFinishMultiOpenToHomeAnim", new XC_MethodHook() {
                    @Override
                    protected void afterHookedMethod(MethodHookParam param) {
                        if (param.args != null && param.args.length >= 2
                                && param.args[0] instanceof Integer && param.args[1] instanceof Boolean) {
                            if (Boolean.TRUE.equals(param.args[1])) {
                                sPreStartMultiOpenGate.clear();
                            } else {
                                sPreStartMultiOpenGate.onFinish(((Integer) param.args[0]).intValue());
                            }
                        }
                    }
                });
                XposedBridge.hookAllMethods(mopCls, "reset", new XC_MethodHook() {
                    @Override
                    protected void afterHookedMethod(MethodHookParam param) {
                        sPreStartMultiOpenGate.clear();
                    }
                });
            }
            return true;
        } catch (Throwable t) {
            XposedBridge.log(TAG + ": [WARN] MultiOpenGate hook skip: " + t.getMessage());
            return false;
        }
    }

    private static boolean hasHiddenAppChange(Object transitionInfo) {
        String hiddenCls = sHiddenEntryClsName;
        if (hiddenCls == null && fDpaCompanion != null && mDpaGetHiddenComp != null && mCompGetClassName != null) {
            try {
                Object dpaComp = fDpaCompanion.get(null);
                Object hiddenComp = (dpaComp != null) ? mDpaGetHiddenComp.invoke(dpaComp) : null;
                if (hiddenComp instanceof ComponentName) {
                    hiddenCls = (String) mCompGetClassName.invoke(hiddenComp);
                    sHiddenEntryClsName = hiddenCls;
                }
            } catch (Throwable ignored) {}
        }
        if (transitionInfo == null || mInfoGetChanges == null || mChangeGetTaskInfo == null
                || mTaskGetActivityType == null || hiddenCls == null) {
            return true; // Fail safe if introspection is unavailable
        }
        try {
            Object changesObj = mInfoGetChanges.invoke(transitionInfo);
            if (!(changesObj instanceof List)) return true;
            List<?> changes = (List<?>) changesObj;
            for (int i = 0; i < changes.size(); i++) {
                Object chg = changes.get(i);
                if (chg == null) continue;
                Object taskInfo = mChangeGetTaskInfo.invoke(chg);
                if (taskInfo == null) continue;
                int actType = ((Integer) mTaskGetActivityType.invoke(taskInfo)).intValue();
                if (actType != 1) continue;
                Object base = (fTaskBaseActivity != null) ? fTaskBaseActivity.get(taskInfo) : null;
                if (base instanceof ComponentName && mCompGetClassName != null
                        && sHiddenEntryClsName.equals(mCompGetClassName.invoke(base))) {
                    return true;
                }
            }
            return false;
        } catch (Throwable ignored) {
            return true;
        }
    }

    private static Object acquireValidPooledHolder(int width, int height, SurfaceControl parent) {
        if (sIconPool == null) return null;
        for (int tries = 0; tries < ICON_POOL_CAPACITY; tries++) {
            Object holder = sIconPool.acquire(width, height);
            if (holder == null) return null;
            try {
                SurfaceControl sc = (SurfaceControl) mHolderGetSc.invoke(holder);
                long scPtr = getScPtr(sc);
                if (sc != null && sc.isValid() && (fScNativeObj == null || scPtr != 0L)) {
                    if (parent != null && isScValidAndLive(parent)) {
                        long parentPtr = getScPtr(parent);
                        int reqCaps = FoldMath.CAP_TX_POOL | FoldMath.CAP_REPARENT;
                        boolean reparented = (scPtr != 0L && parentPtr != 0L
                                && FoldMath.isLoaded()
                                && (FoldMath.getDirectGuiCaps() & reqCaps) == reqCaps
                                && FoldMath.nativeCommitReparent(scPtr, parentPtr) > 0);
                        if (!reparented && mTxReparent != null) {
                            SurfaceControl.Transaction tx = new SurfaceControl.Transaction();
                            try {
                                mTxReparent.invoke(tx, sc, parent);
                                tx.apply();
                            } finally {
                                tx.close();
                            }
                        }
                    }
                    return holder;
                }
            } catch (Throwable ignored) {}
        }
        return null;
    }

    private static long getScPtr(SurfaceControl sc) {
        if (sc == null || !sc.isValid() || fScNativeObj == null) return 0L;
        try {
            return fScNativeObj.getLong(sc);
        } catch (Throwable ignored) {
            return 0L;
        }
    }

    private static boolean isScValidAndLive(SurfaceControl sc) {
        if (sc == null || !sc.isValid()) return false;
        if (fScNativeObj != null) {
            return getScPtr(sc) != 0L;
        }
        return true;
    }

    private static void releaseHolderSafely(Object holder) {
        if (holder == null || mHolderGetSc == null || mIspReleaseSc == null) return;
        WeakReference<Object> ref = sIspInstanceRef;
        Object isp = (ref != null) ? ref.get() : null;
        if (isp == null) return;
        try {
            Object scObj = mHolderGetSc.invoke(holder);
            if (scObj instanceof SurfaceControl && ((SurfaceControl) scObj).isValid()) {
                TL_EVICTING_ICON.set(Boolean.TRUE);
                try {
                    mIspReleaseSc.invoke(isp, scObj);
                } finally {
                    TL_EVICTING_ICON.set(Boolean.FALSE);
                }
            }
        } catch (Throwable ignored) {}
    }

    private static Field findField(Class<?> cls, String name) {
        Class<?> c = cls;
        while (c != null && c != Object.class) {
            try {
                Field f = c.getDeclaredField(name);
                f.setAccessible(true);
                return f;
            } catch (NoSuchFieldException ignored) {
                c = c.getSuperclass();
            }
        }
        return null;
    }

    private static Method findNoArgMethod(Class<?> cls, String name) {
        Class<?> c = cls;
        while (c != null && c != Object.class) {
            try {
                Method m = c.getDeclaredMethod(name);
                m.setAccessible(true);
                return m;
            } catch (NoSuchMethodException ignored) {
                c = c.getSuperclass();
            }
        }
        return null;
    }
}
