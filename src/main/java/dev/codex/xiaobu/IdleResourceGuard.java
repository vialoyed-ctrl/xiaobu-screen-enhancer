package dev.codex.xiaobu;

import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Set;
import java.util.WeakHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;

/** Stops lingering COEEngine render loops when CollectInfoActivity moves to the background. */
final class IdleResourceGuard {
    private static final AtomicBoolean installed = new AtomicBoolean();
    private static final Set<Object> trackedEngines =
            Collections.newSetFromMap(new WeakHashMap<Object, Boolean>());

    private IdleResourceGuard() { }

    static void install(ClassLoader loader) {
        if (!installed.compareAndSet(false, true)) return;
        try (HookTransaction hooks = new HookTransaction()) {
            Class<?> coeEngine = Class.forName("com.oplus.vfxsdk.naive.COEEngine", false, loader);
            Method start = coeEngine.getDeclaredMethod("start");
            final Method stop = coeEngine.getDeclaredMethod("stop");
            final Method isPlaying = coeEngine.getDeclaredMethod("isPlaying");
            Method onDestroy = coeEngine.getDeclaredMethod("onDestroy");
            if (start.getReturnType() != void.class
                    || stop.getReturnType() != void.class
                    || isPlaying.getReturnType() != boolean.class
                    || onDestroy.getReturnType() != void.class) {
                throw new NoSuchMethodException("Unknown COEEngine lifecycle contract");
            }
            Class<?> activityType = Class.forName("com.coloros.directui.ui.CollectInfoActivity", false, loader);
            Method onStop = XposedHelpers.findMethodBestMatch(activityType, "onStop");

            hooks.add(XposedBridge.hookMethod(start, new XC_MethodHook() {
                @Override protected void afterHookedMethod(MethodHookParam hook) {
                    if (hook.hasThrowable() || hook.thisObject == null) return;
                    synchronized (trackedEngines) {
                        trackedEngines.add(hook.thisObject);
                    }
                }
            }));
            hooks.add(XposedBridge.hookMethod(onDestroy, new XC_MethodHook() {
                @Override protected void afterHookedMethod(MethodHookParam hook) {
                    if (hook.thisObject == null) return;
                    synchronized (trackedEngines) {
                        trackedEngines.remove(hook.thisObject);
                    }
                }
            }));
            hooks.add(XposedBridge.hookMethod(onStop, new XC_MethodHook() {
                @Override protected void afterHookedMethod(MethodHookParam hook) {
                    ArrayList<Object> snapshot;
                    synchronized (trackedEngines) {
                        if (trackedEngines.isEmpty()) return;
                        snapshot = new ArrayList<Object>(trackedEngines);
                    }
                    int stoppedCount = 0;
                    for (int i = 0; i < snapshot.size(); i++) {
                        Object engine = snapshot.get(i);
                        try {
                            if (Boolean.TRUE.equals(isPlaying.invoke(engine))) {
                                stop.invoke(engine);
                                stoppedCount++;
                            }
                        } catch (Throwable ignored) { }
                    }
                    if (stoppedCount > 0 && RecognitionTimingHook.isEnabled()) {
                        XposedBridge.log("XiaobuLauncherHook: stopped idle COEEngine count=" + stoppedCount);
                    }
                }
            }));
            hooks.commit();
            XposedBridge.log("XiaobuLauncherHook: idle COEEngine guard installed");
        } catch (Throwable error) {
            XposedBridge.log("XiaobuLauncherHook: idle COEEngine guard unavailable: " + error);
        }
    }
}
