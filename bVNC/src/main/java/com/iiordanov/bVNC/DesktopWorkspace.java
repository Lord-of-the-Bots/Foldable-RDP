package com.iiordanov.bVNC;

import android.app.Activity;
import android.app.ActivityManager;
import android.app.ActivityManager.AppTask;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.os.Build;
import android.os.Bundle;

import com.undatech.opaque.ConnectionGridActivity;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.Map;

/** The single Recents card owns the lifetime of the open desktops. Main thread only. */
public final class DesktopWorkspace {
    private static final String OPEN_TASKS = "com.foldable.rdp.OPEN_DESKTOP_TASKS";
    private static final String SAVED_PROFILES = "com.foldable.rdp.OPEN_PROFILES";
    private static final String SAVED_GENERATION = "com.foldable.rdp.WORKSPACE_GENERATION";
    public static final String UNLOCK = "com.foldable.rdp.UNLOCK_WORKSPACE";
    private static final String RETURNING = "com.foldable.rdp.RETURNING_DESKTOP";
    private static final String LAUNCH_TOKEN = "com.foldable.rdp.INTERNAL_DESKTOP";
    private static final String processToken = java.util.UUID.randomUUID().toString();

    public static void markInternal(Intent intent) { intent.putExtra(LAUNCH_TOKEN, processToken); }
    static void markReturning(Intent intent) { intent.putExtra(RETURNING, true); }
    static boolean internal(Intent intent) { return processToken.equals(intent.getStringExtra(LAUNCH_TOKEN)); }

    private static final int NONE = -1;
    private static final LinkedHashMap<Integer, Long> desktops = new LinkedHashMap<>();
    private static int card = NONE;
    private static int returningTask = NONE;
    private static boolean initialized;
    private static boolean checkedForceStop;
    private static boolean wasHidden;

    private DesktopWorkspace() {}

    private static final class Window {
        final AppTask task;
        final boolean desktop;
        final boolean excluded;

        Window(AppTask task, boolean desktop, boolean excluded) {
            this.task = task;
            this.desktop = desktop;
            this.excluded = excluded;
        }

        void exclude(boolean value) {
            if (value == excluded) return;
            try {
                task.setExcludeFromRecents(value);
            } catch (IllegalArgumentException ignored) {
                // The user can remove a task between enumeration and use.
            }
        }

        void remove() {
            try { task.finishAndRemoveTask(); }
            catch (IllegalArgumentException ignored) { /* Already removed by Android. */ }
        }

        boolean bringForward(Activity caller) {
            try {
                // Android retains the original Intent, URI grants and Activity instance state.
                task.moveToFront();
                return true;
            } catch (IllegalArgumentException | SecurityException unavailable) {
                return startInTask(caller);
            }
        }

        boolean startInTask(Activity caller) {
            try {
                ActivityManager.RecentTaskInfo info = task.getTaskInfo();
                if (info == null || info.baseIntent == null) return false;
                Intent original = info.baseIntent;
                Intent intent = new Intent(original).setFlags((original.getFlags() & Intent.FLAG_GRANT_READ_URI_PERMISSION)
                        | Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP | Intent.FLAG_ACTIVITY_NO_ANIMATION);
                if (desktop) markReturning(intent);
                task.startActivity(caller, intent, null);
                return true;
            } catch (IllegalArgumentException | SecurityException | android.content.ActivityNotFoundException ignored) {
                return false;
            }
        }
    }

    private static Map<Integer, Window> windows(Context context) {
        Map<Integer, Window> result = new LinkedHashMap<>();
        ActivityManager manager = (ActivityManager) context.getSystemService(Context.ACTIVITY_SERVICE);
        for (AppTask task : manager.getAppTasks()) {
            try {
                ActivityManager.RecentTaskInfo info = task.getTaskInfo();
                if (info == null || info.baseIntent == null || (Build.VERSION.SDK_INT >= 23 && info.numActivities == 0)) continue;
                ComponentName root = info.baseIntent.getComponent();
                if (root == null || !context.getPackageName().equals(root.getPackageName())) continue;
                boolean desktop = RemoteCanvasActivity.class.getName().equals(root.getClassName());
                if (!desktop && !ConnectionGridActivity.class.getName().equals(root.getClassName())) continue;
                int id = Build.VERSION.SDK_INT >= 29 ? info.taskId : info.id;
                if (id >= 0) result.put(id, new Window(task, desktop,
                        (info.baseIntent.getFlags() & Intent.FLAG_ACTIVITY_EXCLUDE_FROM_RECENTS) != 0));
            } catch (IllegalArgumentException ignored) {
                // A removed task no longer belongs to the workspace.
            }
        }
        return result;
    }

