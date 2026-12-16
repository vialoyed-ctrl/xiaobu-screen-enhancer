package dev.codex.xiaobu;

public final class CoolapkOriginalPolicyTest {
    public static void main(String[] args) {
        check(CoolapkOriginalPolicy.originalUrl("https://image.coolapk.com/feed/2026/1103/a@4032x3024.jpg"));
        check(CoolapkOriginalPolicy.live("https://image.coolapk.com/feed/2026/1103/a-livepic@4032x3024.jpg?token=abc%2Bdef"));
        check(!CoolapkOriginalPolicy.live("https://image.coolapk.com/feed/a@100x100.jpg"));
        check(!CoolapkOriginalPolicy.originalUrl("https://image.coolapk.com.attacker.test/a.jpg"));
        check(!CoolapkOriginalPolicy.originalUrl("https://image.coolapk.com@attacker.test/a.jpg"));
        check(!CoolapkOriginalPolicy.originalUrl("https://attacker.test@image.coolapk.com/a.jpg"));
        check(!CoolapkOriginalPolicy.originalUrl("https://image.coolapk.com:8443/a.jpg"));
        check(!CoolapkOriginalPolicy.originalUrl("file:///sdcard/a.jpg"));
        check(!CoolapkOriginalPolicy.originalUrl("content://image.coolapk.com/a.jpg"));
        check(!CoolapkOriginalPolicy.originalUrl(null));
        check(!CoolapkOriginalPolicy.originalUrl("https://image.coolapk.com/a b.jpg"));
        check(CoolapkOriginalPolicy.remoteUrl("https://video.coolapk.com/live/a.mp4?signature=abc%2Fdef"));
        check(!CoolapkOriginalPolicy.remoteUrl("javascript:alert(1)"));
        System.out.println("PASS: Coolapk resource origin, signed URLs, live media and invalid URI checks");
    }
    private static void check(boolean value) { if (!value) throw new AssertionError(); }
}
