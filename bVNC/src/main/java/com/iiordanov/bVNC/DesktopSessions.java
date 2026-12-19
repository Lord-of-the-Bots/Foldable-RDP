package com.iiordanov.bVNC;

import android.app.ActivityManager;
import android.content.Context;
import android.content.Intent;
import android.database.DataSetObservable;
import com.undatech.opaque.Connection;
import java.util.LinkedHashMap;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.Set;

/** Accessed on the UI thread. Each desktop lives in a separate Android document task. */
public final class DesktopSessions {
    private static final LinkedHashMap<RemoteCanvasActivity, String> open = new LinkedHashMap<>();
    private static final java.util.Map<String, CharSequence> failures = new java.util.HashMap<>();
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
        failures.put(id, reason);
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

    static void activated(RemoteCanvasActivity activity) {
        if (open.containsKey(activity)) open.put(activity, open.remove(activity));
    }

    static boolean resumeLast(Context context) {
        RemoteCanvasActivity last = null;
        for (RemoteCanvasActivity activity : open.keySet()) {
            if (available(activity)) last = activity;
        }
        return last != null && show(context, last);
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

    private static boolean show(Context context, RemoteCanvasActivity activity) {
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
                    resume.setFlags((resume.getFlags() & Intent.FLAG_GRANT_READ_URI_PERMISSION)
                            | Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP);
                    task.startActivity(context, resume, null);
                    return true;
                }
            } catch (IllegalArgumentException ignored) {
                // Android can remove a task from Recents after returning the list.
            }
        }
        return false;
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
        return session != null && !session.loginConfirmed() && !session.isReconnecting();
    }

    static void retainedFailure(int task, String id, String reason) {
        DesktopWorkspace.forgetTask(task);
        if (id != null && !id.isEmpty() && !"0".equals(id)) failures.put(id, reason);
        changes.notifyChanged();
    }

    public static CharSequence failure(String id) { return failures.get(id); }

    static boolean hasTask(int id) {
        if (RetainedDesktop.has(id)) return true;
        for (RemoteCanvasActivity activity : open.keySet()) {
            if (activity.getTaskId() == id && !activity.isFinishing() && !activity.isDestroyed()) return true;
        }
        return false;
    }

    public static boolean resumeSaved(Context context, String id) {
        RemoteCanvasActivity session = find(id);
        return session != null && show(context, session);
    }

}
