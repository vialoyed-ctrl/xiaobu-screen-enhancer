package dev.codex.xiaobu.gesture;

import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.ServiceConnection;
import android.os.Binder;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.IBinder;
import android.os.UserHandle;
import java.lang.reflect.Constructor;
import java.lang.reflect.Method;

/**
 * Keeps com.coloros.colordirectservice in non-cached IMPB/PERCEPTIBLE state via
 * RemoteDirectService without waking its UI or holding foreground/visible priority.
 */
final class XiaobuKeepAlive {
    private static final String PACKAGE = "com.coloros.colordirectservice";
    private static final String SERVICE = "com.coloros.colordirectservice.RemoteDirectService";
    private static final String ACTION = "com.coloros.colordirectservice.RemoteDirectService";
    private static final int BIND_FLAGS = Context.BIND_AUTO_CREATE | Context.BIND_NOT_FOREGROUND;

    private final Context systemContext;
    private final KeepAlivePolicy policy = new KeepAlivePolicy();
    private final HandlerThread workThread = new HandlerThread("XiaobuKeepAlive");
    private volatile Handler workHandler;

    // Reflection helpers resolved lazily once.
    private volatile boolean reflectionResolved;
    private volatile Constructor<?> userHandleCtor;
    private volatile Method userHandleOf;
    private volatile Method bindServiceAsUserMethod;

    // Owned exclusively by workThread.
    private ServiceConnection activeConnection;
    private Context boundContext;
    private Context lastUserContext;
    private String lastError;
    private boolean unavailableLogged;

    private final Runnable retryRunnable = new Runnable() {
        @Override public void run() {
            if (!policy.shouldExecuteRetry()) return;
            int userId = policy.desiredUserId();
            if (userId < 0 || lastUserContext == null) return;
            bindLocked(userId, lastUserContext);
        }
    };

    XiaobuKeepAlive(Context systemContext) {
        this.systemContext = systemContext;
    }

    void start() {
        workThread.setDaemon(true);
        workThread.start();
        workHandler = new Handler(workThread.getLooper());
    }

    void setDesired(final boolean enabled, final int userId, final Context userContext) {
        Handler target = workHandler;
        if (target == null) return;
        target.post(new Runnable() {
            @Override public void run() {
                if (userContext != null) {
                    lastUserContext = userContext;
                }
                KeepAlivePolicy.Action action = policy.updateDesired(enabled, userId);
                if (action == KeepAlivePolicy.Action.UNBIND) {
                    unbindLocked();
                } else if (action == KeepAlivePolicy.Action.REBIND_NOW) {
                    unbindLocked();
                    bindLocked(userId, lastUserContext);
                } else if (action == KeepAlivePolicy.Action.BIND_NOW) {
                    bindLocked(userId, lastUserContext);
                }
            }
        });
    }

    void onUserSwitched() {
        Handler target = workHandler;
        if (target == null) return;
        target.post(new Runnable() {
            @Override public void run() {
                lastUserContext = null;
                if (policy.onUserSwitched() == KeepAlivePolicy.Action.UNBIND) {
                    unbindLocked();
                }
            }
        });
    }

    void resetFailures(final Context userContext) {
        Handler target = workHandler;
        if (target == null) return;
        target.post(new Runnable() {
            @Override public void run() {
                if (userContext != null) {
                    lastUserContext = userContext;
                }
                if (policy.resetFailuresAndCheck() == KeepAlivePolicy.Action.BIND_NOW) {
                    int userId = policy.desiredUserId();
                    if (userId >= 0 && lastUserContext != null) {
                        bindLocked(userId, lastUserContext);
                    }
                }
            }
        });
    }

