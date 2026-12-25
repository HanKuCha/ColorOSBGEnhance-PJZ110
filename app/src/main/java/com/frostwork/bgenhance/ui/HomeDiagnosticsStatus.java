package com.frostwork.bgenhance.ui;

import com.frostwork.bgenhance.BridgeContract;
import com.frostwork.bgenhance.DiagnosticsTargetIds;
import com.frostwork.bgenhance.HookTargetIds;
import com.frostwork.bgenhance.ModuleRuntimeStatus;
import com.frostwork.bgenhance.R;
import com.frostwork.bgenhance.diagnostics.DiagnosticsHookState;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/** Maps current-boot diagnostics rows to the compact status shown on the home page. */
final class HomeDiagnosticsStatus {
    enum Activation { ACTIVE, PARTIAL, INACTIVE }

    enum HeadlineState { ACTIVE, SYNCING, RESTART_REQUIRED, PARTIAL, INACTIVE }

    private enum IdentityStatus { READY, PENDING, FAILED, MISSING }

    private static final Set<String> PRIMARY_HOOKS = Set.of(
            HookTargetIds.ATHENA_PERIODIC,
            HookTargetIds.OGUARD_KILL,
            HookTargetIds.OGUARD_FORCE_STOP);

    final Activation activation;
    final int installedPrimaryHooks;
    final boolean systemProcessReady;
    final boolean systemConfigSynced;
    final boolean systemConfigError;
    final boolean systemIdentityReady;
    final boolean systemIdentityError;
    final boolean enabledOptionalHooksReady;
    private final Set<String> unavailablePrimaryHooks;
    private final Set<String> notApplicableHooks;

    private HomeDiagnosticsStatus(
            Activation activation,
            int installedPrimaryHooks,
            boolean systemProcessReady,
            boolean systemConfigSynced,
            boolean systemConfigError,
            boolean systemIdentityReady,
            boolean systemIdentityError,
            boolean enabledOptionalHooksReady,
            Set<String> unavailablePrimaryHooks,
            Set<String> notApplicableHooks) {
        this.activation = activation;
        this.installedPrimaryHooks = installedPrimaryHooks;
        this.systemProcessReady = systemProcessReady;
        this.systemConfigSynced = systemConfigSynced;
        this.systemConfigError = systemConfigError;
        this.systemIdentityReady = systemIdentityReady;
        this.systemIdentityError = systemIdentityError;
        this.enabledOptionalHooksReady = enabledOptionalHooksReady;
        this.unavailablePrimaryHooks = Collections.unmodifiableSet(
                new HashSet<>(unavailablePrimaryHooks));
        this.notApplicableHooks = Collections.unmodifiableSet(
                new HashSet<>(notApplicableHooks));
    }

    static HomeDiagnosticsStatus evaluate(
            List<DiagnosticsHookState> rows,
            String currentBootId,
            int localConfigRevision,
            int localModuleVersionCode) {
        return evaluate(rows, currentBootId, localConfigRevision, -1L,
                localModuleVersionCode);
    }

    static HomeDiagnosticsStatus evaluate(
            List<DiagnosticsHookState> rows,
            String currentBootId,
            int localConfigRevision,
            long localPolicyRevision,
            int localModuleVersionCode) {
        return evaluate(
                rows,
                currentBootId,
                localConfigRevision,
                localPolicyRevision,
                localModuleVersionCode,
                Collections.emptySet());
    }

