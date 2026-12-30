package me.rk.foldmotion;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Executor;

public final class ParallelLaunchUnlockerTest {

    private static int sPass = 0;
    private static int sFail = 0;

    private static void check(boolean cond, String msg) {
        if (cond) {
            sPass++;
        } else {
            sFail++;
            System.err.println("FAIL: " + msg);
        }
    }

    private static void testHardwareLayerRefCountOverlappingTransitions() {
        ParallelLaunchUnlocker.HardwareLayerRefCounter rc =
                new ParallelLaunchUnlocker.HardwareLayerRefCounter();
        Object viewA = new Object();

        check(rc.onSetLayerType(viewA, 2, 0L),
                "first enter (0 -> 1) should apply LAYER_TYPE_HARDWARE");
        check(rc.getRefCount(viewA) == 1, "refcount should be 1");

        check(!rc.onSetLayerType(viewA, 2, 50L),
                "second overlapping enter (1 -> 2) should skip redundant setLayerType(2)");
        check(rc.getRefCount(viewA) == 2, "refcount should be 2");

        check(rc.onSetLayerType(viewA, 1, 75L),
                "LAYER_TYPE_SOFTWARE (1) must never be suppressed or mutate HARDWARE refcount");
        check(rc.getRefCount(viewA) == 2, "refcount stays 2 across LAYER_TYPE_SOFTWARE");

        check(!rc.onSetLayerType(viewA, 0, 100L),
                "first exit (2 -> 1) must suppress reset(0) while overlapping transition runs");
        check(rc.getRefCount(viewA) == 1, "refcount should be 1");

        check(rc.onSetLayerType(viewA, 0, 200L),
                "final exit (1 -> 0) must allow LAYER_TYPE_NONE");
        check(rc.getRefCount(viewA) == 0, "refcount should be 0");
    }

    private static void testHardwareLayerRefCountWatchdogExpiry() {
        ParallelLaunchUnlocker.HardwareLayerRefCounter rc =
                new ParallelLaunchUnlocker.HardwareLayerRefCounter();
        Object viewA = new Object();

        check(rc.onSetLayerType(viewA, 2, 0L), "enter at t=0");
        check(!rc.onSetLayerType(viewA, 2, 50L), "overlapping enter at t=50");
        check(rc.getRefCount(viewA) == 2, "refcount=2 before orphan");

        // Missed exit #1, then exit arrives after >1500ms watchdog window
        check(rc.onSetLayerType(viewA, 0, 1600L),
                "expired watchdog (>1500ms) must reset refcount and permit LAYER_TYPE_NONE");
        check(rc.getRefCount(viewA) == 0, "refcount must reset to 0 on expiry");

        // Also verify explicit pruneExpired & pruneViewIfExpired (must NOT report already-released views)
        Object viewB = new Object();
        check(rc.onSetLayerType(viewB, 2, 2000L), "enter viewB at t=2000");
        check(!rc.pruneViewIfExpired(viewB, 2500L), "viewB not expired at t=2500");
        check(rc.pruneExpired(2500L) == 0, "not expired yet at t=2500");
        check(rc.pruneViewIfExpired(viewB, 3600L), "viewB expired at t=3600");
        check(!rc.pruneViewIfExpired(viewB, 3601L), "viewB already cleared, must not trigger twice");
        check(rc.getRefCount(viewB) == 0, "viewB refcount reset after prune");

        // Normal 2 -> 0 -> SOFTWARE(1) sequence must return pruneViewIfExpired == false at t+1600ms
        Object viewC = new Object();
        check(rc.onSetLayerType(viewC, 2, 4000L), "enter viewC at t=4000");
        check(rc.onSetLayerType(viewC, 0, 4100L), "normal exit viewC at t=4100");
        check(rc.onSetLayerType(viewC, 1, 4300L), "software layer on viewC at t=4300");
        check(!rc.pruneViewIfExpired(viewC, 5600L), "already exited viewC must not expire and clobber LAYER_TYPE_SOFTWARE");
    }

