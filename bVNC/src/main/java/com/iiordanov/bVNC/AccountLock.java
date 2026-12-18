package com.iiordanov.bVNC;

import android.content.Context;
import com.undatech.opaque.Connection;
import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.UUID;

final class AccountLock {
    // FREERDP_ERROR_CONNECT_ACCOUNT_LOCKED_OUT
    private static final int LOCKED = 0x00020018;
    private static final String STORE = "rdp_account_lock";

    static boolean report(Context context, Connection profile, long codes) {
        if ((int)codes != LOCKED) return false;
        context.getSharedPreferences(STORE, 0).edit().putBoolean(key(profile), true).apply();
        return true;
    }

    static boolean reportRejection(Context context, Connection profile, long codes) {
        // FreeRDP authentication failure, logon failure or incorrect password.
        int error = (int) codes;
        if (error != 0x00020009 && error != 0x00020014 && error != 0x00020015) return false;
        context.getSharedPreferences(STORE, 0).edit().putBoolean("rejected_" + key(profile), true).apply();
        return true;
    }

    static boolean rejected(Context context, Connection profile) {
        return context.getSharedPreferences(STORE, 0).getBoolean("rejected_" + key(profile), false);
    }

    static boolean blocked(Context context, Connection profile) {
        return context.getSharedPreferences(STORE, 0).getBoolean(key(profile), false);
    }

    static void confirmedLogin(Context context, Connection profile) {
        context.getSharedPreferences(STORE, 0).edit().remove(key(profile)).remove("rejected_" + key(profile)).apply();
    }

    private static String key(Connection profile) {
        String user = normalized(profile.getUserName());
        String domain = normalized(profile.getRdpDomain());
        int slash = user.indexOf('\\');
        if (slash >= 0) {
            domain = user.substring(0, slash);
            user = user.substring(slash + 1);
        }
        String authority = !user.contains("@") && (domain.isEmpty() || domain.equals("."))
                ? normalized(profile.getAddress()) : domain;
        String identity = profile.getConnectionConfigFile();
        if (identity == null || identity.isEmpty()) identity = authority + "\n" + user;
        return UUID.nameUUIDFromBytes(identity.getBytes(StandardCharsets.UTF_8)).toString();
    }

    private static String normalized(String value) {
        return value == null ? "" : value.trim().toLowerCase(Locale.ROOT);
    }
}
