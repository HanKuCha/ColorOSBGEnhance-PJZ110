package com.frostwork.bgenhance.ui;

import android.content.Context;
import android.content.Intent;
import android.os.Bundle;
import android.os.SystemClock;
import android.view.View;
import android.view.ViewGroup;
import android.widget.ImageView;
import android.widget.TextView;
import androidx.appcompat.app.AlertDialog;
import androidx.appcompat.app.AppCompatActivity;
import androidx.transition.AutoTransition;
import androidx.transition.TransitionManager;
import com.frostwork.bgenhance.BuildConfig;
import com.frostwork.bgenhance.HookTargetIds;
import com.frostwork.bgenhance.ModuleApplication;
import com.frostwork.bgenhance.ModuleSettings;
import com.frostwork.bgenhance.R;
import com.frostwork.bgenhance.residency.model.ResidencyPolicyDocument;
import com.frostwork.bgenhance.residency.runtime.ResidencyHookRequirements;
import com.frostwork.bgenhance.ui.residency.ResidencyAppsActivity;
import com.frostwork.bgenhance.ui.residency.ResidencyRuleStore;
import com.google.android.material.button.MaterialButtonToggleGroup;
import com.google.android.material.card.MaterialCardView;
import com.google.android.material.dialog.MaterialAlertDialogBuilder;
import com.google.android.material.materialswitch.MaterialSwitch;
import com.google.android.material.snackbar.Snackbar;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

public final class SettingsActivity extends AppCompatActivity {
    static final long PENDING_NOTICE_GRACE_MS = 2_500L;
    private static final long SETTLED_REFRESH_DELAY_MS = 600L;

