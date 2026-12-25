package com.frostwork.bgenhance.hooks.athena;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import com.frostwork.bgenhance.hooks.athena.AthenaDexProfileResolver.Failure;
import com.frostwork.bgenhance.hooks.athena.AthenaDexProfileResolver.Resolution;
import com.frostwork.bgenhance.hooks.athena.AthenaProfileSpec.AccessorSpec;
import com.frostwork.bgenhance.hooks.athena.AthenaProfileSpec.MethodDescriptor;
import com.frostwork.bgenhance.hooks.athena.AthenaTerminalRuntime.Capability;
import com.frostwork.bgenhance.hooks.athena.AthenaTerminalRuntime.SharedMemoryCapability;
import java.lang.reflect.Modifier;
import java.util.List;
import org.junit.Test;

public final class AthenaDexProfileResolverTest {
    private static final String PROC = "Lcom/oplus/app/athena/ProcDetailInfo;";
    private static final String CLEAR = "Lcom/oplus/app/athena/ClearRecord;";
    private static final String KEEP = "Lcom/oplus/app/athena/KeepRecord;";
    private static final String LIST = "Ljava/util/List;";
    private static final String MAP = "Ljava/util/Map;";
    private static final String STR = "Ljava/lang/String;";
    private static final String OBJ = "Ljava/lang/Object;";

    @Test
    public void resolvesCompletelyRenamedObfuscatedAthenaLayoutWithShuffledGettersAndExtraCaller()
            throws Exception {
        byte[] dex = buildNovelAthenaDex(true, true, false);
        List<AthenaDexReader.DexImage> images = AthenaDexReader.parse(dex);

        Resolution resolution = AthenaDexProfileResolver.resolve(images);
        assertTrue(
                String.valueOf(resolution.failureOrNull()) + " " + resolution.detail(),
                resolution.isResolved());

        AthenaProfileSpec profile = resolution.profileOrNull();
        assertNotNull(profile);
        assertEquals(AthenaDexProfileResolver.DYNAMIC_PROFILE_ID, profile.id());
        assertTrue(profile.isDynamic());

        assertEquals("z9.p1", profile.capability(Capability.PERIODIC_SINGLE).owner());
        assertEquals("ps", profile.capability(Capability.PERIODIC_SINGLE).methodName());
        assertEquals("z9.p1", profile.capability(Capability.PERIODIC_LIST).owner());
        assertEquals("pl", profile.capability(Capability.PERIODIC_LIST).methodName());
        assertEquals("z9.t2", profile.capability(Capability.TOURNAMENT_SINGLE).owner());
        assertEquals("ts", profile.capability(Capability.TOURNAMENT_SINGLE).methodName());
        assertEquals("q7.m3", profile.capability(Capability.MEMORY_SINGLE).owner());
        assertEquals("ms", profile.capability(Capability.MEMORY_SINGLE).methodName());
        assertEquals("q7.m3", profile.capability(Capability.MEMORY_GROUP).owner());
        assertEquals("mg", profile.capability(Capability.MEMORY_GROUP).methodName());
        assertEquals("q7.m3", profile.capability(Capability.MEMORY_PRERELEASE).owner());
        assertEquals("mp", profile.capability(Capability.MEMORY_PRERELEASE).methodName());

        // 12 unique direct callers (including an extra 12th tournament caller).
        assertEquals(12, profile.callers().size());

        // Shuffled candidate, group, and action accessors all resolved semantically.
        AccessorSpec acc = profile.accessors();
        assertEquals("q7.m3", acc.memoryOwnerClass());
        assertEquals("act", acc.actionFieldName());
        assertEquals("z9.a0", acc.actionFieldType());
        assertEquals("z9.b0", acc.actionCodeDeclaringClass());
        assertEquals("code", acc.actionCodeMethodName());
        assertEquals("gPkg", acc.candidatePackageMethod());
        assertEquals("gProc", acc.candidateProcessMethod());
        assertEquals("gPid", acc.candidatePidMethod());
        assertEquals("gUid", acc.candidateUidMethod());
        assertEquals("gUser", acc.candidateUserIdMethod());
        assertEquals("gInfo", acc.candidateProcDetailMethod());
        assertEquals("grpPkg", acc.groupPackageMethod());
        assertEquals("grpUser", acc.groupUserIdMethod());
        assertEquals("grpMap", acc.groupCandidatesMethod());

        // Verified shared memory executors resolved cleanly when both 10-arg and 9-arg exist.
        assertEquals(2, profile.sharedMemoryCapabilities().size());
        MethodDescriptor sharedExec =
                profile.sharedMemoryCapability(SharedMemoryCapability.MEMORY_SHARED_EXECUTOR);
        MethodDescriptor sharedEntry =
                profile.sharedMemoryCapability(SharedMemoryCapability.MEMORY_SHARED_ENTRY);
        assertEquals("z9.b0", sharedExec.owner());
        assertEquals("execKill", sharedExec.methodName());
        assertEquals("z9.b0", sharedEntry.owner());
        assertEquals("entryKill", sharedEntry.methodName());
    }

