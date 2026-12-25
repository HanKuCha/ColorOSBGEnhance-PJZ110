package com.frostwork.bgenhance.hooks.athena;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

import com.frostwork.bgenhance.FeatureHook;
import com.frostwork.bgenhance.HookEvent;
import com.frostwork.bgenhance.HookTargetIds;
import com.frostwork.bgenhance.hooks.athena.AthenaTerminalRuntime.Capability;
import com.frostwork.bgenhance.hooks.athena.AthenaTerminalRuntime.CapabilityMatrix;
import com.frostwork.bgenhance.hooks.athena.AthenaTerminalRuntime.OptionalCapability;
import com.frostwork.bgenhance.hooks.athena.AthenaTerminalRuntime.SharedMemoryCapability;
import com.frostwork.bgenhance.residency.decision.KillContext;
import com.frostwork.bgenhance.residency.decision.KillDecision;
import com.frostwork.bgenhance.residency.decision.ResidencyDecisionEngine;
import com.frostwork.bgenhance.residency.model.AppResidencyPolicy;
import com.frostwork.bgenhance.residency.model.KillPolicy;
import com.frostwork.bgenhance.residency.model.ResidencyMode;
import com.frostwork.bgenhance.residency.model.ResidencyPresets;
import com.frostwork.bgenhance.residency.runtime.ResidencyIdentityIndex;
import com.frostwork.bgenhance.residency.runtime.ResidencyTarget;
import com.frostwork.bgenhance.residency.runtime.RuntimeConfigSnapshot;
import com.frostwork.bgenhance.testing.InMemoryFixtureClassLoader;
import com.oplus.app.athena.ClearRecord;
import com.oplus.app.athena.KeepRecord;
import com.oplus.app.athena.ProcDetailInfo;
import io.github.libxposed.api.XposedInterface;
import java.io.File;
import java.lang.reflect.Constructor;
import java.lang.reflect.Executable;
import java.lang.reflect.Method;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

public final class DynamicAthenaSupportTest {
    private static final String PROTECTED = "example.protected";
    private static final String ALLOWED = "example.allowed";
    private static final int UID = 10_321;
    private static final int ALLOWED_UID = 10_322;
    private static final int PID = 4321;
    private static final Object ORIGINAL = new Object();

    @Rule
    public final TemporaryFolder tempFolder = new TemporaryFolder();

