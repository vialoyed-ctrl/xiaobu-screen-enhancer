package dev.codex.xiaobu;

import android.os.SystemClock;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.Set;
import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;

/** Optional device diagnostics. Never reads or logs recognition content or arguments. */
final class RecognitionTimingHook {
    private static final String PREFIX = "XiaobuPerf: ";
    private static final String START = "xiaobu.perf.start";
    private static volatile Boolean cachedEnabled;

    static boolean isEnabled() {
        Boolean value = cachedEnabled;
        if (value != null) return value;
        boolean result = false;
        try {
            Class<?> properties = Class.forName("android.os.SystemProperties");
            Method get = properties.getDeclaredMethod("getBoolean", String.class, boolean.class);
            result = Boolean.TRUE.equals(get.invoke(null, "debug.xiaobu.perf", false));
        } catch (Throwable ignored) { }
        cachedEnabled = result;
        return result;
    }

    static void install(ClassLoader loader) {
        // Read once per process, so normal recognition has no property/logging overhead.
        // Enable with: adb shell setprop debug.xiaobu.perf 1, then restart the host app.
        if (!isEnabled()) return;
        hookScanPlayback(loader);
        if (hasClass(loader, "com.oplus.aiunit.ocr.client.schedule.a")
                && !hasClass(loader, "com.oplus.aiunit.ocr.client.schedule.CloudResultObserver")) {
            // Verified 17.7.8 entry, renderer setup, cloud wait, rule preflight and result entry.
            hook(loader, "com.coloros.colordirectservice.identify.entrance.c", "d", "g");
            hook(loader, "com.oplus.infocollection.floating.a", "a", "d");
            hook(loader, "bk0", "d", "e", "f");
            hook(loader, "com.oplus.aiunit.ocr.client.schedule.a", "b");
            hook(loader, "com.coloros.colordirectservice.repository.scenerule.c", "a", "d");
            hook(loader, "com.coloros.directui.ui.CollectionInfoFragment", "h");
            XposedBridge.log(PREFIX + "17.7.8 enabled; intervals cover synchronous calls only");
            return;
        }
        hook(loader, "com.coloros.colordirectservice.identify.entrance.DirectEntranceHandler", "o", "n");
        hook(loader, "com.coloros.directui.identifymusic.card.MusicCardTool", "j", "k");
        hook(loader, "com.coloros.colordirectservice.identify.FavoriteExtractManager", "d");
        hook(loader, "com.coloros.colordirectservice.util.UITrack$d", "c");
        hook(loader, "com.oplus.infocollection.floating.DirectCollectStarter", "c", "k", "l");
        hook(loader, "com.oplus.infocollection.floating.CollectAnimator", "t", "z", "w");
        hook(loader, "com.oplus.infocollection.collection.common.b", "c");
        hook(loader, "com.oplus.infocollection.collection.extract.PageInfoOcrSDK", "d", "e");
        hook(loader, "com.oplus.aiunit.ocr.client.OcrScheduleClient", "z", "s", "w");
        hook(loader, "com.oplus.aiunit.ocr.client.schedule.CloudResultObserver", "c");
        hook(loader, "com.oplus.aiunit.ocr.client.schedule.WrapOcrScheduleCallback", "onLocal", "onOcr", "onSchedule");
        hook(loader, "com.coloros.directui.ui.CollectionInfoFragment", "D");
        XposedBridge.log(PREFIX + "enabled; intervals cover synchronous calls only");
    }

    private static void hookScanPlayback(ClassLoader loader) {
        try {
            Class<?> engine = Class.forName("com.oplus.vfxsdk.naive.COEEngine", false, loader);
            final Method animator = engine.getMethod("getAnimator", String.class);
            final Field speed = animator.getReturnType().getDeclaredField("mAnimSpeed");
            if (speed.getType() != float.class) return;
            speed.setAccessible(true);
            Method play = engine.getMethod("playAnim", String.class);
            XposedBridge.hookMethod(play, new XC_MethodHook() {
                @Override protected void afterHookedMethod(MethodHookParam hook) {
                    if (hook.hasThrowable()) return;
                    String name = (String) hook.args[0];
                    if (!"Start".equals(name) && !"SelectStart".equals(name) && !"Loop".equals(name)) return;
                    try {
                        Object anim = animator.invoke(hook.thisObject, name);
                        if (anim != null) {
                            XposedBridge.log(PREFIX + "scan playback " + name + " speed=" + speed.getFloat(anim));
                        }
                    } catch (Throwable ignored) { }
                }
            });
        } catch (Throwable unavailable) {
            XposedBridge.log(PREFIX + "scan playback diagnostic unavailable");
        }
    }

    private static boolean hasClass(ClassLoader loader, String name) {
        try { Class.forName(name, false, loader); return true; }
        catch (Throwable unavailable) { return false; }
    }

    private static void hook(ClassLoader loader, String className, String... methods) {
        final Class<?> type;
        try {
            type = Class.forName(className, false, loader);
        } catch (Throwable unavailable) {
            XposedBridge.log(PREFIX + "unavailable " + className);
            return;
        }
        for (String name : methods) {
            final String label = className + "." + name;
            try {
                Set<XC_MethodHook.Unhook> hooks = XposedBridge.hookAllMethods(type, name, new XC_MethodHook() {
                    @Override protected void beforeHookedMethod(MethodHookParam hook) {
                        long start = SystemClock.elapsedRealtimeNanos();
                        hook.setObjectExtra(START, start);
                        log("begin", label, start, 0L, false);
                    }

                    @Override protected void afterHookedMethod(MethodHookParam hook) {
                        Object value = hook.getObjectExtra(START);
                        if (!(value instanceof Long)) return;
                        long end = SystemClock.elapsedRealtimeNanos();
                        log("end", label, end, end - (Long) value, hook.hasThrowable());
                    }
                });
                if (hooks.isEmpty()) XposedBridge.log(PREFIX + "unavailable " + label);
            } catch (Throwable unavailable) {
                // Each optional timing point fails independently of the native pipeline.
                XposedBridge.log(PREFIX + "unavailable " + label);
            }
        }
    }

    private static void log(String phase, String label, long timeNanos, long durationNanos, boolean failed) {
        Thread thread = Thread.currentThread();
        XposedBridge.log(PREFIX + phase + " " + label
                + " atMs=" + timeNanos / 1000000L
                + " durationUs=" + durationNanos / 1000L
                + " thread=" + thread.getName() + "/" + thread.getId()
                + (failed ? " failed" : ""));
    }
}
