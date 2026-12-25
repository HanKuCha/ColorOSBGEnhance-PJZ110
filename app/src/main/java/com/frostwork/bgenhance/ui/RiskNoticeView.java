package com.frostwork.bgenhance.ui;

import android.content.Context;
import android.graphics.drawable.GradientDrawable;
import android.util.AttributeSet;
import android.view.Gravity;
import android.widget.LinearLayout;
import android.widget.TextView;
import com.frostwork.bgenhance.R;

/** Section header for settings that share the same risk and compatibility labels. */
public final class RiskNoticeView extends LinearLayout {
    private final LinearLayout badges;
    private final TextView summary;

    public RiskNoticeView(Context context) {
        this(context, null);
    }

    public RiskNoticeView(Context context, AttributeSet attrs) {
        this(context, attrs, 0);
    }

    public RiskNoticeView(Context context, AttributeSet attrs, int defStyleAttr) {
        super(context, attrs, defStyleAttr);
        setOrientation(VERTICAL);
        setPadding(UiUtils.dp(context, 16), UiUtils.dp(context, 14),
                UiUtils.dp(context, 16), UiUtils.dp(context, 12));

        badges = new LinearLayout(context);
        badges.setOrientation(usesStackedBadges(context) ? VERTICAL : HORIZONTAL);
        badges.setGravity(Gravity.CENTER_VERTICAL);
        badges.setBaselineAligned(false);
        addView(badges, new LayoutParams(
                LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT));

        summary = new TextView(context);
        summary.setTextAppearance(R.style.TextAppearance_ColorOSBgEnhance_Summary);
        LayoutParams summaryParams = new LayoutParams(
                LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT);
        summaryParams.topMargin = UiUtils.dp(context, 8);
        addView(summary, summaryParams);
    }

    public void bind(FeatureCatalog.Risk risk, boolean experimental) {
        bind(risk, experimental, 0);
    }

    public void bind(FeatureCatalog.Risk risk, boolean experimental, int customSummaryRes) {
        badges.removeAllViews();
        addBadge(labelForRisk(risk), bgColorForRisk(risk), textColorForRisk(risk), false);
        if (experimental) {
            addBadge(R.string.risk_experimental,
                    R.color.risk_experimental_bg,
                    R.color.risk_experimental_text,
                    true);
        }
        summary.setText(customSummaryRes != 0 ? customSummaryRes : summaryFor(risk, experimental));
    }

    private void addBadge(int textRes, int bgColorRes, int textColorRes, boolean addStartMargin) {
        TextView badge = new TextView(getContext());
        badge.setText(textRes);
        badge.setTextColor(getContext().getColor(textColorRes));
        badge.setTextSize(12f);
        badge.setTypeface(badge.getTypeface(), android.graphics.Typeface.BOLD);
        badge.setGravity(Gravity.CENTER);
        badge.setIncludeFontPadding(false);
        badge.setMinHeight(UiUtils.dp(getContext(), 28));
        badge.setMaxLines(2);
        badge.setPadding(UiUtils.dp(getContext(), 10), UiUtils.dp(getContext(), 4),
                UiUtils.dp(getContext(), 10), UiUtils.dp(getContext(), 4));

        GradientDrawable background = new GradientDrawable();
        background.setShape(GradientDrawable.RECTANGLE);
        background.setColor(getContext().getColor(bgColorRes));
        background.setCornerRadius(UiUtils.dp(getContext(), 8));
        badge.setBackground(background);

        LayoutParams params = new LayoutParams(
                LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT);
        if (addStartMargin) {
            if (badges.getOrientation() == VERTICAL) {
                params.topMargin = UiUtils.dp(getContext(), 8);
            } else {
                params.setMarginStart(UiUtils.dp(getContext(), 8));
            }
        }
        badges.addView(badge, params);
    }

    private static boolean usesStackedBadges(Context context) {
        return context.getResources().getConfiguration().fontScale >= 1.5f;
    }

    private static int labelForRisk(FeatureCatalog.Risk risk) {
        if (risk == FeatureCatalog.Risk.VERY_HIGH) return R.string.risk_very_high;
        if (risk == FeatureCatalog.Risk.HIGH) return R.string.risk_high;
        if (risk == FeatureCatalog.Risk.MEDIUM) return R.string.risk_medium;
        return R.string.risk_recommended;
    }

    private static int bgColorForRisk(FeatureCatalog.Risk risk) {
        if (risk == FeatureCatalog.Risk.VERY_HIGH) return R.color.risk_very_high_bg;
        if (risk == FeatureCatalog.Risk.HIGH) return R.color.risk_high_bg;
        if (risk == FeatureCatalog.Risk.MEDIUM) return R.color.risk_medium_bg;
        return R.color.risk_recommended_bg;
    }

    private static int textColorForRisk(FeatureCatalog.Risk risk) {
        if (risk == FeatureCatalog.Risk.VERY_HIGH) return R.color.risk_very_high_text;
        if (risk == FeatureCatalog.Risk.HIGH) return R.color.risk_high_text;
        if (risk == FeatureCatalog.Risk.MEDIUM) return R.color.risk_medium_text;
        return R.color.risk_recommended_text;
    }

    private static int summaryFor(FeatureCatalog.Risk risk, boolean experimental) {
        if (experimental) {
            if (risk == FeatureCatalog.Risk.VERY_HIGH) {
                return R.string.risk_notice_very_high_experimental;
            }
            if (risk == FeatureCatalog.Risk.HIGH) {
                return R.string.risk_notice_high_experimental;
            }
            return R.string.risk_notice_experimental;
        }
        if (risk == FeatureCatalog.Risk.VERY_HIGH) return R.string.risk_notice_very_high;
        if (risk == FeatureCatalog.Risk.HIGH) return R.string.risk_notice_high;
        if (risk == FeatureCatalog.Risk.MEDIUM) return R.string.risk_notice_medium;
        return R.string.risk_notice_recommended;
    }
}
