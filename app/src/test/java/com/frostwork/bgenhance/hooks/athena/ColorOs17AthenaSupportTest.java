package com.frostwork.bgenhance.hooks.athena;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNotSame;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

import com.frostwork.bgenhance.FeatureIds;
import com.frostwork.bgenhance.HookEvent;
import com.frostwork.bgenhance.hooks.athena.AthenaTerminalRuntime.AbiProfile;
import com.frostwork.bgenhance.hooks.athena.AthenaTerminalRuntime.Capability;
import com.frostwork.bgenhance.hooks.athena.AthenaTerminalRuntime.CapabilityMatrix;
import com.frostwork.bgenhance.hooks.athena.AthenaTerminalRuntime.DirectCaller;
import com.frostwork.bgenhance.hooks.athena.AthenaTerminalRuntime.SharedMemoryCapability;
import com.frostwork.bgenhance.hooks.athena.AthenaTerminalRuntime.Status;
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
import java.lang.reflect.Constructor;
import java.lang.reflect.Executable;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.Test;

public final class ColorOs17AthenaSupportTest {
    private static final String CLEAR =
            "com.oplus.athena.systemservice.action.prockill.clear.";
    private static final String PERIODIC_OWNER = CLEAR + "m";
    private static final String TOURNAMENT_OWNER = CLEAR + "e";
    private static final String MEMORY_OWNER = CLEAR + "releasememory.MemoryReleaser";
    private static final String ACTION_BASE = CLEAR + "c";
    private static final String ACTION_TYPE = CLEAR + "k";
    private static final String GROUP_TYPE = CLEAR + "releasememory.c";
    private static final String CANDIDATE_TYPE = "s1.z";
    private static final String STATE_TYPE = "s1.y";
    private static final String STOP_STATE_TYPE = "r0.a";

    private static final String PROTECTED = "example.protected";
    private static final String ALLOWED = "example.allowed";
    private static final int UID = 10_321;
    private static final int ALLOWED_UID = 10_322;
    private static final int PID = 4321;
    private static final Object ORIGINAL = new Object();

    @Test
    public void selectsColorOs17ProfileAndRejectsEveryDecoyOverload() throws Exception {
        ClassLoader loader = colorOs17Loader(Set.of());
        CapabilityMatrix matrix = AthenaTerminalRuntime.inspect(loader);

        assertEquals(AbiProfile.COLOROS17_CLEAR, matrix.profile());
        assertTrue(matrix.summary(), matrix.allAvailable());
        assertTrue(matrix.summary().startsWith("profile=coloros17_clear,"));

        for (Capability capability : Capability.values()) {
            Method target = matrix.methodOrNull(capability);
            assertNotNull(capability.name(), target);
            assertEquals(Modifier.PRIVATE, target.getModifiers());
            assertTrue(capability.name(), matrix.matches(capability, target));

            int matches = 0;
            for (Method candidate : target.getDeclaringClass().getDeclaredMethods()) {
                if (matrix.matches(capability, candidate)) matches++;
            }
            assertEquals(capability.name(), 1, matches);
        }

        for (DirectCaller caller : DirectCaller.values()) {
            Method target = matrix.callerMethodOrNull(caller);
            assertNotNull(caller.name(), target);
            assertEquals(caller.modifiers(), target.getModifiers());
            assertTrue(caller.name(), matrix.matches(caller, target));

            int matches = 0;
            for (Method candidate : target.getDeclaringClass().getDeclaredMethods()) {
                if (matrix.matches(caller, candidate)) matches++;
            }
            assertEquals(caller.name(), 1, matches);
        }

        assertEquals(
                "android.os.Bundle",
                matrix.callerMethodOrNull(DirectCaller.TOURNAMENT_D0_CALLER)
                        .getParameterTypes()[0].getName());
        assertEquals(
                "android.os.Bundle",
                matrix.callerMethodOrNull(DirectCaller.TOURNAMENT_E0_CALLER)
                        .getParameterTypes()[0].getName());
        assertEquals(
                "android.os.Bundle",
                matrix.callerMethodOrNull(DirectCaller.TOURNAMENT_F0_CALLER)
                        .getParameterTypes()[0].getName());

        assertEquals(
                Arrays.asList(
                        SharedMemoryCapability.MEMORY_SHARED_EXECUTOR,
                        SharedMemoryCapability.MEMORY_SHARED_ENTRY),
                matrix.sharedMemoryCapabilities());
        for (SharedMemoryCapability shared : SharedMemoryCapability.values()) {
            Method target = matrix.sharedMemoryMethodOrNull(shared);
            assertNotNull(shared.name(), target);
            assertEquals(ACTION_BASE, target.getDeclaringClass().getName());
            assertEquals(Modifier.PUBLIC, target.getModifiers());
            assertEquals(void.class, target.getReturnType());
            assertEquals(Status.AVAILABLE, matrix.sharedMemoryStatus(shared));
            assertTrue(shared.name(), matrix.matches(shared, target));

            int matches = 0;
            for (Method candidate : target.getDeclaringClass().getDeclaredMethods()) {
                if (matrix.matches(shared, candidate)) matches++;
            }
            assertEquals(shared.name(), 1, matches);
        }
        assertTrue(matrix.summary().contains(
                "shared_memory_shared_executor=AVAILABLE"));
        assertTrue(matrix.summary().contains(
                "shared_memory_shared_entry=AVAILABLE"));
    }

