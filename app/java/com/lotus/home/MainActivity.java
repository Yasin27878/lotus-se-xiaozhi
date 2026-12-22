package com.lotus.home;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Intent;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.net.LocalSocket;
import android.net.LocalSocketAddress;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;
import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import org.json.JSONObject;

/**
 * LotusHome — Native Launcher & Control Center for Hejia Xiaohe Lotus SE.
 *
 * - Replaces Android's animated FallbackHome (zero FLAG_KEEP_SCREEN_ON -> lets SoC enter Deep Sleep!)
 * - Only polls @lotus_xz_ctl while foreground (onResume..onPause) -> 0% CPU when screen is off
 * - Direct one-tap access to Xiaozhi AI, Local TF Music, Bluetooth, 4G Modem, LEDs, Volume, and System Settings.
 */
public class MainActivity extends Activity {
    private static final String CTL_SOCK = "lotus_xz_ctl";

    // Palette (Dark Slate)
    private static final int BG_PAGE = Color.parseColor("#0B1120");
    private static final int BG_CARD = Color.parseColor("#162032");
    private static final int BG_BTN = Color.parseColor("#24324A");
    private static final int BORDER_CARD = Color.parseColor("#2A3A54");
    private static final int TEXT_PRI = Color.parseColor("#F1F5F9");
    private static final int TEXT_SEC = Color.parseColor("#94A3B8");
    private static final int ACCENT_BLUE = Color.parseColor("#0284C7");
    private static final int ACCENT_GREEN = Color.parseColor("#059669");
    private static final int ACCENT_AMBER = Color.parseColor("#D97706");
    private static final int ACCENT_RED = Color.parseColor("#DC2626");
    private static final int ACCENT_INDIGO = Color.parseColor("#4F46E5");

    private float density = 2.0f;
    private Handler mainHandler;
    private volatile boolean visible = false;

    // Live UI views
    private TextView tvSubHeader;
    private TextView tvXzStatus;
    private TextView btnXzToggle;
    private TextView tvMusicTitle;
    private TextView tvMusicMeta;
    private TextView btnMusicPlayPause;
    private TextView btnMusicMode;
    private TextView tvBtStatus;
    private TextView btnBtToggle;
    private TextView tvCellStatus;
    private TextView btnCellToggle;
    private TextView tvVolVal;
    private TextView tvWakeStatus;
    private TextView btnPmAuto;
    private TextView btnPmAc;
    private TextView btnPmBat;

    private final Runnable pollTask = new Runnable() {
        @Override
        public void run() {
            if (!visible) return;
            refreshStatusAsync();
            mainHandler.postDelayed(this, 2000L);
        }
    };

    private int dp(int v) {
        return Math.round(v * density);
    }

    private GradientDrawable roundedBox(int fill, int stroke, int radiusDp) {
        GradientDrawable d = new GradientDrawable();
        d.setColor(fill);
        d.setCornerRadius(dp(radiusDp));
        if (stroke != 0) d.setStroke(dp(1), stroke);
        return d;
    }

    private TextView makeBtn(String label, int bgColor, int textSizeSp, View.OnClickListener onClick) {
        TextView tv = new TextView(this);
        tv.setText(label);
        tv.setTextSize(textSizeSp);
        tv.setTextColor(TEXT_PRI);
        tv.setTypeface(null, Typeface.BOLD);
        tv.setGravity(Gravity.CENTER);
        tv.setPadding(dp(10), dp(12), dp(10), dp(12));
        tv.setBackground(roundedBox(bgColor, 0, 10));
        tv.setOnClickListener(onClick);
        return tv;
    }

    private LinearLayout makeCard() {
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setPadding(dp(14), dp(12), dp(14), dp(12));
        card.setBackground(roundedBox(BG_CARD, BORDER_CARD, 14));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.setMargins(0, 0, 0, dp(10));
        card.setLayoutParams(lp);
        return card;
    }

