package com.frostwork.bgenhance.hooks;

import android.os.SystemClock;
import com.frostwork.bgenhance.FeatureHook;
import com.frostwork.bgenhance.FeatureIds;
import com.frostwork.bgenhance.HookDiagnostics;
import com.frostwork.bgenhance.HookEvent;
import com.frostwork.bgenhance.HookResidencyRuntime;
import com.frostwork.bgenhance.HookTargetIds;
import com.frostwork.bgenhance.HookUtils;
import com.frostwork.bgenhance.ResidencyDecisionReporter;
import com.frostwork.bgenhance.hooks.hans.HansObjectAdapter;
import com.frostwork.bgenhance.hooks.hans.HansRuntime;
import com.frostwork.bgenhance.hooks.hans.HansWakeSourceClassifier;
import com.frostwork.bgenhance.hooks.hans.WakeThrottleState;
import com.frostwork.bgenhance.residency.decision.DecisionDisposition;
import com.frostwork.bgenhance.residency.decision.WakeContext;
import com.frostwork.bgenhance.residency.decision.WakeDecision;
import com.frostwork.bgenhance.residency.model.WakeSource;
import com.frostwork.bgenhance.residency.runtime.ResidencyTarget;
import io.github.libxposed.api.XposedInterface;
import java.lang.reflect.Method;
import java.util.Objects;

/** Controls verified HANS kernel and terminal wake paths without blocking Alarm delivery. */
public final class HansWakeHook implements FeatureHook {
    private static final String MANAGER_CLASS = "com.android.server.am.OplusHansManager";
    private static final String SCENE_MANAGER_CLASS =
            "com.android.server.hans.scene.HansSceneManager";
    private static final String CGROUP_CLASS = "com.android.server.hans.freeze.HansCGroup";
    static final int UNKNOWN_SOURCE_CODE = -1;

    private final WakeDecisionResolver decisionResolver;
    private final WakeThrottleState throttleState;
    private final ElapsedRealtimeClock clock;
    private final WakeDiagnosticsRecorder diagnosticsRecorder;
    private final ThreadLocal<WakeFrame> activeFrame = new ThreadLocal<>();
    private volatile Object unfreezingHoldValue;
    private volatile boolean active;

    public HansWakeHook() {
        this(
                HansWakeHook::decide,
                new WakeThrottleState(),
                SystemClock::elapsedRealtime,
                new DefaultWakeDiagnosticsRecorder(),
                false);
    }

    HansWakeHook(
            WakeDecisionResolver decisionResolver,
            WakeThrottleState throttleState,
            ElapsedRealtimeClock clock,
            WakeDiagnosticsRecorder diagnosticsRecorder) {
        this(
                decisionResolver,
                throttleState,
                clock,
                diagnosticsRecorder,
                true);
    }

    HansWakeHook(
            WakeDecisionResolver decisionResolver,
            WakeThrottleState throttleState,
            ElapsedRealtimeClock clock,
            WakeDiagnosticsRecorder diagnosticsRecorder,
            boolean active) {
        this.decisionResolver = Objects.requireNonNull(
                decisionResolver, "decisionResolver");
        this.throttleState = Objects.requireNonNull(throttleState, "throttleState");
        this.clock = Objects.requireNonNull(clock, "clock");
        this.diagnosticsRecorder = Objects.requireNonNull(
                diagnosticsRecorder, "diagnosticsRecorder");
        this.active = active;
    }

    @Override public String hookTargetId() { return HookTargetIds.HANS_WAKE_DISPATCH; }
    @Override public String prefKey() { return ""; }

    @Override
    public void shutdown() {
        active = false;
    }

