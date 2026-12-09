package com.undatech.opaque;

import com.freerdp.freerdpcore.application.GlobalApp;
import com.freerdp.freerdpcore.application.SessionState;

/** Display Control virtual channel for the FreeRDP 2.x Android client. */
final class RdpDisplayControl {
    static {
        System.loadLibrary("fold_display");
        initCursorCallbacks();
    }
    private static native void initCursorCallbacks();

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
    static native void configureShadow(long instance, boolean enabled, long sessionId,
                                       boolean control, boolean noConsentPrompt);
    static native String shadowCertificateFingerprint(long instance);
    static native String shadowError(long instance);
    static native void detach(long instance);
}
