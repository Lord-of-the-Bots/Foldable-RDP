package com.iiordanov.bVNC;

import android.content.Context;
import android.content.SharedPreferences;

import com.undatech.remoteClientUi.R;

import org.json.JSONException;
import org.json.JSONObject;

import java.io.IOException;
import java.util.Arrays;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Only user settings are portable. Permissions, live timers and session history stay on this phone. */
final class BackupPreferences {
    private static final String[] TIMERS = {"foldIdleWifi", "foldIdleMobile"};
    private static final String[] TOGGLES = {"localToRemoteClipboardIntegration",
            "remoteToLocalClipboardIntegration", "keepScreenOn"};
    private static final String KEYBOARD = "desktop_keyboard";

    private final Context app;
    private final Map<String, Map<String, Object>> edits = new LinkedHashMap<>();
    private final Map<String, Map<String, Object>> originals = new LinkedHashMap<>();

    BackupPreferences(Context context) {
        app = context.getApplicationContext();
    }

    static JSONObject export(Context context) throws JSONException {
        JSONObject profile = new JSONObject(DesktopControlProfile.export(context));
        SharedPreferences general = context.getSharedPreferences(Constants.generalSettingsTag, 0);
        for (String timer : TIMERS) profile.put(timer, general.getString(timer, "0"));
        for (String toggle : TOGGLES) profile.put(toggle, general.getBoolean(toggle, true));
        return profile;
    }

    void phoneDrive(long newId, boolean enabled) {
        // A missing entry lets PhoneDrive.prepareSaved bind the new route on first use.
        put(PhoneDrive.PROFILES, Long.toString(newId), enabled ? null : "");
    }

    void readProfile(JSONObject profile) throws JSONException, IOException {
        if (profile.getInt("formatVersion") != 1) throw new IOException("Unknown profile version");
        JSONObject screens = profile.getJSONObject("displays");
        if (screens.length() == 0) throw new IOException("Empty display profile");
        Iterator<String> keys = screens.keys();
        while (keys.hasNext()) {
            String key = keys.next();
            if (!key.matches("default|[1-9][0-9]{0,4}x[1-9][0-9]{0,4}"))
                throw new IOException("Invalid display");
            JSONObject screen = screens.getJSONObject(key);
            int scale = screen.getInt("windowsScalePercent");
            int height = screen.getInt("rdpKeyboardRowHeightDp");
            if (scale < 100 || scale > 300 || height < 32 || height > 84)
                throw new IOException("Invalid display settings");
            put(KEYBOARD, "scale_" + key, scale);
            put(KEYBOARD, "rowHeight_" + key, height);
            if (screen.has("touchpadSpeedPercent"))
                put(KEYBOARD, "cursorSpeed_" + key, speed(screen));
        }
        if (profile.has("touchpadSpeedPercent"))
            put(Constants.generalSettingsTag, Constants.touchpadSensitivity, speed(profile));
        if (profile.has("touchpadRightClickHaptic"))
            put(KEYBOARD, DesktopControlProfile.RIGHT_CLICK_HAPTIC, profile.getBoolean("touchpadRightClickHaptic"));
        if (profile.has("keyboardMode")) {
            String mode = profile.getString("keyboardMode");
            if (!"functionKeys".equals(mode) && !"system".equals(mode)) throw new IOException("Invalid keyboard");
            put(RemoteCanvasActivity.class.getName(), "desktopKeyboardMode",
                    "functionKeys".equals(mode) ? RemoteCanvasActivity.FUNCTION_KEYS : RemoteCanvasActivity.SYSTEM_KEYS);
        }
        if (profile.has("inputMode")) {
            String input = DesktopControlProfile.supportedInputMode(app, profile.getString("inputMode"));
            put(ConnectionBean.SESSION_DEFAULTS, ConnectionBean.GEN_FIELD_INPUTMODE, input);
        }
        for (String timer : TIMERS) {
            if (!profile.has(timer)) continue;
            List<String> options = Arrays.asList(app.getResources().getStringArray(R.array.fold_idle_minutes));
            String minutes = profile.getString(timer);
            if (!options.contains(minutes)) throw new IOException("Invalid timer");
            put(Constants.generalSettingsTag, timer, minutes);
        }
        for (String toggle : TOGGLES) {
            if (profile.has(toggle)) put(Constants.generalSettingsTag, toggle, profile.getBoolean(toggle));
        }
    }

    private static int speed(JSONObject values) throws JSONException, IOException {
        int percent = values.getInt("touchpadSpeedPercent");
        if (percent < 20 || percent > 240 || percent % 20 != 0) throw new IOException("Invalid cursor speed");
        return percent / 20 - 1;
    }

    private void put(String group, String key, Object value) {
        edits.computeIfAbsent(group, k -> new LinkedHashMap<>()).put(key, value);
    }

    // SharedPreferences has no multi-file transaction. Keep only the keys this import touches.
    void commit() throws IOException {
        for (Map.Entry<String, Map<String, Object>> entry : edits.entrySet()) {
            SharedPreferences prefs = app.getSharedPreferences(entry.getKey(), 0);
            Map<String, ?> before = prefs.getAll();
            Map<String, Object> old = new LinkedHashMap<>();
            for (String key : entry.getValue().keySet()) old.put(key, before.get(key));
            originals.put(entry.getKey(), old);
            if (!write(prefs, entry.getValue())) throw new IOException("Could not save preferences");
        }
    }

    void rollback() {
        for (Map.Entry<String, Map<String, Object>> entry : originals.entrySet()) {
            write(app.getSharedPreferences(entry.getKey(), 0), entry.getValue());
        }
    }

    private static boolean write(SharedPreferences prefs, Map<String, Object> values) {
        SharedPreferences.Editor editor = prefs.edit();
        for (Map.Entry<String, Object> entry : values.entrySet()) {
            String key = entry.getKey();
            Object value = entry.getValue();
            if (value == null) editor.remove(key);
            else if (value instanceof Integer number) editor.putInt(key, number);
            else if (value instanceof Boolean flag) editor.putBoolean(key, flag);
            else editor.putString(key, (String) value);
        }
        return editor.commit();
    }
}