    private static void testIconSurfacePool6SlotsReuseAndDimensionMatch() {
        ParallelLaunchUnlocker.IconSurfacePool pool =
                new ParallelLaunchUnlocker.IconSurfacePool(6);
        Object[] holders180 = new Object[4];
        Object[] holders360 = new Object[3];
        for (int i = 0; i < 4; i++) holders180[i] = new Object();
        for (int i = 0; i < 3; i++) holders360[i] = new Object();

        pool.release(holders180[0], 180, 180, 10L);
        pool.release(holders180[1], 180, 180, 20L);
        pool.release(holders360[0], 360, 180, 30L);
        pool.release(holders180[2], 180, 180, 40L);
        pool.release(holders360[1], 360, 180, 50L);
        pool.release(holders180[3], 180, 180, 60L);
        check(pool.size() == 6, "pool holds 6 holders without eviction");

        // Releasing 7th holder evicts oldest (holders180[0])
        pool.release(holders360[2], 360, 180, 70L);
        check(pool.size() == 6, "pool stays capped at 6 after 7th release");

        // Rejects mismatched dimensions
        check(pool.acquire(240, 240) == null, "mismatched dimensions must return null");

        // Acquire exact (360, 180)
        Object a360_1 = pool.acquire(360, 180);
        Object a360_2 = pool.acquire(360, 180);
        Object a360_3 = pool.acquire(360, 180);
        check(a360_1 != null && a360_2 != null && a360_3 != null,
                "should retrieve all 3 pooled (360x180) holders");
        check(a360_1 != a360_2 && a360_2 != a360_3 && a360_1 != a360_3,
                "acquired holders must be distinct");
        check(pool.acquire(360, 180) == null, "no more 360x180 holders left");

        // Remaining 3 slots are 180x180 (holders180[0] was evicted -> [1], [2], [3] remain)
        Object a180_1 = pool.acquire(180, 180);
        Object a180_2 = pool.acquire(180, 180);
        Object a180_3 = pool.acquire(180, 180);
        check(a180_1 != null && a180_2 != null && a180_3 != null,
                "remaining 3 180x180 holders preserved");
        check(a180_1 != holders180[0] && a180_2 != holders180[0] && a180_3 != holders180[0],
                "oldest holders180[0] should have been evicted");
        check(pool.acquire(180, 180) == null, "pool empty");
    }

    private static void testMultiOpenGateAllowsUpTo4AndRejectsNullOrHidden() {
        ParallelLaunchUnlocker.MultiOpenGate gate =
                new ParallelLaunchUnlocker.MultiOpenGate(4);

        // Must reject mergedTransition == null or isHiddenApp == true
        check(!gate.tryEnter(10, false, false, 100L), "reject when mergedTransition == null");
        check(!gate.tryEnter(11, true, true, 100L), "reject when isHiddenApp == true");
        check(gate.activeCount() == 0, "rejected entries must not occupy slots");

        // Allows 4 concurrent IDs, rejects 5th
        check(gate.tryEnter(1, true, false, 100L), "allow slot 1");
        check(gate.tryEnter(2, true, false, 120L), "allow slot 2");
        check(gate.tryEnter(3, true, false, 140L), "allow slot 3");
        check(gate.tryEnter(4, true, false, 160L), "allow slot 4");
        check(!gate.tryEnter(5, true, false, 180L), "reject 5th concurrent ID when 4 slots active");

        // onFinish(2) frees a slot immediately
        gate.onFinish(2);
        check(gate.activeCount() == 3, "activeCount=3 after finish(2)");
        check(gate.tryEnter(5, true, false, 200L), "slot freed for ID 5 after onFinish(2)");

        // Stale IDs older than 1200ms are pruned automatically even if finish callback was lost
        // ID 1 started at 100L -> at 1400L (age 1300ms > 1200ms), IDs 1, 3, 4 should prune while ID 5 (200ms? no, 1400-200=1200 exact; at 1401ms also prunes)
        check(gate.tryEnter(6, true, false, 1350L),
                "stale slots (>1200ms old) pruned so ID 6 can enter without deadlock");
    }

