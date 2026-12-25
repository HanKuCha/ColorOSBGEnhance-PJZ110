package com.frostwork.bgenhance.hooks;

import com.frostwork.bgenhance.FeatureHook;
import com.frostwork.bgenhance.FeatureIds;
import com.frostwork.bgenhance.HookDiagnostics;
import com.frostwork.bgenhance.HookEvent;
import com.frostwork.bgenhance.HookResidencyRuntime;
import com.frostwork.bgenhance.HookTargetIds;
import com.frostwork.bgenhance.HookUtils;
import com.frostwork.bgenhance.ResidencyDecisionReporter;
import com.frostwork.bgenhance.hooks.hans.HansRuntime;
import com.frostwork.bgenhance.residency.decision.FreezeTimingContext;
import com.frostwork.bgenhance.residency.decision.FreezeTimingDecision;
import com.frostwork.bgenhance.residency.runtime.ResidencyTarget;
import io.github.libxposed.api.XposedInterface;
import java.lang.reflect.Method;
import java.util.Objects;

/** Per-application HANS state-transition timing override. */
public final class HansTimingHook implements FeatureHook {
    static final long MIN_DELAY_MS = 1_000L;
    static final long MAX_DELAY_MS = 86_400_000L;

    private final FreezeTimingContext.Transition transition;
    private volatile boolean active;

    public HansTimingHook(FreezeTimingContext.Transition transition) {
        this.transition = Objects.requireNonNull(transition, "transition");
    }

    public static HansTimingHook rToM() {
        return new HansTimingHook(FreezeTimingContext.Transition.R_TO_M);
    }

    public static HansTimingHook mToF() {
        return new HansTimingHook(FreezeTimingContext.Transition.M_TO_F);
    }

    @Override
    public String hookTargetId() {
        return transition == FreezeTimingContext.Transition.R_TO_M
                ? HookTargetIds.HANS_R_TO_M_TIMING
                : HookTargetIds.HANS_M_TO_F_TIMING;
    }

    @Override public String prefKey() { return ""; }

    @Override
    public String install(ClassLoader loader) {
        active = false;
        HansRuntime.Capability capability = capability();
        HansRuntime.CapabilityMatrix matrix = HansRuntime.inspect(loader);
        HansRuntime.Status capabilityStatus = matrix.status(capability);
        if (capabilityStatus != HansRuntime.Status.AVAILABLE) {
            return capabilityStatus(capabilityStatus);
        }
        Method target = matrix.methodOrNull(capability);
        if (target == null || !HansRuntime.matches(capability, target)) {
            return "FAILED_FAIL_OPEN:CAPABILITY_METHOD_UNAVAILABLE";
        }
        int count = HookUtils.hookMatching(
                target.getDeclaringClass().getName(),
                loader,
                target::equals,
                this::intercept);
        String result = installationStatus(count);
        if (result.startsWith("INSTALLED")) {
            active = true;
        }
        return result;
    }

    @Override
    public void shutdown() {
        active = false;
    }

    private Object intercept(XposedInterface.Chain chain) throws Throwable {
        if (!active) return chain.proceed();
        ResidencyTarget target = target(chain);
        FreezeTimingDecision[] evaluated = { null };
        boolean[] outOfRange = { false };
        Object result;
        try {
            result = complete(chain::proceed, () -> {
                FreezeTimingDecision decision = decide(target);
                evaluated[0] = decision;
                if (decision != null
                        && decision.effectiveAction()
                                == FreezeTimingDecision.Action.APPLY_CUSTOM_TIMING
                        && !isValidDelay(decision.delayMs())) {
                    outOfRange[0] = true;
                }
                return decision;
            });
        } catch (Throwable error) {
            recordRawHit(target);
            throw error;
        }
        if (outOfRange[0] || !recordDecision(target, evaluated[0])) recordRawHit(target);
        return result;
    }

