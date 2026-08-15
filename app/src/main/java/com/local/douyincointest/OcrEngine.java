package com.local.douyincointest;

import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Rect;
import android.os.ParcelFileDescriptor;
import android.os.SystemClock;

import com.google.mlkit.vision.common.InputImage;
import com.google.mlkit.vision.text.Text;
import com.google.mlkit.vision.text.TextRecognition;
import com.google.mlkit.vision.text.TextRecognizer;
import com.google.mlkit.vision.text.chinese.ChineseTextRecognizerOptions;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

public final class OcrEngine {
    private static final long SCREENSHOT_MIN_INTERVAL_MS = 350;
    private final TextRecognizer recognizer = TextRecognition.getClient(
            new ChineseTextRecognizerOptions.Builder().build());
    private final Object screenshotLock = new Object();
    private long lastScreenshotRequestAt = 0L;

    public Snapshot captureFull() throws Exception {
        return captureRegion(0f, 0.015f, 1f, 0.985f, 1000);
    }

    public Snapshot captureTaskList() throws Exception {
        return captureRegion(0f, 0.04f, 1f, 0.985f, 1000);
    }

    public Snapshot captureTopRight() throws Exception {
        return captureRegion(0.62f, 0.015f, 0.995f, 0.22f, 700);
    }

    /** 赚钱任务页顶部标题专用超小 ROI，只用于快速判断当前是否已经在任务页。 */
    public Snapshot captureTaskTitle() throws Exception {
        return captureRegion(0.28f, 0.035f, 0.72f, 0.115f, 520);
    }

    /**
     * 赚钱任务页顶部结构 ROI。部分系统双开/XSpace 中“赚钱任务”四个字偶尔 OCR 漏识别，
     * 但“金币收益/现金收益/去提现/详情”这一组顶部结构仍然稳定存在。
     * 用它做任务列表的第二确认，不依赖单一标题。
     */
    public Snapshot captureTaskHeader() throws Exception {
        return captureRegion(0.00f, 0.035f, 1.00f, 0.34f, 900);
    }

    public Snapshot captureCenterPopup() throws Exception {
        return captureRegion(0.06f, 0.16f, 0.94f, 0.78f, 900);
    }

    public Snapshot captureBottomNav() throws Exception {
        return captureRegion(0f, 0.82f, 1f, 0.995f, 1000);
    }

    /** 底部中间“赚钱”入口专用 ROI，避免全底栏 OCR。 */
    public Snapshot captureMoneyNav() throws Exception {
        return captureRegion(0.34f, 0.895f, 0.66f, 0.995f, 620);
    }

    /** 底部左侧“首页”入口专用 ROI。 */
    public Snapshot captureHomeNav() throws Exception {
        return captureRegion(0.00f, 0.895f, 0.23f, 0.995f, 520);
    }

    /** 任务列表主体 ROI：避开顶部收益卡和最底部悬浮宝箱。 */
    public Snapshot captureTaskBody() throws Exception {
        return captureRegion(0.02f, 0.15f, 0.98f, 0.965f, 1050);
    }

    /** 右下角浮动宝箱及“点击领/xx分xx秒后领”专用 ROI。 */
    public Snapshot captureTreasureBox() throws Exception {
        return captureRegion(0.68f, 0.72f, 0.995f, 0.985f, 650);
    }

    /** “天天预约领金币”中央主按钮区域。 */
    public Snapshot captureReserveCenter() throws Exception {
        return captureRegion(0.10f, 0.45f, 0.90f, 0.76f, 850);
    }

    /**
     * 点击“看视频xx秒领”后，首页左侧中部的预约奖励倒计时/返回入口。
     * ROI 覆盖大约屏幕左侧 0~42%、垂直 28~68%，兼容 1080x2340 / 1440x3200 等分辨率。
     */
    public Snapshot captureReserveRewardLeft() throws Exception {
        return captureRegion(0.00f, 0.28f, 0.42f, 0.68f, 650);
    }

