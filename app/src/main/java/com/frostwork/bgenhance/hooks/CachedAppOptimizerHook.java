package com.frostwork.bgenhance.hooks;

import com.frostwork.bgenhance.Decision;
import com.frostwork.bgenhance.FeatureHook;
import com.frostwork.bgenhance.FeatureIds;
import com.frostwork.bgenhance.HookDiagnostics;
import com.frostwork.bgenhance.HookEvent;
import com.frostwork.bgenhance.HookResidencyRuntime;
import com.frostwork.bgenhance.HookTargetIds;
import com.frostwork.bgenhance.HookUtils;
import com.frostwork.bgenhance.ModuleSettings;
import com.frostwork.bgenhance.ResidencyDecisionReporter;
import com.frostwork.bgenhance.residency.decision.DecisionReason;
import com.frostwork.bgenhance.residency.decision.FreezeContext;
import com.frostwork.bgenhance.residency.decision.FreezeDecision;
import com.frostwork.bgenhance.residency.decision.KillContext;
import com.frostwork.bgenhance.residency.decision.KillDecision;
import com.frostwork.bgenhance.residency.model.FreezeSource;
import com.frostwork.bgenhance.residency.runtime.ResidencyTarget;
import io.github.libxposed.api.XposedInterface;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.Objects;

/**
 * Gates AOSP's native CachedAppOptimizer freezer and cached-freeze-kill paths.
 *
 * <p>Primary hooks target ColorOS's {@code CachedAppOptimizerExtImpl} ({@code checkFreezeProc}
 * and {@code inCachedFreezeKillWhiteList}), with a fallback to AOSP
 * {@code CachedAppOptimizer#freezeAppAsyncInternalLSP} when the vendor extension is absent.
 * Returns {@link HookTargetIds#STATUS_NOT_APPLICABLE_ROM_ABSENT} on ROMs lacking both classes.
 */
public final class CachedAppOptimizerHook implements FeatureHook {
    static final String EXT_CLASS = "com.android.server.am.CachedAppOptimizerExtImpl";
    static final String OPTIMIZER_CLASS = "com.android.server.am.CachedAppOptimizer";
    private static final String PROCESS_RECORD_CLASS = "com.android.server.am.ProcessRecord";
    private static final int PER_USER_RANGE = 100_000;
    private static final int FIRST_APPLICATION_APP_ID = 10_000;
    private static final int FIRST_ISOLATED_APP_ID = 90_000;
    private static final int LAST_ISOLATED_APP_ID = 99_999;

    private final FreezeDecisionResolver freezeResolver;
    private final KillDecisionResolver killResolver;
    private final LegacyGlobalEvaluator legacyEvaluator;
    private final DiagnosticsRecorder diagnosticsRecorder;
    private final HookInstaller hookInstaller;
    private volatile ProcessRecordAccessors accessors;
    private volatile boolean active;

    public CachedAppOptimizerHook() {
        this(
                CachedAppOptimizerHook::decideFreeze,
                CachedAppOptimizerHook::decideKill,
                CachedAppOptimizerHook::evaluateLegacyGlobal,
                new DefaultDiagnosticsRecorder(),
                HookUtils::hookMatching,
                false);
    }

    CachedAppOptimizerHook(
            FreezeDecisionResolver freezeResolver,
            KillDecisionResolver killResolver,
            LegacyGlobalEvaluator legacyEvaluator,
            DiagnosticsRecorder diagnosticsRecorder,
            HookInstaller hookInstaller,
            boolean active) {
        this.freezeResolver = Objects.requireNonNull(freezeResolver, "freezeResolver");
        this.killResolver = Objects.requireNonNull(killResolver, "killResolver");
        this.legacyEvaluator = Objects.requireNonNull(legacyEvaluator, "legacyEvaluator");
        this.diagnosticsRecorder = Objects.requireNonNull(
                diagnosticsRecorder, "diagnosticsRecorder");
        this.hookInstaller = Objects.requireNonNull(hookInstaller, "hookInstaller");
        this.active = active;
    }

    @Override public String hookTargetId() { return HookTargetIds.ANDROID_FREEZE; }
    @Override public String prefKey() { return ModuleSettings.KEY_ANDROID_FREEZE; }

    @Override
    public void shutdown() {
        active = false;
    }

