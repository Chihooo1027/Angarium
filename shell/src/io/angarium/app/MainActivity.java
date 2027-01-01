package io.angarium.app;

import android.app.Activity;
import android.graphics.Typeface;
import android.os.Bundle;
import android.os.Looper;
import android.view.ViewGroup;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.net.InetSocketAddress;
import java.net.Socket;

/**
 * Angarium 壳（驿站）界面：一张 WebView（Hermes dashboard GUI）+ 启动/安装工具栏。
 *
 * 设计边界（v0.2.0）：
 *   - APK 内不打包引擎；引擎是外部 payload（/sdcard/Angarium/payload.tar.gz）。
 *   - GUI 来自 payload 内的 web_dist（hermes_cli/web_dist），由 `hermes dashboard
 *     --skip-build --host 127.0.0.1 --port 9119` 在回环地址上提供；WebView 直接加载。
 *   - 全部特权操作走 `su -c`（root 通道）；无 root 时明确报错，不静默降级。
 *   - 不调用 `hermes update`（上游拒绝），更新 = 原子替换前缀目录。
 *
 * 字节码注意：全项目**零匿名内部类 / 零 lambda / 零非静态内部类**（构建脚本会拒绝
 * `*$*.class`）。CI 实测：build-tools 34 的 d8（R8 8.2.2-dev）对 `MainActivity$1.class`
 * 报内部 NPE。具名顶层类 ClickListener / UiHandler / Worker 是保守形态。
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

    private static final int STATUS_MAX = 20000;

    private WebView web;
    private TextView status;
    private UiHandler ui;
    private volatile boolean busy = false;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        int pad = (int) (8 * getResources().getDisplayMetrics().density);

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(pad, pad, pad, pad);

        TextView title = new TextView(this);
        title.setText("Angarium · Hermes on Android");
        title.setTextSize(16);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        root.addView(title);

        ClickListener clicks = new ClickListener(this);

        LinearLayout bar1 = new LinearLayout(this);
        bar1.setOrientation(LinearLayout.HORIZONTAL);
        bar1.addView(makeButton("安装引擎", ACT_INSTALL, clicks));
        bar1.addView(makeButton("启动界面", ACT_START, clicks));
        bar1.addView(makeButton("停止服务", ACT_STOP, clicks));
        root.addView(bar1);

        LinearLayout bar2 = new LinearLayout(this);
        bar2.setOrientation(LinearLayout.HORIZONTAL);
        bar2.addView(makeButton("环境检查", ACT_CHECK, clicks));
        bar2.addView(makeButton("引擎自检", ACT_DOCTOR, clicks));
        bar2.addView(makeButton("刷新", ACT_RELOAD, clicks));
        root.addView(bar2);

        ScrollView logScroll = new ScrollView(this);
        status = new TextView(this);
        status.setTextSize(11);
        status.setTypeface(Typeface.MONOSPACE);
        status.setText("准备就绪。首次使用：把 payload.tar.gz 放到 /sdcard/Angarium/ → 安装引擎 → 启动界面。");
        logScroll.addView(status, new ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        root.addView(logScroll, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, (int) (96 * getResources().getDisplayMetrics().density)));

        web = new WebView(this);
        WebSettings ws = web.getSettings();
        ws.setJavaScriptEnabled(true);
        ws.setDomStorageEnabled(true);
        ws.setDatabaseEnabled(true);
        ws.setLoadWithOverviewMode(true);
        ws.setUseWideViewPort(true);
        ws.setAllowFileAccess(false);
        web.setWebViewClient(new WebViewClient());
        root.addView(web, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        ui = new UiHandler(Looper.getMainLooper(), this);
        setContentView(root);

        if (portUp()) {
            web.loadUrl(URL);
        }
    }

    private Button makeButton(String label, int action, ClickListener clicks) {
        Button b = new Button(this);
        b.setText(label);
        b.setTextSize(12);
        b.setPadding(0, 0, 0, 0);
        b.setOnClickListener(clicks);
        b.setTag(Integer.valueOf(action));
        return b;
    }

    /** 由 ClickListener 在主线程调用：路由动作、起后台线程。 */
    public void dispatchAction(int action) {
        if (action == ACT_RELOAD) {
            if (portUp()) {
                web.loadUrl(URL);
            } else {
                Toast.makeText(this, "面板服务未运行，点「启动界面」", Toast.LENGTH_SHORT).show();
            }
            return;
        }
        if (busy) {
            Toast.makeText(this, "上一个操作还在运行", Toast.LENGTH_SHORT).show();
            return;
        }
        Worker w = new Worker(this, action);
        new Thread(w).start();
    }

    public void setBusy(boolean b) {
        this.busy = b;
    }

    public boolean isBusy() {
        return busy;
    }

    /** 主线程：整体替换状态栏文字。 */
    public void setStatus(String text) {
        if (status != null) {
            status.setText(text == null ? "" : text);
        }
    }

    /** 主线程：追加状态文字（超长截尾，防止 TextView 越滚越慢）。 */
    public void appendStatus(String text) {
        if (status == null || text == null) {
            return;
        }
        CharSequence cur = status.getText();
        String s = (cur == null ? "" : cur.toString()) + text;
        if (s.length() > STATUS_MAX) {
            s = s.substring(s.length() - STATUS_MAX);
        }
        status.setText(s);
    }

    /** 主线程：把 URL 载入 WebView。 */
    public void loadUrl(String url) {
        if (web != null && url != null) {
            web.loadUrl(url);
        }
    }

    /** 任意线程：把日志切回主线程（UiHandler 会追加）。 */
    public void log(String text) {
        ui.sendMessage(ui.obtainMessage(UiHandler.MSG_APPEND, text));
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
        int rc = runRoot("启动面板服务", scriptStart());
        if (rc != 0 && rc != 4 && !portUp()) {
            ui.sendMessage(ui.obtainMessage(UiHandler.MSG_STATUS, "启动失败（exit=" + rc + "），详见日志"));
            return;
        }
        ui.sendMessage(ui.obtainMessage(UiHandler.MSG_STATUS, "等待面板就绪（首次启动可能需要几十秒）..."));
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
            ui.sendMessage(ui.obtainMessage(UiHandler.MSG_STATUS, "面板已就绪 → " + URL));
            ui.sendMessage(ui.obtainMessage(UiHandler.MSG_LOAD, URL));
        } else {
            log("\n面板 120s 内未就绪；看 " + RUN + "/dashboard.log\n");
            ui.sendMessage(ui.obtainMessage(UiHandler.MSG_STATUS, "面板启动超时（见 " + RUN + "/dashboard.log）"));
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

    static String scriptCheck() {
        return ""
                + "echo id=$(id -u):$(id -un 2>/dev/null)\n"
                + "echo abi=$(getprop ro.product.cpu.abi)\n"
                + "echo sdk=$(getprop ro.build.version.sdk)\n"
                + "echo payload=" + PAYLOAD + "\n"
                + "ls -l " + PAYLOAD + " 2>&1 || true\n"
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
                + "S=$P.new\n"
                + "[ -f " + PAYLOAD + " ] || { echo '找不到 payload: " + PAYLOAD + "' >&2; exit 2; }\n"
                + "if [ -x \"$P/bin/hermes\" ]; then \"$P/bin/hermes\" dashboard --stop >/dev/null 2>&1 || true; fi\n"
                + "if [ -f \"" + RUN + "/dashboard.pid\" ]; then kill \"$(cat \"" + RUN + "/dashboard.pid\")\" 2>/dev/null || true; fi\n"
                + "rm -rf \"$S\"; mkdir -p \"$S\"\n"
                + "echo '解压 payload（大文件，请耐心）...'\n"
                // Android 自带 toybox tar 0.8.13 有路径解析 bug：payload 不带目录条目，
                // 遇到「目录名与同级普通文件同名」（node-gyp/gyp 的 gyp 文件 vs gyp/ 目录）
                // 时 xabspath 失败，报 "bad symlink" 跳过这些项并返回 1。解法：失败后按
                // tar 清单预建全部目录再解一遍，并用条目数核对完整性（缺项即拒装）。
                + "RC=0\n"
                + "tar -xzf " + PAYLOAD + " -C \"$S\" || RC=$?\n"
                + "if [ \"$RC\" != 0 ]; then\n"
                + "  echo \"tar 返回 $RC（toybox 路径 bug），预建目录后重试...\"\n"
                + "  rm -rf \"$S\"; mkdir -p \"$S\"\n"
                + "  L=" + PREFIX + ".list\n"
                + "  tar -tzf " + PAYLOAD + " > \"$L\" || true\n"
                + "  sed -e 's#/$##' -e 's#/[^/]*$##' \"$L\" | grep -v '^$' | sort -u | while IFS= read -r d; do mkdir -p \"$S/$d\"; done\n"
                + "  tar -xzf " + PAYLOAD + " -C \"$S\"\n"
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
                + "test -e \"$P/bin/hermes\" || { echo '引擎未安装，请先点「安装引擎」' >&2; exit 2; }\n"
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
                + "[ -e \"$BIN\" ] || { echo '引擎未安装，请先点「安装引擎」' >&2; exit 2; }\n"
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
