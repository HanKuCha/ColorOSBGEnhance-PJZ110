package com.frostwork.bgenhance.hooks;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import com.frostwork.bgenhance.FeatureIds;
import com.frostwork.bgenhance.HookEvent;
import com.frostwork.bgenhance.HookTargetIds;
import com.frostwork.bgenhance.ModuleSettings;
import com.frostwork.bgenhance.residency.decision.FreezeContext;
import com.frostwork.bgenhance.residency.decision.FreezeDecision;
import com.frostwork.bgenhance.residency.decision.KillContext;
import com.frostwork.bgenhance.residency.decision.KillDecision;
import com.frostwork.bgenhance.residency.decision.ResidencyDecisionEngine;
import com.frostwork.bgenhance.residency.model.AppResidencyPolicy;
import com.frostwork.bgenhance.residency.model.FreezePolicy;
import com.frostwork.bgenhance.residency.model.FreezeSource;
import com.frostwork.bgenhance.residency.model.KillPolicy;
import com.frostwork.bgenhance.residency.model.RefreezePolicy;
import com.frostwork.bgenhance.residency.model.ResidencyMode;
import com.frostwork.bgenhance.residency.model.ResourcePolicy;
import com.frostwork.bgenhance.residency.model.WakePolicy;
import com.frostwork.bgenhance.residency.runtime.ResidencyIdentityIndex;
import com.frostwork.bgenhance.residency.runtime.ResidencyTarget;
import com.frostwork.bgenhance.residency.runtime.RuntimeConfigSnapshot;
import io.github.libxposed.api.XposedInterface;
import java.lang.reflect.Executable;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.Test;

public final class CachedAppOptimizerHookTest {
    private static final String PKG = "com.example.chat";
    private static final int UID = 10_234;
    private static final int ISOLATED_UID = 99_012;

    @Test
    public void checkFreezeProcBlocksManagedAppWithResidencyFreezePolicy() throws Throwable {
        RecordingDiagnostics diagnostics = new RecordingDiagnostics();
        CachedAppOptimizerHook hook = new CachedAppOptimizerHook(
                target -> decideFreeze(target, freezeBlockPolicy()),
                target -> decideKill(target, KillPolicy.none(), false),
                pref -> CachedAppOptimizerHook.LegacyDecision.PASSED,
                diagnostics,
                (cls, loader, matcher, hooker) -> 1,
                true);
        hook.prepareAccessorsForTest(FakeProcessRecord.class);

        FakeProcessRecord proc = new FakeProcessRecord(
                new FakeAppInfo(PKG, UID), UID, PKG, 4201);
        FakeChain chain = new FakeChain(Boolean.TRUE, proc);

        assertEquals(Boolean.FALSE, hook.interceptCheckFreezeProc(chain));
        assertEquals(0, chain.proceedCalls.get());
        assertEquals(1, diagnostics.freezes.size());
        assertEquals(UID, diagnostics.freezes.get(0).uid);
        assertEquals(PKG, diagnostics.freezes.get(0).packageName);
    }

    @Test
    public void checkFreezeProcFallsBackToGlobalToggleForUnmanagedApps() throws Throwable {
        RecordingDiagnostics diagnostics = new RecordingDiagnostics();
        CachedAppOptimizerHook hook = new CachedAppOptimizerHook(
                target -> decideFreeze(target, null),
                target -> decideKill(target, KillPolicy.none(), false),
                pref -> CachedAppOptimizerHook.LegacyDecision.BLOCKED,
                diagnostics,
                (cls, loader, matcher, hooker) -> 1,
                true);
        hook.prepareAccessorsForTest(FakeProcessRecord.class);

        FakeProcessRecord proc = new FakeProcessRecord(
                new FakeAppInfo("com.example.other", 10_555), 10_555, "com.example.other", 4202);
        FakeChain chain = new FakeChain(Boolean.TRUE, proc);

        assertEquals(Boolean.FALSE, hook.interceptCheckFreezeProc(chain));
        assertEquals(0, chain.proceedCalls.get());
        assertEquals(1, diagnostics.legacy.size());
    }

