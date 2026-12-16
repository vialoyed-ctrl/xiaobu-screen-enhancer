package dev.codex.xiaobu;

import android.app.Application;
import android.content.Context;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.concurrent.atomic.AtomicBoolean;
import de.robv.android.xposed.IXposedHookLoadPackage;
import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XC_MethodReplacement;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;
import de.robv.android.xposed.callbacks.XC_LoadPackage;

public final class LauncherHook implements IXposedHookLoadPackage {
    private static final String TARGET = "com.coloros.colordirectservice";
    private static final String TRANSLATE = "com.coloros.translate";
    private static final AtomicBoolean translateInstalled = new AtomicBoolean();
    private static final AtomicBoolean directInstalled = new AtomicBoolean();
    private static final Object uiLock = new Object();
    private static volatile boolean uiHooksInstalled;

    @Override
    public void handleLoadPackage(XC_LoadPackage.LoadPackageParam params) {
        if ("com.coolapk.market".equals(params.packageName)) {
            CoolapkImageHook.install();
            return;
        }
        if ("android".equals(params.packageName) || "system".equals(params.packageName)) {
            TranslationLayerHook.install(params.classLoader);
            dev.codex.xiaobu.gesture.GestureSystemHook.install(params.classLoader);
            return;
        }
        if (TRANSLATE.equals(params.packageName)) {
            if (translateInstalled.compareAndSet(false, true)) {
                installTranslationHooks(params.classLoader);
            }
            return;
        }
        if (!TARGET.equals(params.packageName)) return;
        if (!directInstalled.compareAndSet(false, true)) return;

        final ClassLoader loader = params.classLoader;
        final boolean modern = HostLayout.isModern(loader);

        // Single consolidated Application.attach hook for DirectNetwork, RuleCache, and deferred UI hooks.
        XposedHelpers.findAndHookMethod(Application.class, "attach", Context.class,
                new XC_MethodHook() {
                    @Override protected void afterHookedMethod(MethodHookParam hook) {
                        if (hook.hasThrowable() || !(hook.args[0] instanceof Context)) return;
                        Context context = (Context) hook.args[0];
                        DirectNetwork.installAsync(context);
                        RecognitionRuleCacheHook.onApplicationAttached(context);
                        scheduleUiHooks(loader, modern);
                    }
                });

        // Phase 1: critical-path hooks required before screenshot capture / OCR / entrance checks.
        RecognitionTimingHook.install(loader);
        NavigationHapticHook.install(loader);
        StartupAnimationHook.installEarly(loader, modern, new Runnable() {
            @Override public void run() {
                ensureUiHooksInstalled(loader, modern);
            }
        });
        NetworkOcrHook.install(loader, modern);
        RecognitionRuleCacheHook.install(loader, modern);
        VisibleImageHook.install(loader, modern);
        if (!ModernEntryHooks.install(loader)) {
            installLegacyEntryHooks(loader);
        }
        ScreenshotButtons.installCaptureHook(loader, modern);
    }

    private static void scheduleUiHooks(final ClassLoader loader, final boolean modern) {
        if (uiHooksInstalled) return;
        Thread worker = new Thread(new Runnable() {
            @Override public void run() {
                ensureUiHooksInstalled(loader, modern);
                prewarmClasses(loader, modern);
            }
        }, "XiaobuDeferredHooks");
        worker.setDaemon(true);
        worker.start();
    }

    static void ensureUiHooksInstalled(ClassLoader loader, boolean modern) {
        if (uiHooksInstalled) return;
        synchronized (uiLock) {
            if (uiHooksInstalled) return;
            installTranslationCardHook(loader);
            ScreenshotButtons.NativeUi sharedUi = ScreenshotButtons.installUiHooks(loader, modern);
            SelectionToolsHook.install(loader, modern, sharedUi);
            SelectedTextHook.install();
            InPlaceWordSelection.install(loader, modern);
            StartupAnimationHook.installUiHooks(loader, modern);
            IdleResourceGuard.install(loader);
            uiHooksInstalled = true;
        }
    }

    private static void prewarmClasses(ClassLoader loader, boolean modern) {
        String[] common = {
                "com.coloros.colordirectservice.InvokeEntranceService",
                "com.oplus.infocollection.service.CollectService",
                "com.coloros.directui.ui.CollectInfoActivity",
                "com.coloros.directui.ui.CollectionInfoFragment",
                "com.oplus.aiunit.ocr.client.OcrScheduleClient"
        };
        for (String name : common) {
            try { Class.forName(name, false, loader); } catch (Throwable ignored) { }
        }
        String[] variant = modern ? new String[] {
                "com.coloros.colordirectservice.identify.entrance.c",
                "com.oplus.infocollection.floating.a",
                "bk0",
                "yw1"
        } : new String[] {
                "com.coloros.colordirectservice.identify.entrance.DirectEntranceHandler",
                "com.oplus.infocollection.floating.DirectCollectStarter",
                "com.oplus.infocollection.floating.CollectAnimator"
        };
        for (String name : variant) {
            try { Class.forName(name, false, loader); } catch (Throwable ignored) { }
        }
    }

