package com.frostwork.bgenhance.hooks.athena;

import com.frostwork.bgenhance.DiagnosticsResult;
import com.frostwork.bgenhance.FeatureHook;
import com.frostwork.bgenhance.FeatureIds;
import com.frostwork.bgenhance.HookDiagnostics;
import com.frostwork.bgenhance.HookEvent;
import com.frostwork.bgenhance.HookResidencyRuntime;
import com.frostwork.bgenhance.HookTargetIds;
import com.frostwork.bgenhance.HookUtils;
import com.frostwork.bgenhance.ModuleSettings;
import com.frostwork.bgenhance.ResidencyDecisionReporter;
import com.frostwork.bgenhance.hooks.athena.AthenaIdentityAdapter.ActionCodeResolution;
import com.frostwork.bgenhance.hooks.athena.AthenaIdentityAdapter.Identity;
import com.frostwork.bgenhance.hooks.athena.AthenaIdentityAdapter.IdentityResolution;
import com.frostwork.bgenhance.residency.decision.KillContext;
import com.frostwork.bgenhance.residency.decision.KillDecision;
import com.frostwork.bgenhance.residency.runtime.ResidencyTarget;
import io.github.libxposed.api.XposedInterface;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Objects;

/** Atomic per-application gate for Athena's six verified terminal paths. */
public final class AthenaTerminalGate {
    private static final int PERIODIC_APP_CODE = 321;
    private static final int PERIODIC_SYSTEM_CODE = 322;
    private static final int TOURNAMENT_CODE = 78;
    private static final int AI_BATTERY_CLEAR_CODE = 81;
    private static final int OVERSPEED_CODE = 4013;
    private static final int EXTERNAL_CLEAR_CODE_MIN = 500;
    private static final int EXTERNAL_CLEAR_CODE_MAX = 599;
    private static final int EXTERNAL_CLEAR_KEEP_TYPE = 6;

    private static final ActionProfile PERIODIC_APP = new ActionProfile(
            KillContext.Path.ATHENA_PERIODIC,
            FeatureIds.ATHENA_PERIODIC,
            HookTargetIds.ATHENA_PERIODIC,
            ModuleSettings.KEY_PERIODIC,
            PERIODIC_APP_CODE,
            "periodic_app");
    private static final ActionProfile PERIODIC_SYSTEM = new ActionProfile(
            KillContext.Path.ATHENA_PERIODIC,
            FeatureIds.ATHENA_PERIODIC,
            HookTargetIds.ATHENA_PERIODIC,
            ModuleSettings.KEY_PERIODIC,
            PERIODIC_SYSTEM_CODE,
            "periodic_system");
    private static final ActionProfile TOURNAMENT = new ActionProfile(
            KillContext.Path.TOURNAMENT,
            FeatureIds.TOURNAMENT,
            HookTargetIds.TOURNAMENT,
            ModuleSettings.KEY_TOURNAMENT,
            TOURNAMENT_CODE,
            "tournament");

    private final DecisionResolver decisionResolver;
    private final DiagnosticsRecorder diagnosticsRecorder;
    private final HookInstaller hookInstaller;
    private final AdapterPreparer adapterPreparer;
    private final MethodDeoptimizer methodDeoptimizer;
    private final AthenaSourceContext sourceContext;
    private final ThreadLocal<Integer> memoryGuardScopeDepth = new ThreadLocal<>();
    private volatile Activation activation;
    private volatile String resolvedProfileJson;
    private volatile boolean shutDown;
    private volatile boolean clearDispatchInstalled;
    private volatile boolean clearFilterInstalled;
    private volatile boolean aiBatteryClearPresent;
    private boolean installAttempted;
    private String installationStatus;

    public AthenaTerminalGate() {
        this((AthenaSourceContext) null);
    }

    public AthenaTerminalGate(AthenaSourceContext sourceContext) {
        this(
                AthenaTerminalGate::decide,
                new DefaultDiagnosticsRecorder(),
                AthenaTerminalGate::installHook,
                AthenaIdentityAdapter::prepare,
                HookUtils::deoptimize,
                sourceContext);
    }

    AthenaTerminalGate(
            DecisionResolver decisionResolver,
            DiagnosticsRecorder diagnosticsRecorder,
            HookInstaller hookInstaller,
            AdapterPreparer adapterPreparer,
            MethodDeoptimizer methodDeoptimizer) {
        this(
                decisionResolver,
                diagnosticsRecorder,
                hookInstaller,
                adapterPreparer,
                methodDeoptimizer,
                null);
    }

    AthenaTerminalGate(
            DecisionResolver decisionResolver,
            DiagnosticsRecorder diagnosticsRecorder,
            HookInstaller hookInstaller,
            AdapterPreparer adapterPreparer,
            MethodDeoptimizer methodDeoptimizer,
            AthenaSourceContext sourceContext) {
        this.decisionResolver = Objects.requireNonNull(
                decisionResolver, "decisionResolver");
        this.diagnosticsRecorder = Objects.requireNonNull(
                diagnosticsRecorder, "diagnosticsRecorder");
        this.hookInstaller = Objects.requireNonNull(hookInstaller, "hookInstaller");
        this.adapterPreparer = Objects.requireNonNull(adapterPreparer, "adapterPreparer");
        this.methodDeoptimizer = Objects.requireNonNull(
                methodDeoptimizer, "methodDeoptimizer");
        this.sourceContext = sourceContext;
    }

    AthenaTerminalGate(
            DecisionResolver decisionResolver,
            DiagnosticsRecorder diagnosticsRecorder,
            AthenaIdentityAdapter.Prepared adapter,
            boolean active) {
        this(
                decisionResolver,
                diagnosticsRecorder,
                AthenaTerminalGate::installHook,
                AthenaIdentityAdapter::prepare,
                method -> true,
                null);
        this.activation = new Activation(
                Objects.requireNonNull(adapter, "adapter"), active);
    }

