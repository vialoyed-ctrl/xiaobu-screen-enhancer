package dev.codex.xiaobu;

import android.app.Activity;
import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Rect;
import android.graphics.drawable.Drawable;
import android.view.View;
import java.lang.ref.WeakReference;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.WeakHashMap;
import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;

/** Installs screenshot UI only when the complete native contract is available. */
final class ScreenshotButtons {
    static final String SAVE_LABEL = "截图";
    static final String SEARCH_LABEL = "识图";
    static final ScreenshotSession<Bitmap> CAPTURES = new ScreenshotSession<Bitmap>(bitmap -> {
        try { if (!bitmap.isRecycled()) bitmap.recycle(); }
        catch (Throwable error) { log("picture release failed", error); }
    });
    private static final Map<Object, Binding> bindings = Collections.synchronizedMap(new WeakHashMap<Object, Binding>());
    private static final ThreadLocal<ArrayDeque<Long>> captures = new ThreadLocal<ArrayDeque<Long>>();
    private static boolean captureAttempted;
    private static boolean uiAttempted;
    private static volatile boolean ready;
    private static volatile NativeUi cachedUi;

    static synchronized void install(ClassLoader loader) {
        boolean modern = HostLayout.isModern(loader);
        installCaptureHook(loader, modern);
        installUiHooks(loader, modern);
    }

    /** Phase 1: intercept native screenshot capture before CollectInfoActivity starts. */
    static synchronized void installCaptureHook(ClassLoader loader, boolean modern) {
        if (captureAttempted) return;
        captureAttempted = true;
        try {
            Class<?> capture = Class.forName(modern ? "wb0" : "com.oplus.infocollection.collection.common.b", false, loader);
            Method captureMethod = modern
                    ? capture.getDeclaredMethod("a", Context.class, String.class, Rect.class, boolean.class, int.class)
                    : capture.getDeclaredMethod("c", Context.class, String.class, Rect.class, boolean.class);
            if (captureMethod.getReturnType() != Bitmap.class || !Modifier.isStatic(captureMethod.getModifiers())) {
                throw new NoSuchMethodException("Unknown capture contract");
            }
            XposedBridge.hookMethod(captureMethod, new XC_MethodHook() {
                @Override protected void beforeHookedMethod(MethodHookParam hook) {
                    if (!ready) return;
                    ArrayDeque<Long> stack = captures.get();
                    if (stack == null) { stack = new ArrayDeque<Long>(); captures.set(stack); }
                    // Invalidate the old picture before the native capture can fail or throw.
                    stack.push(CAPTURES.beginCapture());
                }
                @Override protected void afterHookedMethod(MethodHookParam hook) {
                    ArrayDeque<Long> stack = captures.get();
                    if (stack == null || stack.isEmpty()) return;
                    long id = stack.pop();
                    if (stack.isEmpty()) captures.remove();
                    Bitmap retained = null;
                    try {
                        Object result = hook.getResult();
                        if (CAPTURES.isGeneration(id) && result instanceof Bitmap) {
                            Bitmap source = (Bitmap) result;
                            if (!source.isRecycled()) retained = source.copy(Bitmap.Config.ARGB_8888, false);
                            if (retained == null) throw new IllegalStateException("Capture copy returned null");
                        }
                    } catch (Throwable error) { log("picture copy failed", error); }
                    finally { CAPTURES.publish(id, retained); }
                }
            });
        } catch (Throwable error) {
            log("screenshot capture hook unavailable; native cards retained", error);
        }
    }