    private FreezeTimingDecision decide(ResidencyTarget target) {
        if (target == null) return null;
        FreezeTimingContext context = new FreezeTimingContext(
                target,
                transition,
                "",
                hookTargetId());
        return HookResidencyRuntime.decideFreezeTiming(context);
    }

    private void recordRawHit(ResidencyTarget target) {
        try {
            boolean parsed = target != null;
            HookDiagnostics.recordRawHookHit(
                    hookTargetId(),
                    parsed ? target.uid() : ResidencyTarget.UNKNOWN_UID,
                    parsed ? target.packageName() : "",
                    parsed,
                    parsed,
                    parsed ? "" : "hook_arguments_unparsed");
        } catch (Throwable ignored) {
            // Diagnostics must not change a HANS timing query.
        }
    }

    private boolean recordDecision(ResidencyTarget target, FreezeTimingDecision decision) {
        if (!producesStandardEvent(transition, target, decision)) return false;
        try {
            ResidencyDecisionReporter.recordFreezeTimingFromLockedPath(
                    new HookEvent(
                            FeatureIds.HANS_FREEZE_TIMING,
                            0,
                            target.uid(),
                            target.packageName(),
                            target.packageName(),
                            "r_to_m_timing"),
                    decision);
        } catch (Throwable ignored) {
            // Diagnostics must not change a HANS timing query.
        }
        return true;
    }

    static boolean producesStandardEvent(
            FreezeTimingContext.Transition transition,
            ResidencyTarget target,
            FreezeTimingDecision decision) {
        return transition == FreezeTimingContext.Transition.R_TO_M
                && target != null
                && decision != null;
    }

    HansRuntime.Capability capability() {
        return transition == FreezeTimingContext.Transition.R_TO_M
                ? HansRuntime.Capability.R_TO_M_TIMING
                : HansRuntime.Capability.M_TO_F_TIMING;
    }

    static ResidencyTarget target(int uid, String packageName) {
        if (uid < 0 || packageName == null || packageName.isEmpty()) return null;
        return new ResidencyTarget(packageName, uid, ResidencyTarget.UNKNOWN_PID);
    }

    static ResidencyTarget target(XposedInterface.Chain chain) {
        Object uid = HookUtils.objectArg(chain, 0);
        Object packageName = HookUtils.objectArg(chain, 1);
        if (!(uid instanceof Integer) || !(packageName instanceof String)) return null;
        return target((Integer) uid, (String) packageName);
    }

    static Object complete(
            OriginalCall originalCall,
            DecisionCall decisionCall) throws Throwable {
        Object originalResult = originalCall.proceed();
        if (!(originalResult instanceof Long)) return originalResult;
        FreezeTimingDecision decision;
        try {
            decision = decisionCall.decide();
        } catch (Throwable ignored) {
            return originalResult;
        }
        if (decision == null
                || decision.effectiveAction()
                != FreezeTimingDecision.Action.APPLY_CUSTOM_TIMING) {
            return originalResult;
        }
        long delayMs = decision.delayMs();
        return isValidDelay(delayMs) ? delayMs : originalResult;
    }

    static boolean isValidDelay(long delayMs) {
        return delayMs >= MIN_DELAY_MS && delayMs <= MAX_DELAY_MS;
    }

    static String capabilityStatus(HansRuntime.Status status) {
        if (status == HansRuntime.Status.LOOKUP_FAILED) {
            return "FAILED_FAIL_OPEN:" + status.name();
        }
        return "UNSUPPORTED_" + status.name();
    }

    static String installationStatus(int count) {
        if (count < 0) return "UNSUPPORTED_CLASS";
        if (count == 0) return "FAILED_FAIL_OPEN:HOOK_NOT_INSTALLED";
        if (count != 1) return "FAILED_FAIL_OPEN:UNEXPECTED_HOOK_COUNT=" + count;
        return "INSTALLED:1";
    }

    interface OriginalCall {
        Object proceed() throws Throwable;
    }

    interface DecisionCall {
        FreezeTimingDecision decide() throws Throwable;
    }
}