    @Override
    public String install(ClassLoader loader) {
        active = false;
        unfreezingHoldValue = null;
        HansRuntime.CapabilityMatrix matrix = HansRuntime.inspect(loader);
        HansRuntime.Status terminalStatus = matrix.status(HansRuntime.Capability.UNFREEZE_GATE);
        HansRuntime.SceneKernelWakeTarget sceneKernel =
                HansRuntime.resolveSceneKernelWake(loader);

        Method terminal = matrix.methodOrNull(HansRuntime.Capability.UNFREEZE_GATE);
        if (terminalStatus != HansRuntime.Status.AVAILABLE
                || terminal == null
                || !HansRuntime.matches(HansRuntime.Capability.UNFREEZE_GATE, terminal)) {
            HansRuntime.Status kernelStatus = sceneKernel != null
                    ? HansRuntime.Status.AVAILABLE
                    : matrix.status(HansRuntime.Capability.KERNEL_WAKE_7);
            return terminalStatus == HansRuntime.Status.AVAILABLE
                    ? "FAILED_FAIL_OPEN:CAPABILITY_METHOD_UNAVAILABLE"
                    : unavailableStatus(kernelStatus, terminalStatus);
        }

        boolean usingSceneKernel = sceneKernel != null;
        if (usingSceneKernel) {
            unfreezingHoldValue = sceneKernel.holdReturnValue();
            int sceneCount = HookUtils.hookMatching(
                    SCENE_MANAGER_CLASS,
                    loader,
                    sceneKernel.method()::equals,
                    this::interceptSceneKernel);
            if (sceneCount != 1) {
                return hookCountFailure("scene_kernel", sceneCount);
            }
        } else {
            HansRuntime.Status kernelStatus = matrix.status(HansRuntime.Capability.KERNEL_WAKE_7);
            if (kernelStatus != HansRuntime.Status.AVAILABLE) {
                return unavailableStatus(kernelStatus, terminalStatus);
            }
            Method kernel = matrix.methodOrNull(HansRuntime.Capability.KERNEL_WAKE_7);
            if (kernel == null
                    || !HansRuntime.matches(HansRuntime.Capability.KERNEL_WAKE_7, kernel)) {
                return "FAILED_FAIL_OPEN:CAPABILITY_METHOD_UNAVAILABLE";
            }
            int kernelCount = HookUtils.hookMatching(
                    MANAGER_CLASS, loader, kernel::equals, this::interceptKernel);
            if (kernelCount != 1) {
                return hookCountFailure("kernel", kernelCount);
            }
        }

        int terminalCount = HookUtils.hookMatching(
                CGROUP_CLASS, loader, terminal::equals, this::interceptTerminal);
        if (terminalCount != 1) {
            return "FAILED_FAIL_OPEN:PARTIAL_KERNEL_ONLY:"
                    + hookCountDetail("terminal", terminalCount);
        }
        active = true;
        return usingSceneKernel
                ? "INSTALLED:scene_kernel=1,terminal=1"
                : "INSTALLED:kernel=1,terminal=1";
    }

    /**
     * Primary kernel wake gate on ColorOS 16 & 17: intercepts
     * {@code HansSceneManager.unfreezeForKernel(OplusHansPackage, int, String, String)}
     * after ColorOS has resolved isolated UIDs to their host {@code OplusHansPackage},
     * filtered out boot probes/non-frozen apps, and handled emergency daemon commands.
     */
    Object interceptSceneKernel(XposedInterface.Chain chain) throws Throwable {
        if (!active) return chain.proceed();
        Object reasonValue = HookUtils.objectArg(chain, 2);
        Object componentValue = HookUtils.objectArg(chain, 3);
        if ((reasonValue != null && !(reasonValue instanceof String))
                || (componentValue != null && !(componentValue instanceof String))) {
            recordUnparsedArguments();
            return chain.proceed();
        }
        String reason = reasonValue instanceof String ? (String) reasonValue : null;
        String component = componentValue instanceof String ? (String) componentValue : null;
        if (HansWakeSourceClassifier.isModuleRecovery(reason, component)) {
            return chain.proceed();
        }

        HansObjectAdapter.Resolution objectResolution;
        try {
            objectResolution = HansObjectAdapter.resolve(HookUtils.objectArg(chain, 0));
        } catch (Throwable error) {
            recordUnparsedArguments();
            return chain.proceed();
        }
        if (!objectResolution.isResolved()) {
            recordUnparsedArguments();
            return chain.proceed();
        }

        HansObjectAdapter.Target target = objectResolution.targetOrNull();
        if (!target.frozen()) return chain.proceed();

        HansWakeSourceClassifier.Resolution classified;
        try {
            classified = HansWakeSourceClassifier.classifyTerminal(reason, component);
        } catch (Throwable error) {
            recordFailure(terminalEvent(target, null, reason));
            return proceedWithinFrame(chain, WakeFrame.unknownKernel(target.uid()));
        }
        if (!classified.isResolved()) {
            recordFailure(terminalEvent(target, null, reason));
            return proceedWithinFrame(chain, WakeFrame.unknownKernel(target.uid()));
        }

        WakeSource source = classified.sourceOrNull();
        if (source == WakeSource.INTERNAL_OPERATION || source == WakeSource.ALARM) {
            return chain.proceed();
        }

        HookEvent event = terminalEvent(target, source, reason);
        RuntimeResult result = evaluate(
                new ResidencyTarget(
                        target.packageName(),
                        target.uid(),
                        ResidencyTarget.UNKNOWN_PID),
                source,
                event);
        if (result.blocksWake()) {
            Object hold = unfreezingHoldValue;
            if (hold != null) return hold;
        }

        return proceedWithinFrame(chain, new WakeFrame(target.uid(), source, false));
    }