    @Test
    public void neverMixesProfilesAndRejectsCrossProfileMatches() {
        ClassLoader legacyLoader = getClass().getClassLoader();
        CapabilityMatrix legacyMatrix = AthenaTerminalRuntime.inspect(legacyLoader);
        assertEquals(AbiProfile.LEGACY_B4_E4, legacyMatrix.profile());
        assertTrue(legacyMatrix.allAvailable());

        ClassLoader colorOs17Loader = colorOs17Loader(Set.of());
        CapabilityMatrix colorOs17Matrix = AthenaTerminalRuntime.inspect(colorOs17Loader);
        assertEquals(AbiProfile.COLOROS17_CLEAR, colorOs17Matrix.profile());
        assertTrue(colorOs17Matrix.allAvailable());

        assertFalse(colorOs17Matrix.matches(
                Capability.TOURNAMENT_SINGLE,
                legacyMatrix.methodOrNull(Capability.TOURNAMENT_SINGLE)));
        assertFalse(legacyMatrix.matches(
                Capability.TOURNAMENT_SINGLE,
                colorOs17Matrix.methodOrNull(Capability.TOURNAMENT_SINGLE)));
        assertTrue(legacyMatrix.sharedMemoryCapabilities().isEmpty());
        assertFalse(legacyMatrix.matches(
                SharedMemoryCapability.MEMORY_SHARED_EXECUTOR,
                colorOs17Matrix.sharedMemoryMethodOrNull(
                        SharedMemoryCapability.MEMORY_SHARED_EXECUTOR)));

        Map<String, String> memoryOnly = new LinkedHashMap<>();
        memoryOnly.put(ACTION_BASE, actionBaseSource());
        memoryOnly.put(ACTION_TYPE, actionTypeSource());
        memoryOnly.put(CANDIDATE_TYPE, candidateSource());
        memoryOnly.put(STATE_TYPE, stateSource());
        memoryOnly.put(STOP_STATE_TYPE, stopStateSource());
        memoryOnly.put(GROUP_TYPE, groupSource());
        memoryOnly.put(MEMORY_OWNER, memoryOwnerSource());
        ClassLoader mixedLoader = InMemoryFixtureClassLoader.compile(
                getClass().getClassLoader(),
                memoryOnly,
                Set.of("e4.", "d3.", PERIODIC_OWNER, TOURNAMENT_OWNER));

        CapabilityMatrix mixedMatrix = AthenaTerminalRuntime.inspect(mixedLoader);
        assertFalse(mixedMatrix.allAvailable());
        assertEquals(AbiProfile.LEGACY_B4_E4, mixedMatrix.profile());
        assertEquals(Status.AVAILABLE, mixedMatrix.status(Capability.PERIODIC_SINGLE));
        assertEquals(Status.AVAILABLE, mixedMatrix.status(Capability.TOURNAMENT_SINGLE));
        assertEquals(Status.MISSING_CLASS, mixedMatrix.status(Capability.MEMORY_SINGLE));
    }

    @Test
    public void reportsPartialColorOs17FailuresAccurately() {
        ClassLoader missingStopState = colorOs17Loader(Set.of(STOP_STATE_TYPE));
        CapabilityMatrix stopStateMatrix = AthenaTerminalRuntime.inspect(missingStopState);
        assertFalse(stopStateMatrix.allAvailable());
        assertEquals(AbiProfile.COLOROS17_CLEAR, stopStateMatrix.profile());
        assertEquals(Status.AVAILABLE, stopStateMatrix.status(Capability.PERIODIC_SINGLE));
        assertEquals(Status.LOOKUP_FAILED, stopStateMatrix.status(Capability.MEMORY_GROUP));

        ClassLoader missingMemory = colorOs17Loader(Set.of(MEMORY_OWNER));
        CapabilityMatrix memoryMatrix = AthenaTerminalRuntime.inspect(missingMemory);
        assertFalse(memoryMatrix.allAvailable());
        assertEquals(AbiProfile.COLOROS17_CLEAR, memoryMatrix.profile());
        assertEquals(Status.AVAILABLE, memoryMatrix.status(Capability.TOURNAMENT_SINGLE));
        assertEquals(Status.MISSING_CLASS, memoryMatrix.status(Capability.MEMORY_SINGLE));
        assertEquals(Status.MISSING_CLASS, memoryMatrix.status(Capability.MEMORY_GROUP));
        assertEquals(Status.MISSING_CLASS, memoryMatrix.status(Capability.MEMORY_PRERELEASE));
        assertEquals(
                Status.MISSING_CLASS,
                memoryMatrix.callerStatus(DirectCaller.MEMORY_PRERELEASE_CALLER));
        assertEquals(
                Status.MISSING_CLASS,
                memoryMatrix.callerStatus(DirectCaller.MEMORY_TERMINAL_CALLER));

        ClassLoader missingMethod = colorOs17LoaderWithSources(
                Map.of(MEMORY_OWNER, memoryOwnerWithoutPrereleaseSource()));
        CapabilityMatrix missingMethodMatrix = AthenaTerminalRuntime.inspect(missingMethod);
        assertFalse(missingMethodMatrix.allAvailable());
        assertEquals(AbiProfile.COLOROS17_CLEAR, missingMethodMatrix.profile());
        assertEquals(Status.AVAILABLE, missingMethodMatrix.status(Capability.MEMORY_SINGLE));
        assertEquals(Status.AVAILABLE, missingMethodMatrix.status(Capability.MEMORY_GROUP));
        assertEquals(
                Status.MISSING_METHOD,
                missingMethodMatrix.status(Capability.MEMORY_PRERELEASE));

        ClassLoader missingSharedEntry = colorOs17LoaderWithSources(
                Map.of(ACTION_BASE, actionBaseWithoutSharedEntrySource()));
        CapabilityMatrix missingSharedMatrix =
                AthenaTerminalRuntime.inspect(missingSharedEntry);
        assertFalse(missingSharedMatrix.allAvailable());
        assertEquals(AbiProfile.COLOROS17_CLEAR, missingSharedMatrix.profile());
        assertEquals(
                Status.AVAILABLE,
                missingSharedMatrix.sharedMemoryStatus(
                        SharedMemoryCapability.MEMORY_SHARED_EXECUTOR));
        assertEquals(
                Status.MISSING_METHOD,
                missingSharedMatrix.sharedMemoryStatus(
                        SharedMemoryCapability.MEMORY_SHARED_ENTRY));
    }

