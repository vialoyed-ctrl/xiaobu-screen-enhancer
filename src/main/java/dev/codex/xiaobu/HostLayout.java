package dev.codex.xiaobu;

/** Probes the host APK layout once per process to avoid repeated ClassNotFoundException throws. */
final class HostLayout {
    private static volatile Boolean cachedModern;

    private HostLayout() { }

    static boolean isModern(ClassLoader loader) {
        Boolean value = cachedModern;
        if (value != null) return value;
        boolean modern;
        try {
            Class.forName("com.coloros.colordirectservice.identify.entrance.c", false, loader);
            modern = true;
        } catch (ClassNotFoundException legacy) {
            try {
                Class.forName("bk0", false, loader);
                modern = true;
            } catch (ClassNotFoundException unavailable) {
                modern = false;
            }
        }
        cachedModern = modern;
        return modern;
    }
}
