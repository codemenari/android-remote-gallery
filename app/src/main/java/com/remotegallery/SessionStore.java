package com.remotegallery;

import android.content.Context;
import android.content.SharedPreferences;

/** Local pointers kept in this app's private prefs. No other app can read them. */
public final class SessionStore {

    static final String PREF = "rg_prefs";
    static final String API_BASE = "api_base";
    static final String OWNER_TOKEN = "owner_token";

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

    public static void clearTokens(Context context) {
        prefs(context).edit().remove(OWNER_TOKEN).apply();
    }
}
