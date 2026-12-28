package io.angarium.app;

import android.app.Activity;
import android.graphics.Typeface;
import android.os.Bundle;
import android.os.Looper;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;

/**
 * Angarium 壳（驿站）唯一界面。
 *
 * 设计边界（v0.1.0）：
 *   - APK 内不打包引擎；引擎是外部 payload（/sdcard/Angarium/payload.tar.gz）。
 *   - 全部特权操作走 `su -c`（root 通道）；无 root 时明确报错，不静默降级。
 *   - 不调用 `hermes update`（上游拒绝），更新 = 原子替换前缀目录。
 *
 * 字节码注意：全项目**零匿名内部类 / 零 lambda / 零非静态内部类**。
 * CI 实测：build-tools 34 的 d8（R8 8.2）对 `MainActivity$1.class` 报内部
 * NPE（`String.length()` on null）。具名顶层类 ClickListener / UiHandler /
 * Worker 是保守形态，d8 稳定接受。
 */
public class MainActivity extends Activity {

    static final String PREFIX = "/data/local/tmp/angarium";
    static final String PAYLOAD = "/sdcard/Angarium/payload.tar.gz";

    static final int ACT_NONE = 0;
    static final int ACT_CHECK = 1;
    static final int ACT_INSTALL = 2;
    static final int ACT_DOCTOR = 3;

    private TextView logView;
    private UiHandler ui;
    private volatile boolean busy = false;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        int pad = (int) (12 * getResources().getDisplayMetrics().density);
        root.setPadding(pad, pad, pad, pad);

        TextView title = new TextView(this);
        title.setText("Angarium");
        title.setTextSize(22);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        root.addView(title);

        TextView sub = new TextView(this);
        sub.setText("Hermes on Android, rooted, always current.\nprefix: " + PREFIX);
        sub.setTextSize(12);
        root.addView(sub);

        ClickListener clicks = new ClickListener(this);

        LinearLayout bar1 = new LinearLayout(this);
        bar1.setOrientation(LinearLayout.HORIZONTAL);
        bar1.addView(makeButton("环境检查", ACT_CHECK, clicks));
        bar1.addView(makeButton("安装/更新引擎", ACT_INSTALL, clicks));
        root.addView(bar1);

        LinearLayout bar2 = new LinearLayout(this);
        bar2.setOrientation(LinearLayout.HORIZONTAL);
        bar2.addView(makeButton("引擎自检", ACT_DOCTOR, clicks));
        bar2.addView(makeButton("清空日志", ACT_NONE, clicks));
        root.addView(bar2);

        ScrollView scroll = new ScrollView(this);
        logView = new TextView(this);
        logView.setTextSize(11);
        logView.setTypeface(Typeface.MONOSPACE);
        logView.setText("");
        scroll.addView(logView, new ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f);
        root.addView(scroll, lp);

        ui = new UiHandler(Looper.getMainLooper(), logView);
        setContentView(root);
    }

    private Button makeButton(String label, int action, ClickListener clicks) {
        Button b = new Button(this);
        b.setText(label);
        b.setOnClickListener(clicks);
        b.setTag(Integer.valueOf(action));
        return b;
    }

    /** 由 ClickListener 在主线程调用：路由动作、起后台线程。 */
    public void dispatchAction(int action) {
        if (action == ACT_NONE) {
            ui.sendMessage(UiHandler.obtainMessage(UiHandler.MSG_CLEAR));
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

    /** 把日志切回主线程（UiHandler 会 append）。 */
    public void log(String text) {
        ui.sendMessage(UiHandler.obtainMessage(UiHandler.MSG_APPEND, text));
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

    static String scriptCheck() {
        return ""
                + "echo id=$(id -u):$(id -un 2>/dev/null)\n"
                + "echo abi=$(getprop ro.product.cpu.abi)\n"
                + "echo sdk=$(getprop ro.build.version.sdk)\n"
                + "echo payload=" + PAYLOAD + "\n"
                + "ls -l " + PAYLOAD + " 2>&1 || true\n"
                + "echo --- prefix ---\n"
                + "ls -l " + PREFIX + "/bin 2>&1 || true\n";
    }

    static String scriptInstall() {
        // 原子切换：解到 PREFIX.new，旧目录挪到 PREFIX.old 做备份，成功后删。
        return ""
                + "set -e\n"
                + "P=" + PREFIX + "\n"
                + "S=$P.new\n"
                + "[ -f " + PAYLOAD + " ] || { echo '找不到 payload: " + PAYLOAD + "' >&2; exit 2; }\n"
                + "rm -rf \"$S\"; mkdir -p \"$S\"\n"
                + "echo '解压 payload（大文件，请耐心）...'\n"
                + "tar -xzf " + PAYLOAD + " -C \"$S\"\n"
                + "test -e \"$S/bin/hermes\" || { echo 'payload 缺少 bin/hermes' >&2; exit 3; }\n"
                + "test -f \"$S/payload-manifest.json\" || { echo 'payload 缺少舱单' >&2; exit 3; }\n"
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
                + "P=" + PREFIX + "\n"
                + "test -e \"$P/bin/hermes\" || { echo '引擎未安装，请先点「安装/更新引擎」' >&2; exit 2; }\n"
                + "export ANGARIUM_HOME=\"$P\"\n"
                + "echo '== hermes --version =='\n"
                + "\"$P/bin/hermes\" --version 2>&1 || echo \"rc=$?\"\n"
                + "echo '== hermes doctor =='\n"
                + "\"$P/bin/hermes\" doctor 2>&1 | head -n 40 || echo \"rc=$?\"\n"
                + "echo '== web_dist =='\n"
                + "ls -l \"$P/lib/hermes-agent/app/hermes_cli/web_dist/index.html\" 2>&1 || echo '（无 web_dist：dashboard 待 M4）'\n";
    }
}