    static boolean openFromLauncher(Activity launcher) {
        BackgroundDisconnect.checkDeadline();
        Map<Integer, Window> windows = windows(launcher);
        if (firstLaunchAfterForceStop(launcher)) {
            discard(windows, NONE);
            return false;
        }
        for (var entry : windows.entrySet()) {
            Window window = entry.getValue();
            if (window.excluded) continue;
            // Do not select a different desktop behind the visible card.
            returningTask = window.desktop ? entry.getKey() : NONE;
            if (window.bringForward(launcher)) return true;
            returningTask = NONE;
        }
        // Swiping away the app card can leave hidden tasks alive even after a process restart.
        if (!hasCard(windows(launcher))) discard(windows, NONE);
        return false;
    }

    static boolean hasCard(Context context) {
        return hasCard(windows(context));
    }

    static boolean retryCard(Activity launcher) {
        for (Window window : windows(launcher).values()) {
            if (!window.excluded && window.startInTask(launcher)) return true;
        }
        return false;
    }

    private static boolean hasCard(Map<Integer, Window> windows) {
        for (Window window : windows.values()) if (!window.excluded) return true;
        return false;
    }

    private static boolean firstLaunchAfterForceStop(Context context) {
        if (checkedForceStop || Build.VERSION.SDK_INT < 35) return false;
        checkedForceStop = true;
        ActivityManager manager = (ActivityManager) context.getSystemService(Context.ACTIVITY_SERVICE);
        try {
            for (android.app.ApplicationStartInfo start : manager.getHistoricalProcessStartReasons(1)) {
                if (start.getPid() == android.os.Process.myPid()) return start.wasForceStopped();
            }
        } catch (UnsupportedOperationException | SecurityException ignored) {
            // Retained tasks and their saved state also distinguish a clean launch on older systems.
        }
        return false;
    }