    static HomeDiagnosticsStatus evaluate(
            List<DiagnosticsHookState> rows,
            String currentBootId,
            int localConfigRevision,
            long localPolicyRevision,
            int localModuleVersionCode,
            Set<String> enabledHookTargets) {
        boolean hasCurrentRows = false;
        boolean systemReady = false;
        boolean systemSynced = false;
        boolean systemConfigError = false;
        IdentityStatus systemIdentity = IdentityStatus.MISSING;
        Set<String> installedHooks = new HashSet<>();
        Set<String> unavailableHooks = new HashSet<>();
        Set<String> notApplicableHooks = new HashSet<>();
        Set<String> enabledOptionalHooks = enabledOptionalHooks(enabledHookTargets);

        if (rows != null && currentBootId != null && !currentBootId.isEmpty()) {
            for (DiagnosticsHookState row : rows) {
                if (row == null || !currentBootId.equals(row.bootId)) continue;
                if (!BridgeContract.PROCESS_SYSTEM_SERVER.equals(row.processId)) continue;
                hasCurrentRows = true;
                if (DiagnosticsTargetIds.RUNTIME_PROCESS.equals(row.hookTargetId)) {
                    boolean ready = ModuleRuntimeStatus.isCurrentVersion(
                            row.installStatus, localModuleVersionCode);
                    systemReady |= ready;
                } else if (DiagnosticsTargetIds.RUNTIME_CONFIG.equals(row.hookTargetId)) {
                    String installStatus = safe(row.installStatus);
                    boolean synced = installStatus.startsWith("CONFIG_READY")
                            && row.configRevision >= localConfigRevision;
                    boolean failed = installStatus.startsWith("CONFIG_ERROR");
                    systemSynced |= synced;
                    systemConfigError |= failed;
                } else if (DiagnosticsTargetIds.RUNTIME_IDENTITY.equals(row.hookTargetId)) {
                    systemIdentity = identityStatus(
                            row, localConfigRevision, localPolicyRevision);
                } else if (HookTargetIds.all().contains(row.hookTargetId)) {
                    String expectedProcessId = HookTargetIds.expectedProcessId(row.hookTargetId);
                    if (!expectedProcessId.isEmpty()
                            && !expectedProcessId.equals(row.processId)) {
                        continue;
                    }
                    String installStatus = safe(row.installStatus);
                    if (installStatus.startsWith("INSTALLED")) {
                        installedHooks.add(row.hookTargetId);
                    } else if (installStatus.startsWith("FAILED")
                            || installStatus.startsWith("UNSUPPORTED")) {
                        unavailableHooks.add(row.hookTargetId);
                    } else if (installStatus.startsWith("NOT_APPLICABLE")) {
                        notApplicableHooks.add(row.hookTargetId);
                    }
                }
            }
        }
        unavailableHooks.removeAll(installedHooks);
        notApplicableHooks.removeAll(installedHooks);
        notApplicableHooks.removeAll(unavailableHooks);
        Set<String> unavailablePrimaryHooks = new HashSet<>(unavailableHooks);
        unavailablePrimaryHooks.retainAll(PRIMARY_HOOKS);
        boolean optionalHooksReady = true;
        for (String target : enabledOptionalHooks) {
            if (!installedHooks.contains(target) && !notApplicableHooks.contains(target)) {
                optionalHooksReady = false;
                break;
            }
        }

        Activation activation;
        if (systemReady
                && systemSynced
                && !systemConfigError
                && systemIdentity == IdentityStatus.READY
                && installedHooks.containsAll(PRIMARY_HOOKS)
                && optionalHooksReady) {
            activation = Activation.ACTIVE;
        } else if (hasCurrentRows) {
            activation = Activation.PARTIAL;
        } else {
            activation = Activation.INACTIVE;
        }
        return new HomeDiagnosticsStatus(
                activation,
                installedPrimaryHookCount(installedHooks),
                systemReady,
                systemSynced,
                systemConfigError,
                systemIdentity == IdentityStatus.READY,
                systemIdentity == IdentityStatus.FAILED,
                optionalHooksReady,
                unavailablePrimaryHooks,
                notApplicableHooks);
    }

    boolean isHookNotApplicable(String hookTargetId) {
        return hookTargetId != null && notApplicableHooks.contains(hookTargetId);
    }