    @Test
    public void dynamicallyResolvesStrippedVdexInstallsInterceptsAndCachesProfile()
            throws Throwable {
        ClassLoader loader = novelAthenaLoader(true);
        File pkgDir = tempFolder.newFolder("athena-vdex");
        File strippedApk = SyntheticDexBuilder.writeApk(
                new File(pkgDir, "Athena.apk"),
                Map.of("AndroidManifest.xml", new byte[]{1, 2, 3, 4}));
        byte[] dexBytes = AthenaDexProfileResolverTest.buildNovelAthenaDex(true, true, false);
        byte[] vdexBytes = SyntheticDexBuilder.wrapInVdex027(dexBytes);
        File vdexFile = new File(new File(pkgDir, "oat/arm64"), "Athena.vdex");
        vdexFile.getParentFile().mkdirs();
        Files.write(vdexFile.toPath(), vdexBytes);
        File cacheDir = tempFolder.newFolder("code_cache");

        AthenaSourceContext sourceContext = AthenaSourceContext.forTesting(
                Collections.singletonList(strippedApk),
                cacheDir,
                List.of("arm64-v8a"),
                "ColorOS/FutureROM/18",
                10,
                null);

        // 1. Fresh dynamic DEX/VDEX resolution + end-to-end gate installation.
        RecordingInstaller installer = new RecordingInstaller();
        RecordingDeoptimizer deoptimizer = new RecordingDeoptimizer();
        RecordingDiagnostics diagnostics = new RecordingDiagnostics();
        AthenaTerminalGate gate = new AthenaTerminalGate(
                decisionResolver(),
                diagnostics,
                installer,
                AthenaIdentityAdapter::prepare,
                deoptimizer,
                sourceContext);

        String status = gate.install(loader);
        assertEquals("INSTALLED:profile=dynamic_dex,terminals=6,deopt=12,shared=2", status);
        assertEquals(8, installer.hookedMethods.size());
        assertEquals(12, deoptimizer.deoptimized.size());
        String savedJson = gate.resolvedProfileJson();
        assertNotNull(savedJson);
        assertTrue(new File(cacheDir, AthenaProfileCache.CACHE_FILE_NAME).isFile());

        // Verify interception across periodic, tournament, memory single/group/prerelease & shared.
        ProcDetailInfo protectedProc = process(PROTECTED, UID, PID);
        ProcDetailInfo allowedProc = process(ALLOWED, ALLOWED_UID, PID + 1);
        Object candidate = newCandidate(loader, protectedProc);
        Object group = newGroup(loader, PROTECTED, 0, candidate);
        Object memoryOwner = newMemoryOwner(loader, 4012);

        // Periodic single blocks protected, allows unprotected.
        FakeChain periodicProtected = returning(
                ORIGINAL, null, "key", 1, protectedProc, new ClearRecord());
        assertNull(installer.hookerFor("z9.p1", "ps").intercept(periodicProtected));
        assertEquals(0, periodicProtected.proceedCalls());

        FakeChain periodicAllowed = returning(
                ORIGINAL, null, "key", 1, allowedProc, new ClearRecord());
        assertSame(ORIGINAL, installer.hookerFor("z9.p1", "ps").intercept(periodicAllowed));
        assertEquals(1, periodicAllowed.proceedCalls());

        // Memory single & group resolve shuffled getters and owner action code (4012).
        FakeChain memSingle = returning(ORIGINAL, memoryOwner, candidate, newState(loader));
        assertNull(installer.hookerFor("q7.m3", "ms").intercept(memSingle));
        assertEquals(0, memSingle.proceedCalls());

        FakeChain memGroup = returning(
                ORIGINAL, memoryOwner, group, newState(loader), newStopState(loader));
        assertNull(installer.hookerFor("q7.m3", "mg").intercept(memGroup));
        assertEquals(0, memGroup.proceedCalls());

        // Shared executor and 9-arg entry block memory guard codes for protected app.
        FakeChain sharedProtected = returning(
                ORIGINAL, null, PID, UID, PROTECTED, 1, 2, 3, 4008, "reason", "caller", PROTECTED);
        assertNull(installer.hookerFor("z9.b0", "execKill").intercept(sharedProtected));
        assertEquals(0, sharedProtected.proceedCalls());

        FakeChain entryProtected = returning(
                ORIGINAL, null, PID, UID, PROTECTED, 100, 392, 4013, "detail", "desc", PROTECTED);
        assertNull(installer.hookerFor("z9.b0", "entryKill").intercept(entryProtected));
        assertEquals(0, entryProtected.proceedCalls());

        // 2. Disk cache hit skips DEX parsing completely (overwrite VDEX with zero bytes keeping
        //    same length and mtime so any DEX read would fail!).
        long origMtime = vdexFile.lastModified();
        byte[] garbage = new byte[vdexBytes.length];
        Files.write(vdexFile.toPath(), garbage);
        assertTrue(vdexFile.setLastModified(origMtime));

        RecordingInstaller cachedInstaller = new RecordingInstaller();
        RecordingDeoptimizer cachedDeoptimizer = new RecordingDeoptimizer();
        AthenaTerminalGate diskCachedGate = new AthenaTerminalGate(
                decisionResolver(),
                new RecordingDiagnostics(),
                cachedInstaller,
                AthenaIdentityAdapter::prepare,
                cachedDeoptimizer,
                sourceContext);
        assertEquals(
                "INSTALLED:profile=dynamic_cache,terminals=6,deopt=12,shared=2",
                diskCachedGate.install(loader));
        assertEquals(8, cachedInstaller.hookedMethods.size());
        assertEquals(12, cachedDeoptimizer.deoptimized.size());

        // 3. Hot-reload savedInstanceState JSON cache hit works even without disk cache dir.
        AthenaSourceContext hotReloadContext = AthenaSourceContext.forTesting(
                Collections.singletonList(strippedApk),
                null,
                List.of("arm64-v8a"),
                "ColorOS/FutureROM/18",
                10,
                savedJson);
        CapabilityMatrix hotReloadMatrix = AthenaTerminalRuntime.inspect(loader, hotReloadContext);
        assertTrue(hotReloadMatrix.allAvailable());
        assertEquals(AthenaProfileCache.CACHED_PROFILE_ID, hotReloadMatrix.profileId());
        assertNull(hotReloadMatrix.profile());
        assertTrue(hotReloadMatrix.isDynamic());

        // 4. Restore valid VDEX with a new mtime -> stale cache invalidated, fresh scan succeeds.
        Files.write(vdexFile.toPath(), vdexBytes);
        assertTrue(vdexFile.setLastModified(origMtime + 5_000L));
        CapabilityMatrix refreshed = AthenaTerminalRuntime.inspect(loader, sourceContext);
        assertTrue(refreshed.allAvailable());
        assertEquals(AthenaDexProfileResolver.DYNAMIC_PROFILE_ID, refreshed.profileId());
    }

    @Test
    public void discardsTamperedCachedProfileAndRescansFromApk() throws Exception {
        ClassLoader loader = novelAthenaLoader(false);
        File pkgDir = tempFolder.newFolder("athena-apk");
        byte[] dexBytes = AthenaDexProfileResolverTest.buildNovelAthenaDex(false, false, false);
        File apk = SyntheticDexBuilder.writeApk(
                new File(pkgDir, "Athena.apk"),
                Map.of("classes.dex", dexBytes));
        File cacheDir = tempFolder.newFolder("tampered_cache");

        // Pre-populate cache with a mismatched method name (tampered/stale) matching fingerprint.
        AthenaProfileSpec wrongSpec = AthenaTerminalRuntime.AbiProfile.LEGACY_B4_E4.toProfileSpec();
        AthenaProfileCache.Fingerprint fp = new AthenaProfileCache.Fingerprint(
                10,
                "ColorOS/FutureROM/18",
                AthenaProfileCache.computeSourceStamps(
                        Collections.singletonList(apk), List.of("arm64-v8a")));
        String badSavedJson = AthenaProfileCache.encode(fp, wrongSpec);
        assertTrue(AthenaProfileCache.writeToDisk(cacheDir, fp, wrongSpec));

        AthenaSourceContext context = AthenaSourceContext.forTesting(
                Collections.singletonList(apk),
                cacheDir,
                List.of("arm64-v8a"),
                "ColorOS/FutureROM/18",
                10,
                badSavedJson);

        CapabilityMatrix matrix = AthenaTerminalRuntime.inspect(loader, context);
        assertTrue(matrix.summary(), matrix.allAvailable());
        assertEquals(AthenaDexProfileResolver.DYNAMIC_PROFILE_ID, matrix.profileId());
        assertEquals(11, matrix.callerEntries().size());
        assertTrue(matrix.sharedMemoryCapabilities().isEmpty());
    }