    public static boolean created(Activity activity, Bundle state) {
        BackgroundDisconnect.checkDeadline();
        if (activity.isFinishing()) return false;
        if (state != null && state.getLong(SAVED_GENERATION) != BackgroundDisconnect.generation()) {
            if (activity instanceof RemoteCanvasActivity) {
                activity.finishAndRemoveTask();
                activity.startActivity(new Intent(activity, ConnectionGridActivity.class)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_REORDER_TO_FRONT));
                return false;
            }
            state = null;
        }
        if (initialized) return checkCard(activity, state != null);
        boolean stopped = firstLaunchAfterForceStop(activity);
        boolean history = (activity.getIntent().getFlags() & Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY) != 0;
        Map<Integer, Window> windows = windows(activity);
        Window own = windows.get(activity.getTaskId());
        boolean orphan = state != null && own != null && own.excluded && !hasCard(windows);
        boolean discardedHistory = history && (state == null || stopped);
        if (activity instanceof RemoteCanvasActivity && (orphan || discardedHistory || stopped && state != null)) {
            returnToComputers(activity);
            return false;
        }
        if (stopped || orphan) discard(windows, activity.getTaskId());
        initialized = true;
        if (!stopped && !orphan && state != null) {
            if (own != null && !own.excluded) card = activity.getTaskId();
            retirePreviousWindows(activity, windows, state);
        }
        return true;
    }

    /**
     * A saved task is a checkpoint of the UI, never permission to start another login.
     * The selected window may offer a manual connection. Retire stale hidden tasks
     * without opening them or loading their credentials.
     */
    private static void retirePreviousWindows(Activity activity, Map<Integer, Window> windows, Bundle state) {
        ArrayList<Integer> saved = state.getIntegerArrayList(OPEN_TASKS);
        if (saved == null) return;
        long[] profiles = state.getLongArray(SAVED_PROFILES);
        for (int i = 0; i < saved.size(); i++) {
            int id = saved.get(i);
            Window window = windows.get(id);
            if (id == activity.getTaskId() || window == null || !window.desktop || DesktopSessions.hasTask(id)) continue;
            if (profiles != null && i < profiles.length && profiles[i] > 0) {
                DesktopSessions.interrupted(activity, Long.toString(profiles[i]));
            }
            window.remove();
        }
    }

    static boolean restoring(Activity activity, Bundle state) {
        Intent launch = activity.getIntent();
        return state != null || activity.getTaskId() == returningTask || desktops.containsKey(activity.getTaskId())
                || launch.getBooleanExtra(RETURNING, false)
                || (launch.getFlags() & Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY) != 0
                || (launch.hasExtra(LAUNCH_TOKEN) && !internal(launch));
    }

    static void closeRetainedTask(Context context, int task) {
        desktops.remove(task);
        Map<Integer, Window> tasks = windows(context);
        handOffCard(tasks, task);
        Window window = tasks.get(task);
        if (window != null && window.desktop) window.remove();
    }

    static boolean canKeepTransport(Activity activity) {
        int task = activity.getTaskId();
        return desktops.containsKey(task) && (!activity.isFinishing() || task != card);
    }

    static void registered(Activity desktop, long profile) {
        int id = desktop.getTaskId();
        if (id == returningTask) returningTask = NONE;
        desktops.put(id, profile);
    }

    public static void save(Bundle state) {
        state.putLong(SAVED_GENERATION, BackgroundDisconnect.generation());
        state.putIntegerArrayList(OPEN_TASKS, new ArrayList<>(desktops.keySet()));
        long[] profiles = new long[desktops.size()];
        int i = 0;
        for (long profile : desktops.values()) profiles[i++] = profile;
        state.putLongArray(SAVED_PROFILES, profiles);
    }

    private static void useCard(Map<Integer, Window> windows, int id) {
        Window chosen = windows.get(id);
        if (chosen == null) return;
        chosen.exclude(false);
        for (Map.Entry<Integer, Window> entry : windows.entrySet()) {
            if (entry.getKey() != id) entry.getValue().exclude(true);
        }
        card = id;
    }

    public static void focused(Activity activity) {
        if (activity.isFinishing() || !checkCard(activity, true)) return;
        selectCard(activity);
    }

    private static void selectCard(Activity activity) {
        int id = activity.getTaskId();
        Long profile = desktops.remove(id);
        if (profile != null) desktops.put(id, profile);
        if (card != id) useCard(windows(activity), id);
    }

    public static void resumed(Activity activity) {
        if (activity.isFinishing() || !checkCard(activity, true)) return;
        wasHidden = false;
        returningTask = NONE;
        selectCard(activity);
    }

    static void backgrounded() {
        wasHidden = true;
    }

    static boolean hasDesktops() { return !desktops.isEmpty(); }

    static void disconnectInBackground(Context context) {
        RetainedDesktop.closeAll(com.undatech.remoteClientUi.R.string.fold_log_timeout);
        Map<Integer, Window> tasks = windows(context);
        desktops.clear();
        card = returningTask = NONE;
        wasHidden = false;
        for (Map.Entry<Integer, Window> entry : tasks.entrySet()) {
            if (!entry.getValue().desktop) {
                useCard(tasks, entry.getKey());
                break;
            }
        }
        java.util.Set<Integer> closed = DesktopSessions.closeAllForTimeout();
        for (Map.Entry<Integer, Window> entry : tasks.entrySet()) {
            Window window = entry.getValue();
            if (!window.desktop || closed.contains(entry.getKey())) continue;
            window.remove();
        }
    }

    /** Prefer Computers over revealing another desktop when a connection ends. */
    private static void handOffCard(Map<Integer, Window> tasks, int closing) {
        if (closing != card) return;
        card = NONE;
        for (var entry : tasks.entrySet()) {
            if (entry.getKey() != closing && !entry.getValue().desktop) {
                useCard(tasks, entry.getKey());
                return;
            }
        }
        int last = NONE;
        for (int id : desktops.keySet()) if (id != closing && tasks.containsKey(id)) last = id;
        if (last != NONE) useCard(tasks, last);
    }

    static void closingDesktop(Activity activity) {
        int id = activity.getTaskId();
        if (desktops.remove(id) != null && card == id) handOffCard(windows(activity), id);
    }

    public static void destroyed(Activity activity) {
        if (!activity.isFinishing() || RetainedDesktop.has(activity.getTaskId())) return;
        int id = activity.getTaskId();
        if (id == card) {
            // Android removed the app's visible card, without an in-app disconnect.
            discard(windows(activity), id);
        } else {
            desktops.remove(id);
        }
    }

    public static void dismiss(Activity activity) {
        discard(windows(activity), activity.getTaskId());
        activity.finishAndRemoveTask();
    }

    private static void returnToComputers(Activity activity) {
        dismiss(activity);
        activity.startActivity(new Intent(activity, ConnectionGridActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
    }

    private static boolean checkCard(Activity activity, boolean returning) {
        int id = activity.getTaskId();
        if (card == NONE || card == id) return true;
        Map<Integer, Window> windows = windows(activity);
        if (windows.containsKey(card)) return true;
        if (!wasHidden && !BackgroundDisconnect.isBackground() && !desktops.isEmpty()) {
            // During a desktop switch the old card can vanish before the new window is listed.
            if (windows.containsKey(id)) useCard(windows, id);
            return true;
        }
        // A swipe can remove the card before Android delivers onDestroy to its Activity.
        if (returning && activity instanceof RemoteCanvasActivity && desktops.containsKey(id)) {
            returnToComputers(activity);
            return false;
        }
        // An explicit new window starts a fresh workspace even if old callbacks are still pending.
        discard(windows, id);
        initialized = true;
        return true;
    }

    private static void discard(Map<Integer, Window> windows, int except) {
        RetainedDesktop.closeAll(com.undatech.remoteClientUi.R.string.fold_log_manual);
        desktops.clear();
        card = returningTask = NONE;
        initialized = false;
        wasHidden = false;
        for (Map.Entry<Integer, Window> entry : windows.entrySet()) {
            if (entry.getKey() == except) continue;
            entry.getValue().remove();
        }
    }
}