    HeadlineState headlineState(
            boolean serviceConnected,
            boolean localConfigSynced,
            boolean localConfigError) {
        if (activation == Activation.INACTIVE) return HeadlineState.INACTIVE;
        if (hasConfigError()
                || localConfigError
                || hasIdentityError()
                || hasExplicitlyUnavailablePrimaryHook()) {
            return HeadlineState.PARTIAL;
        }
        if (!systemProcessReady) return HeadlineState.RESTART_REQUIRED;
        if (installedPrimaryHooks < PRIMARY_HOOKS.size() || !enabledOptionalHooksReady) {
            return HeadlineState.PARTIAL;
        }
        if (!systemIdentityReady
                || !serviceConnected
                || !localConfigSynced
                || !systemConfigSynced) {
            return HeadlineState.SYNCING;
        }
        return HeadlineState.ACTIVE;
    }

    boolean hasConfigError() {
        return systemConfigError;
    }

    boolean hasIdentityError() {
        return systemIdentityError;
    }

    boolean isPrimaryHookExplicitlyUnavailable(String hookTargetId) {
        return unavailablePrimaryHooks.contains(hookTargetId);
    }

    boolean hasExplicitlyUnavailablePrimaryHook() {
        return !unavailablePrimaryHooks.isEmpty();
    }

    int effectNotice(
            boolean serviceConnected,
            boolean localConfigSynced,
            boolean localConfigError) {
        if (hasConfigError()) return R.string.effect_config_error;
        if (localConfigError) return R.string.effect_config_error;
        if (hasIdentityError()) return R.string.effect_identity_error;
        if (hasExplicitlyUnavailablePrimaryHook()) {
            return R.string.effect_primary_hook_unavailable;
        }
        if (!systemProcessReady) {
            return R.string.effect_restart_required;
        }
        if (!systemIdentityReady) {
            return R.string.effect_identity_pending;
        }
        if (installedPrimaryHooks < PRIMARY_HOOKS.size()) {
            return R.string.effect_primary_hook_unavailable;
        }
        if (!enabledOptionalHooksReady) return R.string.effect_optional_hook_unavailable;
        if (!serviceConnected) return R.string.effect_config_service_waiting;
        if (!localConfigSynced || !systemConfigSynced) {
            return R.string.effect_config_pending;
        }
        return 0;
    }

    private static String safe(String value) {
        return value == null ? "" : value;
    }

    private static Set<String> enabledOptionalHooks(Set<String> requested) {
        if (requested == null || requested.isEmpty()) return Collections.emptySet();
        Set<String> result = new HashSet<>();
        for (String hookTargetId : requested) {
            if (hookTargetId != null
                    && HookTargetIds.all().contains(hookTargetId)
                    && !PRIMARY_HOOKS.contains(hookTargetId)
                    && !HookTargetIds.DIAGNOSTICS_BRIDGE_STARTUP.equals(hookTargetId)) {
                result.add(hookTargetId);
            }
        }
        return result;
    }

    private static int installedPrimaryHookCount(Set<String> installedHooks) {
        int count = 0;
        for (String hookTargetId : PRIMARY_HOOKS) {
            if (installedHooks.contains(hookTargetId)) count++;
        }
        return count;
    }

    private static IdentityStatus identityStatus(
            DiagnosticsHookState row,
            int localConfigRevision,
            long localPolicyRevision) {
        String value = safe(row.installStatus);
        if (value.startsWith("FAILED")) return IdentityStatus.FAILED;
        if (value.startsWith("IDENTITY_READY")
                && row.configRevision >= localConfigRevision
                && revisionAtLeast(row.policyRevision, localPolicyRevision)) {
            return IdentityStatus.READY;
        }
        return IdentityStatus.PENDING;
    }

    private static boolean revisionAtLeast(int reported, long local) {
        return local < 0L || reported >= Math.min(local, Integer.MAX_VALUE);
    }
}
