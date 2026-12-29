package me.rk.foldmotion;

import java.lang.ref.WeakReference;
import java.util.function.ObjLongConsumer;

/**
 * 32-slot lock-free-hit ring table keyed by (nativePtr, WeakReference&lt;Object&gt;)
 * plus helper rings and a generic ObjLongConsumer&lt;float[]&gt; surface-FX bridge.
 */
final class SurfStateRing<T> {
    interface Factory<T> {
        T create();
    }

    interface FxReaderDelegate {
        int readFx(long scPtr, float[] out42);
    }

    private final int mCap;
    private final long[] mPtrs;
    @SuppressWarnings("unchecked")
    private final WeakReference<Object>[] mRefs;
    private final Object[] mVals;
    private final long[] mTouchSeq;
    private final Object mWriteLock = new Object();
    private long mSeq = 0L;

    @SuppressWarnings("unchecked")
    SurfStateRing(int capacity) {
        mCap = Math.max(4, capacity);
        mPtrs = new long[mCap];
        mRefs = (WeakReference<Object>[]) new WeakReference[mCap];
        mVals = new Object[mCap];
        mTouchSeq = new long[mCap];
    }

    @SuppressWarnings("unchecked")
    T getFast(long scPtr, Object keyObj) {
        if (scPtr == 0L || keyObj == null) {
            return null;
        }
        for (int i = 0; i < mCap; i++) {
            if (mPtrs[i] == scPtr) {
                WeakReference<Object> ref = mRefs[i];
                if (ref != null && ref.get() == keyObj) {
                    mTouchSeq[i] = ++mSeq;
                    return (T) mVals[i];
                }
            }
        }
        return null;
    }

    @SuppressWarnings("unchecked")
    T putOrGet(long scPtr, Object keyObj, Factory<T> factory) {
        if (scPtr == 0L || keyObj == null || factory == null) {
            return null;
        }
        T fast = getFast(scPtr, keyObj);
        if (fast != null) {
            return fast;
        }
        synchronized (mWriteLock) {
            int freeIdx = -1;
            int oldestIdx = 0;
            long oldestSeq = Long.MAX_VALUE;
            for (int i = 0; i < mCap; i++) {
                WeakReference<Object> ref = mRefs[i];
                Object curObj = (ref != null) ? ref.get() : null;
                if (mPtrs[i] == scPtr && curObj == keyObj && mVals[i] != null) {
                    mTouchSeq[i] = ++mSeq;
                    return (T) mVals[i];
                }
                if (curObj == null || mPtrs[i] == 0L) {
                    if (freeIdx == -1) freeIdx = i;
                } else if (mPtrs[i] == scPtr) {
                    // Recycled native pointer now belongs to a different object -> reuse same slot cleanly.
                    freeIdx = i;
                    break;
                }
                if (mTouchSeq[i] < oldestSeq) {
                    oldestSeq = mTouchSeq[i];
                    oldestIdx = i;
                }
            }
            int slot = (freeIdx >= 0) ? freeIdx : oldestIdx;
            T created = factory.create();
            mVals[slot] = created;
            mRefs[slot] = new WeakReference<Object>(keyObj);
            mTouchSeq[slot] = ++mSeq;
            mPtrs[slot] = scPtr;
            return created;
        }
    }

    void remove(long scPtr, Object keyObj) {
        if (keyObj == null && scPtr == 0L) return;
        synchronized (mWriteLock) {
            for (int i = 0; i < mCap; i++) {
                WeakReference<Object> ref = mRefs[i];
                Object curObj = (ref != null) ? ref.get() : null;
                if ((scPtr != 0L && mPtrs[i] == scPtr) || (keyObj != null && curObj == keyObj)) {
                    mPtrs[i] = 0L;
                    mRefs[i] = null;
                    mVals[i] = null;
                    mTouchSeq[i] = 0L;
                }
            }
        }
    }

    static final class Qtm9Ring {
        private static final int CAP = 8;
        @SuppressWarnings("unchecked")
        private final WeakReference<Object>[] mRefs = (WeakReference<Object>[]) new WeakReference[CAP];
        private final long[] mTouchSeq = new long[CAP];
        private long mSeq = 0L;

        synchronized boolean containsOrAdd(Object qtm9) {
            if (qtm9 == null) return false;
            int freeIdx = -1;
            int oldestIdx = 0;
            long oldestSeq = Long.MAX_VALUE;
            for (int i = 0; i < CAP; i++) {
                WeakReference<Object> r = mRefs[i];
                Object cur = (r != null) ? r.get() : null;
                if (cur == qtm9) {
                    mTouchSeq[i] = ++mSeq;
                    return true;
                }
                if (cur == null) {
                    if (freeIdx == -1) freeIdx = i;
                } else if (mTouchSeq[i] < oldestSeq) {
                    oldestSeq = mTouchSeq[i];
                    oldestIdx = i;
                }
            }
            int slot = (freeIdx >= 0) ? freeIdx : oldestIdx;
            mRefs[slot] = new WeakReference<Object>(qtm9);
            mTouchSeq[slot] = ++mSeq;
            return false;
        }
    }

    static ObjLongConsumer<float[]> createSurfaceFxReader(final FxReaderDelegate delegate) {
        return new ObjLongConsumer<float[]>() {
            @Override
            public void accept(float[] out42, long scPtr) {
                if (out42 == null || out42.length < 42) return;
                if (scPtr == 0L || delegate == null) {
                    out42[0] = 0f;
                    out42[41] = 0f;
                    return;
                }
                delegate.readFx(scPtr, out42);
            }
        };
    }
}