    public static List<FeatureHook> featureHooks() {
        return featureHooks(null);
    }

    public static List<FeatureHook> featureHooks(AthenaSourceContext sourceContext) {
        return new AthenaTerminalGate(sourceContext).targetHooks();
    }

    public List<FeatureHook> targetHooks() {
        return Collections.unmodifiableList(Arrays.asList(
                new TargetHook(this, HookTargetIds.ATHENA_PERIODIC,
                        ModuleSettings.KEY_PERIODIC, false),
                new TargetHook(this, HookTargetIds.ATHENA_ONEKEY_BG,
                        ModuleSettings.KEY_ATHENA_ONEKEY_BG, true),
                new TargetHook(this, HookTargetIds.ATHENA_DEEP_CLEAR,
                        ModuleSettings.KEY_ATHENA_DEEP_CLEAR, true),
                new TargetHook(this, HookTargetIds.ATHENA_AI_BATTERY_CLEAR,
                        ModuleSettings.KEY_ATHENA_AI_BATTERY_CLEAR, true),
                new TargetHook(this, HookTargetIds.ATHENA_EXTERNAL_CLEAR,
                        ModuleSettings.KEY_ATHENA_EXTERNAL_CLEAR, true),
                new TargetHook(this, HookTargetIds.FAST_CLEAR_DISPATCH, "", false),
                new TargetHook(this, HookTargetIds.TOURNAMENT,
                        ModuleSettings.KEY_TOURNAMENT, false),
                new TargetHook(this, HookTargetIds.MEMORY_GUARD_DISPATCH, "", false)));
    }

    synchronized String statusForTarget(String hookTargetId, ClassLoader loader) {
        String coreStatus = install(loader);
        if (coreStatus == null || !coreStatus.startsWith("INSTALLED")) {
            return coreStatus;
        }
        if (HookTargetIds.ATHENA_ONEKEY_BG.equals(hookTargetId)
                || HookTargetIds.ATHENA_DEEP_CLEAR.equals(hookTargetId)) {
            return clearDispatchInstalled
                    ? "INSTALLED:optional=clear_dispatch"
                    : HookTargetIds.STATUS_NOT_APPLICABLE_ROM_ABSENT;
        }
        if (HookTargetIds.ATHENA_AI_BATTERY_CLEAR.equals(hookTargetId)) {
            return (clearDispatchInstalled && aiBatteryClearPresent)
                    ? "INSTALLED:optional=ai_battery_clear"
                    : HookTargetIds.STATUS_NOT_APPLICABLE_ROM_ABSENT;
        }
        if (HookTargetIds.ATHENA_EXTERNAL_CLEAR.equals(hookTargetId)) {
            return clearFilterInstalled
                    ? "INSTALLED:optional=clear_filter"
                    : HookTargetIds.STATUS_NOT_APPLICABLE_ROM_ABSENT;
        }
        return coreStatus;
    }

    public String resolvedProfileJson() {
        return resolvedProfileJson;
    }

    public synchronized void shutdown() {
        shutDown = true;
        Activation current = activation;
        if (current != null) current.active = false;
        activation = null;
    }

    public synchronized String install(ClassLoader loader) {
        if (shutDown) return "FAILED_FAIL_OPEN:SHUTDOWN";
        if (installAttempted) return installationStatus;
        installAttempted = true;
        installationStatus = "FAILED_FAIL_OPEN:INSTALL_EXCEPTION";
        try {
            installationStatus = installFresh(loader);
        } catch (Throwable error) {
            installationStatus = "FAILED_FAIL_OPEN:INSTALL_EXCEPTION="
                    + error.getClass().getSimpleName();
        }
        return installationStatus;
    }