    private void bindLocked(int userId, Context userContext) {
        if (userContext == null) return;
        Handler target = workHandler;
        if (target != null) target.removeCallbacks(retryRunnable);
        Intent intent = new Intent(ACTION).setClassName(PACKAGE, SERVICE);
        long identity = Binder.clearCallingIdentity();
        ServiceConnection created = null;
        try {
            if (userContext.getPackageManager().resolveService(intent, 0) == null) {
                if (!unavailableLogged) {
                    unavailableLogged = true;
                    GestureSystemHook.log("keep-alive target RemoteDirectService unavailable");
                }
                scheduleRetryIfNeeded(policy.onBindAttemptFailed());
                return;
            }
            unavailableLogged = false;
            final int bindUserId = userId;
            created = new ServiceConnection() {
                @Override public void onServiceConnected(ComponentName name, IBinder service) {
                    final ServiceConnection self = this;
                    Handler h = workHandler;
                    if (h == null) return;
                    h.post(new Runnable() {
                        @Override public void run() {
                            if (activeConnection != self) return;
                            policy.onServiceConnected();
                            lastError = null;
                            GestureSystemHook.log("keep-alive bound user=" + bindUserId);
                        }
                    });
                }

                @Override public void onServiceDisconnected(ComponentName name) {
                    final ServiceConnection self = this;
                    Handler h = workHandler;
                    if (h == null) return;
                    h.post(new Runnable() {
                        @Override public void run() {
                            if (activeConnection != self) return;
                            GestureSystemHook.log("keep-alive target disconnected; waiting for AMS restart");
                        }
                    });
                }

                @Override public void onBindingDied(ComponentName name) {
                    handleBrokenConnection(this);
                }

                @Override public void onNullBinding(ComponentName name) {
                    handleBrokenConnection(this);
                }
            };
            boolean ok = invokeBind(userContext, intent, created, userId);
            if (ok) {
                activeConnection = created;
                boundContext = userContext;
                policy.onBindStarted(userId);
            } else {
                unbindQuietly(userContext, created);
                reportError("bindService returned false");
                scheduleRetryIfNeeded(policy.onBindAttemptFailed());
            }
        } catch (Throwable error) {
            if (created != null) unbindQuietly(userContext, created);
            reportError(error.getClass().getSimpleName() + ": " + error.getMessage());
            scheduleRetryIfNeeded(policy.onBindAttemptFailed());
        } finally {
            Binder.restoreCallingIdentity(identity);
        }
    }

    private void handleBrokenConnection(final ServiceConnection self) {
        Handler h = workHandler;
        if (h == null) return;
        h.post(new Runnable() {
            @Override public void run() {
                if (activeConnection != self) return;
                Context ctx = boundContext;
                activeConnection = null;
                boundContext = null;
                unbindQuietly(ctx, self);
                scheduleRetryIfNeeded(policy.onBindingBroken());
            }
        });
    }

    private void unbindLocked() {
        Handler target = workHandler;
        if (target != null) target.removeCallbacks(retryRunnable);
        ServiceConnection oldConn = activeConnection;
        Context oldCtx = boundContext;
        activeConnection = null;
        boundContext = null;
        if (oldConn != null) {
            unbindQuietly(oldCtx, oldConn);
            GestureSystemHook.log("keep-alive released");
        }
        policy.onUnbound();
    }

    private void scheduleRetryIfNeeded(long delayMs) {
        Handler target = workHandler;
        if (delayMs > 0 && target != null) {
            target.removeCallbacks(retryRunnable);
            target.postDelayed(retryRunnable, delayMs);
        }
    }

    private boolean invokeBind(Context userContext, Intent intent, ServiceConnection conn, int userId)
            throws Exception {
        resolveReflection();
        Method bindAsUser = bindServiceAsUserMethod;
        if (bindAsUser != null) {
            UserHandle handle = createUserHandle(userId);
            if (handle != null) {
                Object result = bindAsUser.invoke(systemContext, intent, conn, BIND_FLAGS, handle);
                return Boolean.TRUE.equals(result);
            }
        }
        return userContext.bindService(intent, conn, BIND_FLAGS);
    }

    private UserHandle createUserHandle(int userId) throws Exception {
        Method of = userHandleOf;
        if (of != null) {
            return (UserHandle) of.invoke(null, userId);
        }
        Constructor<?> ctor = userHandleCtor;
        if (ctor != null) {
            return (UserHandle) ctor.newInstance(userId);
        }
        return null;
    }

    private void resolveReflection() {
        if (reflectionResolved) return;
        synchronized (this) {
            if (reflectionResolved) return;
            try {
                bindServiceAsUserMethod = Context.class.getMethod("bindServiceAsUser",
                        Intent.class, ServiceConnection.class, int.class, UserHandle.class);
            } catch (Throwable ignored) { }
            try {
                userHandleOf = UserHandle.class.getMethod("of", int.class);
            } catch (Throwable ignored) {
                try {
                    Constructor<?> ctor = UserHandle.class.getDeclaredConstructor(int.class);
                    ctor.setAccessible(true);
                    userHandleCtor = ctor;
                } catch (Throwable ignoredToo) { }
            }
            reflectionResolved = true;
        }
    }

    private static void unbindQuietly(Context context, ServiceConnection conn) {
        if (context == null || conn == null) return;
        long identity = Binder.clearCallingIdentity();
        try {
            context.unbindService(conn);
        } catch (Throwable ignored) {
        } finally {
            Binder.restoreCallingIdentity(identity);
        }
    }

    private void reportError(String message) {
        if (!message.equals(lastError)) {
            lastError = message;
            GestureSystemHook.log("keep-alive bind failed: " + message);
        }
    }
}
