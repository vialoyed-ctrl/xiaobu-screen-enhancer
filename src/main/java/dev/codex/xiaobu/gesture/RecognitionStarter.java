package dev.codex.xiaobu.gesture;

import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.os.UserHandle;
import java.lang.reflect.Method;

/** User-initiated recognition gets a short-lived allowance, never a permanent whitelist. */
final class RecognitionStarter {
    private static final String PACKAGE = "com.coloros.colordirectservice";
    private static final long ALLOWANCE_MS = 3000L;
    private static volatile boolean unavailableLogged;
    private static volatile boolean allowResolved;
    private static volatile Class<?> allowManagerType;
    private static volatile Method allowMethod;
    private static volatile boolean allowUsesReason;
    private static volatile int allowReason;
    private static volatile Method getUserMethod;
    private static volatile Method startServiceAsUserMethod;

    private static void resolveAllowance() {
        if (allowResolved) return;
        synchronized (RecognitionStarter.class) {
            if (allowResolved) return;
            try {
                getUserMethod = Context.class.getMethod("getUser");
                startServiceAsUserMethod = Context.class.getMethod("startServiceAsUser",
                        Intent.class, UserHandle.class);
            } catch (Throwable ignored) { }
            try {
                Class<?> type = Class.forName("android.os.PowerExemptionManager");
                allowMethod = type.getMethod("addToTemporaryAllowList", String.class, int.class, String.class, long.class);
                allowReason = type.getField("REASON_OTHER").getInt(null);
                allowUsesReason = true;
                allowManagerType = type;
            } catch (ClassNotFoundException olderSystem) {
                try {
                    Class<?> type = Class.forName("android.os.PowerWhitelistManager");
                    allowMethod = type.getMethod("whitelistAppTemporarily", String.class, long.class);
                    allowUsesReason = false;
                    allowManagerType = type;
                } catch (Throwable error) {
                    report(error);
                }
            } catch (Throwable error) {
                report(error);
            }
            allowResolved = true;
        }
    }

    static ComponentName start(Context context, Intent entrance) {
        resolveAllowance();
        Class<?> type = allowManagerType;
        Method allow = allowMethod;
        if (type != null && allow != null) {
            try {
                Object manager = context.getSystemService(type);
                if (manager == null) manager = type.getConstructor(Context.class).newInstance(context);
                if (allowUsesReason) {
                    allow.invoke(manager, PACKAGE, allowReason, "Xiaobu user gesture", ALLOWANCE_MS);
                } else {
                    allow.invoke(manager, PACKAGE, ALLOWANCE_MS);
                }
            } catch (Throwable error) {
                report(error);
            }
        }
        Method getUser = getUserMethod;
        Method startAsUser = startServiceAsUserMethod;
        if (getUser != null && startAsUser != null) {
            try {
                Object user = getUser.invoke(context);
                if (user instanceof UserHandle) {
                    return (ComponentName) startAsUser.invoke(context, entrance, user);
                }
            } catch (Throwable ignored) { }
        }
        return context.startService(entrance);
    }

    private static void report(Throwable error) {
        if (!unavailableLogged) {
            unavailableLogged = true;
            GestureSystemHook.log("temporary recognition allowance unavailable: " + error);
        }
    }
}
