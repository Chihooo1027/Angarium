package io.angarium.app;

/** 主线程日志追加：用独立的具名类 + Handler 消息，避免匿名内部类（d8 对 $1 风格类有 NPE bug）。 */
public final class UiHandler extends android.os.Handler {

    public static final int MSG_APPEND = 1;
    public static final int MSG_CLEAR = 2;

    private final android.widget.TextView target;

    public UiHandler(android.os.Looper looper, android.widget.TextView target) {
        super(looper);
        this.target = target;
    }

    @Override
    public void handleMessage(android.os.Message msg) {
        if (msg.what == MSG_CLEAR) {
            target.setText("");
        } else if (msg.what == MSG_APPEND) {
            Object o = msg.obj;
            if (o != null) {
                target.append(String.valueOf(o));
            }
        }
    }
}
