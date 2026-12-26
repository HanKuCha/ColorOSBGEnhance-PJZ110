package com.frostwork.bgenhance.hooks;

import android.os.Bundle;
import com.frostwork.bgenhance.FeatureHook;
import com.frostwork.bgenhance.FeatureIds;
import com.frostwork.bgenhance.HookDiagnostics;
import com.frostwork.bgenhance.HookEvent;
import com.frostwork.bgenhance.HookResidencyRuntime;
import com.frostwork.bgenhance.HookTargetIds;
import com.frostwork.bgenhance.HookUtils;
import com.frostwork.bgenhance.ModuleSettings;
import com.frostwork.bgenhance.ResidencyDecisionReporter;
import com.frostwork.bgenhance.hooks.osense.OsenseKillContextAdapter;
import com.frostwork.bgenhance.hooks.osense.OsenseProcessIdentity;
import com.frostwork.bgenhance.hooks.osense.OsenseProcessIdentityAdapter;
import com.frostwork.bgenhance.hooks.osense.OsenseProcessIdentityFailure;
import com.frostwork.bgenhance.hooks.osense.OsenseProcessIdentityResolution;
import com.frostwork.bgenhance.residency.decision.KillContext;
import com.frostwork.bgenhance.residency.decision.KillDecision;
import com.frostwork.bgenhance.residency.runtime.ResidencyTarget;
import io.github.libxposed.api.XposedInterface;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;

/** Per-process terminal gate for OSense kills. The callback runs while AMS locks are held. */
public final class OsenseProcessKillHook implements FeatureHook {
    private static final String CLASS_NAME = "com.android.server.am.OplusOsenseKillAction";
    private static final String KILL_CONTEXT_CLASS =
            "com.android.server.am.OplusOsenseKillAction$KillContext";
    private static final String PROCESS_INFO_CLASS = "com.android.server.am.ProcessInfo";
    private static final int EXTERNAL_KILL_CODE = 1090;
    private static final int EXTERNAL_FORCE_STOP_CODE = 1091;

    private volatile boolean active;
    private boolean accessorsPrepared = true;
    private volatile Field amsField;
    private volatile Field pidsSelfLockedField;
    private volatile Method pidsGetMethod;
    private volatile Field recordInfoField;
    private volatile Field infoUidField;
    private volatile Field infoPackageNameField;
    private volatile Field recordProcessNameField;

    @Override public String hookTargetId() { return HookTargetIds.OSENSE_PROCESS_KILL; }
    @Override public String prefKey() { return ""; }

    @Override
    public String install(ClassLoader loader) {
        active = false;
        accessorsPrepared = true;
        int count = HookUtils.hookMatching(
                CLASS_NAME, loader, this::isTarget, this::intercept);
        String result = status(count, accessorsPrepared);
        if (result.startsWith("INSTALLED")) {
            deoptimizeKnownCallers(loader);
            installOptionalExternalKillHooks(loader);
            active = true;
        }
        return result;
    }

    @Override
    public void shutdown() {
        active = false;
    }

    private boolean isTarget(Method method) {
        if (!matchesTarget(method)) return false;
        Class<?>[] parameters = method.getParameterTypes();
        boolean contextPrepared = OsenseKillContextAdapter.prepare(parameters[0]);
        boolean identityPrepared = OsenseProcessIdentityAdapter.prepare(parameters[1]);
        if (!contextPrepared || !identityPrepared) accessorsPrepared = false;
        return true;
    }

    static boolean matchesTarget(Method method) {
        if (method == null
                || !"killOneProcessLocked".equals(method.getName())
                || method.getReturnType() != void.class
                || !Modifier.isPrivate(method.getModifiers())
                || Modifier.isStatic(method.getModifiers())) {
            return false;
        }
        Class<?>[] parameters = method.getParameterTypes();
        return parameters.length == 4
                && KILL_CONTEXT_CLASS.equals(parameters[0].getName())
                && PROCESS_INFO_CLASS.equals(parameters[1].getName())
                && parameters[2] == String.class
                && parameters[3] == int.class;
    }