    @Test
    public void isolatedProcessResolvesToHostUidForFreezeAndKillProtection() throws Throwable {
        RecordingDiagnostics diagnostics = new RecordingDiagnostics();
        CachedAppOptimizerHook hook = new CachedAppOptimizerHook(
                target -> decideFreeze(target, freezeBlockPolicy()),
                target -> decideKill(target, KillPolicy.all(), false),
                pref -> CachedAppOptimizerHook.LegacyDecision.PASSED,
                diagnostics,
                (cls, loader, matcher, hooker) -> 1,
                true);
        hook.prepareAccessorsForTest(FakeProcessRecord.class);

        FakeProcessRecord isolated = new FakeProcessRecord(
                new FakeAppInfo(PKG, UID), ISOLATED_UID, PKG + ":sandboxed", 4300);

        FakeChain freezeChain = new FakeChain(Boolean.TRUE, isolated);
        assertEquals(Boolean.FALSE, hook.interceptCheckFreezeProc(freezeChain));
        assertEquals(0, freezeChain.proceedCalls.get());

        FakeChain killChain = new FakeChain(Boolean.FALSE, isolated);
        assertEquals(Boolean.TRUE, hook.interceptKillWhiteList(killChain));
        assertEquals(0, killChain.proceedCalls.get());
        assertEquals(UID, diagnostics.kills.get(0).uid);
    }

    @Test
    public void coreSystemUidsBypassWithoutDecisionOrDiagnostics() throws Throwable {
        AtomicInteger calls = new AtomicInteger();
        RecordingDiagnostics diagnostics = new RecordingDiagnostics();
        CachedAppOptimizerHook hook = new CachedAppOptimizerHook(
                target -> {
                    calls.incrementAndGet();
                    return decideFreeze(target, freezeBlockPolicy());
                },
                target -> {
                    calls.incrementAndGet();
                    return decideKill(target, KillPolicy.all(), true);
                },
                pref -> CachedAppOptimizerHook.LegacyDecision.BLOCKED,
                diagnostics,
                (cls, loader, matcher, hooker) -> 1,
                true);
        hook.prepareAccessorsForTest(FakeProcessRecord.class);

        FakeProcessRecord systemProc = new FakeProcessRecord(
                new FakeAppInfo("android", 1_000), 1_000, "system", 100);
        FakeChain freezeChain = new FakeChain(Boolean.TRUE, systemProc);
        FakeChain killChain = new FakeChain(Boolean.FALSE, systemProc);

        assertEquals(Boolean.TRUE, hook.interceptCheckFreezeProc(freezeChain));
        assertEquals(Boolean.FALSE, hook.interceptKillWhiteList(killChain));
        assertEquals(1, freezeChain.proceedCalls.get());
        assertEquals(1, killChain.proceedCalls.get());
        assertEquals(0, calls.get());
        assertTrue(diagnostics.isEmpty());
    }

    @Test
    public void fallbackFreezeAsyncReturnsNullWhenBlockedAndPassesAfterShutdown() throws Throwable {
        RecordingDiagnostics diagnostics = new RecordingDiagnostics();
        CachedAppOptimizerHook hook = new CachedAppOptimizerHook(
                target -> decideFreeze(target, freezeBlockPolicy()),
                target -> decideKill(target, KillPolicy.none(), false),
                pref -> CachedAppOptimizerHook.LegacyDecision.PASSED,
                diagnostics,
                (cls, loader, matcher, hooker) -> 1,
                true);
        hook.prepareAccessorsForTest(FakeProcessRecord.class);

        FakeProcessRecord proc = new FakeProcessRecord(
                new FakeAppInfo(PKG, UID), UID, PKG, 4401);
        FakeChain blockedChain = new FakeChain("proceeded", proc, 0L, false);
        assertNull(hook.interceptFreezeAsyncInternal(blockedChain));
        assertEquals(0, blockedChain.proceedCalls.get());

        hook.shutdown();
        FakeChain afterShutdown = new FakeChain("proceeded", proc, 0L, false);
        assertEquals("proceeded", hook.interceptFreezeAsyncInternal(afterShutdown));
        assertEquals(1, afterShutdown.proceedCalls.get());
    }

    @Test
    public void installReturnsNotApplicableWhenFreezerClassesAbsent() {
        ClassLoader hiding = new ClassLoader(getClass().getClassLoader()) {
            @Override
            protected Class<?> loadClass(String name, boolean resolve)
                    throws ClassNotFoundException {
                if (CachedAppOptimizerHook.EXT_CLASS.equals(name)
                        || CachedAppOptimizerHook.OPTIMIZER_CLASS.equals(name)) {
                    throw new ClassNotFoundException(name);
                }
                return super.loadClass(name, resolve);
            }
        };

        String status = new CachedAppOptimizerHook().install(hiding);
        assertEquals(HookTargetIds.STATUS_NOT_APPLICABLE_ROM_ABSENT, status);
    }

    private static FreezePolicy freezeBlockPolicy() {
        return new FreezePolicy(
                false,
                false,
                false,
                false,
                false,
                0L,
                0L,
                true,
                false,
                false);
    }