    private String installFresh(ClassLoader loader) {
        activation = null;
        resolvedProfileJson = null;
        clearDispatchInstalled = false;
        clearFilterInstalled = false;
        aiBatteryClearPresent = false;

        AthenaTerminalRuntime.CapabilityMatrix matrix =
                AthenaTerminalRuntime.inspect(loader, sourceContext);
        if (!matrix.allAvailable()) return unavailableStatus(matrix);

        AthenaIdentityAdapter.Preparation preparation = adapterPreparer.prepare(matrix);
        if (preparation == null || !preparation.isReady()) {
            return "FAILED_FAIL_OPEN:ACCESSOR_PREPARE="
                    + (preparation == null ? "NULL" : preparation.status().name());
        }

        ArrayList<Method> terminalMethods = new ArrayList<>();
        for (AthenaTerminalRuntime.Capability capability
                : AthenaTerminalRuntime.Capability.values()) {
            Method method = validatedMethod(matrix, capability);
            if (method == null) {
                return "FAILED_FAIL_OPEN:METHOD_UNAVAILABLE=" + capability.name();
            }
            terminalMethods.add(method);
        }

        List<AthenaTerminalRuntime.SharedMemoryCapability> sharedCapabilities =
                matrix.sharedMemoryCapabilities();
        ArrayList<Method> sharedMethods = new ArrayList<>(sharedCapabilities.size());
        for (AthenaTerminalRuntime.SharedMemoryCapability sharedCapability
                : sharedCapabilities) {
            Method method = validatedSharedMethod(matrix, sharedCapability);
            if (method == null) {
                return "FAILED_FAIL_OPEN:METHOD_UNAVAILABLE=" + sharedCapability.name();
            }
            sharedMethods.add(method);
        }

        List<AthenaTerminalRuntime.CallerEntry> callerEntries = matrix.callerEntries();
        if (callerEntries.isEmpty()) {
            return "FAILED_FAIL_OPEN:CALLER_UNAVAILABLE=NONE";
        }
        ArrayList<Method> callerMethods = new ArrayList<>(callerEntries.size());
        for (AthenaTerminalRuntime.CallerEntry callerEntry : callerEntries) {
            Method method = validatedCaller(callerEntry);
            if (method == null) {
                return "FAILED_FAIL_OPEN:CALLER_UNAVAILABLE=" + callerEntry.label();
            }
            callerMethods.add(method);
        }

        Activation candidate = new Activation(preparation.preparedOrNull(), false);
        activation = candidate;
        try {
            AthenaTerminalRuntime.Capability[] capabilities =
                    AthenaTerminalRuntime.Capability.values();
            for (int index = 0; index < capabilities.length; index++) {
                AthenaTerminalRuntime.Capability capability = capabilities[index];
                int count = hookInstaller.hookMatching(
                        terminalMethods.get(index).getDeclaringClass().getName(),
                        loader,
                        terminalMethods.get(index)::equals,
                        hookerFor(capability, candidate));
                if (count != 1) {
                    return "FAILED_FAIL_OPEN:PARTIAL=" + capability.name()
                            + ",count=" + count;
                }
            }
            for (int index = 0; index < sharedCapabilities.size(); index++) {
                AthenaTerminalRuntime.SharedMemoryCapability sharedCapability =
                        sharedCapabilities.get(index);
                Method sharedMethod = sharedMethods.get(index);
                int count = hookInstaller.hookMatching(
                        sharedMethod.getDeclaringClass().getName(),
                        loader,
                        sharedMethod::equals,
                        hookerFor(sharedCapability, candidate));
                if (count != 1) {
                    return "FAILED_FAIL_OPEN:PARTIAL=" + sharedCapability.name()
                            + ",count=" + count;
                }
            }
        } catch (LinkageError | RuntimeException error) {
            return "FAILED_FAIL_OPEN:INSTALL_EXCEPTION="
                    + error.getClass().getSimpleName();
        }

        for (int index = 0; index < callerEntries.size(); index++) {
            AthenaTerminalRuntime.CallerEntry callerEntry = callerEntries.get(index);
            try {
                if (!methodDeoptimizer.deoptimize(callerMethods.get(index))) {
                    return "FAILED_FAIL_OPEN:DEOPTIMIZE=" + callerEntry.label();
                }
            } catch (Throwable error) {
                return "FAILED_FAIL_OPEN:DEOPTIMIZATION=" + callerEntry.label();
            }
        }

        installOptionalCapabilities(loader, matrix, candidate);
        resolvedProfileJson = matrix.encodedProfileJsonOrNull();
        candidate.active = true;
        StringBuilder status = new StringBuilder("INSTALLED:");
        if (matrix.isDynamic()) {
            status.append("profile=").append(matrix.profileId()).append(',');
        }
        status.append("terminals=").append(terminalMethods.size())
                .append(",deopt=").append(callerMethods.size());
        if (!sharedMethods.isEmpty()) {
            status.append(",shared=").append(sharedMethods.size());
        }
        return status.toString();
    }

    private void installOptionalCapabilities(
            ClassLoader loader,
            AthenaTerminalRuntime.CapabilityMatrix matrix,
            Activation candidate) {
        aiBatteryClearPresent = matrix.isAiBatteryClearPresent();

        Method clearDispatch = validatedOptionalMethod(
                matrix, AthenaTerminalRuntime.OptionalCapability.CLEAR_ACTION_DISPATCH);
        if (clearDispatch != null) {
            try {
                int count = hookInstaller.hookMatching(
                        clearDispatch.getDeclaringClass().getName(),
                        loader,
                        clearDispatch::equals,
                        chain -> interceptClearDispatch(chain, candidate));
                clearDispatchInstalled = (count == 1);
            } catch (LinkageError | RuntimeException ignored) {
                clearDispatchInstalled = false;
            }
        }

        Method clearFilter = validatedOptionalMethod(
                matrix, AthenaTerminalRuntime.OptionalCapability.CLEAR_ACTION_FILTER);
        if (clearFilter != null) {
            try {
                int count = hookInstaller.hookMatching(
                        clearFilter.getDeclaringClass().getName(),
                        loader,
                        clearFilter::equals,
                        chain -> interceptClearFilter(chain, candidate));
                clearFilterInstalled = (count == 1);
            } catch (LinkageError | RuntimeException ignored) {
                clearFilterInstalled = false;
            }
        }

        Method overspeed = validatedOptionalMethod(
                matrix, AthenaTerminalRuntime.OptionalCapability.MEMORY_OVERSPEED);
        if (overspeed != null && candidate.adapter.hasOverspeedCandidateListAccessor()) {
            try {
                hookInstaller.hookMatching(
                        overspeed.getDeclaringClass().getName(),
                        loader,
                        overspeed::equals,
                        chain -> interceptMemoryOverspeed(chain, candidate));
            } catch (LinkageError | RuntimeException ignored) {
                // Optional over-speed filter failure never disables core Athena hooks.
            }
        }
    }

    Object interceptPeriodicSingle(XposedInterface.Chain chain) throws Throwable {
        return interceptPeriodicSingle(chain, activation);
    }

    private Object interceptPeriodicSingle(
            XposedInterface.Chain chain, Activation current) throws Throwable {
        if (!isActive(current)) return chain.proceed();
        IdentityResolution identity;
        try {
            identity = current.adapter.resolveProcess(HookUtils.objectArg(chain, 2));
        } catch (Throwable error) {
            recordFailOpen(event(PERIODIC_APP, null));
            return chain.proceed();
        }
        return shouldBlock(identity, PERIODIC_APP)
                ? null : chain.proceed();
    }

    Object interceptPeriodicList(XposedInterface.Chain chain) throws Throwable {
        return interceptPeriodicList(chain, activation);
    }

    private Object interceptPeriodicList(
            XposedInterface.Chain chain, Activation current) throws Throwable {
        if (!isActive(current)) return chain.proceed();
        List<?> source = listArg(chain, 0);
        if (source == null) {
            recordFailOpen(event(PERIODIC_SYSTEM, null));
            return chain.proceed();
        }
        ArrayList<Object> filtered = defensiveCopy(source, PERIODIC_SYSTEM);
        if (filtered == null) return chain.proceed();
        Object[] nextArgs = replacementArgs(chain, 0, filtered, PERIODIC_SYSTEM);
        if (nextArgs == null) return chain.proceed();
        filtered.removeIf(candidate -> shouldFilterCandidate(
                current.adapter.resolveProcess(candidate), PERIODIC_SYSTEM));
        return chain.proceed(nextArgs);
    }

