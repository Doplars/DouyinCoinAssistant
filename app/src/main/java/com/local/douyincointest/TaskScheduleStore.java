package com.local.douyincointest;

import android.content.Context;
import android.content.SharedPreferences;

import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Date;
import java.util.List;
import java.util.Locale;

/**
 * Persistent task queue with independent original/dual-app timers.
 *
 * nextRunAt uses wall-clock time (System.currentTimeMillis), not elapsedRealtime, so a service
 * restart or an accidental stop does not lose cooldown progress. Clearing app data resets it.
 *
 * Daily tasks are removed for the current day after two failed/retry attempts. When the system
 * calendar date changes, the whole execution list is restored to its initial schedule for the
 * selected original/clone instance.
 */
public final class TaskScheduleStore {
    private static final String PREFS = "scheduler_v2";
    private static final String QUEUE_DATE_KEY = "queue_date";
    private static final long RETRY_MS = 5L * 60_000L;
    private static final int DAILY_MAX_FAILURES = 2;

    public enum Kind { DAILY, COOLDOWN, DAILY_COOLDOWN }

    public enum TaskId {
        SIGN("sign", "签到领金币", Kind.DAILY, 0L, 0L, 0),
        RESERVE("reserve", "天天预约领金币", Kind.DAILY, 0L, 1_000L, 1),
        TREASURE("treasure", "开宝箱", Kind.COOLDOWN, 5L * 60_000L, 2_000L, 2),
        AD("ad", "看广告赚金币", Kind.COOLDOWN, 20L * 60_000L, 3_000L, 3),
        SHOP("shop", "逛街赚钱", Kind.COOLDOWN, 10L * 60_000L, 5_000L, 4),
        CONTINUOUS_VIDEO("continuous_video", "连续看视频", Kind.DAILY_COOLDOWN,
                30L * 60_000L, 30L * 60_000L, 5);

        public final String key;
        public final String title;
        public final Kind kind;
        public final long cooldownMs;
        public final long initialDelayMs;
        public final int priority;

        TaskId(String key, String title, Kind kind, long cooldownMs, long initialDelayMs, int priority) {
            this.key = key;
            this.title = title;
            this.kind = kind;
            this.cooldownMs = cooldownMs;
            this.initialDelayMs = initialDelayMs;
            this.priority = priority;
        }
    }

    public enum Result {
        SUCCESS,
        RETRY_5_MIN,
        STOPPED
    }

    public static final class Entry {
        public final TaskId task;
        public final long nextRunAt;
        public final boolean doneToday;
        public final boolean skippedToday;
        public final int dailyFailures;

        Entry(TaskId task, long nextRunAt, boolean doneToday, boolean skippedToday, int dailyFailures) {
            this.task = task;
            this.nextRunAt = nextRunAt;
            this.doneToday = doneToday;
            this.skippedToday = skippedToday;
            this.dailyFailures = dailyFailures;
        }

        public boolean inactiveToday() { return doneToday || skippedToday; }
        public boolean due(long now) { return !inactiveToday() && nextRunAt <= now; }
    }

    private TaskScheduleStore() {}

    private static SharedPreferences prefs(Context c) {
        // Keep the legacy preference name for the original app so existing timers migrate with zero
        // reset. A system dual-app instance uses the same package in another Android user/profile,
        // so it gets a separate scheduler_v2_uXXX file automatically.
        int selectedUser = DouyinTargetStore.selectedUserId(c);
        int ownerUser = DouyinTargetStore.ownerUserId();
        if (selectedUser < 0 || selectedUser == ownerUser) {
            return c.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        }
        return c.getSharedPreferences(PREFS + "_u" + selectedUser, Context.MODE_PRIVATE);
    }

