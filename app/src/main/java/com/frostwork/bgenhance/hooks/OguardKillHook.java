package com.frostwork.bgenhance.hooks;

import com.frostwork.bgenhance.FeatureHook;
import com.frostwork.bgenhance.FeatureIds;
import com.frostwork.bgenhance.HookDiagnostics;
import com.frostwork.bgenhance.HookEvent;
import com.frostwork.bgenhance.HookResidencyRuntime;
import com.frostwork.bgenhance.HookTargetIds;
import com.frostwork.bgenhance.HookUtils;
import com.frostwork.bgenhance.ModuleSettings;
import com.frostwork.bgenhance.ResidencyDecisionReporter;
import com.frostwork.bgenhance.hooks.oguard.OguardTargetAdapter;
import com.frostwork.bgenhance.residency.decision.KillContext;
import com.frostwork.bgenhance.residency.decision.KillDecision;
import java.lang.reflect.Method;

public final class OguardKillHook implements FeatureHook {
    private static final String CLASS_NAME = "com.android.server.hans.oguard.policy.AppPowerPolicy";
    private volatile boolean active;

    @Override public String hookTargetId() { return HookTargetIds.OGUARD_KILL; }
    @Override public String prefKey() { return ModuleSettings.KEY_OGUARD_KILL; }

    @Override
    public String install(ClassLoader loader) {
        active = false;
        int count = HookUtils.hookMatching(CLASS_NAME, loader, this::isTarget, chain -> {
            if (!active) return chain.proceed();
            int uid = -1;
            String pkg = "";
            String reason = "";
            KillDecision decision;
            try {
                uid = HookUtils.intArg(chain, 0, -1);
                pkg = HookUtils.stringArg(chain, 1);
                reason = HookUtils.stringArg(chain, 2);
                decision = HookResidencyRuntime.decideKill(
                        new KillContext(
                                OguardTargetAdapter.from(pkg, uid),
                                KillContext.Path.OGUARD_KILL,
                                FeatureIds.OGUARD_KILL,
                                HookTargetIds.OGUARD_KILL),
                        prefKey(),
                        ModuleSettings.defaultFor(prefKey()));
            } catch (Throwable error) {
                recordFailOpen(uid, pkg, reason);
                return chain.proceed();
            }
            if (decision == null) {
                recordFailOpen(uid, pkg, reason);
                return chain.proceed();
            }
            HookEvent event = new HookEvent(FeatureIds.OGUARD_KILL, 502, uid, pkg, pkg, reason);
            ResidencyDecisionReporter.recordKillFromLockedPath(event, decision);
            if (decision.blocksAction()) return true;
            return chain.proceed();
        });
        String result = status(count);
        if (result.startsWith("INSTALLED")) {
            active = true;
        }
        return result;
    }

    @Override
    public void shutdown() {
        active = false;
    }

    private static void recordFailOpen(int uid, String pkg, String reason) {
        try {
            HookDiagnostics.recordEventFromLockedPath(
                    new HookEvent(FeatureIds.OGUARD_KILL, 502, uid, pkg, pkg, reason),
                    "fail_open");
        } catch (Throwable ignored) {
            // Diagnostics must never alter OGuard policy execution.
        }
    }

    private boolean isTarget(Method method) {
        String name = method.getName();
        if (!("tryKillApp".equals(name) || "tryKillAbnormalAudioApp".equals(name))) return false;
        Class<?>[] p = method.getParameterTypes();
        return p.length == 3 && p[0] == int.class && p[1] == String.class && p[2] == String.class
                && method.getReturnType() == boolean.class;
    }

    static String status(int count) {
        if (count < 0) return "UNSUPPORTED_CLASS";
        if (count == 0) return "UNSUPPORTED_SIGNATURE";
        if (count != 2) return "UNSUPPORTED_SIGNATURE:EXPECTED=2:FOUND=" + count;
        return "INSTALLED:2";
    }
}