    private Object intercept(XposedInterface.Chain chain) throws Throwable {
        if (!active || !HookResidencyRuntime.isMasterEnabled()) return chain.proceed();
        Object contextValue = HookUtils.objectArg(chain, 0);
        Object processInfoValue = HookUtils.objectArg(chain, 1);
        String reason = HookUtils.stringArg(chain, 2);
        int subReasonCode = HookUtils.intArg(chain, 3, -1);

        OsenseKillContextAdapter.Resolution contextResolution;
        OsenseProcessIdentityResolution identityResolution;
        try {
            contextResolution = OsenseKillContextAdapter.resolve(
                    contextValue, subReasonCode);
            identityResolution = OsenseProcessIdentityAdapter.resolve(processInfoValue);
        } catch (Throwable error) {
            recordFailOpen(null, null, subReasonCode, reason);
            return chain.proceed();
        }

        if (identityResolution.failure().orElse(null)
                == OsenseProcessIdentityFailure.PROCESS_GONE) {
            return chain.proceed();
        }

        OsenseKillContextAdapter.Mapping mapping = contextResolution.mappingOrNull();
        OsenseProcessIdentity identity = identityResolution.identityOrNull();
        if (mapping == null || identity == null) {
            recordFailOpen(mapping, identity, subReasonCode, reason);
            return chain.proceed();
        }
        if (isCoreUid(identity.uid())) return chain.proceed();

        HookEvent event = event(mapping, identity, reason);
        KillDecision decision;
        try {
            KillContext context = new KillContext(
                    new ResidencyTarget(
                            identity.packageName(), identity.uid(), identity.pid()),
                    mapping.path(),
                    mapping.featureId(),
                    HookTargetIds.OSENSE_PROCESS_KILL);
            decision = mapping.hasFeatureGate()
                    ? HookResidencyRuntime.decideKill(
                            context,
                            mapping.featureKey(),
                            ModuleSettings.defaultFor(mapping.featureKey()))
                    : HookResidencyRuntime.decideKill(context);
        } catch (Throwable error) {
            recordFailOpen(mapping, identity, subReasonCode, reason);
            return chain.proceed();
        }
        if (decision == null) {
            recordFailOpen(mapping, identity, subReasonCode, reason);
            return chain.proceed();
        }

        ResidencyDecisionReporter.recordKillFromLockedPath(event, decision);
        return complete(chain::proceed, decision);
    }

    private void deoptimizeKnownCallers(ClassLoader loader) {
        try {
            Class<?> owner = Class.forName(CLASS_NAME, false, loader);
            for (Method method : owner.getDeclaredMethods()) {
                if (Modifier.isStatic(method.getModifiers())) continue;
                String name = method.getName();
                Class<?>[] params = method.getParameterTypes();
                boolean isCaller = ("killOneProcessLocked".equals(name)
                                && params.length == 3
                                && KILL_CONTEXT_CLASS.equals(params[0].getName())
                                && PROCESS_INFO_CLASS.equals(params[1].getName())
                                && params[2] == String.class)
                        || ("killCachedCleanProcLocked".equals(name)
                                && params.length == 1
                                && KILL_CONTEXT_CLASS.equals(params[0].getName()))
                        || ("killProcessGroupLocked".equals(name)
                                && params.length == 1
                                && KILL_CONTEXT_CLASS.equals(params[0].getName()));
                if (isCaller) {
                    HookUtils.deoptimize(method);
                }
            }
        } catch (ClassNotFoundException | LinkageError | RuntimeException ignored) {
            // Best-effort deoptimization; core hook remains valid.
        }
    }

    private void installOptionalExternalKillHooks(ClassLoader loader) {
        try {
            Class<?> owner = Class.forName(CLASS_NAME, false, loader);
            preparePidLookupAccessors(owner);
            HookUtils.hookMatching(
                    CLASS_NAME,
                    loader,
                    OsenseProcessKillHook::matchesExternalForceStop,
                    this::interceptExternalForceStop);
            HookUtils.hookMatching(
                    CLASS_NAME,
                    loader,
                    OsenseProcessKillHook::matchesExternalKill,
                    this::interceptExternalKill);
        } catch (ClassNotFoundException | LinkageError | RuntimeException ignored) {
            // Optional external clear entrypoints may be absent on older ROM builds.
        }
    }

    static boolean matchesExternalForceStop(Method method) {
        if (method == null
                || !"executeCommonExternalForceStop".equals(method.getName())
                || Modifier.isStatic(method.getModifiers())) {
            return false;
        }
        Class<?> ret = method.getReturnType();
        if (ret != void.class && ret != boolean.class) return false;
        Class<?>[] p = method.getParameterTypes();
        return p.length == 1 && Bundle.class.isAssignableFrom(p[0]);
    }

    static boolean matchesExternalKill(Method method) {
        if (method == null
                || !"executeCommonExternalKill".equals(method.getName())
                || Modifier.isStatic(method.getModifiers())) {
            return false;
        }
        Class<?> ret = method.getReturnType();
        if (ret != void.class && ret != boolean.class) return false;
        Class<?>[] p = method.getParameterTypes();
        return p.length == 1 && Bundle.class.isAssignableFrom(p[0]);
    }