    Object interceptTournament(XposedInterface.Chain chain) throws Throwable {
        return interceptTournament(chain, activation);
    }

    private Object interceptTournament(
            XposedInterface.Chain chain, Activation current) throws Throwable {
        if (!isActive(current)) return chain.proceed();
        int stopType;
        int code;
        try {
            stopType = HookUtils.intArg(chain, 3, -1);
            code = HookUtils.intArg(chain, 4, -1);
        } catch (Throwable error) {
            recordFailOpen(event(TOURNAMENT, null));
            return chain.proceed();
        }
        if ((stopType != 1 && stopType != 2)
                || code != TOURNAMENT_CODE) {
            return chain.proceed();
        }
        IdentityResolution identity;
        try {
            identity = current.adapter.resolveProcess(HookUtils.objectArg(chain, 0));
        } catch (Throwable error) {
            recordFailOpen(event(TOURNAMENT, null));
            return chain.proceed();
        }
        return shouldBlock(identity, TOURNAMENT) ? null : chain.proceed();
    }

    Object interceptMemorySingle(XposedInterface.Chain chain) throws Throwable {
        return interceptMemorySingle(chain, activation);
    }

    private Object interceptMemorySingle(
            XposedInterface.Chain chain, Activation current) throws Throwable {
        if (!isActive(current)) return chain.proceed();
        ActionProfile profile = actionProfile(current, chain);
        if (profile == null) return chain.proceed();
        IdentityResolution identity;
        try {
            identity = current.adapter.resolveCandidate(HookUtils.objectArg(chain, 0));
        } catch (Throwable error) {
            recordFailOpen(event(profile, null));
            return chain.proceed();
        }
        EvaluationOutcome outcome = evaluateAndRecord(identity, profile);
        if (outcome == EvaluationOutcome.BLOCK) return null;
        return outcome == EvaluationOutcome.ALLOW
                ? proceedForProfile(chain, profile)
                : chain.proceed();
    }

    Object interceptMemoryGroup(XposedInterface.Chain chain) throws Throwable {
        return interceptMemoryGroup(chain, activation);
    }

    private Object interceptMemoryGroup(
            XposedInterface.Chain chain, Activation current) throws Throwable {
        if (!isActive(current)) return chain.proceed();
        ActionProfile profile = actionProfile(current, chain);
        if (profile == null) return chain.proceed();
        IdentityResolution identity;
        try {
            identity = current.adapter.resolveGroup(HookUtils.objectArg(chain, 0));
        } catch (Throwable error) {
            recordFailOpen(event(profile, null));
            return chain.proceed();
        }
        EvaluationOutcome outcome = evaluateAndRecord(identity, profile);
        if (outcome == EvaluationOutcome.BLOCK) return null;
        return outcome == EvaluationOutcome.ALLOW
                ? proceedForProfile(chain, profile)
                : chain.proceed();
    }

    Object interceptMemoryShared(XposedInterface.Chain chain) throws Throwable {
        return interceptMemoryShared(chain, activation);
    }

    private Object interceptMemoryShared(
            XposedInterface.Chain chain, Activation current) throws Throwable {
        return interceptMemoryScalar(chain, current, 5, 6, 9);
    }

    Object interceptMemoryEntry(XposedInterface.Chain chain) throws Throwable {
        return interceptMemoryEntry(chain, activation);
    }

    private Object interceptMemoryEntry(
            XposedInterface.Chain chain, Activation current) throws Throwable {
        return interceptMemoryScalar(chain, current, 4, 5, 8);
    }

    private Object interceptMemoryScalar(
            XposedInterface.Chain chain,
            Activation current,
            int origCodeIndex,
            int effCodeIndex,
            int packageIndex) throws Throwable {
        if (!isActive(current) || isInMemoryGuardScope()) return chain.proceed();
        int code;
        try {
            code = HookUtils.intArg(chain, effCodeIndex, -1);
            if (code <= 0) {
                code = HookUtils.intArg(chain, origCodeIndex, -1);
            }
        } catch (Throwable error) {
            recordFailOpen(event(unknownActionProfile(-1), null));
            return chain.proceed();
        }
        ActionProfile profile = profileForScalarCode(code);
        if (profile == null) {
            return chain.proceed();
        }
        IdentityResolution identity;
        try {
            Object processValue = HookUtils.objectArg(chain, 2);
            Object packageValue = HookUtils.objectArg(chain, packageIndex);
            if (!(processValue instanceof String)
                    || !(packageValue instanceof String)) {
                recordFailOpen(event(profile, null));
                return chain.proceed();
            }
            identity = current.adapter.resolveScalar(
                    HookUtils.intArg(chain, 0, -1),
                    HookUtils.intArg(chain, 1, -1),
                    (String) processValue,
                    (String) packageValue);
        } catch (Throwable error) {
            recordFailOpen(event(profile, null));
            return chain.proceed();
        }
        EvaluationOutcome outcome = evaluateAndRecord(identity, profile);
        if (outcome == EvaluationOutcome.BLOCK) return null;
        return outcome == EvaluationOutcome.ALLOW
                ? proceedWithinMemoryGuardScope(chain)
                : chain.proceed();
    }

    private Object proceedForProfile(XposedInterface.Chain chain, ActionProfile profile)
            throws Throwable {
        return profile.path() == KillContext.Path.MEMORY_GUARD
                ? proceedWithinMemoryGuardScope(chain)
                : chain.proceed();
    }

    private boolean isInMemoryGuardScope() {
        Integer depth = memoryGuardScopeDepth.get();
        return depth != null && depth.intValue() > 0;
    }

