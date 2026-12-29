package me.rk.foldmotion;

import android.os.Looper;

import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;

/**
 * Eliminates verified ColorOS / OplusLauncher UI-thread telemetry, failing procfs
 * exception storms, and debug stack-walking overhead in com.android.launcher
 * without altering blur or removing any user-facing feature.
 */
final class OplusLauncherPerfHooks {
    private static final String TAG = "FoldMotion.Perf";

    private OplusLauncherPerfHooks() {}

    static void install(ClassLoader cl) {
        int hooked = 0;
        Thread resolvedMain = null;
        try {
            Looper ml = Looper.getMainLooper();
            if (ml != null) {
                Object th = ml.getClass().getMethod("getThread").invoke(ml);
                if (th instanceof Thread) resolvedMain = (Thread) th;
            }
        } catch (Throwable ignored) {}
        if (resolvedMain == null) resolvedMain = Thread.currentThread();
        final Thread mainThread = resolvedMain;

        final XC_MethodHook voidSkip = new XC_MethodHook() {
            @Override
            protected void beforeHookedMethod(MethodHookParam param) {
                param.setResult(null);
            }
        };
        final XC_MethodHook falseSkip = new XC_MethodHook() {
            @Override
            protected void beforeHookedMethod(MethodHookParam param) {
                param.setResult(Boolean.FALSE);
            }
        };
        final XC_MethodHook trueSkip = new XC_MethodHook() {
            @Override
            protected void beforeHookedMethod(MethodHookParam param) {
                param.setResult(Boolean.TRUE);
            }
        };

        // 1) ColorOS UIFirst: fails Linux_access on /proc/... in Launcher sandbox and throws ErrnoException + WalkStack
        try {
            Class<?> uiFirstCls = cl.loadClass("com.oplus.uifirst.OplusUIFirstManager");
            hooked += XposedBridge.hookAllMethods(uiFirstCls, "setBinderThreadUxFlag", voidSkip).isEmpty() ? 0 : 1;
        } catch (Throwable ignored) {}

        // 2) ColorOS Choreographer: skips statsd socket writev + synchronous Binder asyncReportFrames IPC on UI thread
        try {
            Class<?> choreoExtCls = cl.loadClass("android.view.ChoreographerExtImpl");
            hooked += XposedBridge.hookAllMethods(choreoExtCls, "recordSkippedFrames", voidSkip).isEmpty() ? 0 : 1;
            hooked += XposedBridge.hookAllMethods(choreoExtCls, "traceFrameInfo", voidSkip).isEmpty() ? 0 : 1;
        } catch (Throwable ignored) {}

        // 3) OplusLauncher BaseDragLayer.logForFolderInject: debug log spam inside OplusDragLayer.onLayout
        try {
            Class<?> dragLayerCls = cl.loadClass("com.android.launcher3.views.BaseDragLayer");
            hooked += XposedBridge.hookAllMethods(dragLayerCls, "logForFolderInject", voidSkip).isEmpty() ? 0 : 1;
        } catch (Throwable ignored) {}

        // 4) OplusBaseAppLaunchAnimationRunner.sendStartDurationEvent: reflection logP + SystemProperties::Find on Frame 0
        try {
            Class<?> launchRunnerCls = cl.loadClass("com.android.launcher3.OplusBaseAppLaunchAnimationRunner");
            hooked += XposedBridge.hookAllMethods(launchRunnerCls, "sendStartDurationEvent", voidSkip).isEmpty() ? 0 : 1;
        } catch (Throwable ignored) {}

        // 5) android.os.Debug.getCallers: OplusLauncher animation callbacks walk full thread stack for debug logs on UI thread
        try {
            Class<?> debugCls = Class.forName("android.os.Debug");
            XposedBridge.hookAllMethods(debugCls, "getCallers", new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    if (Thread.currentThread() == mainThread) {
                        param.setResult("");
                    }
                }
            });
            hooked++;
        } catch (Throwable ignored) {}

        // 6) DebugLogPUtils: uncached Class.forName("android.util.Log").getMethod("p").invoke on every open/close/folder/swipe
        try {
            Class<?> logPCls = cl.loadClass("com.android.common.debug.DebugLogPUtils");
            hooked += XposedBridge.hookAllMethods(logPCls, "debugLogP", voidSkip).isEmpty() ? 0 : 1;
            hooked += XposedBridge.hookAllMethods(logPCls, "logP", voidSkip).isEmpty() ? 0 : 1;
        } catch (Throwable ignored) {}

        // 7) TransitionJankTracker: per-frame nanoTime/Trace syscalls + background StatsLog.write on every spring anim
        try {
            Class<?> tjtCls = cl.loadClass("com.android.common.util.TransitionJankTracker");
            hooked += XposedBridge.hookAllMethods(tjtCls, "isTransitionJankEnable", falseSkip).isEmpty() ? 0 : 1;
            hooked += XposedBridge.hookAllMethods(tjtCls, "handleDoFrame", voidSkip).isEmpty() ? 0 : 1;
            hooked += XposedBridge.hookAllMethods(tjtCls, "taskAnimationBegin", voidSkip).isEmpty() ? 0 : 1;
            hooked += XposedBridge.hookAllMethods(tjtCls, "taskAnimationEnd", voidSkip).isEmpty() ? 0 : 1;
        } catch (Throwable ignored) {}

        // 8) AppLaunchRespondTracker: attaches extra AnimatorListener + spawns StatsLog.write task on every app tap
        try {
            Class<?> alrtCls = cl.loadClass("com.android.common.util.AppLaunchRespondTracker");
            hooked += XposedBridge.hookAllMethods(alrtCls, "addAppLaunchRespondTracker", voidSkip).isEmpty() ? 0 : 1;
            hooked += XposedBridge.hookAllMethods(alrtCls, "updateClickUpTime", voidSkip).isEmpty() ? 0 : 1;
        } catch (Throwable ignored) {}

        // 9) OplusFileLog: eliminates persistent /data/persist_log disk I/O, DateTimeFormatter allocs & OCDHandler wakeups
        try {
            Class<?> fileLogCls = cl.loadClass("com.oplus.basecommon.log.OplusFileLog");
            hooked += XposedBridge.hookAllMethods(fileLogCls, "postWrite", voidSkip).isEmpty() ? 0 : 1;
            hooked += XposedBridge.hookAllMethods(fileLogCls, "dForever", voidSkip).isEmpty() ? 0 : 1;
            hooked += XposedBridge.hookAllMethods(fileLogCls, "dRealtime", voidSkip).isEmpty() ? 0 : 1;
            hooked += XposedBridge.hookAllMethods(fileLogCls, "print", voidSkip).isEmpty() ? 0 : 1;
            hooked += XposedBridge.hookAllMethods(fileLogCls, "iDbTracker", voidSkip).isEmpty() ? 0 : 1;
            hooked += XposedBridge.hookAllMethods(fileLogCls, "dumpSharedPreference", voidSkip).isEmpty() ? 0 : 1;
            hooked += XposedBridge.hookAllMethods(fileLogCls, "saveBitmap", voidSkip).isEmpty() ? 0 : 1;
            hooked += XposedBridge.hookAllMethods(fileLogCls, "copyFile", voidSkip).isEmpty() ? 0 : 1;
        } catch (Throwable ignored) {}

        // 10) OplusTrack: skips OPPO/Oplus DCS & Atom analytics regex/firewall/Binder IPC overhead on every gesture & launch
        try {
            Class<?> trackCls = cl.loadClass("com.oplus.statistics.OplusTrack");
            hooked += XposedBridge.hookAllMethods(trackCls, "onCommon", trueSkip).isEmpty() ? 0 : 1;
            hooked += XposedBridge.hookAllMethods(trackCls, "onCommonBatch", trueSkip).isEmpty() ? 0 : 1;
            hooked += XposedBridge.hookAllMethods(trackCls, "onSpecialAppStart", trueSkip).isEmpty() ? 0 : 1;
            hooked += XposedBridge.hookAllMethods(trackCls, "onEventStart", voidSkip).isEmpty() ? 0 : 1;
            hooked += XposedBridge.hookAllMethods(trackCls, "onEventEnd", voidSkip).isEmpty() ? 0 : 1;
            hooked += XposedBridge.hookAllMethods(trackCls, "onKVEventStart", voidSkip).isEmpty() ? 0 : 1;
            hooked += XposedBridge.hookAllMethods(trackCls, "onKVEventEnd", voidSkip).isEmpty() ? 0 : 1;
            hooked += XposedBridge.hookAllMethods(trackCls, "onDynamicEvent", voidSkip).isEmpty() ? 0 : 1;
            hooked += XposedBridge.hookAllMethods(trackCls, "onStaticEvent", voidSkip).isEmpty() ? 0 : 1;
            hooked += XposedBridge.hookAllMethods(trackCls, "onStaticDataUpdate", voidSkip).isEmpty() ? 0 : 1;
            hooked += XposedBridge.hookAllMethods(trackCls, "onPause", voidSkip).isEmpty() ? 0 : 1;
            hooked += XposedBridge.hookAllMethods(trackCls, "onResume", voidSkip).isEmpty() ? 0 : 1;
            hooked += XposedBridge.hookAllMethods(trackCls, "onSettingKeyUpdate", voidSkip).isEmpty() ? 0 : 1;
        } catch (Throwable ignored) {}

        // 11) LauncherLayoutStatisticsManager: 600-line synchronous click-count stats on UI thread before startActivity
        try {
            Class<?> layoutStatsCls = cl.loadClass("com.android.statistics.LauncherLayoutStatisticsManager");
            hooked += XposedBridge.hookAllMethods(layoutStatsCls, "increaseClickInfo", voidSkip).isEmpty() ? 0 : 1;
            hooked += XposedBridge.hookAllMethods(layoutStatsCls, "increaseClickAppInFolderInfo", voidSkip).isEmpty() ? 0 : 1;
        } catch (Throwable ignored) {}

        // 12) FolderStatisticsManager: synchronous folder click analytics on UI thread before startActivity
        try {
            Class<?> folderStatsCls = cl.loadClass("com.android.statistics.FolderStatisticsManager");
            hooked += XposedBridge.hookAllMethods(folderStatsCls, "statLocalAppClickInRecommendFolder", voidSkip).isEmpty() ? 0 : 1;
        } catch (Throwable ignored) {}

        // 13) OplusTracker: UI-thread click/no-response monitor Handler postings & string formatting on every tap
        try {
            Class<?> trackerCls = cl.loadClass("com.oplus.quickstep.utils.noresoponsemonitor.OplusTracker");
            hooked += XposedBridge.hookAllMethods(trackerCls, "trackBegin", voidSkip).isEmpty() ? 0 : 1;
            hooked += XposedBridge.hookAllMethods(trackerCls, "trackEnd", voidSkip).isEmpty() ? 0 : 1;
            hooked += XposedBridge.hookAllMethods(trackerCls, "asyncTrackBegin", voidSkip).isEmpty() ? 0 : 1;
            hooked += XposedBridge.hookAllMethods(trackerCls, "asyncTrackEnd", voidSkip).isEmpty() ? 0 : 1;
        } catch (Throwable ignored) {}

        XposedBridge.log(TAG + ": OplusLauncher dirty-overhead hooks active (" + hooked + ")");
    }
}
