package dev.codex.xiaobu;

import android.animation.Animator;
import android.animation.ValueAnimator;
import android.app.Activity;
import android.view.MotionEvent;
import android.view.View;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.List;
import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;

/** Keeps native startup scan playback and removes waits after recognition completes. */
final class StartupAnimationHook {
    private static final ThreadLocal<Boolean> enteringFragment = new ThreadLocal<Boolean>();
    private static volatile int enteringFragmentDepth;
    private static volatile boolean entering;
    private static final Method OVERRIDE_ACTIVITY_TRANSITION = resolveOverrideActivityTransition();

    private static Method resolveOverrideActivityTransition() {
        try {
            return Activity.class.getMethod("overrideActivityTransition", int.class, int.class, int.class);
        } catch (ReflectiveOperationException unavailable) {
            return null;
        }
    }

    private static boolean fastEntry() {
        return entering;
    }

    static void install(ClassLoader loader) {
        boolean modern = HostLayout.isModern(loader);
        installEarly(loader, modern, null);
        installUiHooks(loader, modern);
    }

    /** Phase 1: scan playback speed, completion delay removal, and activity-create barrier. */
    static void installEarly(ClassLoader loader, boolean modern, final Runnable beforeActivityCreate) {
        if (modern) {
            ModernScanSpeed.install(loader, true);
            install178CompletionDelay(loader);
            XposedBridge.log("XiaobuLauncherHook: 17.7.8 native renderer/result preparation retained");
        } else {
            installDoubleScanSpeed(loader);
            try (HookTransaction hooks = new HookTransaction()) {
                Class<?> animator = Class.forName("com.oplus.infocollection.floating.CollectAnimator", false, loader);
                Class<?> function = Class.forName("kotlin.jvm.functions.Function0", false, loader);
                final Method complete = animator.getDeclaredMethod("v", function);
                final Method wait = animator.getDeclaredMethod("w", function);
                final Method delay = animator.getDeclaredMethod("n", long.class, function);
                if (complete.getReturnType() != void.class || wait.getReturnType() != void.class
                        || delay.getReturnType() != void.class) {
                    throw new NoSuchMethodException("Unknown scan completion contract");
                }
                complete.setAccessible(true);
                hooks.add(XposedBridge.hookMethod(wait, new XC_MethodHook() {
                    @Override protected void beforeHookedMethod(MethodHookParam hook) throws Throwable {
                        complete.invoke(hook.thisObject, hook.args[0]);
                        hook.setResult(null);
                        XposedBridge.log("XiaobuLauncherHook: recognition ready, minimum scan wait bypassed");
                    }
                }));
                hooks.add(XposedBridge.hookMethod(delay, new XC_MethodHook() {
                    @Override protected void beforeHookedMethod(MethodHookParam hook) {
                        hook.args[0] = 0L;
                    }
                }));
                hooks.commit();
                XposedBridge.log("XiaobuLauncherHook: native startup scan restored; completion wait bypassed");
            } catch (Throwable error) {
                XposedBridge.log("XiaobuLauncherHook: native scan completion retained: " + error);
            }
        }
        try {
            if (modern) {
                XposedHelpers.findAndHookMethod("com.oplus.infocollection.floating.a", loader, "d",
                        "com.coloros.directui.ui.CollectInfoActivity",
                        "com.oplus.infocollection.data.CollectionStartInfo",
                        new XC_MethodHook() {
                            @Override protected void beforeHookedMethod(MethodHookParam hook) {
                                entering = true;
                            }
                        });
            } else {
                XposedHelpers.findAndHookMethod("com.oplus.infocollection.floating.DirectCollectStarter",
                        loader, "k", Activity.class,
                        "com.oplus.infocollection.data.CollectionStartInfo",
                        new XC_MethodHook() {
                            @Override protected void beforeHookedMethod(MethodHookParam hook) {
                                entering = true;
                            }
                        });
            }
        } catch (Throwable error) {
            XposedBridge.log("XiaobuLauncherHook: entry starter hook unavailable: " + error);
        }
        try {
            Class<?> activityType = Class.forName("com.coloros.directui.ui.CollectInfoActivity", false, loader);
            Method entry = modern ? activityType.getDeclaredMethod("onCreate", android.os.Bundle.class)
                    : activityType.getDeclaredMethod("initView");
            XposedBridge.hookMethod(entry, new XC_MethodHook() {
                @Override protected void beforeHookedMethod(MethodHookParam hook) {
                    entering = true;
                    if (beforeActivityCreate != null) {
                        beforeActivityCreate.run();
                    }
                }

                @Override protected void afterHookedMethod(MethodHookParam hook) {
                    Activity activity = (Activity) hook.thisObject;
                    if (activity.getWindow() != null) {
                        activity.getWindow().setWindowAnimations(0);
                    }
                    activity.overridePendingTransition(0, 0);
                    if (OVERRIDE_ACTIVITY_TRANSITION != null) {
                        try {
                            OVERRIDE_ACTIVITY_TRANSITION.invoke(activity, 0, 0, 0);
                        } catch (ReflectiveOperationException ignored) { }
                    }
                }
            });
            XposedBridge.log("XiaobuLauncherHook: recognition activity fast entry installed");
        } catch (Throwable error) {
            XposedBridge.log("XiaobuLauncherHook: recognition activity entry hook unavailable: " + error);
        }
    }