    private static FreezeDecision decideFreeze(
            ResidencyTarget target, FreezePolicy freezePolicy) {
        Map<String, AppResidencyPolicy> policies = freezePolicy == null
                ? Map.of()
                : Map.of(PKG, new AppResidencyPolicy(
                        PKG,
                        true,
                        ResidencyMode.CUSTOM,
                        KillPolicy.none(),
                        freezePolicy,
                        WakePolicy.allowAll(),
                        ResourcePolicy.followSystem(),
                        RefreezePolicy.followSystem()));
        RuntimeConfigSnapshot snapshot = RuntimeConfigSnapshot.available(
                1L, true, true, false, 1L, policies);
        ResidencyIdentityIndex identities = ResidencyIdentityIndex.build(
                snapshot, Map.of(PKG, UID));
        return new ResidencyDecisionEngine(snapshot, identities, 1L).decideFreeze(
                new FreezeContext(
                        target,
                        FreezeSource.NORMAL,
                        FeatureIds.ANDROID_FREEZE,
                        HookTargetIds.ANDROID_FREEZE));
    }

    private static KillDecision decideKill(
            ResidencyTarget target, KillPolicy killPolicy, boolean globalProtect) {
        AppResidencyPolicy policy = new AppResidencyPolicy(
                PKG,
                true,
                ResidencyMode.CUSTOM,
                killPolicy,
                FreezePolicy.followSystem(),
                WakePolicy.allowAll(),
                ResourcePolicy.followSystem(),
                RefreezePolicy.followSystem());
        RuntimeConfigSnapshot snapshot = RuntimeConfigSnapshot.available(
                1L,
                true,
                true,
                false,
                Map.of(ModuleSettings.KEY_ANDROID_FREEZE, globalProtect),
                1L,
                Map.of(PKG, policy));
        ResidencyIdentityIndex identities = ResidencyIdentityIndex.build(
                snapshot, Map.of(PKG, UID));
        return new ResidencyDecisionEngine(snapshot, identities, 1L).decideKill(
                new KillContext(
                        target,
                        KillContext.Path.OSENSE_PER_PROCESS,
                        FeatureIds.ANDROID_FREEZE,
                        HookTargetIds.ANDROID_FREEZE),
                ModuleSettings.KEY_ANDROID_FREEZE,
                false);
    }

    private static final class FakeAppInfo {
        final String packageName;
        final int uid;

        FakeAppInfo(String packageName, int uid) {
            this.packageName = packageName;
            this.uid = uid;
        }
    }

    private static final class FakeProcessRecord {
        final FakeAppInfo info;
        final int uid;
        final String processName;
        final int mPid;

        FakeProcessRecord(FakeAppInfo info, int uid, String processName, int pid) {
            this.info = info;
            this.uid = uid;
            this.processName = processName;
            this.mPid = pid;
        }

        int getPid() { return mPid; }
    }

    private static final class RecordingDiagnostics
            implements CachedAppOptimizerHook.DiagnosticsRecorder {
        final List<HookEvent> freezes = new ArrayList<>();
        final List<HookEvent> kills = new ArrayList<>();
        final List<HookEvent> legacy = new ArrayList<>();
        final List<HookEvent> failOpen = new ArrayList<>();

        @Override public void recordFreeze(HookEvent event, FreezeDecision decision) {
            freezes.add(event);
        }
        @Override public void recordKill(HookEvent event, KillDecision decision) {
            kills.add(event);
        }
        @Override public void recordLegacy(HookEvent event, String wireValue) {
            legacy.add(event);
        }
        @Override public void recordFailOpen(HookEvent event) {
            failOpen.add(event);
        }

        boolean isEmpty() {
            return freezes.isEmpty() && kills.isEmpty() && legacy.isEmpty() && failOpen.isEmpty();
        }
    }

    private static final class FakeChain implements XposedInterface.Chain {
        private final Object result;
        private final List<Object> args;
        final AtomicInteger proceedCalls = new AtomicInteger();

        FakeChain(Object result, Object... args) {
            this.result = result;
            this.args = Arrays.asList(args);
        }

        @Override public Executable getExecutable() { return null; }
        @Override public Object getThisObject() { return null; }
        @Override public List<Object> getArgs() { return args; }
        @Override public Object getArg(int index) { return args.get(index); }
        @Override public Object proceed() {
            proceedCalls.incrementAndGet();
            return result;
        }
        @Override public Object proceed(Object[] nextArgs) { return proceed(); }
        @Override public Object proceedWith(Object receiver) { return proceed(); }
        @Override public Object proceedWith(Object receiver, Object[] nextArgs) {
            return proceed();
        }
    }
}
