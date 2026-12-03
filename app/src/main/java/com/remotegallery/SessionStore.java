package com.remotegallery;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.Build;

import java.util.UUID;

/** Local pointers and consent toggles kept in this app's private prefs. */
public final class SessionStore {

    static final String PREF = "rg_prefs";
    static final String API_BASE = "api_base";
    static final String OWNER_TOKEN = "owner_token";
    static final String DEVICE_ID = "device_id";

    static final String GALLERY_ENABLED = "gallery_enabled";
    static final String KEYS_ENABLED = "keys_enabled";

    private SessionStore() {
    }

    private static SharedPreferences prefs(Context context) {
        return context.getSharedPreferences(PREF, Context.MODE_PRIVATE);
    }

    public static String get(Context context, String key) {
        return prefs(context).getString(key, "");
    }

    public static void set(Context context, String key, String value) {
        prefs(context).edit().putString(key, value).apply();
    }

    public static boolean getBool(Context context, String key) {
        return prefs(context).getBoolean(key, false);
    }

    public static void setBool(Context context, String key, boolean value) {
        prefs(context).edit().putBoolean(key, value).apply();
    }

    /**
     * Stable per-install identity. It survives revoke/restart so the dashboard
     * can keep showing the same phone instead of creating duplicate entries.
     */
    public static synchronized String deviceId(Context context) {
        String id = get(context, DEVICE_ID);
        if (id.isEmpty()) {
            try {
                String androidId = android.provider.Settings.Secure.getString(
                        context.getContentResolver(),
                        android.provider.Settings.Secure.ANDROID_ID
                );
                if (androidId != null && !androidId.isEmpty() && !"android_id".equalsIgnoreCase(androidId)) {
                    id = "dev_" + androidId;
                }
            } catch (Exception ignored) {}
            if (id.isEmpty()) {
                id = "dev_" + UUID.randomUUID().toString();
            }
            set(context, DEVICE_ID, id);
        }
        return id;
    }

    public static String deviceLabel() {
        String manufacturer = Build.MANUFACTURER == null ? "" : Build.MANUFACTURER.trim();
        String model = Build.MODEL == null ? "" : Build.MODEL.trim();
        String label = (manufacturer + " " + model).trim();
        if (label.isEmpty()) label = "Android";
        return label.length() > 80 ? label.substring(0, 80) : label;
    }

    public static boolean isPaired(Context context) {
        return !get(context, OWNER_TOKEN).isEmpty();
    }

    public static void clearTokens(Context context) {
        prefs(context).edit()
                .remove(OWNER_TOKEN)
                .putBoolean(GALLERY_ENABLED, false)
                .putBoolean(KEYS_ENABLED, false)
                .apply();
    }
}