    @Test
    public void failsOpenWithConciseReasonWhenDynamicScanCannotResolve() throws Exception {
        ClassLoader emptyLoader = InMemoryFixtureClassLoader.blockingOnly(
                getClass().getClassLoader(),
                Set.of(
                        "b4.", "e4.", "d3.", "x3.", "a4.", "a3.",
                        "com.oplus.athena.systemservice.action.prockill.clear."));
        File pkgDir = tempFolder.newFolder("athena-ambiguous");
        byte[] ambiguousDex = AthenaDexProfileResolverTest.buildNovelAthenaDex(false, false, true);
        File apk = SyntheticDexBuilder.writeApk(
                new File(pkgDir, "Athena.apk"),
                Map.of("classes.dex", ambiguousDex));

        AthenaSourceContext context = AthenaSourceContext.forTesting(
                Collections.singletonList(apk),
                null,
                List.of("arm64-v8a"),
                "ColorOS/FutureROM/18",
                10,
                null);

        AthenaTerminalGate gate = new AthenaTerminalGate(
                decisionResolver(),
                new RecordingDiagnostics(),
                new RecordingInstaller(),
                AthenaIdentityAdapter::prepare,
                new RecordingDeoptimizer(),
                context);
        String status = gate.install(emptyLoader);
        assertEquals(
                "UNSUPPORTED_profile=dynamic_dex,reason=dex_resolve_AMBIGUOUS_PERIODIC_SINGLE",
                status);
        assertTrue("status should fit within diagnostics id budget", status.length() <= 128);
        assertNull(gate.resolvedProfileJson());
    }

    @Test
    public void dynamicOptionalChannelsDistinguishCos16AndCos17CapabilitiesAndFilterOverspeedList()
            throws Throwable {
        for (boolean hasAiBattery : new boolean[]{false, true}) {
            ClassLoader loader = compileExtendedDynamicLoader(
                    getClass().getClassLoader(), hasAiBattery);
            byte[] dex = buildExtendedDynamicDex(hasAiBattery);
            File pkgDir = tempFolder.newFolder("athena-ext-" + hasAiBattery);
            File apk = SyntheticDexBuilder.writeApk(
                    new File(pkgDir, "Athena.apk"),
                    Map.of("classes.dex", dex));
            File cacheDir = tempFolder.newFolder("cache-ext-" + hasAiBattery);

            AthenaSourceContext ctx = AthenaSourceContext.forTesting(
                    Collections.singletonList(apk),
                    cacheDir,
                    List.of("arm64-v8a"),
                    hasAiBattery ? "ColorOS/PKX110/17" : "ColorOS/PJZ110/16",
                    14,
                    null);

            RecordingInstaller installer = new RecordingInstaller();
            RecordingDeoptimizer deoptimizer = new RecordingDeoptimizer();
            RecordingDiagnostics diagnostics = new RecordingDiagnostics();
            AthenaTerminalGate gate = new AthenaTerminalGate(
                    decisionResolver(),
                    diagnostics,
                    installer,
                    AthenaIdentityAdapter::prepare,
                    deoptimizer,
                    ctx);

            Map<String, String> statuses = new LinkedHashMap<>();
            for (FeatureHook hook : gate.targetHooks()) {
                statuses.put(hook.hookTargetId(), hook.install(loader));
            }
            assertEquals("INSTALLED:optional=clear_dispatch",
                    statuses.get(HookTargetIds.ATHENA_ONEKEY_BG));
            assertEquals("INSTALLED:optional=clear_dispatch",
                    statuses.get(HookTargetIds.ATHENA_DEEP_CLEAR));
            assertEquals("INSTALLED:optional=clear_filter",
                    statuses.get(HookTargetIds.ATHENA_EXTERNAL_CLEAR));
            if (hasAiBattery) {
                assertEquals("INSTALLED:optional=ai_battery_clear",
                        statuses.get(HookTargetIds.ATHENA_AI_BATTERY_CLEAR));
            } else {
                assertEquals(HookTargetIds.STATUS_NOT_APPLICABLE_ROM_ABSENT,
                        statuses.get(HookTargetIds.ATHENA_AI_BATTERY_CLEAR));
            }

            // Verify MEMORY_OVERSPEED strips protected candidates from restartList BEFORE proceed.
            Object memoryOwner = newMemoryOwner(loader, 4013);
            Object protectedCand = newCandidate(loader, process(PROTECTED, UID, PID));
            Object allowedCand = newCandidate(loader, process(ALLOWED, ALLOWED_UID, PID + 1));
            java.lang.reflect.Field listField = memoryOwner.getClass().getDeclaredField("ovList");
            listField.setAccessible(true);
            @SuppressWarnings("unchecked")
            List<Object> restartList = (List<Object>) listField.get(memoryOwner);
            restartList.add(protectedCand);
            restartList.add(allowedCand);

            FakeChain overspeedChain = returning(
                    null, memoryOwner, Boolean.FALSE, Map.of(), newState(loader));
            installer.hookerFor("q7.m3", "ov").intercept(overspeedChain);
            assertEquals(1, overspeedChain.proceedCalls());
            assertEquals(List.of(allowedCand), restartList);

            // Verify disk cache round-trips optional capabilities + aiBatteryClearPresent flag.
            CapabilityMatrix cached = AthenaTerminalRuntime.inspect(loader, ctx);
            assertEquals(AthenaProfileCache.CACHED_PROFILE_ID, cached.profileId());
            assertEquals(hasAiBattery, cached.isAiBatteryClearPresent());
            assertEquals(
                    AthenaTerminalRuntime.Status.AVAILABLE,
                    cached.optionalStatus(OptionalCapability.CLEAR_ACTION_DISPATCH));
            assertEquals(
                    AthenaTerminalRuntime.Status.AVAILABLE,
                    cached.optionalStatus(OptionalCapability.CLEAR_ACTION_FILTER));
            assertEquals(
                    AthenaTerminalRuntime.Status.AVAILABLE,
                    cached.optionalStatus(OptionalCapability.MEMORY_OVERSPEED));
        }
    }

