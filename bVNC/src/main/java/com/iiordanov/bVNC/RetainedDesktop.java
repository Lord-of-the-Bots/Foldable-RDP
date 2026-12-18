package com.iiordanov.bVNC;

import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import com.iiordanov.bVNC.protocol.RemoteRdpConnection;
import com.undatech.opaque.Connection;
import com.undatech.opaque.RemoteClientLibConstants;
import com.undatech.remoteClientUi.R;
import java.util.ArrayList;
import java.util.LinkedHashMap;

/** Established connections whose Android windows have been reclaimed. Main thread only. */
final class RetainedDesktop {
    private static final LinkedHashMap<Integer, RetainedDesktop> byTask = new LinkedHashMap<>();
    final int task;
    final Connection profile;
    final SessionJournal journal;
    final Context app;
    RemoteRdpConnection.Retained held;
    private java.lang.ref.WeakReference<RemoteCanvasActivity> returning;

    void awaitDisconnect(RemoteCanvasActivity window) {
        returning = new java.lang.ref.WeakReference<>(window);
    }

    private RetainedDesktop(RemoteCanvasActivity window, SessionJournal journal) {
        task = window.getTaskId();
        profile = window.getConnection();
        app = window.getApplicationContext();
        this.journal = journal;
    }

    static boolean detach(RemoteCanvasActivity window, SessionJournal journal) {
        if (journal == null || !(window.getRemoteConnection() instanceof RemoteRdpConnection rdp)) return false;
        RetainedDesktop item = new RetainedDesktop(window, journal);
        if (byTask.containsKey(item.task)) return false;
        Handler events = new Handler(Looper.getMainLooper(), message -> {
            item.transportEvent(message.what);
            return true;
        });
        item.held = rdp.detachWindow(events);
        if (item.held == null) return false;
        byTask.put(item.task, item);
        journal.event(R.string.fold_log_detached, 0, false);
        return true;
    }

    private void transportEvent(int event) {
        if (byTask.get(task) != this) return;
        switch (event) {
            case RemoteClientLibConstants.RDP_NETWORK_LOST:
            case RemoteClientLibConstants.RDP_CONNECT_FAILURE:
            case RemoteClientLibConstants.RDP_DISPLAY_DRIVER_FAILURE:
            case RemoteClientLibConstants.RDP_UNABLE_TO_CONNECT:
                long codes = held.getTransport().getErrorCodesBeforeStop();
                boolean network = event == RemoteClientLibConstants.RDP_NETWORK_LOST;
                int reason = network ? R.string.fold_log_network :
                        event == RemoteClientLibConstants.RDP_DISPLAY_DRIVER_FAILURE ? R.string.fold_log_display :
                        R.string.fold_log_disconnected;
                if (AccountLock.report(app, profile, codes)) { reason = R.string.fold_account_locked; network = false; }
                else if (AccountLock.reportRejection(app, profile, codes)) { reason = R.string.fold_login_rejected; network = false; }
                close(reason, codes);
                RemoteCanvasActivity window = returning == null ? null : returning.get();
                if (window != null && !window.isFinishing() && !window.isDestroyed()) {
                    DesktopWorkspace.replacedTask(task, window.getTaskId());
                    if (network) window.restoreAfterTransportLoss();
                    else window.getRemoteConnection().showFatalMessageAndQuit(app.getString(reason));
                } else if (network) DesktopWorkspace.restoreLostDesktop(task);
                else DesktopSessions.retainedFailure(task, profile.getId(), app.getString(reason));
                break;
        }
    }

    static RetainedDesktop forWindow(int task, String profile, boolean internal) {
        return internal || byTask.containsKey(task) && java.util.Objects.equals(profile, byTask.get(task).profile.getId())
                ? find(task, profile) : null;
    }

    static RetainedDesktop find(int task, String profile) {
        RetainedDesktop exact = byTask.get(task);
        if (exact != null && exact.profile.getId().equals(profile)) return exact;
        if (profile != null && !profile.isEmpty() && !"0".equals(profile))
            for (RetainedDesktop item : byTask.values()) if (profile.equals(item.profile.getId())) return item;
        return null;
    }

    static boolean has(int task) { return byTask.containsKey(task); }

    boolean attach(RemoteRdpConnection connection, int newTask) {
        if (!connection.attachWindow(held)) {
            // The native close callback may have posted its terminal event just before this window opened.
            // Let it record the actual reason before attempting a fresh login.
            return false;
        }
        byTask.remove(task);
        DesktopWorkspace.replacedTask(task, newTask);
        journal.resumedIn(newTask);
        return true;
    }

    void close(int reason, long codes) {
        byTask.remove(task);
        journal.event(reason, codes, true);
        held.close(app);
        DesktopSessions.changes.notifyChanged();
    }

    static void closeAll(int reason) {
        for (RetainedDesktop item : new ArrayList<>(byTask.values())) item.close(reason, 0);
    }
}
