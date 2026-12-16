package dev.codex.xiaobu;

import android.app.AndroidAppHelper;
import android.content.Context;
import android.content.SharedPreferences;
import android.os.Looper;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import org.json.JSONArray;

/** Avoids repeating a network preflight that recently returned no live-image rule. */
final class RecognitionRuleCacheHook {
    private static final long TTL_MS = 60000L;
    private static final int CAPACITY = 64;
    private static volatile Persistence activePersistence;

    static void install(ClassLoader loader) {
        install(loader, HostLayout.isModern(loader));
    }

    static void install(ClassLoader loader, final boolean modern) {
        try (HookTransaction hooks = new HookTransaction()) {
            Class<?> source = Class.forName(modern
                    ? "com.coloros.colordirectservice.repository.scenerule.c"
                    : "com.coloros.colordirectservice.repository.scenerule.QueryRuleExtDataSource",
                    false, loader);
            Class<?> continuation = Class.forName("kotlin.coroutines.Continuation", false, loader);
            final Class<?> response = Class.forName("com.coloros.commons.repository.net.ResponseBean", false, loader);
            Class<?> unit = Class.forName("kotlin.Unit", false, loader);
            final Method ensure = source.getDeclaredMethod(modern ? "a" : "d", String.class, String.class,
                    modern ? Class.forName("kotlin.coroutines.jvm.internal.ContinuationImpl", false, loader) : continuation);
            final Method local = source.getDeclaredMethod(modern ? "b" : "e", String.class, String.class);
            final Method onResponse;
            final Field packageField;
            final Field activityField;
            final Method body;
            final Method successful;
            if (modern) {
                // 17.7.8/17.7.10 inlined response handling into the Retrofit callback.
                Class<?> callback = Class.forName("r00", false, loader);
                Class<?> httpResponse = Class.forName("retrofit2.Response", false, loader);
                onResponse = callback.getDeclaredMethod("onResponse",
                        Class.forName("retrofit2.Call", false, loader), httpResponse);
                packageField = callback.getDeclaredField("a");
                activityField = callback.getDeclaredField("b");
                body = httpResponse.getDeclaredMethod("body");
                successful = httpResponse.getDeclaredMethod("isSuccessful");
                if (packageField.getType() != Object.class || activityField.getType() != Object.class
                        || body.getReturnType() != Object.class || successful.getReturnType() != boolean.class
                        || !Modifier.isStatic(local.getModifiers())) {
                    throw new NoSuchMethodException("Unknown 17.7.8 rule callback contract");
                }
                packageField.setAccessible(true);
                activityField.setAccessible(true);
            } else {
                onResponse = source.getDeclaredMethod("g", String.class, String.class, response);
                packageField = null;
                activityField = null;
                body = null;
                successful = null;
            }
            final Method getCode = response.getDeclaredMethod("getCode");
            Field semaphore = source.getDeclaredField("b");
            Field latch = source.getDeclaredField("c");
            Field singleton = unit.getDeclaredField("INSTANCE");
            if (ensure.getReturnType() != Object.class || Modifier.isStatic(ensure.getModifiers())
                    || !List.class.isAssignableFrom(local.getReturnType())
                    || onResponse.getReturnType() != void.class || Modifier.isStatic(onResponse.getModifiers())
                    || getCode.getReturnType() != int.class
                    || semaphore.getType() != Semaphore.class || !Modifier.isStatic(semaphore.getModifiers())
                    || latch.getType() != CountDownLatch.class || !Modifier.isStatic(latch.getModifiers())
                    || singleton.getType() != unit || !Modifier.isStatic(singleton.getModifiers())
                    || !continuation.isInterface()) {
                throw new NoSuchMethodException("Unknown live-image rule preflight implementation");
            }
            getCode.setAccessible(true);
            singleton.setAccessible(true);
            final Object completed = singleton.get(null);
            if (completed == null) throw new IllegalStateException("Missing Kotlin Unit singleton");
            final RuleMissCache misses = new RuleMissCache(TTL_MS, CAPACITY);
            final Persistence persistence = new Persistence(misses);
            final boolean diagnostic = RecognitionTimingHook.isEnabled();
            hooks.add(XposedBridge.hookMethod(onResponse, new XC_MethodHook() {
                @Override protected void afterHookedMethod(MethodHookParam hook) {
                    if (hook.hasThrowable()) return;
                    try {
                        Object result;
                        String packageName;
                        String activityName;
                        if (modern) {
                            // r00 is shared by R8: only its rule branch captures two Strings.
                            Object packageValue = packageField.get(hook.thisObject);
                            Object activityValue = activityField.get(hook.thisObject);
                            if (!(packageValue instanceof String) || !(activityValue instanceof String)
                                    || hook.args[1] == null
                                    || !Boolean.TRUE.equals(successful.invoke(hook.args[1]))) return;
                            packageName = (String) packageValue;
                            activityName = (String) activityValue;
                            result = body.invoke(hook.args[1]);
                        } else {
                            packageName = (String) hook.args[0];
                            activityName = (String) hook.args[1];
                            result = hook.args[2];
                        }
                        if (!response.isInstance(result)) return;
                        int code = (Integer) getCode.invoke(result);
                        if (code != 200 && code != RuleMissCache.NO_MATCH) return;
                        long nowMs = System.currentTimeMillis();
                        boolean knownMiss = misses.contains(packageName, activityName, nowMs);
                        misses.response(packageName, activityName, code, nowMs);
                        persistence.changed();
                        if (diagnostic && code == RuleMissCache.NO_MATCH && !knownMiss) {
                            XposedBridge.log("XiaobuPerf: live-image rule server confirmed no match; cached 60s");
                        }
                    } catch (Throwable ignored) {
                        // Unreadable responses must keep the native network path.
                    }
                }
            }));
            hooks.add(XposedBridge.hookMethod(ensure, new XC_MethodHook() {
                @Override protected void beforeHookedMethod(MethodHookParam hook) {
                    // Resumed suspend calls carry null arguments and must finish their
                    // native latch/semaphore cleanup. Only initial calls can hit this cache.
                    if (!(hook.args[0] instanceof String) || !(hook.args[1] instanceof String)) return;
                    persistence.awaitInitialLoad();
                    if (misses.contains((String) hook.args[0], (String) hook.args[1],
                            System.currentTimeMillis())) {
                        // d() only ensures remote rules. Its caller still reads all local
                        // rules and performs native live-photo/animation URL extraction.
                        hook.setResult(completed);
                        if (diagnostic) XposedBridge.log("XiaobuPerf: recent missing live-image rule cache hit");
                    }
                }
            }));
            hooks.commit();
            activePersistence = persistence;
            persistence.initialize(AndroidAppHelper.currentApplication());
            XposedBridge.log("XiaobuLauncherHook: recent missing live-image rules cached for 60s (max 64)");
        } catch (Throwable unavailable) {
            XposedBridge.log("XiaobuLauncherHook: native live-image rule preflight retained: " + unavailable);
        }
    }