    private TextView makeSectionLabel(String text) {
        TextView tv = new TextView(this);
        tv.setText(text);
        tv.setTextSize(12);
        tv.setTextColor(TEXT_SEC);
        tv.setTypeface(null, Typeface.BOLD);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.setMargins(0, 0, 0, dp(6));
        tv.setLayoutParams(lp);
        return tv;
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        density = getResources().getDisplayMetrics().density;
        mainHandler = new Handler(Looper.getMainLooper());
        try {
            startForegroundService(new Intent(this, BleConfigService.class));
        } catch (Throwable ignored) {}

        ScrollView scroll = new ScrollView(this);
        scroll.setFillViewport(true);
        scroll.setBackgroundColor(BG_PAGE);

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(dp(14), dp(14), dp(14), dp(18));
        scroll.addView(root);

        // ===== Header =====
        LinearLayout header = new LinearLayout(this);
        header.setOrientation(LinearLayout.HORIZONTAL);
        header.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams hlp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        hlp.setMargins(0, 0, 0, dp(12));
        header.setLayoutParams(hlp);

        LinearLayout titleCol = new LinearLayout(this);
        titleCol.setOrientation(LinearLayout.VERTICAL);
        LinearLayout.LayoutParams tclp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        titleCol.setLayoutParams(tclp);

        TextView tvTitle = new TextView(this);
        tvTitle.setText("和家小荷 · 控制中心");
        tvTitle.setTextSize(20);
        tvTitle.setTextColor(TEXT_PRI);
        tvTitle.setTypeface(null, Typeface.BOLD);
        titleCol.addView(tvTitle);

        tvSubHeader = new TextView(this);
        tvSubHeader.setText("正在读取设备状态...");
        tvSubHeader.setTextSize(12);
        tvSubHeader.setTextColor(TEXT_SEC);
        titleCol.addView(tvSubHeader);
        header.addView(titleCol);

        TextView btnTopSettings = makeBtn("⚙ 设置", BG_BTN, 13, v -> openIntent("android.settings.SETTINGS"));
        header.addView(btnTopSettings);
        root.addView(header);

        // ===== Card 1: Xiaozhi AI =====
        LinearLayout xzCard = makeCard();
        xzCard.addView(makeSectionLabel("小智 AI 语音助手"));
        LinearLayout xzRow = new LinearLayout(this);
        xzRow.setOrientation(LinearLayout.HORIZONTAL);
        xzRow.setGravity(Gravity.CENTER_VERTICAL);

        tvXzStatus = new TextView(this);
        tvXzStatus.setText("状态：待机中");
        tvXzStatus.setTextSize(15);
        tvXzStatus.setTextColor(TEXT_PRI);
        tvXzStatus.setLayoutParams(new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        xzRow.addView(tvXzStatus);

        btnXzToggle = makeBtn("唤醒小智", ACCENT_INDIGO, 14, v -> sendCmd("TOGGLE", "正在切换小智状态..."));
        xzRow.addView(btnXzToggle);
        xzCard.addView(xzRow);
        root.addView(xzCard);

        // ===== Card 1.5: Dual Power Mode & Offline Wake-Word ("小智小智") =====
        LinearLayout wakeCard = makeCard();
        wakeCard.addView(makeSectionLabel("供电模式与离线唤醒（小智小智）"));
        tvWakeStatus = new TextView(this);
        tvWakeStatus.setText("读取中...");
        tvWakeStatus.setTextSize(13);
        tvWakeStatus.setTextColor(TEXT_PRI);
        LinearLayout.LayoutParams wslp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        wslp.setMargins(0, 0, 0, dp(8));
        tvWakeStatus.setLayoutParams(wslp);
        wakeCard.addView(tvWakeStatus);

        LinearLayout pmRow = new LinearLayout(this);
        pmRow.setOrientation(LinearLayout.HORIZONTAL);
        btnPmAuto = makeBtn("⚡ 自动双模式", BG_BTN, 12, v -> sendCmd("POWER_MODE auto", "已切为自动双模式（插电唤醒/拔电省电）"));
        btnPmAc = makeBtn("🎙 常开唤醒", BG_BTN, 12, v -> sendCmd("POWER_MODE ac", "已强制开启「小智小智」语音唤醒"));
        btnPmBat = makeBtn("🔋 电池省电", BG_BTN, 12, v -> sendCmd("POWER_MODE battery", "已切为电池省电模式（关闭常驻唤醒）"));
        addWeighted(pmRow, btnPmAuto, 1.15f, 0, 4);
        addWeighted(pmRow, btnPmAc, 1f, 4, 4);
        addWeighted(pmRow, btnPmBat, 1f, 4, 0);
        wakeCard.addView(pmRow);
        root.addView(wakeCard);

        // ===== Card 2: Local TF / Internal Music =====
        LinearLayout musicCard = makeCard();
        LinearLayout mHeader = new LinearLayout(this);
        mHeader.setOrientation(LinearLayout.HORIZONTAL);
        mHeader.setGravity(Gravity.CENTER_VERTICAL);

        tvMusicMeta = new TextView(this);
        tvMusicMeta.setText("本地音乐 · 未插TF卡");
        tvMusicMeta.setTextSize(12);
        tvMusicMeta.setTextColor(TEXT_SEC);
        tvMusicMeta.setTypeface(null, Typeface.BOLD);
        tvMusicMeta.setLayoutParams(new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        mHeader.addView(tvMusicMeta);

        btnMusicMode = makeBtn("顺序播放", BG_BTN, 11, v -> sendCmd("MUSIC_MODE", "切换循环模式"));
        btnMusicMode.setPadding(dp(10), dp(5), dp(10), dp(5));
        mHeader.addView(btnMusicMode);
        musicCard.addView(mHeader);

        tvMusicTitle = new TextView(this);
        tvMusicTitle.setText("未在播放");
        tvMusicTitle.setTextSize(16);
        tvMusicTitle.setTextColor(TEXT_PRI);
        tvMusicTitle.setTypeface(null, Typeface.BOLD);
        tvMusicTitle.setSingleLine(true);
        LinearLayout.LayoutParams mtlp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        mtlp.setMargins(0, dp(6), 0, dp(10));
        tvMusicTitle.setLayoutParams(mtlp);
        musicCard.addView(tvMusicTitle);

        LinearLayout mBtns = new LinearLayout(this);
        mBtns.setOrientation(LinearLayout.HORIZONTAL);
        TextView bPrev = makeBtn("⏮ 上一首", BG_BTN, 13, v -> sendCmd("MUSIC_PREV", null));
        btnMusicPlayPause = makeBtn("▶ 播放", ACCENT_BLUE, 13, v -> sendCmd("MUSIC_TOGGLE", null));
        TextView bNext = makeBtn("⏭ 下一首", BG_BTN, 13, v -> sendCmd("MUSIC_NEXT", null));
        TextView bStop = makeBtn("⏹ 停止", BG_BTN, 13, v -> sendCmd("MUSIC_STOP", null));
        addWeighted(mBtns, bPrev, 1f, 0, 4);
        addWeighted(mBtns, btnMusicPlayPause, 1.2f, 4, 4);
        addWeighted(mBtns, bNext, 1f, 4, 4);
        addWeighted(mBtns, bStop, 0.9f, 4, 0);
        musicCard.addView(mBtns);
        root.addView(musicCard);

        // ===== Row: Bluetooth + 4G Cellular =====
        LinearLayout netRow = new LinearLayout(this);
        netRow.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams nrlp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        nrlp.setMargins(0, 0, 0, dp(10));
        netRow.setLayoutParams(nrlp);

        // Bluetooth Card
        LinearLayout btCard = new LinearLayout(this);
        btCard.setOrientation(LinearLayout.VERTICAL);
        btCard.setPadding(dp(12), dp(12), dp(12), dp(12));
        btCard.setBackground(roundedBox(BG_CARD, BORDER_CARD, 14));
        btCard.addView(makeSectionLabel("蓝牙音箱"));
        tvBtStatus = new TextView(this);
        tvBtStatus.setText("读取中...");
        tvBtStatus.setTextSize(13);
        tvBtStatus.setTextColor(TEXT_PRI);
        tvBtStatus.setSingleLine(true);
        LinearLayout.LayoutParams bslp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        bslp.setMargins(0, 0, 0, dp(8));
        tvBtStatus.setLayoutParams(bslp);
        btCard.addView(tvBtStatus);

        btnBtToggle = makeBtn("开关蓝牙", ACCENT_BLUE, 13, v -> sendCmd("BT_TOGGLE", null));
        LinearLayout.LayoutParams btlp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        btlp.setMargins(0, 0, 0, dp(6));
        btnBtToggle.setLayoutParams(btlp);
        btCard.addView(btnBtToggle);

        TextView btnBtDisc = makeBtn("断开/换设备", BG_BTN, 12, v -> sendCmd("BT_DISCONNECT", "已断开并开放25秒配对"));
        btnBtDisc.setPadding(dp(8), dp(8), dp(8), dp(8));
        btCard.addView(btnBtDisc);
        addWeighted(netRow, btCard, 1f, 0, 5);

        // 4G Cellular Card
        LinearLayout cellCard = new LinearLayout(this);
        cellCard.setOrientation(LinearLayout.VERTICAL);
        cellCard.setPadding(dp(12), dp(12), dp(12), dp(12));
        cellCard.setBackground(roundedBox(BG_CARD, BORDER_CARD, 14));
        cellCard.addView(makeSectionLabel("4G 蜂窝基带"));
        tvCellStatus = new TextView(this);
        tvCellStatus.setText("读取中...");
        tvCellStatus.setTextSize(13);
        tvCellStatus.setTextColor(TEXT_PRI);
        tvCellStatus.setSingleLine(true);
        LinearLayout.LayoutParams cslp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        cslp.setMargins(0, 0, 0, dp(8));
        tvCellStatus.setLayoutParams(cslp);
        cellCard.addView(tvCellStatus);

        btnCellToggle = makeBtn("切换 4G", BG_BTN, 13, v -> sendCmd("CELL_TOGGLE", "正在切换4G基带..."));
        LinearLayout.LayoutParams ctlp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        ctlp.setMargins(0, 0, 0, dp(6));
        btnCellToggle.setLayoutParams(ctlp);
        cellCard.addView(btnCellToggle);

        TextView btnWifiSet = makeBtn("Wi-Fi 设置", BG_BTN, 12, v -> openIntent("android.settings.WIFI_SETTINGS"));
        btnWifiSet.setPadding(dp(8), dp(8), dp(8), dp(8));
        cellCard.addView(btnWifiSet);
        addWeighted(netRow, cellCard, 1f, 5, 0);
        root.addView(netRow);

        // ===== Card 4: Volume & RGB LED Ring =====
        LinearLayout avCard = makeCard();
        avCard.addView(makeSectionLabel("音量与顶部灯环"));
        LinearLayout volRow = new LinearLayout(this);
        volRow.setOrientation(LinearLayout.HORIZONTAL);
        volRow.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams vrlp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        vrlp.setMargins(0, 0, 0, dp(8));
        volRow.setLayoutParams(vrlp);

        TextView bVolDn = makeBtn("➖ 减小", BG_BTN, 13, v -> sendCmd("VOL_DOWN", null));
        tvVolVal = new TextView(this);
        tvVolVal.setText("音量 --%");
        tvVolVal.setTextSize(15);
        tvVolVal.setTextColor(TEXT_PRI);
        tvVolVal.setTypeface(null, Typeface.BOLD);
        tvVolVal.setGravity(Gravity.CENTER);
        TextView bVolUp = makeBtn("➕ 增大", BG_BTN, 13, v -> sendCmd("VOL_UP", null));
        addWeighted(volRow, bVolDn, 1f, 0, 6);
        addWeighted(volRow, tvVolVal, 1f, 4, 4);
        addWeighted(volRow, bVolUp, 1f, 6, 0);
        avCard.addView(volRow);

        LinearLayout ledRow1 = new LinearLayout(this);
        ledRow1.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams l1lp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        l1lp.setMargins(0, 0, 0, dp(6));
        ledRow1.setLayoutParams(l1lp);
        addColorBtn(ledRow1, "熄灯", BG_BTN, "LED_OFF", 0, 3);
        addColorBtn(ledRow1, "暖白", Color.parseColor("#B45309"), "LED_RGB 220 130 35", 3, 3);
        addColorBtn(ledRow1, "红", Color.parseColor("#DC2626"), "LED_RGB 230 0 0", 3, 3);
        addColorBtn(ledRow1, "橙", Color.parseColor("#EA580C"), "LED_RGB 230 65 0", 3, 3);
        addColorBtn(ledRow1, "黄", Color.parseColor("#CA8A04"), "LED_RGB 230 160 0", 3, 3);
        addColorBtn(ledRow1, "绿", Color.parseColor("#16A34A"), "LED_RGB 0 220 0", 3, 0);
        avCard.addView(ledRow1);

        LinearLayout ledRow2 = new LinearLayout(this);
        ledRow2.setOrientation(LinearLayout.HORIZONTAL);
        addColorBtn(ledRow2, "青", Color.parseColor("#0891B2"), "LED_RGB 0 200 200", 0, 3);
        addColorBtn(ledRow2, "蓝", Color.parseColor("#2563EB"), "LED_RGB 0 0 230", 3, 3);
        addColorBtn(ledRow2, "紫", Color.parseColor("#7C3AED"), "LED_RGB 160 0 230", 3, 3);
        addColorBtn(ledRow2, "粉", Color.parseColor("#DB2777"), "LED_RGB 230 25 110", 3, 3);
        addColorBtn(ledRow2, "跑马", BG_BTN, "LED_MARQUEE", 3, 3);
        addColorBtn(ledRow2, "🌈彩虹", Color.parseColor("#6366F1"), "LED_RAINBOW", 3, 0);
        avCard.addView(ledRow2);
        root.addView(avCard);

        // ===== Card 5: System Shortcuts & Power =====
        LinearLayout sysCard = makeCard();
        sysCard.addView(makeSectionLabel("系统入口与电源"));
        LinearLayout sysRow1 = new LinearLayout(this);
        sysRow1.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams s1lp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        s1lp.setMargins(0, 0, 0, dp(8));
        sysRow1.setLayoutParams(s1lp);

        TextView bSys = makeBtn("⚙ 系统设置", BG_BTN, 13, v -> openIntent("android.settings.SETTINGS"));
        TextView bBat = makeBtn("🔋 电池详情", BG_BTN, 13, v -> openIntent("android.intent.action.POWER_USAGE_SUMMARY"));
        addWeighted(sysRow1, bSys, 1f, 0, 5);
        addWeighted(sysRow1, bBat, 1f, 5, 0);
        sysCard.addView(sysRow1);

        LinearLayout sysRow2 = new LinearLayout(this);
        sysRow2.setOrientation(LinearLayout.HORIZONTAL);
        TextView bReboot = makeBtn("🔄 重启音箱", ACCENT_AMBER, 13, v -> confirmPower("重启音箱", "确定要立即重启和家小荷吗？", "REBOOT"));
        TextView bShut = makeBtn("⏻ 安全关机", ACCENT_RED, 13, v -> confirmPower("安全关机", "确定要立即关闭音箱电源吗？", "SHUTDOWN"));
        addWeighted(sysRow2, bReboot, 1f, 0, 5);
        addWeighted(sysRow2, bShut, 1f, 5, 0);
        sysCard.addView(sysRow2);
        root.addView(sysCard);

        setContentView(scroll);
    }

    private void addColorBtn(LinearLayout parent, String label, int bgColor, String cmd, int leftDp, int rightDp) {
        TextView btn = makeBtn(label, bgColor, 12, v -> sendCmd(cmd, null));
        btn.setPadding(dp(4), dp(10), dp(4), dp(10));
        addWeighted(parent, btn, 1f, leftDp, rightDp);
    }

    private void addWeighted(LinearLayout parent, View child, float weight, int leftDp, int rightDp) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, weight);
        lp.setMargins(dp(leftDp), 0, dp(rightDp), 0);
        parent.addView(child, lp);
    }