    private static byte[] buildExtendedDynamicDex(boolean includeAiBatterySubclass) {
        String proc = "Lcom/oplus/app/athena/ProcDetailInfo;";
        String clear = "Lcom/oplus/app/athena/ClearRecord;";
        String keep = "Lcom/oplus/app/athena/KeepRecord;";
        String list = "Ljava/util/List;";
        String arrayList = "Ljava/util/ArrayList;";
        String map = "Ljava/util/Map;";
        String str = "Ljava/lang/String;";
        String obj = "Ljava/lang/Object;";

        SyntheticDexBuilder builder = new SyntheticDexBuilder();
        builder.addClass("Lq7/f1;", obj, java.lang.reflect.Modifier.PUBLIC);
        builder.addClass("Lq7/f2;", obj, java.lang.reflect.Modifier.PUBLIC);
        SyntheticDexBuilder.ClassBuilder base =
                builder.addClass("Lz9/b0;", obj, java.lang.reflect.Modifier.PUBLIC);
        base.instanceField("rawCode", "I", java.lang.reflect.Modifier.PRIVATE);
        base.instanceField("subCode", "I", java.lang.reflect.Modifier.PRIVATE);
        base.method("code", java.lang.reflect.Modifier.PUBLIC, "I")
                .iget("Lz9/b0;", "I", "subCode").ifLez()
                .iget("Lz9/b0;", "I", "rawCode").returnVoid();
        base.method("dispatch", 0, "I", proc, clear, keep, "Lq7/r5;", list, "Z", str, "Z")
                .invokeVirtual("Lz9/b0;", "code", "I")
                .returnVoid();
        base.method("filter", java.lang.reflect.Modifier.PUBLIC, "I",
                        "Lq7/f1;", "Lq7/f2;", keep, proc, "Z")
                .constString("filter or process info is null, skip")
                .returnVoid();
        builder.addClass("Lz9/a0;", "Lz9/b0;", java.lang.reflect.Modifier.PUBLIC);
        if (includeAiBatterySubclass) {
            builder.addClass("Lz9/ai;", "Lz9/b0;", java.lang.reflect.Modifier.PUBLIC)
                    .method("runAi", java.lang.reflect.Modifier.PRIVATE, "V")
                    .constString("AiBatteryAdaptiveScroffClear")
                    .returnVoid();
        }
        SyntheticDexBuilder.ClassBuilder periodic =
                builder.addClass("Lz9/p1;", obj, java.lang.reflect.Modifier.PUBLIC);
        periodic.method("ps", java.lang.reflect.Modifier.PRIVATE, "V", str, "I", proc, clear)
                .constString("PeriodicDeepClearAction").constInt(321).returnVoid();
        periodic.method("pl", java.lang.reflect.Modifier.PRIVATE, "V", list, clear, keep, "I")
                .constString("PeriodicDeepClearAction").constInt(322).returnVoid();
        periodic.method("callPs", java.lang.reflect.Modifier.PRIVATE, "V", list, map, clear, keep, "I")
                .invokeDirect("Lz9/p1;", "ps", "V", str, "I", proc, clear).returnVoid();
        periodic.method("callPl", java.lang.reflect.Modifier.PUBLIC, "V")
                .invokeDirect("Lz9/p1;", "pl", "V", list, clear, keep, "I").returnVoid();
        SyntheticDexBuilder.ClassBuilder tournament =
                builder.addClass("Lz9/t2;", "Lz9/b0;", java.lang.reflect.Modifier.PUBLIC);
        tournament.method("ts", java.lang.reflect.Modifier.PRIVATE, "V", proc, clear, keep, "I", "I", str)
                .constString("ClearSpecAppAction").returnVoid();
        tournament.method("tc0", java.lang.reflect.Modifier.PRIVATE, "V", "I")
                .invokeDirect("Lz9/t2;", "ts", "V", proc, clear, keep, "I", "I", str).returnVoid();
        builder.addClass("Lq7/s6;", obj, java.lang.reflect.Modifier.PUBLIC);
        builder.addClass("Lq7/r5;", obj, java.lang.reflect.Modifier.PUBLIC);
        SyntheticDexBuilder.ClassBuilder cand =
                builder.addClass("Lq7/c4;", obj, java.lang.reflect.Modifier.PUBLIC);
        cand.instanceField("p", proc, java.lang.reflect.Modifier.PRIVATE);
        cand.method("gInfo", java.lang.reflect.Modifier.PUBLIC, proc).iget("Lq7/c4;", proc, "p").returnVoid();
        cand.method("gPkg", java.lang.reflect.Modifier.PUBLIC, str).iget("Lq7/c4;", proc, "p").iget(proc, str, "pkgName").returnVoid();
        cand.method("gProc", java.lang.reflect.Modifier.PUBLIC, str).iget("Lq7/c4;", proc, "p").iget(proc, str, "procName").returnVoid();
        cand.method("gPid", java.lang.reflect.Modifier.PUBLIC, "I").iget("Lq7/c4;", proc, "p").iget(proc, "I", "pid").returnVoid();
        cand.method("gUid", java.lang.reflect.Modifier.PUBLIC, "I").iget("Lq7/c4;", proc, "p").iget(proc, "I", "uid").returnVoid();
        cand.method("gUser", java.lang.reflect.Modifier.PUBLIC, "I").iget("Lq7/c4;", proc, "p").iget(proc, "I", "userId").returnVoid();
        SyntheticDexBuilder.ClassBuilder group =
                builder.addClass("Lq7/g5;", obj, java.lang.reflect.Modifier.PUBLIC);
        group.instanceField("fPkg", str, java.lang.reflect.Modifier.PRIVATE);
        group.instanceField("fUser", "I", java.lang.reflect.Modifier.PRIVATE);
        group.instanceField("fMap", map, java.lang.reflect.Modifier.PRIVATE);
        group.method("toString", java.lang.reflect.Modifier.PUBLIC, str)
                .constString("packageName:").constString(", userId:")
                .iget("Lq7/g5;", str, "fPkg").iget("Lq7/g5;", "I", "fUser").returnVoid();
        group.method("grpPkg", java.lang.reflect.Modifier.PUBLIC, str).iget("Lq7/g5;", str, "fPkg").returnVoid();
        group.method("grpUser", java.lang.reflect.Modifier.PUBLIC, "I").iget("Lq7/g5;", "I", "fUser").returnVoid();
        group.method("grpMap", java.lang.reflect.Modifier.PUBLIC, map).iget("Lq7/g5;", map, "fMap").returnVoid();
        SyntheticDexBuilder.ClassBuilder memory =
                builder.addClass("Lq7/m3;", obj, java.lang.reflect.Modifier.PUBLIC);
        memory.instanceField("act", "Lz9/a0;",
                java.lang.reflect.Modifier.PRIVATE | java.lang.reflect.Modifier.FINAL);
        memory.instanceField("ovList", arrayList, java.lang.reflect.Modifier.PRIVATE);
        memory.method("mp", java.lang.reflect.Modifier.PRIVATE, list, list, map, "Lq7/s6;", map)
                .constString("MemoryGuardAction").constString("memory_guard_proc_sort_rule").returnVoid();
        memory.method("ms", java.lang.reflect.Modifier.PRIVATE, "V", "Lq7/c4;", "Lq7/s6;")
                .constString("MemoryGuardAction").constString("releaseMemory kill ").returnVoid();
        memory.method("mg", java.lang.reflect.Modifier.PRIVATE, "V", "Lq7/g5;", "Lq7/s6;", "Lq7/r5;")
                .constString("MemoryGuardAction").constString(", FastClear[").returnVoid();
        memory.method("ov", java.lang.reflect.Modifier.PRIVATE, "V", "Z", map, "Lq7/s6;")
                .constInt(4013)
                .constString("updateForbidRestartAppList: killForbidRestartAppList %s")
                .iget("Lq7/m3;", arrayList, "ovList")
                .returnVoid();
        memory.method("callMp", java.lang.reflect.Modifier.PRIVATE, list, list, map, map, "Lq7/s6;", "Z", "Z")
                .invokeDirect("Lq7/m3;", "mp", list, list, map, "Lq7/s6;", map).returnVoid();
        memory.method("callMem", java.lang.reflect.Modifier.PRIVATE, "V", list, "Lq7/s6;", map)
                .invokeDirect("Lq7/m3;", "ms", "V", "Lq7/c4;", "Lq7/s6;")
                .invokeDirect("Lq7/m3;", "mg", "V", "Lq7/g5;", "Lq7/s6;", "Lq7/r5;")
                .invokeDirect("Lq7/m3;", "ov", "V", "Z", map, "Lq7/s6;")
                .returnVoid();
        return builder.buildDex35();
    }