    /**
     * “连续签到赚大钱”视频跳首页后的左侧倒计时/返回浮条。
     * 实机截图中中心约位于屏幕高度25%左右，范围比预约任务更靠上。
     */
    public Snapshot captureSignRewardLeft() throws Exception {
        return captureRegion(0.00f, 0.18f, 0.28f, 0.40f, 520);
    }

    /**
     * 底部中间“赚钱”红色钱袋图标检测。
     * 这里故意不用 OCR/模板库：图标在底栏中央且红色面积很大，直接在固定 ROI 内
     * 对红色像素聚类求中心，速度和稳定性都比识别“赚钱”两个字更好。
     */
    public MoneyNavHit detectMoneyNavIcon() throws Exception {
        Bitmap bitmap = takeScreenshotBlocking();
        try {
            int w = bitmap.getWidth(), h = bitmap.getHeight();
            int l = clamp(Math.round(w * 0.34f), 0, w - 2);
            int r = clamp(Math.round(w * 0.66f), l + 1, w);
            int t = clamp(Math.round(h * 0.875f), 0, h - 2);
            int b = clamp(Math.round(h * 0.995f), t + 1, h);

            long sx = 0, sy = 0;
            int count = 0, minX = r, minY = b, maxX = l, maxY = t;
            int step = Math.max(2, Math.round(Math.min(w, h) / 900f));
            for (int y = t; y < b; y += step) {
                for (int x = l; x < r; x += step) {
                    int c = bitmap.getPixel(x, y);
                    int rr = (c >> 16) & 255, gg = (c >> 8) & 255, bb = c & 255;
                    // 抖音极速版赚钱钱袋主色：高红、低绿蓝。允许视频底色有少量偏色。
                    boolean red = rr >= 185 && rr - gg >= 65 && rr - bb >= 45 && gg <= 145;
                    if (!red) continue;
                    count++; sx += x; sy += y;
                    if (x < minX) minX = x; if (x > maxX) maxX = x;
                    if (y < minY) minY = y; if (y > maxY) maxY = y;
                }
            }
            if (count < 220) return new MoneyNavHit(false, 0, 0, count, 0, 0);
            int bw = Math.max(0, maxX - minX), bh = Math.max(0, maxY - minY);
            // 排除细小红字/进度条：真正钱袋在该 ROI 内至少占一定宽高。
            if (bw < w * 0.075f || bh < h * 0.035f)
                return new MoneyNavHit(false, 0, 0, count, bw, bh);
            int cx = (int)(sx / Math.max(1, count));
            int cy = (int)(sy / Math.max(1, count));
            // 中心必须仍位于底栏中央附近，防止把两侧红色 badge 当入口。
            boolean centerOk = cx > w * 0.40f && cx < w * 0.60f && cy > h * 0.89f;
            return new MoneyNavHit(centerOk, cx, cy, count, bw, bh);
        } finally { bitmap.recycle(); }
    }

    public static final class MoneyNavHit {
        public final boolean found;
        public final int x, y, redSamples, width, height;
        MoneyNavHit(boolean found, int x, int y, int redSamples, int width, int height) {
            this.found = found; this.x = x; this.y = y; this.redSamples = redSamples;
            this.width = width; this.height = height;
        }
    }