    private MaterialSwitch masterSwitch;
    private MaterialSwitch periodicSwitch;
    private MaterialSwitch oguardKillSwitch;
    private MaterialSwitch oguardStopSwitch;
    private MaterialSwitch dryRunSwitch;
    private MaterialButtonToggleGroup presetGroup;
    private TextView presetSummary;
    private MaterialCardView heroCard;
    private ImageView statusIcon;
    private TextView statusTitle;
    private TextView statusSummary;
    private TextView dryRunBanner;
    private TextView masterDisabledBanner;
    private TextView effectNotice;
    private View customAdvancedSection;
    private ViewGroup settingsContent;
    private StatsOverviewView statsOverview;
    private HomeDiagnosticsViewModel homeDiagnostics;
    private HomeDiagnosticsStatus lastHomeDiagnosticsStatus;
    private AlertDialog activeDialog;
    private boolean binding;
    private boolean resumedOnce;
    private long lastLocalEditElapsedMs;
    private final Runnable settledHomeRefresh = () -> {
        if (!isFinishing() && !isDestroyed() && homeDiagnostics != null) {
            homeDiagnostics.load();
        }
    };
    private final Runnable pendingGraceExpiryRefresh = () -> {
        if (!isFinishing() && !isDestroyed() && homeDiagnostics != null) {
            homeDiagnostics.load();
        }
    };
    private final ModuleApplication.StateListener moduleStateListener =
            () -> runOnUiThread(() -> {
                if (isFinishing() || isDestroyed()) return;
                refreshAll();
                if (lastHomeDiagnosticsStatus == null
                        || lastHomeDiagnosticsStatus.activation
                                != HomeDiagnosticsStatus.Activation.ACTIVE
                        || !ModuleApplication.isConfigSynced(this)) {
                    scheduleSettledRefresh();
                }
            });

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_settings);
        UiUtils.applyWindowStyle(this);
        UiUtils.applyEdgeToEdge(this, null, findViewById(R.id.settings_scroll), null);
        ModuleSettings.ensureDefaults(this);
        bindViews();
        homeDiagnostics = new HomeDiagnosticsViewModel(
                HomeDiagnosticsViewModel.backendSource(
                        ModuleApplication.initializeDiagnostics(this)),
                this::runOnUiThread);
        homeDiagnostics.setListener(this::renderHomeDiagnostics);
        bindListeners();
        refreshAll();
    }

    @Override
    protected void onStart() {
        super.onStart();
        ModuleApplication.addStateListener(moduleStateListener);
    }

    @Override
    protected void onStop() {
        ModuleApplication.removeStateListener(moduleStateListener);
        cancelSettledRefresh();
        super.onStop();
    }

    @Override
    protected void onDestroy() {
        ModuleApplication.removeStateListener(moduleStateListener);
        cancelSettledRefresh();
        dismissActiveDialog();
        if (homeDiagnostics != null) homeDiagnostics.close();
        super.onDestroy();
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (!ModuleApplication.isConfigSynced(this)) {
            ModuleSettings.notifyConfigChanged(this);
        }
        if (resumedOnce) {
            refreshAll();
        } else {
            resumedOnce = true;
        }
    }

    private void bindViews() {
        settingsContent = findViewById(R.id.settings_content);
        heroCard = findViewById(R.id.card_hero_status);
        statusIcon = findViewById(R.id.icon_module_status);
        masterSwitch = findViewById(R.id.switch_master);
        periodicSwitch = findViewById(R.id.switch_periodic);
        oguardKillSwitch = findViewById(R.id.switch_oguard_kill);
        oguardStopSwitch = findViewById(R.id.switch_oguard_stop);
        dryRunSwitch = findViewById(R.id.switch_dry_run);
        setSwitchAccessibility(masterSwitch, R.string.master_title, R.string.master_summary);
        setSwitchAccessibility(periodicSwitch, R.string.periodic_title, R.string.periodic_summary);
        setSwitchAccessibility(
                oguardKillSwitch, R.string.oguard_kill_title, R.string.oguard_kill_summary);
        setSwitchAccessibility(
                oguardStopSwitch, R.string.oguard_stop_title, R.string.oguard_stop_summary);
        setSwitchAccessibility(dryRunSwitch, R.string.dry_run_title, R.string.dry_run_summary);
        presetGroup = findViewById(R.id.preset_group);
        presetSummary = findViewById(R.id.text_preset_summary);
        statusTitle = findViewById(R.id.text_module_status);
        statusSummary = findViewById(R.id.text_module_summary);
        dryRunBanner = findViewById(R.id.banner_dry_run);
        masterDisabledBanner = findViewById(R.id.banner_master_disabled);
        effectNotice = findViewById(R.id.text_effect_notice);
        customAdvancedSection = findViewById(R.id.custom_advanced_section);
        statsOverview = findViewById(R.id.home_stats_overview);

        float fontScale = getResources().getConfiguration().fontScale;
        HomeResponsiveRows.adaptResidencyRow(findViewById(R.id.row_residency), fontScale);
        HomeResponsiveRows.adaptNavigationRow(
                findViewById(R.id.row_fast_clear),
                R.id.text_container_fast_clear, R.id.status_fast_clear, fontScale);
        HomeResponsiveRows.adaptNavigationRow(
                findViewById(R.id.row_system_clear),
                R.id.text_container_system_clear, R.id.status_system_clear, fontScale);
        HomeResponsiveRows.adaptNavigationRow(
                findViewById(R.id.row_memory),
                R.id.text_container_memory, R.id.status_memory, fontScale);
        HomeResponsiveRows.adaptNavigationRow(
                findViewById(R.id.row_nirvana),
                R.id.text_container_nirvana, R.id.status_nirvana, fontScale);
        HomeResponsiveRows.adaptNavigationRow(
                findViewById(R.id.row_freeze),
                R.id.text_container_freeze, R.id.status_freeze, fontScale);
    }

    private void bindListeners() {
        findViewById(R.id.row_master).setOnClickListener(v -> masterSwitch.toggle());
        findViewById(R.id.row_periodic).setOnClickListener(v -> {
            if (periodicSwitch.isEnabled()) periodicSwitch.toggle();
        });
        findViewById(R.id.row_oguard_kill).setOnClickListener(v -> {
            if (oguardKillSwitch.isEnabled()) oguardKillSwitch.toggle();
        });
        findViewById(R.id.row_oguard_stop).setOnClickListener(v -> {
            if (oguardStopSwitch.isEnabled()) oguardStopSwitch.toggle();
        });
        findViewById(R.id.row_dry_run).setOnClickListener(v -> {
            if (dryRunSwitch.isEnabled()) dryRunSwitch.toggle();
        });

        masterSwitch.setOnCheckedChangeListener((button, checked) ->
                persistBoolean(ModuleSettings.KEY_MASTER_ENABLE, checked, false));
        periodicSwitch.setOnCheckedChangeListener((button, checked) ->
                persistBoolean(ModuleSettings.KEY_PERIODIC, checked, true));
        oguardKillSwitch.setOnCheckedChangeListener((button, checked) ->
                persistBoolean(ModuleSettings.KEY_OGUARD_KILL, checked, true));
        oguardStopSwitch.setOnCheckedChangeListener((button, checked) ->
                persistBoolean(ModuleSettings.KEY_OGUARD_FORCE_STOP, checked, true));
        dryRunSwitch.setOnCheckedChangeListener((button, checked) ->
                persistBoolean(ModuleSettings.KEY_DRY_RUN, checked, false));

        presetGroup.addOnButtonCheckedListener((group, checkedId, isChecked) -> {
            if (!isChecked || binding) return;
            if (checkedId == R.id.button_preset_balanced) {
                requestPreset(ModuleSettings.PRESET_BALANCED);
            } else if (checkedId == R.id.button_preset_strong) {
                requestPreset(ModuleSettings.PRESET_STRONG);
            } else if (checkedId == R.id.button_preset_custom) {
                boolean saved = ModuleSettings.setString(
                        this,
                        ModuleSettings.KEY_ACTIVE_PRESET,
                        ModuleSettings.PRESET_CUSTOM);
                if (saved) markLocalEdit();
                animateLayoutChange();
                refreshAll();
                if (!saved) {
                    Snackbar.make(
                            findViewById(android.R.id.content),
                            R.string.settings_save_failed,
                            Snackbar.LENGTH_LONG).show();
                }
            }
        });

        bindNavigation(R.id.row_fast_clear, FeatureCatalog.GROUP_FAST_CLEAR);
        bindNavigation(R.id.row_system_clear, FeatureCatalog.GROUP_SYSTEM_CLEAR);
        bindNavigation(R.id.row_memory, FeatureCatalog.GROUP_MEMORY);
        bindNavigation(R.id.row_nirvana, FeatureCatalog.GROUP_NIRVANA);
        bindNavigation(R.id.row_freeze, FeatureCatalog.GROUP_FREEZE);
        findViewById(R.id.card_home_stats).setOnClickListener(v ->
                startActivity(new Intent(this, DiagnosticsActivity.class)));
        findViewById(R.id.row_residency).setOnClickListener(v ->
                startActivity(new Intent(this, ResidencyAppsActivity.class)));
    }

    private void bindNavigation(int viewId, String group) {
        findViewById(viewId).setOnClickListener(v -> {
            if (!v.isEnabled()) return;
            Intent intent = new Intent(this, FeatureSettingsActivity.class);
            intent.putExtra(FeatureSettingsActivity.EXTRA_GROUP, group);
            startActivity(intent);
        });
    }

    private void persistBoolean(String key, boolean checked, boolean customPreset) {
        if (binding) return;
        String previousPreset = ModuleSettings.getLocalString(
                this, ModuleSettings.KEY_ACTIVE_PRESET, ModuleSettings.PRESET_BALANCED);
        boolean switchedToCustom = customPreset
                && !ModuleSettings.PRESET_CUSTOM.equals(previousPreset);
        boolean saved;
        if (customPreset) {
            Map<String, Boolean> values = new LinkedHashMap<>();
            values.put(key, checked);
            saved = ModuleSettings.setValues(
                    this, values, ModuleSettings.PRESET_CUSTOM);
        } else {
            saved = ModuleSettings.setBoolean(this, key, checked);
        }
        if (!saved) {
            Snackbar.make(findViewById(android.R.id.content), R.string.settings_save_failed,
                    Snackbar.LENGTH_LONG).show();
        } else {
            markLocalEdit();
            if (switchedToCustom) {
                animateLayoutChange();
                Snackbar.make(findViewById(android.R.id.content),
                        R.string.preset_switched_custom, Snackbar.LENGTH_SHORT).show();
            }
        }
        refreshAll();
        scheduleSettledRefresh();
    }

    private void requestPreset(String preset) {
        if (!ModuleSettings.PRESET_STRONG.equals(preset)) {
            applyPreset(preset);
            return;
        }
        Map<String, Boolean> values = presetValues(this, true);
        List<FeatureCatalog.FeatureSpec> pending = new ArrayList<>();
        int newlyEnabledRiskCount = 0;
        for (FeatureCatalog.FeatureSpec spec : FeatureCatalog.all()) {
            boolean newlyEnabledRisk = Boolean.TRUE.equals(values.get(spec.prefKey))
                    && FeatureCatalog.needsRiskConfirmation(spec)
                    && !ModuleSettings.getLocalBoolean(this, spec.prefKey);
            if (!newlyEnabledRisk) continue;
            newlyEnabledRiskCount++;
            if (!ModuleSettings.prefs(this).getBoolean(
                    FeatureCatalog.riskConfirmationKey(spec), false)) {
                pending.add(spec);
            }
        }
        if (pending.isEmpty()) {
            applyPreset(preset);
            return;
        }

        refreshAll();
        dismissActiveDialog();
        AlertDialog dialog = new MaterialAlertDialogBuilder(this)
                .setTitle(R.string.preset_risk_dialog_title)
                .setMessage(getString(
                        R.string.preset_risk_dialog_message, newlyEnabledRiskCount))
                .setNegativeButton(R.string.cancel, (d, which) -> refreshAll())
                .setPositiveButton(R.string.apply_anyway, (d, which) -> {
                    if (!applyPreset(ModuleSettings.PRESET_STRONG)) return;
                    android.content.SharedPreferences.Editor editor =
                            ModuleSettings.prefs(this).edit();
                    for (FeatureCatalog.FeatureSpec spec : pending) {
                        editor.putBoolean(FeatureCatalog.riskConfirmationKey(spec), true);
                    }
                    editor.apply();
                })
                .setOnCancelListener(d -> refreshAll())
                .create();
        dialog.setOnDismissListener(d -> {
            if (activeDialog == dialog) activeDialog = null;
        });
        activeDialog = dialog;
        dialog.show();
    }

    private boolean applyPreset(String preset) {
        String previousPreset = ModuleSettings.getLocalString(
                this, ModuleSettings.KEY_ACTIVE_PRESET, ModuleSettings.PRESET_BALANCED);
        Map<String, Boolean> previousValues = snapshotAllBooleanSettings();

        binding = true;
        boolean strong = ModuleSettings.PRESET_STRONG.equals(preset);
        Map<String, Boolean> values = presetValues(this, strong);
        boolean saved = ModuleSettings.setValues(this, values, preset);
        if (saved) markLocalEdit();
        binding = false;
        animateLayoutChange();
        refreshAll();
        scheduleSettledRefresh();
        int message = saved ? R.string.preset_applied : R.string.settings_save_failed;
        String text = saved
                ? getString(message, getString(strong
                        ? R.string.preset_strong : R.string.preset_balanced))
                : getString(message);
        Snackbar snackbar = Snackbar.make(
                findViewById(android.R.id.content),
                text,
                saved ? Snackbar.LENGTH_LONG : Snackbar.LENGTH_LONG);
        if (saved && (!previousPreset.equals(preset) || !previousValues.equals(values))) {
            snackbar.setAction(R.string.undo, view -> restoreSnapshot(
                    previousValues, previousPreset));
        }
        snackbar.show();
        return saved;
    }

    private Map<String, Boolean> snapshotAllBooleanSettings() {
        Map<String, Boolean> snapshot = new LinkedHashMap<>();
        for (String key : ModuleSettings.defaults().keySet()) {
            snapshot.put(key, ModuleSettings.getLocalBoolean(this, key));
        }
        return snapshot;
    }

    private void restoreSnapshot(Map<String, Boolean> values, String preset) {
        if (isFinishing() || isDestroyed()) return;
        boolean restored = ModuleSettings.setValues(this, values, preset);
        if (restored) markLocalEdit();
        animateLayoutChange();
        refreshAll();
        scheduleSettledRefresh();
        Snackbar.make(
                findViewById(android.R.id.content),
                restored ? R.string.preset_undone : R.string.settings_save_failed,
                Snackbar.LENGTH_SHORT).show();
    }

    private void animateLayoutChange() {
        if (settingsContent == null || !settingsContent.isLaidOut()) return;
        AutoTransition transition = new AutoTransition();
        transition.setDuration(180L);
        TransitionManager.beginDelayedTransition(settingsContent, transition);
    }

    private void markLocalEdit() {
        lastLocalEditElapsedMs = SystemClock.elapsedRealtime();
    }

    private void scheduleSettledRefresh() {
        if (statusTitle == null || isFinishing() || isDestroyed()) return;
        statusTitle.removeCallbacks(settledHomeRefresh);
        statusTitle.postDelayed(settledHomeRefresh, SETTLED_REFRESH_DELAY_MS);
    }

    private void schedulePendingGraceExpiry(long delayMs) {
        if (statusTitle == null || isFinishing() || isDestroyed()) return;
        statusTitle.removeCallbacks(pendingGraceExpiryRefresh);
        statusTitle.postDelayed(pendingGraceExpiryRefresh, Math.max(50L, delayMs));
    }

    private void cancelSettledRefresh() {
        if (statusTitle != null) {
            statusTitle.removeCallbacks(settledHomeRefresh);
            statusTitle.removeCallbacks(pendingGraceExpiryRefresh);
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

    static Map<String, Boolean> presetValues(Context context, boolean strong) {
        Map<String, Boolean> values = new LinkedHashMap<>();
        for (String key : ModuleSettings.defaults().keySet()) {
            boolean value = ModuleSettings.defaultFor(key);
            if (ModuleSettings.KEY_FAST_CAMERA_START.equals(key)
                    || ModuleSettings.KEY_FAST_GAME_START.equals(key)
                    || ModuleSettings.KEY_TOURNAMENT.equals(key)
                    || ModuleSettings.KEY_MEMORY_FORCE.equals(key)) {
                value = strong;
            }
            if (ModuleSettings.KEY_MASTER_ENABLE.equals(key)
                    || ModuleSettings.KEY_DRY_RUN.equals(key)
                    || ModuleSettings.KEY_VERBOSE_LOG.equals(key)) {
                value = ModuleSettings.getLocalBoolean(context, key);
            }
            values.put(key, value);
        }
        return values;
    }

    private void refreshAll() {
        binding = true;
        masterSwitch.setChecked(ModuleSettings.getLocalBoolean(this, ModuleSettings.KEY_MASTER_ENABLE));
        periodicSwitch.setChecked(ModuleSettings.getLocalBoolean(this, ModuleSettings.KEY_PERIODIC));
        oguardKillSwitch.setChecked(ModuleSettings.getLocalBoolean(this, ModuleSettings.KEY_OGUARD_KILL));
        oguardStopSwitch.setChecked(ModuleSettings.getLocalBoolean(this, ModuleSettings.KEY_OGUARD_FORCE_STOP));
        dryRunSwitch.setChecked(ModuleSettings.getLocalBoolean(this, ModuleSettings.KEY_DRY_RUN));
        String preset = ModuleSettings.getLocalString(
                this, ModuleSettings.KEY_ACTIVE_PRESET, ModuleSettings.PRESET_BALANCED);
        if (ModuleSettings.PRESET_STRONG.equals(preset)) {
            presetGroup.check(R.id.button_preset_strong);
            presetSummary.setText(R.string.preset_summary_strong);
        } else if (ModuleSettings.PRESET_CUSTOM.equals(preset)) {
            presetGroup.check(R.id.button_preset_custom);
            presetSummary.setText(R.string.preset_summary_custom);
        } else {
            presetGroup.check(R.id.button_preset_balanced);
            presetSummary.setText(R.string.preset_summary_balanced);
        }
        binding = false;

        boolean custom = ModuleSettings.PRESET_CUSTOM.equals(preset);
        customAdvancedSection.setVisibility(custom ? View.VISIBLE : View.GONE);

        boolean master = masterSwitch.isChecked();
        refreshProtectionEditorAvailability(master);
        refreshBasicSwitchAvailability(master, lastHomeDiagnosticsStatus);
        dryRunBanner.setVisibility(master && dryRunSwitch.isChecked() ? View.VISIBLE : View.GONE);
        masterDisabledBanner.setVisibility(master ? View.GONE : View.VISIBLE);

        refreshNavigationCounts();
        refreshResidencySummary();
        homeDiagnostics.load();
    }

    void renderHomeDiagnostics(HomeDiagnosticsViewModel.State state) {
        if (state.status == HomeDiagnosticsViewModel.Status.LOADING) {
            statusTitle.setText(R.string.status_checking);
            statusSummary.setVisibility(View.GONE);
            applyHeroTone(HeroTone.NEUTRAL);
            statsOverview.bindLoading(getString(R.string.home_stats_loading), true);
            effectNotice.setVisibility(View.GONE);
            return;
        }
        statusSummary.setVisibility(View.VISIBLE);
        if (state.status == HomeDiagnosticsViewModel.Status.ERROR) {
            statusTitle.setText(R.string.status_unavailable);
            statusSummary.setText(R.string.status_unavailable_summary);
            applyHeroTone(HeroTone.ERROR);
            statsOverview.bindUnavailable(getString(R.string.home_stats_unavailable), true);
            renderEffectNoticeMessage(R.string.effect_runtime_unavailable);
            return;
        }

        int localRevision = ModuleSettings.getConfigRevision(this);
        ResidencyPolicyDocument residency = safeResidencyPolicy();
        HomeDiagnosticsStatus status = HomeDiagnosticsStatus.evaluate(
                state.hookStates.items,
                ModuleApplication.diagnosticsBootId(),
                localRevision,
                residency.policyRevision(),
                BuildConfig.VERSION_CODE,
                enabledHookTargets(residency));
        applyHomeDiagnosticsStatus(status);
        boolean serviceConnected = ModuleApplication.isServiceConnected();
        boolean localConfigSynced = ModuleApplication.isConfigSynced(this);
        boolean localConfigError = ModuleApplication.hasConfigSyncError();
        HomeDiagnosticsStatus.HeadlineState headline = status.headlineState(
                serviceConnected, localConfigSynced, localConfigError);
        int noticeMessage = status.effectNotice(
                serviceConnected, localConfigSynced, localConfigError);
        long graceRemaining = remainingPendingGraceMs(noticeMessage);
        boolean suppressTransientPending = graceRemaining > 0L
                && effectNotice.getVisibility() != View.VISIBLE
                && isTransientPendingNotice(noticeMessage);
        if (suppressTransientPending) {
            if (headline == HomeDiagnosticsStatus.HeadlineState.SYNCING) {
                headline = HomeDiagnosticsStatus.HeadlineState.ACTIVE;
            }
            noticeMessage = 0;
            scheduleSettledRefresh();
            schedulePendingGraceExpiry(graceRemaining + 50L);
        } else if (noticeMessage == 0 && statusTitle != null) {
            statusTitle.removeCallbacks(pendingGraceExpiryRefresh);
        }
        if ((headline == HomeDiagnosticsStatus.HeadlineState.RESTART_REQUIRED
                || headline == HomeDiagnosticsStatus.HeadlineState.INACTIVE)
                && noticeMessage == R.string.effect_restart_required) {
            noticeMessage = 0;
        }
        renderHeadline(headline);
        statsOverview.bind(
                state.stats.observed,
                state.stats.blocked,
                state.stats.failOpen,
                getString(R.string.home_stats_action),
                true,
                state.stats.historyTruncated);
        renderEffectNoticeMessage(noticeMessage);
    }

    private ResidencyPolicyDocument safeResidencyPolicy() {
        try {
            return ModuleSettings.getResidencyPolicy(this);
        } catch (RuntimeException ignored) {
            return ResidencyPolicyDocument.empty();
        }
    }

    private static boolean isTransientPendingNotice(int messageRes) {
        return messageRes == R.string.effect_config_pending
                || messageRes == R.string.effect_identity_pending
                || messageRes == R.string.effect_config_service_waiting;
    }

    private enum HeroTone { ACTIVE, SYNCING, WARNING, ERROR, PAUSED, NEUTRAL }

    private void applyHeroTone(HeroTone tone) {
        if (heroCard == null || statusIcon == null) return;
        int bgColor;
        int strokeColor;
        int iconRes;
        switch (tone) {
            case ACTIVE:
                bgColor = getColor(R.color.hero_running_bg);
                strokeColor = getColor(R.color.hero_running_stroke);
                iconRes = R.drawable.ic_shield;
                break;
            case SYNCING:
                bgColor = getColor(R.color.hero_syncing_bg);
                strokeColor = getColor(R.color.hero_syncing_stroke);
                iconRes = R.drawable.ic_shield;
                break;
            case WARNING:
                bgColor = getColor(R.color.hero_warning_bg);
                strokeColor = getColor(R.color.hero_warning_stroke);
                iconRes = R.drawable.ic_shield_warning;
                break;
            case ERROR:
                bgColor = getColor(R.color.hero_error_bg);
                strokeColor = getColor(R.color.hero_error_stroke);
                iconRes = R.drawable.ic_shield_error;
                break;
            case PAUSED:
                bgColor = getColor(R.color.hero_paused_bg);
                strokeColor = getColor(R.color.hero_paused_stroke);
                iconRes = R.drawable.ic_shield_paused;
                break;
            case NEUTRAL:
            default:
                bgColor = getColor(R.color.card_bg);
                strokeColor = getColor(R.color.card_stroke);
                iconRes = R.drawable.ic_shield;
                break;
        }
        heroCard.setCardBackgroundColor(bgColor);
        heroCard.setStrokeColor(strokeColor);
        statusIcon.setImageResource(iconRes);
    }

    void renderHeadline(HomeDiagnosticsStatus.HeadlineState headline) {
        statusSummary.setVisibility(View.VISIBLE);
        boolean master = masterSwitch != null && masterSwitch.isChecked();
        if (headline == HomeDiagnosticsStatus.HeadlineState.ACTIVE) {
            if (!master) {
                statusTitle.setText(R.string.status_paused);
                statusSummary.setText(R.string.status_paused_summary);
                applyHeroTone(HeroTone.PAUSED);
            } else {
                statusTitle.setText(R.string.status_active);
                statusSummary.setVisibility(View.GONE);
                applyHeroTone(HeroTone.ACTIVE);
            }
        } else if (headline == HomeDiagnosticsStatus.HeadlineState.SYNCING) {
            statusTitle.setText(R.string.status_syncing);
            statusSummary.setText(R.string.status_syncing_summary);
            applyHeroTone(HeroTone.SYNCING);
        } else if (headline == HomeDiagnosticsStatus.HeadlineState.RESTART_REQUIRED) {
            statusTitle.setText(R.string.status_restart_required);
            statusSummary.setText(R.string.status_restart_required_summary);
            applyHeroTone(HeroTone.WARNING);
        } else if (headline == HomeDiagnosticsStatus.HeadlineState.PARTIAL) {
            statusTitle.setText(R.string.status_partial);
            statusSummary.setText(R.string.status_partial_summary);
            applyHeroTone(HeroTone.WARNING);
        } else {
            statusTitle.setText(R.string.status_inactive);
            statusSummary.setText(R.string.status_inactive_summary);
            applyHeroTone(HeroTone.ERROR);
        }
    }

    void renderActivation(HomeDiagnosticsStatus.Activation activation) {
        statusSummary.setVisibility(View.VISIBLE);
        if (activation == HomeDiagnosticsStatus.Activation.ACTIVE) {
            statusTitle.setText(R.string.status_active);
            statusSummary.setVisibility(View.GONE);
            applyHeroTone(HeroTone.ACTIVE);
        } else if (activation == HomeDiagnosticsStatus.Activation.PARTIAL) {
            statusTitle.setText(R.string.status_partial);
            statusSummary.setText(R.string.status_partial_summary);
            applyHeroTone(HeroTone.WARNING);
        } else {
            statusTitle.setText(R.string.status_inactive);
            statusSummary.setText(R.string.status_inactive_summary);
            applyHeroTone(HeroTone.ERROR);
        }
    }

    private void setSwitchAccessibility(
            MaterialSwitch switchView, int titleRes, int summaryRes) {
        switchView.setContentDescription(getString(
                R.string.setting_switch_accessibility_summary,
                getString(titleRes),
                getString(summaryRes)));
    }

    private void renderEffectNoticeMessage(int message) {
        if (message == 0) {
            effectNotice.setVisibility(View.GONE);
            return;
        }
        effectNotice.setVisibility(View.VISIBLE);
        effectNotice.setText(message);
        boolean isError = message == R.string.effect_config_error
                || message == R.string.effect_identity_error
                || message == R.string.effect_runtime_unavailable;
        if (isError) {
            effectNotice.setTextColor(getColor(R.color.status_error_text));
            effectNotice.setBackgroundResource(R.drawable.bg_notice_error);
        } else {
            effectNotice.setTextColor(getColor(R.color.banner_warning_text));
            effectNotice.setBackgroundResource(R.drawable.bg_notice_warning);
        }
    }

    void applyHomeDiagnosticsStatus(HomeDiagnosticsStatus status) {
        lastHomeDiagnosticsStatus = status;
        refreshBasicSwitchAvailability(masterSwitch.isChecked(), status);
        refreshNavigationCounts();
    }

    private void refreshBasicSwitchAvailability(
            boolean masterEnabled, HomeDiagnosticsStatus status) {
        updateBasicSwitch(
                periodicSwitch, R.id.row_periodic, HookTargetIds.ATHENA_PERIODIC,
                masterEnabled, status);
        updateBasicSwitch(
                oguardKillSwitch, R.id.row_oguard_kill, HookTargetIds.OGUARD_KILL,
                masterEnabled, status);
        updateBasicSwitch(
                oguardStopSwitch, R.id.row_oguard_stop, HookTargetIds.OGUARD_FORCE_STOP,
                masterEnabled, status);
    }

    private void refreshProtectionEditorAvailability(boolean masterEnabled) {
        presetGroup.setEnabled(masterEnabled);
        for (int index = 0; index < presetGroup.getChildCount(); index++) {
            presetGroup.getChildAt(index).setEnabled(masterEnabled);
        }
        updateEditableRow(dryRunSwitch, R.id.row_dry_run, masterEnabled);
        int[] navigationRows = {
                R.id.row_fast_clear, R.id.row_system_clear,
                R.id.row_memory, R.id.row_nirvana, R.id.row_freeze
        };
        for (int rowId : navigationRows) {
            View row = findViewById(rowId);
            row.setEnabled(masterEnabled);
        }
        customAdvancedSection.setAlpha(masterEnabled ? 1f : 0.55f);
    }

    private void updateEditableRow(MaterialSwitch switchView, int rowId, boolean editable) {
        switchView.setEnabled(editable);
        View row = findViewById(rowId);
        row.setEnabled(editable);
        row.setAlpha(editable ? 1f : 0.55f);
    }

    private void updateBasicSwitch(
            MaterialSwitch switchView,
            int rowId,
            String hookTargetId,
            boolean masterEnabled,
            HomeDiagnosticsStatus status) {
        boolean unavailable = status != null
                && status.isPrimaryHookExplicitlyUnavailable(hookTargetId);
        boolean editable = masterEnabled && (switchView.isChecked() || !unavailable);
        switchView.setEnabled(editable);
        View row = findViewById(rowId);
        row.setEnabled(editable);
        row.setAlpha(editable ? 1f : 0.55f);
    }

    private Set<String> enabledHookTargets(ResidencyPolicyDocument residency) {
        if (!ModuleSettings.getLocalBoolean(this, ModuleSettings.KEY_MASTER_ENABLE)) {
            return Collections.emptySet();
        }
        Set<String> result = new LinkedHashSet<>();
        for (FeatureCatalog.FeatureSpec spec : FeatureCatalog.all()) {
            if (isHookNotApplicable(spec.hookTargetId)) continue;
            if (ModuleSettings.getLocalBoolean(this, spec.prefKey)) {
                result.add(spec.hookTargetId);
            }
        }
        result.addAll(ResidencyHookRequirements.forDocument(residency));
        return result;
    }

    private void refreshNavigationCounts() {
        setGroupCount(R.id.status_fast_clear, FeatureCatalog.GROUP_FAST_CLEAR);
        setGroupCount(R.id.status_system_clear, FeatureCatalog.GROUP_SYSTEM_CLEAR);
        setGroupCount(R.id.status_memory, FeatureCatalog.GROUP_MEMORY);
        setGroupCount(R.id.status_nirvana, FeatureCatalog.GROUP_NIRVANA);
        setGroupCount(R.id.status_freeze, FeatureCatalog.GROUP_FREEZE);
    }

    private void setGroupCount(int textId, String group) {
        int count = 0;
        for (FeatureCatalog.FeatureSpec spec : FeatureCatalog.forGroup(group)) {
            if (isHookNotApplicable(spec.hookTargetId)) continue;
            if (ModuleSettings.getLocalBoolean(this, spec.prefKey)) count++;
        }
        ((TextView) findViewById(textId)).setText(count == 0
                ? getString(R.string.none_enabled) : getString(R.string.enabled_count, count));
    }

    private boolean isHookNotApplicable(String hookTargetId) {
        return lastHomeDiagnosticsStatus != null
                && lastHomeDiagnosticsStatus.isHookNotApplicable(hookTargetId);
    }

    private void refreshResidencySummary() {
        TextView status = findViewById(R.id.status_residency);
        try {
            int count = ResidencyRuleStore.read(this).rules().size();
            status.setText(count == 0
                    ? getString(R.string.residency_home_empty)
                    : getString(R.string.residency_home_count, count));
        } catch (RuntimeException exception) {
            status.setText(R.string.residency_home_unavailable);
        }
    }
}
