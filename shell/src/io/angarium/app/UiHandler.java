package io.angarium.app;

/**
 * 主线程消息处理：状态文字替换/追加、WebView 载入 URL。
 * 具名顶层类 + Handler 消息，避免匿名内部类（d8 对 $1 风格类有 NPE bug）。
 */
public final class UiHandler extends android.os.Handler {

    public static final int MSG_APPEND = 1;
    public static final int MSG_CLEAR = 2;
    public static final int MSG_STATUS = 3;
    public static final int MSG_LOAD = 4;

    private final MainActivity activity;

    public UiHandler(android.os.Looper looper, MainActivity activity) {
        super(looper);
        this.activity = activity;
    }

    @Override
    public void handleMessage(android.os.Message msg) {
        Object o = msg.obj;
        if (msg.what == MSG_CLEAR) {
            activity.setStatus("");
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
        }
    }
}