    @Test
    public void preparesColorOs17IdentityAndActionAccessorsAndRejectsInvalidOwners()
            throws Exception {
        ClassLoader loader = colorOs17Loader(Set.of());
        CapabilityMatrix matrix = AthenaTerminalRuntime.inspect(loader);
        AthenaIdentityAdapter.Preparation preparation = AthenaIdentityAdapter.prepare(matrix);
        assertTrue(preparation.status().name(), preparation.isReady());

        AthenaIdentityAdapter.Prepared adapter = preparation.preparedOrNull();
        ProcDetailInfo process = process(PROTECTED, UID, PID);
        Object candidate = newCandidate(loader, process);
        Object group = newGroup(loader, PROTECTED, 0, candidate);
        Object owner = newMemoryOwner(loader, 4012);

        assertResolved(adapter.resolveProcess(process), PROTECTED, UID, PID);
        assertResolved(adapter.resolveCandidate(candidate), PROTECTED, UID, PID);
        assertResolved(
                adapter.resolveGroup(group),
                PROTECTED,
                UID,
                ResidencyTarget.UNKNOWN_PID);

        AthenaIdentityAdapter.ActionCodeResolution code = adapter.resolveActionCode(owner);
        assertTrue(code.isResolved());
        assertEquals(4012, code.code());

        Object nonPositiveOwner = newMemoryOwner(loader, 0);
        AthenaIdentityAdapter.ActionCodeResolution nonPositive =
                adapter.resolveActionCode(nonPositiveOwner);
        assertFalse(nonPositive.isResolved());
        assertEquals(AthenaIdentityAdapter.Failure.INVALID_ACTION_CODE,
                nonPositive.failureOrNull());

        Object conflictingCandidate = newConflictingCandidate(loader, process, UID + 1);
        assertEquals(
                AthenaIdentityAdapter.Failure.OBJECT_CONFLICT,
                adapter.resolveCandidate(conflictingCandidate).failureOrNull());

        Object mixedGroup = newGroup(
                loader, PROTECTED, 0, candidate, newCandidate(loader, process(PROTECTED, UID + 1, PID + 1)));
        assertEquals(
                AthenaIdentityAdapter.Failure.MULTIPLE_UIDS,
                adapter.resolveGroup(mixedGroup).failureOrNull());

        Object wrongPkgGroup = newGroup(
                loader, PROTECTED, 0, newCandidate(loader, process("example.other", UID, PID)));
        assertEquals(
                AthenaIdentityAdapter.Failure.OBJECT_CONFLICT,
                adapter.resolveGroup(wrongPkgGroup).failureOrNull());

        ClassLoader wrongFieldLoader = colorOs17LoaderWithSources(
                Map.of(MEMORY_OWNER, memoryOwnerWithWrongFieldTypeSource()));
        AthenaIdentityAdapter.Preparation wrongFieldPrep = AthenaIdentityAdapter.prepare(
                AthenaTerminalRuntime.inspect(wrongFieldLoader));
        assertFalse(wrongFieldPrep.isReady());
        assertEquals(
                AthenaIdentityAdapter.PreparationStatus.INVALID_ACCESSOR,
                wrongFieldPrep.status());

        ClassLoader missingMethodLoader = colorOs17LoaderWithSources(
                Map.of(ACTION_BASE, actionBaseWithoutESource()));
        AthenaIdentityAdapter.Preparation missingMethodPrep = AthenaIdentityAdapter.prepare(
                AthenaTerminalRuntime.inspect(missingMethodLoader));
        assertFalse(missingMethodPrep.isReady());
        assertEquals(
                AthenaIdentityAdapter.PreparationStatus.ACCESSOR_MISSING,
                missingMethodPrep.status());

        ClassLoader overriddenMethodLoader = colorOs17LoaderWithSources(
                Map.of(ACTION_TYPE, actionTypeOverridingESource()));
        AthenaIdentityAdapter.Preparation overriddenPrep = AthenaIdentityAdapter.prepare(
                AthenaTerminalRuntime.inspect(overriddenMethodLoader));
        assertFalse(overriddenPrep.isReady());
        assertEquals(
                AthenaIdentityAdapter.PreparationStatus.INVALID_ACCESSOR,
                overriddenPrep.status());
    }

