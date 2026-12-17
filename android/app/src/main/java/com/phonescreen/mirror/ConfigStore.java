package com.phonescreen.mirror;

import android.content.Context;
import android.content.SharedPreferences;
import android.text.TextUtils;

final class ConfigStore {
    private static final String NAME = "phonescreen_config";
    private static final String KEY_HOST = "host";
    private static final String KEY_PORT = "port";
    private static final String KEY_TOKEN = "token";

    private ConfigStore() {
    }

    private static SharedPreferences prefs(Context context) {
        return context.getApplicationContext().getSharedPreferences(NAME, Context.MODE_PRIVATE);
    }

    static void save(Context context, String host, String port, String token) {
        prefs(context).edit()
                .putString(KEY_HOST, host)
                .putString(KEY_PORT, port)
                .putString(KEY_TOKEN, token)
                .apply();
    }

    static String getHost(Context context) {
        return prefs(context).getString(KEY_HOST, "");
    }

    static String getPort(Context context) {
        String port = prefs(context).getString(KEY_PORT, "8899");
        return TextUtils.isEmpty(port) ? "8899" : port;
    }

    static String getToken(Context context) {
        return prefs(context).getString(KEY_TOKEN, "");
    }
}
