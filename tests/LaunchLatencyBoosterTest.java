package me.rk.foldmotion;

public final class LaunchLatencyBoosterTest {
    private static int passed = 0;
    private static int failed = 0;

    private static void assertEq(String name, Object expected, Object actual) {
        if ((expected == null && actual == null) || (expected != null && expected.equals(actual))) {
            passed++;
        } else {
            failed++;
            System.err.println("FAIL [" + name + "]: expected=" + expected + " actual=" + actual);
        }
    }

    private static void testDebounceBlocksBounceAllowsRapidParallelTap() {
        assertEq("first tap never debounced", false,
                LaunchLatencyBooster.shouldDebounce(0L, 1000L, 55L));
        assertEq("0ms bounce blocked", true,
                LaunchLatencyBooster.shouldDebounce(1000L, 1000L, 55L));
        assertEq("25ms bounce blocked", true,
                LaunchLatencyBooster.shouldDebounce(1000L, 1025L, 55L));
        assertEq("55ms boundary blocked", true,
                LaunchLatencyBooster.shouldDebounce(1000L, 1055L, 55L));
        assertEq("56ms rapid switch allowed", false,
                LaunchLatencyBooster.shouldDebounce(1000L, 1056L, 55L));
        assertEq("120ms parallel switch allowed (was blocked by stock 200ms)", false,
                LaunchLatencyBooster.shouldDebounce(1000L, 1120L, 55L));
        assertEq("clock backwards handled safely", true,
                LaunchLatencyBooster.shouldDebounce(1000L, 980L, 55L));
        assertEq("large clock jump allowed", false,
                LaunchLatencyBooster.shouldDebounce(1000L, 500L, 55L));
    }

    private static void testPreWakeDedupeAndPkgGuard() {
        assertEq("null pkg rejected", false,
                LaunchLatencyBooster.shouldDispatchPreWake(null, null, 0L, 1000L, 400L));
        assertEq("empty pkg rejected", false,
                LaunchLatencyBooster.shouldDispatchPreWake("", null, 0L, 1000L, 400L));
        assertEq("launcher self rejected", false,
                LaunchLatencyBooster.shouldDispatchPreWake("com.android.launcher", null, 0L, 1000L, 400L));
        assertEq("first valid pkg allowed", true,
                LaunchLatencyBooster.shouldDispatchPreWake("com.whatsapp", null, 0L, 1000L, 400L));
        assertEq("same pkg within 400ms deduped (cancelled drag)", false,
                LaunchLatencyBooster.shouldDispatchPreWake("com.whatsapp", "com.whatsapp", 1000L, 1250L, 400L));
        assertEq("same pkg at 400ms boundary deduped", false,
                LaunchLatencyBooster.shouldDispatchPreWake("com.whatsapp", "com.whatsapp", 1000L, 1400L, 400L));
        assertEq("same pkg after 400ms allowed", true,
                LaunchLatencyBooster.shouldDispatchPreWake("com.whatsapp", "com.whatsapp", 1000L, 1401L, 400L));
        assertEq("different pkg immediately allowed on parallel switch", true,
                LaunchLatencyBooster.shouldDispatchPreWake("com.android.settings", "com.whatsapp", 1000L, 1060L, 400L));
    }

