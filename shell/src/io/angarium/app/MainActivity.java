package io.angarium.app;

import android.app.Activity;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.res.ColorStateList;
import android.graphics.Typeface;
import android.os.Bundle;
import android.os.Looper;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.net.InetSocketAddress;
import java.net.Socket;

/**
 * Angarium 壳（驿站）界面：现代深色控制台 + 全屏 Hermes WebView 面板。
 *
 * 设计边界（v0.4.0）：
 *   - APK 内不打包引擎；引擎是外部 payload（/sdcard/Angarium/payload.tar.gz）。
 *   - GUI 来自 payload 内的 web_dist（hermes_cli/web_dist），由 `hermes dashboard
 *     --skip-build --host 127.0.0.1 --port 9119` 在回环地址上提供；WebView 直接加载。
 *   - 全部特权操作走 `su -c`（root 通道）；无 root 时明确报错，不静默降级。
 *   - 不调用 `hermes update`（上游拒绝），更新 = 原子替换前缀目录。
 *
 * 字节码注意：全项目**零匿名内部类 / 零 lambda / 零非静态内部类**（构建脚本会拒绝
 * `*$*.class`）。CI 实测：build-tools 34 的 d8（R8 8.2.2-dev）对 `MainActivity$1.class`
 * 报内部 NPE。具名顶层类 ClickListener / UiHandler / Worker 等是保守形态。
 */
public class MainActivity extends Activity {

    static final String PREFIX = "/data/local/tmp/angarium";
    static final String PAYLOAD = "/sdcard/Angarium/payload.tar.gz";
    static final String URL = "http://127.0.0.1:9119/";
    static final String HOST = "127.0.0.1";
    static final int PORT = 9119;
    static final String RUN = PREFIX + "/run";
    static final String BIN = PREFIX + "/bin/hermes";
    static final String WEB_DIST = PREFIX + "/lib/hermes-agent/app/hermes_cli/web_dist";

    static final int ACT_NONE = 0;
    static final int ACT_CHECK = 1;
    static final int ACT_INSTALL = 2;
    static final int ACT_DOCTOR = 3;
    static final int ACT_START = 4;
    static final int ACT_STOP = 5;
    static final int ACT_RELOAD = 6;
    static final int ACT_TAB_CONSOLE = 7;
    static final int ACT_TAB_WEB = 8;
    static final int ACT_TOGGLE_FULLSCREEN = 9;
    static final int ACT_COPY_LOG = 10;
    static final int ACT_CLEAR_LOG = 11;
    static final int ACT_HERO_PRIMARY = 12;

    static final int TAB_CONSOLE = 0;
    static final int TAB_WEB = 1;

    private static final int STATUS_MAX = 24000;

    private UiHandler ui;
    private ClickListener clicks;

    // 顶栏与状态指示
    private LinearLayout topBar;
    private View headerDot;
    private TextView headerStatusText;
    private TextView tabConsoleBtn;
    private TextView tabWebBtn;
    private TextView fullscreenBtn;
    private ProgressBar busyBar;

    // 控制台页
    private LinearLayout consolePage;
    private TextView heroStateChip;
    private TextView btnHeroPrimary;
    private TextView btnStop;
    private LinearLayout btnInstall;
    private LinearLayout btnCheck;
    private LinearLayout btnDoctor;
    private LinearLayout btnReload;
    private TextView statusLine;
    private ScrollView logScroll;
    private TextView logView;

    // Web 面板页
    private FrameLayout webPage;
    private WebView web;
    private ProgressBar webProgress;
    private LinearLayout webEmptyOverlay;
    private TextView webEmptyTitle;
    private TextView webEmptyHint;
    private TextView webEmptyStartBtn;
    private TextView exitFullscreenPill;

    private volatile boolean busy = false;
    private boolean portRunning = false;
    private boolean webHasLoadedOnce = false;
    private boolean fullscreen = false;
    private int currentTab = TAB_CONSOLE;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        UiTheme.applySystemBars(this);

        ui = new UiHandler(Looper.getMainLooper(), this);
        clicks = new ClickListener(this);

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(UiTheme.BG_ROOT);

        topBar = buildTopBar();
        root.addView(topBar);