    @Override
    public String install(ClassLoader loader) {
        active = false;
        accessors = null;

        Class<?> processRecordType = loadClass(PROCESS_RECORD_CLASS, loader);
        if (processRecordType == null) {
            return HookTargetIds.STATUS_NOT_APPLICABLE_ROM_ABSENT;
        }
        ProcessRecordAccessors prepared = ProcessRecordAccessors.prepare(processRecordType);

        Class<?> extClass = loadClass(EXT_CLASS, loader);
        if (extClass != null) {
            Method checkFreeze = findUniqueMethod(extClass, CachedAppOptimizerHook::isCheckFreezeProc);
            Method killWhitelist = findUniqueMethod(
                    extClass, CachedAppOptimizerHook::isKillWhiteList);
            if (checkFreeze != null || killWhitelist != null) {
                if (prepared == null) {
                    return "FAILED_FAIL_OPEN:PROCESS_RECORD_ACCESSOR";
                }
                accessors = prepared;
                int freezeCount = checkFreeze == null ? 0 : hookInstaller.hookMatching(
                        EXT_CLASS, loader, checkFreeze::equals, this::interceptCheckFreezeProc);
                int killCount = killWhitelist == null ? 0 : hookInstaller.hookMatching(
                        EXT_CLASS, loader, killWhitelist::equals, this::interceptKillWhiteList);
                if (freezeCount > 0 || killCount > 0) {
                    active = true;
                    return "INSTALLED:ext_freeze=" + Math.max(freezeCount, 0)
                            + ",ext_kill=" + Math.max(killCount, 0);
                }
                return "FAILED_FAIL_OPEN:EXT_HOOK_COUNT=0";
            }
        }

        Class<?> optimizerClass = loadClass(OPTIMIZER_CLASS, loader);
        if (optimizerClass == null) {
            return HookTargetIds.STATUS_NOT_APPLICABLE_ROM_ABSENT;
        }
        Method fallback = findUniqueMethod(
                optimizerClass, CachedAppOptimizerHook::isFreezeAsyncInternal);
        if (fallback == null) {
            return extClass == null
                    ? HookTargetIds.STATUS_NOT_APPLICABLE_ROM_ABSENT
                    : "UNSUPPORTED_SIGNATURE";
        }
        if (prepared == null) {
            return "FAILED_FAIL_OPEN:PROCESS_RECORD_ACCESSOR";
        }
        accessors = prepared;
        int count = hookInstaller.hookMatching(
                OPTIMIZER_CLASS, loader, fallback::equals, this::interceptFreezeAsyncInternal);
        if (count != 1) {
            return count < 0
                    ? "FAILED_FAIL_OPEN:OPTIMIZER_CLASS_LOOKUP"
                    : "FAILED_FAIL_OPEN:OPTIMIZER_HOOK_COUNT=" + count;
        }
        active = true;
        return "INSTALLED:fallback_freeze=1";
    }

    void prepareAccessorsForTest(Class<?> processRecordType) {
        this.accessors = ProcessRecordAccessors.prepare(processRecordType);
    }

    Object interceptCheckFreezeProc(XposedInterface.Chain chain) throws Throwable {
        if (!active) return chain.proceed();
        return handleFreezeGate(chain, Boolean.FALSE, "aosp_check_freeze");
    }

    Object interceptFreezeAsyncInternal(XposedInterface.Chain chain) throws Throwable {
        if (!active) return chain.proceed();
        return handleFreezeGate(chain, null, "aosp_freeze_async");
    }

    Object interceptKillWhiteList(XposedInterface.Chain chain) throws Throwable {
        if (!active) return chain.proceed();
        Object processRecord = HookUtils.objectArg(chain, 0);
        ResolvedProcess target = extractProcess(processRecord);
        if (target == null) return chain.proceed();
        if (isCoreUid(target.uid)) return chain.proceed();

        HookEvent event = new HookEvent(
                FeatureIds.ANDROID_FREEZE,
                1,
                target.uid,
                target.packageName,
                target.processName,
                "aosp_freeze_kill");
        KillDecision decision;
        try {
            decision = killResolver.decide(new ResidencyTarget(
                    target.packageName, target.uid, target.pid));
        } catch (Throwable error) {
            diagnosticsRecorder.recordFailOpen(event);
            return chain.proceed();
        }
        if (decision == null) {
            diagnosticsRecorder.recordFailOpen(event);
            return chain.proceed();
        }
        diagnosticsRecorder.recordKill(event, decision);
        if (decision.blocksAction()) return Boolean.TRUE;
        return chain.proceed();
    }