    static void onApplicationAttached(Context context) {
        Persistence persistence = activePersistence;
        if (persistence != null) persistence.initialize(context);
    }

    /** All preference reads, serialization and package-manager calls run off the UI thread. */
    private static final class Persistence {
        private final RuleMissCache misses;
        private final ExecutorService worker = Executors.newSingleThreadExecutor(runnable -> {
            Thread thread = new Thread(runnable, "XiaobuRuleCache");
            thread.setDaemon(true);
            return thread;
        });
        private final CountDownLatch loaded = new CountDownLatch(1);
        private final AtomicBoolean saveQueued = new AtomicBoolean();
        private boolean started;
        private volatile SharedPreferences preferences;
        private long hostVersion;

        Persistence(RuleMissCache misses) { this.misses = misses; }

        void awaitInitialLoad() {
            if (loaded.getCount() == 0 || Looper.myLooper() == Looper.getMainLooper()) return;
            try {
                loaded.await(25L, TimeUnit.MILLISECONDS);
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            }
        }

        synchronized void initialize(final Context context) {
            if (started || context == null) return;
            started = true;
            final long initialRevision = misses.revision();
            worker.execute(() -> {
                try {
                    if (!"com.coloros.colordirectservice".equals(context.getPackageName())) return;
                    SharedPreferences saved = context.getSharedPreferences("xiaobu_rule_misses_v1", Context.MODE_PRIVATE);
                    hostVersion = context.getPackageManager().getPackageInfo(context.getPackageName(), 0)
                            .getLongVersionCode();
                    int rawCount = 0;
                    if (saved.getInt("schema", 0) == 1 && saved.getLong("host_version", -1L) == hostVersion) {
                        String encoded = saved.getString("entries", "[]");
                        if (encoded != null && encoded.length() <= 32768) {
                            JSONArray rows = new JSONArray(encoded);
                            if (rows.length() <= CAPACITY) {
                                rawCount = rows.length();
                                ArrayList<RuleMissCache.Entry> entries = new ArrayList<RuleMissCache.Entry>(rawCount);
                                for (int i = 0; i < rawCount; i++) {
                                    JSONArray row = rows.getJSONArray(i);
                                    if (row.length() != 3) throw new IllegalArgumentException("Unknown cache record");
                                    entries.add(new RuleMissCache.Entry(row.getString(0), row.getString(1), row.getLong(2)));
                                }
                                misses.restore(entries, initialRevision, System.currentTimeMillis());
                            }
                        }
                    }
                    preferences = saved;
                    long nowMs = System.currentTimeMillis();
                    if (misses.revision() != initialRevision || rawCount > misses.size(nowMs)) {
                        save();
                    }
                } catch (Throwable ignored) {
                    // Locked storage, corrupt data or an unavailable Context retain memory-only behavior.
                } finally {
                    loaded.countDown();
                }
            });
        }

        void changed() {
            if (saveQueued.compareAndSet(false, true)) {
                worker.execute(() -> {
                    saveQueued.set(false);
                    save();
                });
            }
        }

        private void save() {
            SharedPreferences target = preferences;
            if (target == null) return;
            try {
                JSONArray rows = new JSONArray();
                for (RuleMissCache.Entry entry : misses.snapshot(System.currentTimeMillis())) {
                    rows.put(new JSONArray().put(entry.packageName).put(entry.activityName).put(entry.recordedMs));
                }
                target.edit().putLong("host_version", hostVersion).putInt("schema", 1)
                        .putString("entries", rows.toString()).apply();
            } catch (Throwable ignored) { }
        }
    }
}