    /** Phase 2: install DirectCardAlert/CollectInfoActivity hooks and return shared NativeUi. */
    static synchronized NativeUi installUiHooks(ClassLoader loader, boolean modern) {
        if (uiAttempted) return cachedUi;
        uiAttempted = true;
        try (HookTransaction hooks = new HookTransaction()) {
            final NativeUi ui = new NativeUi(loader, modern);
            // These callbacks are inert until every required hook below is installed.
            hooks.add(XposedHelpers.findAndHookMethod(ui.alert.getName(), loader, ui.clickName, int.class, View.class,
                    new XC_MethodHook() {
                        @Override protected void beforeHookedMethod(MethodHookParam hook) {
                            if (!ready) return;
                            try {
                                Binding binding = bindings.get(hook.thisObject);
                                if (binding == null) return;
                                List<?> list = (List<?>) ui.cards.get(hook.thisObject);
                                int index = (Integer) hook.args[0];
                                if (list == null || index < 0 || index >= list.size()) return;
                                Object card = list.get(index);
                                boolean search = card == binding.searchCard;
                                if (!search && card != binding.saveCard) {
                                    // A failed native refresh must not send an older injected card
                                    // through the original template action either.
                                    if (ui.icon.invoke(card) instanceof ActionIcon) hook.setResult(null);
                                    return;
                                }
                                // An injected card must never reach the template's native action.
                                hook.setResult(null);
                                if (binding.closed) return;
                                View alert = (View) hook.thisObject;
                                if (search) ScreenshotActions.showMenu(alert, (View) hook.args[1], binding, ui);
                                else ScreenshotActions.saveAndClose(alert, binding, ui);
                            } catch (Throwable error) { log("screenshot action failed", error); }
                        }
                    }));
            hooks.add(XposedBridge.hookAllMethods(ui.activity, "onDestroy", new XC_MethodHook() {
                @Override protected void beforeHookedMethod(MethodHookParam hook) {
                    if (!ready) return;
                    try {
                        Activity activity = (Activity) hook.thisObject;
                        List<Binding> snapshot;
                        synchronized (bindings) {
                            snapshot = new ArrayList<Binding>(bindings.values());
                        }
                        for (Binding binding : snapshot) {
                            if (binding.activity.get() == activity) {
                                binding.closed = true;
                                if (!activity.isChangingConfigurations()) binding.session.endCapture(binding.generation);
                            }
                        }
                    } catch (Throwable error) { log("screenshot UI release failed", error); }
                }
            }));
            hooks.add(XposedHelpers.findAndHookMethod(ui.alert.getName(), loader, ui.refreshName, List.class, boolean.class,
                    new XC_MethodHook() {
                        @Override protected void beforeHookedMethod(MethodHookParam hook) {
                            if (!ready || !(hook.args[0] instanceof List)) return;
                            try {
                                View alert = (View) hook.thisObject;
                                Binding binding = bindingFor(alert, alert.getContext());
                                hook.args[0] = ui.withButtons((List<?>) hook.args[0], binding, alert.getContext());
                                bindings.put(alert, binding);
                            } catch (Throwable error) { log("card refresh retained", error); }
                        }
                    }));
            hooks.add(XposedBridge.hookAllConstructors(ui.alert, new XC_MethodHook() {
                @Override protected void beforeHookedMethod(MethodHookParam hook) {
                    if (!ready || hook.args.length != 5 || !(hook.args[0] instanceof Context)
                            || !(hook.args[3] instanceof List)) return;
                    try {
                        Context context = (Context) hook.args[0];
                        Binding binding = bindingFor(hook.thisObject, context);
                        // Prepare the whole list first; the native constructor commits it normally.
                        hook.args[3] = ui.withButtons((List<?>) hook.args[3], binding, context);
                        bindings.put(hook.thisObject, binding);
                    } catch (Throwable error) { log("initial cards retained", error); }
                }
            }));
            hooks.commit();
            cachedUi = ui;
            ready = true;
            XposedBridge.log("XiaobuLauncherHook: complete screenshot UI hooks installed");
        } catch (Throwable error) {
            ready = false;
            log("screenshot UI unavailable; native cards retained", error);
        }
        return cachedUi;
    }

    private static Binding bindingFor(Object alert, Context context) {
        Binding binding = bindings.get(alert);
        long generation = CAPTURES.generation();
        if (binding == null || binding.generation != generation || binding.closed) {
            binding = new Binding(generation, ScreenshotActions.activity(context));
        }
        return binding;
    }