    @Test
    public void installsAllColorOs17HooksAgainstResolvedOwnersAndInterceptsEndToEnd()
            throws Throwable {
        ClassLoader loader = colorOs17Loader(Set.of());
        CapabilityMatrix matrix = AthenaTerminalRuntime.inspect(loader);
        assertTrue(matrix.allAvailable());

        List<String> hookedOwners = new ArrayList<>();
        List<Method> deoptimized = new ArrayList<>();
        RecordingDiagnostics diagnostics = new RecordingDiagnostics();
        RuntimeConfigSnapshot snapshot = snapshot(
                Map.of(
                        PROTECTED, policy(PROTECTED, KillPolicy.all()),
                        ALLOWED, policy(ALLOWED, KillPolicy.none())));
        AthenaTerminalGate gate = new AthenaTerminalGate(
                resolverFor(snapshot, Map.of(PROTECTED, UID, ALLOWED, ALLOWED_UID)),
                diagnostics,
                (className, targetLoader, matcher, hooker) -> {
                    hookedOwners.add(className);
                    try {
                        int count = 0;
                        for (Method method : Class.forName(
                                className, false, targetLoader).getDeclaredMethods()) {
                            if (matcher.matches(method)) count++;
                        }
                        return count;
                    } catch (ClassNotFoundException error) {
                        throw new AssertionError(error);
                    }
                },
                AthenaIdentityAdapter::prepare,
                method -> {
                    deoptimized.add(method);
                    return true;
                });

        assertEquals("INSTALLED:terminals=6,deopt=11,shared=2", gate.install(loader));
        assertEquals(
                Arrays.asList(
                        PERIODIC_OWNER,
                        PERIODIC_OWNER,
                        TOURNAMENT_OWNER,
                        MEMORY_OWNER,
                        MEMORY_OWNER,
                        MEMORY_OWNER,
                        ACTION_BASE,
                        ACTION_BASE),
                hookedOwners);
        assertEquals(11, deoptimized.size());
        DirectCaller[] callers = DirectCaller.values();
        for (int index = 0; index < callers.length; index++) {
            assertTrue(
                    callers[index].name(),
                    matrix.matches(callers[index], deoptimized.get(index)));
        }

        ProcDetailInfo protectedProc = process(PROTECTED, UID, PID);
        ProcDetailInfo allowedProc = process(ALLOWED, ALLOWED_UID, PID + 1);
        Object owner = newMemoryOwner(loader, 4012);
        Object protectedCandidate = newCandidate(loader, protectedProc);
        Object allowedCandidate = newCandidate(loader, allowedProc);
        Object state = loader.loadClass(STATE_TYPE).getDeclaredConstructor().newInstance();
        Object stopState = loader.loadClass(STOP_STATE_TYPE).getDeclaredConstructor().newInstance();
        Object group = newGroup(loader, PROTECTED, 0, protectedCandidate);

        FakeChain periodicSingle = returning(
                ORIGINAL, null, "key", 1, protectedProc, new ClearRecord());
        assertNull(gate.interceptPeriodicSingle(periodicSingle));
        assertEquals(0, periodicSingle.proceedCalls());

        List<ProcDetailInfo> periodicSource = Collections.unmodifiableList(
                Arrays.asList(protectedProc, allowedProc));
        FakeChain periodicList = listReturning(
                null, periodicSource, new ClearRecord(), new KeepRecord(), 1);
        Object periodicFiltered = gate.interceptPeriodicList(periodicList);
        assertNotSame(periodicSource, periodicFiltered);
        assertEquals(List.of(allowedProc), periodicFiltered);
        assertEquals(1, periodicList.proceedCalls());

        FakeChain tournament = returning(
                ORIGINAL, null, protectedProc, new ClearRecord(), new KeepRecord(), 1, 78, "game");
        assertNull(gate.interceptTournament(tournament));
        assertEquals(0, tournament.proceedCalls());

        FakeChain memorySingle = returning(ORIGINAL, owner, protectedCandidate, state);
        assertNull(gate.interceptMemorySingle(memorySingle));
        assertEquals(0, memorySingle.proceedCalls());

        FakeChain memoryGroup = returning(ORIGINAL, owner, group, state, stopState);
        assertNull(gate.interceptMemoryGroup(memoryGroup));
        assertEquals(0, memoryGroup.proceedCalls());

        List<Object> prereleaseSource = Collections.unmodifiableList(
                Arrays.asList(protectedCandidate, allowedCandidate));
        FakeChain memoryPrerelease = listReturning(
                owner, prereleaseSource, Map.of(), state, Map.of());
        Object prereleaseFiltered = gate.interceptMemoryPrerelease(memoryPrerelease);
        assertNotSame(prereleaseSource, prereleaseFiltered);
        assertEquals(List.of(allowedCandidate), prereleaseFiltered);
        assertEquals(1, memoryPrerelease.proceedCalls());

        FakeChain invalidObject = returning(ORIGINAL, owner, new Object(), state);
        assertSame(ORIGINAL, gate.interceptMemorySingle(invalidObject));
        assertEquals(1, invalidObject.proceedCalls());

        FakeChain sharedProtected = returning(
                ORIGINAL, null, PID, UID, PROTECTED + ":worker",
                100, 100, 4008, 4008, "detail", "description", PROTECTED);
        assertNull(gate.interceptMemoryShared(sharedProtected));
        assertEquals(0, sharedProtected.proceedCalls());

        FakeChain sharedOtherCategory = returning(
                ORIGINAL, null, PID, UID, PROTECTED,
                100, 100, 2002, 2002, "detail", "description", PROTECTED);
        assertSame(ORIGINAL, gate.interceptMemoryShared(sharedOtherCategory));
        assertEquals(1, sharedOtherCategory.proceedCalls());

        FakeChain sharedMalformedPackage = returning(
                ORIGINAL, null, PID, UID, PROTECTED,
                100, 100, 4008, 4008, "detail", "description", "detail");
        assertSame(ORIGINAL, gate.interceptMemoryShared(sharedMalformedPackage));
        assertEquals(1, sharedMalformedPackage.proceedCalls());

        FakeChain sharedInvalidPid = returning(
                ORIGINAL, null, 0, UID, PROTECTED,
                100, 100, 4008, 4008, "detail", "description", PROTECTED);
        assertSame(ORIGINAL, gate.interceptMemoryShared(sharedInvalidPid));
        assertEquals(1, sharedInvalidPid.proceedCalls());

        FakeChain entryProtected = returning(
                ORIGINAL, null, PID, UID, PROTECTED + ":worker",
                100, 392, 4013, "detail", "description", PROTECTED);
        assertNull(gate.interceptMemoryEntry(entryProtected));
        assertEquals(0, entryProtected.proceedCalls());

        FakeChain entryOtherCategory = returning(
                ORIGINAL, null, PID, UID, PROTECTED,
                100, 392, 2002, "detail", "description", PROTECTED);
        assertSame(ORIGINAL, gate.interceptMemoryEntry(entryOtherCategory));
        assertEquals(1, entryOtherCategory.proceedCalls());

        FakeChain entryNonStringPackage = returning(
                ORIGINAL, null, PID, UID, PROTECTED,
                100, 392, 4008, "detail", "description", Integer.valueOf(1));
        assertSame(ORIGINAL, gate.interceptMemoryEntry(entryNonStringPackage));
        assertEquals(1, entryNonStringPackage.proceedCalls());

        assertEquals(4, diagnostics.failures.size());
        assertEquals(
                FeatureIds.MEMORY_OVER,
                diagnostics.decisions.get(diagnostics.decisions.size() - 1)
                        .trace().featureId());
    }

