package me.rk.foldmotion;

import java.lang.ref.WeakReference;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReferenceArray;
import java.util.function.BiConsumer;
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

    interface FxCommitDelegate {
        int commit(
                long txPtr, long scPtr, int flags, int layerOrder,
                float m00, float m10, float m01, float m11,
                float posX, float posY, float alpha, float corner);
    }

    private static final class Entry<T> {
        final long scPtr;
        final WeakReference<Object> ref;
        final T val;
        volatile long touchSeq;

        Entry(long scPtr, Object keyObj, T val, long seq) {
            this.scPtr = scPtr;
            this.ref = new WeakReference<Object>(keyObj);
            this.val = val;
            this.touchSeq = seq;
        }
    }

    private final int mCap;
    private final AtomicReferenceArray<Entry<T>> mSlots;
    private final AtomicLong mSeq = new AtomicLong(0L);
    private final Object mWriteLock = new Object();

    SurfStateRing(int capacity) {
        mCap = Math.max(4, capacity);
        mSlots = new AtomicReferenceArray<Entry<T>>(mCap);
    }

    T getFast(long scPtr, Object keyObj) {
        if (scPtr == 0L || keyObj == null) {
            return null;
        }
        for (int i = 0; i < mCap; i++) {
            Entry<T> e = mSlots.get(i);
            if (e != null && e.scPtr == scPtr && e.ref.get() == keyObj) {
                e.touchSeq = mSeq.incrementAndGet();
                return e.val;
            }
        }
        return null;
    }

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
                Entry<T> e = mSlots.get(i);
                Object curObj = (e != null) ? e.ref.get() : null;
                if (e != null && e.scPtr == scPtr && curObj == keyObj) {
                    e.touchSeq = mSeq.incrementAndGet();
                    return e.val;
                }
                if (e == null || curObj == null || e.scPtr == 0L) {
                    if (e != null && curObj == null) {
                        mSlots.lazySet(i, null);
                    }
                    if (freeIdx == -1) freeIdx = i;
                } else if (e.scPtr == scPtr) {
                    // Recycled native pointer now belongs to a different object -> reuse same slot cleanly.
                    freeIdx = i;
                    break;
                }
                if (e != null && e.touchSeq < oldestSeq) {
                    oldestSeq = e.touchSeq;
                    oldestIdx = i;
                }
            }
            int slot = (freeIdx >= 0) ? freeIdx : oldestIdx;
            T created = factory.create();
            long seq = mSeq.incrementAndGet();
            mSlots.set(slot, new Entry<T>(scPtr, keyObj, created, seq));
            return created;
        }
    }

    void remove(long scPtr, Object keyObj) {
        if (keyObj == null && scPtr == 0L) return;
        synchronized (mWriteLock) {
            for (int i = 0; i < mCap; i++) {
                Entry<T> e = mSlots.get(i);
                if (e == null) continue;
                Object curObj = e.ref.get();
                if ((scPtr != 0L && e.scPtr == scPtr) || (keyObj != null && curObj == keyObj)) {
                    mSlots.set(i, null);
                }
            }
        }
    }

    static final class Qtm9Ring {
        private static final int CAP = 16;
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

    static BiConsumer<long[], float[]> createSurfaceFxCommitter(final FxCommitDelegate delegate) {
        return new BiConsumer<long[], float[]>() {
            @Override
            public void accept(long[] args4, float[] vals8) {
                if (args4 == null || args4.length < 4 || vals8 == null || vals8.length < 8) return;
                if (delegate == null || args4[0] == 0L || args4[1] == 0L || args4[2] == 0L) {
                    args4[2] = 0L;
                    return;
                }
                int applied = delegate.commit(
                        args4[0], args4[1], (int) args4[2], (int) args4[3],
                        vals8[0], vals8[1], vals8[2], vals8[3],
                        vals8[4], vals8[5], vals8[6], vals8[7]);
                args4[2] = applied;
            }
        };
    }
}
