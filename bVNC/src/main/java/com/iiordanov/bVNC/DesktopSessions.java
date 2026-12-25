package com.iiordanov.bVNC;

import android.app.ActivityManager;
import android.content.Context;
import android.content.Intent;
import android.database.DataSetObservable;
import com.undatech.opaque.Connection;
import com.undatech.opaque.RdpCommunicator;
import com.undatech.remoteClientUi.R;
import java.util.LinkedHashMap;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.Set;

/** Accessed on the UI thread. Each desktop lives in a separate Android document task. */
public final class DesktopSessions {
    private static final LinkedHashMap<RemoteCanvasActivity, String> open = new LinkedHashMap<>();
    private record Failure(int badge, CharSequence reason) {}
    private static final java.util.Map<String, Failure> failures = new java.util.HashMap<>();
    public static final DataSetObservable changes = new DataSetObservable();

    private DesktopSessions() {}

    static void register(RemoteCanvasActivity activity, Connection connection) {
        String id = connection.getId();
        open.put(activity, id);
        failures.remove(id);
        changes.notifyChanged();
    }

    static void remove(RemoteCanvasActivity activity) {
        if (open.remove(activity) != null) changes.notifyChanged();
    }

    static boolean recordFailure(RemoteCanvasActivity activity, CharSequence reason) {
        String id = open.get(activity);
        if (id == null || id.isEmpty() || id.equals("0")) return false;
        open.remove(activity);
        int detail = activity.getRemoteConnection().getRfbConn() instanceof RdpCommunicator rdp
                ? SessionJournal.serverReason(rdp.getErrorCodesBeforeStop()) : 0;
        if (!failures.containsKey(id)) failures.put(id, new Failure(failureBadge(detail), reason));
        changes.notifyChanged();
        return true;
    }

    static void workspaceVisibilityChanged() {
        for (RemoteCanvasActivity activity : new ArrayList<>(open.keySet())) {
            activity.workspaceVisibilityChanged();
        }
    }

    static Set<Integer> closeAllForTimeout() {
        Set<Integer> closed = new HashSet<>();
        for (RemoteCanvasActivity activity : new ArrayList<>(open.keySet())) {
            open.remove(activity);
            closed.add(activity.getTaskId());
            if (!activity.isFinishing() && !activity.isDestroyed()) activity.closeForBackgroundTimeout();
        }
        if (!closed.isEmpty()) changes.notifyChanged();
        return closed;
    }

    public static void closeSaved(String id) {
        if (failures.remove(id) != null) changes.notifyChanged();
        RemoteCanvasActivity session = find(id);
        if (session != null) {
            session.logSessionEvent(com.undatech.remoteClientUi.R.string.fold_log_manual, false, true);
            remove(session);
            session.finishAndRemoveTask();
        } else {
            RetainedDesktop held = RetainedDesktop.find(-1, id);
            if (held != null) {
                DesktopWorkspace.closeRetainedTask(held.app, held.task);
                held.close(com.undatech.remoteClientUi.R.string.fold_log_manual, 0);
            }
        }
    }

    private static boolean available(RemoteCanvasActivity activity) {
        return !activity.isFinishing() && !activity.isDestroyed() && activity.getRemoteConnection() != null
                && activity.getRemoteConnection().maintainConnection;
    }

    private static void show(Context context, RemoteCanvasActivity activity) {
        ActivityManager manager = (ActivityManager) context.getSystemService(Context.ACTIVITY_SERVICE);
        for (ActivityManager.AppTask task : manager.getAppTasks()) {
            try {
                ActivityManager.RecentTaskInfo info = task.getTaskInfo();
                if (info == null) continue;
                int id = android.os.Build.VERSION.SDK_INT >= 29 ? info.taskId : info.id;
                if (id == activity.getTaskId()) {
                    // Deliver the original launch Intent to the live task selected by the foreground UI.
                    Intent resume = new Intent(activity.getIntent());
                    resume.setClass(context, RemoteCanvasActivity.class);
                    DesktopWorkspace.markReturning(resume);
                    resume.setFlags((resume.getFlags() & Intent.FLAG_GRANT_READ_URI_PERMISSION)
                            | Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP);
                    try {
                        task.startActivity(context, resume, null);
                    } catch (IllegalArgumentException | SecurityException unavailable) {
                        task.moveToFront();
                    }
                    return;
                }
            } catch (IllegalArgumentException | SecurityException ignored) {
                // Android can remove a task from Recents after returning the list.
            }
        }
        // Android may have removed the task just before onDestroy detaches its transport.
        // Starting another login during that interval can replace a live session.
    }

    private static RemoteCanvasActivity find(String id) {
        if (id == null || id.isEmpty() || id.equals("0")) return null;
        for (var entry : open.entrySet()) {
            if (id.equals(entry.getValue()) && available(entry.getKey())) return entry.getKey();
        }
        return null;
    }

    public static boolean isOpen(String id) { return find(id) != null || RetainedDesktop.find(-1, id) != null; }

    public static boolean isReconnecting(String id) {
        RemoteCanvasActivity session = find(id);
        return session != null && session.isReconnecting();
    }

    public static boolean isConnecting(String id) {
        RemoteCanvasActivity session = find(id);
        return session != null && !session.needsManualReconnect() && !session.loginConfirmed() && !session.isReconnecting();
    }

    private static int failureBadge(int detail) {
        return detail == R.string.fold_log_replaced ? R.string.fold_session_replaced
                : R.string.fold_session_disconnected;
    }

    static void retainedFailure(String id, int detail, String reason) {
        if (id != null && !id.isEmpty() && !"0".equals(id)) failures.put(id, new Failure(failureBadge(detail), reason));
        changes.notifyChanged();
    }

    static void interrupted(Context context, String id) {
        if (!isOpen(id) && !failures.containsKey(id)) failures.put(id,
                new Failure(R.string.fold_session_disconnected, context.getString(R.string.fold_recovery_restart)));
    }

    public static CharSequence failure(String id) {
        Failure failure = failures.get(id);
        return failure == null ? null : failure.reason();
    }

    public static int badge(String id) {
        Failure failure = failures.get(id);
        if (failure != null) return failure.badge();
        RemoteCanvasActivity session = find(id);
        if (session != null) {
            if (session.needsManualReconnect()) return R.string.fold_session_manual;
            if (session.isReconnecting()) return R.string.fold_session_reconnecting;
            if (!session.loginConfirmed()) return R.string.fold_session_connecting;
        }
        return R.string.fold_session_open;
    }

    static boolean hasTask(int id) {
        if (RetainedDesktop.has(id)) return true;
        for (RemoteCanvasActivity activity : open.keySet()) {
            if (activity.getTaskId() == id && !activity.isFinishing() && !activity.isDestroyed()) return true;
        }
        return false;
    }

    public static boolean resumeSaved(Context context, String id) {
        RemoteCanvasActivity session = find(id);
        if (session == null) return false;
        show(context, session);
        return true;
    }

}