    private static ClassLoader compileExtendedDynamicLoader(
            ClassLoader parent, boolean includeAiBatterySubclass) {
        Map<String, String> sources = new LinkedHashMap<>();
        sources.put("q7.f1", "package q7;\npublic class f1 {}\n");
        sources.put("q7.f2", "package q7;\npublic class f2 {}\n");
        sources.put("q7.s6", "package q7;\npublic class s6 {}\n");
        sources.put("q7.r5", "package q7;\npublic class r5 {}\n");
        sources.put("z9.b0",
                "package z9;\n"
                + "import com.oplus.app.athena.ClearRecord;\n"
                + "import com.oplus.app.athena.KeepRecord;\n"
                + "import com.oplus.app.athena.ProcDetailInfo;\n"
                + "import java.util.List;\n"
                + "import q7.f1;\n"
                + "import q7.f2;\n"
                + "import q7.r5;\n"
                + "public class b0 {\n"
                + "  private int rawCode;\n"
                + "  private int subCode;\n"
                + "  public b0(int code) { this.rawCode = code; this.subCode = 0; }\n"
                + "  public int code() { return subCode > 0 ? subCode : rawCode; }\n"
                + "  int dispatch(ProcDetailInfo p, ClearRecord c, KeepRecord k, r5 r,"
                + "      List l, boolean b1, String s, boolean b2) { return 2; }\n"
                + "  public int filter(f1 s, f2 d, KeepRecord k, ProcDetailInfo p, boolean b) {"
                + "    return -1;\n"
                + "  }\n"
                + "}\n");
        sources.put("z9.a0",
                "package z9;\npublic class a0 extends b0 { public a0(int c) { super(c); } }\n");
        if (includeAiBatterySubclass) {
            sources.put("z9.ai",
                    "package z9;\npublic class ai extends b0 { public ai() { super(81); } }\n");
        }
        sources.put("z9.p1",
                "package z9;\n"
                + "import com.oplus.app.athena.ClearRecord;\n"
                + "import com.oplus.app.athena.KeepRecord;\n"
                + "import com.oplus.app.athena.ProcDetailInfo;\n"
                + "import java.util.List;\n"
                + "import java.util.Map;\n"
                + "public class p1 {\n"
                + "  private void ps(String k, int c, ProcDetailInfo p, ClearRecord r) {}\n"
                + "  private void pl(List l, ClearRecord c, KeepRecord k, int t) {}\n"
                + "  private void callPs(List l, Map m, ClearRecord c, KeepRecord k, int t) {}\n"
                + "  public void callPl() {}\n"
                + "}\n");
        sources.put("z9.t2",
                "package z9;\n"
                + "import com.oplus.app.athena.ClearRecord;\n"
                + "import com.oplus.app.athena.KeepRecord;\n"
                + "import com.oplus.app.athena.ProcDetailInfo;\n"
                + "public class t2 extends b0 {\n"
                + "  public t2() { super(78); }\n"
                + "  private void ts(ProcDetailInfo p, ClearRecord c, KeepRecord k,"
                + "      int a, int b, String r) {}\n"
                + "  private void tc0(int x) {}\n"
                + "}\n");
        sources.put("q7.c4",
                "package q7;\n"
                + "import com.oplus.app.athena.ProcDetailInfo;\n"
                + "public class c4 {\n"
                + "  private final ProcDetailInfo p;\n"
                + "  public c4(ProcDetailInfo p) { this.p = p; }\n"
                + "  public ProcDetailInfo gInfo() { return p; }\n"
                + "  public String gPkg() { return p.pkgName; }\n"
                + "  public String gProc() { return p.procName; }\n"
                + "  public int gPid() { return p.pid; }\n"
                + "  public int gUid() { return p.uid; }\n"
                + "  public int gUser() { return p.userId; }\n"
                + "}\n");
        sources.put("q7.g5",
                "package q7;\n"
                + "import java.util.ArrayList;\n"
                + "import java.util.LinkedHashMap;\n"
                + "import java.util.List;\n"
                + "import java.util.Map;\n"
                + "public class g5 {\n"
                + "  private final String fPkg;\n"
                + "  private final int fUser;\n"
                + "  private final Map<Integer, List<c4>> fMap = new LinkedHashMap<>();\n"
                + "  public g5(String pkg, int user) { this.fPkg = pkg; this.fUser = user; }\n"
                + "  public String grpPkg() { return fPkg; }\n"
                + "  public int grpUser() { return fUser; }\n"
                + "  public Map<Integer, List<c4>> grpMap() { return fMap; }\n"
                + "}\n");
        sources.put("q7.m3",
                "package q7;\n"
                + "import java.util.ArrayList;\n"
                + "import java.util.List;\n"
                + "import java.util.Map;\n"
                + "import z9.a0;\n"
                + "public class m3 {\n"
                + "  private final a0 act;\n"
                + "  private ArrayList<c4> ovList = new ArrayList<>();\n"
                + "  public m3(int code) { this.act = new a0(code); }\n"
                + "  private List mp(List a, Map b, s6 c, Map d) { return a; }\n"
                + "  private void ms(c4 a, s6 b) {}\n"
                + "  private void mg(g5 a, s6 b, r5 c) {}\n"
                + "  private void ov(boolean enough, Map m, s6 state) {}\n"
                + "  private List callMp(List a, Map b, Map c, s6 d, boolean e, boolean f) { return a; }\n"
                + "  private void callMem(List a, s6 b, Map c) {}\n"
                + "}\n");
        return InMemoryFixtureClassLoader.compile(
                parent,
                sources,
                Set.of(
                        "b4.", "e4.", "d3.", "x3.", "a4.", "a3.",
                        "com.oplus.athena.systemservice.action.prockill.clear."));
    }

