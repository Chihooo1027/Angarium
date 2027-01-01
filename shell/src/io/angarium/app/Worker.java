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
        activity.notifyBusy(true);
        try {
            if (action == MainActivity.ACT_CHECK) {
                activity.notifyStatus("正在检查环境...");
                int rc = activity.runRoot("环境检查", MainActivity.scriptCheck());
                activity.notifyStatus(rc == 0 ? "环境检查完成" : "环境检查异常（exit=" + rc + "）");
            } else if (action == MainActivity.ACT_INSTALL) {
                activity.notifyStatus("正在安装/更新引擎（请勿关闭）...");
                int rc = activity.runRoot("安装/更新引擎", MainActivity.scriptInstall());
                activity.notifyStatus(rc == 0 ? "引擎安装完成" : "引擎安装失败（exit=" + rc + "）");
            } else if (action == MainActivity.ACT_DOCTOR) {
                activity.notifyStatus("正在运行引擎自检...");
                int rc = activity.runRoot("引擎自检", MainActivity.scriptDoctor());
                activity.notifyStatus(rc == 0 ? "引擎自检完成" : "引擎自检异常（exit=" + rc + "）");
            } else if (action == MainActivity.ACT_START) {
                activity.startDashboard();
            } else if (action == MainActivity.ACT_STOP) {
                activity.notifyStatus("正在停止面板服务...");
                activity.runRoot("停止面板服务", MainActivity.scriptStop());
                activity.notifyStatus("面板服务已停止");
            }
        } finally {
            boolean up = MainActivity.portUp();
            activity.notifyPortState(up);
            activity.setBusy(false);
            activity.notifyBusy(false);
        }
    }
}