    private static void testSnapshotCompatibilityAndTransferMode() {
        assertEq("zero width rejected", LaunchLatencyBooster.SNAPSHOT_REJECT,
                LaunchLatencyBooster.classifySnapshotMode(0, 2408, 1080, 2408));
        assertEq("zero height rejected", LaunchLatencyBooster.SNAPSHOT_REJECT,
                LaunchLatencyBooster.classifySnapshotMode(1080, 0, 1080, 2408));
        assertEq("negative screen rejected", LaunchLatencyBooster.SNAPSHOT_REJECT,
                LaunchLatencyBooster.classifySnapshotMode(1080, 2408, -1, 2408));
        assertEq("landscape onto portrait rejected", LaunchLatencyBooster.SNAPSHOT_REJECT,
                LaunchLatencyBooster.classifySnapshotMode(2408, 1080, 1080, 2408));
        assertEq("portrait onto landscape rejected", LaunchLatencyBooster.SNAPSHOT_REJECT,
                LaunchLatencyBooster.classifySnapshotMode(1080, 2408, 2408, 1080));
        assertEq("square distorted onto tall portrait rejected", LaunchLatencyBooster.SNAPSHOT_REJECT,
                LaunchLatencyBooster.classifySnapshotMode(1080, 1080, 1080, 2408));
        assertEq("exact 1:1 full-res uses zero-copy setBuffer", LaunchLatencyBooster.SNAPSHOT_ZERO_COPY,
                LaunchLatencyBooster.classifySnapshotMode(1080, 2408, 1080, 2408));
        assertEq("low-res half-size uses scaled CPU fallback", LaunchLatencyBooster.SNAPSHOT_SCALED_CPU,
                LaunchLatencyBooster.classifySnapshotMode(540, 1204, 1080, 2408));
        assertEq("large non-1:1 buffer skips heavy CPU readback", LaunchLatencyBooster.SNAPSHOT_REJECT,
                LaunchLatencyBooster.classifySnapshotMode(1080, 2340, 1080, 2408));
    }

    // Regression tests for Final Review Critical #1, #2 & Important #1, #2, #3, #5
    private static void testStaleCallbackAndCrossAppGuard() {
        assertEq("matching active tap accepted", true,
                LaunchLatencyBooster.isPreStartCallbackCurrent(
                        5L, 5L, "com.whatsapp", "com.whatsapp", false, false, 120L));
        assertEq("stale tap generation after cancel/new tap rejected", false,
                LaunchLatencyBooster.isPreStartCallbackCurrent(
                        4L, 5L, "com.whatsapp", "com.whatsapp", false, false, 120L));
        assertEq("cross-app callback App A after App B tap rejected", false,
                LaunchLatencyBooster.isPreStartCallbackCurrent(
                        5L, 5L, "com.whatsapp", "com.android.settings", false, false, 80L));
        assertEq("already shown tap rejected", false,
                LaunchLatencyBooster.isPreStartCallbackCurrent(
                        5L, 5L, "com.whatsapp", "com.whatsapp", true, false, 80L));
        assertEq("cold active rejected", false,
                LaunchLatencyBooster.isPreStartCallbackCurrent(
                        5L, 5L, "com.whatsapp", "com.whatsapp", false, true, 80L));
        assertEq("expired capture >1000ms rejected", false,
                LaunchLatencyBooster.isPreStartCallbackCurrent(
                        5L, 5L, "com.whatsapp", "com.whatsapp", false, false, 1050L));
    }

    private static void testSnapshotSecurityOrientationAndWindowingGuards() {
        assertEq("secure layers rejected even at 1:1", LaunchLatencyBooster.SNAPSHOT_REJECT,
                LaunchLatencyBooster.classifySecureSnapshotMode(
                        true, 0L, 1, 1080, 2408, 1080, 2408));
        assertEq("protected HardwareBuffer usage rejected", LaunchLatencyBooster.SNAPSHOT_REJECT,
                LaunchLatencyBooster.classifySecureSnapshotMode(
                        false, 0x4000L, 1, 1080, 2408, 1080, 2408));
        assertEq("orientation metadata mismatch rejected", LaunchLatencyBooster.SNAPSHOT_REJECT,
                LaunchLatencyBooster.classifySecureSnapshotMode(
                        false, 0L, 2, 1080, 2408, 1080, 2408));
        assertEq("clean portrait 1:1 accepted zero-copy", LaunchLatencyBooster.SNAPSHOT_ZERO_COPY,
                LaunchLatencyBooster.classifySecureSnapshotMode(
                        false, 0L, 1, 1080, 2408, 1080, 2408));
        assertEq("unknown orientation 0 still accepted if dims match", LaunchLatencyBooster.SNAPSHOT_ZERO_COPY,
                LaunchLatencyBooster.classifySecureSnapshotMode(
                        false, 0L, 0, 1080, 2408, 1080, 2408));
        assertEq("fullscreen windowing mode 1 allowed", true,
                LaunchLatencyBooster.isFullscreenWindowingMode(1));
        assertEq("undefined windowing mode 0 allowed", true,
                LaunchLatencyBooster.isFullscreenWindowingMode(0));
        assertEq("freeform windowing mode 5 rejected", false,
                LaunchLatencyBooster.isFullscreenWindowingMode(5));
        assertEq("multi-window mode 6 rejected", false,
                LaunchLatencyBooster.isFullscreenWindowingMode(6));
    }