    /** Phase 2: result UI/fragment/spring fast-entry hooks, deferred off cold-start critical path. */
    static void installUiHooks(ClassLoader loader, boolean modern) {
        if (!modern) {
            installToolbarScopes(loader);
            try {
                String enter = "com.oplus.infocollection.view.anim.g";
                Class<?> type = Class.forName(enter, false, loader);
                final Field animations = type.getDeclaredField("b");
                animations.setAccessible(true);
                XposedHelpers.findAndHookMethod(enter, loader, "f", boolean.class, boolean.class,
                        View[].class, instantPreparedAnimation(animations, 0, true));
                XposedHelpers.findAndHookMethod(enter, loader, "h", View.class, boolean.class,
                        instantPreparedAnimation(animations, 1, true));
                XposedHelpers.findAndHookMethod(enter, loader, "j",
                        "com.oplus.infocollection.view.viewer.CollectionImgViewer", boolean.class,
                        instantPreparedAnimation(animations, 1, false));
                XposedBridge.log("XiaobuLauncherHook: result entry animations shortened");
            } catch (Throwable error) {
                XposedBridge.log("XiaobuLauncherHook: result entry hooks unavailable: " + error);
            }
        }
        try (HookTransaction hooks = new HookTransaction()) {
            hooks.add(XposedHelpers.findAndHookMethod("com.coloros.directui.ui.CollectionInfoFragment", loader,
                    fragmentEntryMethod(loader, modern), new XC_MethodHook() {
                        @Override protected void beforeHookedMethod(MethodHookParam hook) {
                            Boolean previous = enteringFragment.get();
                            hook.setObjectExtra("xiaobu.previousEntry", previous);
                            if (!Boolean.TRUE.equals(previous)) {
                                enteringFragmentDepth++;
                            }
                            enteringFragment.set(Boolean.TRUE);
                        }
                        @Override protected void afterHookedMethod(MethodHookParam hook) {
                            Object previous = hook.getObjectExtra("xiaobu.previousEntry");
                            if (!Boolean.TRUE.equals(previous)) {
                                enteringFragmentDepth = Math.max(0, enteringFragmentDepth - 1);
                            }
                            if (previous == null) enteringFragment.remove();
                            else enteringFragment.set((Boolean) previous);
                        }
                    }));
            hooks.add(XposedHelpers.findAndHookMethod(ValueAnimator.class.getName(), loader, "start",
                    new XC_MethodHook() {
                        @Override protected void beforeHookedMethod(MethodHookParam hook) {
                            if (enteringFragmentDepth == 0) return;
                            if (Boolean.TRUE.equals(enteringFragment.get())) {
                                Animator animation = (Animator) hook.thisObject;
                                animation.setStartDelay(0);
                                animation.setDuration(0);
                            }
                        }
                    }));
            hooks.commit();
            XposedBridge.log("XiaobuLauncherHook: recognition fragment fast entry installed");
        } catch (Throwable error) {
            XposedBridge.log("XiaobuLauncherHook: recognition fragment entry hook unavailable: " + error);
        }
        try (HookTransaction hooks = new HookTransaction()) {
            Class<?> activity = Class.forName("com.coloros.directui.ui.CollectInfoActivity", false, loader);
            XC_MethodHook begin = new XC_MethodHook() {
                @Override protected void beforeHookedMethod(MethodHookParam hook) { entering = true; }
            };
            XC_MethodHook end = new XC_MethodHook() {
                @Override protected void beforeHookedMethod(MethodHookParam hook) { entering = false; }
            };
            hooks.add(XposedBridge.hookAllMethods(activity, "onNewIntent", begin));
            hooks.add(XposedBridge.hookAllMethods(activity, "onBackPressed", end));
            hooks.add(XposedBridge.hookAllMethods(activity, "onDestroy", end));
            hooks.add(XposedHelpers.findAndHookMethod(Activity.class.getName(), loader, "dispatchTouchEvent",
                    MotionEvent.class, new XC_MethodHook() {
                        @Override protected void beforeHookedMethod(MethodHookParam hook) {
                            if (!entering) return;
                            if ("com.coloros.directui.ui.CollectInfoActivity".equals(hook.thisObject.getClass().getName())
                                    && ((MotionEvent) hook.args[0]).getActionMasked() == MotionEvent.ACTION_DOWN) {
                                entering = false;
                            }
                        }
                    }));
            hooks.commit();
            XposedBridge.log("XiaobuLauncherHook: recognition entry lifecycle installed");
        } catch (Throwable error) {
            XposedBridge.log("XiaobuLauncherHook: entry lifecycle hooks unavailable: " + error);
        }
        if (!modern) {
            try {
                XposedHelpers.findAndHookMethod("com.coloros.directui.ui.anim.c", loader, "r", int.class,
                        new XC_MethodHook() {
                            @Override protected void beforeHookedMethod(MethodHookParam hook) {
                                if (fastEntry()) hook.setResult(0L);
                            }
                        });
                XposedBridge.log("XiaobuLauncherHook: complete entry phase hooks installed");
            } catch (Throwable error) {
                XposedBridge.log("XiaobuLauncherHook: entry phase hooks unavailable: " + error);
            }
        }
        try {
            final Class<?> spring = Class.forName("com.coui.appcompat.animation.dynamicanimation.COUISpringAnimation", false, loader);
            final Method canSkip = spring.getMethod("canSkipToEnd");
            final Method skip = spring.getMethod("skipToEnd");
            XposedBridge.hookAllMethods(spring.getMethod("start").getDeclaringClass(), "start", new XC_MethodHook() {
                @Override protected void afterHookedMethod(MethodHookParam hook) {
                    if (enteringFragmentDepth == 0) return;
                    if (!Boolean.TRUE.equals(enteringFragment.get()) || !spring.isInstance(hook.thisObject)) return;
                    try {
                        if (Boolean.TRUE.equals(canSkip.invoke(hook.thisObject))) skip.invoke(hook.thisObject);
                    } catch (Throwable error) {
                        XposedBridge.log("XiaobuLauncherHook: native spring retained: " + error);
                    }
                }
            });
        } catch (Throwable error) {
            XposedBridge.log("XiaobuLauncherHook: spring entry hooks unavailable: " + error);
        }
    }