    private Object interceptExternalForceStop(XposedInterface.Chain chain) throws Throwable {
        if (!active || !HookResidencyRuntime.isMasterEnabled()) return chain.proceed();
        Object arg = HookUtils.objectArg(chain, 0);
        if (!(arg instanceof Bundle)) return chain.proceed();
        String pkgName;
        int userId;
        String reason;
        try {
            Bundle bundle = (Bundle) arg;
            pkgName = bundle.getString("pkgName", "");
            userId = bundle.getInt("userId", -1);
            reason = bundle.getString("reason", "");
        } catch (Throwable error) {
            return chain.proceed();
        }
        if (pkgName == null || pkgName.isEmpty() || userId < 0) {
            return chain.proceed();
        }
        int uid = HookResidencyRuntime.lookupVerifiedUid(pkgName, userId);
        if (uid < 0 || isCoreUid(uid)) return chain.proceed();

        KillDecision decision;
        try {
            decision = HookResidencyRuntime.decideKill(new KillContext(
                    new ResidencyTarget(pkgName, uid, ResidencyTarget.UNKNOWN_PID),
                    KillContext.Path.OSENSE_PER_PROCESS,
                    FeatureIds.OSENSE_PER_PROCESS,
                    HookTargetIds.OSENSE_PROCESS_KILL));
        } catch (Throwable error) {
            return chain.proceed();
        }
        if (decision == null) return chain.proceed();
        HookEvent event = new HookEvent(
                FeatureIds.OSENSE_PER_PROCESS,
                EXTERNAL_FORCE_STOP_CODE,
                uid,
                pkgName,
                pkgName,
                reason == null ? "external_force_stop" : reason);
        ResidencyDecisionReporter.recordKillFromLockedPath(event, decision);
        if (decision.blocksAction()) {
            return blockedExternalReturnValue(chain);
        }
        return chain.proceed();
    }

    private Object interceptExternalKill(XposedInterface.Chain chain) throws Throwable {
        if (!active || !HookResidencyRuntime.isMasterEnabled()) return chain.proceed();
        Object arg = HookUtils.objectArg(chain, 0);
        if (!(arg instanceof Bundle)) return chain.proceed();
        int pid;
        int uid;
        String reason;
        try {
            Bundle bundle = (Bundle) arg;
            pid = bundle.getInt("pid", ResidencyTarget.UNKNOWN_PID);
            uid = bundle.getInt("uid", ResidencyTarget.UNKNOWN_UID);
            reason = bundle.getString("reason", "");
        } catch (Throwable error) {
            return chain.proceed();
        }

        String pkgName = null;
        String procName = "";
        if (pid > 0) {
            ResolvedPidRecord record = lookupPidRecord(chain.getThisObject(), pid);
            if (record != null) {
                if (uid < 0 && record.uid >= 0) uid = record.uid;
                pkgName = record.packageName;
                procName = record.processName;
            }
        }
        if (uid < 0 || isCoreUid(uid)) return chain.proceed();

        KillDecision decision;
        try {
            decision = HookResidencyRuntime.decideKill(new KillContext(
                    new ResidencyTarget(pkgName, uid, pid),
                    KillContext.Path.OSENSE_PER_PROCESS,
                    FeatureIds.OSENSE_PER_PROCESS,
                    HookTargetIds.OSENSE_PROCESS_KILL));
        } catch (Throwable error) {
            return chain.proceed();
        }
        if (decision == null) return chain.proceed();
        HookEvent event = new HookEvent(
                FeatureIds.OSENSE_PER_PROCESS,
                EXTERNAL_KILL_CODE,
                uid,
                pkgName == null ? "" : pkgName,
                procName,
                reason == null ? "external_kill" : reason);
        ResidencyDecisionReporter.recordKillFromLockedPath(event, decision);
        if (decision.blocksAction()) {
            return blockedExternalReturnValue(chain);
        }
        return chain.proceed();
    }

    private static Object blockedExternalReturnValue(XposedInterface.Chain chain) {
        if (chain != null && chain.getExecutable() instanceof Method) {
            Class<?> ret = ((Method) chain.getExecutable()).getReturnType();
            if (ret == boolean.class) return Boolean.FALSE;
        }
        return null;
    }