    @Test
    public void omitsSharedMemoryExecutorsWhenOnlyNineArgExists() throws Exception {
        byte[] dex = buildNovelAthenaDex(false, false, false);
        Resolution resolution = AthenaDexProfileResolver.resolve(AthenaDexReader.parse(dex));

        assertTrue(String.valueOf(resolution.failureOrNull()), resolution.isResolved());
        AthenaProfileSpec profile = resolution.profileOrNull();
        assertTrue(profile.sharedMemoryCapabilities().isEmpty());
        assertEquals(11, profile.callers().size());
    }

    @Test
    public void failsOpenOnAmbiguousTerminalAnchor() throws Exception {
        byte[] dex = buildNovelAthenaDex(false, false, true);
        Resolution resolution = AthenaDexProfileResolver.resolve(AthenaDexReader.parse(dex));

        assertFalse(resolution.isResolved());
        assertEquals(Failure.AMBIGUOUS_PERIODIC_SINGLE, resolution.failureOrNull());
    }

    @Test
    public void failsOpenWhenAnyTerminalLacksDirectCallers() throws Exception {
        SyntheticDexBuilder builder = buildNovelAthenaBuilder(false, false, false, false);
        Resolution resolution = AthenaDexProfileResolver.resolve(
                AthenaDexReader.parse(builder.buildDex35()));

        assertFalse(resolution.isResolved());
        assertEquals(Failure.MISSING_DIRECT_CALLER, resolution.failureOrNull());
        assertEquals(Capability.PERIODIC_LIST.name(), resolution.detail());
    }

    @Test
    public void failsOpenWhenActionCodeMethodIsAmbiguous() throws Exception {
        SyntheticDexBuilder builder = new SyntheticDexBuilder();
        populateBaseClasses(builder, false, false, false, true, true);
        Resolution resolution = AthenaDexProfileResolver.resolve(
                AthenaDexReader.parse(builder.buildDex35()));

        assertFalse(resolution.isResolved());
        assertEquals(Failure.AMBIGUOUS_ACTION_CODE_METHOD, resolution.failureOrNull());
    }