    public static synchronized void ensureInitialized(Context c) {
        SharedPreferences sp = prefs(c);
        long now = System.currentTimeMillis();
        if (!sp.getBoolean("initialized", false)) {
            SharedPreferences.Editor e = sp.edit().putBoolean("initialized", true);
            writeFreshQueueState(e, now, today());
            e.apply();
            AppState.log("自动任务队列首次初始化：签到0s，领金币1s，开宝箱2s，看广告3s，逛街5s，连续看视频30分钟");
        } else {
            // 兼容旧安装：如果缺少新任务键，只补新键，不改已有任务的 nextRunAt。
            SharedPreferences.Editor e = null;
            for (TaskId task : TaskId.values()) {
                if (!sp.contains(nextKey(task))) {
                    if (e == null) e = sp.edit();
                    e.putLong(nextKey(task), now + task.initialDelayMs);
                    if (task.kind == Kind.DAILY_COOLDOWN) e.putString(cycleDateKey(task), today());
                    AppState.log("任务队列升级：新增“" + task.title + "”，首次执行时间=" + formatRemaining(task.initialDelayMs) + "后");
                }
            }
            if (e != null) e.apply();
        }
        resetDailyIfNeeded(c);
    }

    public static boolean isInitialized(Context c) {
        return prefs(c).getBoolean("initialized", false);
    }

    public static void setAutoEnabled(Context c, boolean enabled) {
        prefs(c).edit().putBoolean("auto_enabled", enabled).apply();
    }

    public static boolean isAutoEnabled(Context c) {
        return prefs(c).getBoolean("auto_enabled", false);
    }

    /**
     * 检测系统自然日期。日期一旦变化，当前所选原版/双开实例的整条执行列表恢复到
     * 首次初始化状态：签到0s、天天预约1s、开宝箱2s、广告3s、逛街5s、连续看视频30分钟。
     */
    public static synchronized void resetDailyIfNeeded(Context c) {
        if (!isInitialized(c)) return;
        SharedPreferences sp = prefs(c);
        // 日期变化发生在某个任务执行途中时，不在中途改写队列；等当前任务清掉
        // running_task 后，下一次调度/界面刷新再完成整表重置。
        if (!sp.getString("running_task", "").isEmpty()) return;
        String currentDate = today();
        String queueDate = sp.getString(QUEUE_DATE_KEY, "");
        if (queueDate.isEmpty()) {
            // 从旧版升级时还没有 queue_date。若旧的每日/连续视频日期明确属于昨天，
            // 直接按新规则整表重置；否则只登记今天，避免升级当天无故清空冷却。
            if (hasLegacyStateFromDifferentDate(sp, currentDate)) {
                SharedPreferences.Editor e = sp.edit();
                writeFreshQueueState(e, System.currentTimeMillis(), currentDate);
                e.apply();
                AppState.log("检测到旧版队列跨日状态：已按v1.1规则重置整个执行列表");
            } else {
                sp.edit().putString(QUEUE_DATE_KEY, currentDate).apply();
            }
            return;
        }
        if (currentDate.equals(queueDate)) return;

        SharedPreferences.Editor e = sp.edit();
        writeFreshQueueState(e, System.currentTimeMillis(), currentDate);
        e.apply();
        AppState.log("检测到系统日期变化（" + queueDate + " → " + currentDate
                + "）：已重置整个执行列表；签到0s / 天天预约1s / 开宝箱2s / 看广告3s / 逛街5s / 连续看视频30分钟");
    }

    /** 手动恢复当前所选原版/双开实例的执行列表到首次初始化状态。 */
    public static synchronized void resetQueueNow(Context c) {
        SharedPreferences sp = prefs(c);
        SharedPreferences.Editor e = sp.edit().putBoolean("initialized", true);
        writeFreshQueueState(e, System.currentTimeMillis(), today());
        e.apply();
    }

    private static void writeFreshQueueState(SharedPreferences.Editor e, long now, String date) {
        e.putString(QUEUE_DATE_KEY, date);
        for (TaskId task : TaskId.values()) {
            e.putLong(nextKey(task), now + task.initialDelayMs);
            e.remove(doneKey(task));
            e.remove(skipKey(task));
            e.remove(failCountKey(task));
            e.remove(failDateKey(task));
            if (task.kind == Kind.DAILY_COOLDOWN) e.putString(cycleDateKey(task), date);
            else e.remove(cycleDateKey(task));
        }
        e.remove("running_task").remove("running_started_at");
    }

