package dev.codex.xiaobu;

import android.app.AndroidAppHelper;
import android.app.assist.AssistStructure;
import android.content.ComponentName;
import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Rect;
import android.net.Uri;
import android.os.Bundle;
import android.os.Looper;
import android.os.SystemClock;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.lang.reflect.Field;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import de.robv.android.xposed.XposedBridge;

/** Only capture-bound visible Coolapk nodes may replace the native image's backing file. */
final class CoolapkOriginals {
    private static final long MAX_BYTES = 48L * 1024 * 1024;
    private static final ConcurrentHashMap<String, Field> FIELD_CACHE = new ConcurrentHashMap<>();

    static List<Entry> collect(Object info, List<?> nodes) {
        try {
            ComponentName component = (ComponentName) get(info, "g");
            Context context = AndroidAppHelper.currentApplication();
            if (component == null || !"com.coolapk.market".equals(component.getPackageName())
                    || context == null || nodes == null || nodes.isEmpty() || !CoolapkImageHook.enabled(context)) {
                return Collections.emptyList();
            }
            List<Entry> result = new ArrayList<>();
            for (Object node : nodes) {
                if (result.size() >= 12) break;
                if (!Boolean.TRUE.equals(get(node, "f"))) continue;
                Rect bounds = (Rect) get(node, "l");
                if (bounds == null || bounds.isEmpty()) continue;
                AssistStructure.ViewNode view = (AssistStructure.ViewNode) get(node, "g");
                if (view == null || view.getVisibility() != android.view.View.VISIBLE) continue;
                Bundle extras = view.getExtras();
                if (extras == null) continue;
                String url = extras.getString(CoolapkImageHook.ORIGINAL);
                if (!CoolapkOriginalPolicy.originalUrl(url)) continue;
                String video = extras.getString(CoolapkImageHook.VIDEO);
                if (!CoolapkOriginalPolicy.live(url) || !CoolapkOriginalPolicy.remoteUrl(video)) video = null;
                result.add(new Entry(new Rect(bounds), url, video));
            }
            return result;
        } catch (Throwable error) { log("metadata unavailable", error); }
        return Collections.emptyList();
    }

    static void replace(List<Entry> entries, CopyOnWriteArrayList<?> output) {
        if (entries.isEmpty() || Looper.myLooper() == Looper.getMainLooper()) return;
        Context context = AndroidAppHelper.currentApplication();
        if (context == null || !CoolapkImageHook.enabled(context)) return;
        long deadline = SystemClock.elapsedRealtime() + 15000;
        int originals = 0, live = 0;
        for (Entry entry : entries) {
            if (SystemClock.elapsedRealtime() >= deadline) break;
            File file = null;
            try {
                Object image = null;
                for (Object item : output) {
                    if (((Integer) get(item, "c")) == 2
                            && VisibleImageHook.sameBounds(entry.bounds, (Rect) get(item, "a"))) {
                        image = get(item, "d"); break;
                    }
                }
                if (image == null) continue;
                Uri destination = (Uri) get(image, "b");
                if (destination == null || !"content".equals(destination.getScheme())) continue;
                // Read and validate fully before touching the existing native screenshot file.
                file = download(context, entry.url, deadline);
                BitmapFactory.Options dimensions = new BitmapFactory.Options();
                dimensions.inJustDecodeBounds = true;
                BitmapFactory.decodeFile(file.getAbsolutePath(), dimensions);
                if (dimensions.outWidth <= 0 || dimensions.outHeight <= 0) throw new java.io.IOException("Invalid image");
                try (InputStream in = new FileInputStream(file);
                        java.io.OutputStream out = context.getContentResolver().openOutputStream(destination, "wt")) {
                    if (out == null) throw new java.io.IOException("Native image is not writable");
                    byte[] buffer = new byte[32768]; int count;
                    while ((count = in.read(buffer)) != -1) out.write(buffer, 0, count);
                }
                originals++;
                if (entry.video != null) {
                    set(image, "f", entry.video);
                    set(image, "g", Boolean.TRUE);
                    set(image, "h", destination);
                    live++;
                }
            } catch (Throwable error) { log("original unavailable; native result retained", error); }
            finally { if (file != null) file.delete(); }
        }
        XposedBridge.log("XiaobuOriginals: visible=" + entries.size() + " originals=" + originals + " live=" + live);
    }

    private static File download(Context context, String resource, long deadline) throws Exception {
        URL url = new URL(resource);
        for (int redirects = 0; redirects < 4; redirects++) {
            if (!CoolapkOriginalPolicy.originalUrl(url.toString())) throw new java.io.IOException("Unexpected image host");
            HttpURLConnection connection = DirectNetwork.open(url);
            try {
                int timeout = (int) Math.max(1, Math.min(4000, deadline - SystemClock.elapsedRealtime()));
                connection.setConnectTimeout(timeout); connection.setReadTimeout(timeout);
                connection.setInstanceFollowRedirects(false);
                connection.setRequestProperty("Accept", "image/*");
                int status = connection.getResponseCode();
                if (status >= 300 && status < 400) {
                    String location = connection.getHeaderField("Location");
                    if (location == null) throw new java.io.IOException("Missing redirect");
                    url = new URL(url, location); continue;
                }
                if (status != 200 || connection.getContentLengthLong() > MAX_BYTES)
                    throw new java.io.IOException("Image response rejected");
                File file = File.createTempFile("coolapk-original-", ".img", context.getCacheDir());
                boolean complete = false;
                try (InputStream in = connection.getInputStream(); FileOutputStream out = new FileOutputStream(file)) {
                    byte[] buffer = new byte[32768]; long size = 0; int count;
                    while ((count = in.read(buffer)) != -1) {
                        size += count;
                        if (size > MAX_BYTES || SystemClock.elapsedRealtime() >= deadline)
                            throw new java.io.IOException("Image limit reached");
                        out.write(buffer, 0, count);
                    }
                    complete = size > 0;
                    if (!complete) throw new java.io.IOException("Empty image");
                    return file;
                } finally { if (!complete) file.delete(); }
            } finally { connection.disconnect(); }
        }
        throw new java.io.IOException("Too many redirects");
    }

    private static Field resolveField(Class<?> type, String name) throws Exception {
        String key = type.getName() + "#" + name;
        Field field = FIELD_CACHE.get(key);
        if (field == null) {
            field = type.getDeclaredField(name);
            field.setAccessible(true);
            FIELD_CACHE.putIfAbsent(key, field);
        }
        return field;
    }
    private static Object get(Object object, String name) throws Exception {
        return resolveField(object.getClass(), name).get(object);
    }
    private static void set(Object object, String name, Object value) throws Exception {
        resolveField(object.getClass(), name).set(object, value);
    }
    private static void log(String message, Throwable error) {
        XposedBridge.log("XiaobuOriginals: " + message + ": " + error.getClass().getSimpleName());
    }
    static final class Entry {
        final Rect bounds;
        final String url, video;
        Entry(Rect bounds, String url, String video) { this.bounds = bounds; this.url = url; this.video = video; }
    }
}
