package dev.codex.xiaobu;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.drawable.Drawable;
import android.view.View;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;

/** Adds native-sized image search and word actions to the selection toolbar. */
final class SelectionToolsHook {
    static void install(ClassLoader loader) {
        install(loader, HostLayout.isModern(loader), null);
    }

    static void install(ClassLoader loader, boolean modern, ScreenshotButtons.NativeUi sharedUi) {
        try (HookTransaction hooks = new HookTransaction()) {
            String base = "com.oplus.supertext.core.view.focusmenu.";
            Class<?> menu = Class.forName(base + "FocusMenuView", false, loader);
            Class<?> popup = Class.forName(base + "PopupListItem", false, loader);
            Class<?> item = Class.forName(base + "BasicFunctionsItem", false, loader);
            Class<?> type = Class.forName(base + "FocusMenuType", false, loader);
            Class<?> click = Class.forName(base + (modern ? "a" : "FocusMenuView$initBasicFunctions$1$1"), false, loader);
            final boolean indexedClick = modern;
            Method clickMethod = modern ? click.getDeclaredMethod("a", int.class)
                    : click.getDeclaredMethod("onItemClick", View.class, int.class);
            final Constructor<?> itemConstructor = item.getConstructor(Drawable.class, String.class, type);
            final Constructor<?> popupConstructor = popup.getConstructor(List.class, List.class, List.class);
            final Method items = popup.getMethod("getBasicFunctionsItemList");
            final Method scenes = popup.getMethod("getSceneIntelligenceItemList");
            final Method ai = popup.getMethod("getAiMenuListItemList");
            final Method kind = item.getMethod("getFocusMenuType");
            final Method icon = item.getMethod("getIconResId");
            final Object none = type.getField("NONE").get(null);
            final Field owner = click.getDeclaredField("a");
            final Field clickItems = click.getDeclaredField("b");
            owner.setAccessible(true); clickItems.setAccessible(true);
            if (owner.getType() != menu || !List.class.isAssignableFrom(clickItems.getType()))
                throw new NoSuchFieldException("Unknown selection callback owner/items");
            Method identification = null;
            for (Method method : menu.getMethods()) {
                if (method.getName().startsWith("getIdentificationData$") && method.getParameterTypes().length == 0) {
                    identification = method;
                    break;
                }
            }
            if (identification == null) throw new NoSuchMethodException("Selection data getter");
            final Method dataGetter = identification;
            Class<?> data = identification.getReturnType();
            final Method bitmapGetter = data.getMethod("getBitmap");
            final ScreenshotButtons.NativeUi nativeUi = sharedUi != null
                    ? sharedUi : new ScreenshotButtons.NativeUi(loader, modern);
            // Resolve teardown before injecting any item so a partial installation
            // never exposes a synthetic action without a usable click handler.
            menu.getDeclaredMethod("setIdentificationData", data);
            menu.getDeclaredMethod("onDetachedFromWindow");
            final AtomicBoolean ready = new AtomicBoolean();
            hooks.add(XposedHelpers.findAndHookMethod(menu, "setPopListItem", popup, new XC_MethodHook() {
                @Override protected void beforeHookedMethod(MethodHookParam hook) {
                    try {
                        if (!ready.get() || hook.args[0] == null) return;
                        List<?> original = (List<?>) items.invoke(hook.args[0]);
                        if (original == null || original.isEmpty()) return;
                        List<Object> result = new ArrayList<>();
                        boolean image = false;
                        for (Object entry : original) {
                            if (icon.invoke(entry) instanceof ToolIcon) continue;
                            String name = String.valueOf(kind.invoke(entry));
                            if ("SAVE".equals(name) || "ANNOTATION".equals(name)) image = true;
                            result.add(entry);
                        }
                        Context context = ((View) hook.thisObject).getContext();
                        if (image) result.add(Math.min(2, result.size()), itemConstructor.newInstance(new ToolIcon(context), "搜图", none));
                        hook.args[0] = popupConstructor.newInstance(ai.invoke(hook.args[0]), result, scenes.invoke(hook.args[0]));
                    } catch (Throwable error) { ScreenshotButtons.log("selection toolbar retained", error); }
                }
            }));
            hooks.add(XposedBridge.hookMethod(clickMethod, new XC_MethodHook() {
                @Override protected void beforeHookedMethod(MethodHookParam hook) {
                    try {
                        List<?> list = (List<?>) clickItems.get(hook.thisObject);
                        int index = (Integer) hook.args[indexedClick ? 0 : 1];
                        if (list == null || index < 0 || index >= list.size()) return;
                        Object entry = list.get(index);
                        Object drawable = icon.invoke(entry);
                        if (!(drawable instanceof ToolIcon)) return;
                        // Consume our synthetic item even if the selection expired.
                        hook.setResult(null);
                        View target = (View) owner.get(hook.thisObject);
                        if (target == null) return;
                        Object selected = dataGetter.invoke(target);
                        if (selected == null) return;
                        Bitmap bitmap = (Bitmap) bitmapGetter.invoke(selected);
                        if (bitmap == null || bitmap.isRecycled()) return;
                        ScreenshotButtons.Binding binding = ScreenshotButtons.selectedImage(target, bitmap);
                        if (binding == null) return;
                        ScreenshotActions.showMenu(target, indexedClick ? target : (View) hook.args[0], binding, nativeUi);
                    } catch (Throwable error) { ScreenshotButtons.log("selection action retained", error); }
                }
            }));
            Class<?> identificationType = dataGetter.getReturnType();
            hooks.add(XposedHelpers.findAndHookMethod(menu, "setIdentificationData", identificationType, new XC_MethodHook() {
                @Override protected void beforeHookedMethod(MethodHookParam hook) {
                    ScreenshotButtons.releaseSelection((View) hook.thisObject, nativeUi);
                }
            }));
            hooks.add(XposedHelpers.findAndHookMethod(menu, "onDetachedFromWindow", new XC_MethodHook() {
                @Override protected void beforeHookedMethod(MethodHookParam hook) {
                    ScreenshotButtons.releaseSelection((View) hook.thisObject, nativeUi);
                }
            }));
            hooks.commit();
            ready.set(true);
            XposedBridge.log("XiaobuLauncherHook: selected-image search installed");
        } catch (Throwable error) { ScreenshotButtons.log("selection tools unavailable; native toolbar retained", error); }
    }

    private static final class ToolIcon extends RecognitionActionIcon {
        ToolIcon(Context context) { super(context, SEARCH); }
    }
}