    @Test
    public void preventsDoubleEvaluationAcrossMemoryReleaserEntryAndSharedExecutor()
            throws Throwable {
        ClassLoader loader = colorOs17Loader(Set.of());
        CapabilityMatrix matrix = AthenaTerminalRuntime.inspect(loader);
        AthenaIdentityAdapter.Prepared adapter =
                AthenaIdentityAdapter.prepare(matrix).preparedOrNull();
        assertNotNull(adapter);

        RecordingDiagnostics diagnostics = new RecordingDiagnostics();
        RuntimeConfigSnapshot snapshot = snapshot(
                Map.of(
                        PROTECTED, policy(PROTECTED, KillPolicy.all()),
                        ALLOWED, policy(ALLOWED, KillPolicy.none())));
        AthenaTerminalGate gate = new AthenaTerminalGate(
                resolverFor(snapshot, Map.of(PROTECTED, UID, ALLOWED, ALLOWED_UID)),
                diagnostics,
                adapter,
                true);

        ProcDetailInfo allowedProc = process(ALLOWED, ALLOWED_UID, PID + 1);
        Object owner = newMemoryOwner(loader, 4008);
        Object allowedCandidate = newCandidate(loader, allowedProc);
        Object state = loader.loadClass(STATE_TYPE).getDeclaredConstructor().newInstance();

        FakeChain nestedShared = returning(
                ORIGINAL, null, PID + 1, ALLOWED_UID, ALLOWED + ":worker",
                100, 100, 4008, 4008, "detail", "description", ALLOWED);
        FakeChain nestedEntry = new FakeChain(
                null,
                ignored -> gate.interceptMemoryShared(nestedShared),
                PID + 1, ALLOWED_UID, ALLOWED + ":worker",
                100, 392, 4008, "detail", "description", ALLOWED);
        FakeChain outerSingle = new FakeChain(
                owner,
                ignored -> gate.interceptMemoryEntry(nestedEntry),
                allowedCandidate, state);

        assertSame(ORIGINAL, gate.interceptMemorySingle(outerSingle));
        assertEquals(1, outerSingle.proceedCalls());
        assertEquals(1, nestedEntry.proceedCalls());
        assertEquals(1, nestedShared.proceedCalls());
        assertEquals(1, diagnostics.decisions.size());

        FakeChain standaloneProtected = returning(
                ORIGINAL, null, PID, UID, PROTECTED,
                100, 100, 4008, 4008, "detail", "description", PROTECTED);
        assertNull(gate.interceptMemoryShared(standaloneProtected));
        assertEquals(0, standaloneProtected.proceedCalls());
        assertEquals(2, diagnostics.decisions.size());

        FakeChain entryNestedShared = returning(
                ORIGINAL, null, PID + 1, ALLOWED_UID, ALLOWED,
                100, 100, 4008, 4008, "detail", "description", ALLOWED);
        FakeChain entryOuter = new FakeChain(
                null,
                ignored -> gate.interceptMemoryShared(entryNestedShared),
                PID + 1, ALLOWED_UID, ALLOWED,
                100, 392, 4008, "detail", "description", ALLOWED);
        assertSame(ORIGINAL, gate.interceptMemoryEntry(entryOuter));
        assertEquals(1, entryOuter.proceedCalls());
        assertEquals(1, entryNestedShared.proceedCalls());
        assertEquals(3, diagnostics.decisions.size());

        RuntimeException vendorFailure = new RuntimeException("vendor kill error");
        FakeChain throwingEntry = new FakeChain(
                null,
                ignored -> { throw vendorFailure; },
                PID + 1, ALLOWED_UID, ALLOWED,
                100, 392, 4008, "detail", "description", ALLOWED);
        FakeChain throwingSingle = new FakeChain(
                owner,
                ignored -> gate.interceptMemoryEntry(throwingEntry),
                allowedCandidate, state);
        try {
            gate.interceptMemorySingle(throwingSingle);
            throw new AssertionError("vendor exception must propagate");
        } catch (RuntimeException error) {
            assertSame(vendorFailure, error);
        }
        assertEquals(1, throwingSingle.proceedCalls());
        assertEquals(1, throwingEntry.proceedCalls());

        FakeChain afterException = returning(
                ORIGINAL, null, PID, UID, PROTECTED,
                100, 100, 4008, 4008, "detail", "description", PROTECTED);
        assertNull(gate.interceptMemoryShared(afterException));
        assertEquals(0, afterException.proceedCalls());
    }

    @Test
    public void sharedExecutorPartialInstallFailureLeavesGateInactive() throws Throwable {
        ClassLoader loader = colorOs17Loader(Set.of());
        for (int failingCall : new int[]{7, 8}) {
            String expectedName = failingCall == 7
                    ? SharedMemoryCapability.MEMORY_SHARED_EXECUTOR.name()
                    : SharedMemoryCapability.MEMORY_SHARED_ENTRY.name();
            for (int failingCount : new int[]{0, 2}) {
                AtomicInteger installCalls = new AtomicInteger();
                AtomicInteger decisions = new AtomicInteger();
                AthenaTerminalGate gate = new AthenaTerminalGate(
                        (target, profile) -> {
                            decisions.incrementAndGet();
                            return null;
                        },
                        new RecordingDiagnostics(),
                        (className, targetLoader, matcher, hooker) -> {
                            int call = installCalls.incrementAndGet();
                            return call == failingCall ? failingCount : 1;
                        },
                        AthenaIdentityAdapter::prepare,
                        method -> true);

                String status = gate.install(loader);
                assertEquals(
                        "FAILED_FAIL_OPEN:PARTIAL=" + expectedName + ",count=" + failingCount,
                        status);
                assertEquals(failingCall, installCalls.get());

                FakeChain shared = returning(
                        ORIGINAL, null, PID, UID, PROTECTED,
                        100, 100, 4008, 4008, "detail", "description", PROTECTED);
                FakeChain entry = returning(
                        ORIGINAL, null, PID, UID, PROTECTED,
                        100, 392, 4008, "detail", "description", PROTECTED);
                assertSame(ORIGINAL, gate.interceptMemoryShared(shared));
                assertSame(ORIGINAL, gate.interceptMemoryEntry(entry));
                assertEquals(1, shared.proceedCalls());
                assertEquals(1, entry.proceedCalls());
                assertEquals(0, decisions.get());
            }
        }
    }

    private ClassLoader colorOs17Loader(Set<String> extraBlocked) {
        return colorOs17LoaderWithSources(Map.of(), extraBlocked);
    }

    private ClassLoader colorOs17LoaderWithSources(Map<String, String> overrides) {
        return colorOs17LoaderWithSources(overrides, Set.of());
    }

