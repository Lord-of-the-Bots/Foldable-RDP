package com.iiordanov.bVNC;

/** Retry budget for one desktop, using elapsed realtime. */
final class DesktopReconnect {
    private static final long NETWORK_SETTLE_MS = 1000;
    private static final long WINDOW_MS = 120000;
    private int attempts;
    private long deadline;
    private long nextAttempt;
    boolean waiting;
    private boolean deferred;

    void connected(long now) {
        attempts = 0;
        deadline = 0;
        waiting = false;
        deferred = false;
    }

    void deferNetworkLoss() {
        waiting = true;
        deferred = true;
    }

    void backgrounded() {
        if (waiting) deferNetworkLoss();
        // An in-flight login still counts after the app returns.
    }

    boolean resumeDeferred(long now) {
        if (!deferred) return false;
        deferred = false;
        deadline = now + WINDOW_MS;
        nextAttempt = now;
        return true;
    }

    boolean lost(long now) {
        if (waiting) return deferred || !expired(now);
        if (deadline == 0) deadline = now + WINDOW_MS;
        if (expired(now)) return false;
        nextAttempt = now + NETWORK_SETTLE_MS;
        waiting = true;
        return true;
    }

    boolean expired(long now) {
        return attempts >= maxAttempts() || now >= deadline;
    }

    long delay(long now) {
        return Math.max(0, Math.min(deadline, nextAttempt) - now);
    }

    void startAttempt() {
        waiting = false;
        attempts++;
    }

    int attemptNumber() {
        return waiting ? attempts + 1 : attempts;
    }

    int maxAttempts() {
        return 1;
    }

    boolean retrying() {
        return attempts > 0;
    }
}
