package io.angarium.app;

import android.view.View;

/**
 * 按钮点击 → 整数动作路由。具名顶层类，避免匿名内部类（d8 8.2 对 $1 类有内部 NPE）。
 */
public final class ClickListener implements View.OnClickListener {

    private final MainActivity activity;

    public ClickListener(MainActivity activity) {
        this.activity = activity;
    }

    @Override
    public void onClick(View v) {
        Object tag = v.getTag();
        int action = MainActivity.ACT_NONE;
        if (tag instanceof Integer) {
            action = ((Integer) tag).intValue();
        }
        activity.dispatchAction(action);
    }
}