    private ClassLoader colorOs17LoaderWithSources(
            Map<String, String> overrides, Set<String> extraBlocked) {
        Map<String, String> sources = new LinkedHashMap<>();
        sources.put(ACTION_BASE, actionBaseSource());
        sources.put(ACTION_TYPE, actionTypeSource());
        sources.put(CANDIDATE_TYPE, candidateSource());
        sources.put(STATE_TYPE, stateSource());
        sources.put(STOP_STATE_TYPE, stopStateSource());
        sources.put(GROUP_TYPE, groupSource());
        sources.put(PERIODIC_OWNER, periodicOwnerSource());
        sources.put(TOURNAMENT_OWNER, tournamentOwnerSource());
        sources.put(MEMORY_OWNER, memoryOwnerSource());
        sources.putAll(overrides);
        InMemoryFixtureClassLoader compiled = InMemoryFixtureClassLoader.compile(
                getClass().getClassLoader(), sources, Set.of("b4.", "e4.", "d3."));
        return extraBlocked.isEmpty() ? compiled : compiled.excluding(extraBlocked);
    }

    private static Object newCandidate(ClassLoader loader, ProcDetailInfo process)
            throws Exception {
        Class<?> type = loader.loadClass(CANDIDATE_TYPE);
        Constructor<?> constructor = type.getDeclaredConstructor(ProcDetailInfo.class);
        return constructor.newInstance(process);
    }

    private static Object newConflictingCandidate(
            ClassLoader loader, ProcDetailInfo process, int overrideUid) throws Exception {
        Class<?> type = loader.loadClass(CANDIDATE_TYPE);
        Constructor<?> constructor = type.getDeclaredConstructor(
                ProcDetailInfo.class, int.class);
        return constructor.newInstance(process, overrideUid);
    }

    private static Object newGroup(
            ClassLoader loader, String packageName, int userId, Object... candidates)
            throws Exception {
        Class<?> groupType = loader.loadClass(GROUP_TYPE);
        Class<?> candidateType = loader.loadClass(CANDIDATE_TYPE);
        Object group = groupType.getDeclaredConstructor(String.class, int.class)
                .newInstance(packageName, userId);
        Method add = groupType.getDeclaredMethod("add", candidateType);
        for (Object candidate : candidates) {
            add.invoke(group, candidate);
        }
        return group;
    }

    private static Object newMemoryOwner(ClassLoader loader, int code) throws Exception {
        Class<?> ownerType = loader.loadClass(MEMORY_OWNER);
        return ownerType.getDeclaredConstructor(int.class).newInstance(code);
    }

    private static void assertResolved(
            AthenaIdentityAdapter.IdentityResolution resolution,
            String packageName,
            int uid,
            int pid) {
        assertTrue(String.valueOf(resolution.failureOrNull()), resolution.isResolved());
        AthenaIdentityAdapter.Identity identity = resolution.identityOrNull();
        assertEquals(packageName, identity.packageName());
        assertEquals(uid, identity.uid());
        assertEquals(pid, identity.pid());
    }

    private static AthenaTerminalGate.DecisionResolver resolverFor(
            RuntimeConfigSnapshot snapshot,
            Map<String, Integer> packageUids) {
        ResidencyIdentityIndex index = ResidencyIdentityIndex.build(snapshot, packageUids);
        ResidencyDecisionEngine engine = new ResidencyDecisionEngine(snapshot, index);
        return (target, profile) -> engine.decideKill(new KillContext(
                new ResidencyTarget(null, target.uid(), target.pid()),
                profile.path(),
                profile.featureId(),
                profile.hookTargetId()));
    }

    private static RuntimeConfigSnapshot snapshot(Map<String, AppResidencyPolicy> policies) {
        return RuntimeConfigSnapshot.available(1L, true, true, false, Map.of(), 2L, policies);
    }

    private static AppResidencyPolicy policy(String packageName, KillPolicy killPolicy) {
        AppResidencyPolicy base = ResidencyPresets.create(packageName, ResidencyMode.CUSTOM);
        return new AppResidencyPolicy(
                packageName,
                true,
                ResidencyMode.CUSTOM,
                killPolicy,
                base.freezePolicy(),
                base.wakePolicy(),
                base.resourcePolicy(),
                base.refreezePolicy());
    }

    private static ProcDetailInfo process(String packageName, int uid, int pid) {
        return new ProcDetailInfo(packageName, packageName + ":worker", uid, pid, uid / 100_000);
    }

    private static String actionBaseSource() {
        return "package com.oplus.athena.systemservice.action.prockill.clear;\n"
                + "public class c {\n"
                + "    private int code;\n"
                + "    public c(int code) { this.code = code; }\n"
                + "    public int E() { return code; }\n"
                + "    public void setCode(int code) { this.code = code; }\n"
                + "    public void h(int pid, int uid, String proc, int p3, int p4, int origCode, int effCode, String detail, String desc, String pkg) {}\n"
                + "    public void i(int pid, int uid, String proc, int adj, int origCode, int effCode, String detail, String desc, String pkg) {}\n"
                + "    public void h(String decoy) {}\n"
                + "    public static void h(int pid, int uid, String proc, int p3, int p4, int origCode, int effCode, String detail, String desc, String pkg, boolean decoy) {}\n"
                + "    public static void h(Integer pid, int uid, String proc, int p3, int p4, int origCode, int effCode, String detail, String desc, String pkg) {}\n"
                + "    public boolean h(int pid, int uid, String proc, int p3, int p4, int origCode, int effCode, String detail, String desc, CharSequence pkg) { return false; }\n"
                + "    public void i(String decoy) {}\n"
                + "    public static void i(int pid, int uid, String proc, int adj, int origCode, int effCode, String detail, String desc, String pkg, boolean decoy) {}\n"
                + "    public static void i(Integer pid, int uid, String proc, int adj, int origCode, int effCode, String detail, String desc, String pkg) {}\n"
                + "    private void i(int pid, int uid, String proc, int adj, int origCode, int effCode, String detail, CharSequence desc, String pkg) {}\n"
                + "}\n";
    }

    private static String actionBaseWithoutSharedEntrySource() {
        return "package com.oplus.athena.systemservice.action.prockill.clear;\n"
                + "public class c {\n"
                + "    private int code;\n"
                + "    public c(int code) { this.code = code; }\n"
                + "    public int E() { return code; }\n"
                + "    public void h(int pid, int uid, String proc, int p3, int p4, int origCode, int effCode, String detail, String desc, String pkg) {}\n"
                + "}\n";
    }

