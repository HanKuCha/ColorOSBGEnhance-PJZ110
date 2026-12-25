package com.frostwork.bgenhance.ui.residency;

import android.os.Bundle;
import android.text.Editable;
import android.text.TextWatcher;
import android.view.View;
import android.view.ViewGroup;
import android.widget.RadioGroup;
import androidx.activity.OnBackPressedCallback;
import androidx.appcompat.app.AlertDialog;
import androidx.appcompat.app.AppCompatActivity;
import com.frostwork.bgenhance.HookTargetIds;
import com.frostwork.bgenhance.R;
import com.frostwork.bgenhance.residency.model.FreezePolicy;
import com.frostwork.bgenhance.residency.model.KillPolicy;
import com.frostwork.bgenhance.residency.model.RefreezeMode;
import com.frostwork.bgenhance.residency.model.RefreezePolicy;
import com.frostwork.bgenhance.residency.model.ResidencySectionPresets;
import com.frostwork.bgenhance.residency.model.ResourcePolicy;
import com.frostwork.bgenhance.residency.model.ResourceType;
import com.frostwork.bgenhance.residency.model.WakeChannelPolicy;
import com.frostwork.bgenhance.residency.model.WakeMode;
import com.frostwork.bgenhance.residency.model.WakePolicy;
import com.frostwork.bgenhance.residency.model.WakeSource;
import com.frostwork.bgenhance.ui.HookStatusViewModel;
import com.frostwork.bgenhance.ui.UiUtils;
import com.google.android.material.appbar.MaterialToolbar;
import com.google.android.material.dialog.MaterialAlertDialogBuilder;
import com.google.android.material.materialswitch.MaterialSwitch;
import com.google.android.material.snackbar.Snackbar;
import com.google.android.material.textfield.TextInputEditText;
import com.google.android.material.textfield.TextInputLayout;
import java.util.Arrays;
import java.util.EnumSet;
import java.util.Set;

/** Edits one custom policy section with inline quick presets and unified protection switches. */
public final class ResidencyPolicyDetailActivity extends AppCompatActivity {
    private static final long DEFAULT_FREEZE_DELAY_MS = 60_000L;
    private static final long DEFAULT_PACKET_COOLDOWN_MS = 300_000L;
    private static final long DEFAULT_ALARM_COOLDOWN_MS = 900_000L;

    private String packageName;
    private int userId;
    private ResidencyPolicyEditorContract.Section section;
    private ResidencyPolicyDraft initialDraft;
    private ResidencyPolicyDraft draft;
    private HookStatusViewModel hookStatusViewModel;
    private HookStatusViewModel.State hookStatus;
    private View presetCard;
    private CenteredDropdownTextView presetSelector;
    private String[] fixedPresetLabels = new String[0];
    private TextInputLayout packetSelectorLayout;
    private CenteredDropdownTextView packetSelector;
    private TextInputLayout alarmSelectorLayout;
    private CenteredDropdownTextView alarmSelector;
    private String[] wakeChannelModes = new String[0];
    private WakeMode packetMode = WakeMode.ALLOW;
    private WakeMode alarmMode = WakeMode.ALLOW;
    private boolean packetRestrictedToAllow;
    private boolean alarmRestrictedToAllow;
    private AlertDialog activeDialog;
    private boolean binding;
    private boolean updatingPreset;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        ResidencyPolicyEditorContract.Request request;
        try {
            request = ResidencyPolicyEditorContract.readRequest(getIntent());
        } catch (IllegalArgumentException exception) {
            finish();
            return;
        }
        packageName = request.packageName();
        userId = request.userId();
        section = request.section();
        initialDraft = request.draft();
        draft = request.draft();

        setContentView(R.layout.activity_residency_policy_detail);
        UiUtils.applyWindowStyle(this);
        MaterialToolbar toolbar = findViewById(R.id.toolbar);
        View scrollView = findViewById(R.id.residency_detail_scroll);
        View bottomBar = findViewById(R.id.residency_detail_bottom_bar);
        UiUtils.applyEdgeToEdge(this, toolbar, scrollView, bottomBar);
        presetCard = findViewById(R.id.residency_detail_preset_card);
        presetSelector = findViewById(R.id.residency_detail_preset_selector);
        packetSelectorLayout = findViewById(R.id.residency_packet_selector_layout);
        packetSelector = findViewById(R.id.residency_packet_selector);
        alarmSelectorLayout = findViewById(R.id.residency_alarm_selector_layout);
        alarmSelector = findViewById(R.id.residency_alarm_selector);
        wakeChannelModes = getResources().getStringArray(R.array.residency_wake_channel_modes);
        float fontScale = getResources().getConfiguration().fontScale;
        View rootView = findViewById(android.R.id.content);
        ResidencyFilterRows.stackForLargeText(
                rootView,
                fontScale,
                R.id.residency_detail_preset_row,
                R.id.residency_detail_preset_label,
                R.id.residency_detail_preset_selector);
        ResidencyFilterRows.stackForLargeText(
                rootView,
                fontScale,
                R.id.residency_packet_row,
                R.id.residency_packet_label,
                R.id.residency_packet_selector);
        ResidencyFilterRows.stackForLargeText(
                rootView,
                fontScale,
                R.id.residency_alarm_row,
                R.id.residency_alarm_label,
                R.id.residency_alarm_selector);

