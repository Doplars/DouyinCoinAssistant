package com.local.douyincointest;

import java.text.SimpleDateFormat;
import java.util.ArrayDeque;
import java.util.Date;
import java.util.Locale;

public final class AppState {
    private static final Object LOCK = new Object();
    private static final ArrayDeque<String> LOGS = new ArrayDeque<>();
    private static long LOG_VERSION = 0L;

    public static volatile boolean running = false;
    public static volatile boolean schedulerRunning = false;
    public static volatile String status = "等待开始";
    public static volatile String currentTask = "";
    public static volatile String queueShort = "队列未初始化";

    private AppState() {}

    public static void log(String text) {
        String ts = new SimpleDateFormat("HH:mm:ss", Locale.getDefault()).format(new Date());
        synchronized (LOCK) {
            LOGS.addLast(ts + "  " + text);
            while (LOGS.size() > 1800) LOGS.removeFirst();
            LOG_VERSION++;
        }
    }

    public static void clearLogs() {
        synchronized (LOCK) {
            LOGS.clear();
            LOG_VERSION++;
        }
        log("日志已清空");
    }

    public static long logsVersion() {
        synchronized (LOCK) { return LOG_VERSION; }
    }

    public static String logs() {
        StringBuilder sb = new StringBuilder();
        synchronized (LOCK) {
            for (String s : LOGS) sb.append(s).append('\n');
        }
        return sb.toString();
    }

    public static String displayStatus() {
        String task = currentTask == null || currentTask.isEmpty() ? "" : " · " + currentTask;
        String mode = schedulerRunning ? "自动调度" : "单项测试";
        return "状态：" + status + task + (running || schedulerRunning ? "（" + mode + "运行中）" : "");
    }

    public static String overlayStatus() {
        String task = currentTask == null || currentTask.isEmpty() ? status : currentTask + " · " + status;
        if (schedulerRunning && queueShort != null && !queueShort.isEmpty()) return task + " | " + queueShort;
        return task;
    }
}
