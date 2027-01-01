package io.angarium.app;

/**
 * 主线程消息处理：日志追加、状态刷新、WebView 进度/错误与视图切换。
 * 具名顶层类 + Handler 消息，避免匿名内部类（d8 对 $1 风格类有 NPE bug）。
 */
public final class UiHandler extends android.os.Handler {

    public static final int MSG_APPEND = 1;
    public static final int MSG_CLEAR = 2;
    public static final int MSG_STATUS = 3;
    public static final int MSG_LOAD = 4;
    public static final int MSG_BUSY = 5;
    public static final int MSG_PORT_STATE = 6;
    public static final int MSG_WEB_PROGRESS = 7;
    public static final int MSG_WEB_ERROR = 8;
    public static final int MSG_SHOW_TAB = 9;
    public static final int MSG_SCROLL_BOTTOM = 10;

    private final MainActivity activity;

    public UiHandler(android.os.Looper looper, MainActivity activity) {
        super(looper);
        this.activity = activity;
    }

    @Override
    public void handleMessage(android.os.Message msg) {
        Object o = msg.obj;
        if (msg.what == MSG_CLEAR) {
            activity.clearLogs();
        } else if (msg.what == MSG_APPEND) {
            if (o != null) {
                activity.appendStatus(String.valueOf(o));
            }
        } else if (msg.what == MSG_STATUS) {
            activity.setStatus(o == null ? "" : String.valueOf(o));
        } else if (msg.what == MSG_LOAD) {
            if (o != null) {
                activity.loadUrl(String.valueOf(o));
            }
        } else if (msg.what == MSG_BUSY) {
            activity.applyBusyState(msg.arg1 != 0);
        } else if (msg.what == MSG_PORT_STATE) {
            activity.applyPortState(msg.arg1 != 0);
        } else if (msg.what == MSG_WEB_PROGRESS) {
            activity.onWebProgress(msg.arg1);
        } else if (msg.what == MSG_WEB_ERROR) {
            activity.onWebLoadState(msg.arg1 != 0, o == null ? "" : String.valueOf(o));
        } else if (msg.what == MSG_SHOW_TAB) {
            activity.switchTab(msg.arg1);
        } else if (msg.what == MSG_SCROLL_BOTTOM) {
            activity.scrollLogToBottom();
        }
    }
}
