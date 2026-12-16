package dev.codex.xiaobu.gesture;

/** Pure-Java state and exponential backoff policy for Xiaobu process keep-alive. */
final class KeepAlivePolicy {
    static final long INITIAL_BACKOFF_MS = 3000L;
    static final long MAX_BACKOFF_MS = 60000L;
    static final int MAX_CONSECUTIVE_FAILURES = 5;

    enum Action {
        NONE,
        BIND_NOW,
        UNBIND,
        REBIND_NOW
    }

    private boolean desiredEnabled;
    private int desiredUserId = -1;
    private boolean bound;
    private int boundUserId = -1;
    private int consecutiveFailures;
    private boolean retryPending;

    synchronized Action updateDesired(boolean enabled, int userId) {
        desiredEnabled = enabled;
        desiredUserId = userId;
        if (!enabled) {
            retryPending = false;
            consecutiveFailures = 0;
            return bound ? Action.UNBIND : Action.NONE;
        }
        if (bound && boundUserId == userId) {
            return Action.NONE;
        }
        if (bound) {
            return Action.REBIND_NOW;
        }
        if (consecutiveFailures >= MAX_CONSECUTIVE_FAILURES) {
            return Action.NONE;
        }
        return Action.BIND_NOW;
    }

    synchronized Action onUserSwitched() {
        desiredEnabled = false;
        desiredUserId = -1;
        retryPending = false;
        consecutiveFailures = 0;
        return bound ? Action.UNBIND : Action.NONE;
    }

    synchronized void onBindStarted(int userId) {
        bound = true;
        boundUserId = userId;
        retryPending = false;
    }

    synchronized void onServiceConnected() {
        consecutiveFailures = 0;
        retryPending = false;
    }

    synchronized long onBindAttemptFailed() {
        return handleFailure();
    }

    synchronized long onBindingBroken() {
        return handleFailure();
    }

    private long handleFailure() {
        bound = false;
        boundUserId = -1;
        consecutiveFailures++;
        if (!desiredEnabled || consecutiveFailures >= MAX_CONSECUTIVE_FAILURES) {
            retryPending = false;
            return -1L;
        }
        retryPending = true;
        int shift = Math.min(consecutiveFailures - 1, 5);
        return Math.min(MAX_BACKOFF_MS, INITIAL_BACKOFF_MS << shift);
    }

    synchronized void onUnbound() {
        bound = false;
        boundUserId = -1;
        retryPending = false;
    }

    synchronized Action resetFailuresAndCheck() {
        consecutiveFailures = 0;
        if (desiredEnabled && !bound && desiredUserId >= 0) {
            retryPending = false;
            return Action.BIND_NOW;
        }
        return Action.NONE;
    }

    synchronized boolean shouldExecuteRetry() {
        if (!retryPending || !desiredEnabled || bound || desiredUserId < 0
                || consecutiveFailures >= MAX_CONSECUTIVE_FAILURES) {
            retryPending = false;
            return false;
        }
        retryPending = false;
        return true;
    }

    synchronized boolean isBound() {
        return bound;
    }

    synchronized int boundUserId() {
        return boundUserId;
    }

    synchronized int desiredUserId() {
        return desiredUserId;
    }

    synchronized int consecutiveFailures() {
        return consecutiveFailures;
    }
}
