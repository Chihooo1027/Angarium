package io.angarium.app;

import android.graphics.Bitmap;
import android.webkit.WebResourceError;
import android.webkit.WebResourceRequest;
import android.webkit.WebView;
import android.webkit.WebViewClient;

/**
 * WebView 导航与主框架错误感知（具名顶层类，避免匿名内部类）。
 */
public final class AngariumWebViewClient extends WebViewClient {

    private final MainActivity activity;
    private boolean mainFrameFailed = false;

    public AngariumWebViewClient(MainActivity activity) {
        this.activity = activity;
    }

    @Override
    public void onPageStarted(WebView view, String url, Bitmap favicon) {
        mainFrameFailed = false;
        activity.notifyWebProgress(12);
    }

    @Override
    public void onPageFinished(WebView view, String url) {
        activity.notifyWebProgress(100);
        if (!mainFrameFailed) {
            activity.notifyWebLoadState(false, "");
        }
    }

    @Override
    public void onReceivedError(
            WebView view, WebResourceRequest request, WebResourceError error) {
        if (request != null && request.isForMainFrame()) {
            mainFrameFailed = true;
            CharSequence desc = error != null ? error.getDescription() : null;
            String msg = desc != null ? desc.toString() : "无法连接到 127.0.0.1:9119";
            activity.notifyWebLoadState(true, msg);
        }
    }
}
