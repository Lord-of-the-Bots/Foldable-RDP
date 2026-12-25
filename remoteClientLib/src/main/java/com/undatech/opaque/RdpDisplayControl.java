package com.undatech.opaque;

import com.freerdp.freerdpcore.application.GlobalApp;
import com.freerdp.freerdpcore.application.SessionState;
import com.freerdp.freerdpcore.services.LibFreeRDP;

import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;

/** Display Control virtual channel for the FreeRDP 2.x Android client. */
final class RdpDisplayControl {
    private static final ConcurrentHashMap<Long, ArrayBlockingQueue<Boolean>> pending =
            new ConcurrentHashMap<>();

    static {
        System.loadLibrary("fold_display");
        initCursorCallbacks();
        LibFreeRDP.setRecoveryListener(RdpDisplayControl::recoveryWaiting);
    }
    private static native void initCursorCallbacks();

    // Called on the FreeRDP thread. The UI can cancel even before the callback returns.
    private static boolean recoveryWaiting(long instance) {
        SessionState session = GlobalApp.getSession(instance);
        if (session == null || !(session.getUIEventListener() instanceof RdpCommunicator rdp)) return false;
        ArrayBlockingQueue<Boolean> decision = new ArrayBlockingQueue<>(1);
        if (pending.putIfAbsent(instance, decision) != null) return false;
        try {
            return rdp.recoveryWaiting(instance)
                    && Boolean.TRUE.equals(decision.poll(150, TimeUnit.SECONDS));
        } catch (InterruptedException stopped) {
            Thread.currentThread().interrupt();
            return false;
        } finally {
            pending.remove(instance, decision);
        }
    }

    static boolean signalResume(long instance, boolean resume) {
        ArrayBlockingQueue<Boolean> decision = pending.remove(instance);
        return decision != null && decision.offer(resume);
    }

    private static void onCursor(long instance, int[] pixels, int width, int height,
                                 int hotX, int hotY, boolean hidden) {
        SessionState session = GlobalApp.getSession(instance);
        if (session != null && session.getUIEventListener() instanceof RdpCommunicator rdp)
            rdp.updateCursor(session, pixels, width, height, hotX, hotY, hidden);
    }
    private RdpDisplayControl() {}
    static native boolean attach(long instance);
    static native boolean resize(long instance, int width, int height, int desktopScale);
    static native int status(long instance);
    static native long lastSentLayout(long instance);
    static native boolean hasHorizontalWheel(long instance);
    static native boolean touch(long instance, int action, int id, int x, int y);
    static final int NETWORK_FAILURE = 1;
    static final int CREDENTIALS_REQUIRED = 2;
    static final int DISPLAY_DRIVER_FAILURE = 3;
    static native int disconnectReason(long instance, boolean wasConnected);
    static native long errorCodes(long instance);
    static native void detach(long instance);
}