    public static ClassLoader createNovelAthenaLoader(
            ClassLoader parent, boolean includeExtraAndShared) {
        return compileNovelAthenaLoader(parent, includeExtraAndShared);
    }

    public static File writeNovelStrippedVdexPackage(
            File pkgDir, boolean includeExtraAndShared) throws Exception {
        File strippedApk = SyntheticDexBuilder.writeApk(
                new File(pkgDir, "Athena.apk"),
                Map.of("AndroidManifest.xml", new byte[]{1, 2, 3, 4}));
        byte[] dexBytes = AthenaDexProfileResolverTest.buildNovelAthenaDex(
                includeExtraAndShared, includeExtraAndShared, false);
        byte[] vdexBytes = SyntheticDexBuilder.wrapInVdex027(dexBytes);
        File vdexFile = new File(new File(pkgDir, "oat/arm64"), "Athena.vdex");
        vdexFile.getParentFile().mkdirs();
        Files.write(vdexFile.toPath(), vdexBytes);
        return strippedApk;
    }

    private ClassLoader novelAthenaLoader(boolean includeExtraAndShared) {
        return compileNovelAthenaLoader(getClass().getClassLoader(), includeExtraAndShared);
    }

    private static ClassLoader compileNovelAthenaLoader(
            ClassLoader parent, boolean includeExtraAndShared) {
        Map<String, String> sources = new LinkedHashMap<>();
        sources.put("z9.b0",
                "package z9;\n"
                + "public class b0 {\n"
                + "  private int rawCode;\n"
                + "  private int subCode;\n"
                + "  public b0(int code) { this.rawCode = code; this.subCode = 0; }\n"
                + "  public int code() { return subCode > 0 ? subCode : rawCode; }\n"
                + "  public void entryKill(int a, int b, String c, int d, int e, int f,"
                + "      String g, String h, String i) {}\n"
                + (includeExtraAndShared
                        ? "  public void execKill(int a, int b, String c, int d, int e, int f,"
                          + "      int g, String h, String i, String j) {}\n"
                        : "")
                + "}\n");
        sources.put("z9.a0",
                "package z9;\n"
                + "public class a0 extends b0 {\n"
                + "  public a0(int code) { super(code); }\n"
                + "}\n");
        sources.put("z9.p1",
                "package z9;\n"
                + "import com.oplus.app.athena.ClearRecord;\n"
                + "import com.oplus.app.athena.KeepRecord;\n"
                + "import com.oplus.app.athena.ProcDetailInfo;\n"
                + "import java.util.List;\n"
                + "import java.util.Map;\n"
                + "public class p1 {\n"
                + "  private void ps(String k, int c, ProcDetailInfo p, ClearRecord r) {}\n"
                + "  private void pl(List l, ClearRecord c, KeepRecord k, int t) {}\n"
                + "  private void callPs(List l, Map m, ClearRecord c, KeepRecord k, int t) {}\n"
                + "  public void callPl() {}\n"
                + "}\n");
        StringBuilder tcMethods = new StringBuilder();
        int tcCount = includeExtraAndShared ? 8 : 7;
        for (int i = 0; i < tcCount; i++) {
            tcMethods.append("  private void tc").append(i).append("(int x) {}\n");
        }
        sources.put("z9.t2",
                "package z9;\n"
                + "import com.oplus.app.athena.ClearRecord;\n"
                + "import com.oplus.app.athena.KeepRecord;\n"
                + "import com.oplus.app.athena.ProcDetailInfo;\n"
                + "public class t2 extends b0 {\n"
                + "  public t2() { super(78); }\n"
                + "  private void ts(ProcDetailInfo p, ClearRecord c, KeepRecord k,"
                + "      int a, int b, String r) {}\n"
                + tcMethods
                + "}\n");
        sources.put("q7.s6", "package q7;\npublic class s6 {}\n");
        sources.put("q7.r5", "package q7;\npublic class r5 {}\n");
        sources.put("q7.c4",
                "package q7;\n"
                + "import com.oplus.app.athena.ProcDetailInfo;\n"
                + "public class c4 {\n"
                + "  private final ProcDetailInfo p;\n"
                + "  public c4(ProcDetailInfo p) { this.p = p; }\n"
                + "  public ProcDetailInfo gInfo() { return p; }\n"
                + "  public String gPkg() { return p.pkgName; }\n"
                + "  public String gProc() { return p.procName; }\n"
                + "  public int gPid() { return p.pid; }\n"
                + "  public int gUid() { return p.uid; }\n"
                + "  public int gUser() { return p.userId; }\n"
                + "}\n");
        sources.put("q7.g5",
                "package q7;\n"
                + "import java.util.ArrayList;\n"
                + "import java.util.LinkedHashMap;\n"
                + "import java.util.List;\n"
                + "import java.util.Map;\n"
                + "public class g5 {\n"
                + "  private final String fPkg;\n"
                + "  private final int fUser;\n"
                + "  private final Map<Integer, List<c4>> fMap = new LinkedHashMap<>();\n"
                + "  public g5(String pkg, int user) { this.fPkg = pkg; this.fUser = user; }\n"
                + "  public g5 add(c4 cand) {\n"
                + "    fMap.computeIfAbsent(cand.gUid(), k -> new ArrayList<>()).add(cand);\n"
                + "    return this;\n"
                + "  }\n"
                + "  public String grpPkg() { return fPkg; }\n"
                + "  public int grpUser() { return fUser; }\n"
                + "  public Map<Integer, List<c4>> grpMap() { return fMap; }\n"
                + "}\n");
        sources.put("q7.m3",
                "package q7;\n"
                + "import java.util.List;\n"
                + "import java.util.Map;\n"
                + "import z9.a0;\n"
                + "public class m3 {\n"
                + "  private final a0 act;\n"
                + "  public m3(int code) { this.act = new a0(code); }\n"
                + "  private List mp(List a, Map b, s6 c, Map d) { return a; }\n"
                + "  private void ms(c4 a, s6 b) {}\n"
                + "  private void mg(g5 a, s6 b, r5 c) {}\n"
                + "  private List callMp(List a, Map b, Map c, s6 d, boolean e, boolean f) {\n"
                + "    return a;\n"
                + "  }\n"
                + "  private void callMem(List a, s6 b, Map c) {}\n"
                + "}\n");
        return InMemoryFixtureClassLoader.compile(
                parent,
                sources,
                Set.of(
                        "b4.", "e4.", "d3.", "x3.", "a4.", "a3.",
                        "com.oplus.athena.systemservice.action.prockill.clear."));
    }