    void setUnfreezingHoldValueForTests(Object holdValue) {
        this.unfreezingHoldValue = holdValue;
    }

    Object interceptKernel(XposedInterface.Chain chain) throws Throwable {
        if (!active) return chain.proceed();
        Object typeValue = HookUtils.objectArg(chain, 0);
        Object targetUidValue = HookUtils.objectArg(chain, 4);
        Object rpcNameValue = HookUtils.objectArg(chain, 5);
        String rpcName = rpcNameValue instanceof String ? (String) rpcNameValue : null;
        int code = HookUtils.intArg(chain, 6, 0);
        if (HansWakeSourceClassifier.isEmergencyKernelRpc(rpcName)) {
            return chain.proceed();
        }
        if (!(typeValue instanceof Number) || !(targetUidValue instanceof Number)) {
            recordUnparsedArguments();
            return chain.proceed();
        }
        int type = HookUtils.intArg(chain, 0, UNKNOWN_SOURCE_CODE);
        int targetUid = HookUtils.intArg(chain, 4, ResidencyTarget.UNKNOWN_UID);
        if (HansWakeSourceClassifier.isKernelBootProbe(targetUid, rpcName, code)) {
            return chain.proceed();
        }
        HansWakeSourceClassifier.Resolution classified;
        try {
            classified = HansWakeSourceClassifier.classifyKernel(type);
        } catch (Throwable error) {
            if (targetUid < 0) {
                recordUnparsedArguments();
                return chain.proceed();
            }
            recordFailure(kernelEvent(targetUid, null, type));
            return proceedWithinFrame(
                    chain, WakeFrame.unknownKernel(targetUid));
        }
        if (targetUid < 0) {
            recordUnparsedArguments();
            return chain.proceed();
        }
        if (!classified.isResolved()) {
            recordFailure(kernelEvent(targetUid, null, type));
            return proceedWithinFrame(
                    chain, WakeFrame.unknownKernel(targetUid));
        }

        WakeSource source = classified.sourceOrNull();
        HookEvent event = kernelEvent(targetUid, source, type);
        RuntimeResult result = evaluate(ResidencyTarget.forUid(targetUid), source, event);
        if (result.blocksWake()) return null;

        return proceedWithinFrame(
                chain,
                new WakeFrame(
                        targetUid,
                        source,
                        false));
    }

    Object interceptTerminal(XposedInterface.Chain chain) throws Throwable {
        if (!active) return chain.proceed();
        Object reasonValue = HookUtils.objectArg(chain, 1);
        Object componentValue = HookUtils.objectArg(chain, 2);
        if ((reasonValue != null && !(reasonValue instanceof String))
                || (componentValue != null && !(componentValue instanceof String))) {
            recordUnparsedArguments();
            return chain.proceed();
        }
        String reason = reasonValue instanceof String ? (String) reasonValue : null;
        String component = componentValue instanceof String ? (String) componentValue : null;
        if (HansWakeSourceClassifier.isModuleRecovery(reason, component)) {
            return chain.proceed();
        }

        HansObjectAdapter.Resolution objectResolution;
        try {
            objectResolution = HansObjectAdapter.resolve(HookUtils.objectArg(chain, 0));
        } catch (Throwable error) {
            recordUnparsedArguments();
            return chain.proceed();
        }
        if (!objectResolution.isResolved()) {
            recordUnparsedArguments();
            return chain.proceed();
        }

        HansObjectAdapter.Target target = objectResolution.targetOrNull();
        if (!target.frozen()) return chain.proceed();

        WakeFrame frame = activeFrame.get();
        HansWakeSourceClassifier.Resolution classified;
        try {
            classified = HansWakeSourceClassifier.classifyTerminal(reason, component);
        } catch (Throwable error) {
            if (frame != null && frame.matches(target.uid(), null)) {
                return chain.proceed();
            }
            recordFailure(terminalEvent(target, null, reason));
            return chain.proceed();
        }
        if (!classified.isResolved()) {
            if (frame != null && frame.matches(target.uid(), null)) {
                return chain.proceed();
            }
            recordFailure(terminalEvent(target, null, reason));
            return chain.proceed();
        }

        WakeSource source = classified.sourceOrNull();
        if (source == WakeSource.INTERNAL_OPERATION || source == WakeSource.ALARM) {
            return chain.proceed();
        }

        if (frame != null && frame.matches(target.uid(), source)) {
            return chain.proceed();
        }

        HookEvent event = terminalEvent(target, source, reason);
        RuntimeResult result = evaluate(
                new ResidencyTarget(
                        target.packageName(),
                        target.uid(),
                        ResidencyTarget.UNKNOWN_PID),
                source,
                event);
        return result.blocksWake() ? Boolean.FALSE : chain.proceed();
    }

