package io.angarium.app;

import android.app.Activity;
import android.content.Context;
import android.content.res.ColorStateList;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.view.View;
import android.view.Window;

/**
 * 现代深色主题与圆角/水波纹控件工厂。
 * 保持纯框架 API、零匿名内部类（兼容 d8 8.2）。
 */
public final class UiTheme {

    public static final int BG_ROOT = 0xFF0B0F17;
    public static final int BG_BAR = 0xFF101622;
    public static final int BG_CARD = 0xFF151D2C;
    public static final int BG_CARD_ALT = 0xFF1A2436;
    public static final int BG_CONSOLE = 0xFF080C12;
    public static final int BG_CHIP = 0xFF0D131E;

    public static final int BORDER_SUBTLE = 0xFF233047;
    public static final int BORDER_DANGER = 0xFF5C2630;
    public static final int BORDER_OVERLAY = 0x44FFFFFF;

    public static final int ACCENT_PRIMARY = 0xFF6366F1;
    public static final int ACCENT_CYAN = 0xFF38BDF8;

    public static final int STATUS_OK = 0xFF10B981;
    public static final int STATUS_OK_BG = 0xFF0E2A25;
    public static final int STATUS_WARN = 0xFFF59E0B;
    public static final int STATUS_WARN_BG = 0xFF2D220D;
    public static final int STATUS_IDLE = 0xFF64748B;
    public static final int STATUS_IDLE_BG = 0xFF1B2434;

    public static final int TEXT_PRIMARY = 0xFFF1F5F9;
    public static final int TEXT_SECONDARY = 0xFF94A3B8;
    public static final int TEXT_MUTED = 0xFF64748B;
    public static final int TEXT_CONSOLE = 0xFFCBD5E1;
    public static final int TEXT_DANGER = 0xFFFCA5A5;

    public static final int RIPPLE_LIGHT = 0x2EFFFFFF;
    public static final int RIPPLE_ACCENT = 0x44818CF8;

    private UiTheme() {
    }

    public static int dp(Context ctx, int value) {
        float density = ctx.getResources().getDisplayMetrics().density;
        return Math.round(value * density);
    }

    public static void applySystemBars(Activity activity) {
        Window window = activity.getWindow();
        if (window == null) {
            return;
        }
        window.setStatusBarColor(BG_ROOT);
        window.setNavigationBarColor(BG_ROOT);
        View decor = window.getDecorView();
        if (decor != null) {
            int flags = decor.getSystemUiVisibility();
            flags &= ~View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR;
            decor.setSystemUiVisibility(flags);
        }
    }

    public static GradientDrawable cardBg(int fillColor, int strokeColor, int radiusPx, int strokePx) {
        GradientDrawable gd = new GradientDrawable();
        gd.setShape(GradientDrawable.RECTANGLE);
        gd.setColor(fillColor);
        gd.setCornerRadius((float) radiusPx);
        if (strokePx > 0 && strokeColor != 0) {
            gd.setStroke(strokePx, strokeColor);
        }
        return gd;
    }

    public static GradientDrawable pillBg(int fillColor, int strokeColor, int strokePx) {
        return cardBg(fillColor, strokeColor, 9999, strokePx);
    }

    public static Drawable rippleRect(
            int fillColor, int strokeColor, int radiusPx, int strokePx, int rippleColor) {
        GradientDrawable content = cardBg(fillColor, strokeColor, radiusPx, strokePx);
        GradientDrawable mask = cardBg(0xFFFFFFFF, 0, radiusPx, 0);
        return new RippleDrawable(ColorStateList.valueOf(rippleColor), content, mask);
    }

    public static Drawable ripplePill(
            int fillColor, int strokeColor, int strokePx, int rippleColor) {
        return rippleRect(fillColor, strokeColor, 9999, strokePx, rippleColor);
    }

    public static GradientDrawable dotDrawable(int color) {
        GradientDrawable gd = new GradientDrawable();
        gd.setShape(GradientDrawable.OVAL);
        gd.setColor(color);
        return gd;
    }
}
