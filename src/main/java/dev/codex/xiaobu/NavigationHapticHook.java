package dev.codex.xiaobu;

import android.content.Context;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;

/** Suppresses native Xiaobu recognition vibration so bottom-bar tap vibrates only once. */
final class NavigationHapticHook {
    private static final XC_MethodHook MUTE_VOID = new XC_MethodHook() {
        @Override protected void beforeHookedMethod(MethodHookParam hook) {
            hook.setResult(null);
        }
    };

    static void install(ClassLoader loader) {
        try {
            Class<?> helper = Class.forName("fj4", false, loader);
            Method trigger = helper.getDeclaredMethod("t", Context.class, int.class, int.class, int.class);
            if (trigger.getReturnType() != boolean.class || !Modifier.isStatic(trigger.getModifiers())) {
                throw new NoSuchMethodException("Unknown native vibration contract");
            }
            XposedBridge.hookMethod(trigger, new XC_MethodHook() {
                @Override protected void beforeHookedMethod(MethodHookParam hook) {
                    hook.setResult(Boolean.TRUE);
                    if (RecognitionTimingHook.isEnabled()) {
                        XposedBridge.log("XiaobuLauncherHook: native recognition vibration suppressed");
                    }
                }
            });
            XposedBridge.log("XiaobuLauncherHook: native recognition vibration disabled");
        } catch (Throwable unavailable) {
            XposedBridge.log("XiaobuLauncherHook: native vibration helper unavailable: " + unavailable);
        }
        muteMotor(loader, "com.oplus.os.LinearmotorVibrator");
        muteMotor(loader, "com.heytap.addon.os.LinearmotorVibrator");
        muteMotor(loader, "android.os.SystemVibrator");
    }

    private static void muteMotor(ClassLoader loader, String className) {
        try {
            Class<?> motor = Class.forName(className, false, loader);
            int count = 0;
            for (Method method : motor.getDeclaredMethods()) {
                if ("vibrate".equals(method.getName()) && method.getReturnType() == void.class) {
                    int modifiers = method.getModifiers();
                    if (!Modifier.isAbstract(modifiers) && !method.isBridge() && !method.isSynthetic()) {
                        XposedBridge.hookMethod(method, MUTE_VOID);
                        count++;
                    }
                }
            }
            XposedBridge.log("XiaobuLauncherHook: host vibration muted " + className + " methods=" + count);
        } catch (Throwable unavailable) {
            XposedBridge.log("XiaobuLauncherHook: host motor unavailable " + className + ": " + unavailable);
        }
    }
}