    private static AthenaTerminalGate.DecisionResolver decisionResolver() {
        AppResidencyPolicy base = ResidencyPresets.create(PROTECTED, ResidencyMode.CUSTOM);
        AppResidencyPolicy protectedPolicy = new AppResidencyPolicy(
                PROTECTED,
                true,
                ResidencyMode.CUSTOM,
                KillPolicy.all(),
                base.freezePolicy(),
                base.wakePolicy(),
                base.resourcePolicy(),
                base.refreezePolicy());
        RuntimeConfigSnapshot snapshot = RuntimeConfigSnapshot.available(
                1L, true, true, false, Map.of(), 2L, Map.of(PROTECTED, protectedPolicy));
        ResidencyIdentityIndex index = ResidencyIdentityIndex.build(
                snapshot, Map.of(PROTECTED, UID));
        ResidencyDecisionEngine engine = new ResidencyDecisionEngine(snapshot, index);
        return (target, profile) -> engine.decideKill(new KillContext(
                new ResidencyTarget(null, target.uid(), target.pid()),
                profile.path(),
                profile.featureId(),
                profile.hookTargetId()));
    }

    private static ProcDetailInfo process(String pkg, int uid, int pid) {
        return new ProcDetailInfo(pkg, pkg + ":main", uid, pid, uid / 100_000);
    }

