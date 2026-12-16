package dev.codex.xiaobu;

import android.app.Application;
import android.content.Context;
import android.graphics.Rect;
import android.net.Uri;
import android.os.Bundle;
import android.os.SystemClock;
import android.view.View;
import android.view.ViewStructure;
import java.lang.ref.WeakReference;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.concurrent.atomic.AtomicBoolean;
import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;

/** Supplies resource metadata on the actual visible image node, never on a whole feed. */
final class CoolapkImageHook {
    static final String ORIGINAL = "dev.codex.xiaobu.original";
    static final String VIDEO = "dev.codex.xiaobu.video";
    private static final String ENTRY = "xiaobu.coolapk.image";
    private static final long ENABLED_CACHE_TTL_MS = 3000L;
    private static final AtomicBoolean installHooked = new AtomicBoolean();
    private static boolean installed;
    private static volatile long cachedAtMs;
    private static volatile boolean cachedEnabled;

    static void install() {
        if (!installHooked.compareAndSet(false, true)) return;
        XposedHelpers.findAndHookMethod(Application.class, "attach", Context.class, new XC_MethodHook() {
            @Override protected void afterHookedMethod(MethodHookParam hook) {
                Context context = (Context) hook.args[0];
                if (!"com.coolapk.market".equals(context.getPackageName())) return;
                installImages(context.getClassLoader());
            }
        });
    }

    private static synchronized void installImages(ClassLoader loader) {
        if (installed) return;
        try (HookTransaction hooks = new HookTransaction()) {
            Class<?> part = Class.forName("com.coolapk.market.viewholder.v8.image.NinePicViewPart$ImageViewPart", false, loader);
            Class<?> model = Class.forName("com.coolapk.market.viewholder.v8.image.\u052a", false, loader);
            Field args = field(part, "\u0560");
            Field source = field(model, "\u037f");
            Field binding = field(part.getSuperclass(), "\u052c");
            Class<?> bindingType = Class.forName("zj7", false, loader);
            Field image = field(bindingType, "\u052e");
            Field live = field(part, "\u0588");
            Method video = Class.forName("com.coolapk.market.media3.LivePhotoControlViewModel", false, loader)
                    .getDeclaredMethod("\u0588", String.class);
            video.setAccessible(true);
            hooks.add(XposedBridge.hookMethod(part.getDeclaredMethod("run"), new XC_MethodHook() {
                @Override protected void beforeHookedMethod(MethodHookParam hook) {
                    try {
                        Object bound = binding.get(hook.thisObject);
                        if (bindingType.isInstance(bound))
                            XposedHelpers.removeAdditionalInstanceField((View) image.get(bound), ENTRY);
                    } catch (Throwable ignored) { }
                }
                @Override protected void afterHookedMethod(MethodHookParam hook) {
                    if (hook.hasThrowable()) return;
                    try {
                        Object bound = binding.get(hook.thisObject);
                        if (!bindingType.isInstance(bound)) return;
                        View target = (View) image.get(bound);
                        Object value = args.get(hook.thisObject);
                        String url = value == null ? null : (String) source.get(value);
                        XposedHelpers.setAdditionalInstanceField(target, ENTRY,
                                url == null ? null : new Entry(url, live.get(hook.thisObject), video));
                    } catch (Throwable error) { log("image binding unavailable", error); }
                }
            }));
            XC_MethodHook provide = new XC_MethodHook() {
                @Override protected void afterHookedMethod(MethodHookParam hook) {
                    if (hook.hasThrowable() || !(hook.thisObject instanceof View)) return;
                    View view = (View) hook.thisObject;
                    Object value = XposedHelpers.getAdditionalInstanceField(view, ENTRY);
                    if (!(value instanceof Entry) || !view.isShown() || view.getAlpha() <= 0f
                            || !view.getGlobalVisibleRect(new Rect()) || !enabled(view.getContext())) return;
                    Entry entry = (Entry) value;
                    if (!CoolapkOriginalPolicy.originalUrl(entry.url)) return;
                    try {
                        Bundle extras = ((ViewStructure) hook.args[0]).getExtras();
                        extras.putString(ORIGINAL, entry.url);
                        Object vm = entry.live.get();
                        if (vm != null && CoolapkOriginalPolicy.live(entry.url)) {
                            Object motion = entry.video.invoke(vm, entry.url);
                            if (motion instanceof String && CoolapkOriginalPolicy.remoteUrl((String) motion))
                                extras.putString(VIDEO, (String) motion);
                        }
                    } catch (Throwable error) { log("assist metadata unavailable", error); }
                }
            };
            hooks.add(XposedBridge.hookMethod(View.class.getDeclaredMethod("onProvideStructure", ViewStructure.class), provide));
            hooks.add(XposedBridge.hookMethod(View.class.getDeclaredMethod("onProvideAssistStructure", ViewStructure.class), provide));
            hooks.commit();
            installed = true;
            XposedBridge.log("XiaobuOriginals: Coolapk 16.6.6 image metadata installed");
        } catch (Throwable error) { log("Coolapk contract unsupported", error); }
    }

    static boolean enabled(Context context) {
        if (context == null) return false;
        long now = SystemClock.elapsedRealtime();
        long at = cachedAtMs;
        if (at != 0L && now - at < ENABLED_CACHE_TTL_MS) {
            return cachedEnabled;
        }
        boolean value = false;
        try {
            Bundle result = context.getContentResolver().call(Uri.parse("content://dev.codex.xiaobu.launcherhook.settings"),
                    "scanOriginals", null, null);
            value = result != null && result.getBoolean("scanOriginals", false);
        } catch (RuntimeException ignored) { }
        cachedEnabled = value;
        cachedAtMs = now;
        return value;
    }

    private static Field field(Class<?> type, String name) throws Exception {
        Field value = type.getDeclaredField(name); value.setAccessible(true); return value;
    }

    private static void log(String message, Throwable error) {
        XposedBridge.log("XiaobuOriginals: " + message + ": " + error.getClass().getSimpleName());
    }

    private static final class Entry {
        final String url;
        final WeakReference<Object> live;
        final Method video;
        Entry(String url, Object live, Method video) {
            this.url = url; this.live = new WeakReference<>(live); this.video = video;
        }
    }
}