    private Object proceedWithinMemoryGuardScope(XposedInterface.Chain chain)
            throws Throwable {
        Integer previous = memoryGuardScopeDepth.get();
        int next = previous == null ? 1 : previous.intValue() + 1;
        memoryGuardScopeDepth.set(next);
        try {
            return chain.proceed();
        } finally {
            if (previous == null || previous.intValue() <= 0) {
                memoryGuardScopeDepth.remove();
            } else {
                memoryGuardScopeDepth.set(previous);
            }
        }
    }

    Object interceptMemoryPrerelease(XposedInterface.Chain chain) throws Throwable {
        return interceptMemoryPrerelease(chain, activation);
    }

    private Object interceptMemoryPrerelease(
            XposedInterface.Chain chain, Activation current) throws Throwable {
        if (!isActive(current)) return chain.proceed();
        ActionProfile profile = actionProfile(current, chain);
        if (profile == null) return chain.proceed();
        List<?> source = listArg(chain, 0);
        if (source == null) {
            recordFailOpen(event(profile, null));
            return chain.proceed();
        }
        ArrayList<Object> filtered = defensiveCopy(source, profile);
        if (filtered == null) return chain.proceed();
        Object[] nextArgs = replacementArgs(chain, 0, filtered, profile);
        if (nextArgs == null) return chain.proceed();
        filtered.removeIf(candidate -> shouldFilterCandidate(
                current.adapter.resolveCandidate(candidate), profile));
        return chain.proceed(nextArgs);
    }

    Object interceptClearDispatch(XposedInterface.Chain chain) throws Throwable {
        return interceptClearDispatch(chain, activation);
    }

    private Object interceptClearDispatch(
            XposedInterface.Chain chain, Activation current) throws Throwable {
        if (!isActive(current)) return chain.proceed();
        ActionCodeResolution codeResolution;
        try {
            codeResolution = current.adapter.resolveDirectActionCode(
                    chain == null ? null : chain.getThisObject());
        } catch (Throwable error) {
            return chain.proceed();
        }
        if (!codeResolution.isResolved()) return chain.proceed();
        int code = codeResolution.code();
        ActionProfile profile = profileForClearDispatchCode(code);
        if (profile == null) return chain.proceed();

        IdentityResolution identity;
        try {
            identity = current.adapter.resolveProcess(HookUtils.objectArg(chain, 0));
        } catch (Throwable error) {
            recordFailOpen(event(profile, null));
            return chain.proceed();
        }
        EvaluationOutcome outcome = evaluateAndRecord(identity, profile);
        if (outcome == EvaluationOutcome.BLOCK) {
            return Integer.valueOf(0);
        }
        if (outcome == EvaluationOutcome.ALLOW && usesScalarInnerKill(code)) {
            return proceedWithinMemoryGuardScope(chain);
        }
        return chain.proceed();
    }

    Object interceptClearFilter(XposedInterface.Chain chain) throws Throwable {
        return interceptClearFilter(chain, activation);
    }

    private Object interceptClearFilter(
            XposedInterface.Chain chain, Activation current) throws Throwable {
        if (!isActive(current)) return chain.proceed();
        ActionCodeResolution codeResolution;
        try {
            codeResolution = current.adapter.resolveDirectActionCode(
                    chain == null ? null : chain.getThisObject());
        } catch (Throwable error) {
            return chain.proceed();
        }
        if (!codeResolution.isResolved()) return chain.proceed();
        int code = codeResolution.code();
        if (code < EXTERNAL_CLEAR_CODE_MIN || code > EXTERNAL_CLEAR_CODE_MAX) {
            return chain.proceed();
        }
        ActionProfile profile = externalClearProfile(code);
        IdentityResolution identity;
        try {
            identity = current.adapter.resolveProcess(HookUtils.objectArg(chain, 3));
        } catch (Throwable error) {
            recordFailOpen(event(profile, null));
            return chain.proceed();
        }
        return shouldBlock(identity, profile)
                ? Integer.valueOf(EXTERNAL_CLEAR_KEEP_TYPE)
                : chain.proceed();
    }

    Object interceptMemoryOverspeed(XposedInterface.Chain chain) throws Throwable {
        return interceptMemoryOverspeed(chain, activation);
    }

    private Object interceptMemoryOverspeed(
            XposedInterface.Chain chain, Activation current) throws Throwable {
        if (!isActive(current)) return chain.proceed();
        try {
            Object memoryEnough = HookUtils.objectArg(chain, 0);
            if (Boolean.TRUE.equals(memoryEnough)) {
                return chain.proceed();
            }
            Object ownerInstance = chain == null ? null : chain.getThisObject();
            ActionCodeResolution codeResolution = current.adapter.resolveActionCode(ownerInstance);
            if (!codeResolution.isResolved() || codeResolution.code() != OVERSPEED_CODE) {
                return chain.proceed();
            }
            List<?> restartList = current.adapter.resolveOverspeedCandidateList(ownerInstance);
            if (restartList == null || restartList.isEmpty()) {
                return chain.proceed();
            }
            ActionProfile profile = profileForActionCode(OVERSPEED_CODE);
            if (profile != null) {
                restartList.removeIf(candidate -> shouldFilterCandidate(
                        current.adapter.resolveCandidate(candidate), profile));
            }
        } catch (Throwable error) {
            ActionProfile overProfile = profileForActionCode(OVERSPEED_CODE);
            if (overProfile != null) {
                recordFailOpen(event(overProfile, null));
            }
        }
        return chain.proceed();
    }

    private ActionProfile actionProfile(
            Activation current, XposedInterface.Chain chain) {
        ActionCodeResolution resolution;
        try {
            resolution = current.adapter.resolveActionCode(
                    chain == null ? null : chain.getThisObject());
        } catch (Throwable error) {
            recordFailOpen(event(unknownActionProfile(-1), null));
            return null;
        }
        if (!resolution.isResolved()) {
            recordFailOpen(event(unknownActionProfile(-1), null));
            return null;
        }
        ActionProfile profile = profileForActionCode(resolution.code());
        if (profile == null) {
            recordFailOpen(event(unknownActionProfile(resolution.code()), null));
        }
        return profile;
    }

