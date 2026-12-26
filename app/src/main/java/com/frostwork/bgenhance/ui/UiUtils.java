package com.frostwork.bgenhance.ui;

import android.app.Activity;
import android.content.Context;
import android.content.res.Configuration;
import android.graphics.Color;
import android.os.Build;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowInsetsController;
import android.view.inputmethod.InputMethodManager;
import androidx.core.graphics.Insets;
import androidx.core.view.ViewCompat;
import androidx.core.view.WindowCompat;
import androidx.core.view.WindowInsetsCompat;
import com.frostwork.bgenhance.R;
import com.google.android.material.color.MaterialColors;
import java.text.NumberFormat;
import java.util.Locale;

public final class UiUtils {
    private static final int TAG_CUSTOM_INSETS = 0x5A3F1901;

    private UiUtils() {}

    public static int dp(Context context, int value) {
        return Math.round(value * context.getResources().getDisplayMetrics().density);
    }

    public static void hideKeyboard(View view) {
        if (view == null) return;
        InputMethodManager imm = view.getContext().getSystemService(InputMethodManager.class);
        if (imm != null && view.getWindowToken() != null) {
            imm.hideSoftInputFromWindow(view.getWindowToken(), 0);
        }
    }

    public static int themeColor(Context context, int attrRes, int fallbackColorRes) {
        return MaterialColors.getColor(context, attrRes, context.getColor(fallbackColorRes));
    }

    public static void applyWindowStyle(Activity activity) {
        Window window = activity.getWindow();
        if (window == null) return;
        WindowCompat.setDecorFitsSystemWindows(window, false);
        window.setStatusBarColor(Color.TRANSPARENT);
        window.setNavigationBarColor(Color.TRANSPARENT);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            window.setNavigationBarContrastEnforced(false);
        }
        boolean dark = (activity.getResources().getConfiguration().uiMode
                & Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            WindowInsetsController controller = window.getInsetsController();
            if (controller != null) {
                int mask = WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS
                        | WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS;
                int appearance = dark ? 0 : mask;
                controller.setSystemBarsAppearance(appearance, mask);
            }
        } else if (!dark) {
            int flags = View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR
                    | View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR;
            window.getDecorView().setSystemUiVisibility(
                    window.getDecorView().getSystemUiVisibility() | flags);
        }

