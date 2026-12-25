package com.frostwork.bgenhance.ui.residency;

import com.frostwork.bgenhance.BridgeContract;
import com.frostwork.bgenhance.BuildConfig;
import com.frostwork.bgenhance.HookTargetIds;
import com.frostwork.bgenhance.R;
import com.frostwork.bgenhance.ui.HookStatusViewModel;
import java.util.Collections;
import java.util.Set;

/** Maps current Hook and configuration state to the save-effect notice. */
final class ResidencyApplyStatus {
    enum Tone { INFO, WARNING, ERROR, SUCCESS }

    private ResidencyApplyStatus() {}

    static int message(
            HookStatusViewModel.State state,
            boolean serviceConnected,
            boolean localConfigError,
            int localConfigRevision,
            boolean masterEnabled,
            boolean residencyEnabled,
            Set<String> requiredHooks) {
        return message(state, serviceConnected, localConfigError, localConfigRevision,
                -1L, masterEnabled, residencyEnabled, requiredHooks);
    }

    static int message(
            HookStatusViewModel.State state,
            boolean serviceConnected,
            boolean localConfigError,
            int localConfigRevision,
            long localPolicyRevision,
            boolean masterEnabled,
            boolean residencyEnabled,
            Set<String> requiredHooks) {
        if (state == null
                || state.status() == HookStatusViewModel.Status.IDLE
                || state.status() == HookStatusViewModel.Status.LOADING) {
            return R.string.status_checking_summary;
        }
        if (state.status() != HookStatusViewModel.Status.READY) {
            return R.string.effect_runtime_unavailable;
        }
        if (state.hasConfigError(BridgeContract.PROCESS_SYSTEM_SERVER)
                || localConfigError) {
            return R.string.residency_apply_config_error;
        }

        boolean anySystemReport = state.hasProcessReport(
                BridgeContract.PROCESS_SYSTEM_SERVER);
        boolean systemReported = state.hasCurrentProcess(
                BridgeContract.PROCESS_SYSTEM_SERVER, BuildConfig.VERSION_CODE);
        if (!serviceConnected && !anySystemReport) {
            return R.string.residency_apply_after_activation;
        }
        if (!systemReported) {
            return R.string.residency_apply_after_restart;
        }
        HookStatusViewModel.Identity systemIdentity = state.identity(
                BridgeContract.PROCESS_SYSTEM_SERVER,
                localConfigRevision,
                localPolicyRevision);
        if (systemIdentity == HookStatusViewModel.Identity.FAILED) {
            return R.string.residency_apply_identity_error;
        }
        if (!serviceConnected) {
            return R.string.residency_apply_sync_unavailable;
        }
        Set<String> requested = requiredHooks == null
                ? Collections.emptySet() : requiredHooks;
        for (String hookTargetId : requested) {
            if (!HookTargetIds.all().contains(hookTargetId)) continue;
            if (!state.isInstalledOrNotApplicable(hookTargetId)) {
                return R.string.residency_apply_partial;
            }
        }
        if (state.configRevision(BridgeContract.PROCESS_SYSTEM_SERVER) < localConfigRevision) {
            return R.string.residency_apply_sync_pending;
        }
        if (systemIdentity != HookStatusViewModel.Identity.READY) {
            return R.string.residency_apply_identity_pending;
        }
        if (!masterEnabled) return R.string.residency_apply_master_disabled;
        if (!residencyEnabled) return R.string.residency_apply_disabled;
        return R.string.residency_apply_without_restart;
    }

    static Tone tone(int messageRes) {
        if (messageRes == R.string.residency_apply_without_restart) return Tone.SUCCESS;
        if (messageRes == R.string.residency_apply_config_error
                || messageRes == R.string.residency_apply_identity_error
                || messageRes == R.string.effect_runtime_unavailable) {
            return Tone.ERROR;
        }
        if (messageRes == R.string.status_checking_summary
                || messageRes == R.string.residency_apply_master_disabled
                || messageRes == R.string.residency_apply_disabled) {
            return Tone.INFO;
        }
        return Tone.WARNING;
    }
}
