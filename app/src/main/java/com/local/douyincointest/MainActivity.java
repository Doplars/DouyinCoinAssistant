package com.local.douyincointest;

import android.Manifest;
import android.app.Activity;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.widget.Button;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import rikka.shizuku.Shizuku;

public class MainActivity extends Activity {
    private static final int REQ_SHIZUKU = 7001;
    private static final int ACCENT = 0xFFFF2D55;
    private static final int PAGE_BG = 0xFFF5F6F8;
    private static final int CARD_BG = 0xFFFFFFFF;
    private final Handler handler = new Handler(Looper.getMainLooper());
    private TextView envText, statusText, queueText, logText, targetInfoText;
    private ScrollView logScroll;
    private Button autoStartButton, originalTargetButton, cloneTargetButton, overlayPermissionButton;
    private volatile DouyinTargetStore.Detection targetDetection;
    private long lastRenderedLogVersion = -1L;

    private final Shizuku.OnRequestPermissionResultListener permissionListener = (requestCode, grantResult) -> {
        if (requestCode == REQ_SHIZUKU) {
            Toast.makeText(this, grantResult == PackageManager.PERMISSION_GRANTED ? "Shizuku 已授权" : "Shizuku 授权失败", Toast.LENGTH_SHORT).show();
            if (grantResult == PackageManager.PERMISSION_GRANTED) {
                ShizukuShell.prepare();
                scanDouyinTargetsAsync(true);
            }
            refresh();
        }
    };

    private final Runnable ticker = new Runnable() {
        @Override public void run() { refresh(); handler.postDelayed(this, 700); }
    };