    private RuntimeResult evaluate(
            ResidencyTarget target, WakeSource source, HookEvent event) {
        WakeDecision decision;
        try {
            decision = decisionResolver.decide(target, source);
        } catch (Throwable error) {
            recordFailure(event);
            return RuntimeResult.FAIL_OPEN;
        }
        if (decision == null) {
            recordFailure(event);
            return RuntimeResult.FAIL_OPEN;
        }

        WakeThrottleState.Outcome throttleOutcome = null;
        RuntimeResult result;
        if (decision.trace().disposition() == DecisionDisposition.FAIL_OPEN) {
            result = RuntimeResult.FAIL_OPEN;
        } else {
            switch (decision.effectiveAction()) {
                case BLOCK_WAKE:
                    result = RuntimeResult.BLOCKED;
                    break;
                case THROTTLE_WAKE:
                    throttleOutcome = evaluateThrottle(target.uid(), source, decision);
                    result = throttleOutcome == WakeThrottleState.Outcome.THROTTLED
                            ? RuntimeResult.BLOCKED
                            : throttleOutcome == WakeThrottleState.Outcome.FAIL_OPEN
                                    ? RuntimeResult.FAIL_OPEN
                                    : RuntimeResult.PASSED;
                    break;
                case ALLOW_SYSTEM:
                case ALLOW_WAKE:
                default:
                    result = RuntimeResult.PASSED;
                    break;
            }
        }
        recordDecision(event, decision, throttleOutcome);
        return result;
    }

    private WakeThrottleState.Outcome evaluateThrottle(
            int uid, WakeSource source, WakeDecision decision) {
        try {
            return throttleState.evaluate(
                    uid,
                    source,
                    decision.trace().configRevision(),
                    decision.trace().policyRevision(),
                    decision.trace().identityGeneration(),
                    decision.cooldownMs(),
                    clock.elapsedRealtime());
        } catch (Throwable error) {
            return WakeThrottleState.Outcome.FAIL_OPEN;
        }
    }

    private void recordDecision(
            HookEvent event,
            WakeDecision decision,
            WakeThrottleState.Outcome throttleOutcome) {
        try {
            diagnosticsRecorder.recordDecision(event, decision, throttleOutcome);
        } catch (Throwable ignored) {
            // Diagnostics must never alter a system-server wake decision.
        }
    }

    private static WakeDecision decide(ResidencyTarget target, WakeSource source) {
        return HookResidencyRuntime.decideWake(new WakeContext(
                target,
                source,
                FeatureIds.HANS_WAKE,
                HookTargetIds.HANS_WAKE_DISPATCH));
    }

    private static void recordWakeDecision(
            HookEvent event,
            WakeDecision decision,
            WakeThrottleState.Outcome throttleOutcome) {
        ResidencyDecisionReporter.recordWakeFromLockedPath(
                event, decision, reporterOutcome(decision, throttleOutcome));
    }

    static ResidencyDecisionReporter.WakeRuntimeOutcome reporterOutcome(
            WakeDecision decision, WakeThrottleState.Outcome throttleOutcome) {
        if (decision == null
                || decision.effectiveAction() != WakeDecision.Action.THROTTLE_WAKE) {
            return ResidencyDecisionReporter.WakeRuntimeOutcome.DECISION_APPLIED;
        }
        if (throttleOutcome == WakeThrottleState.Outcome.ALLOWED) {
            return ResidencyDecisionReporter.WakeRuntimeOutcome.THROTTLE_ALLOWED;
        }
        if (throttleOutcome == WakeThrottleState.Outcome.THROTTLED) {
            return ResidencyDecisionReporter.WakeRuntimeOutcome.THROTTLE_BLOCKED;
        }
        return ResidencyDecisionReporter.WakeRuntimeOutcome.FAIL_OPEN;
    }