    private static String fragmentEntryMethod(ClassLoader loader, boolean modern) throws Exception {
        Class<?> fragment = Class.forName("com.coloros.directui.ui.CollectionInfoFragment", false, loader);
        if (!modern) {
            try {
                if (fragment.getDeclaredMethod("D").getReturnType() == void.class) return "D";
            } catch (NoSuchMethodException ignored) { }
        }
        // APK 17.7.8/17.7.10 h(): native playEnterAnim, including its final-value listeners.
        if (fragment.getDeclaredMethod("h").getReturnType() == void.class
                && fragment.getDeclaredField("i").getType() == boolean.class
                && fragment.getDeclaredField("j").getType() == boolean.class) return "h";
        throw new NoSuchMethodException("Unknown fragment entry contract");
    }

    /** 17.7.8/17.7.10 inlined completion into a shared Runnable; stop scan and retain every native callback. */
    private static void install178CompletionDelay(ClassLoader loader) {
        try (HookTransaction hooks = new HookTransaction()) {
            Class<?> task = Class.forName("pp0", false, loader);
            final Class<?> dialog = Class.forName("yw1", false, loader);
            final Class<?> callback = Class.forName("xw1", false, loader);
            Class<?> animator = Class.forName("bk0", false, loader);
            Class<?> window = Class.forName("com.oplus.infocollection.view.CollectAnimWindow", false, loader);
            Class<?> engine = Class.forName("com.oplus.vfxsdk.naive.COEEngine", false, loader);
            Class<?> scheduler = Class.forName("il5", false, loader);
            final Class<?> tailTask = Class.forName("ui0", false, loader);
            final Class<?> completeCallback = Class.forName("vt", false, loader);
            final Field owner = task.getDeclaredField("b");
            final Field action = task.getDeclaredField("c");
            final Field tailAction = tailTask.getDeclaredField("b");
            final Field dialogWindow = dialog.getDeclaredField("d");
            final Field windowAnimator = window.getDeclaredField("a");
            final Field animatorEngine = animator.getDeclaredField("a");
            Method run = task.getDeclaredMethod("run");
            Method delay = scheduler.getDeclaredMethod("c", long.class, Runnable.class);
            final Method stop = engine.getMethod("stopAllAnim");
            if (!Runnable.class.isAssignableFrom(task) || !Runnable.class.isAssignableFrom(tailTask)
                    || owner.getType() != Object.class || action.getType() != Object.class
                    || tailAction.getType() != Object.class
                    || dialogWindow.getType() != window
                    || windowAnimator.getType() != animator
                    || animatorEngine.getType() != engine
                    || animator.getDeclaredField("c").getType() != long.class
                    || callback.getDeclaredField("b").getType() != dialog
                    || run.getReturnType() != void.class || delay.getReturnType() != void.class
                    || stop.getReturnType() != void.class
                    || !Modifier.isStatic(delay.getModifiers())) {
                throw new NoSuchMethodException("Unknown 17.7.8 completion contract");
            }
            owner.setAccessible(true);
            action.setAccessible(true);
            tailAction.setAccessible(true);
            dialogWindow.setAccessible(true);
            windowAnimator.setAccessible(true);
            animatorEngine.setAccessible(true);
            final ThreadLocal<Object> completing = new ThreadLocal<Object>();
            final ThreadLocal<Boolean> stopped = new ThreadLocal<Boolean>();
            hooks.add(XposedBridge.hookMethod(run, new XC_MethodHook() {
                @Override protected void beforeHookedMethod(MethodHookParam hook) {
                    hook.setObjectExtra("xiaobu.previousCompletion", completing.get());
                    hook.setObjectExtra("xiaobu.previousStopped", stopped.get());
                    completing.remove();
                    stopped.remove();
                    try {
                        Object targetOwner = owner.get(hook.thisObject);
                        if (dialog.isInstance(targetOwner) && callback.isInstance(action.get(hook.thisObject))) {
                            Object animWindow = dialogWindow.get(targetOwner);
                            Object anim = animWindow == null ? null : windowAnimator.get(animWindow);
                            Object coe = anim == null ? null : animatorEngine.get(anim);
                            if (coe != null) completing.set(coe);
                        }
                    } catch (Throwable ignored) { }
                }
                @Override protected void afterHookedMethod(MethodHookParam hook) {
                    Object previous = hook.getObjectExtra("xiaobu.previousCompletion");
                    if (previous == null) completing.remove();
                    else completing.set(previous);
                    Object previousStopped = hook.getObjectExtra("xiaobu.previousStopped");
                    if (previousStopped == null) stopped.remove();
                    else stopped.set((Boolean) previousStopped);
                }
            }));
            hooks.add(XposedBridge.hookMethod(stop, new XC_MethodHook() {
                @Override protected void afterHookedMethod(MethodHookParam hook) {
                    if (!hook.hasThrowable() && completing.get() == hook.thisObject) {
                        stopped.set(Boolean.TRUE);
                    }
                }
            }));
            hooks.add(XposedBridge.hookMethod(delay, new XC_MethodHook() {
                @Override protected void beforeHookedMethod(MethodHookParam hook) throws Throwable {
                    Object engineInstance = completing.get();
                    if (engineInstance == null || !tailTask.isInstance(hook.args[1])) return;
                    if (!completeCallback.isInstance(tailAction.get(hook.args[1]))) return;
                    if (!Boolean.TRUE.equals(stopped.get())) {
                        stop.invoke(engineInstance);
                    }
                    hook.args[0] = 0L;
                }
            }));
            hooks.commit();
            XposedBridge.log("XiaobuLauncherHook: native scan stopped before immediate completion; callbacks retained");
        } catch (Throwable unavailable) {
            XposedBridge.log("XiaobuLauncherHook: native 17.7.8 completion retained: " + unavailable);
        }
    }