    static void log(String message, Throwable error) {
        XposedBridge.log("XiaobuLauncherHook: " + message + ": " + error);
    }

    static final class Binding {
        final ScreenshotSession<Bitmap> session;
        final long generation;
        final long recognitionGeneration;
        final WeakReference<Activity> activity;
        Object searchCard;
        Object saveCard;
        WeakReference<Object> popup = new WeakReference<Object>(null);
        boolean closed;
        Binding(long generation, Activity activity) {
            this(CAPTURES, generation, activity);
        }
        Binding(ScreenshotSession<Bitmap> session, long generation, Activity activity) {
            this.session = session;
            this.generation = generation;
            this.recognitionGeneration = CAPTURES.generation();
            this.activity = new WeakReference<Activity>(activity);
        }
        boolean isCurrent() {
            return !closed && CAPTURES.isGeneration(recognitionGeneration) && session.isGeneration(generation);
        }
        boolean isHandoffCurrent() {
            // A saved URI remains usable after our own recognition-window teardown.
            // A subsequent capture still invalidates a delayed external handoff.
            return CAPTURES.isGeneration(recognitionGeneration) && session.isGeneration(generation);
        }
    }

    static Binding selectedImage(View menu, Bitmap source) {
        if (menu == null || source == null || source.isRecycled()) return null;
        Bitmap copy = source.copy(Bitmap.Config.ARGB_8888, false);
        if (copy == null) return null;
        Binding old = bindings.remove(menu);
        if (old != null) { old.closed = true; old.session.endCapture(old.generation); }
        ScreenshotSession<Bitmap> session = new ScreenshotSession<Bitmap>(bitmap -> {
            if (!bitmap.isRecycled()) bitmap.recycle();
        });
        long generation = session.beginCapture();
        session.publish(generation, copy);
        Binding binding = new Binding(session, generation, ScreenshotActions.activity(menu.getContext()));
        bindings.put(menu, binding);
        return binding;
    }

    /** Cached per host process/class loader; no Activity or View is retained here. */
    static final class NativeUi {
        final Class<?> alert;
        final Class<?> activity;
        final String clickName;
        final String refreshName;
        final Field cards;
        final Constructor<?> card;
        final Method category;
        final Method cardType;
        final Method icon;
        final Method dismiss;
        final ClassLoader loader;
        final Constructor<?> popup;
        final Constructor<?> popupItem;
        final Class<?> function;
        final Method popupItems;
        final CallbackSetter popupCallback;
        final Method popupDismiss;
        final Method popupShow;
        final Method popupShowing;
        final Object unit;

        NativeUi(ClassLoader loader) throws Exception {
            this(loader, HostLayout.isModern(loader));
        }

