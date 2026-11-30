package com.remotegallery;

import android.content.Context;
import android.content.SharedPreferences;

/** Local, non-sensitive session pointers. Tokens live only in this app's private prefs. */
public final class SessionStore {

    static final String PREF = "rg_prefs";
    static final String API_BASE = "api_base";
    static final String ROLE = "role";
    static final String SESSION_ID = "session_id";
    static final String VIEWER_TOKEN = "viewer_token";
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
        prefs(context).edit()
                .remove(OWNER_TOKEN)
                .remove(VIEWER_TOKEN)
                .remove(SESSION_ID)
                .remove(ROLE)
                .apply();
    }
}
