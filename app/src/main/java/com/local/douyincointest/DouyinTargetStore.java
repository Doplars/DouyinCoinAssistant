package com.local.douyincointest;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.Process;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Stores which Douyin Lite instance is being automated.
 *
 * System "dual app / app clone" implementations on Xiaomi/HyperOS and many other OEM ROMs keep
 * the SAME package name in a second Android user/profile. Therefore the target is identified by
 * package + userId instead of inventing a second package name.
 *
 * Original and cloned instances intentionally share screen calibration, but scheduler data is
 * separated by userId in TaskScheduleStore.
 */
public final class DouyinTargetStore {
    public static final String PACKAGE_NAME = "com.ss.android.ugc.aweme.lite";

    private static final String PREFS = "douyin_target_v1";
    private static final String KEY_USE_CLONE = "use_clone";
    private static final String KEY_CLONE_USER = "clone_user";
    private static final String KEY_CLONE_LABEL = "clone_label";
    private static final String KEY_CLONE_AVAILABLE = "clone_available";
    private static final String KEY_LAST_SCAN = "last_scan";

    public static final class Detection {
        public final int ownerUserId;
        public final int cloneUserId;
        public final String cloneLabel;
        public final boolean scanSucceeded;

        Detection(int ownerUserId, int cloneUserId, String cloneLabel, boolean scanSucceeded) {
            this.ownerUserId = ownerUserId;
            this.cloneUserId = cloneUserId;
            this.cloneLabel = cloneLabel == null ? "" : cloneLabel;
            this.scanSucceeded = scanSucceeded;
        }

        public boolean hasClone() { return cloneUserId >= 0; }
    }

    private static final class UserCandidate {
        final int userId;
        final String name;
        UserCandidate(int userId, String name) {
            this.userId = userId;
            this.name = name == null ? "" : name.trim();
        }
    }

    private DouyinTargetStore() {}

    private static SharedPreferences prefs(Context c) {
        return c.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    /** Android UID encodes userId as uid / 100000. The helper app normally lives in owner user 0. */
    public static int ownerUserId() {
        try { return Process.myUid() / 100000; }
        catch (Throwable ignored) { return 0; }
    }

    public static boolean isCloneSelected(Context c) {
        return prefs(c).getBoolean(KEY_USE_CLONE, false);
    }

    public static int cachedCloneUserId(Context c) {
        return prefs(c).getInt(KEY_CLONE_USER, -1);
    }

    public static String cachedCloneLabel(Context c) {
        return prefs(c).getString(KEY_CLONE_LABEL, "");
    }

    public static boolean isCloneAvailable(Context c) {
        return cachedCloneUserId(c) >= 0 && prefs(c).getBoolean(KEY_CLONE_AVAILABLE, false);
    }

    public static int selectedUserId(Context c) {
        if (!isCloneSelected(c)) return ownerUserId();
        return cachedCloneUserId(c);
    }

    public static boolean selectedTargetAvailable(Context c) {
        return !isCloneSelected(c) || isCloneAvailable(c);
    }

    public static String selectedProfileKey(Context c) {
        int uid = selectedUserId(c);
        return uid < 0 ? "clone_missing" : "u" + uid;
    }

    public static String selectedLabel(Context c) {
        if (!isCloneSelected(c)) return "原版";
        int id = cachedCloneUserId(c);
        String name = cachedCloneLabel(c);
        if (id < 0) return "双开（未检测到）";
        if (!prefs(c).getBoolean(KEY_CLONE_AVAILABLE, false)) return "双开（当前不可用）";
        return name.isEmpty() ? "双开" : "双开 · " + name;
    }

    public static boolean selectOriginal(Context c) {
        prefs(c).edit().putBoolean(KEY_USE_CLONE, false).apply();
        return true;
    }

    public static boolean selectClone(Context c) {
        if (!isCloneAvailable(c)) return false;
        prefs(c).edit().putBoolean(KEY_USE_CLONE, true).apply();
        return true;
    }

    public static long lastScanAt(Context c) {
        return prefs(c).getLong(KEY_LAST_SCAN, 0L);
    }

    /**
     * Detect the second system user/profile that also has Douyin Lite installed.
     * No clone is a perfectly valid result. If the shell query itself fails, cached information is
     * preserved rather than falsely deleting a previously discovered clone profile.
     */
    public static synchronized Detection detect(Context c) {
        int owner = ownerUserId();
        if (!ShizukuShell.hasPermission()) {
            return new Detection(owner, cachedCloneUserId(c), cachedCloneLabel(c), false);
        }

        ShizukuShell.Result usersResult = ShizukuShell.exec("pm list users");
        if (!usersResult.ok() || usersResult.output.trim().isEmpty()) {
            return new Detection(owner, cachedCloneUserId(c), cachedCloneLabel(c), false);
        }

        ArrayList<UserCandidate> users = new ArrayList<>();
        Matcher m = Pattern.compile("UserInfo\\{(\\d+):([^:}]*)").matcher(usersResult.output);
        while (m.find()) {
            try {
                int id = Integer.parseInt(m.group(1));
                if (id != owner) users.add(new UserCandidate(id, m.group(2)));
            } catch (Throwable ignored) {}
        }

        // Prefer profiles whose OEM name clearly indicates a cloned/dual space. Otherwise use the
        // first non-owner user that really contains the exact Douyin Lite package.
        users.sort(Comparator.comparingInt(u -> cloneNameScore(u.name)));
        UserCandidate found = null;
        boolean hadPackageQuery = false;
        for (UserCandidate u : users) {
            ShizukuShell.Result packages = ShizukuShell.exec(
                    "pm list packages --user " + u.userId + " " + PACKAGE_NAME);
            if (!packages.ok()) continue;
            hadPackageQuery = true;
            if (containsExactPackage(packages.output)) {
                found = u;
                break;
            }
        }

        SharedPreferences.Editor e = prefs(c).edit().putLong(KEY_LAST_SCAN, System.currentTimeMillis());
        if (found != null) {
            e.putInt(KEY_CLONE_USER, found.userId)
                    .putString(KEY_CLONE_LABEL, found.name)
                    .putBoolean(KEY_CLONE_AVAILABLE, true)
                    .apply();
            return new Detection(owner, found.userId, found.name, true);
        }

        // A successful scan that cannot see the clone marks it unavailable, but does NOT silently
        // switch a previously selected clone to the owner app. This prevents an OEM profile that is
        // temporarily locked/unavailable from causing automation to run against the wrong account.
        // The cached userId and its independent scheduler data are retained for later recovery.
        if (hadPackageQuery || users.isEmpty()) {
            e.putBoolean(KEY_CLONE_AVAILABLE, false).apply();
            return new Detection(owner, -1, "", true);
        }

        e.apply();
        return new Detection(owner, cachedCloneUserId(c), cachedCloneLabel(c), false);
    }

    private static boolean containsExactPackage(String output) {
        if (output == null) return false;
        for (String line : output.split("\\r?\\n")) {
            if (("package:" + PACKAGE_NAME).equals(line.trim())) return true;
        }
        return false;
    }

    /** Smaller score = more likely to be the OEM's app-clone profile. */
    private static int cloneNameScore(String name) {
        String n = name == null ? "" : name.toLowerCase(Locale.ROOT);
        if (n.contains("xspace") || n.contains("clone") || n.contains("dual")
                || n.contains("分身") || n.contains("双开") || n.contains("应用分身")) return 0;
        if (n.contains("space") || n.contains("parallel")) return 1;
        return 5;
    }
}