    private static void installDoubleScanSpeed(ClassLoader loader) {
        try (HookTransaction hooks = new HookTransaction()) {
            Class<?> collect = Class.forName("com.oplus.infocollection.floating.CollectAnimator", false, loader);
            Class<?> engine = Class.forName("com.oplus.vfxsdk.naive.COEEngine", false, loader);
            final Field ownedEngine = collect.getDeclaredField("b");
            final Method getAnimator = engine.getMethod("getAnimator", String.class);
            final Method setSpeed = getAnimator.getReturnType().getMethod("setSpeed", float.class);
            final Method play = engine.getMethod("playAnim", String.class);
            if (ownedEngine.getType() != engine || setSpeed.getReturnType() != void.class) {
                throw new NoSuchMethodException("Unknown scan playback contract");
            }
            ownedEngine.setAccessible(true);
            final ThreadLocal<Object> scanEngine = new ThreadLocal<Object>();
            XC_MethodHook scope = new XC_MethodHook() {
                @Override protected void beforeHookedMethod(MethodHookParam hook) throws Throwable {
                    hook.setObjectExtra("xiaobu.previousSpeedEngine", scanEngine.get());
                    scanEngine.set(ownedEngine.get(hook.thisObject));
                }
                @Override protected void afterHookedMethod(MethodHookParam hook) {
                    Object previous = hook.getObjectExtra("xiaobu.previousSpeedEngine");
                    if (previous == null) scanEngine.remove();
                    else scanEngine.set(previous);
                }
            };
            Class<?> function = Class.forName("kotlin.jvm.functions.Function0", false, loader);
            hooks.add(XposedHelpers.findAndHookMethod(collect, "u", function, scope));
            hooks.add(XposedHelpers.findAndHookMethod(collect, "x", function, scope));
            hooks.add(XposedHelpers.findAndHookMethod(collect, "y", scope));
            hooks.add(XposedBridge.hookMethod(play, new XC_MethodHook() {
                @Override protected void beforeHookedMethod(MethodHookParam hook) {
                    if (scanEngine.get() != hook.thisObject) return;
                    String name = (String) hook.args[0];
                    if (!"Start".equals(name) && !"SelectStart".equals(name) && !"Loop".equals(name)) return;
                    try {
                        Object animation = getAnimator.invoke(hook.thisObject, name);
                        // Native 17.5.14 uses 0.6 for SelectStart and 1.0 for Start/Loop.
                        // Set absolute speeds each play, so repeated scans do not compound.
                        if (animation != null) setSpeed.invoke(animation, "SelectStart".equals(name) ? 1.2f : 2.0f);
                    } catch (Throwable error) {
                        XposedBridge.log("XiaobuLauncherHook: native scan speed retained: " + error);
                    }
                }
            }));
            hooks.commit();
        } catch (Throwable error) {
            XposedBridge.log("XiaobuLauncherHook: scan speed hook unavailable: " + error);
        }
    }

