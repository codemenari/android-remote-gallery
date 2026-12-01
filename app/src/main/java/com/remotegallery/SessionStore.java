package com.remotegallery;

import android.content.Context;
import android.content.SharedPreferences;

/** Local pointers and consent toggles kept in this app's private prefs. */
public final class SessionStore {

    static final String PREF = "rg_prefs";
    static final String API_BASE = "api_base";
    static final String OWNER_TOKEN = "owner_token";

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
