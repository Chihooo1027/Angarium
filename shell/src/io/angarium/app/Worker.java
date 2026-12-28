package io.angarium.app;

/** 后台线程：跑 root 通道的 sh 脚本 / 起面板服务（具名顶层类，避开 d8 对匿名/内部类的 bug）。 */
public final class Worker implements Runnable {

    private final MainActivity activity;
    private final int action;

    public Worker(MainActivity activity, int action) {
        this.activity = activity;
        this.action = action;
    }

    @Override
    public void run() {
        activity.setBusy(true);
        try {
            if (action == MainActivity.ACT_CHECK) {
                activity.runRoot("环境检查", MainActivity.scriptCheck());
            } else if (action == MainActivity.ACT_INSTALL) {
                activity.runRoot("安装/更新引擎", MainActivity.scriptInstall());
            } else if (action == MainActivity.ACT_DOCTOR) {
                activity.runRoot("引擎自检", MainActivity.scriptDoctor());
            } else if (action == MainActivity.ACT_START) {
                activity.startDashboard();
            } else if (action == MainActivity.ACT_STOP) {
                activity.runRoot("停止面板服务", MainActivity.scriptStop());
            }
        } finally {
            activity.setBusy(false);
        }
    }
}