    @Override
    protected void onResume() {
        super.onResume();
        visible = true;
        mainHandler.removeCallbacks(pollTask);
        mainHandler.postDelayed(pollTask, 50L);
    }

    @Override
    protected void onPause() {
        super.onPause();
        visible = false;
        mainHandler.removeCallbacks(pollTask);
    }

    @Override
    public void onBackPressed() {
        // Stay on Home screen
    }

    private void openIntent(String action) {
        try {
            Intent i = new Intent(action);
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            startActivity(i);
        } catch (Throwable t) {
            Toast.makeText(this, "打开失败: " + t.getMessage(), Toast.LENGTH_SHORT).show();
        }
    }

    private void confirmPower(String title, String msg, final String cmd) {
        new AlertDialog.Builder(this)
            .setTitle(title)
            .setMessage(msg)
            .setPositiveButton("确定", (d, w) -> sendCmd(cmd, "正在执行" + title + "..."))
            .setNegativeButton("取消", null)
            .show();
    }

    private void sendCmd(final String cmd, final String toastMsg) {
        if (toastMsg != null) {
            Toast.makeText(this, toastMsg, Toast.LENGTH_SHORT).show();
        }
        new Thread(() -> {
            try (LocalSocket sock = new LocalSocket()) {
                sock.connect(new LocalSocketAddress(CTL_SOCK, LocalSocketAddress.Namespace.ABSTRACT));
                sock.setSoTimeout(1500);
                OutputStream os = sock.getOutputStream();
                os.write((cmd + "\n").getBytes(StandardCharsets.UTF_8));
                os.flush();
            } catch (Throwable t) {
                runOnUiThread(() -> Toast.makeText(MainActivity.this, "服务未响应: " + t.getMessage(), Toast.LENGTH_SHORT).show());
                return;
            }
            mainHandler.postDelayed(this::refreshStatusAsync, 350L);
        }, "HomeCmd").start();
    }

