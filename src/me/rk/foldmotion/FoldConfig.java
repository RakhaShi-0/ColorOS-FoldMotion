package me.rk.foldmotion;

import android.content.ContentResolver;
import android.content.Context;
import android.content.SharedPreferences;
import android.database.ContentObserver;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;

/**
 * Runtime configuration for FoldMotion.
 * Reads via exported ContentProvider + ContentObserver into static volatiles for zero-overhead 90fps access.
 */
public final class FoldConfig {
    public static final String PKG_NAME = "me.rk.foldmotion";
    public static final String AUTHORITY = "me.rk.foldmotion.config";
    public static final Uri CONTENT_URI = Uri.parse("content://" + AUTHORITY + "/config");
    public static final String PREFS_NAME = "foldmotion_prefs";

    public static final String KEY_ENABLED = "enabled";
    public static final String KEY_TILT_STRENGTH = "tilt_strength";
    public static final String KEY_SUCTION_WARP = "suction_warp";
    public static final String KEY_UNCURL_END = "uncurl_end";
    public static final String KEY_UNCURL_SPEED = "uncurl_speed";
    public static final String KEY_ANIM_RATE = "anim_rate";
    public static final String KEY_CLEAN_FUNNEL = "clean_funnel";
    public static final String KEY_HOT_PARALLEL_FIX = "hot_parallel_fix";
    public static final String KEY_ICON_SYNC = "icon_sync";

    public static final boolean DEF_ENABLED = true;
    public static final int DEF_TILT_STRENGTH = 100;
    public static final int DEF_SUCTION_WARP = 100;
    public static final int DEF_UNCURL_END = 94;
    public static final int DEF_UNCURL_SPEED = 100;
    public static final int DEF_ANIM_RATE = 100;
    public static final boolean DEF_CLEAN_FUNNEL = true;
    public static final boolean DEF_HOT_PARALLEL_FIX = true;
    public static final boolean DEF_ICON_SYNC = true;

    // Hot-path volatile state read inside com.android.launcher frame callbacks
    public static volatile boolean sEnabled = DEF_ENABLED;
    public static volatile float sTiltScale = DEF_TILT_STRENGTH / 100f;
    public static volatile float sWarpScale = DEF_SUCTION_WARP / 100f;
    public static volatile float sOpenEndP = DEF_UNCURL_END / 100f;
    public static volatile float sUncurlSpeed = DEF_UNCURL_SPEED / 100f;
    public static volatile float sAnimRate = DEF_ANIM_RATE / 100f;
    public static volatile boolean sCleanFunnel = DEF_CLEAN_FUNNEL;
    public static volatile boolean sHotParallelFix = DEF_HOT_PARALLEL_FIX;
    public static volatile boolean sIconSync = DEF_ICON_SYNC;

    private static volatile boolean sObserverRegistered = false;

    private FoldConfig() {}

    public static int clamp(int v, int min, int max) {
        return Math.max(min, Math.min(max, v));
    }

    public static void applyBundle(Bundle b) {
        if (b == null) return;
        sEnabled = b.getBoolean(KEY_ENABLED, DEF_ENABLED);
        int tilt = clamp(b.getInt(KEY_TILT_STRENGTH, DEF_TILT_STRENGTH), 0, 200);
        int warp = clamp(b.getInt(KEY_SUCTION_WARP, DEF_SUCTION_WARP), 0, 350);
        int uncurl = clamp(b.getInt(KEY_UNCURL_END, DEF_UNCURL_END), 80, 98);
        int uncurlSpd = clamp(b.getInt(KEY_UNCURL_SPEED, DEF_UNCURL_SPEED), 15, 250);
        int rate = clamp(b.getInt(KEY_ANIM_RATE, DEF_ANIM_RATE), 25, 250);
        sTiltScale = tilt / 100f;
        sWarpScale = warp / 100f;
        sOpenEndP = uncurl / 100f;
        sUncurlSpeed = uncurlSpd / 100f;
        sAnimRate = rate / 100f;
        sCleanFunnel = b.getBoolean(KEY_CLEAN_FUNNEL, DEF_CLEAN_FUNNEL);
        sHotParallelFix = b.getBoolean(KEY_HOT_PARALLEL_FIX, DEF_HOT_PARALLEL_FIX);
        sIconSync = b.getBoolean(KEY_ICON_SYNC, DEF_ICON_SYNC);
    }

    public static SharedPreferences getPrefs(Context ctx) {
        return ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
    }

