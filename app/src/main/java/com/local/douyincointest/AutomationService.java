package com.local.douyincointest;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.ServiceInfo;
import android.graphics.Rect;
import android.os.Build;
import android.os.IBinder;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadLocalRandom;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public class AutomationService extends Service {
    private static final String DY = DouyinTargetStore.PACKAGE_NAME;
    private static final String CHANNEL = "dy_coin_v2";
    private static final int FOREGROUND_ID = 42001;
    private static final String PROFILE_PREFS = "douyin_device_profile";
    private static volatile AutomationService INSTANCE;

    public static final String ACTION_SIGN = "com.local.douyincointest.SIGN";
    public static final String ACTION_VIDEO = "com.local.douyincointest.VIDEO";
    public static final String ACTION_AD = "com.local.douyincointest.AD";
    public static final String ACTION_RESERVE = "com.local.douyincointest.RESERVE";
    public static final String ACTION_TREASURE = "com.local.douyincointest.TREASURE";
    public static final String ACTION_SHOP = "com.local.douyincointest.SHOP";
    public static final String ACTION_CONTINUOUS_VIDEO = "com.local.douyincointest.CONTINUOUS_VIDEO";
    public static final String ACTION_STOP = "com.local.douyincointest.STOP";
    public static final String ACTION_AUTO_START = "com.local.douyincointest.AUTO_START";
    public static final String ACTION_AUTO_STOP = "com.local.douyincointest.AUTO_STOP";
    public static final String ACTION_SYNC_OVERLAY = "com.local.douyincointest.SYNC_OVERLAY";

    private final ExecutorService worker = Executors.newSingleThreadExecutor();
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final Runnable overlayTicker = new Runnable() {
        @Override public void run() {
            refreshQueueState();
            syncOverlayInternal();
            mainHandler.postDelayed(this, 500);
        }
    };

    private volatile boolean stopRequested = false;
    private volatile boolean schedulerStopRequested = false;
    private volatile boolean schedulerLoopActive = false;
    private volatile TaskScheduleStore.Result outcomeHint = TaskScheduleStore.Result.SUCCESS;
    // Snapshot the selected target while a task/scheduler is running. UI switching is blocked
    // during execution, but this also protects against accidental preference changes.
    private volatile int runTargetUserId = -1;
    private OcrEngine ocr;
    private StatusOverlay statusOverlay;

    public static boolean isServiceActive() { return INSTANCE != null; }

    public static void start(Context context, String action) {
        Intent i = new Intent(context, AutomationService.class).setAction(action);
        if (Build.VERSION.SDK_INT >= 26) context.startForegroundService(i); else context.startService(i);
    }

    public static void startAuto(Context context) { start(context, ACTION_AUTO_START); }
    public static void stopAuto(Context context) { start(context, ACTION_AUTO_STOP); }
    public static void requestStop(Context context) { start(context, ACTION_STOP); }

    public static void syncOverlay(Context context) {
        AutomationService s = INSTANCE;
        if (s != null) s.syncOverlayInternal();
    }

    @Override public void onCreate() {
        super.onCreate();
        INSTANCE = this;
        ocr = new OcrEngine();
        statusOverlay = new StatusOverlay(this, () -> stopEverything(true));
        createChannel();
        Notification n = buildNotification("自动调度服务就绪");
        if (Build.VERSION.SDK_INT >= 34) startForeground(FOREGROUND_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE);
        else startForeground(FOREGROUND_ID, n);
        ShizukuShell.prepare();
        mainHandler.removeCallbacks(overlayTicker);
        mainHandler.post(overlayTicker);
    }

    @Override public int onStartCommand(Intent intent, int flags, int startId) {
        String action = intent == null ? null : intent.getAction();

        if (ACTION_AUTO_STOP.equals(action) || ACTION_STOP.equals(action)) {
            stopEverything(true);
            return START_NOT_STICKY;
        }
        if (ACTION_SYNC_OVERLAY.equals(action)) {
            syncOverlayInternal();
            return TaskScheduleStore.isAutoEnabled(this) ? START_STICKY : START_NOT_STICKY;
        }
        if (ACTION_AUTO_START.equals(action)) {
            startScheduler();
            return START_STICKY;
        }

        // Android may restart a sticky foreground service with a null Intent. If automatic mode
        // was enabled before an unexpected process/service stop, resume from persisted timers.
        if (action == null) {
            if (TaskScheduleStore.isAutoEnabled(this)) startScheduler();
            else syncOverlayInternal();
            return TaskScheduleStore.isAutoEnabled(this) ? START_STICKY : START_NOT_STICKY;
        }

        if (schedulerLoopActive || AppState.schedulerRunning) {
            AppState.log("自动任务调度正在运行，单项测试请求已忽略；请先停止自动任务");
            return START_STICKY;
        }
        if (AppState.running) {
            AppState.log("已有任务正在运行：" + AppState.currentTask + "，本次请求已忽略");
            return START_NOT_STICKY;
        }
        startManualTask(action);
        return START_NOT_STICKY;
    }

    private synchronized void startManualTask(String action) {
        if (AppState.running || schedulerLoopActive) return;
        if (!DouyinTargetStore.selectedTargetAvailable(this)) {
            AppState.log("当前选择的是双开抖音，但未检测到可用的双开用户/应用分身；单项任务未启动");
            return;
        }
        runTargetUserId = DouyinTargetStore.selectedUserId(this);
        stopRequested = false;
        schedulerStopRequested = false;
        String name = actionName(action);
        AppState.running = true;
        AppState.currentTask = name;
        AppState.status = "准备中";
        syncOverlayInternal();
        updateNotification(name + "运行中");
        worker.execute(() -> runManualTask(action));
    }

    private void runManualTask(String action) {
        AppState.log("━━━━━━━━━━ 开始单项：" + AppState.currentTask + " · " + targetLabelForRun() + " ━━━━━━━━━━");
        TaskScheduleStore.Result result = TaskScheduleStore.Result.SUCCESS;
        try {
            result = executeAction(action);
            if (!stopRequested && !ACTION_VIDEO.equals(action) && !isDailyHomeResetAction(action)) {
                settleAtTaskListAfterTask("单项任务完成");
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            result = TaskScheduleStore.Result.STOPPED;
            AppState.log("任务线程已中断");
        } catch (Throwable e) {
            result = TaskScheduleStore.Result.RETRY_5_MIN;
            AppState.log("异常结束: " + e.getClass().getSimpleName() + ": " + e.getMessage());
        } finally {
            if (!stopRequested && !schedulerStopRequested && isDailyHomeResetAction(action)) {
                try {
                    finishDailyTaskAtHome(actionName(action) + "结束");
                } catch (Throwable resetError) {
                    AppState.log(actionName(action) + "结束回首页失败: "
                            + resetError.getClass().getSimpleName() + ": " + resetError.getMessage());
                }
            }
            TaskScheduleStore.TaskId taskId = taskIdForAction(action);
            if (taskId != null) TaskScheduleStore.updateAfterManualRunIfInitialized(this, taskId, result);
            AppState.running = false;
            AppState.currentTask = "";
            AppState.status = stopRequested ? "已停止" : "已结束";
            syncOverlayInternal();
            AppState.log("━━━━━━━━━━ 本次单项任务结束 ━━━━━━━━━━");
            updateNotification("等待任务");
            stopRequested = false;
            refreshQueueState();
            runTargetUserId = -1;
            syncOverlayInternal();
            if (!TaskScheduleStore.isAutoEnabled(this)) {
                mainHandler.postDelayed(this::stopSelf, 800);
            }
        }
    }

    private synchronized void startScheduler() {
        if (schedulerLoopActive) {
            AppState.log("自动任务调度已经在运行");
            return;
        }
        if (AppState.running && !AppState.schedulerRunning) {
            AppState.log("当前有单项测试正在运行，请先停止后再启动自动任务");
            return;
        }
        if (!ShizukuShell.hasPermission()) {
            AppState.log("自动任务启动失败：Shizuku 未运行或未授权");
            return;
        }
        if (!DouyinTargetStore.selectedTargetAvailable(this)) {
            AppState.log("自动任务启动失败：当前选择双开抖音，但没有检测到可用的系统双开/应用分身");
            return;
        }
        runTargetUserId = DouyinTargetStore.selectedUserId(this);
        AppState.log("自动任务目标：" + DouyinTargetStore.selectedLabel(this) + " (Android user " + runTargetUserId + ")");

        TaskScheduleStore.ensureInitialized(this);
        TaskScheduleStore.TaskId interrupted = TaskScheduleStore.recoverInterruptedTask(this);
        if (interrupted != null) {
            if (TaskScheduleStore.isSkippedToday(this, interrupted)) {
                AppState.log("检测到上次意外中断的每日任务“" + interrupted.title + "”，该次计为失败且已达到2次，今日从队列移出");
            } else {
                AppState.log("检测到上次意外中断的任务“" + interrupted.title + "”，该次计为失败并按规则延后5分钟重新排队");
            }
        }
        TaskScheduleStore.setAutoEnabled(this, true);
        schedulerStopRequested = false;
        stopRequested = false;
        schedulerLoopActive = true;
        AppState.schedulerRunning = true;
        AppState.running = true;
        AppState.status = "自动调度启动";
        refreshQueueState();
        updateNotification("自动任务调度运行中");
        worker.execute(this::schedulerLoop);
    }

    private void schedulerLoop() {
        AppState.log("━━━━━━━━━━ 自动任务调度开始 ━━━━━━━━━━");
        try {
            while (!schedulerStopRequested && TaskScheduleStore.isAutoEnabled(this)) {
                if (!ShizukuShell.hasPermission()) {
                    AppState.status = "等待 Shizuku";
                    AppState.log("Shizuku 当前不可用，60秒后重试；任务计时器继续按绝对时间运行");
                    sleepScheduler(60_000);
                    continue;
                }

                TaskScheduleStore.resetDailyIfNeeded(this);
                refreshQueueState();
                TaskScheduleStore.Entry next = TaskScheduleStore.nextTask(this);
                if (next == null) {
                    AppState.status = "无待执行任务";
                    sleepScheduler(30_000);
                    continue;
                }

                long now = System.currentTimeMillis();
                if (next.nextRunAt > now) {
                    runIdleVideoUntil(next.nextRunAt, next.task);
                    continue;
                }

                executeScheduledTask(next.task);
                if (schedulerStopRequested) break;

                if (!isDailyHomeResetTask(next.task)) {
                    try {
                        AppState.status = "保持任务列表";
                        settleAtTaskListAfterTask(next.task.title + "结束");
                    } catch (Throwable e) {
                        AppState.log("任务结束后恢复任务列表失败: " + e.getClass().getSimpleName() + ": " + e.getMessage());
                        // 不改写任务结果；下一个任务开始前会由 ensureTaskList() 做页面恢复。
                    }
                }
                refreshQueueState();
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            AppState.log("自动调度线程已中断");
        } catch (Throwable e) {
            AppState.log("自动调度异常: " + e.getClass().getSimpleName() + ": " + e.getMessage());
        } finally {
            schedulerLoopActive = false;
            AppState.schedulerRunning = false;
            AppState.running = false;
            AppState.currentTask = "";
            AppState.status = schedulerStopRequested ? "自动任务已停止" : "自动调度已退出";
            if (schedulerStopRequested) TaskScheduleStore.setAutoEnabled(this, false);
            AppState.log("━━━━━━━━━━ 自动任务调度结束 ━━━━━━━━━━");
            runTargetUserId = -1;
            boolean autoShouldResume = !schedulerStopRequested && TaskScheduleStore.isAutoEnabled(this);
            updateNotification(autoShouldResume ? "自动调度异常，准备恢复" : "自动任务已停止");
            refreshQueueState();
            schedulerStopRequested = false;
            stopRequested = false;
            if (autoShouldResume) {
                mainHandler.postDelayed(() -> {
                    if (!schedulerLoopActive && TaskScheduleStore.isAutoEnabled(this)) {
                        AppState.log("自动调度意外退出，使用已保存计时器自动恢复");
                        startScheduler();
                    }
                }, 5000);
            } else {
                syncOverlayInternal();
                mainHandler.postDelayed(this::stopSelf, 800);
            }
        }
    }

    private void executeScheduledTask(TaskScheduleStore.TaskId task) throws InterruptedException {
        String action = actionForTask(task);
        AppState.currentTask = task.title;
        AppState.status = "执行任务";
        AppState.running = true;
        syncOverlayInternal();
        stopRequested = false;
        outcomeHint = TaskScheduleStore.Result.SUCCESS;
        TaskScheduleStore.markRunning(this, task);
        AppState.log("━━━━━━━━━━ 队列执行：" + task.title + " ━━━━━━━━━━");

        TaskScheduleStore.Result result;
        try {
            result = executeAction(action);
        } catch (InterruptedException e) {
            throw e;
        } catch (Throwable e) {
            result = TaskScheduleStore.Result.RETRY_5_MIN;
            AppState.log(task.title + "执行失败: " + e.getClass().getSimpleName() + ": " + e.getMessage());
        }

        if (schedulerStopRequested || stopRequested) result = TaskScheduleStore.Result.STOPPED;

        if (result != TaskScheduleStore.Result.STOPPED && isDailyHomeResetTask(task)) {
            try {
                finishDailyTaskAtHome(task.title + "结束");
            } catch (Throwable resetError) {
                AppState.log(task.title + "结束回首页失败: "
                        + resetError.getClass().getSimpleName() + ": " + resetError.getMessage());
                // 回首页只是每日任务的收尾动作，不覆盖任务本身已经得到的成功/失败结果。
            }
        }

        boolean skippedDaily = TaskScheduleStore.complete(this, task, result);
        TaskScheduleStore.clearRunning(this);

        if (result == TaskScheduleStore.Result.SUCCESS) {
            if (task.kind == TaskScheduleStore.Kind.DAILY) AppState.log(task.title + "完成：今日从队列移除");
            else AppState.log(task.title + "完成：从任务结束时开始冷却 " + TaskScheduleStore.formatRemaining(task.cooldownMs));
        } else if (result == TaskScheduleStore.Result.RETRY_5_MIN) {
            if (skippedDaily) {
                AppState.log(task.title + "今日已连续失败2次：按规则从今日执行列表移出，明天自动重新加入");
            } else if (task.kind == TaskScheduleStore.Kind.DAILY) {
                AppState.log(task.title + "本次失败：今日失败次数 " + TaskScheduleStore.dailyFailureCount(this, task) + "/2，+5分钟后再试");
            } else {
                AppState.log(task.title + "当前仍在倒计时或执行失败：按规则 +5分钟重新排队");
            }
        } else {
            AppState.log(task.title + "被停止：保留原有排队时间，重新启动自动任务后继续");
        }
        AppState.log("━━━━━━━━━━ 队列任务结束：" + task.title + " ━━━━━━━━━━");
        AppState.currentTask = "";
        AppState.status = "更新队列";
        syncOverlayInternal();
        refreshQueueState();
    }

    private TaskScheduleStore.Result executeAction(String action) throws Exception {
        if (!ShizukuShell.hasPermission()) throw new IllegalStateException("Shizuku 未运行或未授权");
        ShizukuShell.prepare();
        outcomeHint = TaskScheduleStore.Result.SUCCESS;
        if (ACTION_SIGN.equals(action)) runSignIn();
        else if (ACTION_VIDEO.equals(action)) runVideo();
        else if (ACTION_AD.equals(action)) runAd();
        else if (ACTION_RESERVE.equals(action)) runReserveCoin();
        else if (ACTION_TREASURE.equals(action)) runTreasure();
        else if (ACTION_SHOP.equals(action)) runShopping();
        else if (ACTION_CONTINUOUS_VIDEO.equals(action)) runContinuousVideoReward();
        else throw new IllegalArgumentException("未知任务 action=" + action);
        if (stopRequested || schedulerStopRequested) return TaskScheduleStore.Result.STOPPED;
        return outcomeHint;
    }

    /**
     * Idle task: only starts when every money task is cooling down. It can be preempted at the
     * next task's absolute nextRunAt, but normal money tasks are never preempted by the scheduler.
     */
    private void runIdleVideoUntil(long deadlineWallClock, TaskScheduleStore.TaskId nextTask) throws Exception {
        if (schedulerStopRequested) return;
        AppState.currentTask = "自动刷视频";
        AppState.status = "等待 " + nextTask.title + " 冷却";
        syncOverlayInternal();
        refreshQueueState();
        long initialRemain = deadlineWallClock - System.currentTimeMillis();
        if (initialRemain <= 8_000L) {
            AppState.log("距离“" + nextTask.title + "”仅剩 " + TaskScheduleStore.formatRemaining(initialRemain)
                    + "，不再启动视频导航，直接短暂等待");
            sleepScheduler(Math.max(0L, initialRemain));
            AppState.currentTask = "";
            syncOverlayInternal();
            return;
        }
        AppState.log("所有赚钱任务均在冷却：开始刷视频填充空闲时间，直到“" + nextTask.title + "”到期");

        launchDouyinAndWait();
        prepareHomeForVideo();
        navigateToVideoFeed();
        int swipes = 0;
        while (!schedulerStopRequested && TaskScheduleStore.isAutoEnabled(this)
                && System.currentTimeMillis() < deadlineWallClock) {
            // Pure time check only (no OCR): this also catches a new daily task becoming READY at
            // date rollover while we are filling cooldown time with videos.
            TaskScheduleStore.Entry latest = TaskScheduleStore.nextTask(this);
            long nowWall = System.currentTimeMillis();
            if (latest != null && latest.nextRunAt <= nowWall
                    && (latest.task != nextTask || latest.nextRunAt < deadlineWallClock)) {
                AppState.log("刷视频期间出现更早到期任务“" + latest.task.title + "”，立即结束空闲任务切换队列");
                break;
            }
            long remain = deadlineWallClock - nowWall;
            if (remain <= 0) break;
            long randomWait = ThreadLocalRandom.current().nextLong(4000, 7001);
            long wait = Math.min(randomWait, remain);
            AppState.status = "刷视频 · " + TaskScheduleStore.formatRemaining(remain) + "后切换";
            sleepScheduler(wait);
            if (schedulerStopRequested || System.currentTimeMillis() >= deadlineWallClock) break;
            if (!isTargetForeground()) {
                // The overlay removes the need to switch back to this app. If another page/app
                // temporarily owns focus, just wait and let the next loop recover near deadline.
                AppState.status = "刷视频暂停：等待抖音前台";
                continue;
            }
            int[] size = screenSize();
            int xJitter = Math.max(8, Math.round(size[0] * 0.035f));
            int x = size[0]/2 + ThreadLocalRandom.current().nextInt(-xJitter, xJitter+1);
            int y1 = Math.round(size[1] * (0.76f + ThreadLocalRandom.current().nextFloat()*0.06f));
            int y2 = Math.round(size[1] * (0.24f + ThreadLocalRandom.current().nextFloat()*0.07f));
            int duration = ThreadLocalRandom.current().nextInt(280, 481);
            shellSwipe(x, y1, x, y2, duration);
            swipes++;
            if (swipes == 1 || swipes % 10 == 0) AppState.log("空闲刷视频已滑 " + swipes + " 条；到期任务=" + nextTask.title);
            sleepScheduler(500);
        }
        AppState.log("“" + nextTask.title + "”已到执行时间：停止刷视频，切换到队列任务");
        AppState.currentTask = "";
        AppState.status = "切换任务";
        syncOverlayInternal();
    }

    private void stopEverything(boolean disableAuto) {
        if (disableAuto) TaskScheduleStore.setAutoEnabled(this, false);
        schedulerStopRequested = true;
        stopRequested = true;
        AppState.log("收到停止请求：自动调度与当前任务将停止；已保存的任务计时器不会清空");
        AppState.status = "正在停止";
        refreshQueueState();
    }

    private void refreshQueueState() {
        try {
            AppState.queueShort = TaskScheduleStore.shortNext(this);
        } catch (Throwable ignored) {
            AppState.queueShort = "队列未初始化";
        }
    }

    private void syncOverlayInternal() {
        if (statusOverlay == null) return;
        mainHandler.post(() -> {
            if (statusOverlay == null) return;
            String current = AppState.currentTask == null ? "" : AppState.currentTask.trim();
            boolean manualTaskActive = AppState.running && !current.isEmpty() && !AppState.schedulerRunning;
            boolean schedulerActive = AppState.schedulerRunning && TaskScheduleStore.isAutoEnabled(this);
            boolean shouldShow = schedulerActive || manualTaskActive;
            if (shouldShow && android.provider.Settings.canDrawOverlays(this)) {
                if (!statusOverlay.isAttached()) statusOverlay.show();
                statusOverlay.update();
            } else {
                // 单项测试仍然“任务开始显示、结束关闭”；自动调度则在整个调度生命周期内保持，
                // 任务之间只更新成“准备下一任务/恢复页面”，不再一闪一灭。
                statusOverlay.hide();
                if (!AppState.running && !AppState.schedulerRunning && !TaskScheduleStore.isAutoEnabled(this)) stopSelf();
            }
        });
    }

    private String actionName(String action) {
        return ACTION_SIGN.equals(action) ? "签到领金币"
                : ACTION_VIDEO.equals(action) ? "自动刷视频"
                : ACTION_AD.equals(action) ? "观看广告"
                : ACTION_RESERVE.equals(action) ? "天天预约领金币"
                : ACTION_TREASURE.equals(action) ? "开宝箱"
                : ACTION_SHOP.equals(action) ? "逛街赚钱"
                : ACTION_CONTINUOUS_VIDEO.equals(action) ? "连续看视频" : "未知任务";
    }

    private String actionForTask(TaskScheduleStore.TaskId task) {
        switch (task) {
            case SIGN: return ACTION_SIGN;
            case RESERVE: return ACTION_RESERVE;
            case TREASURE: return ACTION_TREASURE;
            case AD: return ACTION_AD;
            case SHOP: return ACTION_SHOP;
            case CONTINUOUS_VIDEO: return ACTION_CONTINUOUS_VIDEO;
            default: throw new IllegalArgumentException("unknown task " + task);
        }
    }

    private TaskScheduleStore.TaskId taskIdForAction(String action) {
        if (ACTION_SIGN.equals(action)) return TaskScheduleStore.TaskId.SIGN;
        if (ACTION_RESERVE.equals(action)) return TaskScheduleStore.TaskId.RESERVE;
        if (ACTION_TREASURE.equals(action)) return TaskScheduleStore.TaskId.TREASURE;
        if (ACTION_AD.equals(action)) return TaskScheduleStore.TaskId.AD;
        if (ACTION_SHOP.equals(action)) return TaskScheduleStore.TaskId.SHOP;
        if (ACTION_CONTINUOUS_VIDEO.equals(action)) return TaskScheduleStore.TaskId.CONTINUOUS_VIDEO;
        return null;
    }

    private void sleepScheduler(long ms) throws InterruptedException {
        long end = SystemClock.elapsedRealtime() + Math.max(0, ms);
        while (!schedulerStopRequested && SystemClock.elapsedRealtime() < end) {
            Thread.sleep(Math.min(250, Math.max(1, end - SystemClock.elapsedRealtime())));
        }
    }

    // -------------------- 任务1：签到（v1.1：支持“连续签到赚大钱”动态视频时长） --------------------
    private void runSignIn() throws Exception {
        AppState.status = "进入签到任务";
        launchDouyinAndWait();

        // 签到流程必须保留“连续签到赚大钱”弹窗：它不是干扰弹窗，而是任务状态机的一部分。
        // 因此进入赚钱页时只对该弹窗做透传，不调用通用弹窗关闭器。
        OcrEngine.Snapshot task = ensureTaskList(true);
        OcrEngine.Snapshot full = ocr.captureFull();
        if (looksLikeContinuousSignPopup(full)) {
            AppState.log("签到任务开始时已存在“连续签到赚大钱”弹窗，直接进入签到状态机，不关闭弹窗");
            runContinuousSignFlow(full);
            return;
        }

        task = normalizeTaskListToTop("签到任务");
        full = ocr.captureFull();
        if (looksLikeContinuousSignPopup(full)) {
            AppState.log("签到任务列表归一化后检测到“连续签到赚大钱”弹窗，直接进入签到状态机");
            runContinuousSignFlow(full);
            return;
        }
        dumpUseful("签到任务页", task);

        SignSearchResult found = findSignTaskTargetScrolling(task, 10);
        if (found.completed) {
            AppState.log("签到任务检测到“明日签到/去查看”等已完成状态，今日签到结束");
            return;
        }
        if (found.target == null) {
            // 搜索过程中弹窗可能延迟出现，最后再检查一次；避免明明已经弹出签到卡片却被当成任务不存在。
            full = ocr.captureFull();
            if (looksLikeContinuousSignPopup(full)) {
                AppState.log("签到任务行未找到，但检测到“连续签到赚大钱”弹窗，直接进入签到状态机");
                runContinuousSignFlow(full);
                return;
            }
            AppState.log("签到任务已向下搜索10次仍未找到完整任务行；按规则视为今天已完成，不再返回首页重试");
            return;
        }

        TaskTarget target = found.target;
        AppState.log("签到匹配: title=" + target.title.text + " button=" + target.button.text
                + " tap=(" + target.button.cx() + "," + target.button.cy() + ")");
        shellTap(target.button.cx(), target.button.cy());
        sleep(1200);
        ensureDouyinForeground("签到点击后");

        // 点击“去签到”后的前几秒禁止通用自动关弹窗，优先等待签到专属弹窗出现。
        for (int i=1; i<=6 && !stopRequested; i++) {
            OcrEngine.Snapshot after = ocr.captureFull();
            if (looksLikeContinuousSignPopup(after)) {
                AppState.log("签到点击后出现“连续签到赚大钱”弹窗；暂停通用弹窗关闭，进入签到视频/领取流程");
                runContinuousSignFlow(after);
                return;
            }
            if (looksLikeTaskList(after)) {
                SignSearchResult verify = findSignTaskTarget(after);
                if (verify.target == null || verify.completed) {
                    AppState.log("签到后已回赚钱任务列表，‘去签到’入口不再可执行，按成功处理");
                    return;
                }
            }
            sleep(650);
        }

        // 未出现连续签到视频卡片时，才恢复普通弹窗关闭逻辑，兼容直接签到成功/奖励弹窗。
        OcrEngine.Snapshot after = ocr.captureFull();
        if (closeAnyNonAdPopup(after, "签到后普通弹窗")) {
            AppState.log("签到未进入视频分支，已关闭普通签到/奖励弹窗；本次签到按成功处理");
            return;
        }
        AppState.log("签到点击后仍无法确认状态变化；按失败规则处理");
        outcomeHint = TaskScheduleStore.Result.RETRY_5_MIN;
    }

    /**
     * “连续签到赚大钱”完整状态机：
     * 1) 优先识别“看视频N秒签到领”，严格只取“秒”左侧数字；
     * 2) 跳首页后按N秒计时，每9~11秒随机上滑；时间到后额外再滑一次；
     * 3) 点击本机持久化的签到专属“<”坐标回到弹窗；
     * 4) 点击不含“看视频”的“签到领”，再恢复普通弹窗关闭逻辑。
     */
    private void runContinuousSignFlow(OcrEngine.Snapshot initialPopup) throws Exception {
        AppState.status = "签到领金币：连续签到";
        OcrEngine.Snapshot popup = initialPopup;

        for (int i=1; i<=4 && !stopRequested; i++) {
            OcrEngine.OcrRow watch = findSignWatchButton(popup);
            if (watch != null) {
                int seconds = parseWatchDurationSecondsStrict(watch.text);
                if (seconds <= 0) {
                    throw new IllegalStateException("已识别签到视频按钮但无法安全解析观看秒数: " + watch.text);
                }
                seconds = confirmWatchDurationSeconds(seconds, true);
                AppState.log("连续签到视频：识别按钮“" + watch.text + "”，多帧确认观看时间=" + seconds
                        + "秒（只读取‘秒’前数字，不读取后面的金币数）");
                shellTap(watch.cx(), watch.cy());
                sleep(1100);

                RewardBackAnchor anchor = waitForRewardVideoHomeAndArrow("sign", "签到领金币", true);
                runTimedRewardVideoAndReturn(seconds, anchor, "签到领金币", false);
                sleep(1300);

                popup = ocr.captureFull();
                if (!looksLikeContinuousSignPopup(popup)) {
                    // 返回浮条动画偶发漏点：同一个已学习坐标只补点一次，不重新OCR/猜坐标。
                    AppState.log("签到视频首次点击“<”后尚未确认弹窗，按保存坐标补点一次");
                    shellTap(anchor.x, anchor.y);
                    sleep(1200);
                    popup = ocr.captureFull();
                }
                if (!looksLikeContinuousSignPopup(popup)) {
                    // 页面动画可能稍慢，最多再等两帧。
                    for (int verify=1; verify<=2 && !stopRequested && !looksLikeContinuousSignPopup(popup); verify++) {
                        sleep(650);
                        popup = ocr.captureFull();
                    }
                }
                if (!looksLikeContinuousSignPopup(popup)) {
                    dumpUseful("签到视频返回后未知页", popup);
                    throw new IllegalStateException("签到视频完成后未返回“连续签到赚大钱”弹窗");
                }

                OcrEngine.OcrRow claim = findSignFinalClaimButton(popup);
                if (claim == null) {
                    dumpUseful("签到视频返回弹窗", popup);
                    throw new IllegalStateException("签到视频完成后未找到最终“签到领”按钮");
                }
                AppState.log("签到视频完成：点击最终“" + claim.text + "”: (" + claim.cx() + "," + claim.cy() + ")");
                shellTap(claim.cx(), claim.cy());
                sleep(1500);
                finishSignClaimAfterPopup();
                return;
            }

            // 有些账号当天不要求看视频，弹窗里直接出现“签到领”。
            OcrEngine.OcrRow direct = findSignFinalClaimButton(popup);
            if (direct != null) {
                AppState.log("连续签到弹窗当前无需视频，直接点击“" + direct.text + "”: (" + direct.cx() + "," + direct.cy() + ")");
                shellTap(direct.cx(), direct.cy());
                sleep(1500);
                finishSignClaimAfterPopup();
                return;
            }

            sleep(700);
            popup = ocr.captureFull();
        }
        throw new IllegalStateException("已识别连续签到弹窗，但未找到“看视频N秒签到领/签到领”按钮");
    }

    private void finishSignClaimAfterPopup() throws Exception {
        // 最终“签到领”已经点击，此时才恢复普通弹窗自动关闭。
        for (int i=1; i<=4 && !stopRequested; i++) {
            OcrEngine.Snapshot after = ocr.captureFull();
            // 最终领取后先处理覆盖在任务列表上的奖励弹窗，再确认背景任务列表，避免把“背景可见”误当成已收尾。
            if (closeAnyNonAdPopup(after, "签到领取结果弹窗")) {
                AppState.log("签到最终领取后弹窗已关闭");
                sleep(650);
                OcrEngine.Snapshot verify = ocr.captureFull();
                if (looksLikeTaskList(verify)) return;
                continue;
            }
            if (looksLikeTaskList(after)) {
                AppState.log("签到最终领取后已回赚钱任务列表，本次签到完成");
                return;
            }
            sleep(550);
        }
        returnToTaskList("签到最终领取后");
    }

    private OcrEngine.OcrRow findSignWatchButton(OcrEngine.Snapshot snap) {
        if (snap == null) return null;
        OcrEngine.OcrRow best = null;
        int bestScore = Integer.MIN_VALUE;
        List<OcrEngine.OcrRow> all = new ArrayList<>();
        all.addAll(snap.rows); all.addAll(snap.elements);
        for (OcrEngine.OcrRow r : all) {
            String t = normalize(r.text);
            int sec = parseWatchDurationSecondsStrict(r.text);
            if (sec <= 0 || !t.contains("看视频")) continue;
            // 连续签到弹窗的大按钮位于屏幕中央偏下；区域限制避免视频页字幕被当成按钮。
            if (r.cx() < snap.width * 0.12f || r.cx() > snap.width * 0.88f) continue;
            if (r.cy() < snap.height * 0.43f || r.cy() > snap.height * 0.68f) continue;
            int score = 100;
            if (t.contains("签到领")) score += 40;
            if (t.startsWith("看视频")) score += 20;
            score -= Math.abs(r.cx() - snap.width/2) / 20;
            if (score > bestScore) { bestScore = score; best = r; }
        }
        return best;
    }

    private OcrEngine.OcrRow findSignFinalClaimButton(OcrEngine.Snapshot snap) {
        if (snap == null) return null;
        OcrEngine.OcrRow best = null;
        int bestScore = Integer.MIN_VALUE;
        List<OcrEngine.OcrRow> all = new ArrayList<>();
        all.addAll(snap.rows); all.addAll(snap.elements);
        for (OcrEngine.OcrRow r : all) {
            String t = normalize(r.text);
            if (t.contains("看视频")) continue;
            if (!fuzzyContains(t, "签到领", 1)) continue;
            if (r.cx() < snap.width * 0.12f || r.cx() > snap.width * 0.88f) continue;
            if (r.cy() < snap.height * 0.52f || r.cy() > snap.height * 0.76f) continue;
            int score = 80 - Math.abs(r.cx() - snap.width/2) / 20;
            if (t.startsWith("签到领")) score += 35;
            if (score > bestScore) { bestScore = score; best = r; }
        }
        return best;
    }

    // -------------------- 任务2：自动刷视频 --------------------
    private void runVideo() throws Exception {
        AppState.status = "进入首页视频流";
        launchDouyinAndWait();
        prepareHomeForVideo();
        navigateToVideoFeed();
        AppState.status = "自动刷视频";
        AppState.log("已进入首页视频流。采用 Shizuku input swipe；每条随机等待 4~7 秒，滑动距离/时长也轻微随机。");

        int swipes = 0;
        while (!stopRequested) {
            if (!isTargetForeground()) {
                AppState.status = "等待返回抖音";
                sleep(650);
                continue;
            }

            long waitMs = ThreadLocalRandom.current().nextLong(4000, 7001);
            AppState.status = String.format(Locale.getDefault(), "播放中，约 %.1f 秒后下一条", waitMs / 1000f);
            sleep(waitMs);
            if (stopRequested) break;
            if (!isTargetForeground()) continue;

            int[] size = screenSize();
            int xJitter = Math.max(8, Math.round(size[0] * 0.035f));
            int x = size[0] / 2 + ThreadLocalRandom.current().nextInt(-xJitter, xJitter + 1);
            float y1f = 0.76f + ThreadLocalRandom.current().nextFloat() * 0.06f;
            float y2f = 0.24f + ThreadLocalRandom.current().nextFloat() * 0.07f;
            int y1 = Math.round(size[1] * y1f);
            int y2 = Math.round(size[1] * y2f);
            int duration = ThreadLocalRandom.current().nextInt(280, 481);
            shellSwipe(x, y1, x, y2, duration);
            swipes++;
            AppState.log("已随机上滑到下一条视频，第 " + swipes + " 次；wait=" + waitMs + "ms swipe=(" + x + "," + y1 + "→" + y2 + "," + duration + "ms)");
            AppState.status = "已刷 " + swipes + " 条";
            sleep(650);
        }
    }

    // -------------------- 任务3：看广告并关闭 --------------------
    private void runAd() throws Exception {
        AppState.status = "进入赚钱任务";
        launchDouyinAndWait();
        OcrEngine.Snapshot task = ensureTaskList();
        task = normalizeTaskListToTop("广告任务");
        dumpUseful("广告任务页", task);

        // v1.8：广告任务必须命中“广告”这个强锚点，不能再用泛化的“看广告”模糊匹配。
        // 旧逻辑在 1080x2340 设备上把“连续刷指定视频赚金币 / 双重奖励机制”误当成广告任务。
        TaskTarget target = findAdTaskTarget(task);
        String cooldown = findAdCooldownNearTitle(task);
        if (cooldown != null) {
            AppState.log("看广告任务冷却中：" + cooldown + "；自动调度按规则5分钟后复查");
            outcomeHint = TaskScheduleStore.Result.RETRY_5_MIN;
            return;
        }

        // 不再先盲目连续做3次“宝箱避让”小滑动。只有当前视口真的看到广告任务但整行不安全，
        // 或完全没看到广告任务时，才按小步长逐屏向下找，避免一口气把广告任务滑过去。
        if (target == null || !isTaskTargetSafe(task, target)) {
            target = findAdTaskTargetScrolling(task, 10);
        }

        if (target == null) {
            if (outcomeHint == TaskScheduleStore.Result.RETRY_5_MIN) return;
            // 最后一帧再检查一次冷却状态，避免把右侧 mm:ss 当成“任务不存在”。
            OcrEngine.Snapshot last = ocr.captureTaskBody();
            cooldown = findAdCooldownNearTitle(last);
            if (cooldown != null) {
                AppState.log("看广告任务冷却中：" + cooldown + "；自动调度按规则5分钟后复查");
                outcomeHint = TaskScheduleStore.Result.RETRY_5_MIN;
                return;
            }
            AppState.log("广告任务已向下搜索10次仍未找到完整任务行；按规则视为本轮已完成，进入20分钟冷却");
            return;
        }

        AppState.log("点击看广告任务: title=" + target.title.text + " button=" + target.button.text
                + " tap=(" + target.button.cx() + "," + target.button.cy() + ")");
        shellTap(target.button.cx(), target.button.cy());
        sleep(2300);
        ensureDouyinForeground("进入广告后");

        AppState.status = "广告循环";
        for (int cycle=1; cycle<=8 && !stopRequested; cycle++) {
            AppState.log("━━━━━━━━ 广告循环 #" + cycle + " ━━━━━━━━");

            // 进入每条广告后，只在开始阶段找一次倒计时。识别成功后整个计时期间不再截图/OCR/点击。
            AdWaitPlan plan = readAdWaitPlanInitial();
            long waitMs;
            if (plan.seconds > 0) {
                waitMs = (plan.seconds + 7L) * 1000L;
                AppState.log("广告倒计时首次识别=" + plan.seconds + "秒；启动单次计时器 " + waitMs
                        + "ms。计时期间不再OCR、不进行任何操作");
                AppState.status = "广告计时 " + plan.seconds + "+7 秒";
            } else if (plan.readyImmediately) {
                waitMs = 1800;
                AppState.log("进入广告时已是完成/领取成功状态，短暂等待后进入结束检查");
            } else {
                waitMs = 100000;
                AppState.log("进入广告12秒内未读到倒计时；按最长广告保守等待100秒，期间不再OCR");
                AppState.status = "广告倒计时未识别，保守等待";
            }
            sleep(waitMs);
            if (stopRequested) return;

            // 计时结束后只检查一次右上角。如果仍有倒计时，只按新的剩余时间再等待一次；
            // 绝不在短时间内反复OCR，从而避免反复重启计时器。
            ensureDouyinForeground("广告计时结束");
            OcrEngine.Snapshot endTop = ocr.captureTopRight();
            int remain = parseAdSeconds(normalize(endTop.allText()));
            if (remain > 0) {
                long extra = (remain + 7L) * 1000L;
                AppState.log("计时结束后单次复核仍看到倒计时=" + remain + "秒；追加一次 " + extra + "ms 计时，期间不OCR");
                sleep(extra);
                if (stopRequested) return;
                ensureDouyinForeground("广告追加计时结束");
                endTop = ocr.captureTopRight(); // 追加计时后只再看一次
                remain = parseAdSeconds(normalize(endTop.allText()));
            }
            if (remain > 0) {
                AppState.log("两次计时后右上角仍有倒计时=" + remain + "秒，当前广告状态异常；5分钟后重试");
                outcomeHint = TaskScheduleStore.Result.RETRY_5_MIN;
                return;
            }

            // 倒计时消失后已经退出“计时”状态。此时先看一眼整页，避免“再看一个视频”
            // 恰好在 BACK 前弹出而被我们误关。
            OcrEngine.Snapshot beforeBack = ocr.captureFull();
            if (looksLikeAdBonusPopup(beforeBack)) {
                AppState.log("倒计时结束后、BACK之前已出现“再看一个视频额外获得”弹窗；不执行BACK，直接领取奖励继续");
                clickBonusRewardAndContinue();
                continue;
            }

            AppState.log("广告结束复核未看到倒计时，且没有继续广告奖励弹窗；执行系统 BACK");
            shellBack();
            sleep(1300);

            AdReturnState state = inspectAfterAdBack("广告BACK后");
            if (state == AdReturnState.TASK_LIST) {
                AppState.log("已回赚钱任务列表；本轮广告完成，从任务结束时开始20分钟冷却");
                return;
            }
            if (state == AdReturnState.BONUS_POPUP) {
                AppState.log("识别到“再看一个视频额外获得”弹窗：不再BACK，点击“领取奖励”进入下一条广告");
                clickBonusRewardAndContinue();
                continue;
            }
            if (state == AdReturnState.STANDARD_REWARD_POPUP) {
                AppState.log("识别到普通广告奖励/评价弹窗，执行一次BACK关闭后确认任务列表");
                shellBack(); sleep(1000);
                if (looksLikeTaskList(ocr.captureFull())) return;
            }

            AppState.log("第一次BACK后不是任务列表/继续奖励弹窗，再执行一次BACK");
            shellBack(); sleep(1300);
            state = inspectAfterAdBack("广告第2次BACK后");
            if (state == AdReturnState.TASK_LIST) return;
            if (state == AdReturnState.BONUS_POPUP) {
                AppState.log("第2次BACK后出现继续看广告奖励弹窗，点击“领取奖励”继续循环");
                clickBonusRewardAndContinue();
                continue;
            }
            if (state == AdReturnState.STANDARD_REWARD_POPUP) {
                shellBack(); sleep(900);
                if (looksLikeTaskList(ocr.captureFull())) return;
            }
            AppState.log("两次BACK后仍为未知页面，安全停止；5分钟后重试");
            outcomeHint = TaskScheduleStore.Result.RETRY_5_MIN;
            return;
        }
        AppState.log("广告循环达到8条安全上限，本轮任务结束");
    }

    private AdWaitPlan readAdWaitPlanInitial() throws Exception {
        long deadline = SystemClock.elapsedRealtime() + 12000;
        while (!stopRequested && SystemClock.elapsedRealtime() < deadline) {
            ensureDouyinForeground("首次读取广告倒计时");
            OcrEngine.Snapshot top = ocr.captureTopRight();
            String raw = top.allText();
            String text = normalize(raw);
            if (fuzzyContains(text, "领取成功", 2) || fuzzyContains(text, "奖励已领取", 2))
                return new AdWaitPlan(0, true);
            int seconds = parseAdSeconds(text);
            if (seconds > 0) {
                AppState.log("广告右上角首次倒计时OCR: " + raw.replace('\n',' ') + " => " + seconds + "秒");
                return new AdWaitPlan(seconds, false);
            }
            sleep(1200);
        }
        return new AdWaitPlan(-1, false);
    }

    private AdReturnState inspectAfterAdBack(String label) throws Exception {
        if (!isTargetForeground()) {
            ForegroundState fs = currentForeground();
            AppState.log(label + "：前台不是目标抖音实例，实际=" + fs.packageName + "@u" + fs.userId);
            return AdReturnState.UNKNOWN;
        }
        OcrEngine.Snapshot snap = ocr.captureFull();
        // “恭喜累计获得奖励/评价并收下金币”优先按普通累计奖励处理，避免被继续广告模糊条件误判。
        if (looksLikeRewardPopup(snap)) return AdReturnState.STANDARD_REWARD_POPUP;
        if (looksLikeAdBonusPopup(snap)) { dumpUseful(label + " 继续广告弹窗", snap); return AdReturnState.BONUS_POPUP; }
        if (looksLikeTaskList(snap)) return AdReturnState.TASK_LIST;
        return AdReturnState.UNKNOWN;
    }

    private void clickBonusRewardAndContinue() throws Exception {
        OcrEngine.Snapshot popup = ocr.captureCenterPopup();
        int[] reward = findTextPoint(popup, "领取奖励");
        if (reward == null) reward = findTextPoint(ocr.captureFull(), "领取奖励");
        if (reward == null) throw new IllegalStateException("继续广告弹窗存在，但未找到“领取奖励”");
        shellTap(reward[0], reward[1]);
        AppState.log("已点击继续广告“领取奖励”: (" + reward[0] + "," + reward[1] + ")");
        sleep(2500);
        ensureDouyinForeground("进入下一条广告");
    }

    // -------------------- 任务4：天天预约领金币 --------------------
    private void runReserveCoin() throws Exception {
        AppState.status = "进入领金币任务";
        launchDouyinAndWait();
        OcrEngine.Snapshot task = ensureTaskList();
        task = normalizeTaskListToTop("领金币任务");
        dumpReserveCandidates("顶部初始视口", task);

        ReserveTaskTarget reserve = findReserveTaskTarget(task);
        if (reserve == null || !isReserveTaskTargetSafe(task, reserve)) {
            // 领金币也统一采用“完整任务行”滚动机制：标题+右侧按钮必须同时出现，且不能贴近底部宝箱区。
            String previous=taskViewportSignature(task); int unchanged=0;
            for (int i=1; i<=10 && !stopRequested; i++) {
                if (reserve != null && isReserveTaskTargetSafe(task, reserve)) break;
                int[] size=screenSize();
                String reason = reserve == null ? "当前视口未找到完整任务行" : "任务行靠近底部/显示不完整";
                shellSwipe(size[0]/2, Math.round(size[1]*0.80f), size[0]/2, Math.round(size[1]*0.46f), 420);
                AppState.log("领金币任务：" + reason + "，向下浏览任务列表 " + i + "/10");
                sleep(850);
                task=ocr.captureTaskBody();
                dumpReserveCandidates("向下搜索 " + i + "/10", task);
                reserve=findReserveTaskTarget(task);
                String sig=taskViewportSignature(task);
                if(sig.equals(previous)) unchanged++; else unchanged=0;
                previous=sig;
                if(unchanged>=2 && (reserve==null || !isReserveTaskTargetSafe(task,reserve))) {
                    AppState.log("领金币任务：连续视口内容未变化，可能已到底；仍按规则继续搜索到10次");
                }
            }
        }
        if (reserve == null || !isReserveTaskTargetSafe(task, reserve)) {
            AppState.log("领金币任务已向下搜索10次仍未找到完整任务行；按规则视为今天已完成");
            return;
        }

        String reserveButtonText = normalize(reserve.button.text);
        ReserveButtonState reserveButtonState = classifyReserveButton(reserve.button.text);
        AppState.log("领金币任务候选行确认: title=" + reserve.title.text
                + " button=" + reserve.button.text + " state=" + reserveButtonState);
        boolean enteredFromGoReserve = reserveButtonState == ReserveButtonState.GO_RESERVE;
        // “去预约”和“已预约”只差一个汉字，不能再使用编辑距离1做互相判断，否则“去预约”会被误判成“已预约”。
        if (reserveButtonState == ReserveButtonState.RESERVED) {
            AppState.log("领金币任务右侧已显示“" + reserve.button.text + "”，视为今日已完成，不进入任务页面");
            return;
        }
        // 只有明确的“去领取 / 去预约”才允许进入。其它倒计时、灰态、未知按钮一律不点。
        if (reserveButtonState != ReserveButtonState.GO_CLAIM
                && reserveButtonState != ReserveButtonState.GO_RESERVE) {
            AppState.log("领金币任务右侧按钮当前不可执行：" + reserve.button.text + "；只有“去领取/去预约”才会进入，本轮结束");
            return;
        }

        AppState.log("领金币任务匹配: title=" + reserve.title.text + " button=" + reserve.button.text
                + " tap=(" + reserve.button.cx() + "," + reserve.button.cy() + ")");
        shellTap(reserve.button.cx(), reserve.button.cy());
        sleep(2200);
        ensureDouyinForeground("进入天天预约领金币");

        OcrEngine.Snapshot page = ocr.captureFull();
        if (!looksLikeReservePage(page)) {
            dumpUseful("领金币进入后未知页", page);
            throw new IllegalStateException("未确认预约领金币页面");
        }

        // 任务列表右侧是“去预约”时，说明此前还没有预约。这个分支不应该进入
        // “看视频xx秒领”的领取流程，而是优先点击预约页中间的“立即预约领取”。
        if (enteredFromGoReserve) {
            runInitialReserveOnlyFlow();
            return;
        }

        // 根据页面真实状态继续，而不是假定一定从第一步开始。
        for (int step=1; step<=8 && !stopRequested; step++) {
            OcrEngine.Snapshot center = ocr.captureReserveCenter();
            String c = normalize(center.allText());

            // v1.1：观看时长直接从预约页中央“看视频N秒可领/领”按钮读取。
            // 严格只解析“秒”左侧的1~3位数字，后面的金币数量不会参与时间解析。
            OcrEngine.OcrRow watchRow = findReserveWatchButton(center);
            if (watchRow == null) watchRow = findReserveWatchButton(page);
            if (watchRow != null) {
                int watchSeconds = parseWatchDurationSecondsStrict(watchRow.text);
                if (watchSeconds <= 0) {
                    throw new IllegalStateException("已识别预约视频按钮但无法安全解析观看秒数: " + watchRow.text);
                }
                watchSeconds = confirmWatchDurationSeconds(watchSeconds, false);
                AppState.log("预约领金币视频：识别按钮“" + watchRow.text + "”，多帧确认观看时间=" + watchSeconds
                        + "秒（金币数不会参与时间解析）");
                shellTap(watchRow.cx(),watchRow.cy());
                sleep(1100);

                RewardBackAnchor anchor = waitForRewardVideoHomeAndArrow("reserve", "天天预约领金币", false);
                runTimedRewardVideoAndReturn(watchSeconds, anchor, "天天预约领金币", true);
                sleep(1300);
                page = ocr.captureFull();
                if (!looksLikeReservePage(page)) {
                    AppState.log("预约视频首次点击“<”后尚未确认预约页，按保存坐标补点一次");
                    shellTap(anchor.x, anchor.y);
                    sleep(1200);
                    page = ocr.captureFull();
                }
                if (!looksLikeReservePage(page)) {
                    dumpUseful("预约视频返回后未知页", page);
                    throw new IllegalStateException("预约视频完成后未返回天天预约领金币页面");
                }
                continue;
            }

            if (fuzzyContains(c,"领取金币",2) && !fuzzyContains(c,"立即预约领取",2)) {
                int[] claim=findTextPoint(center,"领取金币");
                if (claim==null) claim=findTextPoint(ocr.captureFull(),"领取金币");
                if (claim==null) throw new IllegalStateException("已到领取金币状态但按钮定位失败");
                AppState.log("视频任务完成，点击“领取金币”: ("+claim[0]+","+claim[1]+")");
                shellTap(claim[0],claim[1]); sleep(1800);
                handleReserveClaimAndNextDay();
                returnToTaskList("领金币完成后");
                return;
            }

            if (fuzzyContains(c,"立即预约领取",2) || fuzzyContains(c,"立即预约领金币",2)) {
                int[] reserveBtn=findTextPoint(center,"立即预约领取");
                if (reserveBtn==null) reserveBtn=findTextPoint(center,"立即预约领金币");
                if (reserveBtn==null) reserveBtn=findTextPoint(ocr.captureFull(),"立即预约");
                if (reserveBtn==null) throw new IllegalStateException("预约状态已识别但按钮定位失败");
                AppState.log("当前尚未预约，点击立即预约: ("+reserveBtn[0]+","+reserveBtn[1]+")");
                shellTap(reserveBtn[0],reserveBtn[1]); sleep(1800);
                OcrEngine.Snapshot after=ocr.captureFull();
                if (looksLikeReserveSuccessPopup(after)) {
                    AppState.log("识别到“恭喜预约成功”弹窗，不点提醒按钮，执行BACK关闭");
                    shellBack(); sleep(900);
                }
                returnToTaskList("预约完成后");
                return;
            }

            page=ocr.captureFull();
            if (looksLikeReserveSuccessPopup(page)) { shellBack(); sleep(900); continue; }
            String fullNow=normalize(page.allText());
            if (fuzzyContains(fullNow,"已预约",1)
                    && !fuzzyContains(fullNow,"领取金币",2)
                    && findReserveWatchButton(page)==null
                    && !fuzzyContains(fullNow,"立即预约",2)) {
                AppState.log("预约领金币当前仅显示已预约/等待领取，没有可执行主按钮，本轮结束");
                returnToTaskList("领金币已预约");
                return;
            }
            AppState.log("预约领金币中央状态暂未识别，第"+step+"次等待刷新");
            sleep(1200);
        }
        throw new IllegalStateException("预约领金币状态机超过安全步数");
    }

    /**
     * “预约领金币 -> 去预约”专用流程。
     * 某些账号第一次进入“天天预约领金币”页面时，中央只有“立即预约领取”，
     * 旧状态机会因为按钮 OCR 位于 captureReserveCenter 边缘而漏掉，随后一直等待。
     * 这里在进入页后单独做 6 次中心+全屏双通道识别，只点击页面中央的预约主按钮。
     */
    private void runInitialReserveOnlyFlow() throws Exception {
        AppState.status = "天天预约领金币：首次预约";
        for (int i = 1; i <= 6 && !stopRequested; i++) {
            OcrEngine.Snapshot center = ocr.captureReserveCenter();
            OcrEngine.Snapshot full = ocr.captureFull();

            if (looksLikeReserveSuccessPopup(full)) {
                AppState.log("首次预约：已出现‘恭喜预约成功’弹窗，执行BACK关闭后返回任务列表");
                shellBack();
                sleep(900);
                returnToTaskList("首次预约完成");
                return;
            }

            int[] button = findTextPointInRegion(center, "立即预约领取", 0.12f, 0.28f, 0.88f, 0.82f, 2);
            if (button == null) button = findTextPointInRegion(center, "立即预约领金币", 0.12f, 0.28f, 0.88f, 0.82f, 2);
            if (button == null) button = findTextPointInRegion(center, "立即预约", 0.12f, 0.28f, 0.88f, 0.82f, 1);
            if (button == null) button = findTextPointInRegion(full, "立即预约领取", 0.12f, 0.28f, 0.88f, 0.82f, 2);
            if (button == null) button = findTextPointInRegion(full, "立即预约领金币", 0.12f, 0.28f, 0.88f, 0.82f, 2);
            if (button == null) button = findTextPointInRegion(full, "立即预约", 0.12f, 0.28f, 0.88f, 0.82f, 1);

            if (button != null) {
                AppState.log("首次预约：点击页面中央‘立即预约领取’: (" + button[0] + "," + button[1] + ")");
                shellTap(button[0], button[1]);
                sleep(1800);

                // 成功弹窗里的“提醒我来领”等按钮一律不点；只确认成功后 BACK。
                for (int verify = 1; verify <= 4 && !stopRequested; verify++) {
                    OcrEngine.Snapshot after = ocr.captureFull();
                    if (looksLikeReserveSuccessPopup(after)) {
                        AppState.log("首次预约：识别到‘恭喜预约成功’弹窗，执行BACK关闭");
                        shellBack();
                        sleep(900);
                        returnToTaskList("首次预约完成");
                        return;
                    }
                    if (looksLikeTaskList(after)) {
                        AppState.log("首次预约：点击后已直接回赚钱任务列表，按预约成功处理");
                        return;
                    }
                    sleep(700);
                }

                // 个别版本成功提示很短，未必能被 OCR 捕获；点击后不再重复点主按钮，
                // 直接按页面栈返回任务列表验证，避免误触第二次。
                AppState.log("首次预约：按钮已点击但成功弹窗未稳定识别，开始返回任务列表验证");
                returnToTaskList("首次预约完成");
                return;
            }

            AppState.log("首次预约：暂未识别到中央‘立即预约领取’，等待页面稳定 " + i + "/6");
            sleep(900);
        }
        throw new IllegalStateException("进入预约页后未找到中央‘立即预约领取’按钮");
    }

    /**
     * 视频奖励页返回“<”坐标：签到与预约分别持久化，同一分辨率设备学习一次后直接复用。
     * 签到浮条大约位于左侧 0~26% / 高度 18~38%；预约浮条使用原来的左侧中部范围。
     */
    private static final class RewardBackAnchor {
        final int x, y, screenWidth, screenHeight;
        final boolean fromCache;
        final String sourceText;
        RewardBackAnchor(int x, int y, int screenWidth, int screenHeight, boolean fromCache, String sourceText) {
            this.x=x; this.y=y; this.screenWidth=screenWidth; this.screenHeight=screenHeight;
            this.fromCache=fromCache; this.sourceText=sourceText;
        }
    }

    private RewardBackAnchor waitForRewardVideoHomeAndArrow(String keyPrefix, String label, boolean signMode) throws Exception {
        AppState.status = label + "：等待视频首页";
        long deadline = SystemClock.elapsedRealtime() + 9000L;
        boolean homeConfirmed = false;
        while (!stopRequested && SystemClock.elapsedRealtime() < deadline) {
            ensureDouyinForeground(label + "视频跳转");
            OcrEngine.Snapshot home = ocr.captureHomeNav();
            String ht = normalize(home.allText());
            if (findTextPoint(home, "首页") != null || fuzzyContains(ht, "首页", 1)) {
                homeConfirmed = true;
                break;
            }
            sleep(500);
        }
        if (!homeConfirmed) throw new IllegalStateException(label + "点击视频按钮后未确认跳转到首页视频流");

        RewardBackAnchor cached = loadRewardBackAnchor(keyPrefix);
        if (cached != null) {
            AppState.log(label + "视频：复用本机已保存“<”坐标: (" + cached.x + "," + cached.y + ")");
            return cached;
        }

        AppState.status = label + "：学习返回坐标";
        for (int i=1; i<=8 && !stopRequested; i++) {
            OcrEngine.Snapshot left = signMode ? ocr.captureSignRewardLeft() : ocr.captureReserveRewardLeft();
            OcrEngine.OcrRow row = findRewardBackAnchorRow(left, signMode);
            if (row != null) {
                int[] size = screenSize();
                int x = Math.max(34, Math.min(72, Math.round(size[0] * 0.045f)));
                int y = row.cy();
                saveRewardBackAnchor(keyPrefix, x, y, size[0], size[1]);
                AppState.log(label + "视频：首次学习“<”坐标成功，anchor=“" + row.text + "” -> (" + x + "," + y + ")，后续同分辨率直接复用");
                return new RewardBackAnchor(x, y, size[0], size[1], false, row.text);
            }
            AppState.log(label + "视频：左侧倒计时/返回浮条暂未识别，等待页面稳定 " + i + "/8");
            sleep(650);
        }
        throw new IllegalStateException(label + "视频已到首页，但首次未能学习左侧“<”返回坐标");
    }

    private OcrEngine.OcrRow findRewardBackAnchorRow(OcrEngine.Snapshot snap, boolean signMode) {
        if (snap == null) return null;
        OcrEngine.OcrRow best = null;
        int bestScore = Integer.MIN_VALUE;
        List<OcrEngine.OcrRow> all = new ArrayList<>();
        all.addAll(snap.rows); all.addAll(snap.elements);
        Pattern clock = Pattern.compile("(?<!\\d)\\d{1,2}\\s*[:：]\\s*\\d{2}(?!\\d)");
        Pattern clockOnly = Pattern.compile("^[^0-9]{0,3}\\d{1,2}\\s*[:：]\\s*\\d{2}[^0-9]{0,4}$");
        for (OcrEngine.OcrRow r : all) {
            String raw = r.text == null ? "" : r.text.trim();
            String compact = raw.replaceAll("\\s+", "");
            String t = normalize(raw);
            boolean hasClock = clock.matcher(raw).find();
            boolean standaloneClock = clockOnly.matcher(compact).matches();
            boolean arrowHint = raw.contains("<") || raw.contains("＜") || raw.contains("〈");
            boolean rewardHint = t.contains("领奖") || t.contains("奖励") || t.contains("预约") || t.contains("领");
            if (!(standaloneClock || hasClock || (arrowHint && rewardHint))) continue;

            int score = 0;
            if (standaloneClock) score += 100;
            if (hasClock) score += 45;
            if (arrowHint) score += 35;
            if (rewardHint) score += 20;
            if (r.cx() < snap.width * 0.24f) score += 25;
            if (signMode && r.cy() >= snap.height * 0.18f && r.cy() <= snap.height * 0.40f) score += 30;
            if (!signMode && r.cy() >= snap.height * 0.25f && r.cy() <= snap.height * 0.72f) score += 20;
            if (score > bestScore) { bestScore = score; best = r; }
        }
        return best;
    }

    private RewardBackAnchor loadRewardBackAnchor(String keyPrefix) {
        try {
            int[] size = screenSize();
            SharedPreferences sp = getSharedPreferences(PROFILE_PREFS, MODE_PRIVATE);
            int w = sp.getInt(keyPrefix + "RewardW", -1);
            int h = sp.getInt(keyPrefix + "RewardH", -1);
            int x = sp.getInt(keyPrefix + "RewardX", -1);
            int y = sp.getInt(keyPrefix + "RewardY", -1);
            if (w == size[0] && h == size[1] && x > 0 && y > 0 && x < size[0] && y < size[1]) {
                return new RewardBackAnchor(x, y, w, h, true, "cached");
            }
        } catch (Throwable ignored) {}
        return null;
    }

    private void saveRewardBackAnchor(String keyPrefix, int x, int y, int w, int h) {
        getSharedPreferences(PROFILE_PREFS, MODE_PRIVATE).edit()
                .putInt(keyPrefix + "RewardW", w)
                .putInt(keyPrefix + "RewardH", h)
                .putInt(keyPrefix + "RewardX", x)
                .putInt(keyPrefix + "RewardY", y)
                .apply();
    }

    /**
     * 按按钮中严格解析出的N秒观看，每9~11秒随机上滑。
     * 签到任务仍保持“计时结束后额外滑一次”；预约任务改为计时结束后先OCR左侧奖励浮条：
     * - 已出现“<”或已经没有倒计时：直接点击已学习的“<”坐标返回；
     * - 没有“<”且仍有倒计时：再滑一次，等待9~11秒后继续复核。
     */
    private void runTimedRewardVideoAndReturn(int durationSeconds, RewardBackAnchor anchor, String label, boolean reserveMode) throws Exception {
        if (durationSeconds < 5 || durationSeconds > 600) {
            throw new IllegalArgumentException(label + "观看秒数超出安全范围: " + durationSeconds);
        }
        AppState.status = label + "：观看" + durationSeconds + "秒";
        long started = SystemClock.elapsedRealtime();
        long deadline = started + durationSeconds * 1000L;
        int swipes = 0;
        while (!stopRequested && SystemClock.elapsedRealtime() < deadline) {
            long remain = deadline - SystemClock.elapsedRealtime();
            long wait = ThreadLocalRandom.current().nextLong(9000, 11001);
            sleep(Math.min(wait, remain));
            if (stopRequested) return;
            if (SystemClock.elapsedRealtime() >= deadline) break;
            ensureDouyinForeground(label + "观看视频");
            performRewardVideoSwipe();
            swipes++;
            AppState.log(label + "视频：第" + swipes + "次随机上滑；间隔9~11秒，剩余约"
                    + Math.max(0, (deadline-SystemClock.elapsedRealtime()+999)/1000) + "秒");
        }
        if (stopRequested) return;

        ensureDouyinForeground(label + "计时完成");
        if (reserveMode) {
            AppState.log(label + "视频：" + durationSeconds + "秒计时结束；预约任务不再无条件额外滑动，先OCR左侧倒计时/返回浮条");
            swipes += waitUntilReserveRewardReadyAfterTimer(label);
        } else {
            // 签到任务继续使用已验证的方案：计时结束后额外滑一次。
            performRewardVideoSwipe();
            swipes++;
            AppState.log(label + "视频：" + durationSeconds + "秒计时结束，已额外执行第" + swipes + "次完成确认滑动");
            sleep(1200);
        }

        AppState.log(label + "视频：点击已保存/学习的“<”返回坐标: (" + anchor.x + "," + anchor.y + ")");
        shellTap(anchor.x, anchor.y);
        sleep(1900);
    }

    private static final class ReserveRewardProbe {
        final boolean arrowVisible;
        final boolean countdownVisible;
        final String evidence;
        ReserveRewardProbe(boolean arrowVisible, boolean countdownVisible, String evidence) {
            this.arrowVisible = arrowVisible;
            this.countdownVisible = countdownVisible;
            this.evidence = evidence;
        }
    }

    /**
     * 预约视频N秒结束后的完成确认。只检查左侧奖励浮条ROI，不读取整屏字幕。
     * 规则严格按页面状态走：有“<” OR 无倒计时 => 可以返回；
     * 无“<” AND 仍有倒计时 => 再滑一次，等9~11秒后重新OCR。
     */
    private int waitUntilReserveRewardReadyAfterTimer(String label) throws Exception {
        int extraSwipes = 0;
        for (int check = 1; check <= 12 && !stopRequested; check++) {
            ensureDouyinForeground(label + "完成状态复核");
            OcrEngine.Snapshot left = ocr.captureReserveRewardLeft();
            ReserveRewardProbe probe = inspectReserveRewardProbe(left);
            AppState.log(label + "视频完成复核#" + check
                    + "：<=" + (probe.arrowVisible ? "有" : "无")
                    + "，倒计时=" + (probe.countdownVisible ? "有" : "无")
                    + (probe.evidence.isEmpty() ? "" : "，OCR=“" + probe.evidence + "”"));

            if (probe.arrowVisible || !probe.countdownVisible) {
                AppState.log(label + "视频：已满足返回条件（识别到<，或倒计时已消失），进入正常返回流程");
                return extraSwipes;
            }

            // 只有“没有< 且仍有倒计时”才继续刷，避免任务已完成后无意义多滑。
            performRewardVideoSwipe();
            extraSwipes++;
            long wait = ThreadLocalRandom.current().nextLong(9000, 11001);
            AppState.log(label + "视频：倒计时仍存在且未见<，额外上滑第" + extraSwipes
                    + "次；等待" + String.format(Locale.getDefault(), "%.1f", wait / 1000f) + "秒后再次OCR");
            sleep(wait);
        }
        if (stopRequested) return extraSwipes;
        throw new IllegalStateException(label + "视频计时结束后连续复核仍存在倒计时且未出现<；本轮不强行返回，按失败规则重试");
    }

    private ReserveRewardProbe inspectReserveRewardProbe(OcrEngine.Snapshot snap) {
        if (snap == null) return new ReserveRewardProbe(false, false, "");
        Pattern clock = Pattern.compile("(?<!\\d)\\d{1,2}\\s*[:：]\\s*\\d{2}(?!\\d)");
        Pattern seconds = Pattern.compile("(?<!\\d)\\d{1,3}\\s*秒");
        boolean arrow = false;
        boolean countdown = false;
        String evidence = "";
        List<OcrEngine.OcrRow> all = new ArrayList<>();
        all.addAll(snap.rows); all.addAll(snap.elements);
        for (OcrEngine.OcrRow r : all) {
            // 左侧奖励浮条位于最左约1/3宽度；再做一次X限制，降低视频字幕干扰。
            if (r.cx() > snap.width * 0.32f) continue;
            String raw = r.text == null ? "" : r.text.trim();
            if (raw.isEmpty()) continue;
            String compact = raw.replaceAll("\\s+", "");
            String t = normalize(raw);
            boolean rowArrow = compact.contains("<") || compact.contains("＜") || compact.contains("〈");
            boolean rowCountdown = clock.matcher(raw).find() || seconds.matcher(raw).find() || t.contains("倒计时");
            if (rowArrow) arrow = true;
            if (rowCountdown) countdown = true;
            if ((rowArrow || rowCountdown) && evidence.isEmpty()) evidence = raw;
        }
        return new ReserveRewardProbe(arrow, countdown, evidence);
    }

    private void performRewardVideoSwipe() throws Exception {
        int[] size = screenSize();
        int jitter = Math.max(8, Math.round(size[0] * 0.035f));
        int x = size[0]/2 + ThreadLocalRandom.current().nextInt(-jitter, jitter+1);
        int y1 = Math.round(size[1] * (0.76f + ThreadLocalRandom.current().nextFloat()*0.05f));
        int y2 = Math.round(size[1] * (0.25f + ThreadLocalRandom.current().nextFloat()*0.05f));
        shellSwipe(x, y1, x, y2, ThreadLocalRandom.current().nextInt(300, 451));
        sleep(450);
    }

    private OcrEngine.OcrRow findReserveCountdownRow(OcrEngine.Snapshot snap) {
        if (snap == null) return null;
        OcrEngine.OcrRow best=null; int bestScore=Integer.MIN_VALUE;
        List<OcrEngine.OcrRow> all=new ArrayList<>();
        all.addAll(snap.rows); all.addAll(snap.elements);
        Pattern clock=Pattern.compile("(?<!\\d)\\d{1,2}\\s*[:：]\\s*\\d{2}(?!\\d)");
        Pattern clockOnly=Pattern.compile("^[^0-9]{0,2}\\d{1,2}\\s*[:：]\\s*\\d{2}[^0-9]{0,2}$");
        Pattern secondsPattern=Pattern.compile("(?<!\\d)\\d{1,3}\\s*秒");
        for (OcrEngine.OcrRow r:all) {
            String raw=r.text == null ? "" : r.text.trim();
            String compact=raw.replaceAll("\\s+", "");
            String t=normalize(raw);
            if (t.isEmpty() && compact.isEmpty()) continue;

            // 注意：normalize() 会去掉冒号，所以时钟型倒计时必须对原始 OCR 文本判断。
            boolean hasClock=clock.matcher(raw).find();
            boolean standaloneClock=clockOnly.matcher(compact).matches();
            boolean hasSeconds=secondsPattern.matcher(raw).find();
            boolean rewardHint=t.contains("预约") || t.contains("奖励") || t.contains("领") || t.contains("倒计时") || t.startsWith("看");

            // 某些版本左侧浮条只有“00:30”这类纯倒计时，没有“奖励/预约”文案。
            // captureReserveRewardLeft 已经把范围限制在左侧中部，因此允许“纯时钟”作为强锚点；
            // 带“xx秒”的文本仍要求奖励语义，避免误把视频字幕中的秒数当入口。
            if (!(standaloneClock || (rewardHint && (hasClock || hasSeconds)))) continue;

            int score=0;
            if (t.contains("预约奖励")) score+=100;
            if (t.contains("奖励")) score+=40;
            if (t.contains("领")) score+=25;
            if (t.startsWith("看")) score+=20;
            if (hasClock) score+=30;
            if (standaloneClock) score+=85;
            if (r.cx() < snap.width*0.30f) score+=20;
            // 预约浮条通常在左侧约1/4宽度内；纯倒计时时更偏向最左侧，进一步降低字幕误命中。
            if (standaloneClock && r.cx() < snap.width*0.24f) score+=25;
            if (score>bestScore) { bestScore=score; best=r; }
        }
        return best;
    }

    private OcrEngine.OcrRow findReserveWatchButton(OcrEngine.Snapshot snap) {
        if (snap == null) return null;
        OcrEngine.OcrRow best=null; int bestScore=Integer.MIN_VALUE;
        List<OcrEngine.OcrRow> all=new ArrayList<>();
        all.addAll(snap.rows); all.addAll(snap.elements);
        for (OcrEngine.OcrRow r:all) {
            String t=normalize(r.text);
            int seconds = parseWatchDurationSecondsStrict(r.text);
            if (seconds <= 0 || !t.contains("看视频")) continue;
            // 兼容“看视频20秒领 / 看视频20秒可领 / 看视频20秒领取”。
            boolean rewardWord = t.contains("领") || t.contains("可领") || t.contains("领取");
            int score=80;
            if (rewardWord) score+=25;
            if (t.contains("可领")) score+=30;
            if (t.contains("领取")) score+=20;
            if (r.cx()>snap.width*0.16f && r.cx()<snap.width*0.84f) score+=20;
            if (r.cy()>snap.height*0.38f && r.cy()<snap.height*0.72f) score+=15;
            if (score>bestScore) { bestScore=score; best=r; }
        }
        return best;
    }

    /**
     * 严格解析“看视频N秒...”中的N。
     * 例如“看视频180秒签到领287”只返回180；287位于“秒”之后，永远不会作为时长。
     * 如果OCR把“秒”丢失、把数字粘成180287等不可信形态，则返回-1并重试/失败，不猜数字。
     */
    private int parseWatchDurationSecondsStrict(String rawText) {
        if (rawText == null) return -1;
        String t = normalize(rawText);
        Matcher m = Pattern.compile("看视频[^0-9]{0,8}(\\d{1,3})秒").matcher(t);
        if (!m.find()) return -1;
        try {
            int seconds = Integer.parseInt(m.group(1));
            return (seconds >= 5 && seconds <= 600) ? seconds : -1;
        } catch (Throwable ignored) {
            return -1;
        }
    }

    /**
     * 动态秒数再做两帧 OCR 复核：三次结果中至少两次一致才采用。
     * 如果某一帧把“180”本身识错，会用另外两帧纠正；三帧都不一致则拒绝猜测。
     */
    private int confirmWatchDurationSeconds(int firstSeconds, boolean signMode) throws Exception {
        int[] values = new int[]{firstSeconds, -1, -1};
        for (int i=1; i<3 && !stopRequested; i++) {
            sleep(320);
            OcrEngine.Snapshot snap = signMode ? ocr.captureFull() : ocr.captureReserveCenter();
            OcrEngine.OcrRow row = signMode ? findSignWatchButton(snap) : findReserveWatchButton(snap);
            values[i] = row == null ? -1 : parseWatchDurationSecondsStrict(row.text);
            AppState.log((signMode ? "签到" : "预约") + "视频秒数复核#" + (i+1) + ": " + values[i] + "秒");
            for (int a=0; a<=i; a++) {
                if (values[a] <= 0) continue;
                int same=0;
                for (int b=0; b<=i; b++) if (values[b] == values[a]) same++;
                if (same >= 2) return values[a];
            }
        }
        throw new IllegalStateException((signMode ? "签到" : "预约")
                + "视频观看秒数多帧OCR不一致，拒绝猜测: " + values[0] + "/" + values[1] + "/" + values[2]);
    }

    private enum ReserveButtonState {
        GO_CLAIM, GO_RESERVE, RESERVED, TIMER, UNKNOWN
    }

    /**
     * 预约任务按钮属于互斥状态，尤其“去预约”和“已预约”只有首字不同，
     * 绝不能使用 fuzzyContains(..., 1) 直接互相比对，否则编辑距离为1会串状态。
     * 这里先严格锁定首字“去/已”，再只对后半段做轻微 OCR 容错。
     */
    private ReserveButtonState classifyReserveButton(String rawButtonText) {
        if (rawButtonText == null) return ReserveButtonState.UNKNOWN;
        String raw = rawButtonText.replace('：', ':');
        if (Pattern.compile(".*\\d{1,2}:\\d{2}.*").matcher(raw).matches()) {
            return ReserveButtonState.TIMER;
        }
        String bt = normalize(rawButtonText);
        if (bt.contains("去领取")) return ReserveButtonState.GO_CLAIM;
        if (bt.contains("去预约")) return ReserveButtonState.GO_RESERVE;
        if (bt.contains("已预约")) return ReserveButtonState.RESERVED;

        // OCR 容错也必须保留首字语义，避免“去预约”与“已预约”互相误判。
        if (bt.startsWith("去") && bt.length() > 1) {
            String tail = bt.substring(1);
            if (fuzzyContains(tail, "领取", 1)) return ReserveButtonState.GO_CLAIM;
            if (fuzzyContains(tail, "预约", 1)) return ReserveButtonState.GO_RESERVE;
        }
        if (bt.startsWith("已") && bt.length() > 1
                && fuzzyContains(bt.substring(1), "预约", 1)) {
            return ReserveButtonState.RESERVED;
        }
        return ReserveButtonState.UNKNOWN;
    }

    private boolean isReserveActionButton(String buttonText) {
        ReserveButtonState state = classifyReserveButton(buttonText);
        return state == ReserveButtonState.GO_CLAIM || state == ReserveButtonState.GO_RESERVE;
    }

    /** 预约任务只打印相关 OCR 行，单项测试时能直接看到预约按钮和上下文。 */
    private void dumpReserveCandidates(String label, OcrEngine.Snapshot snap) {
        if (snap == null) return;
        AppState.log("--- 天天预约领金币 OCR候选 · " + label + " ---");
        int n = 0;
        for (OcrEngine.OcrRow r : snap.rows) {
            String t = normalize(r.text);
            if (!(t.contains("预约") || t.contains("领金币") || t.contains("去领取")
                    || t.contains("去预约") || t.contains("已预约"))) continue;
            AppState.log(String.format(Locale.getDefault(), "预约OCR[%02d] %s center=(%d,%d)",
                    n++, r.text, r.cx(), r.cy()));
            if (n >= 16) break;
        }
        if (n == 0) AppState.log("预约OCR：本视口没有读到预约相关文字");
    }

    private void handleReserveClaimAndNextDay() throws Exception {
        // 领取今日金币后会先出现一个短暂奖励弹窗，约3秒后页面中央才稳定出现
        // “立即预约领取/立即预约领金币”。这里不抢点短弹窗，统一等待5秒后再OCR，
        // 这样即使弹窗自动消失，也能点击更稳定的页面主按钮。若5秒后弹窗仍未消失，
        // 才BACK一次后继续寻找。
        AppState.status = "领取金币后预约明日";
        AppState.log("今日金币已点击领取：等待5秒，让奖励弹窗结束并等待‘立即预约领取’按钮稳定");
        sleep(5000);

        boolean closedStuckClaimPopup = false;
        for (int attempt = 1; attempt <= 5 && !stopRequested; attempt++) {
            OcrEngine.Snapshot center = ocr.captureReserveCenter();
            OcrEngine.Snapshot full = ocr.captureFull();
            int[] button = findNextDayReserveButton(center);
            if (button == null) button = findNextDayReserveButton(full);

            if (button != null) {
                AppState.log("领取今日金币后：第" + attempt + "次OCR找到‘立即预约领取/立即预约领金币’，点击 ("
                        + button[0] + "," + button[1] + ")");
                shellTap(button[0], button[1]);
                sleep(2500);

                OcrEngine.Snapshot after = ocr.captureFull();
                if (looksLikeReserveSuccessPopup(after)) {
                    AppState.log("领取后预约明日：识别到预约成功弹窗，执行BACK关闭");
                    shellBack();
                    sleep(900);
                    return;
                }
                if (looksLikeNextDayReserved(after)) {
                    AppState.log("领取后预约明日：页面已显示预约完成状态");
                    return;
                }

                // 页面更新偶尔会慢，再等2秒做一次确认；如果仍然还是原按钮，
                // 不把本次误判为成功，交给每日任务的+5分钟重试机制。
                sleep(2000);
                after = ocr.captureFull();
                if (looksLikeReserveSuccessPopup(after)) {
                    AppState.log("领取后预约明日：延迟识别到预约成功弹窗，执行BACK关闭");
                    shellBack();
                    sleep(900);
                    return;
                }
                if (looksLikeNextDayReserved(after)) {
                    AppState.log("领取后预约明日：延迟确认页面已进入预约完成状态");
                    return;
                }
                throw new IllegalStateException("已点击立即预约领取，但未确认明日预约成功");
            }

            String all = normalize(full.allText());
            if (!closedStuckClaimPopup && fuzzyContains(all, "金币领取成功", 2)) {
                closedStuckClaimPopup = true;
                AppState.log("等待5秒后领取成功弹窗仍未消失：执行BACK关闭，再继续识别立即预约领取");
                shellBack();
                sleep(1200);
                continue;
            }

            AppState.log("领取今日金币后：暂未识别到‘立即预约领取’，等待页面稳定 " + attempt + "/5");
            sleep(1000);
        }
        throw new IllegalStateException("领取今日金币后未找到‘立即预约领取/立即预约领金币’按钮");
    }

    private int[] findNextDayReserveButton(OcrEngine.Snapshot snap) {
        if (snap == null) return null;
        int[] b = findTextPointInRegion(snap, "立即预约领取", 0.10f, 0.25f, 0.90f, 0.86f, 2);
        if (b == null) b = findTextPointInRegion(snap, "立即预约领金币", 0.10f, 0.25f, 0.90f, 0.86f, 2);
        return b;
    }

    private boolean looksLikeNextDayReserved(OcrEngine.Snapshot snap) {
        if (snap == null) return false;
        String all = normalize(snap.allText());
        return fuzzyContains(all, "预约成功", 2)
                || (all.contains("已预约") && (all.contains("明日") || all.contains("可领取") || all.contains("今日预约")));
    }

    // -------------------- 新增任务：连续看视频奖励 --------------------
    private void runContinuousVideoReward() throws Exception {
        AppState.status = "连续看视频奖励";
        launchDouyinAndWait();
        OcrEngine.Snapshot task = ensureTaskList();
        task = normalizeTaskListToTop("连续看视频任务");

        ContinuousVideoTarget target = findContinuousVideoTarget(task);
        if (target == null || !isTaskTargetSafe(task, target.asTaskTarget())) {
            String previous = taskViewportSignature(task);
            int unchanged = 0;
            for (int i=1; i<=10 && !stopRequested; i++) {
                int[] size = screenSize();
                shellSwipe(size[0]/2, Math.round(size[1]*0.80f), size[0]/2, Math.round(size[1]*0.46f), 420);
                AppState.log("连续看视频任务：当前视口未找到完整任务行，向下浏览 " + i + "/10");
                sleep(850);
                task = ocr.captureTaskBody();
                target = findContinuousVideoTarget(task);
                if (target != null && isTaskTargetSafe(task, target.asTaskTarget())) break;
                String sig = taskViewportSignature(task);
                if (sig.equals(previous)) unchanged++; else unchanged = 0;
                previous = sig;
                if (unchanged >= 2) {
                    AppState.log("连续看视频任务：连续视口内容未变化，可能已到底；仍按规则继续搜索到10次");
                }
            }
        }

        if (target == null || !isTaskTargetSafe(task, target.asTaskTarget())) {
            AppState.log("连续看视频任务已向下搜索10次仍未找到完整任务行；按规则视为本轮已完成，30分钟后再检查");
            return;
        }

        if (target.watchOnly) {
            // “去看视频”表示当前没有可直接领取的阶段奖励。按用户规则不进入视频，直接延后30分钟。
            AppState.log("连续看视频任务当前按钮为‘" + target.button.text + "’，本轮不点击；按完成规则30分钟后再检查");
            return;
        }

        AppState.log("连续看视频奖励可领取: title=" + target.title.text + " button=" + target.button.text
                + " tap=(" + target.button.cx() + "," + target.button.cy() + ")");
        shellTap(target.button.cx(), target.button.cy());
        sleep(1800);
        ensureDouyinForeground("连续看视频奖励点击后");

        OcrEngine.Snapshot after = ocr.captureFull();
        if (closeAnyNonAdPopup(after, "连续看视频领取后弹窗")) {
            AppState.log("连续看视频奖励领取后出现普通弹窗，已关闭");
        } else if (looksLikeTaskList(after)) {
            AppState.log("连续看视频奖励领取后仍在赚钱任务列表");
        } else {
            AppState.log("连续看视频奖励点击后未出现明确弹窗；交由任务结束页面恢复逻辑处理");
        }
    }

    private static final class ContinuousVideoTarget {
        final OcrEngine.OcrRow title;
        final OcrEngine.OcrRow button;
        final boolean watchOnly;
        ContinuousVideoTarget(OcrEngine.OcrRow title, OcrEngine.OcrRow button, boolean watchOnly) {
            this.title = title;
            this.button = button;
            this.watchOnly = watchOnly;
        }
        TaskTarget asTaskTarget() { return new TaskTarget(title, button); }
    }

    private boolean isContinuousVideoTitle(String raw) {
        String t = normalize(raw);
        if (t.isEmpty()) return false;
        if (containsAny(t, "看广告", "指定视频", "签到", "天天领金币")) return false;
        // 账号差异：新人连续看视频7天赚16元 / 连续看视频30天赚36元。
        boolean core = fuzzyContains(t, "连续看视频", 2);
        boolean reward = t.contains("天赚") || (t.contains("天") && t.contains("元"));
        return core && reward;
    }

    private ContinuousVideoTarget findContinuousVideoTarget(OcrEngine.Snapshot snap) {
        List<OcrEngine.OcrRow> candidates = new ArrayList<>();
        candidates.addAll(snap.rows);
        candidates.addAll(snap.elements);
        OcrEngine.OcrRow bestTitle = null;
        OcrEngine.OcrRow bestButton = null;
        boolean watchOnly = false;
        int bestScore = Integer.MAX_VALUE;

        for (OcrEngine.OcrRow title : snap.rows) {
            if (!isContinuousVideoTitle(title.text)) continue;
            for (OcrEngine.OcrRow b : candidates) {
                if (b == title || b.cx() < snap.width * 0.62f) continue;
                int dy = Math.abs(b.cy() - title.cy());
                if (dy > 230) continue;
                String bt = normalize(b.text);
                boolean claim = bt.contains("立即领取") || fuzzyContains(bt, "立即领取", 1);
                boolean watch = bt.contains("去看视频") || fuzzyContains(bt, "去看视频", 1);
                if (!claim && !watch) continue;
                int score = dy + Math.abs(b.bounds.left - title.bounds.right) / 10;
                if (claim) score -= 30; // 同一帧优先执行可领取状态。
                if (score < bestScore) {
                    bestScore = score;
                    bestTitle = title;
                    bestButton = b;
                    watchOnly = watch && !claim;
                }
            }
        }
        return bestTitle == null ? null : new ContinuousVideoTarget(bestTitle, bestButton, watchOnly);
    }

    // -------------------- 任务5：开宝箱 --------------------
    private void runTreasure() throws Exception {
        AppState.status="进入赚钱任务";
        launchDouyinAndWait();
        ensureTaskList();
        // 宝箱是悬浮组件，不能再用“点击领”的模糊匹配。
        // 在 1080x2340 设备上“去领取”与“点击领”的编辑距离太近，旧逻辑会点到下面“天天领金币”的按钮。
        // 现在只接受宝箱自身文案：
        //   1) 点击领xx / 点击领
        //   2) 开宝箱得金币 / 开宝箱领金币
        // 并对动画做最多3帧短重试。
        OcrEngine.Snapshot box = null;
        OcrEngine.OcrRow claim = null;
        String cool = null;
        for (int attempt=1; attempt<=3 && !stopRequested; attempt++) {
            ensureDouyinForeground("识别右下角宝箱");
            box = ocr.captureTreasureBox();
            cool = parseTreasureCooldown(box.allText());
            if (cool != null) {
                AppState.log("宝箱冷却中："+cool+"后可领；自动调度按规则5分钟后复查");
                outcomeHint = TaskScheduleStore.Result.RETRY_5_MIN;
                return;
            }
            claim = findTreasureClaimRow(box);
            if (claim != null) break;
            if (attempt < 3) {
                AppState.log("宝箱第"+attempt+"帧未识别到自身领取文案，等待动画稳定后重试");
                sleep(750);
            }
        }
        if (claim == null) {
            if (box != null) dumpUseful("宝箱ROI",box);
            throw new IllegalStateException("右下角未识别到宝箱自身的领取文案或倒计时；不会用附近“去领取”按钮兜底");
        }
        int x = claim.cx();
        int y = claim.cy();
        AppState.log("宝箱可领取，命中宝箱自身文案=“"+claim.text+"”，点击: ("+x+","+y+")");
        shellTap(x,y); sleep(1800);
        OcrEngine.Snapshot after=ocr.captureFull();
        if (closeAnyNonAdPopup(after, "宝箱领取后弹窗")) {
            AppState.log("宝箱领取后出现普通弹窗，已关闭");
        }
        AppState.log("宝箱本轮领取动作完成；从任务结束时开始5分钟冷却");
    }

    // -------------------- 任务6：逛街赚钱 --------------------
    private void runShopping() throws Exception {
        AppState.status="进入逛街任务";
        launchDouyinAndWait();
        OcrEngine.Snapshot task=ensureTaskList();
        task = normalizeTaskListToTop("逛街任务");
        TaskTarget target=findTaskTargetScrolling(task,
                new String[]{"逛街赚钱","逛衔赚钱","逛街嫌钱","逛街"},new String[]{"去逛街","去逛衔"},10,"逛街任务");
        if (target==null) {
            AppState.log("逛街任务已向下搜索10次仍未找到完整任务行；按规则视为本轮已完成，进入10分钟冷却");
            return;
        }
        AppState.log("逛街任务匹配，点击去逛街: ("+target.button.cx()+","+target.button.cy()+")");
        shellTap(target.button.cx(),target.button.cy()); sleep(2200);
        ensureDouyinForeground("进入逛街得金币");
        OcrEngine.Snapshot enter=ocr.captureFull();
        if (!fuzzyContains(normalize(enter.allText()),"逛街得金币",2)
                && !fuzzyContains(normalize(enter.allText()),"浏览90秒",2)) {
            dumpUseful("逛街进入页",enter);
            throw new IllegalStateException("未确认进入“逛街得金币”页面");
        }

        AppState.status="逛街赚钱100秒";
        long end=SystemClock.elapsedRealtime()+100000;
        boolean up=true; int count=0;
        while (!stopRequested && SystemClock.elapsedRealtime()<end) {
            int[] size=screenSize();
            int x=size[0]/2+ThreadLocalRandom.current().nextInt(-30,31);
            int yTop=Math.round(size[1]*0.30f), yBottom=Math.round(size[1]*0.79f);
            if (up) shellSwipe(x,yBottom,x,yTop,ThreadLocalRandom.current().nextInt(360,521));
            else shellSwipe(x,yTop,x,yBottom,ThreadLocalRandom.current().nextInt(360,521));
            count++;
            AppState.log("逛街赚钱第"+count+"次"+(up?"上滑":"下滑")+"；约5秒后反向");
            up=!up;
            long remain=end-SystemClock.elapsedRealtime();
            if (remain>0) sleep(Math.min(remain,ThreadLocalRandom.current().nextLong(4500,5601)));
        }
        if (stopRequested) return;
        AppState.log("逛街100秒完成，开始返回任务列表");
        returnToTaskList("逛街完成");
        AppState.log("逛街赚钱本轮完成；从任务结束时开始10分钟冷却");
    }

    // -------------------- 页面导航 / 识别 --------------------
    private void launchDouyinAndWait() throws Exception {
        if (isTargetForeground()) {
            // The selected original/clone instance is already in front: preserve the current page.
            return;
        }
        int userId = targetUserId();
        if (userId < 0) throw new IllegalStateException("双开目标用户不可用，请回助手界面重新检测双开");
        Intent launch = getPackageManager().getLaunchIntentForPackage(DY);
        ComponentName component = launch == null ? null : launch.getComponent();
        if (component == null) throw new IllegalStateException("未安装抖音极速版或无法解析启动 Activity");
        ShizukuShell.Result r = ShizukuShell.exec("am start --user " + userId + " -n "
                + component.flattenToShortString() + " >/dev/null");
        if (!r.ok()) throw new IllegalStateException("拉起" + targetLabelForRun() + "抖音失败: " + r.output);
        long deadline = SystemClock.elapsedRealtime() + 8000;
        while (!stopRequested && SystemClock.elapsedRealtime() < deadline) {
            ForegroundState fs = currentForeground();
            if (isTargetForeground(fs)) {
                AppState.log(targetLabelForRun() + "抖音前台已确认: " + fs.packageName
                        + "@u" + (fs.userId < 0 ? "?" : fs.userId) + "--" + fs.activityName);
                sleep(1000);
                return;
            }
            sleep(400);
        }
        ForegroundState fs = currentForeground();
        throw new IllegalStateException("拉起后8秒仍未确认" + targetLabelForRun()
                + "抖音处于前台，实际=" + fs.packageName + "@u" + fs.userId);
    }

    private OcrEngine.Snapshot ensureTaskList() throws Exception {
        return ensureTaskList(false);
    }

    /** preserveContinuousSignPopup=true 时，连续签到弹窗属于任务流程，不允许通用恢复逻辑关闭。 */
    private OcrEngine.Snapshot ensureTaskList(boolean preserveContinuousSignPopup) throws Exception {
        int[] moneyPoint = navPoint("money", 0.50f, 0.950f);
        int moneyX = moneyPoint[0], moneyY = moneyPoint[1];
        boolean calibrationTried = false;
        int backAttempts = 0;
        boolean restarted = false;

        // 页面恢复规则：
        // 1) 任务列表不再只依赖顶部“赚钱任务”四个字。原版/双开都同时使用
        //    “赚钱任务”标题 + “金币收益/现金收益/去提现/详情”结构锚点确认。
        // 2) 首页点击“赚钱”后给双开 WebView/活动页更长的稳定时间，并连续确认，
        //    不会因为一次 OCR 漏字就立刻 BACK。
        // 3) 未知页先尝试关闭普通弹窗，再最多 BACK 两次；仍无法识别才重启目标实例。
        for (int attempt = 1; attempt <= 10 && !stopRequested; attempt++) {
            if (!isTargetForeground()) launchDouyinAndWait();
            ensureDouyinForeground("进入任务列表");

            OcrEngine.Snapshot task = probeTaskListSnapshot();
            if (task != null) {
                // “已确认任务列表”本身不能再作为关闭弹窗的触发条件。
                // 只有全屏 OCR 同时命中强弹窗语义时才允许关闭，绝不因为任务列表里出现一个 X
                // 或“连续签到/明日签到”等普通任务文字就去点固定坐标。
                OcrEngine.Snapshot full = ocr.captureFull();
                if (preserveContinuousSignPopup && looksLikeContinuousSignPopup(full)) {
                    AppState.log("赚钱任务页检测到连续签到弹窗；签到流程保留弹窗，不执行自动关闭");
                    return task;
                }
                if (closeAnyNonAdPopup(full, "任务列表弹窗")) {
                    AppState.log("赚钱任务页上方识别到强认证普通弹窗，已关闭；原地重新确认任务列表");
                    sleep(700);
                    continue;
                }
                AppState.log("已确认当前位置为抖音‘赚钱任务’列表，直接继续当前任务");
                return task;
            }

            OcrEngine.Snapshot homeRoi = ocr.captureHomeNav();
            String homeText = normalize(homeRoi.allText());
            boolean onHome = findTextPoint(homeRoi, "首页") != null || fuzzyContains(homeText, "首页", 1);
            if (onHome) {
                if (!calibrationTried && !hasValidNavProfile()) {
                    calibrationTried = true;
                    maybeCalibrateBottomNav();
                    moneyPoint = navPoint("money", 0.50f, 0.950f);
                    moneyX = moneyPoint[0]; moneyY = moneyPoint[1];
                }
                AppState.log("当前位置为首页，点击底栏‘赚钱’: (" + moneyX + "," + moneyY + ")");
                shellTap(moneyX, moneyY);

                // 双开实例偶尔比原版慢，且标题 OCR 会偶发漏识别。最多约 4 秒只做确认，
                // 期间不执行 BACK，避免刚进入列表就被错误退回首页。
                for (int poll = 1; poll <= 4 && !stopRequested; poll++) {
                    sleep(900);
                    task = probeTaskListSnapshot();
                    if (task != null) {
                        OcrEngine.Snapshot full = ocr.captureFull();
                        if (preserveContinuousSignPopup && looksLikeContinuousSignPopup(full)) {
                            AppState.log("进入赚钱页后检测到连续签到弹窗；签到流程保留弹窗，不执行自动关闭");
                            return task;
                        }
                        if (closeAnyNonAdPopup(full, "任务列表弹窗")) {
                            AppState.log("进入赚钱页后识别到强认证普通弹窗，已关闭；继续原地确认");
                            continue;
                        }
                        AppState.log("点击‘赚钱’后已确认进入任务列表（确认 " + poll + "/4）");
                        return task;
                    }
                }
                AppState.log("点击‘赚钱’后暂未确认任务列表；不立即判失败，进入页面恢复流程");
                backAttempts = 0;
                continue;
            }

            // 在非广告任务的页面恢复阶段，先尝试识别并关闭普通阻塞弹窗。
            OcrEngine.Snapshot full = ocr.captureFull();
            if (preserveContinuousSignPopup && looksLikeContinuousSignPopup(full)) {
                AppState.log("页面恢复阶段检测到连续签到弹窗；签到流程保留弹窗并直接接管");
                return ocr.captureTaskBody();
            }
            if (closeAnyNonAdPopup(full, "页面恢复弹窗")) {
                AppState.log("当前位置存在普通弹窗，已关闭后重新识别页面");
                sleep(700);
                continue;
            }

            // 再做一次结构确认，防止上一帧 OCR 正好丢失收益栏。
            sleep(450);
            task = probeTaskListSnapshot();
            if (task != null) {
                AppState.log("第二帧通过任务列表结构锚点确认成功，不执行BACK");
                return task;
            }

            if (backAttempts < 2) {
                backAttempts++;
                AppState.log("当前位置既非首页也非赚钱任务列表，执行BACK恢复 " + backAttempts + "/2");
                shellBack();
                sleep(1100);
                continue;
            }

            if (!restarted) {
                restarted = true;
                backAttempts = 0;
                AppState.log("两次BACK后仍无法识别页面，重启" + targetLabelForRun() + "抖音后重新进入赚钱任务");
                forceRestartDouyin();
                sleep(1400);
                continue;
            }

            if (attempt <= 9) {
                AppState.log("重启后暂未识别首页/任务列表，使用已校准赚钱入口兜底一次: ("+moneyX+","+moneyY+")");
                shellTap(moneyX, moneyY);
                sleep(1800);
            }
        }
        throw new IllegalStateException("无法恢复到‘赚钱任务’列表");
    }

    /**
     * 任务列表双通道确认。标题 OCR 命中最快；标题漏识别时再检查顶部收益结构。
     * 这是针对系统双开/XSpace 的关键页面识别兜底。
     */
    private OcrEngine.Snapshot probeTaskListSnapshot() throws Exception {
        OcrEngine.Snapshot title = ocr.captureTaskTitle();
        if (fuzzyContains(normalize(title.allText()), "赚钱任务", 1)) {
            return ocr.captureTaskList();
        }

        OcrEngine.Snapshot header = ocr.captureTaskHeader();
        if (looksLikeTaskListHeader(header)) {
            AppState.log("顶部‘赚钱任务’标题本帧未命中，但通过收益栏结构锚点确认任务列表");
            return ocr.captureTaskList();
        }
        return null;
    }

    private boolean looksLikeTaskListHeader(OcrEngine.Snapshot s) {
        if (s == null) return false;
        String all = normalize(s.allText());
        boolean coin = fuzzyContains(all, "金币收益", 1);
        boolean cash = fuzzyContains(all, "现金收益", 1);
        boolean withdraw = fuzzyContains(all, "去提现", 1);
        boolean detail = fuzzyContains(all, "详情", 1);
        // 两个收益标题同时出现最强；若 OCR 漏一个，另一个收益标题 + 去提现/详情也足够。
        return (coin && cash) || ((coin || cash) && (withdraw || detail));
    }

    private void navigateToVideoFeed() throws Exception {
        // v1.7：视频任务只在进入阶段做一次导航校正，进入视频流后不再周期 OCR。
        // 用户实机确认最稳定的复位方式：消息 -> 首页。
        ensureDouyinForeground("进入首页视频流");
        int[] size = screenSize();
        if (!hasValidNavProfile()) maybeCalibrateBottomNav();
        int[] messagePoint = navPoint("message", 0.70f, 0.952f);
        int[] homePoint = navPoint("home", 0.095f, 0.952f);
        int messageX = messagePoint[0];
        int homeX = homePoint[0];
        int navY = Math.round((messagePoint[1] + homePoint[1]) / 2f);

        AppState.log("视频导航：直接点击底栏‘消息’: (" + messageX + "," + navY + ")");
        shellTap(messageX, navY);
        sleep(1300);
        if (stopRequested) return;

        AppState.log("视频导航：直接点击底栏‘首页’: (" + homeX + "," + navY + ")");
        shellTap(homeX, navY);
        sleep(3000);
        if (stopRequested) return;

        // 只在这一阶段识别左下角。若看到“返回”，说明落在双列贴文页，点返回后 3 秒再看一次。
        // 一旦不再看到“返回”（最好能看到“首页”），就直接进入持续滑动，不再 OCR。
        for (int verify = 1; verify <= 4 && !stopRequested; verify++) {
            OcrEngine.Snapshot left = ocr.captureHomeNav();
            String leftText = normalize(left.allText());
            int[] back = findTextPoint(left, "返回");
            int[] home = findTextPoint(left, "首页");

            if (back != null || fuzzyContains(leftText, "返回", 1)) {
                int bx = back != null ? back[0] : homeX;
                int by = back != null ? back[1] : navY;
                AppState.log("视频导航校正#" + verify + "：左下角显示‘返回’，点击返回: (" + bx + "," + by + ")");
                shellTap(bx, by);
                sleep(3000);
                continue;
            }

            if (home != null || fuzzyContains(leftText, "首页", 1)) {
                AppState.log("视频导航校正#" + verify + "：左下角显示‘首页’，确认进入视频流；之后不再OCR");
            } else {
                AppState.log("视频导航校正#" + verify + "：未识别到‘返回’，按视频流处理；之后不再OCR");
            }
            return;
        }

        // 连续多次都看到“返回”才认为导航异常，避免进入贴文页后一直盲刷。
        throw new IllegalStateException("视频导航连续多次仍停留在‘返回’贴文页");
    }

    /**
     * 首次运行/分辨率变化后的底栏自动校准。
     * 只保存本机坐标与屏幕尺寸；同一设备后续任务直接读取，不重复 OCR。
     */
    private void maybeCalibrateBottomNav() {
        try {
            int[] size = screenSize();
            OcrEngine.Snapshot bottom = ocr.captureBottomNav();
            int[] home = findTextPoint(bottom, "首页");
            int[] message = findTextPoint(bottom, "消息");
            int[] money = findTextPoint(bottom, "赚钱");
            int[] me = findTextPoint(bottom, "我");

            // 至少识别首页+消息两个稳定锚点才写入，避免在任务页/弹窗页把错误坐标持久化。
            if (home == null || message == null) {
                AppState.log("设备底栏首次校准：当前页面未同时识别到‘首页/消息’，本次不写入配置，继续使用比例坐标");
                return;
            }
            int navY = Math.round((home[1] + message[1]) / 2f);
            int moneyX = money != null ? money[0] : Math.round(size[0] * 0.50f);
            int moneyY = money != null ? money[1] : navY;
            int meX = me != null ? me[0] : Math.round(size[0] * 0.90f);
            int meY = me != null ? me[1] : navY;

            getSharedPreferences(PROFILE_PREFS, MODE_PRIVATE).edit()
                    .putBoolean("valid", true)
                    .putInt("screenW", size[0]).putInt("screenH", size[1])
                    .putInt("homeX", home[0]).putInt("homeY", home[1])
                    .putInt("messageX", message[0]).putInt("messageY", message[1])
                    .putInt("moneyX", moneyX).putInt("moneyY", moneyY)
                    .putInt("meX", meX).putInt("meY", meY)
                    .apply();
            AppState.log("设备底栏首次校准完成并已保存: screen="+size[0]+"x"+size[1]
                    +" home=("+home[0]+","+home[1]+") money=("+moneyX+","+moneyY+") message=("+message[0]+","+message[1]+")");
        } catch (Throwable e) {
            AppState.log("设备底栏首次校准失败，继续使用比例坐标: " + e.getClass().getSimpleName());
        }
    }

    private boolean hasValidNavProfile() {
        try {
            int[] size = screenSize();
            SharedPreferences sp = getSharedPreferences(PROFILE_PREFS, MODE_PRIVATE);
            return sp.getBoolean("valid", false)
                    && sp.getInt("screenW", -1) == size[0]
                    && sp.getInt("screenH", -1) == size[1];
        } catch (Throwable ignored) { return false; }
    }

    private int[] navPoint(String key, float defaultXRatio, float defaultYRatio) throws Exception {
        int[] size = screenSize();
        SharedPreferences sp = getSharedPreferences(PROFILE_PREFS, MODE_PRIVATE);
        if (sp.getBoolean("valid", false)
                && sp.getInt("screenW", -1) == size[0]
                && sp.getInt("screenH", -1) == size[1]) {
            int x = sp.getInt(key+"X", -1), y = sp.getInt(key+"Y", -1);
            if (x > 0 && y > 0 && x < size[0] && y < size[1]) return new int[]{x,y};
        }
        return new int[]{Math.round(size[0]*defaultXRatio), Math.round(size[1]*defaultYRatio)};
    }

    private boolean looksLikeTaskList(OcrEngine.Snapshot s) {
        if (s == null) return false;
        // 系统双开偶发漏掉“赚钱任务”标题时，收益栏结构本身即可确认任务列表。
        if (looksLikeTaskListHeader(s)) return true;
        String all = normalize(s.allText());
        int score = 0;
        if (fuzzyContains(all, "赚钱任务", 1)) score += 2;
        if (containsAny(all, "金币收益", "现金收益")) score++;
        if (containsAny(all, "限时任务", "日常任务")) score++;
        if (fuzzyContains(all, "看广告赚金币", 2)) score++;
        if (fuzzyContains(all, "新人签到领金币", 2)) score++;
        if (fuzzyContains(all, "天天领金币", 2)) score++;
        if (fuzzyContains(all, "逛街赚钱", 2)) score++;
        return score >= 3;
    }

    private boolean looksLikeSignPopup(OcrEngine.Snapshot s) {
        String all = normalize(s.allText());
        // v1.4 的模糊组合仍可能把任务列表文字误认为签到弹窗。
        // 现在把“打开签到提醒”设为硬锚点：这是首次签到弹窗特有文字，任务列表本身不会出现。
        boolean openReminder = fuzzyContains(all, "打开签到提醒", 1);
        boolean popupContext = fuzzyContains(all, "明日签到", 2)
                || fuzzyContains(all, "签到提醒", 1)
                || fuzzyContains(all, "签到结束还剩", 2)
                || all.contains("12400");
        return openReminder && popupContext;
    }

    /**
     * 另一类账号没有“新人签到领金币”任务行，而是在赚钱页直接弹
     * “连续签到赚大钱 / 已经连续签到N天 / 签到领xxx”。
     */
    private boolean looksLikeContinuousSignPopup(OcrEngine.Snapshot s) {
        if (s == null) return false;
        // 不能只看整屏是否同时出现“连续签到…”和“签到领…”。任务列表本身可能同时显示
        // 这些词，旧逻辑就会误认为弹窗。现在要求两段文字都落在典型中央卡片区域，
        // 且“签到领”位于标题下方，才认定为真正的连续签到弹窗。
        OcrEngine.OcrRow title = null, claim = null;
        List<OcrEngine.OcrRow> all = new ArrayList<>();
        all.addAll(s.rows); all.addAll(s.elements);
        for (OcrEngine.OcrRow r : all) {
            String t = normalize(r.text);
            if (r.cx() >= s.width * 0.16f && r.cx() <= s.width * 0.84f
                    && r.cy() >= s.height * 0.18f && r.cy() <= s.height * 0.46f
                    && (fuzzyContains(t, "连续签到赚大钱", 2) || fuzzyContains(t, "已经连续签到", 2))) {
                title = r;
                break;
            }
        }
        if (title == null) return false;
        for (OcrEngine.OcrRow r : all) {
            String t = normalize(r.text);
            if (r.cx() >= s.width * 0.12f && r.cx() <= s.width * 0.88f
                    && r.cy() >= s.height * 0.45f && r.cy() <= s.height * 0.74f
                    && r.cy() > title.cy() + s.height * 0.07f
                    && fuzzyContains(t, "签到领", 1)) {
                claim = r;
                break;
            }
        }
        return claim != null;
    }

    private void claimContinuousSignPopup(OcrEngine.Snapshot popup, String stage) throws Exception {
        int[] claim = findTextPointInRegion(popup, "签到领", 0.10f, 0.42f, 0.90f, 0.73f, 2);
        if (claim == null) {
            // 某些字体会把“签到领688”拆成多个 element，再用“签到”做受限区域兜底。
            claim = findTextPointInRegion(popup, "签到", 0.10f, 0.48f, 0.90f, 0.72f, 1);
        }
        if (claim == null) throw new IllegalStateException("识别到连续签到弹窗，但未找到“签到领”按钮");
        AppState.log(stage + "识别到“连续签到赚大钱”签到弹窗，点击签到按钮: (" + claim[0] + "," + claim[1] + ")");
        shellTap(claim[0], claim[1]);
        sleep(1600);
        ensureDouyinForeground("连续签到领取后");

        OcrEngine.Snapshot after = ocr.captureFull();
        if (looksLikeRewardPopup(after)
                || fuzzyContains(normalize(after.allText()), "签到成功", 2)
                || fuzzyContains(normalize(after.allText()), "恭喜", 1)) {
            AppState.log("连续签到领取后出现奖励结果弹窗，优先X关闭；本次签到按成功处理");
            closePopupPreferX(after, "连续签到奖励弹窗");
            return;
        }
        if (looksLikeTaskList(after) && !looksLikeContinuousSignPopup(after)) {
            AppState.log("连续签到按钮点击后已回赚钱任务列表，本次签到成功");
            return;
        }
        if (!looksLikeContinuousSignPopup(after)) {
            AppState.log("连续签到按钮点击后原签到弹窗已消失，本次签到按成功处理");
            return;
        }
        throw new IllegalStateException("连续签到弹窗点击后仍保持原状态");
    }

    private boolean looksLikeRewardPopup(OcrEngine.Snapshot s) {
        String all = normalize(s.allText());
        return fuzzyContains(all, "恭喜累计获得奖励", 2)
                || fuzzyContains(all, "评价并收下金币", 2);
    }


    /** 普通流程可直接 BACK 关闭的活动阻塞弹窗；广告循环中不调用此逻辑。 */
    private boolean looksLikeBlockingModal(OcrEngine.Snapshot s) {
        String all = normalize(s.allText());
        boolean quiz = fuzzyContains(all, "前往答题", 2)
                || fuzzyContains(all, "百万英雄", 2)
                || fuzzyContains(all, "距离开始还有", 2);
        boolean event = fuzzyContains(all, "参与必有奖", 2)
                && (all.contains("分钟") || all.contains("秒") || fuzzyContains(all, "本场", 1));
        return quiz || event;
    }

    /** 广告结束后“再看一个视频额外获得 +xxx 金币 / 领取奖励 / 坚持退出”。 */
    private boolean looksLikeAdBonusPopup(OcrEngine.Snapshot s) {
        String all = normalize(s.allText());
        // 必须出现“再看一个视频”这个核心句，再配合至少一个动作按钮；“额外获得”单独出现不再算继续广告。
        boolean moreVideo = fuzzyContains(all, "再看一个视频", 2);
        boolean actions = fuzzyContains(all, "领取奖励", 1)
                || fuzzyContains(all, "坚持退出", 1);
        return moreVideo && actions;
    }

    private boolean looksLikeVideoBottomNav(OcrEngine.Snapshot s) {
        String all = normalize(s.allText());
        int count = 0;
        for (String m : new String[]{"首页", "朋友", "赚钱", "消息", "我"}) if (all.contains(m)) count++;
        return count >= 3;
    }

    /**
     * 广告任务专用强匹配。必须明确包含“广告”锚点，并同时具有金币/奖励语义。
     * 这样不会把“连续刷指定视频赚金币”“双重奖励机制，看越多赚”误判为广告任务。
     */
    private boolean isAdTaskTitle(String raw) {
        String t = normalize(raw);
        if (t.isEmpty()) return false;
        if (containsAny(t, "连续刷指定视频", "指定视频", "双重奖励机制")) return false;
        boolean adAnchor = t.contains("广告");
        boolean rewardAnchor = t.contains("金币") || t.contains("20000")
                || fuzzyContains(t, "赚金币", 1) || fuzzyContains(t, "賺金币", 1);
        // OCR 有时会把“赚金币”拆到下一行，只要本行明确是“看广告”也允许进入候选；
        // 但“广告”本身是不可缺少的强锚点，因此不会命中“连续刷指定视频”。
        boolean watchAdAnchor = fuzzyContains(t, "看广告", 1);
        return adAnchor && (rewardAnchor || watchAdAnchor);
    }

    private TaskTarget findAdTaskTarget(OcrEngine.Snapshot snap) {
        OcrEngine.OcrRow title = null;
        for (OcrEngine.OcrRow r : snap.rows) {
            if (!isAdTaskTitle(r.text)) continue;
            if (title == null || r.bounds.left < title.bounds.left) title = r;
        }
        if (title == null) return null;

        OcrEngine.OcrRow button = null;
        int best = Integer.MAX_VALUE;
        List<OcrEngine.OcrRow> candidates = new ArrayList<>();
        candidates.addAll(snap.rows); candidates.addAll(snap.elements);
        int dyLimit = Math.max(Math.round(snap.height * 0.08f), title.bounds.height() * 4);
        for (OcrEngine.OcrRow r : candidates) {
            if (r.cx() < snap.width * 0.62f) continue;
            int dy = Math.abs(r.cy() - title.cy());
            if (dy > dyLimit) continue;
            String t = normalize(r.text);
            boolean hit = fuzzyContains(t, "去领取", 1) || t.equals("领取");
            if (!hit) continue;
            int score = dy + Math.abs(r.bounds.left - title.bounds.right) / 10;
            if (score < best) { best = score; button = r; }
        }
        return button == null ? null : new TaskTarget(title, button);
    }

    /** 小步长逐屏找广告任务，避免在短屏设备上一口气滑过目标行。 */
    private TaskTarget findAdTaskTargetScrolling(OcrEngine.Snapshot first, int maxScrolls) throws Exception {
        OcrEngine.Snapshot snap = first;
        TaskTarget target = findAdTaskTarget(snap);
        if (target != null && isTaskTargetSafe(snap, target)) return target;
        String previous = taskViewportSignature(snap);
        int unchanged = 0;

        for (int i=1; i<=maxScrolls && !stopRequested; i++) {
            String cooldown = findAdCooldownNearTitle(snap);
            if (cooldown != null) {
                AppState.log("广告任务：已找到广告任务行，但处于冷却="+cooldown);
                outcomeHint = TaskScheduleStore.Result.RETRY_5_MIN;
                return null;
            }
            String reason = target == null ? "当前视口未找到广告任务完整行" : "广告任务行靠近底部/显示不完整";
            int[] size = screenSize();
            // 统一最多10次搜索。每次移动约25%屏高，保留足够重叠，同时覆盖更长的任务列表。
            shellSwipe(size[0]/2, Math.round(size[1]*0.80f), size[0]/2, Math.round(size[1]*0.55f), 400);
            AppState.log("广告任务："+reason+"，小步向下浏览 " + i + "/" + maxScrolls);
            sleep(850);
            snap = ocr.captureTaskBody();
            target = findAdTaskTarget(snap);
            if (target != null && isTaskTargetSafe(snap, target)) {
                AppState.log("广告任务：找到强认证完整任务行 title="+target.title.text+" button="+target.button.text+" y="+target.button.cy());
                return target;
            }
            String sig = taskViewportSignature(snap);
            if (sig.equals(previous)) unchanged++; else unchanged = 0;
            previous = sig;
            if (unchanged >= 2) {
                AppState.log("广告任务：连续视口内容未变化，可能已到底；仍按规则继续搜索到" + maxScrolls + "次");
            }
        }
        return null;
    }

    private String findAdCooldownNearTitle(OcrEngine.Snapshot snap) {
        OcrEngine.OcrRow title = null;
        for (OcrEngine.OcrRow r : snap.rows) {
            if (isAdTaskTitle(r.text)) { title = r; break; }
        }
        if (title == null) return null;
        Pattern p = Pattern.compile("(?<!\\d)(\\d{1,2}:\\d{2})(?!\\d)");
        int dyLimit = Math.max(Math.round(snap.height * 0.08f), 170);
        for (OcrEngine.OcrRow r : snap.rows) {
            if (r.cx() < snap.width * 0.62f || Math.abs(r.cy() - title.cy()) > dyLimit) continue;
            Matcher m = p.matcher(r.text);
            if (m.find()) return m.group(1);
        }
        return null;
    }

    /** 宝箱专用动作识别：禁止把附近任务行的“去领取”当成宝箱。 */
    private OcrEngine.OcrRow findTreasureClaimRow(OcrEngine.Snapshot snap) {
        List<OcrEngine.OcrRow> all = new ArrayList<>();
        all.addAll(snap.rows); all.addAll(snap.elements);
        OcrEngine.OcrRow best = null;
        int bestScore = Integer.MAX_VALUE;
        OcrEngine.OcrRow immediate = null;
        OcrEngine.OcrRow immediateCoins = null;

        for (OcrEngine.OcrRow r : all) {
            // 宝箱悬浮层始终在右侧，位置强约束用于隔离下面普通任务列表。
            if (r.cx() < snap.width * 0.70f || r.cy() < snap.height * 0.66f) continue;
            String t = normalize(r.text);
            if (t.contains("去领取") || t.contains("天天领金币")) continue;

            if (fuzzyContains(t, "马上点击", 1)) immediate = r;
            if (t.matches(".*领\\s*\\d{1,5}\\s*金币.*")) immediateCoins = r;

            boolean clickClaim = t.contains("点击领") || t.matches(".*点击领\\d+.*");
            boolean chestLabel = fuzzyContains(t, "开宝箱得金币", 2) || fuzzyContains(t, "开宝箱领金币", 2);
            if (!clickClaim && !chestLabel) continue;

            int score = Math.abs(r.cx() - Math.round(snap.width * 0.86f));
            if (chestLabel) score -= 100;
            if (score < bestScore) { bestScore = score; best = r; }
        }

        // 新增形态：右下角黄色浮层分两行 OCR 为“马上点击” + “领65金币”。
        // 必须两条同时存在且垂直距离接近，避免把普通任务奖励文字误认为宝箱。
        if (immediate != null && immediateCoins != null
                && Math.abs(immediate.cy() - immediateCoins.cy()) <= Math.round(snap.height * 0.075f)) {
            return immediateCoins;
        }
        return best;
    }

    private static final class SignSearchResult {
        final TaskTarget target;
        final boolean completed;
        SignSearchResult(TaskTarget target, boolean completed) {
            this.target = target; this.completed = completed;
        }
    }

    /**
     * 签到任务标题必须是明确的“新人签到领金币 / 签到领金币”。
     * 不再使用“同时出现签到+金币”这种宽松组合，避免 OCR 把相邻行拼接后误把
     * “明日签到”“天天领金币”等其它任务当成签到任务。
     */
    private boolean isSignTaskTitleText(String raw) {
        String t = normalize(raw);
        if (t.isEmpty()) return false;
        if (containsAny(t, "天天领金币", "7天签到", "签到必拿", "连续签到", "赚大钱",
                "明日签到", "明天签到", "去查看", "去领取", "去预约")) return false;
        return fuzzyContains(t, "新人签到领金币", 2)
                || fuzzyContains(t, "签到领金币", 1);
    }

    /** 已完成账号常见形态：标题直接变成“明日签到/明天签到”，右侧为“去查看”。 */
    private boolean isSignCompletedTitleText(String raw) {
        String t = normalize(raw);
        if (t.isEmpty()) return false;
        if (containsAny(t, "天天领金币", "7天签到", "签到必拿", "连续签到")) return false;
        return fuzzyContains(t, "明日签到", 1)
                || fuzzyContains(t, "明天签到", 1)
                || fuzzyContains(t, "今日已签到", 1);
    }

    private boolean isSignActionButtonText(String raw) {
        String t = normalize(raw);
        if (t.isEmpty() || t.length() > 6) return false;
        if (containsAny(t, "查看", "领取", "预约", "已签到")) return false;
        return t.contains("去签到") || fuzzyContains(t, "去签到", 1);
    }

    private boolean isSignDoneButtonText(String raw) {
        String t = normalize(raw);
        if (t.isEmpty() || t.length() > 7) return false;
        return t.contains("去查看") || fuzzyContains(t, "去查看", 1)
                || t.contains("已签到") || fuzzyContains(t, "已签到", 1);
    }

    /**
     * 同一任务行配对阈值改成按屏幕高度缩放，并限制上限。
     * 旧版固定 220px 在 1080x2340 上跨度过大，可能把下一条“天天领金币”的按钮配给上一行。
     */
    private int signSameRowMaxDy(OcrEngine.Snapshot snap) {
        return Math.max(72, Math.min(150, Math.round(snap.height * 0.045f)));
    }

    private boolean signRowsAligned(OcrEngine.Snapshot snap, OcrEngine.OcrRow title, OcrEngine.OcrRow button) {
        if (title == null || button == null) return false;
        if (button.cx() < snap.width * 0.62f) return false;
        if (Math.abs(button.cy() - title.cy()) > signSameRowMaxDy(snap)) return false;
        // 按钮应位于标题右侧区域；给 OCR 宽框留少量重叠余量。
        return button.cx() > title.cx() + Math.round(snap.width * 0.18f);
    }

    private SignSearchResult findSignTaskTarget(OcrEngine.Snapshot snap) {
        if (snap == null) return new SignSearchResult(null, false);

        List<OcrEngine.OcrRow> all = new ArrayList<>();
        all.addAll(snap.rows);
        all.addAll(snap.elements);

        // 先识别“明日签到/明天签到 + 去查看”。这是最强的“今日已完成”信号，
        // 一旦命中就直接结束签到任务，不再继续向下寻找，避免误点天天领金币。
        for (OcrEngine.OcrRow title : snap.rows) {
            if (!isSignCompletedTitleText(title.text) || title.cx() > snap.width * 0.68f) continue;
            for (OcrEngine.OcrRow b : all) {
                if (b == title || !isSignDoneButtonText(b.text)) continue;
                if (signRowsAligned(snap, title, b)) {
                    AppState.log("签到任务检测到已完成状态: title=" + title.text + " button=" + b.text);
                    return new SignSearchResult(null, true);
                }
            }
        }

        // 第二种完成形态：标题仍然是“新人签到领金币/签到领金币”，但右侧已经变成“去查看”。
        // 这个状态优先级必须高于“去签到”候选，命中同一行后立即视为今日完成，避免继续搜索误点。
        for (OcrEngine.OcrRow title : snap.rows) {
            if (!isSignTaskTitleText(title.text) || title.cx() > snap.width * 0.68f) continue;
            for (OcrEngine.OcrRow b : all) {
                if (b == title || !isSignDoneButtonText(b.text)) continue;
                if (signRowsAligned(snap, title, b)) {
                    AppState.log("签到任务检测到已完成状态: title=" + title.text + " button=" + b.text
                            + "；右侧‘去查看’表示今日已签到，直接移出今日执行列表");
                    return new SignSearchResult(null, true);
                }
            }
        }

        TaskTarget bestTarget = null;
        int bestScore = Integer.MAX_VALUE;

        for (OcrEngine.OcrRow title : snap.rows) {
            if (!isSignTaskTitleText(title.text)) continue;
            if (title.cx() > snap.width * 0.68f) continue;

            for (OcrEngine.OcrRow b : all) {
                if (b == title || !signRowsAligned(snap, title, b) || !isSignActionButtonText(b.text)) continue;
                int dy = Math.abs(b.cy() - title.cy());
                TaskTarget candidate = new TaskTarget(title, b);
                // 明确要求“新人签到领金币/签到领金币”同行右侧为“去签到”才允许点击。
                if (!isTaskTargetSafe(snap, candidate)) continue;
                if (dy < bestScore) {
                    bestScore = dy;
                    bestTarget = candidate;
                }
            }
        }

        if (bestTarget != null) return new SignSearchResult(bestTarget, false);
        return new SignSearchResult(null, false);
    }

    private SignSearchResult findSignTaskTargetScrolling(OcrEngine.Snapshot first, int maxScrolls) throws Exception {
        OcrEngine.Snapshot snap = first;
        SignSearchResult result = findSignTaskTarget(snap);
        if (result.target != null || result.completed) return result;

        String previous = taskViewportSignature(snap);
        int unchanged = 0;
        for (int i=1; i<=maxScrolls && !stopRequested; i++) {
            int[] size = screenSize();
            shellSwipe(size[0]/2, Math.round(size[1]*0.80f), size[0]/2, Math.round(size[1]*0.46f), 420);
            AppState.log("签到任务：未找到‘签到领金币 → 去签到’完整行，任务列表向下浏览 " + i + "/" + maxScrolls);
            sleep(850);
            snap = ocr.captureTaskBody();
            result = findSignTaskTarget(snap);
            if (result.target != null || result.completed) return result;
            String sig = taskViewportSignature(snap);
            if (sig.equals(previous)) unchanged++; else unchanged = 0;
            previous = sig;
            if (unchanged >= 2) {
                AppState.log("签到任务：连续视口内容未变化，可能已到底；仍按规则继续搜索到" + maxScrolls + "次");
            }
        }
        return result;
    }

    private TaskTarget findTaskTarget(OcrEngine.Snapshot snap, String[] titleWords, String[] buttonWords) {
        OcrEngine.OcrRow title = null;
        int bestTitle = Integer.MAX_VALUE;
        for (OcrEngine.OcrRow r : snap.rows) {
            String t = normalize(r.text);
            for (String word : titleWords) {
                String nw = normalize(word);
                int tolerance = taskTitleTolerance(nw);
                int d = fuzzySubstringDistance(t, nw, tolerance);
                if (d >= 0 && d < bestTitle) { title = r; bestTitle = d; }
            }
        }
        if (title == null) return null;

        OcrEngine.OcrRow button = null;
        int best = Integer.MAX_VALUE;
        List<OcrEngine.OcrRow> candidates = new ArrayList<>();
        candidates.addAll(snap.rows); candidates.addAll(snap.elements);
        for (OcrEngine.OcrRow r : candidates) {
            if (r.cx() < snap.width * 0.62f) continue;
            int dy = Math.abs(r.cy() - title.cy());
            if (dy > Math.max(190, title.bounds.height() * 4)) continue;
            String t = normalize(r.text);
            boolean hit = false;
            for (String b : buttonWords) if (fuzzyContains(t, normalize(b), 1)) { hit = true; break; }
            if (!hit) continue;
            int score = dy + Math.abs(r.bounds.left - title.bounds.right) / 10;
            if (score < best) { best = score; button = r; }
        }
        return button == null ? null : new TaskTarget(title, button);
    }

    /**
     * 只有“签到领金币”和“天天预约领金币”在一次执行结束后主动退回首页。
     * 这样这两个容易受列表位置/相似任务影响的每日任务完成或失败后，下一项会从首页重新进入；
     * 其它任务继续沿用前一版的高效模式：保持在赚钱任务列表，直接衔接下一项。
     */
    private boolean isDailyHomeResetAction(String action) {
        return ACTION_SIGN.equals(action) || ACTION_RESERVE.equals(action);
    }

    private boolean isDailyHomeResetTask(TaskScheduleStore.TaskId task) {
        return task == TaskScheduleStore.TaskId.SIGN || task == TaskScheduleStore.TaskId.RESERVE;
    }

    private void finishDailyTaskAtHome(String stage) throws Exception {
        if (stopRequested || schedulerStopRequested) return;
        AppState.status = "每日任务收尾回首页";

        try {
            // ensureTaskList 会先关闭普通弹窗，再把预约子页/签到结果页恢复到赚钱任务列表。
            OcrEngine.Snapshot task = ensureTaskList();
            if (task != null && looksLikeTaskList(task)) {
                AppState.log(stage + "：已恢复赚钱任务列表，执行BACK回首页");
                shellBack();
                sleep(1050);
            }
        } catch (Throwable e) {
            AppState.log(stage + "：恢复任务列表失败，直接使用首页恢复流程兜底: "
                    + e.getClass().getSimpleName() + ": " + e.getMessage());
        }

        // 如果上一步已经回到首页，这里只做一次快速确认；若仍在其它页面，则最多BACK/重启恢复。
        prepareHomeForVideo();
        AppState.log(stage + "：已退回抖音首页；其它周期任务仍保持任务列表连续执行策略");
    }

    /**
     * 保持任务列表后，上一任务可能把列表停在中下部。所有“完整任务行”任务在搜索前
     * 先轻量回到列表顶部，再沿统一方向向下扫描，避免目标实际位于当前视口上方却永远找不到。
     */
    private OcrEngine.Snapshot normalizeTaskListToTop(String label) throws Exception {
        OcrEngine.Snapshot snap = ocr.captureTaskBody();
        String previous = taskViewportSignature(snap);
        int unchanged = 0;
        for (int i=1; i<=10 && !stopRequested; i++) {
            int[] size = screenSize();
            // 手指向下滑 -> 列表回到更靠上的内容。单帧 OCR 文本相同不再立刻认为到顶，
            // 需要连续两次不变化，降低双开 WebView/短屏设备上的误判。
            shellSwipe(size[0]/2, Math.round(size[1]*0.43f), size[0]/2, Math.round(size[1]*0.80f), 360);
            sleep(650);
            OcrEngine.Snapshot next = ocr.captureTaskBody();
            String sig = taskViewportSignature(next);
            if (sig.equals(previous)) unchanged++; else unchanged = 0;
            previous = sig;
            snap = next;
            if (unchanged >= 2) {
                AppState.log(label + "：连续两次视口未变化，确认任务列表已在顶部或已回到顶部");
                return next;
            }
        }
        AppState.log(label + "：已完成任务列表顶部归一化，开始向下查找目标");
        return snap;
    }

    /**
     * 通用任务列表滚动：只有“标题 + 同一行右侧按钮”都识别到，且整行离底部宝箱/裁切区足够远，才算可执行。
     * 即使已经看到了标题或按钮，只要任务行显示不完整，也继续向下浏览后重新 OCR。
     */
    private TaskTarget findTaskTargetScrolling(OcrEngine.Snapshot first, String[] titleWords, String[] buttonWords,
                                               int maxScrolls, String label) throws Exception {
        OcrEngine.Snapshot snap = first;
        TaskTarget target = findTaskTarget(snap, titleWords, buttonWords);
        if (target != null && isTaskTargetSafe(snap, target)) return target;

        String previous = taskViewportSignature(snap);
        int unchanged = 0;
        for (int i=1; i<=maxScrolls && !stopRequested; i++) {
            String reason = target == null ? "当前视口未找到完整任务行" : "已识别任务但按钮靠近底部/任务行不完整";
            int[] size=screenSize();
            shellSwipe(size[0]/2, Math.round(size[1]*0.80f), size[0]/2, Math.round(size[1]*0.46f), 420);
            AppState.log(label+"："+reason+"，任务列表向下浏览（手指上滑） " + i + "/" + maxScrolls);
            sleep(850);
            snap=ocr.captureTaskBody();
            target=findTaskTarget(snap,titleWords,buttonWords);
            if(target!=null && isTaskTargetSafe(snap,target)) {
                AppState.log(label+"：滚动后找到完整可执行任务行 title="+target.title.text+" button="+target.button.text
                        +" y="+target.button.cy());
                return target;
            }
            String sig=taskViewportSignature(snap);
            if(sig.equals(previous)) unchanged++; else unchanged=0;
            previous=sig;
            if(unchanged>=2) {
                AppState.log(label+"：连续视口内容未变化，可能已到底；仍按规则继续搜索到" + maxScrolls + "次");
            }
        }
        return target != null && isTaskTargetSafe(snap,target) ? target : null;
    }

    private boolean isTaskTargetSafe(OcrEngine.Snapshot snap, TaskTarget target) {
        if (target == null || target.title == null || target.button == null) return false;
        int titleY = target.title.cy(), buttonY = target.button.cy();
        if (Math.abs(titleY - buttonY) > 220) return false;
        if (target.button.cx() < snap.width * 0.62f) return false;
        // 任务页底部约 84% 以下开始容易被悬浮宝箱、屏幕裁切或下一模块遮挡。
        int safeTop = Math.round(snap.height * 0.17f);
        int safeBottom = Math.round(snap.height * 0.84f);
        return titleY >= safeTop && buttonY >= safeTop
                && target.title.bounds.top >= safeTop - 80
                && target.button.bounds.bottom <= safeBottom;
    }

    private boolean isReserveTaskTargetSafe(OcrEngine.Snapshot snap, ReserveTaskTarget target) {
        if (target == null || target.title == null || target.button == null) return false;
        int safeTop = Math.round(snap.height * 0.17f);
        int safeBottom = Math.round(snap.height * 0.84f);
        return Math.abs(target.title.cy()-target.button.cy()) <= reserveSameRowTolerance(snap)
                && target.button.cx() >= snap.width*0.62f
                && target.title.cy() >= safeTop
                && target.button.bounds.bottom <= safeBottom;
    }

    private static int taskTitleTolerance(String normalizedWord) {
        int n = normalizedWord == null ? 0 : normalizedWord.length();
        if (n <= 2) return 1;
        if (n <= 4) return 2;
        return 3;
    }

    private String taskViewportSignature(OcrEngine.Snapshot snap) {
        StringBuilder sb=new StringBuilder();
        for(OcrEngine.OcrRow row:snap.rows) {
            String t=normalize(row.text);
            if(t.isEmpty()) continue;
            if(row.cy()<snap.height*0.17f || row.cy()>snap.height*0.96f) continue;
            sb.append(t).append('|');
            if(sb.length()>500) break;
        }
        return sb.toString();
    }

    private boolean hasRightActionNearTitle(OcrEngine.Snapshot snap, String title, String action) {
        return findTaskTarget(snap, new String[]{title}, new String[]{action}) != null;
    }

    private String findCooldownNearTitle(OcrEngine.Snapshot snap, String titleWord) {
        OcrEngine.OcrRow title = null;
        for (OcrEngine.OcrRow r : snap.rows) if (fuzzyContains(normalize(r.text), normalize(titleWord), 1)) { title = r; break; }
        if (title == null) return null;
        Pattern p = Pattern.compile("\\b(\\d{1,2}:\\d{2})\\b");
        for (OcrEngine.OcrRow r : snap.rows) {
            if (r.cx() < snap.width * 0.62f || Math.abs(r.cy() - title.cy()) > 200) continue;
            Matcher m = p.matcher(r.text);
            if (m.find()) return m.group(1);
        }
        return null;
    }

    private int parseAdSeconds(String normalizedText) {
        if (normalizedText == null) return -1;
        int best = -1;
        Pattern[] patterns = new Pattern[]{
                Pattern.compile("(?<!\\d)(\\d{1,3})(?:秒|[sS])"),
                Pattern.compile("(?<!\\d)(\\d{1,3})后可领奖励"),
                Pattern.compile("(?<!\\d)(\\d{1,3})后可领取")
        };
        for (Pattern p : patterns) {
            Matcher m = p.matcher(normalizedText);
            while (m.find()) {
                try {
                    int v = Integer.parseInt(m.group(1));
                    if (v >= 0 && v <= 120) best = best < 0 ? v : Math.min(best, v);
                } catch (Throwable ignored) {}
            }
        }
        return best;
    }

    private int[] findTextPoint(OcrEngine.Snapshot snap, String needleRaw) {
        String needle = normalize(needleRaw);
        OcrEngine.OcrRow best = null;
        int bestD = Integer.MAX_VALUE;
        List<OcrEngine.OcrRow> all = new ArrayList<>();
        all.addAll(snap.elements); all.addAll(snap.rows);
        for (OcrEngine.OcrRow r : all) {
            String t = normalize(r.text);
            int d = fuzzySubstringDistance(t, needle, 1);
            if (d >= 0 && d < bestD) { best = r; bestD = d; }
        }
        return best == null ? null : new int[]{best.cx(), best.cy()};
    }

    private int[] findTextPointInRegion(OcrEngine.Snapshot snap, String needleRaw,
                                        float left, float top, float right, float bottom, int tolerance) {
        if (snap == null) return null;
        String needle = normalize(needleRaw);
        OcrEngine.OcrRow best = null;
        int bestD = Integer.MAX_VALUE;
        List<OcrEngine.OcrRow> all = new ArrayList<>();
        all.addAll(snap.elements); all.addAll(snap.rows);
        for (OcrEngine.OcrRow r : all) {
            if (r.cx() < snap.width * left || r.cx() > snap.width * right
                    || r.cy() < snap.height * top || r.cy() > snap.height * bottom) continue;
            int d = fuzzySubstringDistance(normalize(r.text), needle, tolerance);
            if (d >= 0 && d < bestD) { best = r; bestD = d; }
        }
        return best == null ? null : new int[]{best.cx(), best.cy()};
    }

    private void dumpUseful(String label, OcrEngine.Snapshot snap) {
        AppState.log("--- " + label + " OCR 摘要 ---");
        int n = 0;
        for (OcrEngine.OcrRow r : snap.rows) {
            String t = r.text == null ? "" : r.text.trim();
            if (t.isEmpty()) continue;
            AppState.log(String.format(Locale.getDefault(), "OCR[%02d] %s center=(%d,%d)", n++, t, r.cx(), r.cy()));
            if (n >= 55) break;
        }
    }

    private boolean looksLikeReservePage(OcrEngine.Snapshot s) {
        if (s == null) return false;
        String all=normalize(s.allText());
        if (fuzzyContains(all,"天天预约领金币",3)) return true;
        // 部分账号/活动版本不会显示“天天预约领金币”标题，因此使用页面结构和主按钮辅助确认。
        if (fuzzyContains(all,"领钱进度",2) && (all.contains("预约") || all.contains("领取金币") || all.contains("领金币"))) return true;
        if (findReserveWatchButton(s) != null) return true;
        if (!looksLikeTaskList(s) && fuzzyContains(all,"领取金币",2)
                && (all.contains("预约") || all.contains("领钱进度") || all.contains("明日"))) return true;
        return !looksLikeTaskList(s)
                && (fuzzyContains(all,"立即预约领取",2) || fuzzyContains(all,"立即预约领金币",2))
                && (all.contains("预约") || all.contains("领钱进度"));
    }

    private boolean looksLikeReserveSuccessPopup(OcrEngine.Snapshot s) {
        String all=normalize(s.allText());
        return fuzzyContains(all,"恭喜预约成功",2)
                || (fuzzyContains(all,"预约成功",2) && (fuzzyContains(all,"提醒我来领",2) || fuzzyContains(all,"不用提醒",2)));
    }

    /**
     * 领金币/预约任务专用标题判断。
     * 宽松 fuzzyContains("领金币", 2) 会把右侧“去领取”自身误当成标题，随后又把同一个
     * “去领取”当按钮，最终可能点击到“添加赚钱助手到桌面”等相邻任务。这里改成强语义匹配：
     * 1) 标题必须真的包含“领金币”（或极少量 OCR 变体）；
     * 2) 明确排除签到、广告、逛街、天天领金币、连续看视频、添加赚钱助手等其它任务；
     * 3) 优先要求“最高/今日/明日/X点”等预约任务上下文，避免按钮文本自己充当标题。
     */
    private boolean isReserveTaskTitleText(String raw) {
        String t = normalize(raw);
        if (t.isEmpty()) return false;

        // 预约任务是最容易被其它“领金币/去领取”任务串行误配的一项，因此这里使用
        // “先强排除，再白名单确认”的策略。尤其明确拒绝：
        //   明日签到/签到任务、天天领金币、添加赚钱助手、广告、逛街、连续看视频。
        // OCR 偶尔会把“天天”识成“天夭”、把“领取”识成“颌取”，所以排除项也做保守模糊匹配。
        if (t.contains("签到")
                || fuzzyContains(t, "明日签到", 2) || fuzzyContains(t, "明天签到", 2)
                || fuzzyContains(t, "天天领金币", 2) || fuzzyContains(t, "天天", 1)
                || fuzzyContains(t, "添加赚钱助手", 2) || fuzzyContains(t, "赚钱助手到桌面", 2)
                || fuzzyContains(t, "看广告", 1) || fuzzyContains(t, "逛街", 1)
                || fuzzyContains(t, "连续看视频", 2) || fuzzyContains(t, "签到宝箱", 2)
                || containsAny(t, "去查看", "去领取", "去预约", "立即领取")) {
            return false;
        }

        boolean hasCoin = t.contains("领金币")
                || fuzzyContains(t, "领金币", 1)
                || fuzzyContains(t, "领取金币", 1);
        if (!hasCoin) return false;

        // 正向也改成白名单，不再接受“只要含领金币 + 明日/最高”这种过宽组合。
        // 已验证形态：领金币最高xxxx、预约领金币最高xxxx、今日/明日xx点领金币。
        boolean plainReserve = t.startsWith("领金币")
                && (t.length() <= 8 || t.contains("最高") || t.matches("领金币\\d+.*"));
        boolean namedReserve = t.startsWith("预约领金币") || fuzzyContains(t, "预约领金币", 1);
        boolean timedReserve = t.matches(".*(?:今日|明日)\\d{1,2}点.*领金币.*")
                || t.matches(".*领金币.*(?:今日|明日)\\d{1,2}点.*");
        return plainReserve || namedReserve || timedReserve;
    }

    private int reserveSameRowTolerance(OcrEngine.Snapshot snap) {
        // 旧值固定 210px，在 1080x2340 等设备上足以跨到相邻任务行。
        // 改成按屏幕高度自适应：2340高约117px，3200高约160px。
        return Math.max(90, Math.min(160, Math.round(snap.height * 0.05f)));
    }

    private ReserveTaskTarget findReserveTaskTarget(OcrEngine.Snapshot snap) {
        List<OcrEngine.OcrRow> buttons=new ArrayList<>();
        buttons.addAll(snap.rows); buttons.addAll(snap.elements);
        OcrEngine.OcrRow bestTitle=null,bestButton=null; int best=Integer.MAX_VALUE; boolean cooldown=false;
        int sameRowTolerance = reserveSameRowTolerance(snap);
        for (OcrEngine.OcrRow title:snap.rows) {
            if (!isReserveTaskTitleText(title.text)) continue;
            String tt = normalize(title.text);
            for (OcrEngine.OcrRow b:buttons) {
                if (b == title) continue;
                if (b.cx()<snap.width*0.62f) continue;
                int dy = Math.abs(b.cy()-title.cy());
                if (dy > sameRowTolerance) continue;
                String bt=normalize(b.text);
                // 按钮状态必须互斥分类，禁止用“去预约”~“已预约”的模糊距离1互相判断。
                ReserveButtonState buttonState = classifyReserveButton(b.text);
                boolean actionable = buttonState == ReserveButtonState.GO_CLAIM
                        || buttonState == ReserveButtonState.GO_RESERVE;
                boolean waiting = buttonState == ReserveButtonState.RESERVED
                        || buttonState == ReserveButtonState.TIMER;
                if (!actionable && !waiting) continue;

                // 如果候选按钮本身带“查看/签到”等明显其它任务语义，直接拒绝。
                if (fuzzyContains(bt, "去查看", 1) || fuzzyContains(bt, "去签到", 1)) continue;

                int score=dy;
                // “领金币 最高xxxx”是最强形态；日期/点数次之。
                if (tt.contains("最高")) score -= 60;
                else if (tt.contains("今日") || tt.contains("明日")) score -= 30;
                if (score<best) { best=score; bestTitle=title; bestButton=b; cooldown=waiting&&!actionable; }
            }
        }
        if (bestTitle != null) return new ReserveTaskTarget(bestTitle,bestButton,cooldown);

        // 部分账号会把“预约领金币”识别成“预約颌金币”等，标题本身不够稳定。
        // “去预约”与下方“今日预约，明日领金币”是此任务独有的强语义锚点，
        // 因此严格标题未命中时，启用第二通道确认。
        return findReserveTaskTargetByAppointmentAnchor(snap);
    }

    private ReserveTaskTarget findReserveTaskTargetByAppointmentAnchor(OcrEngine.Snapshot snap) {
        List<OcrEngine.OcrRow> all = new ArrayList<>();
        all.addAll(snap.rows);
        all.addAll(snap.elements);

        OcrEngine.OcrRow bestButton = null;
        OcrEngine.OcrRow bestContext = null;
        int bestScore = Integer.MAX_VALUE;
        boolean bestWaiting = false;
        int contextDistance = Math.max(120, Math.min(210, Math.round(snap.height * 0.075f)));

        for (OcrEngine.OcrRow button : all) {
            if (button.cx() < snap.width * 0.62f) continue;
            String bt = normalize(button.text);
            ReserveButtonState buttonState = classifyReserveButton(button.text);
            boolean goClaim = buttonState == ReserveButtonState.GO_CLAIM;
            boolean goReserve = buttonState == ReserveButtonState.GO_RESERVE;
            boolean alreadyReserve = buttonState == ReserveButtonState.RESERVED;
            if (!goClaim && !goReserve && !alreadyReserve) continue;

            OcrEngine.OcrRow localContext = null;
            int localScore = Integer.MAX_VALUE;
            for (OcrEngine.OcrRow row : all) {
                if (row == button) continue;
                if (row.cx() > snap.width * 0.72f) continue;
                int dy = Math.abs(row.cy() - button.cy());
                if (dy > contextDistance) continue;
                String t = normalize(row.text);
                if (t.isEmpty()) continue;

                boolean strongSubtitle = fuzzyContains(t, "今日预约明日领金币", 3)
                        || (fuzzyContains(t, "今日预约", 1) && fuzzyContains(t, "明日领金币", 2));
                // “已预约，24点前可领取 / 已预约，20-22点可领取 / 已预约，今日可领取”等时间文案不固定，
                // 只要求同一任务附近同时出现“已预约”与“可领取”，不解析中间的具体时间。
                boolean reservedClaimSubtitle = t.contains("已预约") && t.contains("可领取");
                boolean reserveTitle = fuzzyContains(t, "预约领金币", 2)
                        || (fuzzyContains(t, "预约", 1) && fuzzyContains(t, "领金币", 2));
                if (!strongSubtitle && !reservedClaimSubtitle && !reserveTitle) continue;

                int score = dy - (reservedClaimSubtitle ? 110 : (strongSubtitle ? 90 : 45));
                if (score < localScore) {
                    localScore = score;
                    localContext = row;
                }
            }

            // “去预约”本身可以作为强锚点；“去领取”必须有附近的“已预约...可领取/预约标题”上下文，
            // 防止与其它大量“去领取”任务串行误配。
            if (localContext == null && !goReserve) continue;
            int score = localContext == null ? 80 : localScore;
            if (score < bestScore) {
                bestScore = score;
                bestButton = button;
                bestContext = localContext != null ? localContext : button;
                bestWaiting = alreadyReserve && !goReserve;
            }
        }

        if (bestButton == null) return null;
        AppState.log("领金币任务：标题OCR未稳定命中，改用预约强锚点确认：context="
                + bestContext.text + " button=" + bestButton.text);
        return new ReserveTaskTarget(bestContext, bestButton, bestWaiting);
    }

    private OcrEngine.OcrRow findTextRow(OcrEngine.Snapshot snap,String needleRaw,int distance) {
        String needle=normalize(needleRaw); OcrEngine.OcrRow best=null; int bestD=Integer.MAX_VALUE;
        for (OcrEngine.OcrRow r:snap.rows) {
            int d=fuzzySubstringDistance(normalize(r.text),needle,distance);
            if (d>=0 && d<bestD) { bestD=d; best=r; }
        }
        if (best!=null) return best;
        for (OcrEngine.OcrRow r:snap.elements) {
            int d=fuzzySubstringDistance(normalize(r.text),needle,distance);
            if (d>=0 && d<bestD) { bestD=d; best=r; }
        }
        return best;
    }

    private int parseReserveVideoSeconds(String text) {
        if (text==null) return -1;
        String raw=text.replace('：', ':');
        // 支持“看01:00领预约奖励”、以及只有“00:30”的纯倒计时。
        Matcher mm=Pattern.compile("(?<!\\d)(\\d{1,2})\\s*:\\s*(\\d{2})(?!\\d)").matcher(raw);
        if (mm.find()) {
            try { return Integer.parseInt(mm.group(1))*60+Integer.parseInt(mm.group(2)); } catch(Throwable ignored) {}
        }
        Matcher sec=Pattern.compile("(?<!\\d)(\\d{1,3})\\s*秒").matcher(raw);
        if (sec.find()) try { return Integer.parseInt(sec.group(1)); } catch(Throwable ignored) {}
        return -1;
    }

    private String parseTreasureCooldown(String raw) {
        if (raw==null) return null;
        Matcher m=Pattern.compile("(\\d{1,2})\\s*分\\s*(\\d{1,2})\\s*秒\\s*后领").matcher(raw);
        if (m.find()) return m.group(1)+"分"+m.group(2)+"秒";
        m=Pattern.compile("(\\d{1,2})[:：](\\d{2}).{0,3}后领").matcher(raw);
        if (m.find()) return m.group(1)+":"+m.group(2);
        return null;
    }

    private void returnToTaskList(String stage) throws Exception {
        AppState.log(stage + "：开始恢复赚钱任务列表");
        OcrEngine.Snapshot task = ensureTaskList();
        if (task == null || !looksLikeTaskList(task)) {
            throw new IllegalStateException(stage + "：无法确认赚钱任务列表");
        }
        AppState.log(stage + "：已回赚钱任务列表");
    }

    /**
     * 赚钱任务结束后不再统一“消息 -> 首页”。优先停留/恢复在任务列表，
     * 这样连续执行队列任务时无需反复首页<->赚钱页切换。
     */
    private void settleAtTaskListAfterTask(String stage) throws Exception {
        if (stopRequested || schedulerStopRequested) return;
        AppState.status = "恢复任务列表";
        try {
            OcrEngine.Snapshot task = ensureTaskList();
            if (task != null && looksLikeTaskList(task)) {
                AppState.log(stage + "：已保持/恢复到赚钱任务列表");
                return;
            }
        } catch (Throwable e) {
            AppState.log(stage + "：恢复任务列表第一次失败，交给下个任务前置恢复: "
                    + e.getClass().getSimpleName() + ": " + e.getMessage());
            throw e;
        }
    }

    /**
     * 空闲刷视频/单项刷视频的特殊恢复：任务列表先BACK到首页；其他未知页面最多BACK两次，
     * 仍无法确认首页则重启抖音。确认首页后再由 navigateToVideoFeed() 做“消息 -> 首页 -> 返回校正”。
     */
    private void prepareHomeForVideo() throws Exception {
        if (!isTargetForeground()) launchDouyinAndWait();
        int backs = 0;
        boolean restarted = false;
        for (int i=1; i<=7 && !stopRequested && !schedulerStopRequested; i++) {
            ensureDouyinForeground("准备视频首页");
            OcrEngine.Snapshot title = ocr.captureTaskTitle();
            if (fuzzyContains(normalize(title.allText()), "赚钱任务", 1)) {
                AppState.log("刷视频前当前位置为赚钱任务列表，执行BACK回首页");
                shellBack(); sleep(1200); continue;
            }
            OcrEngine.Snapshot home = ocr.captureHomeNav();
            if (findTextPoint(home,"首页") != null || fuzzyContains(normalize(home.allText()),"首页",1)) {
                AppState.log("刷视频前已确认到首页底栏");
                return;
            }
            if (backs < 2) {
                backs++;
                AppState.log("刷视频前页面未知，执行BACK恢复首页 " + backs + "/2");
                shellBack(); sleep(1100); continue;
            }
            if (!restarted) {
                restarted = true; backs = 0;
                AppState.log("刷视频前两次BACK仍无法确认首页，重启抖音");
                forceRestartDouyin(); sleep(1200); continue;
            }
        }
        throw new IllegalStateException("刷视频前无法恢复到首页");
    }

    private void forceRestartDouyin() throws Exception {
        int userId = targetUserId();
        if (userId < 0) throw new IllegalStateException("双开目标用户不可用");
        ShizukuShell.exec("am force-stop --user " + userId + " " + DY);
        sleep(700);
        launchDouyinAndWait();
    }

    // -------------------- Shizuku / 安全辅助 --------------------
    private int targetUserId() {
        return runTargetUserId >= 0 ? runTargetUserId : DouyinTargetStore.selectedUserId(this);
    }

    private String targetLabelForRun() {
        int uid = targetUserId();
        return uid == DouyinTargetStore.ownerUserId() ? "原版" : "双开";
    }

    private boolean isTargetForeground() { return isTargetForeground(currentForeground()); }

    private boolean isTargetForeground(ForegroundState fs) {
        if (fs == null || !DY.equals(fs.packageName)) return false;
        int target = targetUserId();
        if (target < 0) return false;
        // ActivityManager normally exposes u0/u999. A few OEM builds omit the user in one of the
        // fallback dumpsys lines; package-only acceptance is kept for the original instance, while
        // clone mode requires an explicit user match to avoid accidentally automating the owner app.
        if (fs.userId >= 0) return fs.userId == target;
        return target == DouyinTargetStore.ownerUserId();
    }

    private boolean waitDouyinForeground(long timeoutMs) throws InterruptedException {
        long deadline = SystemClock.elapsedRealtime() + timeoutMs;
        while (!stopRequested && SystemClock.elapsedRealtime() < deadline) {
            if (isTargetForeground()) return true;
            sleep(250);
        }
        return isTargetForeground();
    }

    private void ensureDouyinForeground(String stage) throws Exception {
        ForegroundState fs = currentForeground();
        if (isTargetForeground(fs)) return;

        // 页面切换时 HyperOS 偶尔会短暂报告 Launcher/空焦点，先给 1.8 秒恢复窗口。
        if (waitDouyinForeground(1800)) return;

        fs = currentForeground();
        throw new IllegalStateException(stage + "：前台不是目标" + targetLabelForRun()
                + "抖音，实际=" + fs.packageName + "@u" + fs.userId
                + "，目标user=" + targetUserId());
    }

    private String currentPackage() { return currentForeground().packageName; }

    private ForegroundState currentForeground() {
        String[] commands = new String[]{
                "dumpsys activity activities | grep -E 'mResumedActivity|topResumedActivity|ResumedActivity' | head -n 1",
                "dumpsys activity top | grep 'ACTIVITY ' | head -n 1",
                "dumpsys window windows | grep -E 'mCurrentFocus|mFocusedApp' | head -n 1"
        };
        Pattern componentPattern = Pattern.compile("([A-Za-z0-9_.]+)/([A-Za-z0-9_.$]+)");
        Pattern userPattern = Pattern.compile("\\bu(\\d+)\\b");
        for (String cmd : commands) {
            try {
                ShizukuShell.Result r = ShizukuShell.exec(cmd);
                String out = r.output == null ? "" : r.output;
                Matcher m = componentPattern.matcher(out);
                if (!m.find()) continue;
                String pkg = m.group(1), act = m.group(2);
                if (act != null && act.startsWith(".")) act = pkg + act;
                int userId = -1;
                Matcher um = userPattern.matcher(out);
                if (um.find()) {
                    try { userId = Integer.parseInt(um.group(1)); } catch (Throwable ignored) {}
                }
                return new ForegroundState(pkg, act, userId);
            } catch (Throwable ignored) {}
        }
        return new ForegroundState("", "", -1);
    }

    private int[] screenSize() {
        ShizukuShell.Result r = ShizukuShell.exec("wm size | tail -n 1");
        Matcher m = Pattern.compile("(\\d+)x(\\d+)").matcher(r.output);
        if (m.find()) {
            try { return new int[]{Integer.parseInt(m.group(1)), Integer.parseInt(m.group(2))}; } catch (Throwable ignored) {}
        }
        return new int[]{1440, 3200};
    }

    private void shellTap(int x, int y) throws Exception {
        ShizukuShell.Result r = ShizukuShell.exec("input tap " + x + " " + y);
        if (!r.ok()) throw new IllegalStateException("tap失败: " + r.output);
    }

    private void shellSwipe(int x1, int y1, int x2, int y2, int duration) throws Exception {
        ShizukuShell.Result r = ShizukuShell.exec("input swipe " + x1 + " " + y1 + " " + x2 + " " + y2 + " " + duration);
        if (!r.ok()) throw new IllegalStateException("swipe失败: " + r.output);
    }

    private void shellBack() throws Exception {
        ShizukuShell.Result r = ShizukuShell.exec("input keyevent KEYCODE_BACK");
        if (!r.ok()) throw new IllegalStateException("BACK失败: " + r.output);
    }

    /**
     * 非广告流程的普通弹窗统一关闭。只使用明确文本或可定位的弹窗X作为证据，
     * 不使用亮度/灰度推断，避免再次把正常任务列表误判成弹窗。
     */
    private boolean closeAnyNonAdPopup(OcrEngine.Snapshot snap, String name) throws Exception {
        if (snap == null) return false;
        boolean known = looksLikeContinuousSignPopup(snap)
                || looksLikeSignPopup(snap)
                || looksLikeRewardPopup(snap)
                || looksLikeReserveSuccessPopup(snap)
                || looksLikeBlockingModal(snap);
        // 恢复 X/× 作为普通弹窗证据：文案不固定时，只要能可靠定位右上角关闭 X，
        // 仍按弹窗处理并走统一关闭流程。
        int[] x = findPopupCloseX(snap);
        if (!known && x == null) return false;
        closePopupPreferX(snap, name);
        return true;
    }

    /**
     * 任务列表弹窗优先点击自身右上角 X。实机已确认某些活动/连续签到弹窗使用 BACK
     * 会把整个“赚钱任务”页面一起退回首页，因此 BACK 只能作为找不到 X 时的兜底。
     */
    private void closePopupPreferX(OcrEngine.Snapshot snap, String name) throws Exception {
        int[] close = findPopupCloseX(snap);
        if (close != null) {
            AppState.log("关闭" + name + "：优先点击弹窗X (" + close[0] + "," + close[1] + ")");
            shellTap(close[0], close[1]);
            sleep(850);
            return;
        }
        if (looksLikeContinuousSignPopup(snap)) {
            // “连续签到赚大钱”的卡片位置在多分辨率下保持相对布局，X 位于卡片右上。
            int x = Math.round(snap.width * 0.805f);
            int y = Math.round(snap.height * 0.300f);
            AppState.log("关闭" + name + "：OCR未读到X，使用连续签到弹窗右上角比例坐标 (" + x + "," + y + ")");
            shellTap(x, y);
            sleep(850);
            return;
        }
        AppState.log("关闭" + name + "：未可靠识别X，最后才使用系统BACK兜底");
        shellBack();
        sleep(900);
    }

    private int[] findPopupCloseX(OcrEngine.Snapshot snap) {
        if (snap == null) return null;
        OcrEngine.OcrRow best = null;
        int bestScore = Integer.MAX_VALUE;
        List<OcrEngine.OcrRow> all = new ArrayList<>();
        all.addAll(snap.elements); all.addAll(snap.rows);
        for (OcrEngine.OcrRow r : all) {
            String raw = r.text == null ? "" : r.text.trim();
            boolean isX = raw.equalsIgnoreCase("x") || raw.equals("×") || raw.equals("✕") || raw.equals("✖");
            if (!isX) continue;
            if (r.cx() < snap.width * 0.58f || r.cx() > snap.width * 0.97f) continue;
            if (r.cy() < snap.height * 0.12f || r.cy() > snap.height * 0.78f) continue;
            int score = Math.abs(r.cx() - Math.round(snap.width * 0.80f))
                    + Math.abs(r.cy() - Math.round(snap.height * 0.30f)) / 2;
            if (score < bestScore) { best = r; bestScore = score; }
        }
        return best == null ? null : new int[]{best.cx(), best.cy()};
    }

    private void closePopupWithBack(String name) throws Exception {
        AppState.log("关闭" + name + "：执行系统 BACK");
        shellBack();
        sleep(800);
    }

    private void sleep(long ms) throws InterruptedException {
        long end = SystemClock.elapsedRealtime() + ms;
        while (!stopRequested && SystemClock.elapsedRealtime() < end) {
            Thread.sleep(Math.min(250, Math.max(1, end - SystemClock.elapsedRealtime())));
        }
    }

    // -------------------- 模糊文本 --------------------
    private static String normalize(String s) {
        if (s == null) return "";
        return s.replaceAll("[\\s\\p{Punct}，。！？：；、“”‘’【】（）()<>《》·|]", "")
                .replace('賺', '赚').replace('線', '线').replace('領', '领').replace('現', '现')
                .replace('簽', '签').replace('錢', '钱').replace('獎', '奖').replace('預', '预').replace('約', '约');
    }

    private static boolean containsAny(String s, String... words) {
        for (String w : words) if (s.contains(normalize(w))) return true;
        return false;
    }

    private static boolean fuzzyContains(String hay, String needle, int maxDistance) {
        return fuzzySubstringDistance(normalize(hay), normalize(needle), maxDistance) >= 0;
    }

    private static int fuzzySubstringDistance(String hay, String needle, int maxDistance) {
        if (needle.isEmpty()) return 0;
        if (hay.contains(needle)) return 0;
        int minLen = Math.max(1, needle.length() - maxDistance);
        int maxLen = needle.length() + maxDistance;
        int best = Integer.MAX_VALUE;
        for (int start = 0; start < hay.length(); start++) {
            for (int len = minLen; len <= maxLen && start + len <= hay.length(); len++) {
                int d = levenshtein(hay.substring(start, start + len), needle, maxDistance);
                if (d < best) best = d;
                if (best <= maxDistance) return best;
            }
        }
        return -1;
    }

    private static int levenshtein(String a, String b, int limit) {
        if (Math.abs(a.length() - b.length()) > limit) return limit + 1;
        int[] prev = new int[b.length() + 1];
        int[] cur = new int[b.length() + 1];
        for (int j = 0; j <= b.length(); j++) prev[j] = j;
        for (int i = 1; i <= a.length(); i++) {
            cur[0] = i; int rowMin = cur[0];
            for (int j = 1; j <= b.length(); j++) {
                int cost = a.charAt(i - 1) == b.charAt(j - 1) ? 0 : 1;
                cur[j] = Math.min(Math.min(cur[j - 1] + 1, prev[j] + 1), prev[j - 1] + cost);
                rowMin = Math.min(rowMin, cur[j]);
            }
            if (rowMin > limit) return limit + 1;
            int[] tmp = prev; prev = cur; cur = tmp;
        }
        return prev[b.length()];
    }

    private void createChannel() {
        if (Build.VERSION.SDK_INT >= 26) {
            NotificationChannel c = new NotificationChannel(CHANNEL, "抖音金币助手自动任务", NotificationManager.IMPORTANCE_LOW);
            getSystemService(NotificationManager.class).createNotificationChannel(c);
        }
    }

    private Notification buildNotification(String text) {
        Intent open = new Intent(this, MainActivity.class);
        PendingIntent pi = PendingIntent.getActivity(this, 0, open, PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        Notification.Builder b = Build.VERSION.SDK_INT >= 26 ? new Notification.Builder(this, CHANNEL) : new Notification.Builder(this);
        Intent stopIntent = new Intent(this, AutomationService.class).setAction(ACTION_AUTO_STOP);
        PendingIntent stopPi = PendingIntent.getService(this, 1, stopIntent,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        Notification.Action stopAction = new Notification.Action.Builder(
                android.R.drawable.ic_media_pause, "停止自动任务", stopPi).build();
        return b.setSmallIcon(android.R.drawable.ic_media_play)
                .setContentTitle("抖音金币助手 v1.1")
                .setContentText(text)
                .setContentIntent(pi)
                .addAction(stopAction)
                .setOngoing(true)
                .build();
    }

    private void updateNotification(String text) {
        try { getSystemService(NotificationManager.class).notify(FOREGROUND_ID, buildNotification(text)); } catch (Throwable ignored) {}
    }

    @Override public void onDestroy() {
        stopRequested = true;
        schedulerStopRequested = true;
        INSTANCE = null;
        mainHandler.removeCallbacks(overlayTicker);
        if (statusOverlay != null) statusOverlay.hide();
        worker.shutdownNow();
        if (ocr != null) ocr.close();
        AppState.running = false;
        AppState.schedulerRunning = false;
        super.onDestroy();
    }

    @Override public IBinder onBind(Intent intent) { return null; }

    private enum AdReturnState { TASK_LIST, BONUS_POPUP, STANDARD_REWARD_POPUP, UNKNOWN }

    private static final class AdWaitPlan {
        final int seconds;
        final boolean readyImmediately;
        AdWaitPlan(int seconds, boolean readyImmediately) {
            this.seconds = seconds;
            this.readyImmediately = readyImmediately;
        }
    }

    private static final class ForegroundState {
        final String packageName, activityName;
        final int userId;
        ForegroundState(String packageName, String activityName, int userId) {
            this.packageName = packageName;
            this.activityName = activityName;
            this.userId = userId;
        }
    }

    private static final class TaskTarget {
        final OcrEngine.OcrRow title, button;
        TaskTarget(OcrEngine.OcrRow title, OcrEngine.OcrRow button) { this.title = title; this.button = button; }
    }

    private static final class ReserveTaskTarget {
        final OcrEngine.OcrRow title, button;
        final boolean cooldown;
        ReserveTaskTarget(OcrEngine.OcrRow title,OcrEngine.OcrRow button,boolean cooldown) {
            this.title=title; this.button=button; this.cooldown=cooldown;
        }
    }
}