    private static void testPriorityGuardNeverDowngrades() {
        assertEq("top-app -10 must NOT be downgraded to -8", false,
                LaunchLatencyBooster.shouldElevateThreadPriority(-10, -8));
        assertEq("already -8 needs no syscall", false,
                LaunchLatencyBooster.shouldElevateThreadPriority(-8, -8));
        assertEq("default nice 0 elevated to -8", true,
                LaunchLatencyBooster.shouldElevateThreadPriority(0, -8));
        assertEq("background nice 4 elevated to -8", true,
                LaunchLatencyBooster.shouldElevateThreadPriority(4, -8));
    }

    private static void testAtomicWarmCacheAndPackedScreenSize() {
        LaunchLatencyBooster.WarmTaskInfo hit =
                new LaunchLatencyBooster.WarmTaskInfo("com.whatsapp", 42, true, 1000L);
        assertEq("fresh matching cache hit", true,
                LaunchLatencyBooster.isWarmCacheEntryValid(hit, "com.whatsapp", 1200L, 250L));
        assertEq("wrong pkg rejected atomically", false,
                LaunchLatencyBooster.isWarmCacheEntryValid(hit, "com.android.settings", 1100L, 250L));
        assertEq("expired cache rejected", false,
                LaunchLatencyBooster.isWarmCacheEntryValid(hit, "com.whatsapp", 1260L, 250L));
        assertEq("null cache rejected", false,
                LaunchLatencyBooster.isWarmCacheEntryValid(null, "com.whatsapp", 1100L, 250L));

        long packedPort = LaunchLatencyBooster.packScreenSize(1080, 2408);
        assertEq("unpacked portrait width", 1080, LaunchLatencyBooster.unpackScreenWidth(packedPort));
        assertEq("unpacked portrait height", 2408, LaunchLatencyBooster.unpackScreenHeight(packedPort));
        long packedLand = LaunchLatencyBooster.packScreenSize(2408, 1080);
        assertEq("unpacked landscape width", 2408, LaunchLatencyBooster.unpackScreenWidth(packedLand));
        assertEq("unpacked landscape height", 1080, LaunchLatencyBooster.unpackScreenHeight(packedLand));
    }

    private static void testRenderAndHwuiThreadTargetNice() {
        assertEq("RenderThread target nice", -10, LaunchLatencyBooster.classifyThreadTargetNice("RenderThread"));
        assertEq("hwuiTask0 target nice", -8, LaunchLatencyBooster.classifyThreadTargetNice("hwuiTask0"));
        assertEq("hwuiTask1 target nice", -8, LaunchLatencyBooster.classifyThreadTargetNice("hwuiTask1"));
        assertEq("1.raster target nice", -8, LaunchLatencyBooster.classifyThreadTargetNice("1.raster"));
        assertEq("launcher-loader untouched", 0, LaunchLatencyBooster.classifyThreadTargetNice("launcher-loader"));
        assertEq("null thread comm untouched", 0, LaunchLatencyBooster.classifyThreadTargetNice(null));
    }

    public static void main(String[] args) {
        testDebounceBlocksBounceAllowsRapidParallelTap();
        testPreWakeDedupeAndPkgGuard();
        testSnapshotCompatibilityAndTransferMode();
        testStaleCallbackAndCrossAppGuard();
        testSnapshotSecurityOrientationAndWindowingGuards();
        testPriorityGuardNeverDowngrades();
        testAtomicWarmCacheAndPackedScreenSize();
        testRenderAndHwuiThreadTargetNice();
        System.out.println("LaunchLatencyBoosterTest: " + passed + " passed, " + failed + " failed");
        if (failed > 0) {
            System.exit(1);
        }
    }
}