    public static Bundle readBundleFromPrefs(Context ctx) {
        Bundle b = new Bundle();
        if (ctx == null) return b;
        try {
            SharedPreferences sp = getPrefs(ctx);
            b.putBoolean(KEY_ENABLED, sp.getBoolean(KEY_ENABLED, DEF_ENABLED));
            b.putInt(KEY_TILT_STRENGTH, clamp(sp.getInt(KEY_TILT_STRENGTH, DEF_TILT_STRENGTH), 0, 200));
            b.putInt(KEY_SUCTION_WARP, clamp(sp.getInt(KEY_SUCTION_WARP, DEF_SUCTION_WARP), 0, 350));
            b.putInt(KEY_UNCURL_END, clamp(sp.getInt(KEY_UNCURL_END, DEF_UNCURL_END), 80, 98));
            b.putInt(KEY_UNCURL_SPEED, clamp(sp.getInt(KEY_UNCURL_SPEED, DEF_UNCURL_SPEED), 15, 250));
            b.putInt(KEY_ANIM_RATE, clamp(sp.getInt(KEY_ANIM_RATE, DEF_ANIM_RATE), 25, 250));
            b.putBoolean(KEY_CLEAN_FUNNEL, sp.getBoolean(KEY_CLEAN_FUNNEL, DEF_CLEAN_FUNNEL));
            b.putBoolean(KEY_HOT_PARALLEL_FIX, sp.getBoolean(KEY_HOT_PARALLEL_FIX, DEF_HOT_PARALLEL_FIX));
            b.putBoolean(KEY_ICON_SYNC, sp.getBoolean(KEY_ICON_SYNC, DEF_ICON_SYNC));
        } catch (Throwable ignored) {}
        return b;
    }

    public static void saveToPrefs(Context ctx, boolean enabled, int tilt, int warp,
            int uncurl, int uncurlSpeed, int animRate, boolean cleanFunnel,
            boolean hotParallelFix, boolean iconSync) {
        if (ctx == null) return;
        SharedPreferences sp = getPrefs(ctx);
        sp.edit()
                .putBoolean(KEY_ENABLED, enabled)
                .putInt(KEY_TILT_STRENGTH, clamp(tilt, 0, 200))
                .putInt(KEY_SUCTION_WARP, clamp(warp, 0, 350))
                .putInt(KEY_UNCURL_END, clamp(uncurl, 80, 98))
                .putInt(KEY_UNCURL_SPEED, clamp(uncurlSpeed, 15, 250))
                .putInt(KEY_ANIM_RATE, clamp(animRate, 25, 250))
                .putBoolean(KEY_CLEAN_FUNNEL, cleanFunnel)
                .putBoolean(KEY_HOT_PARALLEL_FIX, hotParallelFix)
                .putBoolean(KEY_ICON_SYNC, iconSync)
                .commit();
        try {
            ContentResolver cr = ctx.getContentResolver();
            if (cr != null) {
                cr.notifyChange(CONTENT_URI, null);
            }
        } catch (Throwable ignored) {}
    }

    private static volatile boolean sConfigSynced = false;

    public static boolean isConfigSynced() {
        return sConfigSynced;
    }

    public static boolean pullFromProvider(Context ctx) {
        if (ctx == null) return false;
        try {
            ContentResolver cr = ctx.getContentResolver();
            if (cr != null) {
                Bundle res = cr.call(CONTENT_URI, "get", null, null);
                if (res != null && res.getInt(KEY_ANIM_RATE, -1) > 0) {
                    applyBundle(res);
                    sConfigSynced = true;
                    return true;
                }
            }
        } catch (Throwable ignored) {}
        return false;
    }

    public static void initInHookedApp(final Context appCtx, final Handler mainHandler) {
        if (appCtx == null) return;
        if (!sConfigSynced) {
            pullFromProvider(appCtx);
        }
        if (sObserverRegistered) return;
        synchronized (FoldConfig.class) {
            if (sObserverRegistered) return;
            sObserverRegistered = true;
        }
        if (!sConfigSynced && mainHandler != null) {
            final long[] delays = {500L, 1500L, 3500L};
            for (final long d : delays) {
                mainHandler.postDelayed(new Runnable() {
                    @Override public void run() {
                        if (!sConfigSynced) {
                            pullFromProvider(appCtx);
                        }
                    }
                }, d);
            }
        }
        try {
            ContentResolver cr = appCtx.getContentResolver();
            if (cr != null) {
                cr.registerContentObserver(CONTENT_URI, true, new ContentObserver(mainHandler) {
                    @Override
                    public void onChange(boolean selfChange) {
                        pullFromProvider(appCtx);
                    }

                    @Override
                    public void onChange(boolean selfChange, Uri uri) {
                        pullFromProvider(appCtx);
                    }
                });
            }
        } catch (Throwable ignored) {}
    }
}