    private void refreshStatusAsync() {
        new Thread(() -> {
            try (LocalSocket sock = new LocalSocket()) {
                sock.connect(new LocalSocketAddress(CTL_SOCK, LocalSocketAddress.Namespace.ABSTRACT));
                sock.setSoTimeout(1500);
                OutputStream os = sock.getOutputStream();
                os.write("STATUS\n".getBytes(StandardCharsets.UTF_8));
                os.flush();
                try (BufferedReader br = new BufferedReader(new InputStreamReader(sock.getInputStream(), StandardCharsets.UTF_8))) {
                    String line = br.readLine();
                    if (line != null && line.startsWith("{")) {
                        final JSONObject j = new JSONObject(line);
                        runOnUiThread(() -> applyStatus(j));
                    }
                }
            } catch (Throwable ignored) {}
        }, "HomeStat").start();
    }

    private void applyStatus(JSONObject j) {
        int bat = j.optInt("bat_pct", 0);
        String batSt = j.optString("bat_status", "");
        String batCn = "Charging".equalsIgnoreCase(batSt) ? "充电中"
            : ("Full".equalsIgnoreCase(batSt) ? "已充满" : "电池供电");
        String ip = j.optString("wifi_ip", "");
        tvSubHeader.setText("电量 " + bat + "% (" + batCn + ")  ·  Wi-Fi " + (ip.isEmpty() ? "未连接" : ip));

        int xz = j.optInt("xz_state", 0);
        if (xz == 0) {
            tvXzStatus.setText("状态：待机就绪");
            btnXzToggle.setText("唤醒小智");
            btnXzToggle.setBackground(roundedBox(ACCENT_INDIGO, 0, 10));
        } else if (xz == 1) {
            tvXzStatus.setText("状态：正在连接...");
            btnXzToggle.setText("停止");
            btnXzToggle.setBackground(roundedBox(ACCENT_AMBER, 0, 10));
        } else if (xz == 2) {
            tvXzStatus.setText("状态：正在聆听...");
            btnXzToggle.setText("结束对话");
            btnXzToggle.setBackground(roundedBox(ACCENT_GREEN, 0, 10));
        } else {
            tvXzStatus.setText("状态：小智回复中...");
            btnXzToggle.setText("打断重听");
            btnXzToggle.setBackground(roundedBox(ACCENT_BLUE, 0, 10));
        }

        boolean tf = j.optBoolean("tf_mounted", false);
        String mSt = j.optString("music_state", "stopped");
        String mTitle = j.optString("music_title", "");
        String mMode = j.optString("music_mode", "order");
        tvMusicMeta.setText("本地音乐 · " + (tf ? "TF卡已插入" : "内置存储"));
        btnMusicMode.setText("random".equals(mMode) ? "随机播放" : ("single".equals(mMode) ? "单曲循环" : "顺序播放"));
        if ("playing".equals(mSt)) {
            tvMusicTitle.setText("♪ 正在播放：" + (mTitle.isEmpty() ? "本地音乐" : mTitle));
            btnMusicPlayPause.setText("⏸ 暂停");
            btnMusicPlayPause.setBackground(roundedBox(ACCENT_GREEN, 0, 10));
        } else if ("paused".equals(mSt)) {
            tvMusicTitle.setText("已暂停：" + (mTitle.isEmpty() ? "本地音乐" : mTitle));
            btnMusicPlayPause.setText("▶ 继续");
            btnMusicPlayPause.setBackground(roundedBox(ACCENT_BLUE, 0, 10));
        } else {
            tvMusicTitle.setText("未在播放");
            btnMusicPlayPause.setText("▶ 播放");
            btnMusicPlayPause.setBackground(roundedBox(ACCENT_BLUE, 0, 10));
        }

        boolean btOn = j.optBoolean("bt_on", false);
        boolean btConn = j.optBoolean("bt_conn", false);
        String btDev = j.optString("bt_dev", "");
        if (!btOn) {
            tvBtStatus.setText("已关闭");
            btnBtToggle.setText("打开蓝牙");
            btnBtToggle.setBackground(roundedBox(BG_BTN, 0, 10));
        } else if (btConn) {
            tvBtStatus.setText("已连：" + (btDev.isEmpty() ? "设备" : btDev));
            btnBtToggle.setText("关闭蓝牙");
            btnBtToggle.setBackground(roundedBox(ACCENT_GREEN, 0, 10));
        } else {
            tvBtStatus.setText("已开启（等待连接）");
            btnBtToggle.setText("关闭蓝牙");
            btnBtToggle.setBackground(roundedBox(ACCENT_BLUE, 0, 10));
        }

        boolean cellOn = j.optBoolean("cell_on", false);
        String sim = j.optString("sim_state", "ABSENT");
        String simCn = ("ABSENT".equalsIgnoreCase(sim) || "UNKNOWN".equalsIgnoreCase(sim)) ? "无SIM卡" : sim;
        tvCellStatus.setText((cellOn ? "已开启" : "已关闭省电") + " · " + simCn);
        btnCellToggle.setText(cellOn ? "关闭 4G 省电" : "打开 4G 基带");
        btnCellToggle.setBackground(roundedBox(cellOn ? ACCENT_GREEN : BG_BTN, 0, 10));

        int volPct = j.optInt("vol_pct", 0);
        tvVolVal.setText("音量 " + volPct + "%");

        String pm = j.optString("power_mode", "auto");
        boolean acOn = j.optBoolean("ac_online", false);
        boolean wakeOn = j.optBoolean("wakeup_active", false);
        String wakeWord = j.optString("wake_word", "小智小智");
        String srcTxt = acOn ? "已插电" : "电池供电";
        String engTxt = wakeOn ? ("「" + wakeWord + "」离线唤醒待命中") : "已休眠（仅按键唤醒，省电）";
        tvWakeStatus.setText(srcTxt + " · " + engTxt);
        btnPmAuto.setBackground(roundedBox("auto".equals(pm) ? ACCENT_BLUE : BG_BTN, 0, 10));
        btnPmAc.setBackground(roundedBox("ac".equals(pm) ? ACCENT_GREEN : BG_BTN, 0, 10));
        btnPmBat.setBackground(roundedBox("battery".equals(pm) ? ACCENT_AMBER : BG_BTN, 0, 10));
    }
}
