package com.local.douyincointest;

import android.content.Context;
import android.graphics.Color;
import android.graphics.Insets;
import android.graphics.PixelFormat;
import android.graphics.drawable.GradientDrawable;
import android.os.Build;
import android.provider.Settings;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.View;
import android.view.WindowInsets;
import android.view.WindowManager;
import android.view.WindowMetrics;
import android.widget.LinearLayout;
import android.widget.TextView;

/** 淘金币助手同款的顶部悬浮状态条：当前任务/下一个任务 + 停止。 */
public final class StatusOverlay {
    private final Context context;
    private final Runnable stopAction;
    private final WindowManager wm;
    private LinearLayout root;
    private TextView statusView;
    private TextView stopView;
    private boolean attached;
    private boolean creationFailed;

    public StatusOverlay(Context context, Runnable stopAction) {
        this.context = context.getApplicationContext();
        this.stopAction = stopAction;
        this.wm = (WindowManager) this.context.getSystemService(Context.WINDOW_SERVICE);
    }

    public void show() {
        if (attached || creationFailed || !Settings.canDrawOverlays(context)) return;
        root = new LinearLayout(context);
        root.setOrientation(LinearLayout.HORIZONTAL);
        root.setGravity(Gravity.CENTER_VERTICAL);
        root.setPadding(dp(7), 0, dp(4), 0);
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(0xD9171717);
        bg.setCornerRadius(dp(8));
        root.setBackground(bg);

        statusView = new TextView(context);
        statusView.setTextColor(Color.WHITE);
        statusView.setTextSize(11);
        statusView.setSingleLine(true);
        statusView.setEllipsize(TextUtils.TruncateAt.END);
        statusView.setGravity(Gravity.CENTER_VERTICAL);
        root.addView(statusView, new LinearLayout.LayoutParams(0, -1, 1f));

        stopView = new TextView(context);
        stopView.setText("停止");
        stopView.setTextColor(Color.WHITE);
        stopView.setTextSize(10);
        stopView.setGravity(Gravity.CENTER);
        stopView.setPadding(dp(9), 0, dp(9), 0);
        stopView.setMinWidth(dp(44));
        GradientDrawable stopBg = new GradientDrawable();
        stopBg.setColor(0xE0B42318);
        stopBg.setCornerRadius(dp(7));
        stopView.setBackground(stopBg);
        stopView.setOnClickListener(v -> stopAction.run());
        root.addView(stopView, new LinearLayout.LayoutParams(-2, dp(24)));

        int screenWidth = context.getResources().getDisplayMetrics().widthPixels;
        // Keep the pill narrow and on the far left. Douyin's task-page title is centered and the
        // ad countdown is top-right; a centered wide overlay would physically cover OCR targets.
        int width = Math.min(screenWidth - dp(12), dp(150));
        WindowManager.LayoutParams lp = new WindowManager.LayoutParams(
                width, dp(30), WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                        | WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL
                        | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                PixelFormat.TRANSLUCENT);
        lp.gravity = Gravity.TOP | Gravity.START;
        lp.x = dp(6);
        lp.y = topSafeInset() + dp(4);
        if (Build.VERSION.SDK_INT >= 28) {
            lp.layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES;
        }
        try {
            wm.addView(root, lp);
            attached = true;
            update();
        } catch (Throwable e) {
            creationFailed = true;
            attached = false;
            AppState.log("顶部悬浮状态条创建失败: " + e.getMessage());
        }
    }

    public void hide() {
        if (attached && root != null) {
            try { wm.removeView(root); } catch (Throwable ignored) {}
        }
        attached = false;
        creationFailed = false;
        root = null;
        statusView = null;
        stopView = null;
    }

    public void update() {
        if (!attached || root == null) return;
        root.post(() -> {
            if (!attached || statusView == null || stopView == null) return;
            statusView.setText((DouyinTargetStore.isCloneSelected(context) ? "双·" : "原·") + AppState.overlayStatus());
            stopView.setVisibility((AppState.running || AppState.schedulerRunning) ? View.VISIBLE : View.GONE);
        });
    }

    public boolean isAttached() { return attached; }

    private int topSafeInset() {
        int inset = 0;
        if (Build.VERSION.SDK_INT >= 30) {
            try {
                WindowMetrics metrics = wm.getCurrentWindowMetrics();
                WindowInsets wi = metrics.getWindowInsets();
                Insets safe = wi.getInsetsIgnoringVisibility(WindowInsets.Type.statusBars() | WindowInsets.Type.displayCutout());
                inset = Math.max(inset, safe.top);
            } catch (Throwable ignored) {}
        }
        if (inset <= 0) {
            try {
                int id = context.getResources().getIdentifier("status_bar_height", "dimen", "android");
                if (id > 0) inset = context.getResources().getDimensionPixelSize(id);
            } catch (Throwable ignored) {}
        }
        return Math.max(0, inset);
    }

    private int dp(int v) { return Math.round(v * context.getResources().getDisplayMetrics().density); }
}