    /**
     * 任务列表有中间/底部模态弹窗时，背景白色标题区会被统一蒙上一层灰色。
     * 这里不依赖弹窗文案，而是采样顶部任务页白色背景的亮度。仅应在 OCR 已经
     * 确认背景是“赚钱任务”列表时调用，避免把视频页等深色页面误判成弹窗。
     */
    public boolean isLikelyDimmedTaskScreen() throws Exception {
        Bitmap bitmap = takeScreenshotBlocking();
        try {
            int w = bitmap.getWidth(), h = bitmap.getHeight();
            // 只采任务页标题“赚钱任务”周围的固定白色空白，不再覆盖下面红色收益卡。
            // 正常页面这里接近纯白；模态弹窗出现时系统会把整个背景压成灰色。
            float[][] patches = new float[][]{
                    {0.18f, 0.055f, 0.34f, 0.095f},
                    {0.66f, 0.055f, 0.80f, 0.095f},
                    {0.20f, 0.100f, 0.80f, 0.118f}
            };
            int darkPatches = 0, validPatches = 0;
            for (float[] p : patches) {
                int l=clamp(Math.round(w*p[0]),0,w-2), r=clamp(Math.round(w*p[2]),l+1,w);
                int t=clamp(Math.round(h*p[1]),0,h-2), b=clamp(Math.round(h*p[3]),t+1,h);
                long lumSum=0; int samples=0, bright=0;
                int sx=Math.max(3,(r-l)/28), sy=Math.max(3,(b-t)/10);
                for(int y=t;y<b;y+=sy) for(int x=l;x<r;x+=sx) {
                    int c=bitmap.getPixel(x,y);
                    int rr=(c>>16)&255, gg=(c>>8)&255, bb=c&255;
                    int lum=(rr*54+gg*183+bb*19)>>8;
                    lumSum+=lum; samples++;
                    if(rr>232 && gg>232 && bb>232) bright++;
                }
                if(samples==0) continue;
                validPatches++;
                float avg=lumSum/(float)samples, whiteRatio=bright/(float)samples;
                if(avg<218f && whiteRatio<0.45f) darkPatches++;
            }
            // 至少两个独立白色锚点同时变暗才认为存在遮罩，避免文字/图标局部影响。
            return validPatches >= 2 && darkPatches >= 2;
        } finally { bitmap.recycle(); }
    }

    public Snapshot captureRegion(float leftF, float topF, float rightF, float bottomF, int maxWidth) throws Exception {
        Bitmap bitmap = takeScreenshotBlocking();
        if (bitmap == null) throw new IllegalStateException("Shizuku screencap 截图失败");
        Bitmap crop = bitmap;
        Bitmap recognition = bitmap;
        float scale = 1f;
        int xOffset = 0, yOffset = 0;
        try {
            int l = clamp(Math.round(bitmap.getWidth() * leftF), 0, bitmap.getWidth() - 2);
            int t = clamp(Math.round(bitmap.getHeight() * topF), 0, bitmap.getHeight() - 2);
            int r = clamp(Math.round(bitmap.getWidth() * rightF), l + 1, bitmap.getWidth());
            int b = clamp(Math.round(bitmap.getHeight() * bottomF), t + 1, bitmap.getHeight());
            if (l != 0 || t != 0 || r != bitmap.getWidth() || b != bitmap.getHeight()) {
                crop = Bitmap.createBitmap(bitmap, l, t, r - l, b - t);
                recognition = crop;
                xOffset = l; yOffset = t;
            }
            if (maxWidth > 0 && recognition.getWidth() > maxWidth) {
                scale = maxWidth / (float) recognition.getWidth();
                int h = Math.max(1, Math.round(recognition.getHeight() * scale));
                recognition = Bitmap.createScaledBitmap(recognition, maxWidth, h, true);
            }
            Text text = recognizeBlocking(recognition);
            List<OcrRow> rows = mergeRows(text, xOffset, yOffset, scale);
            List<OcrRow> elements = extractElements(text, xOffset, yOffset, scale);
            return new Snapshot(bitmap.getWidth(), bitmap.getHeight(), rows, elements);
        } finally {
            if (recognition != crop && recognition != bitmap) recognition.recycle();
            if (crop != bitmap) crop.recycle();
            bitmap.recycle();
        }
    }

    private Bitmap takeScreenshotBlocking() throws Exception {
        synchronized (screenshotLock) {
            long now = SystemClock.elapsedRealtime();
            long wait = SCREENSHOT_MIN_INTERVAL_MS - (now - lastScreenshotRequestAt);
            if (wait > 0) SystemClock.sleep(wait);
            lastScreenshotRequestAt = SystemClock.elapsedRealtime();
        }
        ParcelFileDescriptor pfd = ShizukuShell.openScreenshot();
        if (pfd == null) throw new IllegalStateException("无法从 Shizuku UserService 获取截图管道");
        try (ParcelFileDescriptor.AutoCloseInputStream in = new ParcelFileDescriptor.AutoCloseInputStream(pfd)) {
            Bitmap bitmap = BitmapFactory.decodeStream(in);
            if (bitmap == null) throw new IllegalStateException("screencap PNG 解码失败");
            if (bitmap.getConfig() == Bitmap.Config.ARGB_8888) return bitmap;
            Bitmap copy = bitmap.copy(Bitmap.Config.ARGB_8888, false);
            bitmap.recycle();
            if (copy == null) throw new IllegalStateException("截图 Bitmap 转换失败");
            return copy;
        }
    }