    @Test
    public void omitsUnlinkedSharedMemoryExecutorEvenWhenTenArgHasKillStrings() throws Exception {
        SyntheticDexBuilder builder = new SyntheticDexBuilder();
        populateBaseClasses(builder, false, false, false, true, false);
        // Add an unlinked 10-arg method with kill strings on z9.b0; entryKill never invokes it.
        // Build via a fresh class table by adding a dedicated helper below.
        SyntheticDexBuilder unlinked = new SyntheticDexBuilder();
        SyntheticDexBuilder.ClassBuilder base =
                unlinked.addClass("Lz9/b0;", OBJ, Modifier.PUBLIC);
        base.instanceField("rawCode", "I", Modifier.PRIVATE);
        base.instanceField("subCode", "I", Modifier.PRIVATE);
        base.method("code", Modifier.PUBLIC, "I")
                .iget("Lz9/b0;", "I", "subCode")
                .ifLez()
                .iget("Lz9/b0;", "I", "rawCode")
                .returnVoid();
        base.method("entryKill", Modifier.PUBLIC, "V",
                        "I", "I", STR, "I", "I", "I", STR, STR, STR)
                .returnVoid();
        base.method("execKill", Modifier.PUBLIC, "V",
                        "I", "I", STR, "I", "I", "I", "I", STR, STR, STR)
                .constString("pid")
                .constString("uid")
                .constString("pkg")
                .constString("proc")
                .returnVoid();
        unlinked.addClass("Lz9/a0;", "Lz9/b0;", Modifier.PUBLIC);
        SyntheticDexBuilder.ClassBuilder periodic =
                unlinked.addClass("Lz9/p1;", OBJ, Modifier.PUBLIC);
        periodic.method("ps", Modifier.PRIVATE, "V", STR, "I", PROC, CLEAR)
                .constString("PeriodicDeepClearAction").constInt(321).returnVoid();
        periodic.method("pl", Modifier.PRIVATE, "V", LIST, CLEAR, KEEP, "I")
                .constString("PeriodicDeepClearAction").constInt(322).returnVoid();
        periodic.method("callPs", Modifier.PRIVATE, "V", LIST, MAP, CLEAR, KEEP, "I")
                .invokeDirect("Lz9/p1;", "ps", "V", STR, "I", PROC, CLEAR).returnVoid();
        periodic.method("callPl", Modifier.PUBLIC, "V")
                .invokeDirect("Lz9/p1;", "pl", "V", LIST, CLEAR, KEEP, "I").returnVoid();
        SyntheticDexBuilder.ClassBuilder tournament =
                unlinked.addClass("Lz9/t2;", "Lz9/b0;", Modifier.PUBLIC);
        tournament.method("ts", Modifier.PRIVATE, "V", PROC, CLEAR, KEEP, "I", "I", STR)
                .constString("ClearSpecAppAction").returnVoid();
        tournament.method("tc0", Modifier.PRIVATE, "V", "I")
                .invokeDirect("Lz9/t2;", "ts", "V", PROC, CLEAR, KEEP, "I", "I", STR).returnVoid();
        unlinked.addClass("Lq7/s6;", OBJ, Modifier.PUBLIC);
        unlinked.addClass("Lq7/r5;", OBJ, Modifier.PUBLIC);
        SyntheticDexBuilder.ClassBuilder cand = unlinked.addClass("Lq7/c4;", OBJ, Modifier.PUBLIC);
        cand.instanceField("p", PROC, Modifier.PRIVATE);
        cand.method("gInfo", Modifier.PUBLIC, PROC).iget("Lq7/c4;", PROC, "p").returnVoid();
        cand.method("gPkg", Modifier.PUBLIC, STR).iget("Lq7/c4;", PROC, "p").iget(PROC, STR, "pkgName").returnVoid();
        cand.method("gProc", Modifier.PUBLIC, STR).iget("Lq7/c4;", PROC, "p").iget(PROC, STR, "procName").returnVoid();
        cand.method("gPid", Modifier.PUBLIC, "I").iget("Lq7/c4;", PROC, "p").iget(PROC, "I", "pid").returnVoid();
        cand.method("gUid", Modifier.PUBLIC, "I").iget("Lq7/c4;", PROC, "p").iget(PROC, "I", "uid").returnVoid();
        cand.method("gUser", Modifier.PUBLIC, "I").iget("Lq7/c4;", PROC, "p").iget(PROC, "I", "userId").returnVoid();
        SyntheticDexBuilder.ClassBuilder group = unlinked.addClass("Lq7/g5;", OBJ, Modifier.PUBLIC);
        group.instanceField("fPkg", STR, Modifier.PRIVATE);
        group.instanceField("fUser", "I", Modifier.PRIVATE);
        group.instanceField("fMap", MAP, Modifier.PRIVATE);
        group.method("toString", Modifier.PUBLIC, STR).constString("packageName:").constString(", userId:").iget("Lq7/g5;", STR, "fPkg").iget("Lq7/g5;", "I", "fUser").returnVoid();
        group.method("grpPkg", Modifier.PUBLIC, STR).iget("Lq7/g5;", STR, "fPkg").returnVoid();
        group.method("grpUser", Modifier.PUBLIC, "I").iget("Lq7/g5;", "I", "fUser").returnVoid();
        group.method("grpMap", Modifier.PUBLIC, MAP).iget("Lq7/g5;", MAP, "fMap").returnVoid();
        SyntheticDexBuilder.ClassBuilder memory = unlinked.addClass("Lq7/m3;", OBJ, Modifier.PUBLIC);
        memory.instanceField("act", "Lz9/a0;", Modifier.PRIVATE | Modifier.FINAL);
        memory.method("mp", Modifier.PRIVATE, LIST, LIST, MAP, "Lq7/s6;", MAP).constString("MemoryGuardAction").constString("memory_guard_proc_sort_rule").returnVoid();
        memory.method("ms", Modifier.PRIVATE, "V", "Lq7/c4;", "Lq7/s6;").constString("MemoryGuardAction").constString("releaseMemory kill ").returnVoid();
        memory.method("mg", Modifier.PRIVATE, "V", "Lq7/g5;", "Lq7/s6;", "Lq7/r5;").constString("MemoryGuardAction").constString(", FastClear[").returnVoid();
        memory.method("callMp", Modifier.PRIVATE, LIST, LIST, MAP, MAP, "Lq7/s6;", "Z", "Z").invokeDirect("Lq7/m3;", "mp", LIST, LIST, MAP, "Lq7/s6;", MAP).returnVoid();
        memory.method("callMem", Modifier.PRIVATE, "V", LIST, "Lq7/s6;", MAP).invokeDirect("Lq7/m3;", "ms", "V", "Lq7/c4;", "Lq7/s6;").invokeDirect("Lq7/m3;", "mg", "V", "Lq7/g5;", "Lq7/s6;", "Lq7/r5;").returnVoid();

        Resolution res = AthenaDexProfileResolver.resolve(
                AthenaDexReader.parse(unlinked.buildDex35()));
        assertTrue(String.valueOf(res.failureOrNull()), res.isResolved());
        assertTrue(res.profileOrNull().sharedMemoryCapabilities().isEmpty());
    }