        bindInteractions();
        showSection(toolbar);
        setupPresetSelector();
        bindDraft();
        hookStatusViewModel = HookStatusViewModel.create(this);
        hookStatusViewModel.setListener(state -> {
            hookStatus = state;
            applyHookAvailability();
        });
        hookStatus = hookStatusViewModel.state();
        applyHookAvailability();
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (hookStatusViewModel != null) hookStatusViewModel.refresh();
    }

    @Override
    protected void onDestroy() {
        dismissActiveDialog();
        if (hookStatusViewModel != null) hookStatusViewModel.close();
        super.onDestroy();
    }

    private void bindInteractions() {
        MaterialToolbar toolbar = findViewById(R.id.toolbar);
        toolbar.setNavigationOnClickListener(view -> attemptLeave());
        getOnBackPressedDispatcher().addCallback(this, new OnBackPressedCallback(true) {
            @Override
            public void handleOnBackPressed() {
                attemptLeave();
            }
        });
        findViewById(R.id.residency_detail_done).setOnClickListener(view -> finishWithResult());

        ((MaterialSwitch) findViewById(R.id.residency_freeze_custom_timing))
                .setOnCheckedChangeListener((button, checked) -> {
                    if (!binding) {
                        if (checked) fillDefaultFreezeDelaysIfBlank();
                        updateFreezeControlState();
                        syncPresetSelection();
                    }
                });
        ((MaterialSwitch) findViewById(R.id.residency_freeze_full_exemption))
                .setOnCheckedChangeListener((button, checked) -> {
                    if (!binding) {
                        updateFreezeControlState();
                        syncPresetSelection();
                    }
                });

        int[] availabilitySwitches = {
            R.id.residency_kill_power,
            R.id.residency_kill_force_stop,
            R.id.residency_kill_periodic,
            R.id.residency_kill_fast_clear,
            R.id.residency_kill_tournament,
            R.id.residency_kill_memory,
            R.id.residency_kill_grouped,
            R.id.residency_kill_process,
            R.id.residency_freeze_normal,
            R.id.residency_freeze_fast,
            R.id.residency_freeze_super,
            R.id.residency_freeze_preload,
            R.id.residency_freeze_core_exemption,
            R.id.residency_freeze_lcd_exemption,
            R.id.residency_wake_async,
            R.id.residency_wake_transaction,
            R.id.residency_wake_signal,
            R.id.residency_wake_service,
            R.id.residency_wake_broadcast,
            R.id.residency_wake_job,
            R.id.residency_wake_wakelock,
            R.id.residency_wake_audio,
            R.id.residency_wake_connectivity,
            R.id.residency_resource_network,
            R.id.residency_resource_service,
            R.id.residency_resource_broadcast,
            R.id.residency_resource_job,
            R.id.residency_resource_sensor,
            R.id.residency_resource_binder,
            R.id.residency_resource_alarm,
            R.id.residency_resource_wakelock,
            R.id.residency_resource_gps,
            R.id.residency_resource_audio,
            R.id.residency_resource_bluetooth
        };
        for (int id : availabilitySwitches) {
            ((MaterialSwitch) findViewById(id)).setOnCheckedChangeListener(
                    (button, checked) -> {
                        if (!binding) {
                            applyHookAvailability();
                            syncPresetSelection();
                        }
                    });
        }

        ResidencyDropdowns.setItems(packetSelector, wakeChannelModes);
        packetSelector.setOnItemClickListener((parent, view, position, id) -> {
            if (binding) return;
            WakeMode selected = wakeModeFromIndex(position, packetRestrictedToAllow);
            selectWakeChannelMode(true, selected);
        });
        ResidencyDropdowns.setItems(alarmSelector, wakeChannelModes);
        alarmSelector.setOnItemClickListener((parent, view, position, id) -> {
            if (binding) return;
            WakeMode selected = wakeModeFromIndex(position, alarmRestrictedToAllow);
            selectWakeChannelMode(false, selected);
        });
        ((RadioGroup) findViewById(R.id.residency_refreeze_group))
                .setOnCheckedChangeListener((group, checkedId) -> {
                    if (checkedId == R.id.residency_refreeze_after_wake && !binding) {
                        fillDefaultRefreezeDelaysIfBlank();
                    }
                    findViewById(R.id.residency_refreeze_fields).setVisibility(
                            checkedId == R.id.residency_refreeze_after_wake
                                    ? View.VISIBLE : View.GONE);
                    if (!binding) {
                        applyHookAvailability();
                        syncPresetSelection();
                    }
                });

        attachDelayWatcher(R.id.residency_freeze_prepare_layout,
                R.id.residency_freeze_prepare_value);
        attachDelayWatcher(R.id.residency_freeze_execute_layout,
                R.id.residency_freeze_execute_value);
        attachDelayWatcher(R.id.residency_packet_cooldown_layout,
                R.id.residency_packet_cooldown_value);
        attachDelayWatcher(R.id.residency_alarm_cooldown_layout,
                R.id.residency_alarm_cooldown_value);
        attachDelayWatcher(R.id.residency_refreeze_default_layout,
                R.id.residency_refreeze_default_value);
        attachDelayWatcher(R.id.residency_refreeze_packet_layout,
                R.id.residency_refreeze_packet_value);
        attachDelayWatcher(R.id.residency_refreeze_alarm_layout,
                R.id.residency_refreeze_alarm_value);
        attachDelayWatcher(R.id.residency_refreeze_binder_layout,
                R.id.residency_refreeze_binder_value);
        attachDelayWatcher(R.id.residency_refreeze_service_layout,
                R.id.residency_refreeze_service_value);
        attachDelayWatcher(R.id.residency_refreeze_broadcast_layout,
                R.id.residency_refreeze_broadcast_value);
        attachDelayWatcher(R.id.residency_refreeze_job_layout,
                R.id.residency_refreeze_job_value);
    }

    private void attachDelayWatcher(int layoutId, int valueId) {
        TextInputLayout layout = findViewById(layoutId);
        TextInputEditText input = findViewById(valueId);
        input.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(
                    CharSequence s, int start, int count, int after) {}

            @Override public void onTextChanged(
                    CharSequence s, int start, int before, int count) {
                if (binding) return;
                if (layout.getError() != null) layout.setError(null);
                syncPresetSelection();
            }

            @Override public void afterTextChanged(Editable s) {}
        });
    }

    private void showSection(MaterialToolbar toolbar) {
        int visibleId;
        int title;
        switch (section) {
            case KILL:
                visibleId = R.id.residency_detail_kill;
                title = R.string.residency_kill_title;
                break;
            case FREEZE:
                visibleId = R.id.residency_detail_freeze;
                title = R.string.residency_freeze_title;
                break;
            case WAKE:
                visibleId = R.id.residency_detail_wake;
                title = R.string.residency_wake_title;
                break;
            case RESOURCE:
                visibleId = R.id.residency_detail_resource;
                title = R.string.residency_resource_title;
                break;
            case REFREEZE:
                visibleId = R.id.residency_detail_refreeze;
                title = R.string.residency_refreeze_title;
                break;
            default:
                throw new AssertionError(section);
        }
        findViewById(visibleId).setVisibility(View.VISIBLE);
        toolbar.setTitle(title);
    }

    private void setupPresetSelector() {
        if (section == ResidencyPolicyEditorContract.Section.REFREEZE) {
            presetCard.setVisibility(View.GONE);
            fixedPresetLabels = new String[0];
            return;
        }
        presetCard.setVisibility(View.VISIBLE);
        String[] allLabels = presetLabels();
        int presetCount = Math.max(0, allLabels.length - 1); // Omit trailing "自定义" status label.
        fixedPresetLabels = Arrays.copyOf(allLabels, presetCount);
        ResidencyDropdowns.setItems(presetSelector, fixedPresetLabels);
        presetSelector.setOnItemClickListener((parent, view, position, id) -> {
            if (updatingPreset || position < 0 || position >= fixedPresetLabels.length) return;
            applyPresetIndex(position);
        });
    }

    private String[] presetLabels() {
        switch (section) {
            case KILL:
                return getResources().getStringArray(R.array.residency_kill_section_presets);
            case FREEZE:
                return getResources().getStringArray(R.array.residency_freeze_section_presets);
            case WAKE:
                return getResources().getStringArray(R.array.residency_wake_section_presets);
            case RESOURCE:
                return getResources().getStringArray(R.array.residency_resource_section_presets);
            case REFREEZE:
                return getResources().getStringArray(R.array.residency_refreeze_section_presets);
            default:
                throw new AssertionError(section);
        }
    }

    private void applyPresetIndex(int index) {
        binding = true;
        switch (section) {
            case KILL:
                bindKill(ResidencySectionPresets.killPolicy(
                        ResidencySectionPresets.KillPreset.values()[index]));
                break;
            case FREEZE:
                bindFreeze(ResidencySectionPresets.freezePolicy(
                        ResidencySectionPresets.FreezePreset.values()[index]));
                break;
            case WAKE:
                bindWake(ResidencySectionPresets.wakePolicy(
                        ResidencySectionPresets.WakePreset.values()[index]));
                break;
            case RESOURCE:
                bindResources(ResidencySectionPresets.resourcePolicy(
                        ResidencySectionPresets.ResourcePreset.values()[index]));
                break;
            case REFREEZE:
                bindRefreeze(ResidencySectionPresets.refreezePolicy(
                        ResidencySectionPresets.RefreezePreset.values()[index]));
                break;
            default:
                throw new AssertionError(section);
        }
        binding = false;
        updateFreezeControlState();
        updateWakeCooldownVisibility();
        applyHookAvailability();
        syncPresetSelection();
    }

    private void syncPresetSelection() {
        if (fixedPresetLabels.length == 0 || presetSelector == null) return;
        int matchedIndex = matchCurrentSectionPreset();
        String label = matchedIndex >= 0 && matchedIndex < fixedPresetLabels.length
                ? fixedPresetLabels[matchedIndex]
                : getString(R.string.residency_preset_custom);
        updatingPreset = true;
        presetSelector.setText(label, false);
        updatingPreset = false;
    }

    private int matchCurrentSectionPreset() {
        try {
            switch (section) {
                case KILL:
                    return ResidencySectionPresets.matchKillPolicy(collectKill()).ordinal();
                case FREEZE:
                    return ResidencySectionPresets.matchFreezePolicy(
                            collectFreezeSilently()).ordinal();
                case WAKE:
                    return ResidencySectionPresets.matchWakePolicy(
                            collectWakeSilently()).ordinal();
                case RESOURCE:
                    return ResidencySectionPresets.matchResourcePolicy(
                            collectResources()).ordinal();
                case REFREEZE:
                    return ResidencySectionPresets.matchRefreezePolicy(
                            collectRefreezeSilently()).ordinal();
                default:
                    return -1;
            }
        } catch (InvalidFormException ignored) {
            return -1;
        }
    }

    void attemptLeave() {
        if (hasUnsavedChanges()) {
            showTrackedDialog(new MaterialAlertDialogBuilder(this)
                    .setTitle(R.string.residency_detail_unsaved_title)
                    .setMessage(R.string.residency_detail_unsaved_message)
                    .setPositiveButton(R.string.residency_detail_done,
                            (dialog, which) -> finishWithResult())
                    .setNegativeButton(R.string.residency_discard, (dialog, which) -> finish())
                    .setNeutralButton(R.string.residency_keep_editing, null)
                    .create());
            return;
        }
        finish();
    }

    boolean hasUnsavedChanges() {
        if (initialDraft == null || section == null) return false;
        try {
            switch (section) {
                case KILL:
                    return !collectKill().equals(initialDraft.customKillPolicy());
                case FREEZE: {
                    FreezePolicy current = collectFreezeSilently();
                    // Retired coreExemption is cleared only on explicit Done; ignore it for dirty check.
                    FreezePolicy initial = initialDraft.customFreezePolicy();
                    FreezePolicy normalizedInitial = new FreezePolicy(
                            initial.allowNormalFreeze(),
                            initial.allowFastFreeze(),
                            initial.allowSuperFreeze(),
                            initial.allowPreloadFreeze(),
                            initial.customTiming(),
                            initial.rToMDelayMs(),
                            initial.mToFDelayMs(),
                            initial.fullExemption(),
                            false,
                            initial.lcdOnExemption());
                    return !current.equals(normalizedInitial);
                }
                case WAKE:
                    return !collectWakeSilently().equals(initialDraft.customWakePolicy());
                case RESOURCE:
                    return !collectResources().equals(initialDraft.customResourcePolicy());
                case REFREEZE:
                    return !collectRefreezeSilently().equals(initialDraft.customRefreezePolicy());
                default:
                    return false;
            }
        } catch (InvalidFormException exception) {
            return true;
        }
    }

    private void showTrackedDialog(AlertDialog dialog) {
        dismissActiveDialog();
        dialog.setOnDismissListener(d -> {
            if (activeDialog == dialog) activeDialog = null;
        });
        activeDialog = dialog;
        dialog.show();
    }

    private void dismissActiveDialog() {
        if (activeDialog != null) {
            if (activeDialog.isShowing()) activeDialog.dismiss();
            activeDialog = null;
        }
    }

    private void bindDraft() {
        binding = true;
        bindKill(draft.customKillPolicy());
        bindFreeze(draft.customFreezePolicy());
        bindWake(draft.customWakePolicy());
        bindResources(draft.customResourcePolicy());
        bindRefreeze(draft.customRefreezePolicy());
        binding = false;
        updateFreezeControlState();
        updateWakeCooldownVisibility();
        syncPresetSelection();
    }

    private void bindKill(KillPolicy policy) {
        setChecked(R.id.residency_kill_power, policy.protectOguardKill());
        setChecked(R.id.residency_kill_force_stop, policy.protectOguardForceStop());
        setChecked(R.id.residency_kill_periodic, policy.protectAthenaPeriodic());
        setChecked(R.id.residency_kill_fast_clear, policy.protectFastClear());
        setChecked(R.id.residency_kill_tournament, policy.protectTournament());
        setChecked(R.id.residency_kill_memory, policy.protectMemoryGuard());
        setChecked(R.id.residency_kill_grouped, policy.protectNirvana());
        setChecked(R.id.residency_kill_process, policy.protectOsensePerProcess());
    }

    /** Unified polarity: ON = block freeze / protect app (inverted from allow* model fields). */
    private void bindFreeze(FreezePolicy policy) {
        setChecked(R.id.residency_freeze_normal, !policy.allowNormalFreeze());
        setChecked(R.id.residency_freeze_fast, !policy.allowFastFreeze());
        setChecked(R.id.residency_freeze_super, !policy.allowSuperFreeze());
        setChecked(R.id.residency_freeze_preload, !policy.allowPreloadFreeze());
        setChecked(R.id.residency_freeze_custom_timing, policy.customTiming());
        setDelay(R.id.residency_freeze_prepare_value, policy.rToMDelayMs());
        setDelay(R.id.residency_freeze_execute_value, policy.mToFDelayMs());
        setChecked(R.id.residency_freeze_full_exemption, policy.fullExemption());
        setChecked(R.id.residency_freeze_core_exemption, policy.coreExemption());
        setChecked(R.id.residency_freeze_lcd_exemption, policy.lcdOnExemption());
    }

    private void bindWake(WakePolicy policy) {
        setWakeMode(true, policy.packet().mode());
        setWakeMode(false, policy.alarm().mode());
        setDelay(R.id.residency_packet_cooldown_value, policy.packet().cooldownMs());
        setDelay(R.id.residency_alarm_cooldown_value, policy.alarm().cooldownMs());
        Set<WakeSource> blocked = policy.blockedSources();
        setChecked(R.id.residency_wake_async, blocked.contains(WakeSource.ASYNC_BINDER));
        setChecked(R.id.residency_wake_transaction,
                blocked.contains(WakeSource.TRANSACTION_BINDER));
        setChecked(R.id.residency_wake_signal, blocked.contains(WakeSource.SIGNAL));
        setChecked(R.id.residency_wake_service, blocked.contains(WakeSource.SERVICE));
        setChecked(R.id.residency_wake_broadcast, blocked.contains(WakeSource.BROADCAST));
        setChecked(R.id.residency_wake_job, blocked.contains(WakeSource.JOB_SYNC));
        setChecked(R.id.residency_wake_wakelock, blocked.contains(WakeSource.WAKE_LOCK));
        setChecked(R.id.residency_wake_audio, blocked.contains(WakeSource.AUDIO_MEDIA));
        setChecked(R.id.residency_wake_connectivity,
                blocked.contains(WakeSource.CONNECTIVITY));
    }

    private void bindResources(ResourcePolicy policy) {
        setChecked(R.id.residency_resource_network, policy.keepNetwork());
        setChecked(R.id.residency_resource_service, policy.keeps(ResourceType.SERVICE));
        setChecked(R.id.residency_resource_broadcast, policy.keeps(ResourceType.BROADCAST));
        setChecked(R.id.residency_resource_job, policy.keeps(ResourceType.JOB));
        setChecked(R.id.residency_resource_sensor, policy.keeps(ResourceType.SENSOR));
        setChecked(R.id.residency_resource_binder, policy.keeps(ResourceType.BINDER));
        setChecked(R.id.residency_resource_alarm, policy.keeps(ResourceType.ALARM));
        setChecked(R.id.residency_resource_wakelock, policy.keeps(ResourceType.WAKE_LOCK));
        setChecked(R.id.residency_resource_gps, policy.keeps(ResourceType.GPS));
        setChecked(R.id.residency_resource_audio, policy.keeps(ResourceType.AUDIO));
        setChecked(R.id.residency_resource_bluetooth,
                policy.keeps(ResourceType.BLUETOOTH_SCAN));
    }

    private void bindRefreeze(RefreezePolicy policy) {
        int checkedId = policy.mode() == RefreezeMode.AFTER_WAKE
                ? R.id.residency_refreeze_after_wake
                : policy.mode() == RefreezeMode.DISABLED
                        ? R.id.residency_refreeze_disabled
                        : R.id.residency_refreeze_system;
        ((RadioGroup) findViewById(R.id.residency_refreeze_group)).check(checkedId);
        setDelay(R.id.residency_refreeze_default_value, policy.defaultDelayMs());
        setDelay(R.id.residency_refreeze_packet_value, policy.packetDelayMs());
        setDelay(R.id.residency_refreeze_alarm_value, policy.alarmDelayMs());
        setDelay(R.id.residency_refreeze_binder_value, policy.binderDelayMs());
        setDelay(R.id.residency_refreeze_service_value, policy.serviceDelayMs());
        setDelay(R.id.residency_refreeze_broadcast_value, policy.broadcastDelayMs());
        setDelay(R.id.residency_refreeze_job_value, policy.jobDelayMs());
        findViewById(R.id.residency_refreeze_fields).setVisibility(
                policy.mode() == RefreezeMode.AFTER_WAKE ? View.VISIBLE : View.GONE);
    }

    private void finishWithResult() {
        try {
            ResidencyPolicyDraft updated;
            switch (section) {
                case KILL:
                    updated = draft.withKillPolicy(collectKill());
                    break;
                case FREEZE:
                    updated = draft.withFreezePolicy(collectFreeze(true));
                    break;
                case WAKE:
                    updated = draft.withWakePolicy(collectWake(true));
                    break;
                case RESOURCE:
                    updated = draft.withResourcePolicy(collectResources());
                    break;
                case REFREEZE:
                    updated = draft.withRefreezePolicy(collectRefreeze(true));
                    break;
                default:
                    throw new AssertionError(section);
            }
            if (!ResidencyPolicyFormValidator.isValid(packageName, updated)) {
                throw new InvalidFormException();
            }
            setResult(RESULT_OK, ResidencyPolicyEditorContract.createResult(
                    packageName, userId, section, updated));
            finish();
        } catch (InvalidFormException exception) {
            Snackbar.make(
                    findViewById(android.R.id.content),
                    R.string.residency_invalid_policy,
                    Snackbar.LENGTH_LONG).show();
        }
    }

    private KillPolicy collectKill() {
        return new KillPolicy(
                isChecked(R.id.residency_kill_power),
                isChecked(R.id.residency_kill_force_stop),
                isChecked(R.id.residency_kill_periodic),
                isChecked(R.id.residency_kill_fast_clear),
                isChecked(R.id.residency_kill_tournament),
                isChecked(R.id.residency_kill_memory),
                isChecked(R.id.residency_kill_grouped),
                isChecked(R.id.residency_kill_process));
    }

    private FreezePolicy collectFreezeSilently() throws InvalidFormException {
        return collectFreeze(false);
    }

    private FreezePolicy collectFreeze(boolean showErrors) throws InvalidFormException {
        if (isChecked(R.id.residency_freeze_full_exemption)) {
            return ResidencySectionPresets.freezePolicy(
                    ResidencySectionPresets.FreezePreset.NEVER_FREEZE);
        }
        boolean customTiming = isChecked(R.id.residency_freeze_custom_timing);
        DelayValidator validator = new DelayValidator(showErrors);
        long prepareMs = validator.read(
                R.id.residency_freeze_prepare_layout,
                R.id.residency_freeze_prepare_value,
                customTiming);
        long executeMs = validator.read(
                R.id.residency_freeze_execute_layout,
                R.id.residency_freeze_execute_value,
                customTiming);
        validator.throwIfInvalid();
        return new FreezePolicy(
                !isChecked(R.id.residency_freeze_normal),
                !isChecked(R.id.residency_freeze_fast),
                !isChecked(R.id.residency_freeze_super),
                !isChecked(R.id.residency_freeze_preload),
                customTiming,
                prepareMs,
                executeMs,
                false,
                false,
                isChecked(R.id.residency_freeze_lcd_exemption));
    }

    private WakePolicy collectWakeSilently() throws InvalidFormException {
        return collectWake(false);
    }

    private WakePolicy collectWake(boolean showErrors) throws InvalidFormException {
        WakeMode currentPacketMode = packetMode;
        WakeMode currentAlarmMode = alarmMode;
        DelayValidator validator = new DelayValidator(showErrors);
        long packetCooldown = validator.read(
                R.id.residency_packet_cooldown_layout,
                R.id.residency_packet_cooldown_value,
                currentPacketMode == WakeMode.THROTTLE);
        long alarmCooldown = validator.read(
                R.id.residency_alarm_cooldown_layout,
                R.id.residency_alarm_cooldown_value,
                currentAlarmMode == WakeMode.THROTTLE);
        validator.throwIfInvalid();
        WakeChannelPolicy packet = new WakeChannelPolicy(currentPacketMode, packetCooldown);
        WakeChannelPolicy alarm = new WakeChannelPolicy(currentAlarmMode, alarmCooldown);
        EnumSet<WakeSource> blocked = preserveUnmanagedWakeSources(
                draft.customWakePolicy().blockedSources());
        addIfChecked(blocked, R.id.residency_wake_async, WakeSource.ASYNC_BINDER);
        addIfChecked(blocked, R.id.residency_wake_transaction, WakeSource.TRANSACTION_BINDER);
        addIfChecked(blocked, R.id.residency_wake_signal, WakeSource.SIGNAL);
        addIfChecked(blocked, R.id.residency_wake_service, WakeSource.SERVICE);
        addIfChecked(blocked, R.id.residency_wake_broadcast, WakeSource.BROADCAST);
        addIfChecked(blocked, R.id.residency_wake_job, WakeSource.JOB_SYNC);
        addIfChecked(blocked, R.id.residency_wake_wakelock, WakeSource.WAKE_LOCK);
        addIfChecked(blocked, R.id.residency_wake_audio, WakeSource.AUDIO_MEDIA);
        addIfChecked(blocked, R.id.residency_wake_connectivity, WakeSource.CONNECTIVITY);
        return new WakePolicy(packet, alarm, blocked);
    }

    private ResourcePolicy collectResources() {
        EnumSet<ResourceType> resources = EnumSet.noneOf(ResourceType.class);
        addIfChecked(resources, R.id.residency_resource_service, ResourceType.SERVICE);
        addIfChecked(resources, R.id.residency_resource_broadcast, ResourceType.BROADCAST);
        addIfChecked(resources, R.id.residency_resource_job, ResourceType.JOB);
        addIfChecked(resources, R.id.residency_resource_sensor, ResourceType.SENSOR);
        addIfChecked(resources, R.id.residency_resource_binder, ResourceType.BINDER);
        addIfChecked(resources, R.id.residency_resource_alarm, ResourceType.ALARM);
        addIfChecked(resources, R.id.residency_resource_wakelock, ResourceType.WAKE_LOCK);
        addIfChecked(resources, R.id.residency_resource_gps, ResourceType.GPS);
        addIfChecked(resources, R.id.residency_resource_audio, ResourceType.AUDIO);
        addIfChecked(resources, R.id.residency_resource_bluetooth, ResourceType.BLUETOOTH_SCAN);
        return new ResourcePolicy(isChecked(R.id.residency_resource_network), resources);
    }

    private RefreezePolicy collectRefreezeSilently() throws InvalidFormException {
        return collectRefreeze(false);
    }

    private RefreezePolicy collectRefreeze(boolean showErrors) throws InvalidFormException {
        RefreezeMode mode = readRefreezeMode();
        boolean required = mode == RefreezeMode.AFTER_WAKE;
        DelayValidator validator = new DelayValidator(showErrors);
        long defaultMs = validator.read(R.id.residency_refreeze_default_layout,
                R.id.residency_refreeze_default_value, required);
        long packetMs = validator.read(R.id.residency_refreeze_packet_layout,
                R.id.residency_refreeze_packet_value, required);
        long alarmMs = validator.read(R.id.residency_refreeze_alarm_layout,
                R.id.residency_refreeze_alarm_value, required);
        long binderMs = validator.read(R.id.residency_refreeze_binder_layout,
                R.id.residency_refreeze_binder_value, required);
        long serviceMs = validator.read(R.id.residency_refreeze_service_layout,
                R.id.residency_refreeze_service_value, required);
        long broadcastMs = validator.read(R.id.residency_refreeze_broadcast_layout,
                R.id.residency_refreeze_broadcast_value, required);
        long jobMs = validator.read(R.id.residency_refreeze_job_layout,
                R.id.residency_refreeze_job_value, required);
        validator.throwIfInvalid();
        return new RefreezePolicy(
                mode, defaultMs, packetMs, alarmMs, binderMs, serviceMs, broadcastMs, jobMs);
    }

    private void updateFreezeControlState() {
        boolean exempt = isChecked(R.id.residency_freeze_full_exemption);
        View subControls = findViewById(R.id.residency_freeze_sub_controls);
        if (subControls != null) {
            subControls.setVisibility(exempt ? View.GONE : View.VISIBLE);
        }
        int[] controlled = {
            R.id.residency_freeze_normal,
            R.id.residency_freeze_fast,
            R.id.residency_freeze_super,
            R.id.residency_freeze_preload,
            R.id.residency_freeze_custom_timing,
            R.id.residency_freeze_lcd_exemption
        };
        for (int id : controlled) findViewById(id).setEnabled(!exempt);
        boolean timing = !exempt && isChecked(R.id.residency_freeze_custom_timing);
        findViewById(R.id.residency_freeze_timing_fields).setVisibility(
                timing ? View.VISIBLE : View.GONE);
        applyHookAvailability();
    }

    private void updateWakeCooldownVisibility() {
        findViewById(R.id.residency_packet_cooldown_layout).setVisibility(
                packetMode == WakeMode.THROTTLE ? View.VISIBLE : View.GONE);
        findViewById(R.id.residency_alarm_cooldown_layout).setVisibility(
                alarmMode == WakeMode.THROTTLE ? View.VISIBLE : View.GONE);
    }

    private void applyHookAvailability() {
        if (section == null) return;
        boolean partial;
        switch (section) {
            case KILL:
                partial = applyKillAvailability();
                break;
            case FREEZE:
                partial = applyFreezeAvailability();
                break;
            case WAKE:
                partial = applyWakeAvailability();
                break;
            case RESOURCE:
                partial = applyResourceAvailability();
                break;
            case REFREEZE:
                partial = applyRefreezeAvailability();
                break;
            default:
                throw new AssertionError(section);
        }
        findViewById(R.id.residency_detail_support_notice).setVisibility(
                partial ? View.VISIBLE : View.GONE);
    }

    private boolean applyKillAvailability() {
        boolean partial = false;
        partial |= setProtectionSwitchEnabled(
                R.id.residency_kill_power, HookTargetIds.OGUARD_KILL, true);
        partial |= setProtectionSwitchEnabled(
                R.id.residency_kill_force_stop, HookTargetIds.OGUARD_FORCE_STOP, true);
        partial |= setProtectionSwitchEnabled(
                R.id.residency_kill_periodic, HookTargetIds.ATHENA_PERIODIC, true);
        partial |= setProtectionSwitchEnabled(
                R.id.residency_kill_fast_clear, HookTargetIds.FAST_CLEAR_DISPATCH, true);
        partial |= setProtectionSwitchEnabled(
                R.id.residency_kill_tournament, HookTargetIds.TOURNAMENT, true);
        partial |= setProtectionSwitchEnabled(
                R.id.residency_kill_memory, HookTargetIds.MEMORY_GUARD_DISPATCH, true);
        partial |= setProtectionSwitchEnabled(
                R.id.residency_kill_grouped, HookTargetIds.OSENSE_GROUP_CLEAN, true);
        partial |= setProtectionSwitchEnabled(
                R.id.residency_kill_process, HookTargetIds.OSENSE_PROCESS_KILL, true);
        return partial;
    }

    private boolean applyFreezeAvailability() {
        boolean exempt = isChecked(R.id.residency_freeze_full_exemption);
        boolean timing = !exempt && isChecked(R.id.residency_freeze_custom_timing);
        boolean hansFreezeUnavailable = isHookUnavailable(HookTargetIds.HANS_FREEZE_DISPATCH);
        boolean normalOrFullUnavailable = isNormalFreezeUnavailable(hookStatus);
        boolean rToMUnavailable = isHookUnavailable(HookTargetIds.HANS_R_TO_M_TIMING);
        boolean mToFUnavailable = isHookUnavailable(HookTargetIds.HANS_M_TO_F_TIMING);
        boolean partial = false;

        setSwitchEnabledForAvailability(
                R.id.residency_freeze_normal,
                !exempt,
                normalOrFullUnavailable,
                true);
        partial |= normalOrFullUnavailable;
        partial |= setProtectionSwitchEnabled(
                R.id.residency_freeze_fast,
                HookTargetIds.HANS_FAST_FREEZE_DISPATCH,
                !exempt);
        setSwitchEnabledForAvailability(
                R.id.residency_freeze_super,
                !exempt,
                hansFreezeUnavailable,
                true);
        partial |= hansFreezeUnavailable;
        setSwitchEnabledForAvailability(
                R.id.residency_freeze_preload,
                !exempt,
                hansFreezeUnavailable,
                true);
        partial |= hansFreezeUnavailable;
        setSwitchEnabledForAvailability(
                R.id.residency_freeze_full_exemption,
                true,
                normalOrFullUnavailable,
                true);
        boolean timingUnavailable = rToMUnavailable || mToFUnavailable;
        setSwitchEnabledForAvailability(
                R.id.residency_freeze_custom_timing,
                !exempt,
                timingUnavailable,
                true);
        setEnabledRecursively(
                findViewById(R.id.residency_freeze_prepare_layout),
                timing && !rToMUnavailable);
        setEnabledRecursively(
                findViewById(R.id.residency_freeze_execute_layout),
                timing && !mToFUnavailable);
        partial |= rToMUnavailable || mToFUnavailable;
        partial |= setProtectionSwitchEnabled(
                R.id.residency_freeze_lcd_exemption,
                HookTargetIds.HANS_LCD_ON_EXEMPTION,
                !exempt);
        return partial;
    }

    /** Normal/full freeze blocking works if either ColorOS HANS or AOSP native freezer is available. */
    static boolean isNormalFreezeUnavailable(HookStatusViewModel.State status) {
        return status != null
                && status.isExplicitlyUnavailable(HookTargetIds.HANS_FREEZE_DISPATCH)
                && status.isExplicitlyUnavailable(HookTargetIds.ANDROID_FREEZE);
    }

    private boolean applyWakeAvailability() {
        boolean partial = false;
        partial |= setWakeChannelEnabled(true, HookTargetIds.HANS_WAKE_DISPATCH);
        partial |= setHookEnabled(
                R.id.residency_packet_cooldown_layout,
                HookTargetIds.HANS_WAKE_DISPATCH,
                true);
        partial |= setWakeChannelEnabled(false, HookTargetIds.ALARM_WAKE_DELIVERY);
        partial |= setHookEnabled(
                R.id.residency_alarm_cooldown_layout,
                HookTargetIds.ALARM_WAKE_DELIVERY,
                true);
        int[] sourceControls = {
            R.id.residency_wake_async,
            R.id.residency_wake_transaction,
            R.id.residency_wake_signal,
            R.id.residency_wake_service,
            R.id.residency_wake_broadcast,
            R.id.residency_wake_job,
            R.id.residency_wake_wakelock,
            R.id.residency_wake_audio,
            R.id.residency_wake_connectivity
        };
        for (int id : sourceControls) {
            partial |= setProtectionSwitchEnabled(
                    id, HookTargetIds.HANS_WAKE_DISPATCH, true);
        }
        return partial;
    }

    private boolean applyResourceAvailability() {
        int[] controls = {
            R.id.residency_resource_network,
            R.id.residency_resource_service,
            R.id.residency_resource_broadcast,
            R.id.residency_resource_job,
            R.id.residency_resource_sensor,
            R.id.residency_resource_binder,
            R.id.residency_resource_alarm,
            R.id.residency_resource_wakelock,
            R.id.residency_resource_gps,
            R.id.residency_resource_audio,
            R.id.residency_resource_bluetooth
        };
        boolean partial = false;
        for (int id : controls) {
            partial |= setProtectionSwitchEnabled(
                    id, HookTargetIds.HANS_RESOURCE_DISPATCH, true);
        }
        return partial;
    }

    private boolean applyRefreezeAvailability() {
        boolean unavailable = isHookUnavailable(HookTargetIds.HANS_M_TO_F_TIMING);
        RadioGroup group = findViewById(R.id.residency_refreeze_group);
        group.setEnabled(true);
        findViewById(R.id.residency_refreeze_system).setEnabled(true);
        findViewById(R.id.residency_refreeze_after_wake).setEnabled(!unavailable);
        findViewById(R.id.residency_refreeze_disabled).setEnabled(!unavailable);
        boolean afterWake = group.getCheckedRadioButtonId()
                == R.id.residency_refreeze_after_wake;
        setEnabledRecursively(
                findViewById(R.id.residency_refreeze_fields),
                afterWake && !unavailable);
        return unavailable;
    }

    private boolean setProtectionSwitchEnabled(
            int viewId, String hookTargetId, boolean baseEnabled) {
        return setHookSwitchEnabled(viewId, hookTargetId, baseEnabled, true);
    }

    private boolean setHookSwitchEnabled(
            int viewId,
            String hookTargetId,
            boolean baseEnabled,
            boolean activeWhenChecked) {
        boolean unavailable = isHookUnavailable(hookTargetId);
        setSwitchEnabledForAvailability(
                viewId, baseEnabled, unavailable, activeWhenChecked);
        return unavailable;
    }

    private void setSwitchEnabledForAvailability(
            int viewId,
            boolean baseEnabled,
            boolean unavailable,
            boolean activeWhenChecked) {
        MaterialSwitch switchView = findViewById(viewId);
        boolean protectionActive = activeWhenChecked
                ? switchView.isChecked() : !switchView.isChecked();
        switchView.setEnabled(isUnsupportedSwitchEditable(
                baseEnabled, unavailable, protectionActive));
    }

    static boolean isUnsupportedSwitchEditable(
            boolean baseEnabled, boolean unavailable, boolean protectionActive) {
        return baseEnabled && (!unavailable || protectionActive);
    }

    private boolean setWakeChannelEnabled(boolean packet, String hookTargetId) {
        boolean unavailable = isHookUnavailable(hookTargetId);
        TextInputLayout layout = packet ? packetSelectorLayout : alarmSelectorLayout;
        CenteredDropdownTextView selector = packet ? packetSelector : alarmSelector;
        WakeMode mode = packet ? packetMode : alarmMode;
        boolean restrictToAllow = unavailable && mode != WakeMode.ALLOW;
        boolean editable = !unavailable || mode != WakeMode.ALLOW;
        boolean prevRestricted = packet ? packetRestrictedToAllow : alarmRestrictedToAllow;
        if (prevRestricted != restrictToAllow) {
            if (packet) packetRestrictedToAllow = restrictToAllow;
            else alarmRestrictedToAllow = restrictToAllow;
            ResidencyDropdowns.setItems(selector, restrictToAllow
                    ? new String[] { wakeChannelModes[0] }
                    : wakeChannelModes);
            selector.setText(wakeModeLabel(mode), false);
        }
        if (!editable) selector.dismissDropDown();
        layout.setEnabled(editable);
        selector.setEnabled(editable);
        return unavailable;
    }

    private boolean setHookEnabled(int viewId, String hookTargetId, boolean baseEnabled) {
        boolean unavailable = isHookUnavailable(hookTargetId);
        setEnabledRecursively(findViewById(viewId), baseEnabled && !unavailable);
        return unavailable;
    }

    private boolean isHookUnavailable(String hookTargetId) {
        return hookStatus != null
                && hookStatus.isExplicitlyUnavailable(hookTargetId);
    }

    private static void setEnabledRecursively(View view, boolean enabled) {
        if (view == null) return;
        view.setEnabled(enabled);
        if (!(view instanceof ViewGroup)) return;
        ViewGroup group = (ViewGroup) view;
        for (int index = 0; index < group.getChildCount(); index++) {
            setEnabledRecursively(group.getChildAt(index), enabled);
        }
    }

    private void fillDefaultFreezeDelaysIfBlank() {
        setDelayIfBlank(R.id.residency_freeze_prepare_value, DEFAULT_FREEZE_DELAY_MS);
        setDelayIfBlank(R.id.residency_freeze_execute_value, DEFAULT_FREEZE_DELAY_MS);
    }

    private void fillDefaultRefreezeDelaysIfBlank() {
        RefreezePolicy defaults = ResidencySectionPresets.refreezePolicy(
                ResidencySectionPresets.RefreezePreset.AFTER_WAKE);
        setDelayIfBlank(R.id.residency_refreeze_default_value, defaults.defaultDelayMs());
        setDelayIfBlank(R.id.residency_refreeze_packet_value, defaults.packetDelayMs());
        setDelayIfBlank(R.id.residency_refreeze_alarm_value, defaults.alarmDelayMs());
        setDelayIfBlank(R.id.residency_refreeze_binder_value, defaults.binderDelayMs());
        setDelayIfBlank(R.id.residency_refreeze_service_value, defaults.serviceDelayMs());
        setDelayIfBlank(R.id.residency_refreeze_broadcast_value, defaults.broadcastDelayMs());
        setDelayIfBlank(R.id.residency_refreeze_job_value, defaults.jobDelayMs());
    }

    private final class DelayValidator {
        private final boolean showErrors;
        private boolean invalid;
        private TextInputEditText firstInvalidField;

        DelayValidator(boolean showErrors) {
            this.showErrors = showErrors;
        }

        long read(int layoutId, int valueId, boolean required) {
            TextInputLayout layout = findViewById(layoutId);
            TextInputEditText input = findViewById(valueId);
            if (showErrors) layout.setError(null);
            try {
                return ResidencyPolicyFormValidator.parseSecondsWhenActive(
                        input.getText() == null ? "" : input.getText().toString(), required);
            } catch (ResidencyPolicyFormValidator.InputException exception) {
                invalid = true;
                if (showErrors) {
                    int error = exception.failure()
                            == ResidencyPolicyFormValidator.InputFailure.REQUIRED
                            ? R.string.residency_input_required
                            : exception.failure()
                                    == ResidencyPolicyFormValidator.InputFailure.NOT_A_NUMBER
                                    ? R.string.residency_input_number
                                    : R.string.residency_input_range;
                    layout.setError(getString(error));
                    if (firstInvalidField == null) firstInvalidField = input;
                }
                return 0L;
            }
        }

        void throwIfInvalid() throws InvalidFormException {
            if (!invalid) return;
            if (showErrors && firstInvalidField != null) {
                firstInvalidField.requestFocus();
            }
            throw new InvalidFormException();
        }
    }

    static EnumSet<WakeSource> preserveUnmanagedWakeSources(Set<WakeSource> original) {
        EnumSet<WakeSource> preserved = EnumSet.noneOf(WakeSource.class);
        preserved.addAll(original);
        preserved.remove(WakeSource.ASYNC_BINDER);
        preserved.remove(WakeSource.TRANSACTION_BINDER);
        preserved.remove(WakeSource.SIGNAL);
        preserved.remove(WakeSource.SERVICE);
        preserved.remove(WakeSource.BROADCAST);
        preserved.remove(WakeSource.JOB_SYNC);
        preserved.remove(WakeSource.WAKE_LOCK);
        preserved.remove(WakeSource.AUDIO_MEDIA);
        preserved.remove(WakeSource.CONNECTIVITY);
        return preserved;
    }

    private void selectWakeChannelMode(boolean packet, WakeMode mode) {
        setWakeMode(packet, mode);
        if (mode == WakeMode.THROTTLE) {
            setDelayIfBlank(
                    packet ? R.id.residency_packet_cooldown_value
                            : R.id.residency_alarm_cooldown_value,
                    packet ? DEFAULT_PACKET_COOLDOWN_MS : DEFAULT_ALARM_COOLDOWN_MS);
        }
        updateWakeCooldownVisibility();
        applyHookAvailability();
        syncPresetSelection();
    }

    private void setWakeMode(boolean packet, WakeMode mode) {
        if (packet) {
            packetMode = mode;
            packetSelector.setText(wakeModeLabel(mode), false);
        } else {
            alarmMode = mode;
            alarmSelector.setText(wakeModeLabel(mode), false);
        }
    }

    private String wakeModeLabel(WakeMode mode) {
        if (mode == WakeMode.THROTTLE) return wakeChannelModes[1];
        if (mode == WakeMode.BLOCK) return wakeChannelModes[2];
        return wakeChannelModes[0];
    }

    private static WakeMode wakeModeFromIndex(int index, boolean restrictedToAllow) {
        if (restrictedToAllow || index == 0) return WakeMode.ALLOW;
        if (index == 1) return WakeMode.THROTTLE;
        if (index == 2) return WakeMode.BLOCK;
        return WakeMode.ALLOW;
    }

    private RefreezeMode readRefreezeMode() {
        int checked = ((RadioGroup) findViewById(R.id.residency_refreeze_group))
                .getCheckedRadioButtonId();
        if (checked == R.id.residency_refreeze_after_wake) return RefreezeMode.AFTER_WAKE;
        if (checked == R.id.residency_refreeze_disabled) return RefreezeMode.DISABLED;
        return RefreezeMode.SYSTEM;
    }

    private void setChecked(int id, boolean checked) {
        ((MaterialSwitch) findViewById(id)).setChecked(checked);
    }

    private boolean isChecked(int id) {
        return ((MaterialSwitch) findViewById(id)).isChecked();
    }

    private void setDelay(int id, long milliseconds) {
        ((TextInputEditText) findViewById(id)).setText(formatSeconds(milliseconds));
    }

    private void setDelayIfBlank(int id, long milliseconds) {
        TextInputEditText input = findViewById(id);
        if (input.getText() == null || input.getText().length() == 0) {
            input.setText(formatSeconds(milliseconds));
        }
    }

    static String formatSeconds(long milliseconds) {
        return milliseconds == 0L ? "" : java.math.BigDecimal.valueOf(milliseconds, 3)
                .stripTrailingZeros()
                .toPlainString();
    }

    private <T extends Enum<T>> void addIfChecked(Set<T> set, int id, T value) {
        if (isChecked(id)) set.add(value);
    }

    private static final class InvalidFormException extends Exception {}
}