    private static HookEvent kernelEvent(int uid, WakeSource source, int rawType) {
        return new HookEvent(
                FeatureIds.HANS_WAKE,
                source == null ? UNKNOWN_SOURCE_CODE : source.ordinal(),
                uid,
                "",
                "",
                "kernel:" + rawType);
    }

    private static HookEvent terminalEvent(
            HansObjectAdapter.Target target, WakeSource source, String reason) {
        return new HookEvent(
                FeatureIds.HANS_WAKE,
                source == null ? UNKNOWN_SOURCE_CODE : source.ordinal(),
                target == null ? ResidencyTarget.UNKNOWN_UID : target.uid(),
                target == null ? "" : target.packageName(),
                "",
                reason == null ? "" : reason);
    }

    private void recordFailure(HookEvent event) {
        try {
            diagnosticsRecorder.recordFailOpen(event);
        } catch (Throwable ignored) {
            // Failure diagnostics are also fail-open.
        }
    }

    private void recordUnparsedArguments() {
        try {
            diagnosticsRecorder.recordUnparsedArguments();
        } catch (Throwable ignored) {
            // Raw diagnostics must never alter a system-server wake decision.
        }
    }

    private Object proceedWithinFrame(
            XposedInterface.Chain chain, WakeFrame frame) throws Throwable {
        WakeFrame previous = activeFrame.get();
        activeFrame.set(frame);
        try {
            return chain.proceed();
        } finally {
            restoreFrame(previous);
        }
    }

    private void restoreFrame(WakeFrame previous) {
        if (previous == null) {
            activeFrame.remove();
        } else {
            activeFrame.set(previous);
        }
    }

    static String unavailableStatus(
            HansRuntime.Status kernelStatus, HansRuntime.Status terminalStatus) {
        String prefix = kernelStatus == HansRuntime.Status.LOOKUP_FAILED
                || terminalStatus == HansRuntime.Status.LOOKUP_FAILED
                ? "FAILED_FAIL_OPEN:" : "UNSUPPORTED_";
        return prefix + "kernel=" + kernelStatus.name()
                + ",terminal=" + terminalStatus.name();
    }

    private static String hookCountFailure(String target, int count) {
        return "FAILED_FAIL_OPEN:" + hookCountDetail(target, count);
    }

    private static String hookCountDetail(String target, int count) {
        return count < 0
                ? target + "_CLASS_LOOKUP"
                : target + "_HOOK_COUNT=" + count;
    }

    interface WakeDecisionResolver {
        WakeDecision decide(ResidencyTarget target, WakeSource source);
    }

    interface ElapsedRealtimeClock {
        long elapsedRealtime();
    }

    interface WakeDiagnosticsRecorder {
        void recordDecision(
                HookEvent event,
                WakeDecision decision,
                WakeThrottleState.Outcome throttleOutcome);

        void recordFailOpen(HookEvent event);

        void recordUnparsedArguments();
    }

    private static final class DefaultWakeDiagnosticsRecorder
            implements WakeDiagnosticsRecorder {
        @Override
        public void recordDecision(
                HookEvent event,
                WakeDecision decision,
                WakeThrottleState.Outcome throttleOutcome) {
            recordWakeDecision(event, decision, throttleOutcome);
        }

        @Override
        public void recordFailOpen(HookEvent event) {
            HookDiagnostics.recordEventFromLockedPath(event, "fail_open");
        }

        @Override
        public void recordUnparsedArguments() {
            HookDiagnostics.recordRawHookHit(
                    HookTargetIds.HANS_WAKE_DISPATCH,
                    false,
                    false,
                    "hook_arguments_unparsed");
        }
    }

    private enum RuntimeResult {
        PASSED,
        BLOCKED,
        FAIL_OPEN;

        private boolean blocksWake() { return this == BLOCKED; }
    }

    private static final class WakeFrame {
        private final int uid;
        private final WakeSource source;
        private final boolean bypassAllSources;

        private WakeFrame(
                int uid,
                WakeSource source,
                boolean bypassAllSources) {
            this.uid = uid;
            this.source = source;
            this.bypassAllSources = bypassAllSources;
        }

        private static WakeFrame unknownKernel(int uid) {
            return new WakeFrame(uid, null, true);
        }

        private boolean matches(int candidateUid, WakeSource candidateSource) {
            // An isolated UID cannot be safely associated with an owning application
            // from these callback arguments alone. Only an exact UID can inherit the
            // upstream decision; every other terminal callback is evaluated itself.
            if (uid != candidateUid) return false;
            if (bypassAllSources) return true;
            return source == candidateSource;
        }
    }
}
