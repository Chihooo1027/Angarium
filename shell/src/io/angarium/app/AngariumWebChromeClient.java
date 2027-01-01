package io.angarium.app;

import android.webkit.WebChromeClient;
import android.webkit.WebView;

/**
 * 同步 WebView 页面加载进度（具名顶层类，避免匿名内部类）。
 */
public final class AngariumWebChromeClient extends WebChromeClient {

    private final MainActivity activity;

    public AngariumWebChromeClient(MainActivity activity) {
        this.activity = activity;
    }

    @Override
    public void onProgressChanged(WebView view, int newProgress) {
        activity.notifyWebProgress(newProgress);
    }
}
