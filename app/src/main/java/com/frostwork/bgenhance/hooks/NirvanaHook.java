package com.frostwork.bgenhance.hooks;

import android.os.Bundle;
import com.frostwork.bgenhance.FeatureHook;
import com.frostwork.bgenhance.FeatureIds;
import com.frostwork.bgenhance.HookDiagnostics;
import com.frostwork.bgenhance.HookTargetIds;
import com.frostwork.bgenhance.HookUtils;
import java.lang.reflect.Method;

public final class NirvanaHook implements FeatureHook {
    private static final String CLASS_NAME = "com.android.server.am.OplusOsenseKillAction";
    private volatile boolean active;

    @Override public String hookTargetId() { return HookTargetIds.OSENSE_GROUP_CLEAN; }
    @Override public String prefKey() { return ""; }

    @Override
    public String install(ClassLoader loader) {
        active = false;
        int count = HookUtils.hookMatching(CLASS_NAME, loader, this::isTarget, chain -> {
            if (!active) return chain.proceed();
            Object value = HookUtils.objectArg(chain, 0);
            recordInvocation(value, HookDiagnostics::recordRawHookHit);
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

    private boolean isTarget(Method method) {
        Class<?>[] p = method.getParameterTypes();
        return "executeNirvanaClear".equals(method.getName()) && p.length == 1
                && Bundle.class.isAssignableFrom(p[0]) && method.getReturnType() == boolean.class;
    }

    static Mapping recordInvocation(Object value, RawHitRecorder recorder) {
        boolean parsed = value instanceof Bundle;
        Object scene = null;
        if (parsed) {
            try {
                scene = ((Bundle) value).get("scene");
            } catch (Throwable error) {
                parsed = false;
            }
        }
        try {
            recorder.record(
                    HookTargetIds.OSENSE_GROUP_CLEAN,
                    parsed,
                    false,
                    parsed ? "" : "hook_arguments_unparsed");
        } catch (Throwable ignored) {
            // Diagnostics must never change the vendor scene decision.
        }
        if (!parsed) return null;
        return scene instanceof String ? map((String) scene) : null;
    }

    private static Mapping map(String scene) {
        if ("NirvanaLowFree".equals(scene))
            return new Mapping(FeatureIds.NIRVANA, 1026);
        if ("NirvanaEnhancedLowFree".equals(scene))
            return new Mapping(FeatureIds.NIRVANA, 1033);
        if ("CamLowFree".equals(scene))
            return new Mapping(FeatureIds.CAMERA_LOW_FREE, 1028);
        if ("GameLowFree".equals(scene))
            return new Mapping(FeatureIds.GAME_LOW_FREE, 1029);
        return null;
    }

    static String status(int count) {
        if (count < 0) return "UNSUPPORTED_CLASS";
        if (count == 0) return "UNSUPPORTED_SIGNATURE";
        if (count != 1) return "UNSUPPORTED_SIGNATURE:EXPECTED=1:FOUND=" + count;
        return "INSTALLED:1";
    }

    static final class Mapping {
        final String featureId; final int code;
        Mapping(String featureId, int code) {
            this.featureId = featureId; this.code = code;
        }
    }

    interface RawHitRecorder {
        void record(
                String hookTargetId,
                boolean parsed,
                boolean identityResolved,
                String errorCode);
    }
}