    private Text recognizeBlocking(Bitmap bitmap) throws Exception {
        CountDownLatch latch = new CountDownLatch(1);
        AtomicReference<Text> result = new AtomicReference<>();
        AtomicReference<Throwable> error = new AtomicReference<>();
        recognizer.process(InputImage.fromBitmap(bitmap, 0))
                .addOnSuccessListener(t -> { result.set(t); latch.countDown(); })
                .addOnFailureListener(e -> { error.set(e); latch.countDown(); });
        if (!latch.await(8, TimeUnit.SECONDS)) throw new IllegalStateException("OCR 超时");
        if (error.get() != null) throw new Exception(error.get());
        if (result.get() == null) throw new IllegalStateException("OCR 返回空结果");
        return result.get();
    }

    private List<OcrRow> extractElements(Text text, int xOffset, int yOffset, float scale) {
        List<OcrRow> out = new ArrayList<>();
        float inv = scale <= 0 ? 1f : 1f / scale;
        for (Text.TextBlock block : text.getTextBlocks()) {
            for (Text.Line line : block.getLines()) {
                for (Text.Element e : line.getElements()) {
                    Rect raw = e.getBoundingBox();
                    if (raw == null || e.getText() == null || e.getText().trim().isEmpty()) continue;
                    Rect box = restore(raw, xOffset, yOffset, inv);
                    out.add(new OcrRow(e.getText().trim(), box));
                }
            }
        }
        out.sort(Comparator.comparingInt(a -> a.bounds.centerY()));
        return out;
    }

    private List<OcrRow> mergeRows(Text text, int xOffset, int yOffset, float scale) {
        List<OcrRow> out = new ArrayList<>();
        float inv = scale <= 0 ? 1f : 1f / scale;
        for (Text.TextBlock block : text.getTextBlocks()) {
            for (Text.Line line : block.getLines()) {
                Rect raw = line.getBoundingBox();
                String s = line.getText();
                if (raw == null || s == null || s.trim().isEmpty()) continue;
                out.add(new OcrRow(s.trim(), restore(raw, xOffset, yOffset, inv)));
            }
        }
        out.sort(Comparator.comparingInt(a -> a.bounds.centerY()));
        return out;
    }

    private static Rect restore(Rect raw, int xOffset, int yOffset, float inv) {
        return new Rect(
                Math.round(raw.left * inv) + xOffset,
                Math.round(raw.top * inv) + yOffset,
                Math.round(raw.right * inv) + xOffset,
                Math.round(raw.bottom * inv) + yOffset);
    }

    private static int clamp(int v, int lo, int hi) { return Math.max(lo, Math.min(hi, v)); }
    public void close() { try { recognizer.close(); } catch (Throwable ignored) {} }

    public static final class OcrRow {
        public final String text;
        public final Rect bounds;
        OcrRow(String text, Rect bounds) { this.text = text == null ? "" : text; this.bounds = bounds; }
        public int cx() { return bounds.centerX(); }
        public int cy() { return bounds.centerY(); }
        @Override public String toString() { return '"' + text + '"' + " @" + bounds.toShortString(); }
    }

    public static final class Snapshot {
        public final int width, height;
        public final List<OcrRow> rows, elements;
        Snapshot(int width, int height, List<OcrRow> rows, List<OcrRow> elements) {
            this.width = width; this.height = height; this.rows = rows; this.elements = elements;
        }
        public String allText() {
            StringBuilder sb = new StringBuilder();
            for (OcrRow r : rows) sb.append(r.text).append('\n');
            return sb.toString();
        }
    }
}
