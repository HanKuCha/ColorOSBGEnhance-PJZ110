package com.frostwork.bgenhance.ui;

import android.content.Context;
import android.util.AttributeSet;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;
import androidx.core.widget.TextViewCompat;
import com.frostwork.bgenhance.R;

/** Three-metric diagnostics summary shown on the home page. */
public final class StatsOverviewView extends LinearLayout {
    private final LinearLayout metricsRow;
    private final TextView observedCount;
    private final TextView blockedCount;
    private final TextView failOpenCount;
    private final TextView historyNotice;
    private final TextView hint;
    private final ImageView chevron;

    public StatsOverviewView(Context context) {
        this(context, null);
    }

    public StatsOverviewView(Context context, AttributeSet attrs) {
        this(context, attrs, 0);
    }

    public StatsOverviewView(Context context, AttributeSet attrs, int defStyleAttr) {
        super(context, attrs, defStyleAttr);
        setOrientation(VERTICAL);
        setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);

        metricsRow = new LinearLayout(context);
        metricsRow.setOrientation(HORIZONTAL);
        metricsRow.setGravity(Gravity.CENTER_VERTICAL);
        metricsRow.setPadding(UiUtils.dp(context, 8), UiUtils.dp(context, 12),
                UiUtils.dp(context, 8), UiUtils.dp(context, 12));
        observedCount = addMetric(
                metricsRow,
                R.string.stats_metric_observed,
                UiUtils.themeColor(context, com.google.android.material.R.attr.colorPrimary,
                        R.color.brand));
        addVerticalDivider(metricsRow);
        blockedCount = addMetric(
                metricsRow,
                R.string.stats_metric_blocked,
                context.getColor(R.color.status_success_text));
        addVerticalDivider(metricsRow);
        failOpenCount = addMetric(
                metricsRow,
                R.string.stats_metric_fail_open,
                context.getColor(R.color.warning));
        addView(metricsRow, new LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT));

        historyNotice = new TextView(context);
        historyNotice.setText(R.string.diagnostics_history_truncated);
        historyNotice.setTextAppearance(R.style.TextAppearance_ColorOSBgEnhance_Summary);
        historyNotice.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        historyNotice.setPadding(UiUtils.dp(context, 20), 0,
                UiUtils.dp(context, 20), UiUtils.dp(context, 12));
        historyNotice.setVisibility(View.GONE);
        addView(historyNotice,
                new LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT));

        View divider = new View(context);
        divider.setBackgroundColor(context.getColor(R.color.divider));
        LayoutParams dividerParams = new LayoutParams(LayoutParams.MATCH_PARENT, UiUtils.dp(context, 1));
        dividerParams.setMarginStart(UiUtils.dp(context, 16));
        dividerParams.setMarginEnd(UiUtils.dp(context, 16));
        addView(divider, dividerParams);

        LinearLayout hintRow = new LinearLayout(context);
        hintRow.setOrientation(HORIZONTAL);
        hintRow.setGravity(Gravity.CENTER_VERTICAL);
        hintRow.setPaddingRelative(UiUtils.dp(context, 20), UiUtils.dp(context, 10),
                UiUtils.dp(context, 14), UiUtils.dp(context, 12));

        hint = new TextView(context);
        hint.setTextAppearance(R.style.TextAppearance_ColorOSBgEnhance_Summary);
        hint.setGravity(Gravity.CENTER);
        hintRow.addView(hint, new LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f));

        chevron = new ImageView(context);
        chevron.setImageResource(R.drawable.ic_chevron_right);
        chevron.setContentDescription(null);
        chevron.setVisibility(View.GONE);
        LayoutParams chevronParams = new LayoutParams(UiUtils.dp(context, 22), UiUtils.dp(context, 22));
        chevronParams.setMarginStart(UiUtils.dp(context, 8));
        hintRow.addView(chevron, chevronParams);
        addView(hintRow, new LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT));
    }

    public void bind(long observed, long blocked, long failOpen, CharSequence hintText,
                     boolean actionable) {
        bind(observed, blocked, failOpen, hintText, actionable, false);
    }

    public void bind(long observed, long blocked, long failOpen, CharSequence hintText,
                     boolean actionable, boolean historyTruncated) {
        Context context = getContext();
        observedCount.setText(UiUtils.formatCompactCount(context, observed));
        blockedCount.setText(UiUtils.formatCompactCount(context, blocked));
        failOpenCount.setText(UiUtils.formatCompactCount(context, failOpen));
        metricsRow.setContentDescription(context.getString(
                R.string.stats_metrics_accessibility,
                UiUtils.formatGroupedCount(observed),
                UiUtils.formatGroupedCount(blocked),
                UiUtils.formatGroupedCount(failOpen)));
        historyNotice.setVisibility(historyTruncated ? View.VISIBLE : View.GONE);
        bindHint(hintText, actionable);
    }

    public void bindLoading(CharSequence hintText, boolean actionable) {
        bindPlaceholder("...");
        historyNotice.setVisibility(View.GONE);
        bindHint(hintText, actionable);
    }

    public void bindUnavailable(CharSequence hintText, boolean actionable) {
        bindPlaceholder("-");
        historyNotice.setVisibility(View.GONE);
        bindHint(hintText, actionable);
    }

    private void bindPlaceholder(CharSequence value) {
        observedCount.setText(value);
        blockedCount.setText(value);
        failOpenCount.setText(value);
        metricsRow.setContentDescription(null);
    }

    private void bindHint(CharSequence hintText, boolean actionable) {
        hint.setText(hintText);
        hint.setGravity(actionable ? Gravity.START | Gravity.CENTER_VERTICAL : Gravity.CENTER);
        chevron.setVisibility(actionable ? View.VISIBLE : View.GONE);
    }

    private TextView addMetric(LinearLayout parent, int labelRes, int colorValue) {
        Context context = getContext();
        LinearLayout cell = new LinearLayout(context);
        cell.setOrientation(VERTICAL);
        cell.setGravity(Gravity.CENTER_HORIZONTAL);
        cell.setPadding(UiUtils.dp(context, 6), UiUtils.dp(context, 4),
                UiUtils.dp(context, 6), UiUtils.dp(context, 4));

        TextView count = new TextView(context);
        count.setText("-");
        count.setTextColor(colorValue);
        count.setGravity(Gravity.CENTER);
        count.setMaxLines(1);
        count.setFontFeatureSettings("tnum");
        count.setTypeface(count.getTypeface(), android.graphics.Typeface.BOLD);
        count.setTextSize(TypedValue.COMPLEX_UNIT_SP, 21f);
        TextViewCompat.setAutoSizeTextTypeUniformWithConfiguration(
                count, 12, 21, 1, TypedValue.COMPLEX_UNIT_SP);
        cell.addView(count, new LayoutParams(LayoutParams.MATCH_PARENT, UiUtils.dp(context, 30)));

        TextView label = new TextView(context);
        label.setText(labelRes);
        label.setGravity(Gravity.CENTER);
        label.setTextAppearance(R.style.TextAppearance_ColorOSBgEnhance_Summary);
        if (context.getResources().getConfiguration().fontScale >= 1.5f) {
            label.setMinLines(2);
            label.setMaxLines(2);
        }
        LayoutParams labelParams = new LayoutParams(
                LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT);
        labelParams.topMargin = UiUtils.dp(context, 3);
        cell.addView(label, labelParams);

        parent.addView(cell, new LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f));
        return count;
    }

    private void addVerticalDivider(LinearLayout parent) {
        View divider = new View(getContext());
        divider.setBackgroundColor(getContext().getColor(R.color.divider));
        parent.addView(divider, new LayoutParams(UiUtils.dp(getContext(), 1),
                UiUtils.dp(getContext(), 32)));
    }
}