    static byte[] buildNovelAthenaDex(
            boolean includeExtraCaller,
            boolean includeSharedExecutors,
            boolean duplicatePeriodicAnchor) {
        return buildNovelAthenaBuilder(
                includeExtraCaller, includeSharedExecutors, duplicatePeriodicAnchor, true)
                .buildDex35();
    }

    private static SyntheticDexBuilder buildNovelAthenaBuilder(
            boolean includeExtraCaller,
            boolean includeSharedExecutors,
            boolean duplicatePeriodicAnchor,
            boolean includePeriodicListCaller) {
        SyntheticDexBuilder builder = new SyntheticDexBuilder();
        populateBaseClasses(
                builder,
                includeExtraCaller,
                includeSharedExecutors,
                duplicatePeriodicAnchor,
                includePeriodicListCaller,
                false);
        return builder;
    }

    private static void populateBaseClasses(
            SyntheticDexBuilder builder,
            boolean includeExtraCaller,
            boolean includeSharedExecutors,
            boolean duplicatePeriodicAnchor,
            boolean includePeriodicListCaller,
            boolean duplicateActionCode) {
        // ClearAction base class z9.b0
        SyntheticDexBuilder.ClassBuilder base = builder.addClass("Lz9/b0;", OBJ, Modifier.PUBLIC);
        base.instanceField("rawCode", "I", Modifier.PRIVATE);
        base.instanceField("subCode", "I", Modifier.PRIVATE);
        base.instanceField("cfg", "Lq7/d;", Modifier.PRIVATE);
        base.method("rawOnly", Modifier.PUBLIC, "I")
                .iget("Lz9/b0;", "I", "rawCode")
                .returnVoid();
        base.method("withCfg", Modifier.PUBLIC, "I")
                .iget("Lz9/b0;", "Lq7/d;", "cfg")
                .iget("Lz9/b0;", "I", "rawCode")
                .iget("Lz9/b0;", "I", "subCode")
                .ifLez()
                .returnVoid();
        base.method("code", Modifier.PUBLIC, "I")
                .iget("Lz9/b0;", "I", "subCode")
                .ifLez()
                .iget("Lz9/b0;", "I", "rawCode")
                .returnVoid();
        if (duplicateActionCode) {
            base.method("codeDup", Modifier.PUBLIC, "I")
                    .iget("Lz9/b0;", "I", "subCode")
                    .ifLez()
                    .iget("Lz9/b0;", "I", "rawCode")
                    .returnVoid();
        }
        // Always add 9-arg; only add 10-arg when includeSharedExecutors is true.
        SyntheticDexBuilder.MethodBuilder entry = base.method(
                "entryKill", Modifier.PUBLIC, "V",
                "I", "I", STR, "I", "I", "I", STR, STR, STR);
        if (includeSharedExecutors) {
            base.method("execKill", Modifier.PUBLIC, "V",
                            "I", "I", STR, "I", "I", "I", "I", STR, STR, STR)
                    .constString("pid")
                    .constString("uid")
                    .constString("pkg")
                    .constString("proc")
                    .returnVoid();
            entry.invokeVirtual("Lz9/b0;", "execKill", "V",
                    "I", "I", STR, "I", "I", "I", "I", STR, STR, STR);
        }
        entry.returnVoid();

        // Action subclass z9.a0 extends z9.b0
        builder.addClass("Lz9/a0;", "Lz9/b0;", Modifier.PUBLIC);

        // Periodic owner z9.p1
        SyntheticDexBuilder.ClassBuilder periodic =
                builder.addClass("Lz9/p1;", OBJ, Modifier.PUBLIC);
        periodic.method("ps", Modifier.PRIVATE, "V", STR, "I", PROC, CLEAR)
                .constString("PeriodicDeepClearAction")
                .constInt(321)
                .returnVoid();
        if (duplicatePeriodicAnchor) {
            periodic.method("psDup", Modifier.PRIVATE, "V", STR, "I", PROC, CLEAR)
                    .constString("PeriodicDeepClearAction")
                    .constInt(321)
                    .returnVoid();
        }
        periodic.method("pl", Modifier.PRIVATE, "V", LIST, CLEAR, KEEP, "I")
                .constString("PeriodicDeepClearAction")
                .constInt(322)
                .returnVoid();
        periodic.method("callPs", Modifier.PRIVATE, "V", LIST, MAP, CLEAR, KEEP, "I")
                .invokeDirect("Lz9/p1;", "ps", "V", STR, "I", PROC, CLEAR)
                .returnVoid();
        if (includePeriodicListCaller) {
            periodic.method("callPl", Modifier.PUBLIC, "V")
                    .invokeDirect("Lz9/p1;", "pl", "V", LIST, CLEAR, KEEP, "I")
                    .returnVoid();
        }

        // Tournament owner z9.t2 extends z9.b0
        SyntheticDexBuilder.ClassBuilder tournament =
                builder.addClass("Lz9/t2;", "Lz9/b0;", Modifier.PUBLIC);
        tournament.method("ts", Modifier.PRIVATE, "V", PROC, CLEAR, KEEP, "I", "I", STR)
                .constString("ClearSpecAppAction")
                .returnVoid();
        int tournamentCallers = includeExtraCaller ? 8 : 7;
        for (int i = 0; i < tournamentCallers; i++) {
            tournament.method("tc" + i, Modifier.PRIVATE, "V", "I")
                    .invokeDirect("Lz9/t2;", "ts", "V", PROC, CLEAR, KEEP, "I", "I", STR)
                    .returnVoid();
        }

        // State & stop-state helper classes
        builder.addClass("Lq7/s6;", OBJ, Modifier.PUBLIC);
        builder.addClass("Lq7/r5;", OBJ, Modifier.PUBLIC);

        // Candidate class q7.c4 with shuffled getter names
        SyntheticDexBuilder.ClassBuilder cand =
                builder.addClass("Lq7/c4;", OBJ, Modifier.PUBLIC);
        cand.instanceField("p", PROC, Modifier.PRIVATE);
        cand.instanceField("other", "I", Modifier.PRIVATE);
        cand.method("gInfo", Modifier.PUBLIC, PROC)
                .iget("Lq7/c4;", PROC, "p")
                .returnVoid();
        cand.method("gPkg", Modifier.PUBLIC, STR)
                .iget("Lq7/c4;", PROC, "p")
                .iget(PROC, STR, "pkgName")
                .returnVoid();
        cand.method("gProc", Modifier.PUBLIC, STR)
                .iget("Lq7/c4;", PROC, "p")
                .iget(PROC, STR, "procName")
                .returnVoid();
        cand.method("gPid", Modifier.PUBLIC, "I")
                .iget("Lq7/c4;", PROC, "p")
                .iget(PROC, "I", "pid")
                .returnVoid();
        cand.method("gUid", Modifier.PUBLIC, "I")
                .iget("Lq7/c4;", PROC, "p")
                .iget(PROC, "I", "uid")
                .returnVoid();
        cand.method("gUser", Modifier.PUBLIC, "I")
                .iget("Lq7/c4;", PROC, "p")
                .iget(PROC, "I", "userId")
                .returnVoid();
        // Decoy int getter reading an unrelated field
        cand.method("gAdj", Modifier.PUBLIC, "I")
                .iget("Lq7/c4;", "I", "other")
                .returnVoid();

        // Group class q7.g5 with shuffled getter names
        SyntheticDexBuilder.ClassBuilder group =
                builder.addClass("Lq7/g5;", OBJ, Modifier.PUBLIC);
        group.instanceField("fPkg", STR, Modifier.PRIVATE);
        group.instanceField("fUser", "I", Modifier.PRIVATE);
        group.instanceField("fMap", MAP, Modifier.PRIVATE);
        group.instanceField("fExtraInt", "I", Modifier.PRIVATE);
        group.method("toString", Modifier.PUBLIC, STR)
                .constString("packageName:")
                .constString(", userId:")
                .iget("Lq7/g5;", STR, "fPkg")
                .iget("Lq7/g5;", "I", "fUser")
                .returnVoid();
        group.method("hashCode", Modifier.PUBLIC, "I")
                .iget("Lq7/g5;", STR, "fPkg")
                .iget("Lq7/g5;", "I", "fUser")
                .returnVoid();
        group.method("grpPkg", Modifier.PUBLIC, STR)
                .iget("Lq7/g5;", STR, "fPkg")
                .returnVoid();
        group.method("grpUser", Modifier.PUBLIC, "I")
                .iget("Lq7/g5;", "I", "fUser")
                .returnVoid();
        group.method("grpMap", Modifier.PUBLIC, MAP)
                .iget("Lq7/g5;", MAP, "fMap")
                .returnVoid();
        group.method("decoyInt", Modifier.PUBLIC, "I")
                .iget("Lq7/g5;", "I", "fExtraInt")
                .returnVoid();

        // Memory owner q7.m3
        SyntheticDexBuilder.ClassBuilder memory =
                builder.addClass("Lq7/m3;", OBJ, Modifier.PUBLIC);
        memory.instanceField("act", "Lz9/a0;", Modifier.PRIVATE | Modifier.FINAL);
        memory.method("mp", Modifier.PRIVATE, LIST, LIST, MAP, "Lq7/s6;", MAP)
                .constString("MemoryGuardAction")
                .constString("memory_guard_proc_sort_rule")
                .returnVoid();
        memory.method("ms", Modifier.PRIVATE, "V", "Lq7/c4;", "Lq7/s6;")
                .constString("MemoryGuardAction")
                .constString("releaseMemory kill ")
                .returnVoid();
        memory.method("mg", Modifier.PRIVATE, "V", "Lq7/g5;", "Lq7/s6;", "Lq7/r5;")
                .constString("MemoryGuardAction")
                .constString(", FastClear[")
                .returnVoid();
        memory.method("callMp", Modifier.PRIVATE, LIST, LIST, MAP, MAP, "Lq7/s6;", "Z", "Z")
                .invokeDirect("Lq7/m3;", "mp", LIST, LIST, MAP, "Lq7/s6;", MAP)
                .returnVoid();
        memory.method("callMem", Modifier.PRIVATE, "V", LIST, "Lq7/s6;", MAP)
                .invokeDirect("Lq7/m3;", "ms", "V", "Lq7/c4;", "Lq7/s6;")
                .invokeDirect("Lq7/m3;", "mg", "V", "Lq7/g5;", "Lq7/s6;", "Lq7/r5;")
                .returnVoid();
    }
}
