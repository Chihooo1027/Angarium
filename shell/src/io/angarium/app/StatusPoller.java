package io.angarium.app;

/** 轻量级端口状态探测（不调用 su，不弹窗），用于 onResume 同步面板运行状态。 */
public final class StatusPoller implements Runnable {

    private final MainActivity activity;

    public StatusPoller(MainActivity activity) {
        this.activity = activity;
    }

    @Override
    public void run() {
        boolean up = MainActivity.portUp();
        activity.notifyPortState(up);
    }
}
