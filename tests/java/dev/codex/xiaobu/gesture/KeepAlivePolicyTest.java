package dev.codex.xiaobu.gesture;

public final class KeepAlivePolicyTest {
    public static void main(String[] args) {
        testEnableDisableAndUserSwitch();
        testExponentialBackoffAndCap();
        testConnectedResetsFailures();
        testResetFailuresRecoversAfterCap();
        testRetrySingleShot();
        System.out.println("PASS: KeepAlivePolicyTest");
    }

    private static void testEnableDisableAndUserSwitch() {
        KeepAlivePolicy policy = new KeepAlivePolicy();
        assertEqual(KeepAlivePolicy.Action.BIND_NOW, policy.updateDesired(true, 0), "initial enable");
        policy.onBindStarted(0);
        assertEqual(KeepAlivePolicy.Action.NONE, policy.updateDesired(true, 0), "same user already bound");
        assertEqual(KeepAlivePolicy.Action.REBIND_NOW, policy.updateDesired(true, 10), "different user rebind");
        policy.onBindStarted(10);
        assertEqual(KeepAlivePolicy.Action.UNBIND, policy.updateDesired(false, 10), "disable unbinds");
        policy.onUnbound();
        assertEqual(KeepAlivePolicy.Action.NONE, policy.updateDesired(false, 10), "disable when unbound");

        assertEqual(KeepAlivePolicy.Action.BIND_NOW, policy.updateDesired(true, 0), "re-enable");
        policy.onBindStarted(0);
        assertEqual(KeepAlivePolicy.Action.UNBIND, policy.onUserSwitched(), "user switch unbinds");
        policy.onUnbound();
        assertTrue(!policy.isBound(), "unbound after user switch");
    }

    private static void testExponentialBackoffAndCap() {
        KeepAlivePolicy policy = new KeepAlivePolicy();
        assertEqual(KeepAlivePolicy.Action.BIND_NOW, policy.updateDesired(true, 0), "enable");
        policy.onBindStarted(0);

        assertEqual(3000L, policy.onBindingBroken(), "1st failure");
        assertEqual(6000L, policy.onBindAttemptFailed(), "2nd failure");
        assertEqual(12000L, policy.onBindAttemptFailed(), "3rd failure");
        assertEqual(24000L, policy.onBindAttemptFailed(), "4th failure");
        assertEqual(-1L, policy.onBindAttemptFailed(), "5th failure hits cap");
        assertEqual(KeepAlivePolicy.Action.NONE, policy.updateDesired(true, 0), "capped blocks auto-bind");
    }

    private static void testConnectedResetsFailures() {
        KeepAlivePolicy policy = new KeepAlivePolicy();
        policy.updateDesired(true, 0);
        policy.onBindStarted(0);
        assertEqual(3000L, policy.onBindingBroken(), "1st failure");
        assertEqual(6000L, policy.onBindAttemptFailed(), "2nd failure");
        policy.onBindStarted(0);
        policy.onServiceConnected();
        assertEqual(0, policy.consecutiveFailures(), "connected resets failure count");
        assertEqual(3000L, policy.onBindingBroken(), "next failure restarts at 3000ms");
    }

    private static void testResetFailuresRecoversAfterCap() {
        KeepAlivePolicy policy = new KeepAlivePolicy();
        policy.updateDesired(true, 0);
        for (int i = 0; i < KeepAlivePolicy.MAX_CONSECUTIVE_FAILURES; i++) {
            policy.onBindAttemptFailed();
        }
        assertEqual(KeepAlivePolicy.Action.NONE, policy.updateDesired(true, 0), "capped");
        assertEqual(KeepAlivePolicy.Action.BIND_NOW, policy.resetFailuresAndCheck(), "reset recovers");
        assertEqual(0, policy.consecutiveFailures(), "failure count cleared");
    }

    private static void testRetrySingleShot() {
        KeepAlivePolicy policy = new KeepAlivePolicy();
        policy.updateDesired(true, 0);
        assertEqual(3000L, policy.onBindAttemptFailed(), "scheduled retry");
        assertTrue(policy.shouldExecuteRetry(), "first retry check passes");
        assertTrue(!policy.shouldExecuteRetry(), "second retry check is consumed");
    }

    private static void assertTrue(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }

    private static void assertEqual(Object expected, Object actual, String message) {
        if (expected == null ? actual != null : !expected.equals(actual)) {
            throw new AssertionError(message + ": expected=" + expected + " actual=" + actual);
        }
    }

    private static void assertEqual(long expected, long actual, String message) {
        if (expected != actual) {
            throw new AssertionError(message + ": expected=" + expected + " actual=" + actual);
        }
    }
}
