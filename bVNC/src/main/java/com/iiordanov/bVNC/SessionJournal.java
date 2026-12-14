package com.iiordanov.bVNC;

import android.app.ActivityManager;
import android.app.ApplicationExitInfo;
import android.content.Context;
import android.content.SharedPreferences;
import android.os.Build;
import com.undatech.remoteClientUi.R;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

/** A shared history for all desktop tasks. Writers run on the main thread. */
public final class SessionJournal {
    private static final String HISTORY = "history";
    private static final String CLEARED_AT = "cleared_at";
    private static final String ACTIVE = "active.";
    private static final int MAX_CHARS = 64 * 1024;
    private final Context context;
    private final SharedPreferences prefs;
    private String slot;
    private String endpoint;
    private boolean finished;

    SessionJournal(Context context, int task, String endpoint) {
        this.context = context.getApplicationContext();
        prefs = preferences(context);
        slot = ACTIVE + task;
        this.endpoint = endpoint;
    }

    private static SharedPreferences preferences(Context c) {
        return c.getSharedPreferences("fold_session_journal", Context.MODE_PRIVATE);
    }

    static String endpoint(Context c, String host, int port) {
        host = host == null ? "" : host.trim();
        if (host.startsWith("\\\\")) host = host.substring(2);
        if (host.length() > 300 || !host.matches("[\\p{L}\\p{N}._:%\\[\\]-]+")) return c.getString(R.string.fold_log_unknown_address);
        if (host.startsWith("[") && host.contains("]:")) return host;
        int colon = host.indexOf(':');
        if (colon >= 0 && colon == host.lastIndexOf(':')) return host;
        if (colon >= 0 && !host.startsWith("[")) host = "[" + host + "]";
        return host + ":" + (port > 0 ? port : 3389);
    }

    public static String read(Context context) {
        SharedPreferences prefs = preferences(context);
        String history = prefs.getString(HISTORY, "");
        String header = (history.isEmpty() ? "" : history + "\n") + context.getString(R.string.fold_android_exits) + "\n";
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R)
            return header + context.getString(R.string.fold_exits_old_android);
        StringBuilder exits = new StringBuilder();
        try {
            ActivityManager manager = context.getSystemService(ActivityManager.class);
            if (manager == null) return header + context.getString(R.string.fold_exits_unavailable);
            var records = manager.getHistoricalProcessExitReasons(context.getPackageName(), 0, 32);
            long clearedAt = prefs.getLong(CLEARED_AT, 0);
            boolean beforeClear = false;
            var time = new SimpleDateFormat("yyyy-MM-dd HH:mm:ss Z", Locale.ROOT);
            String[] reasons = context.getResources().getStringArray(R.array.fold_android_exit_reasons);
            // Android returns the most recent record first.
            for (int i = records.size() - 1; i >= 0; i--) {
                var exit = records.get(i);
                if (!context.getApplicationInfo().processName.equals(exit.getProcessName())) continue;
                if (exit.getTimestamp() <= clearedAt) {
                    beforeClear = true;
                    continue;
                }
                int reason = exit.getReason();
                String label = reason >= 0 && reason < reasons.length ? reasons[reason]
                        : context.getString(R.string.fold_exit_reason_code, reason);
                exits.append(time.format(new Date(exit.getTimestamp()))).append("  ").append(label);
                if (reason == ApplicationExitInfo.REASON_SIGNALED || reason == ApplicationExitInfo.REASON_EXIT_SELF)
                    exits.append(" (").append(exit.getStatus()).append(')');
                exits.append('\n');
            }
            if (exits.length() == 0) return header + context.getString(beforeClear
                    ? R.string.fold_exits_after_clear : R.string.fold_exits_empty);
        } catch (RuntimeException unavailable) {
            return header + context.getString(R.string.fold_exits_unavailable)
                    + " (" + unavailable.getClass().getSimpleName() + ")";
        }
        return header + exits;
    }

    public static void clear(Context context) {
        preferences(context).edit().remove(HISTORY).putLong(CLEARED_AT, System.currentTimeMillis()).apply();
    }

    static void processStarted(Context context) {
        SharedPreferences prefs = preferences(context);
        for (var item : prefs.getAll().entrySet()) {
            if (item.getKey().startsWith(ACTIVE) && item.getValue() instanceof String address)
                append(prefs, prefs.edit().remove(item.getKey()), address, context.getString(R.string.fold_log_process));
        }
    }

    void resumedIn(int task) {
        String previous = slot;
        slot = ACTIVE + task;
        if (!previous.equals(slot)) prefs.edit().remove(previous).putString(slot, endpoint).apply();
        event(R.string.fold_log_attached, 0, false);
    }

    void begin(boolean retry) {
        finished = false;
        event(retry ? R.string.fold_log_retry : R.string.fold_log_start, 0, false);
    }

    void setEndpoint(String address) {
        if (!finished && !endpoint.equals(address)) {
            endpoint = address;
            event(R.string.fold_log_document_target, 0, false);
        }
    }

    void event(int reason, long codes, boolean last) {
        event(reason, codes, last, 0);
    }

    static int serverReason(long codes) {
        int server = (int)(codes >>> 32);
        int library = (int)codes;
        // FreeRDP can deliver the server reason only as a class-1 last error.
        if (server == 0 && (library >>> 16) == 1) server = library & 0xffff;
        return switch (server) {
            case 1 -> R.string.fold_log_server_disconnect;
            case 2, 12 -> R.string.fold_log_server_logoff;
            case 3 -> R.string.fold_log_server_idle;
            case 4 -> R.string.fold_log_server_limit;
            case 5 -> R.string.fold_log_replaced;
            case 11 -> R.string.fold_log_server_user;
            default -> 0;
        };
    }

    void event(int reason, long codes, boolean last, int visibility) {
        if (finished) return;
        String message = context.getString(reason);
        int server = (int)(codes >>> 32);
        int detail = serverReason(codes);
        if (detail != 0) message += " · " + context.getString(detail);
        if (server != 0) message += String.format(Locale.ROOT, " · RDP 0x%08X", server);
        if ((int)codes != 0) message += String.format(Locale.ROOT, " · FreeRDP 0x%08X", (int)codes);
        if (codes == 0 && (reason == R.string.fold_log_disconnected || reason == R.string.fold_log_connect_failed
                || reason == R.string.fold_log_network))
            message += " · " + context.getString(R.string.fold_log_no_code);
        if (visibility != 0) message += " · " + context.getString(visibility);
        SharedPreferences.Editor edit = prefs.edit();
        if (last) edit.remove(slot); else edit.putString(slot, endpoint);
        append(prefs, edit, endpoint, message);
        finished = last;
    }

    private static void append(SharedPreferences prefs, SharedPreferences.Editor edit, String endpoint, String message) {
        String time = new SimpleDateFormat("yyyy-MM-dd HH:mm:ss Z", Locale.ROOT).format(new Date());
        String history = prefs.getString(HISTORY, "") + time + "  " + endpoint + "  " + message.replace('\n', ' ') + "\n";
        if (history.length() > MAX_CHARS) history = history.substring(history.indexOf('\n', history.length() - MAX_CHARS) + 1);
        edit.putString(HISTORY, history).apply();
    }
}