        NativeUi(ClassLoader loader, boolean modern) throws Exception {
            this.loader = loader;
            alert = Class.forName("com.coloros.directui.ui.DirectCardAlert", false, loader);
            activity = Class.forName("com.coloros.directui.ui.CollectInfoActivity", false, loader);
            clickName = modern ? "j" : "a";
            refreshName = modern ? "v" : "Z";
            cards = alert.getDeclaredField(modern ? "o" : "n");
            cards.setAccessible(true);
            if (!List.class.isAssignableFrom(cards.getType())) throw new NoSuchFieldException("Unknown card list");
            alert.getDeclaredConstructor(Context.class, android.view.ViewGroup.class,
                    Class.forName("com.coloros.directui.business.beans.DirectIntentData", false, loader),
                    List.class, Drawable.class);
            alert.getDeclaredMethod(refreshName, List.class, boolean.class);
            alert.getDeclaredMethod(clickName, int.class, View.class);
            activity.getDeclaredMethod("onDestroy");
            dismiss = alert.getMethod(modern ? "p" : "I");
            Class<?> type = Class.forName("com.coloros.directui.business.beans.CardUIInfo", false, loader);
            card = type.getConstructor(String.class, Drawable.class,
                    Class.forName("com.coloros.directui.business.beans.Category", false, loader),
                    Class.forName("com.coloros.directui.business.beans.CardType", false, loader), Object.class,
                    boolean.class, boolean.class, boolean.class, boolean.class, boolean.class,
                    List.class, List.class, boolean.class);
            category = type.getMethod("getCategory");
            cardType = type.getMethod("getCardType");
            icon = type.getMethod("getIcon");
            Class<?> popupType = Class.forName(modern ? "dw1" : "com.coloros.directui.ui.panel.FloatPopupList", false, loader);
            popup = popupType.getConstructor(Context.class);
            popupItem = Class.forName(modern ? "cw1" : "com.coloros.directui.ui.panel.FloatPopupList$b", false, loader)
                    .getConstructor(String.class, Drawable.class, modern ? ArrayList.class : List.class);
            function = Class.forName("kotlin.jvm.functions.Function3", false, loader);
            popupItems = popupType.getMethod(modern ? "f" : "p", modern ? ArrayList.class : List.class);
            popupCallback = modern ? new CallbackSetter(popupType.getField("a"), null)
                    : new CallbackSetter(null, popupType.getMethod("q", function));
            if (modern && popupCallback.field.getType() != function)
                throw new NoSuchFieldException("Unknown popup callback");
            popupShow = popupType.getMethod(modern ? "h" : "t", View.class);
            popupShowing = popupType.getMethod(modern ? "d" : "n");
            popupDismiss = modern ? popupType.getMethod("a") : null;
            unit = Class.forName("kotlin.Unit", false, loader).getField("INSTANCE").get(null);
        }

        List<Object> withButtons(List<?> source, Binding binding, Context context) throws Exception {
            List<Object> result = new ArrayList<Object>(source.size() + 2);
            int index = -1;
            Object template = null;
            for (Object value : source) {
                if (value == binding.searchCard || value == binding.saveCard
                        || icon.invoke(value) instanceof ActionIcon) continue;
                if (index < 0 && "FUNCTION".equals(String.valueOf(category.invoke(value)))) {
                    index = result.size(); template = value;
                }
                result.add(value);
            }
            if (index < 0) return result;
            Object search = binding.searchCard;
            Object save = binding.saveCard;
            if (search == null || save == null) {
                search = newCard(SEARCH_LABEL, new ActionIcon(context, 1), template);
                save = newCard(SAVE_LABEL, new ActionIcon(context, 0), template);
            }
            result.add(index, search);
            result.add(index + 1, save);
            binding.searchCard = search;
            binding.saveCard = save;
            return result;
        }

        private Object newCard(String name, Drawable icon, Object template) throws Exception {
            return card.newInstance(name, icon, category.invoke(template), cardType.invoke(template), null,
                    true, true, false, false, true, null, null, false);
        }
    }

    /** The new R8 layout exposes the callback as a field instead of a setter. */
    static final class CallbackSetter {
        final Field field;
        final Method method;
        CallbackSetter(Field field, Method method) { this.field = field; this.method = method; }
        public void invoke(Object popup, Object callback) throws Exception {
            if (field != null) field.set(popup, callback);
            else method.invoke(popup, callback);
        }
    }

    static void releaseSelection(View menu, NativeUi ui) {
        Binding binding = bindings.get(menu);
        if (binding == null || binding.session == CAPTURES) return;
        bindings.remove(menu);
        binding.closed = true;
        binding.session.endCapture(binding.generation);
        Object popup = binding.popup.get();
        if (popup != null && ui != null && ui.popupDismiss != null) {
            try { ui.popupDismiss.invoke(popup); }
            catch (Throwable error) { log("selection popup release failed", error); }
        }
    }

    private static final class ActionIcon extends RecognitionActionIcon {
        ActionIcon(Context context, int kind) { super(context, kind); }
    }
}