    private static boolean hasLegacyStateFromDifferentDate(SharedPreferences sp, String currentDate) {
        for (TaskId task : TaskId.values()) {
            String done = sp.getString(doneKey(task), "");
            String skipped = sp.getString(skipKey(task), "");
            String failDate = sp.getString(failDateKey(task), "");
            String cycleDate = sp.getString(cycleDateKey(task), "");
            if ((!done.isEmpty() && !currentDate.equals(done))
                    || (!skipped.isEmpty() && !currentDate.equals(skipped))
                    || (!failDate.isEmpty() && !currentDate.equals(failDate))
                    || (!cycleDate.isEmpty() && !currentDate.equals(cycleDate))) return true;
        }
        return false;
    }

    /**
     * If the process died while a non-video task was RUNNING, treat that run as a failed attempt.
     * Daily tasks therefore also obey the "two failures then skip today" rule after a crash.
     */
    public static synchronized TaskId recoverInterruptedTask(Context c) {
        if (!isInitialized(c)) return null;
        SharedPreferences sp = prefs(c);
        String key = sp.getString("running_task", "");
        if (key == null || key.isEmpty()) return null;
        TaskId task = fromKey(key);
        SharedPreferences.Editor e = sp.edit().remove("running_task").remove("running_started_at");
        e.apply();
        if (task != null) complete(c, task, Result.RETRY_5_MIN);
        return task;
    }

    public static synchronized void markRunning(Context c, TaskId task) {
        prefs(c).edit()
                .putString("running_task", task.key)
                .putLong("running_started_at", System.currentTimeMillis())
                .apply();
    }

    public static synchronized void clearRunning(Context c) {
        prefs(c).edit().remove("running_task").remove("running_started_at").apply();
    }

    /**
     * Completes one scheduler attempt. Returns true only when a DAILY task has just reached the
     * second failure and has therefore been removed from today's queue.
     */
    public static synchronized boolean complete(Context c, TaskId task, Result result) {
        ensureInitialized(c);
        long now = System.currentTimeMillis();
        SharedPreferences sp = prefs(c);
        SharedPreferences.Editor e = sp.edit().remove("running_task").remove("running_started_at");

        if (result == Result.STOPPED) {
            // Keep the previous nextRunAt. Restarting the scheduler makes an overdue task run
            // immediately, preserving the user's requested timer behavior.
            e.apply();
            return false;
        }

        if (result == Result.RETRY_5_MIN) {
            if (task.kind == Kind.DAILY) {
                int failures = dailyFailureCountInternal(sp, task) + 1;
                e.putString(failDateKey(task), today());
                e.putInt(failCountKey(task), failures);
                if (failures >= DAILY_MAX_FAILURES) {
                    e.putString(skipKey(task), today());
                    e.putLong(nextKey(task), Long.MAX_VALUE);
                    e.apply();
                    return true;
                }
            }
            e.putLong(nextKey(task), now + RETRY_MS).apply();
            return false;
        }

        // Any success clears the task's consecutive/day failure state.
        e.remove(failCountKey(task)).remove(failDateKey(task)).remove(skipKey(task));
        if (task.kind == Kind.DAILY) {
            e.putString(doneKey(task), today());
            e.putLong(nextKey(task), Long.MAX_VALUE).apply();
        } else {
            if (task.kind == Kind.DAILY_COOLDOWN) e.putString(cycleDateKey(task), today());
            e.putLong(nextKey(task), now + task.cooldownMs).apply();
        }
        return false;
    }

    public static synchronized List<Entry> entries(Context c) {
        ensureInitialized(c);
        resetDailyIfNeeded(c);
        SharedPreferences sp = prefs(c);
        String today = today();
        ArrayList<Entry> list = new ArrayList<>();
        for (TaskId task : TaskId.values()) {
            boolean done = task.kind == Kind.DAILY && today.equals(sp.getString(doneKey(task), ""));
            boolean skipped = task.kind == Kind.DAILY && today.equals(sp.getString(skipKey(task), ""));
            int failures = task.kind == Kind.DAILY ? dailyFailureCountInternal(sp, task) : 0;
            long next = sp.getLong(nextKey(task), System.currentTimeMillis() + task.initialDelayMs);
            list.add(new Entry(task, next, done, skipped, failures));
        }
        list.sort(Comparator
                .comparingLong((Entry e) -> e.inactiveToday() ? Long.MAX_VALUE : e.nextRunAt)
                .thenComparingInt(e -> e.task.priority));
        return list;
    }

