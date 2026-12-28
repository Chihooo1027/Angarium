package io.angarium.app;

import android.app.Activity;
import android.graphics.Typeface;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.io.OutputStreamWriter;
import java.util.ArrayList;
import java.util.List;

/**
 * Angarium 壳（驿站）唯一界面。
 *
 * 设计边界（v0.1.0）：
 *   - APK 内**不打包**引擎，引擎是外部 payload（/sdcard/Angarium/payload.tar.gz）。
 *   - 全部特权操作走 `su -c`（root 通道）；无 root 时明确报错，不静默降级。
 *   - 不调用 `hermes update`（上游拒绝），更新 = 覆盖前缀目录。
 *   - 没有任何网络权限之外的后台行为；按钮驱动的显式命令。
 */
public class MainActivity extends Activity {

    static final String PREFIX = "/data/local/tmp/angarium";
    static final String PAYLOAD = "/sdcard/Angarium/payload.tar.gz";

    private TextView logView;
    private final Handler ui = new Handler(Looper.getMainLooper());
    private boolean busy = false;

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

        LinearLayout bar = new LinearLayout(this);
        bar.setOrientation(LinearLayout.HORIZONTAL);
        bar.addView(makeButton("环境检查", new Runnable() {
            @Override public void run() { doCheck(); }
        }));
        bar.addView(makeButton("安装/更新引擎", new Runnable() {
            @Override public void run() { doInstall(); }
        }));
        root.addView(bar);

        LinearLayout bar2 = new LinearLayout(this);
        bar2.setOrientation(LinearLayout.HORIZONTAL);
        bar2.addView(makeButton("引擎自检", new Runnable() {
            @Override public void run() { doDoctor(); }
        }));
        bar2.addView(makeButton("清空日志", new Runnable() {
            @Override public void run() { logView.setText(""); }
        }));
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

        setContentView(root);
    }

    private Button makeButton(String label, final Runnable action) {
        Button b = new Button(this);
        b.setText(label);
        b.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { action.run(); }
        });
        return b;
    }

    // ---------------------------------------------------------------- 后台执行

    /** 在后台线程跑一条 `su -c <script>`，输出实时追加到 logView。 */
    private void runRoot(final String title, final String script) {
        if (busy) {
            Toast.makeText(this, "上一个操作还在运行", Toast.LENGTH_SHORT).show();
            return;
        }
        busy = true;
        append("\n$ " + title + "\n");
        new Thread(new Runnable() {
            @Override public void run() {
                int rc = -1;
                try {
                    ProcessBuilder pb = new ProcessBuilder("su", "-c", script);
                    pb.redirectErrorStream(true);
                    final Process p = pb.start();
                    // 关闭 stdin，避免等待交互输入
                    try (OutputStream os = p.getOutputStream();
                         OutputStreamWriter w = new OutputStreamWriter(os)) {
                        w.write("exit\n");
                    }
                    BufferedReader r = new BufferedReader(
                            new InputStreamReader(p.getInputStream(), "UTF-8"));
                    String line;
                    while ((line = r.readLine()) != null) {
                        append(line + "\n");
                    }
                    rc = p.waitFor();
                } catch (Exception e) {
                    append("异常: " + e + "\n");
                } finally {
                    append("exit=" + rc + "\n");
                    busy = false;
                }
            }
        }).start();
    }

    private void append(final String text) {
        ui.post(new Runnable() {
            @Override public void run() { logView.append(text); }
        });
    }

    // ---------------------------------------------------------------- 动作

    private void doCheck() {
        runRoot("环境检查", ""
                + "echo id=$(id -u):$(id -un 2>/dev/null)\n"
                + "echo abi=$(getprop ro.product.cpu.abi)\n"
                + "echo sdk=$(getprop ro.build.version.sdk)\n"
                + "echo payload=" + PAYLOAD + "\n"
                + "ls -l " + PAYLOAD + " 2>&1 || true\n"
                + "echo --- prefix ---\n"
                + "ls -l " + PREFIX + "/bin 2>&1 || true\n");
    }

    private void doInstall() {
        // 原子切换：先解到 PREFIX.new，再 rename 换入；旧目录备份后删除。
        runRoot("安装/更新引擎", ""
                + "set -e\n"
                + "P=" + PREFIX + "\n"
                + "S=$P.new\n"
                + "[ -f " + PAYLOAD + " ] || { echo '找不到 payload: " + PAYLOAD + "' >&2; exit 2; }\n"
                + "rm -rf \"$S\"; mkdir -p \"$S\"\n"
                + "echo '解压 payload（大文件，请耐心）...'\n"
                + "tar -xzf " + PAYLOAD + " -C \"$S\"\n"
                + "test -x \"$S/bin/hermes\" || { echo 'payload 缺少 bin/hermes' >&2; exit 3; }\n"
                + "test -f \"$S/payload-manifest.json\" || { echo 'payload 缺少舱单' >&2; exit 3; }\n"
                + "rm -rf \"$P.old\"\n"
                + "[ -e \"$P\" ] && mv \"$P\" \"$P.old\"\n"
                + "mv \"$S\" \"$P\"\n"
                + "rm -rf \"$P.old\"\n"
                + "echo '安装完成'\n"
                + "du -sh \"$P\" 2>/dev/null || true\n"
                + "cat \"$P/payload-manifest.json\" | head -c 600\n");
    }

    private void doDoctor() {
        // 引擎自检：--version 与 doctor。dashboard 需要 web_dist（v0.1 payload 未含）。
        runRoot("引擎自检", ""
                + "P=" + PREFIX + "\n"
                + "test -x \"$P/bin/hermes\" || { echo '引擎未安装，请先点「安装/更新引擎」' >&2; exit 2; }\n"
                + "export ANGARIUM_HOME=\"$P\"\n"
                + "echo '== hermes --version =='\n"
                + "\"$P/bin/hermes\" --version 2>&1 || echo \"rc=$?\"\n"
                + "echo '== hermes doctor =='\n"
                + "\"$P/bin/hermes\" doctor 2>&1 | head -n 40 || echo \"rc=$?\"\n"
                + "echo '== web_dist =='\n"
                + "ls -l \"$P/lib/hermes-agent/app/hermes_cli/web_dist/index.html\" 2>&1 || echo '（无 web_dist：dashboard 待 M4）'\n");
    }
}