    private static String actionBaseWithoutESource() {
        return "package com.oplus.athena.systemservice.action.prockill.clear;\n"
                + "public class c {\n"
                + "    private int code;\n"
                + "    public c(int code) { this.code = code; }\n"
                + "    public int D() { return code; }\n"
                + "    public void h(int pid, int uid, String proc, int p3, int p4, int origCode, int effCode, String detail, String desc, String pkg) {}\n"
                + "    public void i(int pid, int uid, String proc, int adj, int origCode, int effCode, String detail, String desc, String pkg) {}\n"
                + "}\n";
    }

    private static String actionTypeSource() {
        return "package com.oplus.athena.systemservice.action.prockill.clear;\n"
                + "public class k extends c {\n"
                + "    public k(int code) { super(code); }\n"
                + "}\n";
    }

    private static String actionTypeOverridingESource() {
        return "package com.oplus.athena.systemservice.action.prockill.clear;\n"
                + "public class k extends c {\n"
                + "    public k(int code) { super(code); }\n"
                + "    @Override public int E() { return super.E(); }\n"
                + "}\n";
    }

    private static String candidateSource() {
        return "package s1;\n"
                + "import com.oplus.app.athena.ProcDetailInfo;\n"
                + "public class z {\n"
                + "    private final ProcDetailInfo process;\n"
                + "    private final int uidOverride;\n"
                + "    public z(ProcDetailInfo process) { this(process, process.uid); }\n"
                + "    public z(ProcDetailInfo process, int uidOverride) {\n"
                + "        this.process = process;\n"
                + "        this.uidOverride = uidOverride;\n"
                + "    }\n"
                + "    public String h() { return process.pkgName; }\n"
                + "    public String k() { return process.procName; }\n"
                + "    public int i() { return process.pid; }\n"
                + "    public int p() { return uidOverride; }\n"
                + "    public int q() { return process.userId; }\n"
                + "    public ProcDetailInfo j() { return process; }\n"
                + "}\n";
    }

    private static String stateSource() {
        return "package s1;\npublic class y {}\n";
    }

    private static String stopStateSource() {
        return "package r0;\npublic class a {}\n";
    }

    private static String groupSource() {
        return "package com.oplus.athena.systemservice.action.prockill.clear.releasememory;\n"
                + "import java.util.ArrayList;\n"
                + "import java.util.LinkedHashMap;\n"
                + "import java.util.List;\n"
                + "import java.util.Map;\n"
                + "import s1.z;\n"
                + "public class c {\n"
                + "    private final String packageName;\n"
                + "    private final int userId;\n"
                + "    private final Map<Integer, List<z>> candidates = new LinkedHashMap<>();\n"
                + "    public c(String packageName, int userId) {\n"
                + "        this.packageName = packageName;\n"
                + "        this.userId = userId;\n"
                + "    }\n"
                + "    public c add(z candidate) {\n"
                + "        candidates.computeIfAbsent(candidate.p(), ignored -> new ArrayList<>())\n"
                + "                .add(candidate);\n"
                + "        return this;\n"
                + "    }\n"
                + "    public String n() { return packageName; }\n"
                + "    public int y() { return userId; }\n"
                + "    public Map q() { return candidates; }\n"
                + "}\n";
    }

    private static String periodicOwnerSource() {
        return "package com.oplus.athena.systemservice.action.prockill.clear;\n"
                + "import com.oplus.app.athena.ClearRecord;\n"
                + "import com.oplus.app.athena.KeepRecord;\n"
                + "import com.oplus.app.athena.ProcDetailInfo;\n"
                + "import java.util.ArrayList;\n"
                + "import java.util.List;\n"
                + "import java.util.Map;\n"
                + "public class m {\n"
                + "    private void h(String k, int l, ProcDetailInfo p, ClearRecord r) {}\n"
                + "    private void l(List p, ClearRecord c, KeepRecord k, int n) {}\n"
                + "    private void j(List p, Map m, ClearRecord c, KeepRecord k, int n) {}\n"
                + "    public void k() {}\n"
                + "    private static void h(String k, Integer l, ProcDetailInfo p, ClearRecord r) {}\n"
                + "    private static void l(ArrayList p, ClearRecord c, KeepRecord k, Integer n) {}\n"
                + "    private static void j(ArrayList p, Map m, ClearRecord c, KeepRecord k, Integer n) {}\n"
                + "    private static void k(boolean decoy) {}\n"
                + "}\n";
    }

    private static String tournamentOwnerSource() {
        return "package com.oplus.athena.systemservice.action.prockill.clear;\n"
                + "import android.os.Bundle;\n"
                + "import com.oplus.app.athena.ClearRecord;\n"
                + "import com.oplus.app.athena.KeepRecord;\n"
                + "import com.oplus.app.athena.ProcDetailInfo;\n"
                + "import java.util.ArrayList;\n"
                + "public class e {\n"
                + "    private void I0(ProcDetailInfo p, ClearRecord c, KeepRecord k, int s, int code, String r) {}\n"
                + "    private void J0(Bundle b, int a, int c, String pkg, int uid, String r) {}\n"
                + "    private void K0(Bundle b, int a, int c, String pkg, int uid, String r) {}\n"
                + "    private void M0(Bundle b, ArrayList p, String pkg, int uid, String r, int code) {}\n"
                + "    private void W0(ArrayList p, int code, String r) {}\n"
                + "    private void Y0(ClearRecord c, KeepRecord k, int a, int b, String pkg, boolean en, int code, String r) {}\n"
                + "    private void Z0(ClearRecord c, KeepRecord k, ArrayList p, boolean en, int code, String r) {}\n"
                + "    private void E0(ClearRecord c, KeepRecord k, int a, int b, String pkg, int code, String r) {}\n"
                + "    private static void I0(ProcDetailInfo p, ClearRecord c, KeepRecord k, Integer s, int code, String r) {}\n"
                + "    private boolean I0(ProcDetailInfo p, ClearRecord c, KeepRecord k, int s, int code, CharSequence r) { return false; }\n"
                + "    private void J0(ClearRecord c, int a, int b, String pkg, int uid, String r) {}\n"
                + "    private void K0(ClearRecord c, int a, int b, String pkg, int uid, String r) {}\n"
                + "    private void M0(ClearRecord c, ArrayList p, String pkg, int uid, String r, int code) {}\n"
                + "    private static void W0(ArrayList p, Integer code, String r) {}\n"
                + "}\n";
    }