        View content = window.findViewById(android.R.id.content);
        if (content != null) {
            int baseLeft = content.getPaddingLeft();
            int baseTop = content.getPaddingTop();
            int baseRight = content.getPaddingRight();
            int baseBottom = content.getPaddingBottom();
            ViewCompat.setOnApplyWindowInsetsListener(content, (view, windowInsets) -> {
                if (Boolean.TRUE.equals(view.getTag(TAG_CUSTOM_INSETS))) {
                    return windowInsets;
                }
                Insets bars = windowInsets.getInsets(
                        WindowInsetsCompat.Type.systemBars()
                                | WindowInsetsCompat.Type.displayCutout());
                view.setPadding(
                        baseLeft + bars.left,
                        baseTop + bars.top,
                        baseRight + bars.right,
                        baseBottom + bars.bottom);
                return windowInsets;
            });
            ViewCompat.requestApplyInsets(content);
        }
    }

    /**
     * Installs full-bleed Edge-to-Edge insets on a page: top/horizontal cutout insets go to
     * {@code topTarget}, while bottom gesture-bar / IME insets pad {@code scrollTarget} (with
     * {@code clipToPadding=false}) and/or {@code bottomBar}.
     */
    public static void applyEdgeToEdge(
            Activity activity,
            View topTarget,
            View scrollTarget,
            View bottomBar) {
        Window window = activity.getWindow();
        if (window == null) return;
        View content = window.findViewById(android.R.id.content);
        if (content == null) return;
        content.setTag(TAG_CUSTOM_INSETS, Boolean.TRUE);
        content.setPadding(0, 0, 0, 0);

        final int topBaseL = topTarget != null ? topTarget.getPaddingLeft() : 0;
        final int topBaseT = topTarget != null ? topTarget.getPaddingTop() : 0;
        final int topBaseR = topTarget != null ? topTarget.getPaddingRight() : 0;
        final int topBaseB = topTarget != null ? topTarget.getPaddingBottom() : 0;
        final int topBaseHeight = topTarget != null && topTarget.getLayoutParams() != null
                ? topTarget.getLayoutParams().height
                : ViewGroup.LayoutParams.WRAP_CONTENT;

        final int scrollBaseL = scrollTarget != null ? scrollTarget.getPaddingLeft() : 0;
        final int scrollBaseT = scrollTarget != null ? scrollTarget.getPaddingTop() : 0;
        final int scrollBaseR = scrollTarget != null ? scrollTarget.getPaddingRight() : 0;
        final int scrollBaseB = scrollTarget != null ? scrollTarget.getPaddingBottom() : 0;
        if (scrollTarget instanceof ViewGroup) {
            ((ViewGroup) scrollTarget).setClipToPadding(false);
        }

        final int botBaseL = bottomBar != null ? bottomBar.getPaddingLeft() : 0;
        final int botBaseT = bottomBar != null ? bottomBar.getPaddingTop() : 0;
        final int botBaseR = bottomBar != null ? bottomBar.getPaddingRight() : 0;
        final int botBaseB = bottomBar != null ? bottomBar.getPaddingBottom() : 0;

        ViewCompat.setOnApplyWindowInsetsListener(content, (view, windowInsets) -> {
            Insets bars = windowInsets.getInsets(
                    WindowInsetsCompat.Type.systemBars()
                            | WindowInsetsCompat.Type.displayCutout());
            Insets ime = windowInsets.getInsets(WindowInsetsCompat.Type.ime());
            int bottomInset = Math.max(bars.bottom, ime.bottom);
            if (topTarget != null) {
                if (topBaseHeight > 0 && topTarget.getLayoutParams() != null) {
                    ViewGroup.LayoutParams lp = topTarget.getLayoutParams();
                    int expected = topBaseHeight + bars.top;
                    if (lp.height != expected) {
                        lp.height = expected;
                        topTarget.setLayoutParams(lp);
                    }
                }
                topTarget.setPadding(
                        topBaseL + bars.left,
                        topBaseT + bars.top,
                        topBaseR + bars.right,
                        topBaseB);
            }
            if (scrollTarget != null) {
                int extraTop = topTarget == null ? bars.top : 0;
                int extraBottom = bottomBar == null ? bottomInset : 0;
                scrollTarget.setPadding(
                        scrollBaseL + bars.left,
                        scrollBaseT + extraTop,
                        scrollBaseR + bars.right,
                        scrollBaseB + extraBottom);
            }
            if (bottomBar != null) {
                bottomBar.setPadding(
                        botBaseL + bars.left,
                        botBaseT,
                        botBaseR + bars.right,
                        botBaseB + bottomInset);
            }
            return windowInsets;
        });
        ViewCompat.requestApplyInsets(content);
    }

    /** Formats a count with locale grouping separators, e.g. 3,389,644. */
    public static String formatGroupedCount(long value) {
        return NumberFormat.getIntegerInstance(Locale.getDefault()).format(value);
    }

    /**
     * Formats large counts compactly for tight KPI tiles (e.g. 338.9万 in Chinese or 3.39M in
     * English) while preserving exact integers below 100,000 (grouped with commas).
     */
    public static String formatCompactCount(Context context, long value) {
        long abs = Math.abs(value);
        Locale locale = context != null
                ? context.getResources().getConfiguration().getLocales().get(0)
                : Locale.getDefault();
        if (locale == null) locale = Locale.getDefault();
        if (abs < 10_000L) {
            return NumberFormat.getIntegerInstance(locale).format(value);
        }
        boolean chinese = "zh".equalsIgnoreCase(locale.getLanguage());
        if (chinese) {
            if (abs >= 100_000_000L) {
                return trimTrailingZero(String.format(locale, "%.2f", value / 100_000_000d)) + "亿";
            }
            if (abs >= 1_000_000L) {
                return trimTrailingZero(String.format(locale, "%.1f", value / 10_000d)) + "万";
            }
            if (abs >= 100_000L) {
                return trimTrailingZero(String.format(locale, "%.1f", value / 10_000d)) + "万";
            }
            return NumberFormat.getIntegerInstance(locale).format(value);
        }
        if (abs >= 1_000_000_000L) {
            return trimTrailingZero(String.format(locale, "%.2f", value / 1_000_000_000d)) + "B";
        }
        if (abs >= 1_000_000L) {
            return trimTrailingZero(String.format(locale, "%.2f", value / 1_000_000d)) + "M";
        }
        if (abs >= 100_000L) {
            return trimTrailingZero(String.format(locale, "%.1f", value / 1_000d)) + "K";
        }
        return NumberFormat.getIntegerInstance(locale).format(value);
    }

    private static String trimTrailingZero(String formatted) {
        if (formatted.endsWith(".00")) return formatted.substring(0, formatted.length() - 3);
        if (formatted.endsWith(".0")) return formatted.substring(0, formatted.length() - 2);
        return formatted;
    }
}
