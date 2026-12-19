package com.iiordanov.bVNC;

/** Retry budget for one desktop, using elapsed realtime. */
final class DesktopReconnect {
    private static final long NETWORK_SETTLE_MS = 1000;
    private static final long WINDOW_MS = 120000;
    private int attempts;
    private long deadline;
    private long stableAt;
    private Object candidate;
    boolean waiting;
    private boolean deferred;

    void connected(long now) {
        attempts = 0;
        deadline = 0;
        candidate = null;
        waiting = false;
        deferred = false;
    }

    void deferNetworkLoss() {
        waiting = true;
        deferred = true;
        candidate = null;
    }

    void backgrounded() {
        if (waiting) deferNetworkLoss();
        // An in-flight login still counts after the app returns.
    }

    boolean resumeDeferred(long now) {
        if (!deferred) return false;
        deferred = false;
        deadline = now + WINDOW_MS;
        return true;
    }

    boolean lost(long now) {
        if (waiting) return deferred || !expired(now);
        if (deadline == 0) deadline = now + WINDOW_MS;
        if (expired(now)) return false;
        candidate = null;
        waiting = true;
        return true;
    }

    boolean expired(long now) {
        return attempts >= maxAttempts() || now >= deadline;
    }

    /** Spend the single attempt only after the same usable network survives a handover. */
    boolean tryStart(long now, Object network) {
        if (!waiting || deferred || expired(now)) return false;
        if (network == null || !network.equals(candidate)) {
            candidate = network;
            stableAt = now + NETWORK_SETTLE_MS;
            return false;
        }
        if (now < stableAt) return false;
        waiting = false;
        candidate = null;
        attempts++;
        return true;
    }

    long delay(long now) {
        return Math.max(0, Math.min(deadline, stableAt) - now);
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
