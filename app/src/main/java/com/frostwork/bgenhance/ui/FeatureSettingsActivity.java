package com.frostwork.bgenhance.ui;

import android.os.Bundle;
import android.os.SystemClock;
import android.view.Gravity;
import android.view.View;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;
import androidx.appcompat.app.AlertDialog;
import androidx.appcompat.app.AppCompatActivity;
import com.frostwork.bgenhance.ModuleApplication;
import com.frostwork.bgenhance.ModuleSettings;
import com.frostwork.bgenhance.R;
import com.google.android.material.appbar.MaterialToolbar;
import com.google.android.material.card.MaterialCardView;
import com.google.android.material.dialog.MaterialAlertDialogBuilder;
import com.google.android.material.snackbar.Snackbar;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

public final class FeatureSettingsActivity extends AppCompatActivity {
    public static final String EXTRA_GROUP = "group";
    static final long PENDING_NOTICE_GRACE_MS = 2_500L;
    private static final long SETTLED_REFRESH_DELAY_MS = 600L;

    private String group;
    private LinearLayout container;
    private TextView masterDisabledBanner;
    private TextView effectNotice;
    private boolean masterEnabled;
    private boolean resumedOnce;
    private HookStatusViewModel hookStatusViewModel;
    private HookStatusViewModel.State hookStatus;
    private AlertDialog activeDialog;
    private String lastRenderedLayoutKey;
    private long lastLocalEditElapsedMs;
    private final Runnable settledHookRefresh = () -> {
        if (!isFinishing() && !isDestroyed() && hookStatusViewModel != null) {
            hookStatusViewModel.refresh();
        }
    };
    private final Runnable pendingGraceExpiryRefresh = () -> {
        if (!isFinishing() && !isDestroyed()) {
            if (hookStatusViewModel != null) hookStatusViewModel.refresh();
            updateEffectNotice(visibleSpecs());
        }
    };
    private final ModuleApplication.StateListener moduleStateListener = () ->
            runOnUiThread(() -> {
                if (isFinishing() || isDestroyed()) return;
                updateEffectNotice(visibleSpecs());
                scheduleSettledHookRefresh(SETTLED_REFRESH_DELAY_MS);
            });

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_feature_settings);
        UiUtils.applyWindowStyle(this);
        MaterialToolbar toolbar = findViewById(R.id.toolbar);
        UiUtils.applyEdgeToEdge(this, toolbar, findViewById(R.id.feature_scroll), null);
        group = getIntent().getStringExtra(EXTRA_GROUP);
        if (FeatureCatalog.forGroup(group).isEmpty()) {
            group = FeatureCatalog.GROUP_FAST_CLEAR;
        }
        if (!ensureCustomMode()) return;
        toolbar.setNavigationOnClickListener(v -> finish());
        ((TextView) findViewById(R.id.page_title)).setText(FeatureCatalog.titleForGroup(group));
        ((TextView) findViewById(R.id.page_subtitle)).setText(FeatureCatalog.subtitleForGroup(group));
        masterDisabledBanner = findViewById(R.id.banner_master_disabled);
        effectNotice = findViewById(R.id.feature_effect_notice);
        container = findViewById(R.id.card_container);
        hookStatusViewModel = HookStatusViewModel.create(this);
        hookStatus = hookStatusViewModel.state();
        hookStatusViewModel.setListener(state -> {
            hookStatus = state;
            String nextKey = layoutSignature();
            if (!nextKey.equals(lastRenderedLayoutKey)) {
                buildRows();
            } else {
                updateEffectNotice(visibleSpecs());
            }
        });
        buildRows();
        hookStatusViewModel.refresh();
    }

    @Override
    protected void onStart() {
        super.onStart();
        ModuleApplication.addStateListener(moduleStateListener);
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (!ensureCustomMode()) return;
        if (!ModuleApplication.isConfigSynced(this)) {
            ModuleSettings.notifyConfigChanged(this);
        }
        if (resumedOnce) {
            if (hookStatusViewModel != null) {
                hookStatusViewModel.refresh();
                hookStatus = hookStatusViewModel.state();
            }
            if (!layoutSignature().equals(lastRenderedLayoutKey)) {
                buildRows();
            } else {
                updateEffectNotice(visibleSpecs());
            }
        } else {
            resumedOnce = true;
        }
    }

    @Override
    protected void onStop() {
        ModuleApplication.removeStateListener(moduleStateListener);
        cancelPendingCallbacks();
        super.onStop();
    }

    @Override
    protected void onDestroy() {
        ModuleApplication.removeStateListener(moduleStateListener);
        cancelPendingCallbacks();
        dismissActiveDialog();
        if (hookStatusViewModel != null) hookStatusViewModel.close();
        super.onDestroy();
    }

    private void buildRows() {
        if (container == null) return;
        container.removeAllViews();
        List<FeatureCatalog.FeatureSpec> specs = visibleSpecs();
        masterEnabled = ModuleSettings.getLocalBoolean(this, ModuleSettings.KEY_MASTER_ENABLE);
        masterDisabledBanner.setVisibility(masterEnabled ? View.GONE : View.VISIBLE);
        ((TextView) findViewById(R.id.banner_dry_run)).setVisibility(
                masterEnabled && ModuleSettings.getLocalBoolean(this, ModuleSettings.KEY_DRY_RUN)
                        ? View.VISIBLE : View.GONE);

        if (specs.isEmpty()) {
            addNotApplicableEmptyCard();
        } else {
            List<List<FeatureCatalog.FeatureSpec>> sections = groupByRisk(specs);
            for (int sectionIndex = 0; sectionIndex < sections.size(); sectionIndex++) {
                List<FeatureCatalog.FeatureSpec> section = sections.get(sectionIndex);
                addRiskSection(section, sectionIndex < sections.size() - 1);
            }
        }
        lastRenderedLayoutKey = layoutSignature();
        updateEffectNotice(specs);
    }

    private void addNotApplicableEmptyCard() {
        MaterialCardView card = createStyledCard();
        TextView empty = new TextView(this);
        empty.setText(R.string.feature_group_not_applicable_empty);
        empty.setTextAppearance(R.style.TextAppearance_ColorOSBgEnhance_Summary);
        empty.setGravity(Gravity.CENTER);
        int pad = UiUtils.dp(this, 24);
        empty.setPadding(pad, pad, pad, pad);
        card.addView(empty, new MaterialCardView.LayoutParams(
                MaterialCardView.LayoutParams.MATCH_PARENT,
                MaterialCardView.LayoutParams.WRAP_CONTENT));
        container.addView(card, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));
    }

    private MaterialCardView createStyledCard() {
        MaterialCardView card = new MaterialCardView(this);
        card.setCardBackgroundColor(getColor(R.color.card_bg));
        card.setRadius(getResources().getDimension(R.dimen.card_radius));
        card.setCardElevation(0f);
        card.setStrokeWidth(UiUtils.dp(this, 1));
        card.setStrokeColor(getColor(R.color.card_stroke));
        return card;
    }

    private String layoutSignature() {
        StringBuilder key = new StringBuilder();
        key.append(ModuleSettings.getLocalBoolean(this, ModuleSettings.KEY_MASTER_ENABLE))
                .append('|')
                .append(ModuleSettings.getLocalBoolean(this, ModuleSettings.KEY_DRY_RUN));
        for (FeatureCatalog.FeatureSpec spec : FeatureCatalog.forGroup(group)) {
            boolean notApplicable = hookStatus != null
                    && hookStatus.isNotApplicable(spec.hookTargetId);
            boolean unsupported = isExplicitlyUnsupported(spec);
            key.append('|').append(spec.featureId)
                    .append(':').append(notApplicable ? 'N' : (unsupported ? 'U' : 'A'));
        }
        return key.toString();
    }

    private List<FeatureCatalog.FeatureSpec> visibleSpecs() {
        List<FeatureCatalog.FeatureSpec> all = FeatureCatalog.forGroup(group);
        if (hookStatus == null) return all;
        List<FeatureCatalog.FeatureSpec> visible = new ArrayList<>(all.size());
        for (FeatureCatalog.FeatureSpec spec : all) {
            if (spec != null && !hookStatus.isNotApplicable(spec.hookTargetId)) {
                visible.add(spec);
            }
        }
        return visible;
    }

    private List<List<FeatureCatalog.FeatureSpec>> groupByRisk(
            List<FeatureCatalog.FeatureSpec> specs) {
        Map<String, List<FeatureCatalog.FeatureSpec>> grouped = new LinkedHashMap<>();
        for (FeatureCatalog.FeatureSpec spec : specs) {
            String key = spec.risk.name() + ":" + spec.experimental;
            List<FeatureCatalog.FeatureSpec> section = grouped.get(key);
            if (section == null) {
                section = new ArrayList<>();
                grouped.put(key, section);
            }
            section.add(spec);
        }
        return new ArrayList<>(grouped.values());
    }

    private void addRiskSection(List<FeatureCatalog.FeatureSpec> specs, boolean addBottomMargin) {
        if (specs.isEmpty()) return;

        MaterialCardView card = createStyledCard();
        LinearLayout content = new LinearLayout(this);
        content.setOrientation(LinearLayout.VERTICAL);
        card.addView(content, new MaterialCardView.LayoutParams(
                MaterialCardView.LayoutParams.MATCH_PARENT,
                MaterialCardView.LayoutParams.WRAP_CONTENT));

        FeatureCatalog.FeatureSpec first = specs.get(0);
        RiskNoticeView header = new RiskNoticeView(this);
        header.bind(first.risk, first.experimental,
                riskNoticeSummaryFor(group, first.risk, first.experimental));
        content.addView(header, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));
        addDivider(content);

        for (int i = 0; i < specs.size(); i++) {
            FeatureCatalog.FeatureSpec spec = specs.get(i);
            SettingSwitchRow row = new SettingSwitchRow(this);
            row.bind(spec, ModuleSettings.getLocalBoolean(this, spec.prefKey));
            boolean unsupported = isExplicitlyUnsupported(spec);
            if (spec.diagnosticOnly) row.showDiagnosticOnly();
            else if (unsupported) {
                row.showUnsupported();
                if (!masterEnabled) row.setRowEnabled(false);
            } else {
                row.setRowEnabled(masterEnabled);
            }
            row.setListener((changedRow, checked) -> onSwitchRequested(spec, changedRow, checked));
            content.addView(row, new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));
            if (i < specs.size() - 1) addDivider(content);
        }

        LinearLayout.LayoutParams cardParams = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        if (addBottomMargin) {
            cardParams.bottomMargin = getResources().getDimensionPixelSize(R.dimen.card_spacing);
        }
        container.addView(card, cardParams);
    }

    private static int riskNoticeSummaryFor(
            String group, FeatureCatalog.Risk risk, boolean experimental) {
        if (!FeatureCatalog.GROUP_FREEZE.equals(group)) return 0;
        if (experimental) return R.string.risk_notice_freeze_very_high_experimental;
        if (risk == FeatureCatalog.Risk.VERY_HIGH) return R.string.risk_notice_freeze_very_high;
        return R.string.risk_notice_freeze_high;
    }

    private void addDivider(LinearLayout parent) {
        View divider = new View(this);
        divider.setBackgroundColor(getColor(R.color.divider));
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, UiUtils.dp(this, 1));
        params.setMarginStart(UiUtils.dp(this, 16));
        params.setMarginEnd(UiUtils.dp(this, 16));
        parent.addView(divider, params);
    }

    private void onSwitchRequested(FeatureCatalog.FeatureSpec spec,
                                   SettingSwitchRow row,
                                   boolean checked) {
        if (checked && FeatureCatalog.needsRiskConfirmation(spec)
                && !ModuleSettings.prefs(this).getBoolean(
                        FeatureCatalog.riskConfirmationKey(spec), false)) {
            if (row != null) row.setCheckedSilently(false);
            dismissActiveDialog();
            int messageRes = FeatureCatalog.GROUP_FREEZE.equals(group)
                    ? R.string.risk_dialog_freeze_message
                    : R.string.risk_dialog_message;
            AlertDialog dialog = new MaterialAlertDialogBuilder(this)
                    .setTitle(getString(R.string.risk_dialog_title, getString(spec.titleRes)))
                    .setMessage(messageRes)
                    .setNegativeButton(R.string.cancel, null)
                    .setPositiveButton(R.string.enable_anyway, (d, which) -> {
                        if (isFinishing() || isDestroyed()) return;
                        ModuleSettings.prefs(this).edit()
                                .putBoolean(FeatureCatalog.riskConfirmationKey(spec), true).apply();
                        persist(spec, row, true);
                    })
                    .create();
            dialog.setOnDismissListener(d -> {
                if (activeDialog == dialog) activeDialog = null;
            });
            activeDialog = dialog;
            dialog.show();
            return;
        }
        persist(spec, row, checked);
    }

    private void persist(FeatureCatalog.FeatureSpec spec, SettingSwitchRow row, boolean checked) {
        if (row != null) row.setCheckedSilently(checked);
        if (!isCustomMode()) {
            if (row != null) row.setCheckedSilently(!checked);
            Toast.makeText(this, R.string.custom_mode_required, Toast.LENGTH_SHORT).show();
            finish();
            return;
        }
        boolean saved = ModuleSettings.setBoolean(this, spec.prefKey, checked);
        if (saved) {
            lastLocalEditElapsedMs = SystemClock.elapsedRealtime();
            scheduleSettledHookRefresh(SETTLED_REFRESH_DELAY_MS);
        }
        boolean persisted = ModuleSettings.getLocalBoolean(this, spec.prefKey);
        if (row != null) {
            row.setCheckedSilently(persisted);
            if (isExplicitlyUnsupported(spec)) row.showUnsupported(row.isChecked());
        } else {
            buildRows();
        }
        if (!saved) {
            Snackbar.make(findViewById(android.R.id.content),
                    R.string.settings_save_failed,
                    Snackbar.LENGTH_LONG).show();
        }
        updateEffectNotice(visibleSpecs());
    }

    private void scheduleSettledHookRefresh(long delayMs) {
        if (container == null || isFinishing() || isDestroyed()) return;
        container.removeCallbacks(settledHookRefresh);
        container.postDelayed(settledHookRefresh, delayMs);
    }

    private void schedulePendingGraceExpiry(long delayMs) {
        if (container == null || isFinishing() || isDestroyed()) return;
        container.removeCallbacks(pendingGraceExpiryRefresh);
        container.postDelayed(pendingGraceExpiryRefresh, Math.max(50L, delayMs));
    }

    private void cancelPendingCallbacks() {
        if (container != null) {
            container.removeCallbacks(settledHookRefresh);
            container.removeCallbacks(pendingGraceExpiryRefresh);
        }
    }

    private long remainingPendingGraceMs(int messageRes) {
        long remaining = 0L;
        if (lastLocalEditElapsedMs > 0L) {
            long elapsed = SystemClock.elapsedRealtime() - lastLocalEditElapsedMs;
            if (elapsed >= 0L && elapsed < PENDING_NOTICE_GRACE_MS) {
                remaining = Math.max(remaining, PENDING_NOTICE_GRACE_MS - elapsed);
            }
        }
        long updatedAt = ModuleSettings.prefs(this).getLong(
                ModuleSettings.KEY_CONFIG_UPDATED_AT, 0L);
        if (updatedAt > 0L) {
            long wallAge = System.currentTimeMillis() - updatedAt;
            if (wallAge >= 0L && wallAge < PENDING_NOTICE_GRACE_MS) {
                remaining = Math.max(remaining, PENDING_NOTICE_GRACE_MS - wallAge);
            }
        }
        if (messageRes == R.string.effect_config_service_waiting) {
            long processAge = ModuleApplication.processElapsedMillis();
            if (processAge >= 0L && processAge < PENDING_NOTICE_GRACE_MS) {
                remaining = Math.max(remaining, PENDING_NOTICE_GRACE_MS - processAge);
            }
        }
        return remaining;
    }

    private void dismissActiveDialog() {
        if (activeDialog != null) {
            if (activeDialog.isShowing()) activeDialog.dismiss();
            activeDialog = null;
        }
    }

    void updateEffectNotice(List<FeatureCatalog.FeatureSpec> specs) {
        if (effectNotice == null) return;
        List<FeatureCatalog.FeatureSpec> enabledSpecs = new ArrayList<>();
        if (masterEnabled && specs != null) {
            for (FeatureCatalog.FeatureSpec spec : specs) {
                if (spec != null && !spec.diagnosticOnly
                        && ModuleSettings.getLocalBoolean(this, spec.prefKey)) {
                    enabledSpecs.add(spec);
                }
            }
        }
        int message = FeatureApplyStatus.message(
                hookStatus,
                ModuleApplication.isServiceConnected(),
                ModuleApplication.hasConfigSyncError(),
                ModuleSettings.getConfigRevision(this),
                enabledSpecs);
        renderEffectNoticeMessage(message);
    }

    void renderEffectNoticeMessage(int message) {
        if (effectNotice == null) return;
        if (message == R.string.effect_config_pending
                || message == R.string.effect_config_service_waiting) {
            long graceRemaining = remainingPendingGraceMs(message);
            if (graceRemaining > 0L && effectNotice.getVisibility() != View.VISIBLE) {
                schedulePendingGraceExpiry(graceRemaining + 50L);
                return;
            }
        }
        if (message == 0) {
            if (container != null) container.removeCallbacks(pendingGraceExpiryRefresh);
            effectNotice.setVisibility(View.GONE);
            return;
        }
        effectNotice.setText(message);
        effectNotice.setVisibility(View.VISIBLE);
        if (FeatureApplyStatus.tone(message) == FeatureApplyStatus.Tone.ERROR) {
            effectNotice.setBackgroundResource(R.drawable.bg_notice_error);
            effectNotice.setTextColor(getColor(R.color.status_error_text));
        } else {
            effectNotice.setBackgroundResource(R.drawable.bg_notice_warning);
            effectNotice.setTextColor(getColor(R.color.banner_warning_text));
        }
    }

    private boolean isExplicitlyUnsupported(FeatureCatalog.FeatureSpec spec) {
        return hookStatus != null
                && hookStatus.isExplicitlyUnavailable(spec.hookTargetId);
    }

    private boolean isCustomMode() {
        return ModuleSettings.PRESET_CUSTOM.equals(ModuleSettings.getLocalString(
                this, ModuleSettings.KEY_ACTIVE_PRESET, ModuleSettings.PRESET_BALANCED));
    }

    private boolean ensureCustomMode() {
        if (isCustomMode()) return true;
        if (!isFinishing()) {
            Toast.makeText(this, R.string.custom_mode_required, Toast.LENGTH_SHORT).show();
            finish();
        }
        return false;
    }
}