    private boolean shouldBlock(
            IdentityResolution resolution, ActionProfile profile) {
        return evaluateAndRecord(resolution, profile) == EvaluationOutcome.BLOCK;
    }

    private EvaluationOutcome evaluateAndRecord(
            IdentityResolution resolution, ActionProfile profile) {
        KillEvaluation evaluation = evaluate(resolution, profile);
        if (evaluation == null) return EvaluationOutcome.FAIL_OPEN;
        recordDecision(evaluation.event, evaluation.decision);
        return evaluation.decision.blocksAction()
                ? EvaluationOutcome.BLOCK
                : EvaluationOutcome.ALLOW;
    }

    private boolean shouldFilterCandidate(
            IdentityResolution resolution, ActionProfile profile) {
        KillEvaluation evaluation = evaluate(resolution, profile);
        if (evaluation == null) return false;
        if (evaluation.decision.blocksAction()) {
            recordCandidateFiltered(evaluation.event);
            return true;
        }
        recordDecision(evaluation.event, evaluation.decision);
        return false;
    }

    private KillEvaluation evaluate(
            IdentityResolution resolution, ActionProfile profile) {
        Identity identity = resolution == null ? null : resolution.identityOrNull();
        HookEvent event = event(profile, identity);
        if (identity == null) {
            recordFailOpen(event);
            return null;
        }

        KillDecision decision;
        try {
            decision = decisionResolver.decide(identity.target(), profile);
        } catch (Throwable error) {
            recordFailOpen(event);
            return null;
        }
        if (decision == null) {
            recordFailOpen(event);
            return null;
        }
        return new KillEvaluation(event, decision);
    }

    private ArrayList<Object> defensiveCopy(
            List<?> source, ActionProfile profile) {
        try {
            ArrayList<Object> copy = new ArrayList<>(source.size());
            copy.addAll(source);
            return copy;
        } catch (Throwable error) {
            recordFailOpen(event(profile, null));
            return null;
        }
    }

    private static List<?> listArg(XposedInterface.Chain chain, int index) {
        try {
            Object value = HookUtils.objectArg(chain, index);
            return value instanceof List ? (List<?>) value : null;
        } catch (Throwable error) {
            return null;
        }
    }

    private Object[] replacementArgs(
            XposedInterface.Chain chain,
            int index,
            Object replacement,
            ActionProfile profile) {
        try {
            List<Object> args = chain.getArgs();
            if (args == null || index < 0 || index >= args.size()) {
                recordFailOpen(event(profile, null));
                return null;
            }
            Object[] nextArgs = args.toArray(new Object[0]);
            nextArgs[index] = replacement;
            return nextArgs;
        } catch (Throwable error) {
            recordFailOpen(event(profile, null));
            return null;
        }
    }

    static KillDecision decide(
            ResidencyTarget target, ActionProfile profile) {
        KillContext context = new KillContext(
                target,
                profile.path,
                profile.featureId,
                profile.hookTargetId);
        return profile.featureKey.isEmpty()
                ? HookResidencyRuntime.decideKill(context)
                : HookResidencyRuntime.decideKill(
                        context,
                        profile.featureKey,
                        ModuleSettings.defaultFor(profile.featureKey));
    }

    static ActionProfile profileForClearDispatchCode(int code) {
        if (code == TOURNAMENT_CODE) {
            return TOURNAMENT;
        }
        if (code == 3 || code == 32) {
            return new ActionProfile(
                    KillContext.Path.ATHENA_PERIODIC,
                    FeatureIds.ATHENA_DEEP_CLEAR,
                    HookTargetIds.ATHENA_DEEP_CLEAR,
                    ModuleSettings.KEY_ATHENA_DEEP_CLEAR,
                    code,
                    "athena_deep_clear");
        }
        if (code == AI_BATTERY_CLEAR_CODE) {
            return new ActionProfile(
                    KillContext.Path.ATHENA_PERIODIC,
                    FeatureIds.ATHENA_AI_BATTERY_CLEAR,
                    HookTargetIds.ATHENA_AI_BATTERY_CLEAR,
                    ModuleSettings.KEY_ATHENA_AI_BATTERY_CLEAR,
                    code,
                    "athena_ai_battery_clear");
        }
        if (isOnekeyBackgroundCode(code)) {
            return new ActionProfile(
                    KillContext.Path.ATHENA_PERIODIC,
                    FeatureIds.ATHENA_ONEKEY_BG,
                    HookTargetIds.ATHENA_ONEKEY_BG,
                    ModuleSettings.KEY_ATHENA_ONEKEY_BG,
                    code,
                    "athena_onekey_bg");
        }
        return null;
    }

    private static ActionProfile profileForScalarCode(int code) {
        ActionProfile memProfile = profileForActionCode(code);
        if (memProfile != null && memProfile.path() == KillContext.Path.MEMORY_GUARD) {
            return memProfile;
        }
        if (code == 3 || code == 32 || code == AI_BATTERY_CLEAR_CODE) {
            return profileForClearDispatchCode(code);
        }
        return null;
    }

    private static boolean usesScalarInnerKill(int code) {
        return code == 3 || code == 32 || code == AI_BATTERY_CLEAR_CODE;
    }

    private static boolean isOnekeyBackgroundCode(int code) {
        switch (code) {
            case 1:
            case 4:
            case 14:
            case 22:
            case 29:
            case 33:
            case 34:
            case 35:
            case 36:
            case 37:
            case 38:
            case 60:
            case 61:
            case 62:
            case 63:
            case 64:
            case 72:
            case 74:
            case 82:
                return true;
            default:
                return false;
        }
    }