    private Object handleFreezeGate(
            XposedInterface.Chain chain,
            Object blockedResult,
            String scene) throws Throwable {
        Object processRecord = HookUtils.objectArg(chain, 0);
        ResolvedProcess target = extractProcess(processRecord);
        if (target == null) return chain.proceed();
        if (isCoreUid(target.uid)) return chain.proceed();

        HookEvent event = new HookEvent(
                FeatureIds.ANDROID_FREEZE,
                0,
                target.uid,
                target.packageName,
                target.processName,
                scene);
        FreezeDecision decision;
        try {
            decision = freezeResolver.decide(new ResidencyTarget(
                    target.packageName, target.uid, target.pid));
        } catch (Throwable error) {
            diagnosticsRecorder.recordFailOpen(event);
            return chain.proceed();
        }
        if (decision == null) {
            diagnosticsRecorder.recordFailOpen(event);
            return chain.proceed();
        }
        if (shouldUseLegacyGlobal(decision)) {
            try {
                LegacyDecision outcome = legacyEvaluator.evaluate(
                        ModuleSettings.KEY_ANDROID_FREEZE);
                diagnosticsRecorder.recordLegacy(
                        event, outcome == null ? "fail_open" : outcome.wireValue);
                if (outcome != null && outcome.blocked) return blockedResult;
            } catch (Throwable error) {
                diagnosticsRecorder.recordFailOpen(event);
            }
            return chain.proceed();
        }
        diagnosticsRecorder.recordFreeze(event, decision);
        if (decision.effectiveAction() == FreezeDecision.Action.BLOCK_FREEZE) {
            return blockedResult;
        }
        return chain.proceed();
    }

    private ResolvedProcess extractProcess(Object processRecord) {
        ProcessRecordAccessors current = accessors;
        if (current == null || processRecord == null) return null;
        return current.extract(processRecord);
    }

    static boolean isCheckFreezeProc(Method method) {
        if (method == null
                || !"checkFreezeProc".equals(method.getName())
                || method.getReturnType() != boolean.class
                || !Modifier.isPublic(method.getModifiers())
                || Modifier.isStatic(method.getModifiers())) {
            return false;
        }
        Class<?>[] p = method.getParameterTypes();
        return p.length == 1 && PROCESS_RECORD_CLASS.equals(p[0].getName());
    }

    static boolean isKillWhiteList(Method method) {
        if (method == null
                || !"inCachedFreezeKillWhiteList".equals(method.getName())
                || method.getReturnType() != boolean.class
                || !Modifier.isPublic(method.getModifiers())
                || Modifier.isStatic(method.getModifiers())) {
            return false;
        }
        Class<?>[] p = method.getParameterTypes();
        return p.length == 1 && PROCESS_RECORD_CLASS.equals(p[0].getName());
    }

    static boolean isFreezeAsyncInternal(Method method) {
        if (method == null
                || !"freezeAppAsyncInternalLSP".equals(method.getName())
                || method.getReturnType() != void.class
                || Modifier.isStatic(method.getModifiers())) {
            return false;
        }
        Class<?>[] p = method.getParameterTypes();
        return p.length == 3
                && PROCESS_RECORD_CLASS.equals(p[0].getName())
                && p[1] == long.class
                && p[2] == boolean.class;
    }

    static boolean shouldUseLegacyGlobal(FreezeDecision decision) {
        if (decision == null) return false;
        DecisionReason reason = decision.trace().reason();
        return reason == DecisionReason.RESIDENCY_DISABLED
                || reason == DecisionReason.UNMANAGED_APPLICATION
                || reason == DecisionReason.RULE_DISABLED
                || reason == DecisionReason.SYSTEM_MODE;
    }

    private static FreezeDecision decideFreeze(ResidencyTarget target) {
        return HookResidencyRuntime.decideFreeze(new FreezeContext(
                target,
                FreezeSource.NORMAL,
                FeatureIds.ANDROID_FREEZE,
                HookTargetIds.ANDROID_FREEZE));
    }