    private static String memoryOwnerSource() {
        return "package com.oplus.athena.systemservice.action.prockill.clear.releasememory;\n"
                + "import com.oplus.athena.systemservice.action.prockill.clear.k;\n"
                + "import java.util.ArrayList;\n"
                + "import java.util.List;\n"
                + "import java.util.Map;\n"
                + "import r0.a;\n"
                + "import s1.y;\n"
                + "import s1.z;\n"
                + "public class MemoryReleaser {\n"
                + "    private final k d;\n"
                + "    public MemoryReleaser(int code) { this.d = new k(code); }\n"
                + "    private void S0(z process, y state) {}\n"
                + "    private void R0(c group, y state, a stopState) {}\n"
                + "    private List<?> h1(List<?> p, Map<?, ?> s, y st, Map<?, ?> m) { return new ArrayList<>(p); }\n"
                + "    private List<?> J(List<?> p, Map<?, ?> s, Map<?, ?> m, y st, boolean a, boolean b) { return p; }\n"
                + "    private void T0(List<?> p, y st, Map<?, ?> m) {}\n"
                + "    private static void S0(z process, Object state) {}\n"
                + "    private boolean R0(c group, y state, Object stopState) { return false; }\n"
                + "    private ArrayList<?> h1(ArrayList<?> p, Map<?, ?> s, y st, Map<?, ?> m) { return new ArrayList<>(p); }\n"
                + "    private static ArrayList<?> J(ArrayList<?> p, Map<?, ?> s, Map<?, ?> m, y st, boolean a, boolean b) { return p; }\n"
                + "    public void T0(ArrayList<?> p, y st, Map<?, ?> m) {}\n"
                + "}\n";
    }

    private static String memoryOwnerWithoutPrereleaseSource() {
        return "package com.oplus.athena.systemservice.action.prockill.clear.releasememory;\n"
                + "import com.oplus.athena.systemservice.action.prockill.clear.k;\n"
                + "import java.util.List;\n"
                + "import java.util.Map;\n"
                + "import r0.a;\n"
                + "import s1.y;\n"
                + "import s1.z;\n"
                + "public class MemoryReleaser {\n"
                + "    private final k d;\n"
                + "    public MemoryReleaser(int code) { this.d = new k(code); }\n"
                + "    private void S0(z process, y state) {}\n"
                + "    private void R0(c group, y state, a stopState) {}\n"
                + "    private List<?> J(List<?> p, Map<?, ?> s, Map<?, ?> m, y st, boolean a, boolean b) { return p; }\n"
                + "    private void T0(List<?> p, y st, Map<?, ?> m) {}\n"
                + "}\n";
    }

    private static String memoryOwnerWithWrongFieldTypeSource() {
        return "package com.oplus.athena.systemservice.action.prockill.clear.releasememory;\n"
                + "import java.util.ArrayList;\n"
                + "import java.util.List;\n"
                + "import java.util.Map;\n"
                + "import r0.a;\n"
                + "import s1.y;\n"
                + "import s1.z;\n"
                + "public class MemoryReleaser {\n"
                + "    private final Object d = new Object();\n"
                + "    private void S0(z process, y state) {}\n"
                + "    private void R0(c group, y state, a stopState) {}\n"
                + "    private List<?> h1(List<?> p, Map<?, ?> s, y st, Map<?, ?> m) { return new ArrayList<>(p); }\n"
                + "    private List<?> J(List<?> p, Map<?, ?> s, Map<?, ?> m, y st, boolean a, boolean b) { return p; }\n"
                + "    private void T0(List<?> p, y st, Map<?, ?> m) {}\n"
                + "}\n";
    }

    private static FakeChain returning(Object result, Object thisObject, Object... args) {
        return new FakeChain(thisObject, ignored -> result, args);
    }

    private static FakeChain listReturning(Object thisObject, Object... args) {
        return new FakeChain(thisObject, nextArgs -> nextArgs[0], args);
    }

    private static final class RecordingDiagnostics
            implements AthenaTerminalGate.DiagnosticsRecorder {
        private final List<KillDecision> decisions = new ArrayList<>();
        private final List<HookEvent> candidates = new ArrayList<>();
        private final List<HookEvent> failures = new ArrayList<>();

        @Override
        public void recordDecision(HookEvent event, KillDecision decision) {
            decisions.add(decision);
        }

        @Override
        public void recordCandidateFiltered(HookEvent event) {
            candidates.add(event);
        }

        @Override
        public void recordFailOpen(HookEvent event) {
            failures.add(event);
        }
    }

    private interface ChainResult {
        Object run(Object[] args) throws Throwable;
    }

    private static final class FakeChain implements XposedInterface.Chain {
        private final Object thisObject;
        private final ChainResult result;
        private final List<Object> args;
        private final AtomicInteger proceedCalls = new AtomicInteger();

        private FakeChain(Object thisObject, ChainResult result, Object... args) {
            this.thisObject = thisObject;
            this.result = result;
            this.args = Arrays.asList(args);
        }

        private int proceedCalls() { return proceedCalls.get(); }

        @Override public Executable getExecutable() { return null; }
        @Override public Object getThisObject() { return thisObject; }
        @Override public List<Object> getArgs() { return args; }
        @Override public Object getArg(int index) { return args.get(index); }
        @Override public Object proceed() throws Throwable {
            proceedCalls.incrementAndGet();
            return result.run(args.toArray(new Object[0]));
        }
        @Override public Object proceed(Object[] nextArgs) throws Throwable {
            proceedCalls.incrementAndGet();
            return result.run(nextArgs);
        }
        @Override public Object proceedWith(Object nextThisObject) throws Throwable {
            proceedCalls.incrementAndGet();
            return result.run(args.toArray(new Object[0]));
        }
        @Override public Object proceedWith(
                Object nextThisObject, Object[] nextArgs) throws Throwable {
            proceedCalls.incrementAndGet();
            return result.run(nextArgs);
        }
    }
}