    static ActionProfile externalClearProfile(int code) {
        return new ActionProfile(
                KillContext.Path.OSENSE_PER_PROCESS,
                FeatureIds.ATHENA_EXTERNAL_CLEAR,
                HookTargetIds.ATHENA_EXTERNAL_CLEAR,
                ModuleSettings.KEY_ATHENA_EXTERNAL_CLEAR,
                code,
                "athena_external_clear");
    }

    static ActionProfile profileForActionCode(int code) {
        switch (code) {
            case 2000:
            case 2003:
            case 2006:
                return fastProfile(
                        FeatureIds.FAST_CAMERA_START,
                        ModuleSettings.KEY_FAST_CAMERA_START,
                        code,
                        "fast_camera_start");
            case 2001:
            case 2002:
            case 2004:
            case 2005:
            case 2007:
            case 2008:
                return fastProfile(
                        FeatureIds.FAST_CAMERA_OPERATION,
                        ModuleSettings.KEY_FAST_CAMERA_OPERATION,
                        code,
                        "fast_camera_operation");
            case 2009:
                return fastProfile(
                        FeatureIds.FAST_GAME_START,
                        ModuleSettings.KEY_FAST_GAME_START,
                        code,
                        "fast_game_start");
            case 2010:
            case 2011:
                return fastProfile(
                        FeatureIds.FAST_AI,
                        ModuleSettings.KEY_FAST_AI,
                        code,
                        "fast_ai");
            case 4004:
            case 4005:
            case 4006:
            case 4007:
                return fastProfile(
                        FeatureIds.FAST_CLEAR_OTHER,
                        "",
                        code,
                        "fast_clear");
            case 4012:
                return memoryProfile(
                        FeatureIds.MEMORY_FORCE,
                        ModuleSettings.KEY_MEMORY_FORCE,
                        code,
                        "memory_force");
            case 4013:
                return memoryProfile(
                        FeatureIds.MEMORY_OVER,
                        ModuleSettings.KEY_MEMORY_OVER,
                        code,
                        "memory_over");
            case 392:
            case 4001:
            case 4002:
            case 4003:
            case 4008:
            case 4009:
            case 4010:
            case 4011:
            case 4014:
                return memoryProfile(
                        FeatureIds.MEMORY_GUARD_OTHER,
                        "",
                        code,
                        "memory_guard");
            default:
                return null;
        }
    }

    private static ActionProfile fastProfile(
            String featureId, String featureKey, int code, String scene) {
        return new ActionProfile(
                KillContext.Path.FAST_CLEAR,
                featureId,
                HookTargetIds.FAST_CLEAR_DISPATCH,
                featureKey,
                code,
                scene);
    }

    private static ActionProfile memoryProfile(
            String featureId, String featureKey, int code, String scene) {
        return new ActionProfile(
                KillContext.Path.MEMORY_GUARD,
                featureId,
                HookTargetIds.MEMORY_GUARD_DISPATCH,
                featureKey,
                code,
                scene);
    }

    static ActionProfile unknownActionProfile(int code) {
        return new ActionProfile(
                KillContext.Path.MEMORY_GUARD,
                FeatureIds.ATHENA_OTHER,
                HookTargetIds.MEMORY_GUARD_DISPATCH,
                "",
                code,
                "memory_guard_unknown");
    }

    private static HookEvent event(ActionProfile profile, Identity identity) {
        return new HookEvent(
                profile.featureId,
                profile.code,
                identity == null ? ResidencyTarget.UNKNOWN_UID : identity.uid(),
                identity == null ? "" : identity.packageName(),
                identity == null ? "" : identity.processName(),
                profile.scene);
    }

    private void recordDecision(HookEvent event, KillDecision decision) {
        try {
            diagnosticsRecorder.recordDecision(event, decision);
        } catch (Throwable ignored) {
            // Diagnostics are never allowed to alter a terminal decision.
        }
    }

    private void recordCandidateFiltered(HookEvent event) {
        try {
            diagnosticsRecorder.recordCandidateFiltered(event);
        } catch (Throwable ignored) {
            // Candidate diagnostics are never allowed to alter list filtering.
        }
    }

    private void recordFailOpen(HookEvent event) {
        try {
            diagnosticsRecorder.recordFailOpen(event);
        } catch (Throwable ignored) {
            // Failure diagnostics are fail-open too.
        }
    }

    private static boolean isActive(Activation activation) {
        return activation != null && activation.active;
    }

    private XposedInterface.Hooker hookerFor(
            AthenaTerminalRuntime.Capability capability, Activation candidate) {
        switch (capability) {
            case PERIODIC_SINGLE:
                return chain -> interceptPeriodicSingle(chain, candidate);
            case PERIODIC_LIST:
                return chain -> interceptPeriodicList(chain, candidate);
            case TOURNAMENT_SINGLE:
                return chain -> interceptTournament(chain, candidate);
            case MEMORY_SINGLE:
                return chain -> interceptMemorySingle(chain, candidate);
            case MEMORY_GROUP:
                return chain -> interceptMemoryGroup(chain, candidate);
            case MEMORY_PRERELEASE:
                return chain -> interceptMemoryPrerelease(chain, candidate);
            default:
                throw new AssertionError(capability);
        }
    }

    private XposedInterface.Hooker hookerFor(
            AthenaTerminalRuntime.SharedMemoryCapability capability,
            Activation candidate) {
        switch (capability) {
            case MEMORY_SHARED_EXECUTOR:
                return chain -> interceptMemoryShared(chain, candidate);
            case MEMORY_SHARED_ENTRY:
                return chain -> interceptMemoryEntry(chain, candidate);
            default:
                throw new AssertionError(capability);
        }
    }

    private static Method validatedMethod(
            AthenaTerminalRuntime.CapabilityMatrix matrix,
            AthenaTerminalRuntime.Capability capability) {
        Method method = matrix.methodOrNull(capability);
        return method != null && matrix.matches(capability, method)
                ? method : null;
    }