    private static KillDecision decideKill(ResidencyTarget target) {
        return HookResidencyRuntime.decideKill(
                new KillContext(
                        target,
                        KillContext.Path.OSENSE_PER_PROCESS,
                        FeatureIds.ANDROID_FREEZE,
                        HookTargetIds.ANDROID_FREEZE),
                ModuleSettings.KEY_ANDROID_FREEZE,
                ModuleSettings.defaultFor(ModuleSettings.KEY_ANDROID_FREEZE));
    }

    private static LegacyDecision evaluateLegacyGlobal(String prefKey) {
        Decision.LockedResult result = Decision.evaluateFromLockedPath(prefKey);
        return new LegacyDecision(result.blocked(), result.wireValue());
    }

    private static boolean isCoreUid(int uid) {
        return uid < 0 || (uid % PER_USER_RANGE) < FIRST_APPLICATION_APP_ID;
    }

    private static boolean isIsolatedUid(int uid) {
        if (uid < 0) return false;
        int appId = uid % PER_USER_RANGE;
        return appId >= FIRST_ISOLATED_APP_ID && appId <= LAST_ISOLATED_APP_ID;
    }

    private static Class<?> loadClass(String name, ClassLoader loader) {
        try {
            return Class.forName(name, false, loader);
        } catch (ClassNotFoundException | LinkageError | RuntimeException ignored) {
            return null;
        }
    }

    private static Method findUniqueMethod(
            Class<?> owner, HookUtils.MethodMatcher matcher) {
        Method found = null;
        try {
            for (Method method : owner.getDeclaredMethods()) {
                if (!matcher.matches(method)) continue;
                if (found != null) return null;
                found = method;
            }
        } catch (LinkageError | RuntimeException ignored) {
            return null;
        }
        return found;
    }

    private static Field findField(Class<?> type, String name, Class<?> expectedType) {
        for (Class<?> current = type; current != null; current = current.getSuperclass()) {
            try {
                Field field = current.getDeclaredField(name);
                if (Modifier.isStatic(field.getModifiers())) continue;
                if (expectedType != null && field.getType() != expectedType) continue;
                field.setAccessible(true);
                return field;
            } catch (NoSuchFieldException ignored) {
                // Continue walking hierarchy.
            } catch (LinkageError | RuntimeException ignored) {
                return null;
            }
        }
        return null;
    }

    private static Method findNoArgMethod(Class<?> type, String name, Class<?> returnType) {
        for (Class<?> current = type; current != null; current = current.getSuperclass()) {
            try {
                Method method = current.getDeclaredMethod(name);
                if (Modifier.isStatic(method.getModifiers())
                        || method.getReturnType() != returnType) {
                    continue;
                }
                method.setAccessible(true);
                return method;
            } catch (NoSuchMethodException ignored) {
                // Continue walking hierarchy.
            } catch (LinkageError | RuntimeException ignored) {
                return null;
            }
        }
        return null;
    }

    private static boolean isNonBlank(String value) {
        if (value == null) return false;
        for (int i = 0; i < value.length(); i++) {
            if (!Character.isWhitespace(value.charAt(i))) return true;
        }
        return false;
    }

    interface FreezeDecisionResolver {
        FreezeDecision decide(ResidencyTarget target);
    }

    interface KillDecisionResolver {
        KillDecision decide(ResidencyTarget target);
    }

    interface LegacyGlobalEvaluator {
        LegacyDecision evaluate(String prefKey);
    }

    static final class LegacyDecision {
        static final LegacyDecision PASSED = new LegacyDecision(false, "passed");
        static final LegacyDecision BLOCKED = new LegacyDecision(true, "blocked");

        final boolean blocked;
        final String wireValue;

        LegacyDecision(boolean blocked, String wireValue) {
            this.blocked = blocked;
            this.wireValue = wireValue;
        }
    }

    interface HookInstaller {
        int hookMatching(
                String className,
                ClassLoader loader,
                HookUtils.MethodMatcher matcher,
                XposedInterface.Hooker hooker);
    }

    interface DiagnosticsRecorder {
        void recordFreeze(HookEvent event, FreezeDecision decision);
        void recordKill(HookEvent event, KillDecision decision);
        void recordLegacy(HookEvent event, String wireValue);
        void recordFailOpen(HookEvent event);
    }

    private static final class DefaultDiagnosticsRecorder implements DiagnosticsRecorder {
        @Override
        public void recordFreeze(HookEvent event, FreezeDecision decision) {
            try {
                ResidencyDecisionReporter.recordFreezeFromLockedPath(event, decision);
            } catch (Throwable ignored) {}
        }

