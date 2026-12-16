package dev.codex.xiaobu;

import java.net.URI;
import java.util.Locale;

/** Resource checks shared by app metadata and host downloads. No thumbnail URL guessing. */
final class CoolapkOriginalPolicy {
    static boolean remoteUrl(String value) {
        if (value == null || value.length() > 4096) return false;
        try {
            URI uri = new URI(value);
            return "https".equalsIgnoreCase(uri.getScheme()) && uri.getHost() != null
                    && uri.getUserInfo() == null && (uri.getPort() == -1 || uri.getPort() == 443);
        } catch (Exception invalid) { return false; }
    }
    static boolean originalUrl(String value) {
        if (!remoteUrl(value)) return false;
        try { return "image.coolapk.com".equalsIgnoreCase(new URI(value).getHost()); }
        catch (Exception invalid) { return false; }
    }
    static boolean live(String value) {
        return originalUrl(value) && value.toLowerCase(Locale.ROOT).contains("livepic");
    }
}
