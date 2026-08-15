package com.local.douyincointest;

import android.content.Context;

/** 保存顶部悬浮状态条开关。 */
public final class OverlaySettings {
    private static final String PREFS = "ui_settings_v2";
    private static final String KEY = "top_status_overlay";

    private OverlaySettings() {}

    public static boolean isEnabled(Context context) {
        return context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(KEY, false);
    }

    public static void setEnabled(Context context, boolean enabled) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putBoolean(KEY, enabled).apply();
    }
}