        @Override
        public void recordKill(HookEvent event, KillDecision decision) {
            try {
                ResidencyDecisionReporter.recordKillFromLockedPath(event, decision);
            } catch (Throwable ignored) {}
        }

        @Override
        public void recordLegacy(HookEvent event, String wireValue) {
            try {
                HookDiagnostics.recordEventFromLockedPath(
                        event, wireValue == null ? "fail_open" : wireValue);
            } catch (Throwable ignored) {}
        }

        @Override
        public void recordFailOpen(HookEvent event) {
            try {
                HookDiagnostics.recordEventFromLockedPath(event, "fail_open");
            } catch (Throwable ignored) {}
        }
    }

    static final class ResolvedProcess {
        final int uid;
        final int pid;
        final String packageName;
        final String processName;

        ResolvedProcess(int uid, int pid, String packageName, String processName) {
            this.uid = uid;
            this.pid = pid;
            this.packageName = packageName;
            this.processName = processName;
        }
    }

    private static final class ProcessRecordAccessors {
        private final Field infoField;
        private final Field procUidField;
        private final Field procNameField;
        private final Field pidField;
        private final Method getPidMethod;
        private final Field appPackageField;
        private final Field appUidField;

        private ProcessRecordAccessors(
                Field infoField,
                Field procUidField,
                Field procNameField,
                Field pidField,
                Method getPidMethod,
                Field appPackageField,
                Field appUidField) {
            this.infoField = infoField;
            this.procUidField = procUidField;
            this.procNameField = procNameField;
            this.pidField = pidField;
            this.getPidMethod = getPidMethod;
            this.appPackageField = appPackageField;
            this.appUidField = appUidField;
        }

        static ProcessRecordAccessors prepare(Class<?> processRecordType) {
            if (processRecordType == null) return null;
            Field info = findField(processRecordType, "info", null);
            if (info == null) return null;
            Class<?> appInfoType = info.getType();
            Field appPackage = findField(appInfoType, "packageName", String.class);
            Field appUid = findField(appInfoType, "uid", int.class);
            if (appPackage == null || appUid == null) return null;
            Field procUid = findField(processRecordType, "uid", int.class);
            Field procName = findField(processRecordType, "processName", String.class);
            Field pidField = findField(processRecordType, "mPid", int.class);
            Method getPid = findNoArgMethod(processRecordType, "getPid", int.class);
            return new ProcessRecordAccessors(
                    info, procUid, procName, pidField, getPid, appPackage, appUid);
        }

        ResolvedProcess extract(Object processRecord) {
            try {
                Object appInfo = infoField.get(processRecord);
                if (appInfo == null) return null;
                Object rawPackage = appPackageField.get(appInfo);
                if (!(rawPackage instanceof String) || !isNonBlank((String) rawPackage)) {
                    return null;
                }
                String packageName = (String) rawPackage;
                int hostUid = appUidField.getInt(appInfo);
                int uid = procUidField != null ? procUidField.getInt(processRecord) : hostUid;
                if (uid < 0) uid = hostUid;
                if (isIsolatedUid(uid)
                        && hostUid >= 0
                        && !isIsolatedUid(hostUid)
                        && hostUid / PER_USER_RANGE == uid / PER_USER_RANGE) {
                    uid = hostUid;
                }
                if (uid < 0) return null;
                String processName = packageName;
                if (procNameField != null) {
                    Object rawName = procNameField.get(processRecord);
                    if (rawName instanceof String && isNonBlank((String) rawName)) {
                        processName = (String) rawName;
                    }
                }
                int pid = ResidencyTarget.UNKNOWN_PID;
                if (getPidMethod != null) {
                    Object rawPid = getPidMethod.invoke(processRecord);
                    if (rawPid instanceof Integer && ((Integer) rawPid) > 0) {
                        pid = (Integer) rawPid;
                    }
                } else if (pidField != null) {
                    int rawPid = pidField.getInt(processRecord);
                    if (rawPid > 0) pid = rawPid;
                }
                return new ResolvedProcess(uid, pid, packageName, processName);
            } catch (ReflectiveOperationException | LinkageError | RuntimeException ignored) {
                return null;
            }
        }
    }
}