    private static void installLegacyEntryHooks(ClassLoader loader) {
        try {
            XposedHelpers.findAndHookMethod(
                    "com.oplus.infocollection.common.a",
                    loader,
                    "a",
                    XC_MethodReplacement.returnConstant(false));
            XposedBridge.log("XiaobuLauncherHook: launcher gate bypass installed");
        } catch (Throwable error) {
            XposedBridge.log("XiaobuLauncherHook: hook failed: " + error);
        }
        try {
            XposedHelpers.findAndHookMethod(
                    "com.coloros.colordirectservice.identify.entrance.DirectEntranceHandler",
                    loader,
                    "j",
                    "android.content.Context",
                    "com.coloros.colordirectservice.identify.beans.DirectStartInfo",
                    boolean.class,
                    "kotlin.coroutines.Continuation",
                    new XC_MethodHook() {
                        @Override
                        protected void beforeHookedMethod(MethodHookParam hook) throws Throwable {
                            // A resumed Kotlin suspend call may pass null here. Only
                            // intercept the initial call that carries DirectStartInfo.
                            if (hook.args.length > 1 && hook.args[1] != null) {
                                hook.setResult(Boolean.TRUE);
                                XposedBridge.log("XiaobuLauncherHook: app blacklist bypassed");
                            }
                        }
                    });
            XposedBridge.log("XiaobuLauncherHook: app blacklist hook installed");
        } catch (Throwable error) {
            XposedBridge.log("XiaobuLauncherHook: blacklist hook failed: " + error);
        }
        try {
            XposedHelpers.findAndHookMethod(
                    "com.oplus.infocollection.utils.WindowManagerUtils",
                    loader,
                    "i",
                    "com.oplus.app.OplusWindowInfo",
                    new XC_MethodHook() {
                        @Override
                        protected void beforeHookedMethod(MethodHookParam hook) throws Throwable {
                            hook.setResult(null);
                        }
                    });
            XposedBridge.log("XiaobuLauncherHook: secure-window precheck hook installed");
        } catch (Throwable error) {
            XposedBridge.log("XiaobuLauncherHook: secure-window precheck hook failed: " + error);
        }
    }

    private static void installTranslationCardHook(ClassLoader loader) {
        try {
            Class<?> cardInfo = Class.forName("com.coloros.directui.business.beans.CardUIInfo", false, loader);
            final Method getCardType = cardInfo.getMethod("getCardType");
            XposedHelpers.findAndHookMethod(cardInfo, "isEnable", new XC_MethodHook() {
                @Override protected void beforeHookedMethod(MethodHookParam hook) {
                    try {
                        if ("TRANSLATE".equals(String.valueOf(getCardType.invoke(hook.thisObject)))) {
                            hook.setResult(Boolean.TRUE);
                        }
                    } catch (ReflectiveOperationException ignored) { }
                }
            });
            XposedBridge.log("XiaobuLauncherHook: translation action card enabled");
        } catch (Throwable error) {
            XposedBridge.log("XiaobuLauncherHook: translation card hook failed: " + error);
        }
    }

    private static void installTranslationHooks(ClassLoader loader) {
        String[][] checks = {
                {"com.coloros.translate.utils.j", "b"},
                {"com.coloros.translate.screen.utils.d0", "h"},
                {"com.coloros.translate.screen.ScreenTranslationService", "m"}
        };
        for (String[] check : checks) {
            try {
                XposedHelpers.findAndHookMethod(check[0], loader, check[1],
                        XC_MethodReplacement.returnConstant(false));
                XposedBridge.log("XiaobuLauncherHook: translation page gate bypass installed: " + check[0]);
            } catch (Throwable error) {
                XposedBridge.log("XiaobuLauncherHook: translation page hook failed: " + error);
            }
        }
        try {
            Class<?> event = Class.forName("com.coloros.translate.screen.utils.m", false, loader);
            final Field callbackField = event.getDeclaredField("b");
            callbackField.setAccessible(true);
            Class<?> function = Class.forName("kotlin.jvm.functions.Function1", false, loader);
            final Method invoke = function.getMethod("invoke", Object.class);
            XposedHelpers.findAndHookMethod("com.coloros.translate.screen.utils.m", loader,
                    "handleEvent", String.class, new XC_MethodHook() {
                        @Override protected void beforeHookedMethod(MethodHookParam hook) {
                            try {
                                Object callback = callbackField.get(hook.thisObject);
                                if (callback == null) return;
                                invoke.invoke(callback, Boolean.FALSE);
                                hook.setResult(null);
                            } catch (Throwable ignored) {
                                // Keep the native path when this version's callback differs.
                            }
                        }
                    });
            XposedBridge.log("XiaobuLauncherHook: translation secure-window precheck hook installed");
        } catch (Throwable error) {
            XposedBridge.log("XiaobuLauncherHook: translation secure-window hook failed: " + error);
        }
    }
}
