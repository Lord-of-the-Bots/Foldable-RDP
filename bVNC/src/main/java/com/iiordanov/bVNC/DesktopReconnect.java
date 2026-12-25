package com.iiordanov.bVNC;

/** One budget per connected desktop. Times use elapsed realtime. */
final class DesktopReconnect {
    static final int MAX_ATTEMPTS = 4;
    private static final long NETWORK_SETTLE_MS = 1_000;
    private static final long RETRY_INTERVAL_MS = 5_000;
    private static final long STABLE_SESSION_MS = 30_000;
    private static final long WAIT_LIMIT_MS = 120_000;

    private int attempts;
    private long connectedAt = -1;
    private long nextAttempt;
    private long deadline;
    private Object candidate;
    private long stableAt;
    private boolean waiting;
    private boolean inFlight;

    void connected(long now) {
        if (connectedAt < 0) connectedAt = now;
        waiting = inFlight = false;
        deadline = 0;
        candidate = null;
    }

    /** A short-lived success belongs to the same outage. */
    void lost(long now) {
        if (waiting) return;
        if (connectedAt >= 0 && now - connectedAt >= STABLE_SESSION_MS) attempts = 0;
        connectedAt = -1;
        waiting = true;
        inFlight = false;
        nextAttempt = attempts == 0 ? now : now + RETRY_INTERVAL_MS;
        candidate = null;
    }

    void pause() {
        candidate = null;
        deadline = 0;
    }

    boolean waiting() { return waiting; }
    boolean recovering() { return waiting || inFlight; }
    boolean exhausted() { return attempts >= MAX_ATTEMPTS; }
    boolean expired(long now) { return deadline != 0 && now >= deadline; }
    int attemptNumber() { return attempts; }

    /** Only the selected, foreground desktop polls. Offline time costs no attempts. */
    boolean tryStart(long now, Object network) {
        if (!waiting || exhausted() || expired(now)) return false;
        if (deadline == 0) deadline = now + WAIT_LIMIT_MS;
        if (network == null || !network.equals(candidate)) {
            candidate = network;
            stableAt = now + NETWORK_SETTLE_MS;
            return false;
        }
        if (now < stableAt || now < nextAttempt) return false;
        waiting = false;
        inFlight = true;
        attempts++;
        candidate = null;
        return true;
    }

    int countdownSeconds(long now) {
        return (int) Math.max(0, (nextAttempt - now + 999) / 1000);
    }

    long delay(long now) {
        long next = Math.min(now + 1000, deadline);
        if (stableAt > now) next = Math.min(next, stableAt);
        if (nextAttempt > now) next = Math.min(next, nextAttempt);
        return Math.max(1, next - now);
    }
}