        View topDivider = new View(this);
        topDivider.setBackgroundColor(UiTheme.BORDER_SUBTLE);
        root.addView(topDivider, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, Math.max(1, UiTheme.dp(this, 1))));

        busyBar = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
        busyBar.setIndeterminate(true);
        busyBar.setIndeterminateTintList(ColorStateList.valueOf(UiTheme.ACCENT_CYAN));
        busyBar.setVisibility(View.GONE);
        root.addView(busyBar, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, UiTheme.dp(this, 3)));

        FrameLayout content = new FrameLayout(this);
        consolePage = buildConsolePage();
        webPage = buildWebPage();
        content.addView(consolePage, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        content.addView(webPage, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        root.addView(content, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        setContentView(root);

        boolean initialUp = portUp();
        applyPortState(initialUp);
        if (initialUp) {
            switchTab(TAB_WEB);
            web.loadUrl(URL);
        } else {
            switchTab(TAB_CONSOLE);
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        new Thread(new StatusPoller(this)).start();
    }

    @Override
    public void onBackPressed() {
        if (fullscreen) {
            setFullscreen(false);
            return;
        }
        if (currentTab == TAB_WEB) {
            if (web != null && web.canGoBack()) {
                web.goBack();
                return;
            }
            switchTab(TAB_CONSOLE);
            return;
        }
        super.onBackPressed();
    }

    @Override
    protected void onDestroy() {
        if (ui != null) {
            ui.removeCallbacksAndMessages(null);
        }
        if (web != null) {
            web.stopLoading();
            web.destroy();
        }
        super.onDestroy();
    }

    // ---------------------------------------------------------------- UI 构建

    private LinearLayout buildTopBar() {
        int hPad = UiTheme.dp(this, 12);
        int vPad = UiTheme.dp(this, 9);

        LinearLayout bar = new LinearLayout(this);
        bar.setOrientation(LinearLayout.HORIZONTAL);
        bar.setGravity(Gravity.CENTER_VERTICAL);
        bar.setBackgroundColor(UiTheme.BG_BAR);
        bar.setPadding(hPad, vPad, hPad, vPad);

        // 左侧徽标
        TextView badge = new TextView(this);
        badge.setText("A");
        badge.setTextSize(15);
        badge.setTypeface(Typeface.DEFAULT_BOLD);
        badge.setTextColor(UiTheme.TEXT_PRIMARY);
        badge.setGravity(Gravity.CENTER);
        badge.setBackground(UiTheme.cardBg(
                UiTheme.ACCENT_PRIMARY, 0, UiTheme.dp(this, 10), 0));
        LinearLayout.LayoutParams badgeLp = new LinearLayout.LayoutParams(
                UiTheme.dp(this, 32), UiTheme.dp(this, 32));
        badgeLp.rightMargin = UiTheme.dp(this, 10);
        bar.addView(badge, badgeLp);

        // 标题 + 状态行
        LinearLayout titleCol = new LinearLayout(this);
        titleCol.setOrientation(LinearLayout.VERTICAL);

        TextView title = new TextView(this);
        title.setText("Angarium");
        title.setTextSize(15);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        title.setTextColor(UiTheme.TEXT_PRIMARY);
        title.setSingleLine(true);
        titleCol.addView(title);

        LinearLayout statusRow = new LinearLayout(this);
        statusRow.setOrientation(LinearLayout.HORIZONTAL);
        statusRow.setGravity(Gravity.CENTER_VERTICAL);

        headerDot = new View(this);
        headerDot.setBackground(UiTheme.dotDrawable(UiTheme.STATUS_IDLE));
        LinearLayout.LayoutParams dotLp = new LinearLayout.LayoutParams(
                UiTheme.dp(this, 7), UiTheme.dp(this, 7));
        dotLp.rightMargin = UiTheme.dp(this, 5);
        statusRow.addView(headerDot, dotLp);

        headerStatusText = new TextView(this);
        headerStatusText.setText("未启动");
        headerStatusText.setTextSize(11);
        headerStatusText.setTextColor(UiTheme.TEXT_SECONDARY);
        headerStatusText.setSingleLine(true);
        headerStatusText.setEllipsize(TextUtils.TruncateAt.END);
        statusRow.addView(headerStatusText);

        titleCol.addView(statusRow);
        bar.addView(titleCol, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        // 分段切换器 [ 控制台 | 面板 ]
        LinearLayout switcher = new LinearLayout(this);
        switcher.setOrientation(LinearLayout.HORIZONTAL);
        switcher.setGravity(Gravity.CENTER_VERTICAL);
        int swPad = UiTheme.dp(this, 3);
        switcher.setPadding(swPad, swPad, swPad, swPad);
        switcher.setBackground(UiTheme.pillBg(
                UiTheme.BG_ROOT, UiTheme.BORDER_SUBTLE, Math.max(1, UiTheme.dp(this, 1))));

        tabConsoleBtn = makeSegmentButton("控制台", ACT_TAB_CONSOLE);
        tabWebBtn = makeSegmentButton("面板", ACT_TAB_WEB);
        switcher.addView(tabConsoleBtn);
        switcher.addView(tabWebBtn);

        LinearLayout.LayoutParams swLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        swLp.rightMargin = UiTheme.dp(this, 8);
        bar.addView(switcher, swLp);

        fullscreenBtn = new TextView(this);
        fullscreenBtn.setText("全屏");
        fullscreenBtn.setTextSize(11);
        fullscreenBtn.setTypeface(Typeface.DEFAULT_BOLD);
        fullscreenBtn.setTextColor(UiTheme.TEXT_SECONDARY);
        fullscreenBtn.setGravity(Gravity.CENTER);
        fullscreenBtn.setPadding(
                UiTheme.dp(this, 10), UiTheme.dp(this, 7),
                UiTheme.dp(this, 10), UiTheme.dp(this, 7));
        fullscreenBtn.setBackground(UiTheme.ripplePill(
                UiTheme.BG_CARD, UiTheme.BORDER_SUBTLE,
                Math.max(1, UiTheme.dp(this, 1)), UiTheme.RIPPLE_LIGHT));
        fullscreenBtn.setTag(Integer.valueOf(ACT_TOGGLE_FULLSCREEN));
        fullscreenBtn.setOnClickListener(clicks);
        bar.addView(fullscreenBtn);

        return bar;
    }

    private TextView makeSegmentButton(String label, int action) {
        TextView tv = new TextView(this);
        tv.setText(label);
        tv.setTextSize(12);
        tv.setTypeface(Typeface.DEFAULT_BOLD);
        tv.setGravity(Gravity.CENTER);
        tv.setPadding(
                UiTheme.dp(this, 12), UiTheme.dp(this, 5),
                UiTheme.dp(this, 12), UiTheme.dp(this, 5));
        tv.setTag(Integer.valueOf(action));
        tv.setOnClickListener(clicks);
        return tv;
    }

    private LinearLayout buildConsolePage() {
        int pad = UiTheme.dp(this, 12);
        int gap = UiTheme.dp(this, 10);
        int stroke = Math.max(1, UiTheme.dp(this, 1));

        LinearLayout page = new LinearLayout(this);
        page.setOrientation(LinearLayout.VERTICAL);
        page.setPadding(pad, pad, pad, pad);

        // ---- 1. 主状态与操作卡片
        LinearLayout heroCard = new LinearLayout(this);
        heroCard.setOrientation(LinearLayout.VERTICAL);
        int heroPad = UiTheme.dp(this, 14);
        heroCard.setPadding(heroPad, heroPad, heroPad, heroPad);
        heroCard.setBackground(UiTheme.cardBg(
                UiTheme.BG_CARD, UiTheme.BORDER_SUBTLE, UiTheme.dp(this, 16), stroke));

        LinearLayout heroHeader = new LinearLayout(this);
        heroHeader.setOrientation(LinearLayout.HORIZONTAL);
        heroHeader.setGravity(Gravity.CENTER_VERTICAL);

        LinearLayout heroTitleCol = new LinearLayout(this);
        heroTitleCol.setOrientation(LinearLayout.VERTICAL);

        TextView heroTitle = new TextView(this);
        heroTitle.setText("Hermes 引擎工作台");
        heroTitle.setTextSize(15);
        heroTitle.setTypeface(Typeface.DEFAULT_BOLD);
        heroTitle.setTextColor(UiTheme.TEXT_PRIMARY);
        heroTitleCol.addView(heroTitle);

        TextView heroSub = new TextView(this);
        heroSub.setText("回环 " + HOST + ":" + PORT + " · Root (su -c)");
        heroSub.setTextSize(11);
        heroSub.setTextColor(UiTheme.TEXT_SECONDARY);
        heroTitleCol.addView(heroSub);

        heroHeader.addView(heroTitleCol, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        heroStateChip = new TextView(this);
        heroStateChip.setText("未启动");
        heroStateChip.setTextSize(11);
        heroStateChip.setTypeface(Typeface.DEFAULT_BOLD);
        heroStateChip.setPadding(
                UiTheme.dp(this, 10), UiTheme.dp(this, 4),
                UiTheme.dp(this, 10), UiTheme.dp(this, 4));
        heroHeader.addView(heroStateChip);
        heroCard.addView(heroHeader);

        TextView pathChip = new TextView(this);
        pathChip.setText("PREFIX " + PREFIX + "  |  PAYLOAD " + PAYLOAD);
        pathChip.setTextSize(10);
        pathChip.setTypeface(Typeface.MONOSPACE);
        pathChip.setTextColor(UiTheme.TEXT_SECONDARY);
        pathChip.setSingleLine(true);
        pathChip.setEllipsize(TextUtils.TruncateAt.MIDDLE);
        pathChip.setPadding(
                UiTheme.dp(this, 8), UiTheme.dp(this, 5),
                UiTheme.dp(this, 8), UiTheme.dp(this, 5));
        pathChip.setBackground(UiTheme.cardBg(
                UiTheme.BG_CHIP, UiTheme.BORDER_SUBTLE, UiTheme.dp(this, 8), stroke));
        LinearLayout.LayoutParams chipLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        chipLp.topMargin = UiTheme.dp(this, 10);
        heroCard.addView(pathChip, chipLp);

        LinearLayout ctaRow = new LinearLayout(this);
        ctaRow.setOrientation(LinearLayout.HORIZONTAL);

        btnHeroPrimary = new TextView(this);
        btnHeroPrimary.setText("▶  启动面板");
        btnHeroPrimary.setTextSize(13);
        btnHeroPrimary.setTypeface(Typeface.DEFAULT_BOLD);
        btnHeroPrimary.setTextColor(UiTheme.TEXT_PRIMARY);
        btnHeroPrimary.setGravity(Gravity.CENTER);
        btnHeroPrimary.setBackground(UiTheme.rippleRect(
                UiTheme.ACCENT_PRIMARY, 0, UiTheme.dp(this, 12), 0, UiTheme.RIPPLE_LIGHT));
        btnHeroPrimary.setTag(Integer.valueOf(ACT_HERO_PRIMARY));
        btnHeroPrimary.setOnClickListener(clicks);
        LinearLayout.LayoutParams priLp = new LinearLayout.LayoutParams(
                0, UiTheme.dp(this, 44), 1.45f);
        priLp.rightMargin = UiTheme.dp(this, 8);
        ctaRow.addView(btnHeroPrimary, priLp);

        btnStop = new TextView(this);
        btnStop.setText("■  停止服务");
        btnStop.setTextSize(13);
        btnStop.setTypeface(Typeface.DEFAULT_BOLD);
        btnStop.setTextColor(UiTheme.TEXT_DANGER);
        btnStop.setGravity(Gravity.CENTER);
        btnStop.setBackground(UiTheme.rippleRect(
                UiTheme.BG_CARD_ALT, UiTheme.BORDER_DANGER,
                UiTheme.dp(this, 12), stroke, UiTheme.RIPPLE_LIGHT));
        btnStop.setTag(Integer.valueOf(ACT_STOP));
        btnStop.setOnClickListener(clicks);
        ctaRow.addView(btnStop, new LinearLayout.LayoutParams(
                0, UiTheme.dp(this, 44), 1f));

        LinearLayout.LayoutParams ctaLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        ctaLp.topMargin = UiTheme.dp(this, 12);
        heroCard.addView(ctaRow, ctaLp);

        page.addView(heroCard, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        // ---- 2. 2x2 快捷功能卡片网格
        LinearLayout gridRow1 = new LinearLayout(this);
        gridRow1.setOrientation(LinearLayout.HORIZONTAL);
        btnInstall = makeActionTile("安装 / 更新引擎", "从 payload 原子部署", ACT_INSTALL);
        btnCheck = makeActionTile("环境检查", "Root · ABI · Payload", ACT_CHECK);
        LinearLayout.LayoutParams tileLeftLp = new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        tileLeftLp.rightMargin = UiTheme.dp(this, 8);
        gridRow1.addView(btnInstall, tileLeftLp);
        gridRow1.addView(btnCheck, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        LinearLayout.LayoutParams row1Lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        row1Lp.topMargin = gap;
        page.addView(gridRow1, row1Lp);

        LinearLayout gridRow2 = new LinearLayout(this);
        gridRow2.setOrientation(LinearLayout.HORIZONTAL);
        btnDoctor = makeActionTile("引擎自检", "version & doctor", ACT_DOCTOR);
        btnReload = makeActionTile("刷新面板", "重载 127.0.0.1:9119", ACT_RELOAD);
        LinearLayout.LayoutParams tileLeft2Lp = new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        tileLeft2Lp.rightMargin = UiTheme.dp(this, 8);
        gridRow2.addView(btnDoctor, tileLeft2Lp);
        gridRow2.addView(btnReload, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        LinearLayout.LayoutParams row2Lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        row2Lp.topMargin = UiTheme.dp(this, 8);
        page.addView(gridRow2, row2Lp);

        // ---- 3. 实时终端日志卡片
        LinearLayout consoleCard = new LinearLayout(this);
        consoleCard.setOrientation(LinearLayout.VERTICAL);
        consoleCard.setBackground(UiTheme.cardBg(
                UiTheme.BG_CONSOLE, UiTheme.BORDER_SUBTLE, UiTheme.dp(this, 16), stroke));

        LinearLayout consoleHeader = new LinearLayout(this);
        consoleHeader.setOrientation(LinearLayout.HORIZONTAL);
        consoleHeader.setGravity(Gravity.CENTER_VERTICAL);
        consoleHeader.setBackgroundColor(UiTheme.BG_BAR);
        consoleHeader.setPadding(
                UiTheme.dp(this, 12), UiTheme.dp(this, 7),
                UiTheme.dp(this, 10), UiTheme.dp(this, 7));

        TextView consoleTag = new TextView(this);
        consoleTag.setText("终端日志");
        consoleTag.setTextSize(12);
        consoleTag.setTypeface(Typeface.DEFAULT_BOLD);
        consoleTag.setTextColor(UiTheme.TEXT_SECONDARY);
        LinearLayout.LayoutParams cTagLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        cTagLp.rightMargin = UiTheme.dp(this, 8);
        consoleHeader.addView(consoleTag, cTagLp);

        statusLine = new TextView(this);
        statusLine.setText("准备就绪");
        statusLine.setTextSize(11);
        statusLine.setTextColor(UiTheme.ACCENT_CYAN);
        statusLine.setSingleLine(true);
        statusLine.setEllipsize(TextUtils.TruncateAt.END);
        consoleHeader.addView(statusLine, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        TextView copyBtn = makeMiniPill("复制", ACT_COPY_LOG);
        LinearLayout.LayoutParams cpLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        cpLp.rightMargin = UiTheme.dp(this, 6);
        consoleHeader.addView(copyBtn, cpLp);

        TextView clearBtn = makeMiniPill("清空", ACT_CLEAR_LOG);
        consoleHeader.addView(clearBtn);

        consoleCard.addView(consoleHeader, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        View consoleDivider = new View(this);
        consoleDivider.setBackgroundColor(UiTheme.BORDER_SUBTLE);
        consoleCard.addView(consoleDivider, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, stroke));

        logScroll = new ScrollView(this);
        logScroll.setFillViewport(true);
        logView = new TextView(this);
        int logPad = UiTheme.dp(this, 12);
        logView.setPadding(logPad, logPad, logPad, logPad);
        logView.setTextSize(11);
        logView.setTypeface(Typeface.MONOSPACE);
        logView.setLineSpacing(0f, 1.25f);
        logView.setTextColor(UiTheme.TEXT_CONSOLE);
        logView.setTextIsSelectable(true);
        logView.setText("准备就绪。\n首次使用：将 payload.tar.gz 放入 /sdcard/Angarium/ → 点击「安装 / 更新引擎」→「启动面板」。\n");
        logScroll.addView(logView, new ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        consoleCard.addView(logScroll, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        LinearLayout.LayoutParams conLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f);
        conLp.topMargin = gap;
        page.addView(consoleCard, conLp);

        return page;
    }

    private LinearLayout makeActionTile(String titleText, String subText, int action) {
        int padH = UiTheme.dp(this, 12);
        int padV = UiTheme.dp(this, 10);
        int stroke = Math.max(1, UiTheme.dp(this, 1));

        LinearLayout tile = new LinearLayout(this);
        tile.setOrientation(LinearLayout.VERTICAL);
        tile.setPadding(padH, padV, padH, padV);
        tile.setBackground(UiTheme.rippleRect(
                UiTheme.BG_CARD, UiTheme.BORDER_SUBTLE,
                UiTheme.dp(this, 13), stroke, UiTheme.RIPPLE_ACCENT));
        tile.setTag(Integer.valueOf(action));
        tile.setOnClickListener(clicks);

        TextView t = new TextView(this);
        t.setText(titleText);
        t.setTextSize(13);
        t.setTypeface(Typeface.DEFAULT_BOLD);
        t.setTextColor(UiTheme.TEXT_PRIMARY);
        t.setSingleLine(true);
        t.setEllipsize(TextUtils.TruncateAt.END);
        tile.addView(t);

        TextView s = new TextView(this);
        s.setText(subText);
        s.setTextSize(10.5f);
        s.setTextColor(UiTheme.TEXT_SECONDARY);
        s.setSingleLine(true);
        s.setEllipsize(TextUtils.TruncateAt.END);
        LinearLayout.LayoutParams sLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        sLp.topMargin = UiTheme.dp(this, 2);
        tile.addView(s, sLp);

        return tile;
    }

    private TextView makeMiniPill(String label, int action) {
        int stroke = Math.max(1, UiTheme.dp(this, 1));
        TextView btn = new TextView(this);
        btn.setText(label);
        btn.setTextSize(11);
        btn.setTextColor(UiTheme.TEXT_SECONDARY);
        btn.setPadding(
                UiTheme.dp(this, 9), UiTheme.dp(this, 4),
                UiTheme.dp(this, 9), UiTheme.dp(this, 4));
        btn.setBackground(UiTheme.ripplePill(
                UiTheme.BG_CARD_ALT, UiTheme.BORDER_SUBTLE, stroke, UiTheme.RIPPLE_LIGHT));
        btn.setTag(Integer.valueOf(action));
        btn.setOnClickListener(clicks);
        return btn;
    }

    private FrameLayout buildWebPage() {
        int stroke = Math.max(1, UiTheme.dp(this, 1));

        FrameLayout frame = new FrameLayout(this);
        frame.setBackgroundColor(UiTheme.BG_ROOT);

        web = new WebView(this);
        web.setBackgroundColor(UiTheme.BG_ROOT);
        WebSettings ws = web.getSettings();
        ws.setJavaScriptEnabled(true);
        ws.setDomStorageEnabled(true);
        ws.setDatabaseEnabled(true);
        ws.setLoadWithOverviewMode(true);
        ws.setUseWideViewPort(true);
        ws.setSupportZoom(true);
        ws.setBuiltInZoomControls(true);
        ws.setDisplayZoomControls(false);
        ws.setAllowFileAccess(false);
        ws.setMixedContentMode(WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE);
        web.setWebViewClient(new AngariumWebViewClient(this));
        web.setWebChromeClient(new AngariumWebChromeClient(this));
        frame.addView(web, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        webProgress = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
        webProgress.setMax(100);
        webProgress.setProgressTintList(ColorStateList.valueOf(UiTheme.ACCENT_CYAN));
        webProgress.setVisibility(View.GONE);
        FrameLayout.LayoutParams progLp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, UiTheme.dp(this, 3));
        progLp.gravity = Gravity.TOP;
        frame.addView(webProgress, progLp);

        // 面板未就绪 / 断连时的友好引导覆盖层
        webEmptyOverlay = new LinearLayout(this);
        webEmptyOverlay.setOrientation(LinearLayout.VERTICAL);
        webEmptyOverlay.setGravity(Gravity.CENTER);
        webEmptyOverlay.setBackgroundColor(UiTheme.BG_ROOT);
        int ovPad = UiTheme.dp(this, 24);
        webEmptyOverlay.setPadding(ovPad, ovPad, ovPad, ovPad);

        LinearLayout emptyCard = new LinearLayout(this);
        emptyCard.setOrientation(LinearLayout.VERTICAL);
        int ecPad = UiTheme.dp(this, 20);
        emptyCard.setPadding(ecPad, ecPad, ecPad, ecPad);
        emptyCard.setBackground(UiTheme.cardBg(
                UiTheme.BG_CARD, UiTheme.BORDER_SUBTLE, UiTheme.dp(this, 18), stroke));

        webEmptyTitle = new TextView(this);
        webEmptyTitle.setText("Hermes Web 面板未运行");
        webEmptyTitle.setTextSize(17);
        webEmptyTitle.setTypeface(Typeface.DEFAULT_BOLD);
        webEmptyTitle.setTextColor(UiTheme.TEXT_PRIMARY);
        emptyCard.addView(webEmptyTitle);

        TextView emptyDesc = new TextView(this);
        emptyDesc.setText("本机控制台服务监听 " + URL + "。\n点击下方按钮将通过 Root 拉起 Hermes Dashboard 并自动加载界面。");
        emptyDesc.setTextSize(13);
        emptyDesc.setLineSpacing(0f, 1.35f);
        emptyDesc.setTextColor(UiTheme.TEXT_SECONDARY);
        LinearLayout.LayoutParams edLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        edLp.topMargin = UiTheme.dp(this, 8);
        emptyCard.addView(emptyDesc, edLp);

        webEmptyHint = new TextView(this);
        webEmptyHint.setText("");
        webEmptyHint.setTextSize(11.5f);
        webEmptyHint.setTextColor(UiTheme.ACCENT_CYAN);
        webEmptyHint.setVisibility(View.GONE);
        LinearLayout.LayoutParams ehLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        ehLp.topMargin = UiTheme.dp(this, 8);
        emptyCard.addView(webEmptyHint, ehLp);

        webEmptyStartBtn = new TextView(this);
        webEmptyStartBtn.setText("▶  一键启动并进入面板");
        webEmptyStartBtn.setTextSize(14);
        webEmptyStartBtn.setTypeface(Typeface.DEFAULT_BOLD);
        webEmptyStartBtn.setTextColor(UiTheme.TEXT_PRIMARY);
        webEmptyStartBtn.setGravity(Gravity.CENTER);
        webEmptyStartBtn.setBackground(UiTheme.rippleRect(
                UiTheme.ACCENT_PRIMARY, 0, UiTheme.dp(this, 12), 0, UiTheme.RIPPLE_LIGHT));
        webEmptyStartBtn.setTag(Integer.valueOf(ACT_START));
        webEmptyStartBtn.setOnClickListener(clicks);
        LinearLayout.LayoutParams esLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, UiTheme.dp(this, 46));
        esLp.topMargin = UiTheme.dp(this, 16);
        emptyCard.addView(webEmptyStartBtn, esLp);

        LinearLayout emptySubRow = new LinearLayout(this);
        emptySubRow.setOrientation(LinearLayout.HORIZONTAL);

        TextView retryBtn = new TextView(this);
        retryBtn.setText("重试连接");
        retryBtn.setTextSize(12.5f);
        retryBtn.setTypeface(Typeface.DEFAULT_BOLD);
        retryBtn.setTextColor(UiTheme.TEXT_PRIMARY);
        retryBtn.setGravity(Gravity.CENTER);
        retryBtn.setBackground(UiTheme.rippleRect(
                UiTheme.BG_CARD_ALT, UiTheme.BORDER_SUBTLE,
                UiTheme.dp(this, 10), stroke, UiTheme.RIPPLE_LIGHT));
        retryBtn.setTag(Integer.valueOf(ACT_RELOAD));
        retryBtn.setOnClickListener(clicks);
        LinearLayout.LayoutParams rtLp = new LinearLayout.LayoutParams(
                0, UiTheme.dp(this, 40), 1f);
        rtLp.rightMargin = UiTheme.dp(this, 8);
        emptySubRow.addView(retryBtn, rtLp);

        TextView backConsoleBtn = new TextView(this);
        backConsoleBtn.setText("返回控制台");
        backConsoleBtn.setTextSize(12.5f);
        backConsoleBtn.setTypeface(Typeface.DEFAULT_BOLD);
        backConsoleBtn.setTextColor(UiTheme.TEXT_SECONDARY);
        backConsoleBtn.setGravity(Gravity.CENTER);
        backConsoleBtn.setBackground(UiTheme.rippleRect(
                UiTheme.BG_CARD_ALT, UiTheme.BORDER_SUBTLE,
                UiTheme.dp(this, 10), stroke, UiTheme.RIPPLE_LIGHT));
        backConsoleBtn.setTag(Integer.valueOf(ACT_TAB_CONSOLE));
        backConsoleBtn.setOnClickListener(clicks);
        emptySubRow.addView(backConsoleBtn, new LinearLayout.LayoutParams(
                0, UiTheme.dp(this, 40), 1f));

        LinearLayout.LayoutParams esrLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        esrLp.topMargin = UiTheme.dp(this, 10);
        emptyCard.addView(emptySubRow, esrLp);

        webEmptyOverlay.addView(emptyCard, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        frame.addView(webEmptyOverlay, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        // 沉浸全屏时的悬浮退出胶囊
        exitFullscreenPill = new TextView(this);
        exitFullscreenPill.setText("退出全屏");
        exitFullscreenPill.setTextSize(11);
        exitFullscreenPill.setTypeface(Typeface.DEFAULT_BOLD);
        exitFullscreenPill.setTextColor(UiTheme.TEXT_PRIMARY);
        exitFullscreenPill.setPadding(
                UiTheme.dp(this, 12), UiTheme.dp(this, 6),
                UiTheme.dp(this, 12), UiTheme.dp(this, 6));
        exitFullscreenPill.setBackground(UiTheme.ripplePill(
                0xD9151D2C, UiTheme.BORDER_OVERLAY, stroke, UiTheme.RIPPLE_LIGHT));
        exitFullscreenPill.setTag(Integer.valueOf(ACT_TOGGLE_FULLSCREEN));
        exitFullscreenPill.setOnClickListener(clicks);
        exitFullscreenPill.setVisibility(View.GONE);
        FrameLayout.LayoutParams pillLp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        pillLp.gravity = Gravity.TOP | Gravity.END;
        pillLp.topMargin = UiTheme.dp(this, 12);
        pillLp.rightMargin = UiTheme.dp(this, 12);
        frame.addView(exitFullscreenPill, pillLp);

        return frame;
    }

    // ---------------------------------------------------------------- 动作路由与状态同步

    /** 由 ClickListener 在主线程调用：路由 UI 动作或起后台线程。 */
    public void dispatchAction(int action) {
        if (action == ACT_TAB_CONSOLE) {
            if (fullscreen) {
                setFullscreen(false);
            }
            switchTab(TAB_CONSOLE);
            return;
        }
        if (action == ACT_TAB_WEB) {
            switchTab(TAB_WEB);
            if (!webHasLoadedOnce && portUp()) {
                web.loadUrl(URL);
            } else {
                refreshWebOverlay();
            }
            return;
        }
        if (action == ACT_TOGGLE_FULLSCREEN) {
            setFullscreen(!fullscreen);
            return;
        }
        if (action == ACT_COPY_LOG) {
            copyLogsToClipboard();
            return;
        }
        if (action == ACT_CLEAR_LOG) {
            clearLogs();
            return;
        }
        if (action == ACT_HERO_PRIMARY) {
            if (portRunning || portUp()) {
                applyPortState(true);
                switchTab(TAB_WEB);
                if (!webHasLoadedOnce) {
                    web.loadUrl(URL);
                }
                return;
            }
            action = ACT_START;
        }
        if (action == ACT_RELOAD) {
            if (portUp()) {
                applyPortState(true);
                switchTab(TAB_WEB);
                web.loadUrl(URL);
            } else {
                applyPortState(false);
                Toast.makeText(this, "面板服务未运行，请先点「启动面板」", Toast.LENGTH_SHORT).show();
            }
            return;
        }
        if (busy) {
            Toast.makeText(this, "上一个操作还在运行，请稍候", Toast.LENGTH_SHORT).show();
            return;
        }
        Worker w = new Worker(this, action);
        new Thread(w).start();
    }

    public void switchTab(int tab) {
        currentTab = (tab == TAB_WEB) ? TAB_WEB : TAB_CONSOLE;
        boolean isWeb = (currentTab == TAB_WEB);

        consolePage.setVisibility(isWeb ? View.GONE : View.VISIBLE);
        webPage.setVisibility(isWeb ? View.VISIBLE : View.GONE);

        if (isWeb) {
            tabWebBtn.setBackground(UiTheme.pillBg(UiTheme.ACCENT_PRIMARY, 0, 0));
            tabWebBtn.setTextColor(UiTheme.TEXT_PRIMARY);
            tabConsoleBtn.setBackground(null);
            tabConsoleBtn.setTextColor(UiTheme.TEXT_SECONDARY);
            refreshWebOverlay();
        } else {
            tabConsoleBtn.setBackground(UiTheme.pillBg(UiTheme.BG_CARD_ALT, 0, 0));
            tabConsoleBtn.setTextColor(UiTheme.TEXT_PRIMARY);
            tabWebBtn.setBackground(null);
            tabWebBtn.setTextColor(UiTheme.TEXT_SECONDARY);
        }
    }

    private void setFullscreen(boolean enable) {
        fullscreen = enable;
        if (enable) {
            switchTab(TAB_WEB);
            if (!webHasLoadedOnce && portUp()) {
                web.loadUrl(URL);
            }
            topBar.setVisibility(View.GONE);
            exitFullscreenPill.setVisibility(View.VISIBLE);
        } else {
            topBar.setVisibility(View.VISIBLE);
            exitFullscreenPill.setVisibility(View.GONE);
        }
    }

    private void refreshWebOverlay() {
        if (webEmptyOverlay == null) {
            return;
        }
        if (portRunning && webHasLoadedOnce) {
            webEmptyOverlay.setVisibility(View.GONE);
        } else if (portRunning) {
            webEmptyOverlay.setVisibility(View.GONE);
        } else {
            webEmptyOverlay.setVisibility(View.VISIBLE);
        }
    }

    private void copyLogsToClipboard() {
        if (logView == null) {
            return;
        }
        CharSequence cs = logView.getText();
        String text = cs == null ? "" : cs.toString().trim();
        if (text.length() == 0) {
            Toast.makeText(this, "日志为空", Toast.LENGTH_SHORT).show();
            return;
        }
        ClipboardManager cm = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
        if (cm != null) {
            cm.setPrimaryClip(ClipData.newPlainText("Angarium Log", text));
            Toast.makeText(this, "已复制终端日志", Toast.LENGTH_SHORT).show();
        }
    }

    public void clearLogs() {
        if (logView != null) {
            logView.setText("日志已清空。\n");
        }
        setStatus("准备就绪");
    }

    public void setBusy(boolean b) {
        this.busy = b;
    }

    public boolean isBusy() {
        return busy;
    }

    public void applyBusyState(boolean b) {
        if (busyBar != null) {
            busyBar.setVisibility(b ? View.VISIBLE : View.GONE);
        }
        float alpha = b ? 0.55f : 1.0f;
        if (btnHeroPrimary != null) {
            btnHeroPrimary.setAlpha(alpha);
        }
        if (btnStop != null) {
            btnStop.setAlpha(alpha);
        }
        if (btnInstall != null) {
            btnInstall.setAlpha(alpha);
        }
        if (btnCheck != null) {
            btnCheck.setAlpha(alpha);
        }
        if (btnDoctor != null) {
            btnDoctor.setAlpha(alpha);
        }
        if (webEmptyStartBtn != null) {
            webEmptyStartBtn.setAlpha(alpha);
        }
        updateHeaderStatusIndicator();
    }

    public void applyPortState(boolean up) {
        this.portRunning = up;
        int stroke = Math.max(1, UiTheme.dp(this, 1));
        if (up) {
            if (heroStateChip != null) {
                heroStateChip.setText("运行中 · :" + PORT);
                heroStateChip.setTextColor(UiTheme.STATUS_OK);
                heroStateChip.setBackground(UiTheme.pillBg(
                        UiTheme.STATUS_OK_BG, UiTheme.STATUS_OK, stroke));
            }
            if (btnHeroPrimary != null) {
                btnHeroPrimary.setText("↗  打开 Web 面板");
            }
            if (webEmptyOverlay != null && webHasLoadedOnce) {
                webEmptyOverlay.setVisibility(View.GONE);
            }
        } else {
            if (heroStateChip != null) {
                heroStateChip.setText("未启动");
                heroStateChip.setTextColor(UiTheme.TEXT_SECONDARY);
                heroStateChip.setBackground(UiTheme.pillBg(
                        UiTheme.STATUS_IDLE_BG, UiTheme.BORDER_SUBTLE, stroke));
            }
            if (btnHeroPrimary != null) {
                btnHeroPrimary.setText("▶  启动面板");
            }
            if (webEmptyOverlay != null) {
                webEmptyOverlay.setVisibility(View.VISIBLE);
            }
        }
        updateHeaderStatusIndicator();
    }

    private void updateHeaderStatusIndicator() {
        if (headerDot == null || headerStatusText == null) {
            return;
        }
        if (busy) {
            headerDot.setBackground(UiTheme.dotDrawable(UiTheme.STATUS_WARN));
            headerStatusText.setText("执行中...");
            headerStatusText.setTextColor(UiTheme.STATUS_WARN);
        } else if (portRunning) {
            headerDot.setBackground(UiTheme.dotDrawable(UiTheme.STATUS_OK));
            headerStatusText.setText("运行中 · :" + PORT);
            headerStatusText.setTextColor(UiTheme.STATUS_OK);
        } else {
            headerDot.setBackground(UiTheme.dotDrawable(UiTheme.STATUS_IDLE));
            headerStatusText.setText("未启动");
            headerStatusText.setTextColor(UiTheme.TEXT_SECONDARY);
        }
    }

    public void onWebProgress(int progress) {
        if (webProgress == null) {
            return;
        }
        if (progress >= 100 || progress <= 0) {
            webProgress.setVisibility(View.GONE);
        } else {
            webProgress.setVisibility(View.VISIBLE);
            webProgress.setProgress(progress);
        }
    }

    public void onWebLoadState(boolean failed, String errorText) {
        if (failed) {
            webHasLoadedOnce = false;
            if (webEmptyTitle != null) {
                webEmptyTitle.setText("面板连接失败");
            }
            if (webEmptyHint != null) {
                webEmptyHint.setText(errorText == null || errorText.length() == 0
                        ? "请确认 Hermes Dashboard 已启动"
                        : errorText);
                webEmptyHint.setVisibility(View.VISIBLE);
            }
            if (webEmptyOverlay != null) {
                webEmptyOverlay.setVisibility(View.VISIBLE);
            }
        } else {
            webHasLoadedOnce = true;
            if (webEmptyTitle != null) {
                webEmptyTitle.setText("Hermes Web 面板未运行");
            }
            if (webEmptyHint != null) {
                webEmptyHint.setVisibility(View.GONE);
            }
            if (webEmptyOverlay != null) {
                webEmptyOverlay.setVisibility(View.GONE);
            }
        }
    }

    /** 主线程：更新状态摘要条与引导提示。 */
    public void setStatus(String text) {
        String s = text == null ? "" : text;
        if (statusLine != null) {
            statusLine.setText(s);
        }
        if (webEmptyHint != null && busy) {
            webEmptyHint.setText(s);
            webEmptyHint.setVisibility(s.length() > 0 ? View.VISIBLE : View.GONE);
        }
    }

    /** 主线程：追加终端输出并延迟滚动到底部。 */
    public void appendStatus(String text) {
        if (logView == null || text == null) {
            return;
        }
        CharSequence cur = logView.getText();
        String s = (cur == null ? "" : cur.toString()) + text;
        if (s.length() > STATUS_MAX) {
            s = s.substring(s.length() - STATUS_MAX);
        }
        logView.setText(s);
        if (ui != null) {
            ui.removeMessages(UiHandler.MSG_SCROLL_BOTTOM);
            ui.sendEmptyMessageDelayed(UiHandler.MSG_SCROLL_BOTTOM, 30L);
        }
    }

    public void scrollLogToBottom() {
        if (logScroll != null) {
            logScroll.fullScroll(View.FOCUS_DOWN);
        }
    }

    /** 主线程：把 URL 载入 WebView。 */
    public void loadUrl(String url) {
        if (web != null && url != null) {
            if (webEmptyOverlay != null) {
                webEmptyOverlay.setVisibility(View.GONE);
            }
            web.loadUrl(url);
        }
    }

    // ---------------------------------------------------------------- 后台线程通知方法

    public void log(String text) {
        ui.sendMessage(ui.obtainMessage(UiHandler.MSG_APPEND, text));
    }

    public void notifyStatus(String text) {
        ui.sendMessage(ui.obtainMessage(UiHandler.MSG_STATUS, text));
    }

    public void notifyBusy(boolean b) {
        ui.sendMessage(ui.obtainMessage(UiHandler.MSG_BUSY, b ? 1 : 0, 0));
    }

    public void notifyPortState(boolean up) {
        ui.sendMessage(ui.obtainMessage(UiHandler.MSG_PORT_STATE, up ? 1 : 0, 0));
    }

    public void notifyWebProgress(int progress) {
        ui.sendMessage(ui.obtainMessage(UiHandler.MSG_WEB_PROGRESS, progress, 0));
    }

    public void notifyWebLoadState(boolean failed, String errorText) {
        ui.sendMessage(ui.obtainMessage(
                UiHandler.MSG_WEB_ERROR, failed ? 1 : 0, 0, errorText));
    }

    // ---------------------------------------------------------------- 面板服务

    /** 回环端口是否已监听（每次探测 ≤ 400ms；失败几乎立即返回）。 */
    static boolean portUp() {
        Socket s = null;
        try {
            s = new Socket();
            s.connect(new InetSocketAddress(HOST, PORT), 400);
            return true;
        } catch (Exception e) {
            return false;
        } finally {
            if (s != null) {
                try {
                    s.close();
                } catch (Exception ignored) {
                    // 关闭失败无碍
                }
            }
        }
    }

    /** 由 Worker 在后台线程调用：起 dashboard（已运行则复用），等端口就绪后载入 WebView。 */
    public void startDashboard() {
        if (portUp()) {
            log("\n面板已在运行: " + URL + "\n");
            notifyStatus("面板已就绪 → " + URL);
            notifyPortState(true);
            ui.sendMessage(ui.obtainMessage(UiHandler.MSG_LOAD, URL));
            ui.sendMessage(ui.obtainMessage(UiHandler.MSG_SHOW_TAB, TAB_WEB, 0));
            return;
        }
        notifyStatus("正在拉起面板服务...");
        int rc = runRoot("启动面板服务", scriptStart());
        if (rc != 0 && rc != 4 && !portUp()) {
            notifyStatus("启动失败（exit=" + rc + "），详见终端日志");
            return;
        }
        notifyStatus("等待面板端口就绪（首次启动可能需要几十秒）...");
        boolean up = false;
        long deadline = System.currentTimeMillis() + 120000L;
        while (System.currentTimeMillis() < deadline) {
            if (portUp()) {
                up = true;
                break;
            }
            try {
                Thread.sleep(1000L);
            } catch (InterruptedException e) {
                break;
            }
        }
        if (up) {
            log("\n面板已就绪: " + URL + "\n");
            notifyStatus("面板已就绪 → " + URL);
            notifyPortState(true);
            ui.sendMessage(ui.obtainMessage(UiHandler.MSG_LOAD, URL));
            ui.sendMessage(ui.obtainMessage(UiHandler.MSG_SHOW_TAB, TAB_WEB, 0));
        } else {
            log("\n面板 120s 内未就绪；请查看 " + RUN + "/dashboard.log\n");
            notifyStatus("面板启动超时（见 " + RUN + "/dashboard.log）");
        }
    }

    // ---------------------------------------------------------------- root 脚本

    /** 由 Worker 在后台线程调用：su -c 跑一段 sh 脚本，输出逐行贴进日志。 */
    public int runRoot(String title, String script) {
        log("\n$ " + title + "\n");
        int rc = -1;
        try {
            ProcessBuilder pb = new ProcessBuilder("su", "-c", script);
            pb.redirectErrorStream(true);
            Process p = pb.start();
            OutputStreamWriter w = new OutputStreamWriter(p.getOutputStream(), "UTF-8");
            w.write("exit\n");
            w.flush();
            w.close();
            BufferedReader r = new BufferedReader(
                    new InputStreamReader(p.getInputStream(), "UTF-8"));
            String line;
            while ((line = r.readLine()) != null) {
                log(line + "\n");
            }
            r.close();
            rc = p.waitFor();
        } catch (Exception e) {
            log("异常: " + e + "\n");
        } finally {
            log("exit=" + rc + "\n");
        }
        return rc;
    }

    /** 上游读 PREFIX / HERMES_HOME / HOME（不认识 ANGARIUM_HOME）；这里统一导出。 */
    static String envPrefix() {
        return ""
                + "P=" + PREFIX + "\n"
                + "export PREFIX=\"$P\"\n"
                + "export HOME=\"$P/home\"\n"
                + "export HERMES_HOME=\"$P/home/.hermes\"\n"
                + "export TMPDIR=\"$P/tmp\"\n"
                + "export HERMES_WEB_DIST=\"$P/lib/hermes-agent/app/hermes_cli/web_dist\"\n"
                + "mkdir -p \"$HOME\" \"$HERMES_HOME\" \"$TMPDIR\" \"" + RUN + "\"\n";
    }

    /** 兼容部分设备 su 挂载命名空间下 /sdcard 不可见的情况，回退到 /storage/emulated/0 或 /data/media/0。 */
    static String resolvePayloadExpr() {
        return ""
                + "PF=" + PAYLOAD + "\n"
                + "[ -f \"$PF\" ] || PF=/storage/emulated/0/Angarium/payload.tar.gz\n"
                + "[ -f \"$PF\" ] || PF=/data/media/0/Angarium/payload.tar.gz\n";
    }

    static String scriptCheck() {
        return ""
                + resolvePayloadExpr()
                + "echo id=$(id -u):$(id -un 2>/dev/null)\n"
                + "echo abi=$(getprop ro.product.cpu.abi)\n"
                + "echo sdk=$(getprop ro.build.version.sdk)\n"
                + "echo payload=\"$PF\"\n"
                + "ls -l \"$PF\" 2>&1 || true\n"
                + "echo --- prefix ---\n"
                + "ls -l " + PREFIX + "/bin 2>&1 || true\n"
                + "echo --- web_dist ---\n"
                + "ls -l " + WEB_DIST + "/index.html 2>&1 || true\n"
                + "echo --- tools ---\n"
                + "ls -l " + PREFIX + "/tools 2>&1 || true\n";
    }

    static String scriptInstall() {
        // 原子切换：解到 PREFIX.new，旧目录挪到 PREFIX.old 做备份，成功后删。
        return ""
                + "set -e\n"
                + envPrefix()
                + resolvePayloadExpr()
                + "S=$P.new\n"
                + "[ -f \"$PF\" ] || { echo '找不到 payload: " + PAYLOAD + "' >&2; exit 2; }\n"
                + "echo \"使用 payload: $PF\"\n"
                + "if [ -x \"$P/bin/hermes\" ]; then \"$P/bin/hermes\" dashboard --stop >/dev/null 2>&1 || true; fi\n"
                + "if [ -f \"" + RUN + "/dashboard.pid\" ]; then kill \"$(cat \"" + RUN + "/dashboard.pid\")\" 2>/dev/null || true; fi\n"
                + "rm -rf \"$S\"; mkdir -p \"$S\"\n"
                + "echo '解压 payload（大文件，请耐心）...'\n"
                // Android 自带 toybox tar 0.8.13 有路径解析 bug：payload 不带目录条目，
                // 遇到「目录名与同级普通文件同名」（node-gyp/gyp 的 gyp 文件 vs gyp/ 目录）
                // 时 xabspath 失败，报 "bad symlink" 跳过这些项并返回 1。解法：失败后按
                // tar 清单预建全部目录再解一遍，并用条目数核对完整性（缺项即拒装）。
                + "RC=0\n"
                + "tar -xzf \"$PF\" -C \"$S\" || RC=$?\n"
                + "if [ \"$RC\" != 0 ]; then\n"
                + "  echo \"tar 返回 $RC（toybox 路径 bug），预建目录后重试...\"\n"
                + "  rm -rf \"$S\"; mkdir -p \"$S\"\n"
                + "  L=" + PREFIX + ".list\n"
                + "  tar -tzf \"$PF\" > \"$L\" || true\n"
                + "  sed -e 's#/$##' -e 's#/[^/]*$##' \"$L\" | grep -v '^$' | sort -u | while IFS= read -r d; do mkdir -p \"$S/$d\"; done\n"
                + "  tar -xzf \"$PF\" -C \"$S\"\n"
                + "  N_TAR=$(grep -vc '/$' \"$L\")\n"
                + "  N_FS=$(find \"$S\" \\( -type f -o -type l \\) | wc -l | tr -d ' ')\n"
                + "  echo \"tar 条目 $N_TAR / 已解 $N_FS\"\n"
                + "  if [ \"$N_TAR\" != \"$N_FS\" ]; then echo \"解压不完整: $N_FS != $N_TAR\" >&2; exit 4; fi\n"
                + "  rm -f \"$L\"\n"
                + "fi\n"
                + "test -e \"$S/bin/hermes\" || { echo 'payload 缺少 bin/hermes' >&2; exit 3; }\n"
                + "test -f \"$S/payload-manifest.json\" || { echo 'payload 缺少舱单' >&2; exit 3; }\n"
                + "test -f \"$S/lib/hermes-agent/app/hermes_cli/web_dist/index.html\" || { echo 'payload 缺少 web_dist' >&2; exit 3; }\n"
                + "rm -rf \"$P.old\"\n"
                + "if [ -e \"$P\" ]; then mv \"$P\" \"$P.old\"; fi\n"
                + "mv \"$S\" \"$P\"\n"
                + "rm -rf \"$P.old\"\n"
                + "echo '安装完成'\n"
                + "du -sh \"$P\" 2>/dev/null || true\n"
                + "head -c 600 \"$P/payload-manifest.json\"\n";
    }

    static String scriptDoctor() {
        return ""
                + envPrefix()
                + "test -e \"$P/bin/hermes\" || { echo '引擎未安装，请先点「安装 / 更新引擎」' >&2; exit 2; }\n"
                + "echo '== hermes --version =='\n"
                + "\"$P/bin/hermes\" --version 2>&1 || echo \"rc=$?\"\n"
                + "echo '== hermes doctor =='\n"
                + "\"$P/bin/hermes\" doctor 2>&1 | head -n 30 || echo \"rc=$?\"\n"
                + "echo '== web_dist =='\n"
                + "ls -l " + WEB_DIST + "/index.html 2>&1 || echo '（无 web_dist）'\n";
    }

    static String scriptStart() {
        return ""
                + envPrefix()
                + "BIN=\"$P/bin/hermes\"\n"
                + "[ -e \"$BIN\" ] || { echo '引擎未安装，请先点「安装 / 更新引擎」' >&2; exit 2; }\n"
                + "[ -f " + WEB_DIST + "/index.html ] || { echo '缺少 web_dist，请更新 payload' >&2; exit 3; }\n"
                + "LOG=" + RUN + "/dashboard.log\n"
                + "PIDF=" + RUN + "/dashboard.pid\n"
                + "if [ -f \"$PIDF\" ] && kill -0 \"$(cat \"$PIDF\")\" 2>/dev/null; then echo 'already running pid='$(cat \"$PIDF\"); exit 0; fi\n"
                + "echo '--- start dashboard ---' >> \"$LOG\"\n"
                + "DASH_ARGS=\"dashboard --skip-build --no-open --host " + HOST + " --port " + PORT + "\"\n"
                + "if command -v setsid >/dev/null 2>&1; then\n"
                + "  setsid \"$BIN\" $DASH_ARGS >> \"$LOG\" 2>&1 &\n"
                + "elif command -v nohup >/dev/null 2>&1; then\n"
                + "  nohup \"$BIN\" $DASH_ARGS >> \"$LOG\" 2>&1 &\n"
                + "else\n"
                + "  \"$BIN\" $DASH_ARGS >> \"$LOG\" 2>&1 &\n"
                + "fi\n"
                + "PID=$!\n"
                + "echo \"$PID\" > \"$PIDF\"\n"
                + "echo \"started pid=$PID\"\n"
                + "sleep 2\n"
                + "if kill -0 \"$PID\" 2>/dev/null; then echo 'process alive'; else echo 'process exited early:'; tail -n 20 \"$LOG\"; exit 4; fi\n";
    }

    static String scriptStop() {
        return ""
                + envPrefix()
                + "if [ -f \"" + RUN + "/dashboard.pid\" ]; then kill \"$(cat \"" + RUN + "/dashboard.pid\")\" 2>/dev/null || true; rm -f \"" + RUN + "/dashboard.pid\"; fi\n"
                + "if [ -e \"$P/bin/hermes\" ]; then \"$P/bin/hermes\" dashboard --stop 2>&1 | tail -n 5 || true; fi\n"
                + "echo 'stopped'\n";
    }
}