    @Override protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        getWindow().setStatusBarColor(Color.WHITE);
        getWindow().setNavigationBarColor(Color.WHITE);
        if (Build.VERSION.SDK_INT >= 26) {
            getWindow().getDecorView().setSystemUiVisibility(
                    View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR | View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR);
        } else if (Build.VERSION.SDK_INT >= 23) {
            getWindow().getDecorView().setSystemUiVisibility(View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR);
        }
        setContentView(buildUi());
        try { Shizuku.addRequestPermissionResultListener(permissionListener); } catch (Throwable ignored) {}
        if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS}, 8001);
        }
        AppState.log("应用已打开。抖音金币助手 v1.1 正式版：Shizuku + OCR 自动任务调度。");
        AppState.log("双开采用系统应用分身的 Android user/profile 识别；没有双开时仍按原版单实例工作。");
        AppState.log("自动队列：每日任务优先；开宝箱5分钟 / 看广告20分钟 / 逛街10分钟 / 连续看视频30分钟；全部冷却时自动刷视频。");
        if (ShizukuShell.hasPermission()) scanDouyinTargetsAsync(false);
        handler.post(ticker);
    }

    @Override protected void onResume() {
        super.onResume();
        if (ShizukuShell.hasPermission()
                && System.currentTimeMillis() - DouyinTargetStore.lastScanAt(this) > 60_000L) {
            scanDouyinTargetsAsync(false);
        }
        // If automatic mode was active before an unexpected process/service restart, reopening
        // the app resumes the same persisted queue instead of reinitializing timers.
        if (TaskScheduleStore.isAutoEnabled(this) && !AutomationService.isServiceActive()
                && ShizukuShell.hasPermission()) {
            AutomationService.startAuto(this);
        }
        AutomationService.syncOverlay(this);
        refresh();
    }

    @Override protected void onDestroy() {
        handler.removeCallbacks(ticker);
        try { Shizuku.removeRequestPermissionResultListener(permissionListener); } catch (Throwable ignored) {}
        super.onDestroy();
    }

    private View buildUi() {
        int pad = dp(16);
        ScrollView page = new ScrollView(this);
        page.setFillViewport(true);
        page.setBackgroundColor(PAGE_BG);
        page.setClipToPadding(false);

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(pad, dp(14), pad, dp(28));
        page.addView(root);

        // 正式版顶部品牌区：保留信息密度，同时简化顶部说明。
        LinearLayout hero = new LinearLayout(this);
        hero.setOrientation(LinearLayout.HORIZONTAL);
        hero.setGravity(Gravity.CENTER_VERTICAL);
        hero.setPadding(dp(14), dp(14), dp(14), dp(14));
        hero.setBackground(roundBg(CARD_BG, 20));
        hero.setElevation(dp(1));

        ImageView logo = new ImageView(this);
        logo.setImageResource(R.mipmap.ic_launcher);
        logo.setScaleType(ImageView.ScaleType.CENTER_CROP);
        LinearLayout.LayoutParams logoLp = new LinearLayout.LayoutParams(dp(62), dp(62));
        hero.addView(logo, logoLp);

        LinearLayout heroText = new LinearLayout(this);
        heroText.setOrientation(LinearLayout.VERTICAL);
        LinearLayout.LayoutParams heroTextLp = new LinearLayout.LayoutParams(0, -2, 1);
        heroTextLp.setMarginStart(dp(13));
        hero.addView(heroText, heroTextLp);

        LinearLayout titleLine = new LinearLayout(this);
        titleLine.setOrientation(LinearLayout.HORIZONTAL);
        titleLine.setGravity(Gravity.CENTER_VERTICAL);
        TextView title = new TextView(this);
        title.setText("抖音金币助手");
        title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 23);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        title.setTextColor(0xFF141414);
        titleLine.addView(title, new LinearLayout.LayoutParams(-2, -2));

        TextView version = new TextView(this);
        version.setText("v1.1 正式版");
        version.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11);
        version.setTypeface(Typeface.DEFAULT_BOLD);
        version.setTextColor(ACCENT);
        version.setGravity(Gravity.CENTER);
        version.setPadding(dp(8), dp(3), dp(8), dp(3));
        version.setBackground(roundBg(0xFFFFE8EE, 20));
        LinearLayout.LayoutParams vlp = new LinearLayout.LayoutParams(-2, -2);
        vlp.setMarginStart(dp(9));
        titleLine.addView(version, vlp);
        heroText.addView(titleLine);

        TextView sub = new TextView(this);
        sub.setText("Shizuku + OCR · 原版/双开独立计时");
        sub.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f);
        sub.setTextColor(0xFF777777);
        sub.setPadding(0, dp(5), 0, 0);
        heroText.addView(sub);
        root.addView(hero, new LinearLayout.LayoutParams(-1, -2));

        root.addView(section("运行环境"));
        envText = infoBox();
        root.addView(envText);

        Button auth = ghost("授权 / 刷新 Shizuku");
        auth.setOnClickListener(v -> requestShizuku());
        LinearLayout.LayoutParams alp = new LinearLayout.LayoutParams(-1, dp(44));
        alp.topMargin = dp(8);
        root.addView(auth, alp);

        root.addView(section("抖音实例"));
        LinearLayout targetRow = new LinearLayout(this);
        targetRow.setOrientation(LinearLayout.HORIZONTAL);
        originalTargetButton = ghost("原版");
        originalTargetButton.setOnClickListener(v -> selectDouyinTarget(false));
        targetRow.addView(originalTargetButton, new LinearLayout.LayoutParams(0, dp(44), 1));
        cloneTargetButton = ghost("双开");
        cloneTargetButton.setOnClickListener(v -> selectDouyinTarget(true));
        LinearLayout.LayoutParams cloneLp = new LinearLayout.LayoutParams(0, dp(44), 1);
        cloneLp.setMarginStart(dp(8));
        targetRow.addView(cloneTargetButton, cloneLp);
        root.addView(targetRow);

        targetInfoText = infoBox();
        targetInfoText.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f);
        LinearLayout.LayoutParams tilp = new LinearLayout.LayoutParams(-1, -2);
        tilp.topMargin = dp(7);
        root.addView(targetInfoText, tilp);

        root.addView(section("自动任务"));
        statusText = infoBox();
        statusText.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f);
        root.addView(statusText);

        LinearLayout autoRow = new LinearLayout(this);
        autoRow.setOrientation(LinearLayout.HORIZONTAL);
        autoStartButton = primary("启动自动任务");
        autoStartButton.setOnClickListener(v -> startAuto());
        autoRow.addView(autoStartButton, new LinearLayout.LayoutParams(0, dp(48), 1));
        Button stopAuto = danger("停止 · 保留计时");
        stopAuto.setOnClickListener(v -> AutomationService.stopAuto(this));
        LinearLayout.LayoutParams stopLp = new LinearLayout.LayoutParams(0, dp(48), 1);
        stopLp.setMarginStart(dp(8));
        autoRow.addView(stopAuto, stopLp);
        LinearLayout.LayoutParams arlp = new LinearLayout.LayoutParams(-1, -2);
        arlp.topMargin = dp(8);
        root.addView(autoRow, arlp);

        queueText = infoBox();
        queueText.setTypeface(Typeface.MONOSPACE);
        queueText.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f);
        LinearLayout.LayoutParams qlp = new LinearLayout.LayoutParams(-1, -2);
        qlp.topMargin = dp(8);
        root.addView(queueText, qlp);

        Button resetQueue = ghost("重置执行列表");
        resetQueue.setOnClickListener(v -> resetExecutionQueue());
        LinearLayout.LayoutParams rqlp = new LinearLayout.LayoutParams(-1, dp(42));
        rqlp.topMargin = dp(7);
        root.addView(resetQueue, rqlp);

        LinearLayout overlayRow = new LinearLayout(this);
        overlayRow.setOrientation(LinearLayout.HORIZONTAL);
        overlayRow.setGravity(Gravity.CENTER_VERTICAL);
        overlayRow.setPadding(dp(12), dp(10), dp(12), dp(10));
        overlayRow.setBackground(roundBg(CARD_BG, 14));
        LinearLayout overlayInfo = new LinearLayout(this);
        overlayInfo.setOrientation(LinearLayout.VERTICAL);
        TextView ot = new TextView(this);
        ot.setText("任务悬浮状态条");
        ot.setTextColor(0xFF222222);
        ot.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        ot.setTypeface(Typeface.DEFAULT_BOLD);
        overlayInfo.addView(ot);
        TextView od = new TextView(this);
        od.setText("任务开始自动显示、结束自动关闭，可在悬浮条直接停止");
        od.setTextColor(0xFF777777);
        od.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f);
        od.setPadding(0, dp(2), dp(8), 0);
        overlayInfo.addView(od);
        overlayRow.addView(overlayInfo, new LinearLayout.LayoutParams(0, -2, 1));
        overlayPermissionButton = ghost(Settings.canDrawOverlays(this) ? "已授权" : "授权");
        overlayPermissionButton.setEnabled(!Settings.canDrawOverlays(this));
        overlayPermissionButton.setOnClickListener(v -> {
            Toast.makeText(this, "请允许“显示在其他应用上层”；授权后任务会自动显示/关闭悬浮状态条", Toast.LENGTH_LONG).show();
            Intent i = new Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                    Uri.parse("package:" + getPackageName()));
            startActivity(i);
        });
        overlayRow.addView(overlayPermissionButton, new LinearLayout.LayoutParams(dp(76), dp(38)));
        LinearLayout.LayoutParams olp = new LinearLayout.LayoutParams(-1, -2);
        olp.topMargin = dp(8);
        root.addView(overlayRow, olp);

        root.addView(section("单项执行"));
        TextView singleHint = new TextView(this);
        singleHint.setText("建议停止自动任务后使用，用于单独测试或手动补跑任务");
        singleHint.setTextColor(0xFF888888);
        singleHint.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f);
        singleHint.setPadding(dp(2), 0, 0, dp(2));
        root.addView(singleHint);
        addCompactTaskRow(root,
                compact("签到领金币", AutomationService.ACTION_SIGN),
                compact("自动刷视频", AutomationService.ACTION_VIDEO));
        addCompactTaskRow(root,
                compact("看广告", AutomationService.ACTION_AD),
                compact("天天预约领金币", AutomationService.ACTION_RESERVE));
        addCompactTaskRow(root,
                compact("开宝箱", AutomationService.ACTION_TREASURE),
                compact("逛街赚钱", AutomationService.ACTION_SHOP));
        Button continuous = compact("连续看视频奖励", AutomationService.ACTION_CONTINUOUS_VIDEO);
        LinearLayout.LayoutParams cvp = new LinearLayout.LayoutParams(-1, dp(42));
        cvp.topMargin = dp(7);
        root.addView(continuous, cvp);

        Button stopCurrent = ghost("停止当前任务 / 自动调度");
        stopCurrent.setOnClickListener(v -> AutomationService.requestStop(this));
        LinearLayout.LayoutParams scp = new LinearLayout.LayoutParams(-1, dp(42));
        scp.topMargin = dp(8);
        root.addView(stopCurrent, scp);

        root.addView(section("运行日志"));
        LinearLayout util = new LinearLayout(this);
        util.setOrientation(LinearLayout.HORIZONTAL);
        Button copy = ghost("复制日志");
        copy.setOnClickListener(v -> copyLogs());
        util.addView(copy, new LinearLayout.LayoutParams(0, dp(42), 1));
        Button clear = ghost("清空日志");
        clear.setOnClickListener(v -> AppState.clearLogs());
        LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(0, dp(42), 1);
        clp.setMarginStart(dp(8));
        util.addView(clear, clp);
        root.addView(util);

        logText = new TextView(this);
        logText.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f);
        logText.setTextColor(0xFF222222);
        logText.setTypeface(Typeface.MONOSPACE);
        logText.setTextIsSelectable(false);
        logText.setLineSpacing(0, 1.08f);
        logText.setPadding(dp(10), dp(10), dp(10), dp(10));
        logText.setBackground(roundBg(CARD_BG, 14));

        logScroll = new ScrollView(this);
        logScroll.setFillViewport(true);
        logScroll.setVerticalScrollBarEnabled(true);
        logScroll.setScrollbarFadingEnabled(false);
        logScroll.addView(logText);
        logScroll.setOnTouchListener((v, event) -> {
            int action = event.getActionMasked();
            if (action == MotionEvent.ACTION_DOWN || action == MotionEvent.ACTION_MOVE) {
                v.getParent().requestDisallowInterceptTouchEvent(true);
            } else if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
                v.getParent().requestDisallowInterceptTouchEvent(false);
            }
            return false;
        });
        LinearLayout.LayoutParams llp = new LinearLayout.LayoutParams(-1, dp(390));
        llp.topMargin = dp(7);
        root.addView(logScroll, llp);

        TextView footer = new TextView(this);
        footer.setText("抖音金币助手 v1.1 · 本地截图 OCR 自动化");
        footer.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11);
        footer.setTextColor(0xFFAAAAAA);
        footer.setGravity(Gravity.CENTER);
        footer.setPadding(0, dp(14), 0, 0);
        root.addView(footer);
        return page;
    }

    private Button compact(String label, String action) {
        Button b = primary(label);
        b.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        b.setOnClickListener(v -> startTask(action));
        return b;
    }

    private void addCompactTaskRow(LinearLayout root, Button left, Button right) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams lp1 = new LinearLayout.LayoutParams(0, dp(42), 1);
        row.addView(left, lp1);
        LinearLayout.LayoutParams lp2 = new LinearLayout.LayoutParams(0, dp(42), 1);
        lp2.setMarginStart(dp(8));
        row.addView(right, lp2);
        LinearLayout.LayoutParams rp = new LinearLayout.LayoutParams(-1, -2);
        rp.topMargin = dp(7);
        root.addView(row, rp);
    }

    private void startAuto() {
        if (!ShizukuShell.hasPermission()) {
            Toast.makeText(this, "请先启动并授权 Shizuku", Toast.LENGTH_LONG).show();
            requestShizuku();
            return;
        }
        if (!DouyinTargetStore.selectedTargetAvailable(this)) {
            Toast.makeText(this, "当前双开实例不可用，请重新检测或切回原版", Toast.LENGTH_LONG).show();
            scanDouyinTargetsAsync(true);
            return;
        }
        AutomationService.startAuto(this);
    }

    private void resetExecutionQueue() {
        if (AppState.running || AppState.schedulerRunning || TaskScheduleStore.isAutoEnabled(this)) {
            Toast.makeText(this, "请先停止当前任务/自动调度，再重置执行列表", Toast.LENGTH_LONG).show();
            return;
        }
        TaskScheduleStore.resetQueueNow(this);
        String label = DouyinTargetStore.selectedLabel(this);
        AppState.log("已手动重置执行列表（" + label
                + "）：签到0s / 天天预约1s / 开宝箱2s / 看广告3s / 逛街5s / 连续看视频30分钟");
        Toast.makeText(this, "已重置“" + label + "”执行列表", Toast.LENGTH_SHORT).show();
        refresh();
    }

    private void startTask(String action) {
        if (!ShizukuShell.hasPermission()) {
            Toast.makeText(this, "请先启动并授权 Shizuku", Toast.LENGTH_LONG).show();
            requestShizuku();
            return;
        }
        if (!DouyinTargetStore.selectedTargetAvailable(this)) {
            Toast.makeText(this, "当前双开实例不可用，请重新检测或切回原版", Toast.LENGTH_LONG).show();
            scanDouyinTargetsAsync(true);
            return;
        }
        AutomationService.start(this, action);
    }

    private void selectDouyinTarget(boolean clone) {
        if (AppState.running || AppState.schedulerRunning || TaskScheduleStore.isAutoEnabled(this)) {
            Toast.makeText(this, "请先停止自动调度/当前任务，再切换原版或双开", Toast.LENGTH_LONG).show();
            return;
        }
        if (clone) {
            if (targetDetection == null || !targetDetection.hasClone()) {
                Toast.makeText(this, "没有检测到系统双开抖音。原版功能不受影响。", Toast.LENGTH_LONG).show();
                scanDouyinTargetsAsync(true);
                return;
            }
            if (!DouyinTargetStore.selectClone(this)) return;
        } else {
            DouyinTargetStore.selectOriginal(this);
        }
        AppState.log("已切换自动化目标：" + DouyinTargetStore.selectedLabel(this)
                + " (Android user " + DouyinTargetStore.selectedUserId(this) + ")；该实例使用独立任务计时器");
        refresh();
        AutomationService.syncOverlay(this);
    }

    private void scanDouyinTargetsAsync(boolean showToast) {
        new Thread(() -> {
            DouyinTargetStore.Detection detection = DouyinTargetStore.detect(this);
            targetDetection = detection;
            runOnUiThread(() -> {
                updateTargetUi();
                if (showToast) {
                    if (!detection.scanSucceeded) {
                        Toast.makeText(this, "双开检测暂时失败，保留上次结果", Toast.LENGTH_SHORT).show();
                    } else if (detection.hasClone()) {
                        Toast.makeText(this, "检测到双开抖音：user " + detection.cloneUserId, Toast.LENGTH_SHORT).show();
                    } else {
                        Toast.makeText(this, "未检测到双开抖音，继续使用原版即可", Toast.LENGTH_SHORT).show();
                    }
                }
                refresh();
            });
        }, "dy-target-scan").start();
    }

    private void updateTargetUi() {
        if (originalTargetButton == null || cloneTargetButton == null || targetInfoText == null) return;
        boolean cloneSelected = DouyinTargetStore.isCloneSelected(this);
        int cloneUser = targetDetection != null ? targetDetection.cloneUserId : DouyinTargetStore.cachedCloneUserId(this);
        String cloneLabel = targetDetection != null ? targetDetection.cloneLabel : DouyinTargetStore.cachedCloneLabel(this);
        boolean hasClone = targetDetection != null ? targetDetection.hasClone() : DouyinTargetStore.isCloneAvailable(this);
        boolean busy = AppState.running || AppState.schedulerRunning || TaskScheduleStore.isAutoEnabled(this);

        styleTargetButton(originalTargetButton, !cloneSelected);
        styleTargetButton(cloneTargetButton, cloneSelected && hasClone);
        originalTargetButton.setEnabled(!busy);
        cloneTargetButton.setEnabled(hasClone && !busy);
        cloneTargetButton.setText(hasClone ? "双开" : "双开（未检测到）");

        StringBuilder sb = new StringBuilder();
        sb.append("当前：").append(DouyinTargetStore.selectedLabel(this))
                .append(" · Android user ").append(DouyinTargetStore.selectedUserId(this));
        if (hasClone) {
            sb.append("\n已检测双开：user ").append(cloneUser);
            if (cloneLabel != null && !cloneLabel.isEmpty()) sb.append(" · ").append(cloneLabel);
            sb.append("。原版/双开的队列、失败次数和冷却时间完全分开。");
        } else {
            sb.append("\n未检测到系统双开/应用分身；双开按钮禁用，原版可正常使用。");
        }
        if (busy) sb.append("\n任务运行中已锁定实例；停止后才能切换。");
        targetInfoText.setText(sb.toString());
    }

    private void styleTargetButton(Button b, boolean selected) {
        b.setTextColor(selected ? Color.WHITE : 0xFF222222);
        b.setBackground(roundBg(selected ? ACCENT : 0xFFE8E8EA, 14));
    }

    private void requestShizuku() {
        try {
            if (!Shizuku.pingBinder()) {
                Toast.makeText(this, "Shizuku 服务未运行", Toast.LENGTH_LONG).show();
                return;
            }
            if (Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED) {
                ShizukuShell.prepare();
                Toast.makeText(this, "Shizuku 已授权", Toast.LENGTH_SHORT).show();
                scanDouyinTargetsAsync(true);
                refresh();
            } else Shizuku.requestPermission(REQ_SHIZUKU);
        } catch (Throwable e) {
            Toast.makeText(this, "Shizuku 状态异常: " + e.getMessage(), Toast.LENGTH_LONG).show();
        }
    }

    private void refresh() {
        boolean alive = ShizukuShell.binderAlive();
        boolean perm = ShizukuShell.hasPermission();
        envText.setText("Shizuku  " + (alive ? "运行中" : "未运行") + "   ·   授权 " + (perm ? "✓" : "✗")
                + "\n当前实例  " + DouyinTargetStore.selectedLabel(this)
                + " · Android user " + DouyinTargetStore.selectedUserId(this)
                + "\n自动化  Shizuku 截图 + ML Kit OCR");
        updateTargetUi();
        statusText.setText(AppState.displayStatus());
        if (queueText != null) queueText.setText("任务执行列表（" + DouyinTargetStore.selectedLabel(this) + "）\n"
                + TaskScheduleStore.queueSummary(this));
        if (autoStartButton != null) autoStartButton.setText(AppState.schedulerRunning ? "自动任务运行中" : "启动自动任务");
        if (overlayPermissionButton != null) {
            boolean overlayGranted = Settings.canDrawOverlays(this);
            overlayPermissionButton.setText(overlayGranted ? "已授权" : "授权");
            overlayPermissionButton.setEnabled(!overlayGranted);
        }

        long version = AppState.logsVersion();
        if (version == lastRenderedLogVersion || logText == null) return;
        boolean nearBottom = logScroll == null || logScroll.getChildCount() == 0
                || logScroll.getScrollY() + logScroll.getHeight() >= logScroll.getChildAt(0).getHeight() - dp(80);
        int oldY = logScroll == null ? 0 : logScroll.getScrollY();
        logText.setText(AppState.logs());
        lastRenderedLogVersion = version;
        if (logScroll != null) logScroll.post(() -> {
            if (nearBottom) logScroll.fullScroll(View.FOCUS_DOWN); else logScroll.scrollTo(0, oldY);
        });
    }

    private void copyLogs() {
        ClipboardManager cm = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
        cm.setPrimaryClip(ClipData.newPlainText("抖音金币助手 v1.1 日志", AppState.logs()));
        Toast.makeText(this, "日志已复制", Toast.LENGTH_SHORT).show();
    }

    private TextView infoBox() {
        TextView t = new TextView(this);
        t.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        t.setTextColor(0xFF222222);
        t.setLineSpacing(0, 1.12f);
        t.setPadding(dp(13), dp(11), dp(13), dp(11));
        t.setBackground(roundBg(CARD_BG, 14));
        return t;
    }

    private TextView section(String s) {
        TextView t = new TextView(this);
        t.setText(s);
        t.setTextSize(TypedValue.COMPLEX_UNIT_SP, 18);
        t.setTypeface(Typeface.DEFAULT_BOLD);
        t.setTextColor(0xFF222222);
        t.setPadding(dp(2), dp(17), 0, dp(6));
        return t;
    }

    private Button primary(String s) { return button(s, ACCENT, Color.WHITE); }
    private Button danger(String s) { return button(s, 0xFFB42318, Color.WHITE); }
    private Button ghost(String s) { return button(s, 0xFFE8E8EA, 0xFF222222); }

    private Button button(String s, int bg, int fg) {
        Button b = new Button(this);
        b.setAllCaps(false);
        b.setText(s);
        b.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14.5f);
        b.setTextColor(fg);
        b.setMinHeight(0);
        b.setMinWidth(0);
        b.setPadding(dp(10), 0, dp(10), 0);
        b.setStateListAnimator(null);
        b.setElevation(0);
        b.setBackground(roundBg(bg, 14));
        return b;
    }

    private GradientDrawable roundBg(int color, int radiusDp) {
        GradientDrawable g = new GradientDrawable();
        g.setColor(color);
        g.setCornerRadius(dp(radiusDp));
        return g;
    }

    private int dp(int v) { return Math.round(v * getResources().getDisplayMetrics().density); }
}