    private static Method validatedSharedMethod(
            AthenaTerminalRuntime.CapabilityMatrix matrix,
            AthenaTerminalRuntime.SharedMemoryCapability capability) {
        Method method = matrix.sharedMemoryMethodOrNull(capability);
        return method != null && matrix.matches(capability, method)
                ? method : null;
    }

    private static Method validatedOptionalMethod(
            AthenaTerminalRuntime.CapabilityMatrix matrix,
            AthenaTerminalRuntime.OptionalCapability capability) {
        Method method = matrix.optionalMethodOrNull(capability);
        return method != null && matrix.matches(capability, method)
                ? method : null;
    }

    private static Method validatedCaller(AthenaTerminalRuntime.CallerEntry callerEntry) {
        if (callerEntry == null) return null;
        Method method = callerEntry.methodOrNull();
        return method != null && callerEntry.matches(method) ? method : null;
    }

    private static String unavailableStatus(
            AthenaTerminalRuntime.CapabilityMatrix matrix) {
        boolean lookupFailed = false;
        for (AthenaTerminalRuntime.Capability capability
                : AthenaTerminalRuntime.Capability.values()) {
            if (matrix.status(capability) == AthenaTerminalRuntime.Status.LOOKUP_FAILED) {
                lookupFailed = true;
                break;
            }
        }
        if (!lookupFailed) {
            for (AthenaTerminalRuntime.CallerEntry caller : matrix.callerEntries()) {
                if (caller.status() == AthenaTerminalRuntime.Status.LOOKUP_FAILED) {
                    lookupFailed = true;
                    break;
                }
            }
        }
        if (!lookupFailed) {
            for (AthenaTerminalRuntime.SharedMemoryCapability shared
                    : matrix.sharedMemoryCapabilities()) {
                if (matrix.sharedMemoryStatus(shared)
                        == AthenaTerminalRuntime.Status.LOOKUP_FAILED) {
                    lookupFailed = true;
                    break;
                }
            }
        }
        return (lookupFailed ? "FAILED_FAIL_OPEN:" : "UNSUPPORTED_") + matrix.failureSummary();
    }

    private static int installHook(
            String className,
            ClassLoader loader,
            HookUtils.MethodMatcher matcher,
            XposedInterface.Hooker hooker) {
        return HookUtils.hookMatching(className, loader, matcher, hooker);
    }

    interface DecisionResolver {
        KillDecision decide(ResidencyTarget target, ActionProfile profile);
    }

    interface DiagnosticsRecorder {
        void recordDecision(HookEvent event, KillDecision decision);
        void recordCandidateFiltered(HookEvent event);
        void recordFailOpen(HookEvent event);
    }

    interface HookInstaller {
        int hookMatching(
                String className,
                ClassLoader loader,
                HookUtils.MethodMatcher matcher,
                XposedInterface.Hooker hooker);
    }

    interface AdapterPreparer {
        AthenaIdentityAdapter.Preparation prepare(
                AthenaTerminalRuntime.CapabilityMatrix matrix);
    }

    interface MethodDeoptimizer {
        boolean deoptimize(Method method);
    }

    static final class ActionProfile {
        private final KillContext.Path path;
        private final String featureId;
        private final String hookTargetId;
        private final String featureKey;
        private final int code;
        private final String scene;

        private ActionProfile(
                KillContext.Path path,
                String featureId,
                String hookTargetId,
                String featureKey,
                int code,
                String scene) {
            this.path = Objects.requireNonNull(path, "path");
            this.featureId = Objects.requireNonNull(featureId, "featureId");
            this.hookTargetId = Objects.requireNonNull(hookTargetId, "hookTargetId");
            this.featureKey = Objects.requireNonNull(featureKey, "featureKey");
            this.code = code;
            this.scene = Objects.requireNonNull(scene, "scene");
        }

        KillContext.Path path() { return path; }
        String featureId() { return featureId; }
        String hookTargetId() { return hookTargetId; }
        String featureKey() { return featureKey; }
        int code() { return code; }
        String scene() { return scene; }
    }

    private static final class Activation {
        private final AthenaIdentityAdapter.Prepared adapter;
        private volatile boolean active;

        private Activation(AthenaIdentityAdapter.Prepared adapter, boolean active) {
            this.adapter = Objects.requireNonNull(adapter, "adapter");
            this.active = active;
        }
    }

    private enum EvaluationOutcome {
        BLOCK,
        ALLOW,
        FAIL_OPEN
    }

    private static final class KillEvaluation {
        private final HookEvent event;
        private final KillDecision decision;

        private KillEvaluation(HookEvent event, KillDecision decision) {
            this.event = Objects.requireNonNull(event, "event");
            this.decision = Objects.requireNonNull(decision, "decision");
        }
    }

    private static final class DefaultDiagnosticsRecorder implements DiagnosticsRecorder {
        @Override
        public void recordDecision(HookEvent event, KillDecision decision) {
            ResidencyDecisionReporter.recordKill(event, decision);
        }

        @Override
        public void recordCandidateFiltered(HookEvent event) {
            HookDiagnostics.recordEvent(event, DiagnosticsResult.CANDIDATE_FILTERED);
        }

        @Override
        public void recordFailOpen(HookEvent event) {
            HookDiagnostics.recordEvent(event, "fail_open");
        }
    }

    private static final class TargetHook implements FeatureHook {
        private final AthenaTerminalGate gate;
        private final String hookTargetId;
        private final String prefKey;
        private final boolean optional;

        private TargetHook(
                AthenaTerminalGate gate, String hookTargetId, String prefKey, boolean optional) {
            this.gate = gate;
            this.hookTargetId = hookTargetId;
            this.prefKey = prefKey;
            this.optional = optional;
        }

        @Override public String hookTargetId() { return hookTargetId; }
        @Override public String prefKey() { return prefKey; }
        @Override public String install(ClassLoader loader) {
            return gate.statusForTarget(hookTargetId, loader);
        }
        @Override public void shutdown() {
            if (!optional) gate.shutdown();
        }
    }
}