    private static Object newCandidate(ClassLoader loader, ProcDetailInfo proc) throws Exception {
        Class<?> cls = Class.forName("q7.c4", true, loader);
        Constructor<?> ctor = cls.getDeclaredConstructor(ProcDetailInfo.class);
        return ctor.newInstance(proc);
    }

    private static Object newGroup(
            ClassLoader loader, String pkg, int userId, Object candidate) throws Exception {
        Class<?> cls = Class.forName("q7.g5", true, loader);
        Class<?> candCls = Class.forName("q7.c4", true, loader);
        Object group = cls.getDeclaredConstructor(String.class, int.class).newInstance(pkg, userId);
        cls.getDeclaredMethod("add", candCls).invoke(group, candidate);
        return group;
    }

    private static Object newMemoryOwner(ClassLoader loader, int code) throws Exception {
        Class<?> cls = Class.forName("q7.m3", true, loader);
        return cls.getDeclaredConstructor(int.class).newInstance(code);
    }

    private static Object newState(ClassLoader loader) throws Exception {
        return Class.forName("q7.s6", true, loader).getDeclaredConstructor().newInstance();
    }

    private static Object newStopState(ClassLoader loader) throws Exception {
        return Class.forName("q7.r5", true, loader).getDeclaredConstructor().newInstance();
    }

    private static FakeChain returning(Object result, Object thisObject, Object... args) {
        return new FakeChain(result, thisObject, args);
    }

    private static final class RecordingInstaller implements AthenaTerminalGate.HookInstaller {
        final List<Method> hookedMethods = new ArrayList<>();
        final Map<String, XposedInterface.Hooker> hookers = new LinkedHashMap<>();

        @Override
        public int hookMatching(
                String className,
                ClassLoader loader,
                com.frostwork.bgenhance.HookUtils.MethodMatcher matcher,
                XposedInterface.Hooker hooker) {
            try {
                Class<?> cls = Class.forName(className, false, loader);
                int count = 0;
                for (Method m : cls.getDeclaredMethods()) {
                    if (matcher.matches(m)) {
                        hookedMethods.add(m);
                        hookers.put(className + "#" + m.getName(), hooker);
                        count++;
                    }
                }
                return count;
            } catch (ClassNotFoundException error) {
                return -1;
            }
        }

        XposedInterface.Hooker hookerFor(String className, String methodName) {
            XposedInterface.Hooker hooker = hookers.get(className + "#" + methodName);
            assertNotNull("missing hooker for " + className + "#" + methodName, hooker);
            return hooker;
        }
    }

    private static final class RecordingDeoptimizer
            implements AthenaTerminalGate.MethodDeoptimizer {
        final List<Method> deoptimized = new ArrayList<>();

        @Override
        public boolean deoptimize(Method method) {
            deoptimized.add(method);
            return true;
        }
    }

    private static final class RecordingDiagnostics
            implements AthenaTerminalGate.DiagnosticsRecorder {
        final List<HookEvent> decisions = new ArrayList<>();
        final List<HookEvent> filtered = new ArrayList<>();
        final List<HookEvent> failOpens = new ArrayList<>();

        @Override
        public void recordDecision(HookEvent event, KillDecision decision) {
            decisions.add(event);
        }

        @Override
        public void recordCandidateFiltered(HookEvent event) {
            filtered.add(event);
        }

        @Override
        public void recordFailOpen(HookEvent event) {
            failOpens.add(event);
        }
    }

    private static final class FakeChain implements XposedInterface.Chain {
        private final Object result;
        private final Object thisObject;
        private final List<Object> args;
        private final AtomicInteger proceedCalls = new AtomicInteger();

        FakeChain(Object result, Object thisObject, Object... args) {
            this.result = result;
            this.thisObject = thisObject;
            this.args = Arrays.asList(args);
        }

        int proceedCalls() { return proceedCalls.get(); }

        @Override public Executable getExecutable() { return null; }
        @Override public Object getThisObject() { return thisObject; }
        @Override public List<Object> getArgs() { return args; }
        @Override public Object getArg(int index) { return args.get(index); }

        @Override
        public Object proceed() {
            proceedCalls.incrementAndGet();
            return result;
        }

        @Override
        public Object proceed(Object[] nextArgs) {
            proceedCalls.incrementAndGet();
            return result;
        }

        @Override
        public Object proceedWith(Object nextThisObject) {
            proceedCalls.incrementAndGet();
            return result;
        }

        @Override
        public Object proceedWith(Object nextThisObject, Object[] nextArgs) {
            proceedCalls.incrementAndGet();
            return result;
        }
    }
}