    private static void installToolbarScopes(ClassLoader loader) {
        try (HookTransaction hooks = new HookTransaction()) {
            Class<?> function = Class.forName("kotlin.jvm.functions.Function0", false, loader);
            String cards = "com.coloros.directui.ui.anim.c";
            hooks.add(XposedHelpers.findAndHookMethod(cards, loader, "q",
                    "androidx.recyclerview.widget.LinearLayoutManager", function, toolbarScope(false)));
            hooks.add(XposedHelpers.findAndHookMethod(cards, loader, "m", View.class, int.class,
                    int.class, int.class, function, toolbarScope(true)));
            hooks.add(XposedHelpers.findAndHookMethod(cards, loader, "o", View.class, int.class,
                    function, toolbarScope(false)));
            hooks.commit();
            XposedBridge.log("XiaobuLauncherHook: scoped toolbar entry installed");
        } catch (Throwable error) {
            XposedBridge.log("XiaobuLauncherHook: native toolbar entry retained: " + error);
        }
    }

    private static XC_MethodHook toolbarScope(final boolean stagger) {
        return new XC_MethodHook() {
            @Override protected void beforeHookedMethod(MethodHookParam hook) {
                hook.setObjectExtra("xiaobu.previousEntry", enteringFragment.get());
                if (fastEntry()) {
                    if (!Boolean.TRUE.equals(hook.getObjectExtra("xiaobu.previousEntry"))) {
                        enteringFragmentDepth++;
                    }
                    enteringFragment.set(Boolean.TRUE);
                    if (stagger) hook.args[3] = 0;
                }
            }
            @Override protected void afterHookedMethod(MethodHookParam hook) {
                Object previous = hook.getObjectExtra("xiaobu.previousEntry");
                if (Boolean.TRUE.equals(enteringFragment.get()) && !Boolean.TRUE.equals(previous)) {
                    enteringFragmentDepth = Math.max(0, enteringFragmentDepth - 1);
                }
                if (previous == null) enteringFragment.remove();
                else enteringFragment.set((Boolean) previous);
            }
        };
    }

    private static XC_MethodHook instantPreparedAnimation(final Field animations,
            final int directionArgument, final boolean enteringValue) {
        return new XC_MethodHook() {
            @Override protected void afterHookedMethod(MethodHookParam hook) throws Throwable {
                if (!Boolean.valueOf(enteringValue).equals(hook.args[directionArgument])) return;
                // Let Animator deliver native final values and start/end listeners normally.
                for (Object value : (List<?>) animations.get(hook.thisObject)) {
                    Animator animation = (Animator) value;
                    animation.setStartDelay(0);
                    animation.setDuration(0);
                }
            }
        };
    }
}