    public static Entry nextTask(Context c) {
        for (Entry e : entries(c)) if (!e.inactiveToday()) return e;
        return null;
    }

    public static long nextRunAt(Context c, TaskId task) {
        ensureInitialized(c);
        return prefs(c).getLong(nextKey(task), System.currentTimeMillis() + task.initialDelayMs);
    }

    public static int dailyFailureCount(Context c, TaskId task) {
        if (task == null || task.kind != Kind.DAILY) return 0;
        ensureInitialized(c);
        return dailyFailureCountInternal(prefs(c), task);
    }

    public static boolean isSkippedToday(Context c, TaskId task) {
        if (task == null || task.kind != Kind.DAILY) return false;
        return today().equals(prefs(c).getString(skipKey(task), ""));
    }

    public static synchronized void updateAfterManualRunIfInitialized(Context c, TaskId task, Result result) {
        if (!isInitialized(c)) return;
        complete(c, task, result);
    }

    public static String queueSummary(Context c) {
        if (!isInitialized(c)) return "任务队列尚未初始化。点击“启动自动任务”后会自动创建并持久化。";
        long now = System.currentTimeMillis();
        StringBuilder sb = new StringBuilder();
        String running = prefs(c).getString("running_task", "");
        int index = 1;
        for (Entry e : entries(c)) {
            if (e.inactiveToday()) continue;
            sb.append(index++).append(". ").append(e.task.title).append("  ");
            if (e.task.key.equals(running)) sb.append("执行中");
            else if (e.nextRunAt <= now) sb.append("可执行");
            else sb.append(formatRemaining(e.nextRunAt - now));
            if (e.task.kind == Kind.DAILY && e.dailyFailures > 0) {
                sb.append("  失败").append(e.dailyFailures).append("/2");
            }
            sb.append('\n');
        }
        sb.append("今日一次任务：");
        boolean first = true;
        for (Entry e : entries(c)) {
            if (e.task.kind != Kind.DAILY) continue;
            if (!first) sb.append(" / ");
            sb.append(e.task.title);
            if (e.doneToday) sb.append(" ✓");
            else if (e.skippedToday) sb.append(" 已跳过(2次失败)");
            else if (e.dailyFailures > 0) sb.append(" 失败").append(e.dailyFailures).append("/2");
            else sb.append(" 待执行");
            first = false;
        }
        return sb.toString().trim();
    }

    public static String shortNext(Context c) {
        if (!isInitialized(c)) return "队列未初始化";
        Entry e = nextTask(c);
        if (e == null) return "今日可调度任务已完成";
        long remain = e.nextRunAt - System.currentTimeMillis();
        return "下一个：" + e.task.title + " " + (remain <= 0 ? "现在" : formatRemaining(remain));
    }

    public static String formatRemaining(long ms) {
        long total = Math.max(0L, (ms + 999L) / 1000L);
        long h = total / 3600L;
        long m = (total % 3600L) / 60L;
        long s = total % 60L;
        if (h > 0) return String.format(Locale.getDefault(), "%d:%02d:%02d", h, m, s);
        return String.format(Locale.getDefault(), "%02d:%02d", m, s);
    }

    public static TaskId fromKey(String key) {
        if (key == null) return null;
        for (TaskId t : TaskId.values()) if (t.key.equals(key)) return t;
        return null;
    }

    private static int dailyFailureCountInternal(SharedPreferences sp, TaskId task) {
        if (task.kind != Kind.DAILY) return 0;
        if (!today().equals(sp.getString(failDateKey(task), ""))) return 0;
        return Math.max(0, sp.getInt(failCountKey(task), 0));
    }

    private static String nextKey(TaskId t) { return "next_" + t.key; }
    private static String doneKey(TaskId t) { return "done_" + t.key; }
    private static String skipKey(TaskId t) { return "skip_" + t.key; }
    private static String failCountKey(TaskId t) { return "fail_count_" + t.key; }
    private static String failDateKey(TaskId t) { return "fail_date_" + t.key; }
    private static String cycleDateKey(TaskId t) { return "cycle_date_" + t.key; }

    private static String today() {
        return new SimpleDateFormat("yyyy-MM-dd", Locale.getDefault()).format(new Date());
    }
}