    private static void testZoomOutCoalescerDropsIntermediateValues() {
        final List<Runnable> queue = new ArrayList<Runnable>();
        final List<Float> delivered = new ArrayList<Float>();

        Executor manualExec = new Executor() {
            @Override
            public void execute(Runnable command) {
                queue.add(command);
            }
        };

        ParallelLaunchUnlocker.ZoomOutCoalescer coalescer =
                new ParallelLaunchUnlocker.ZoomOutCoalescer(
                        manualExec,
                        new ParallelLaunchUnlocker.ZoomOutCoalescer.FloatSink() {
                            @Override
                            public void accept(float value) {
                                delivered.add(Float.valueOf(value));
                            }
                        });

        coalescer.submit(0.1f);
        coalescer.submit(0.3f);
        coalescer.submit(0.6f);
        coalescer.submit(0.9f);

        check(queue.size() == 1, "busy coalescer must enqueue only one drain task");
        check(delivered.isEmpty(), "queued work not yet executed");

        queue.remove(0).run();
        check(delivered.size() == 1, "intermediate zoom-out values must coalesce into single dispatch");
        check(Math.abs(delivered.get(0).floatValue() - 0.9f) < 1e-5f,
                "coalesced dispatch must deliver latest value 0.9f");
    }

    private static void testMultiOpenAndIconPool16Slots() {
        check(ParallelLaunchUnlocker.MULTI_OPEN_MAX_CONCURRENT == 16,
                "MULTI_OPEN_MAX_CONCURRENT must be 16");
        check(ParallelLaunchUnlocker.ICON_POOL_CAPACITY == 16,
                "ICON_POOL_CAPACITY must be 16");

        ParallelLaunchUnlocker.MultiOpenGate gate =
                new ParallelLaunchUnlocker.MultiOpenGate(ParallelLaunchUnlocker.MULTI_OPEN_MAX_CONCURRENT);
        for (int i = 1; i <= 16; i++) {
            check(gate.tryEnter(100 + i, true, false, 1000L + i), "allow concurrent open " + i);
        }
        check(!gate.tryEnter(999, true, false, 1050L), "reject 17th concurrent open");

        ParallelLaunchUnlocker.IconSurfacePool pool =
                new ParallelLaunchUnlocker.IconSurfacePool(ParallelLaunchUnlocker.ICON_POOL_CAPACITY);
        for (int i = 0; i < 16; i++) {
            pool.release(new Object(), 180, 180, 100L + i);
        }
        check(pool.size() == 16, "pool holds all 16 concurrent icon holders");
    }

    private static void testDisplacedHolderTablePreservesLiveHolders() {
        ParallelLaunchUnlocker.DisplacedHolderTable table =
                new ParallelLaunchUnlocker.DisplacedHolderTable(16);
        Object sc1 = new Object();
        Object h1 = new Object();
        Object sc2 = new Object();
        Object h2 = new Object();
        table.put(sc1, h1, 180, 180, 100L);
        table.put(sc2, h2, 360, 180, 120L);
        check(table.size() == 2, "two displaced live holders tracked");

        ParallelLaunchUnlocker.DisplacedHolderTable.Entry e1 = table.take(sc1);
        check(e1 != null && e1.holder == h1 && e1.width == 180 && e1.height == 180,
                "take returns exact holder and dimensions for sc1");
        check(table.take(sc1) == null, "second take on same sc returns null");
        check(table.size() == 1, "one displaced holder remains");
    }

    public static void main(String[] args) {
        testHardwareLayerRefCountOverlappingTransitions();
        testHardwareLayerRefCountWatchdogExpiry();
        testIconSurfacePool6SlotsReuseAndDimensionMatch();
        testMultiOpenGateAllowsUpTo4AndRejectsNullOrHidden();
        testMultiOpenAndIconPool16Slots();
        testDisplacedHolderTablePreservesLiveHolders();
        testZoomOutCoalescerDropsIntermediateValues();
        System.out.println("ParallelLaunchUnlockerTest: " + sPass + " passed, " + sFail + " failed");
        if (sFail > 0) {
            System.exit(1);
        }
    }
}
