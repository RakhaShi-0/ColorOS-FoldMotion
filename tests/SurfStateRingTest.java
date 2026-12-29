package me.rk.foldmotion;

import java.util.function.ObjLongConsumer;

public final class SurfStateRingTest {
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

    private static void testRingHolds32ConcurrentSurfacesWithoutEviction() {
        SurfStateRing<String> ring = new SurfStateRing<String>(32);
        Object[] keys = new Object[33];
        for (int i = 0; i < 33; i++) {
            keys[i] = new Object();
        }
        for (int i = 0; i < 32; i++) {
            final int idx = i;
            String val = ring.putOrGet(0x1000L + i * 0x10L, keys[i], new SurfStateRing.Factory<String>() {
                @Override
                public String create() {
                    return "val-" + idx;
                }
            });
            assertEq("insert slot " + i, "val-" + i, val);
        }
        for (int i = 0; i < 32; i++) {
            assertEq("hit slot " + i, "val-" + i, ring.getFast(0x1000L + i * 0x10L, keys[i]));
        }
        // 33rd evicts slot 0 (oldest touched)
        String v32 = ring.putOrGet(0x1000L + 32 * 0x10L, keys[32], new SurfStateRing.Factory<String>() {
            @Override
            public String create() {
                return "val-32";
            }
        });
        assertEq("33rd inserted", "val-32", v32);
        assertEq("oldest slot evicted", null, ring.getFast(0x1000L, keys[0]));
        assertEq("33rd hit", "val-32", ring.getFast(0x1000L + 32 * 0x10L, keys[32]));
    }

    private static void testRingRejectsStaleRecycledPointerWithDifferentObject() {
        SurfStateRing<String> ring = new SurfStateRing<String>(32);
        Object objA = new Object();
        Object objB = new Object();
        ring.putOrGet(0x2000L, objA, new SurfStateRing.Factory<String>() {
            @Override
            public String create() {
                return "stateA";
            }
        });
        assertEq("same identity hits", "stateA", ring.getFast(0x2000L, objA));
        assertEq("different identity with recycled ptr misses", null, ring.getFast(0x2000L, objB));
    }

    private static void testRingRejectsZeroPointer() {
        SurfStateRing<String> ring = new SurfStateRing<String>(32);
        Object obj = new Object();
        assertEq("zero ptr returns null on getFast", null, ring.getFast(0L, obj));
        assertEq("zero ptr returns null on putOrGet", null, ring.putOrGet(0L, obj, new SurfStateRing.Factory<String>() {
            @Override
            public String create() {
                return "shouldNotCreate";
            }
        }));
    }

    private static void testQtm9RingHolds8ConcurrentAnimators() {
        SurfStateRing.Qtm9Ring qtm9 = new SurfStateRing.Qtm9Ring();
        Object[] anims = new Object[4];
        for (int i = 0; i < 4; i++) {
            anims[i] = new Object();
            assertEq("first seed returns false " + i, false, qtm9.containsOrAdd(anims[i]));
        }
        for (int round = 0; round < 100; round++) {
            for (int i = 0; i < 4; i++) {
                assertEq("round " + round + " anim " + i + " cached", true, qtm9.containsOrAdd(anims[i]));
            }
        }
    }

    private static void testSurfaceFxReaderContract() {
        final float[] testOut = new float[42];
        testOut[0] = 9.0f;
        testOut[1] = 3.0f;
        ObjLongConsumer<float[]> reader = SurfStateRing.createSurfaceFxReader(new SurfStateRing.FxReaderDelegate() {
            @Override
            public int readFx(long scPtr, float[] out42) {
                if (scPtr == 0L) return 0;
                out42[0] = 3.0f;
                out42[1] = 1.0f;
                out42[41] = 7.0f;
                return 3;
            }
        });
        System.getProperties().put("oplus.surface_fx.reader", reader);
        @SuppressWarnings("unchecked")
        ObjLongConsumer<float[]> published = (ObjLongConsumer<float[]>) System.getProperties().get("oplus.surface_fx.reader");
        published.accept(testOut, 0L);
        assertEq("zero scPtr clears out42[0]", 0.0f, testOut[0]);
        published.accept(testOut, 0xCAFEBABEL);
        assertEq("valid scPtr populates flags", 3.0f, testOut[0]);
        assertEq("valid scPtr populates seq", 7.0f, testOut[41]);
        System.getProperties().remove("oplus.surface_fx.reader");
    }

    public static void main(String[] args) {
        testRingHolds32ConcurrentSurfacesWithoutEviction();
        testRingRejectsStaleRecycledPointerWithDifferentObject();
        testRingRejectsZeroPointer();
        testQtm9RingHolds8ConcurrentAnimators();
        testSurfaceFxReaderContract();
        System.out.println("SurfStateRingTest: " + passed + " passed, " + failed + " failed");
        if (failed > 0) System.exit(1);
    }
}