    private void preparePidLookupAccessors(Class<?> owner) {
        try {
            Field ams = owner.getDeclaredField("mAms");
            ams.setAccessible(true);
            Field pids = ams.getType().getDeclaredField("mPidsSelfLocked");
            pids.setAccessible(true);
            Method get = pids.getType().getMethod("get", int.class);
            get.setAccessible(true);
            Class<?> recordType = get.getReturnType();
            Field info = recordType.getDeclaredField("info");
            info.setAccessible(true);
            Field infoUid = info.getType().getField("uid");
            infoUid.setAccessible(true);
            Field infoPkg = info.getType().getField("packageName");
            infoPkg.setAccessible(true);
            Field procName = recordType.getDeclaredField("processName");
            procName.setAccessible(true);

            amsField = ams;
            pidsSelfLockedField = pids;
            pidsGetMethod = get;
            recordInfoField = info;
            infoUidField = infoUid;
            infoPackageNameField = infoPkg;
            recordProcessNameField = procName;
        } catch (ReflectiveOperationException | LinkageError | RuntimeException ignored) {
            // Optional PID lookup remains disabled; uid-bearing external kills still work.
        }
    }

    private ResolvedPidRecord lookupPidRecord(Object osenseAction, int pid) {
        Field amsF = amsField;
        Field pidsF = pidsSelfLockedField;
        Method getM = pidsGetMethod;
        Field infoF = recordInfoField;
        Field uidF = infoUidField;
        Field pkgF = infoPackageNameField;
        Field procF = recordProcessNameField;
        if (osenseAction == null || amsF == null || pidsF == null || getM == null
                || infoF == null || uidF == null || pkgF == null || procF == null) {
            return null;
        }
        try {
            Object ams = amsF.get(osenseAction);
            if (ams == null) return null;
            Object pidsMap = pidsF.get(ams);
            if (pidsMap == null) return null;
            Object record;
            synchronized (pidsMap) {
                record = getM.invoke(pidsMap, pid);
            }
            if (record == null) return null;
            Object info = infoF.get(record);
            if (info == null) return null;
            int uid = uidF.getInt(info);
            Object pkg = pkgF.get(info);
            Object proc = procF.get(record);
            return new ResolvedPidRecord(
                    uid,
                    pkg instanceof String ? (String) pkg : null,
                    proc instanceof String ? (String) proc : "");
        } catch (ReflectiveOperationException | RuntimeException ignored) {
            return null;
        }
    }

    private static final class ResolvedPidRecord {
        final int uid;
        final String packageName;
        final String processName;

        ResolvedPidRecord(int uid, String packageName, String processName) {
            this.uid = uid;
            this.packageName = packageName;
            this.processName = processName;
        }
    }

    static boolean isCoreUid(int uid) {
        return uid < 0 || (uid % 100_000) < 10_000;
    }

    static Object complete(OriginalCall originalCall, KillDecision decision) throws Throwable {
        if (decision.blocksAction()) return null;
        return originalCall.proceed();
    }

    interface OriginalCall {
        Object proceed() throws Throwable;
    }

    static String status(int count, boolean accessorsPrepared) {
        if (count < 0) return "UNSUPPORTED_CLASS";
        if (count == 0) return "UNSUPPORTED_SIGNATURE";
        if (count != 1) return "UNSUPPORTED_SIGNATURE:EXPECTED=1:FOUND=" + count;
        if (!accessorsPrepared) return "FAILED_FAIL_OPEN:ACCESSOR_PREPARE:INSTALLED=" + count;
        return "INSTALLED:1";
    }

    private static HookEvent event(
            OsenseKillContextAdapter.Mapping mapping,
            OsenseProcessIdentity identity,
            String reason) {
        String scene = mapping.scene().isEmpty() ? reason : mapping.scene();
        return new HookEvent(
                mapping.featureId(),
                mapping.code(),
                identity.uid(),
                identity.packageName(),
                identity.processName(),
                scene);
    }

    private static void recordFailOpen(
            OsenseKillContextAdapter.Mapping mapping,
            OsenseProcessIdentity identity,
            int subReasonCode,
            String reason) {
        try {
            String featureId = mapping == null
                    ? FeatureIds.OSENSE_PER_PROCESS
                    : mapping.featureId();
            int code = mapping == null ? subReasonCode : mapping.code();
            HookDiagnostics.recordEventFromLockedPath(new HookEvent(
                    featureId,
                    code,
                    identity == null ? -1 : identity.uid(),
                    identity == null ? "" : identity.packageName(),
                    identity == null ? "" : identity.processName(),
                    mapping == null || mapping.scene().isEmpty()
                            ? reason
                            : mapping.scene()), "fail_open");
        } catch (Throwable ignored) {
            // Diagnostics must never delay or change an AMS-locked kill callback.
        }
    }
}
