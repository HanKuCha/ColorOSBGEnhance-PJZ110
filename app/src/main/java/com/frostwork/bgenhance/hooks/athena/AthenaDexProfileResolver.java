package com.frostwork.bgenhance.hooks.athena;

import com.frostwork.bgenhance.hooks.athena.AthenaDexReader.CodeSummary;
import com.frostwork.bgenhance.hooks.athena.AthenaDexReader.DexClass;
import com.frostwork.bgenhance.hooks.athena.AthenaDexReader.DexField;
import com.frostwork.bgenhance.hooks.athena.AthenaDexReader.DexFormatException;
import com.frostwork.bgenhance.hooks.athena.AthenaDexReader.DexImage;
import com.frostwork.bgenhance.hooks.athena.AthenaDexReader.DexMethod;
import com.frostwork.bgenhance.hooks.athena.AthenaDexReader.FieldRef;
import com.frostwork.bgenhance.hooks.athena.AthenaDexReader.MethodRef;
import com.frostwork.bgenhance.hooks.athena.AthenaProfileSpec.AccessorSpec;
import com.frostwork.bgenhance.hooks.athena.AthenaProfileSpec.CallerDescriptor;
import com.frostwork.bgenhance.hooks.athena.AthenaProfileSpec.MethodDescriptor;
import com.frostwork.bgenhance.hooks.athena.AthenaTerminalRuntime.Capability;
import com.frostwork.bgenhance.hooks.athena.AthenaTerminalRuntime.OptionalCapability;
import com.frostwork.bgenhance.hooks.athena.AthenaTerminalRuntime.SharedMemoryCapability;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * Dynamically derives an {@link AthenaProfileSpec} from Athena DEX bytecode using strict
 * structural and semantic anchors. Every anchor must match uniquely; any missing, ambiguous,
 * or malformed anchor fails open rather than guessing.
 */
final class AthenaDexProfileResolver {
    static final String DYNAMIC_PROFILE_ID = "dynamic_dex";

    private static final String OBJECT_DESC = "Ljava/lang/Object;";
    private static final String STRING_DESC = "Ljava/lang/String;";
    private static final String LIST_DESC = "Ljava/util/List;";
    private static final String ARRAY_LIST_DESC = "Ljava/util/ArrayList;";
    private static final String MAP_DESC = "Ljava/util/Map;";
    private static final String PROC_DETAIL_DESC = "Lcom/oplus/app/athena/ProcDetailInfo;";
    private static final String CLEAR_RECORD_DESC = "Lcom/oplus/app/athena/ClearRecord;";
    private static final String KEEP_RECORD_DESC = "Lcom/oplus/app/athena/KeepRecord;";
    private static final int PERIODIC_APP_CODE = 321;
    private static final int PERIODIC_SYSTEM_CODE = 322;
    private static final int OVERSPEED_CODE = 4013;
    private static final int MAX_SUPERCLASS_DEPTH = 16;
    private static final int MAX_DIRECT_CALLERS = 64;

    private AthenaDexProfileResolver() {}

    static Resolution resolve(List<DexImage> images) {
        if (images == null || images.isEmpty()) {
            return Resolution.failed(Failure.NO_DEX_IMAGES, "empty DEX image list");
        }
        try {
            return resolveChecked(images);
        } catch (DexFormatException error) {
            return Resolution.failed(
                    Failure.DEX_PARSE_ERROR,
                    error.reason().name() + ":" + error.getMessage());
        } catch (RuntimeException error) {
            return Resolution.failed(
                    Failure.INTERNAL_ERROR, error.getClass().getSimpleName());
        }
    }

    private static Resolution resolveChecked(List<DexImage> images) throws DexFormatException {
        Map<String, DexClass> classIndex = new HashMap<>();
        List<DexClass> allClasses = new ArrayList<>();
        for (DexImage image : images) {
            for (DexClass cls : image.classes()) {
                allClasses.add(cls);
                classIndex.putIfAbsent(cls.descriptor(), cls);
            }
        }

        // 1. PERIODIC_SINGLE
        UniqueMatch<DexMethod> periodicSingleMatch = findPeriodicSingle(allClasses);
        if (!periodicSingleMatch.isUnique()) {
            return Resolution.failed(
                    periodicSingleMatch.isMissing()
                            ? Failure.MISSING_PERIODIC_SINGLE
                            : Failure.AMBIGUOUS_PERIODIC_SINGLE,
                    "matches=" + periodicSingleMatch.count);
        }
        DexMethod periodicSingle = periodicSingleMatch.value;
        DexClass periodicOwner = classIndex.get(periodicSingle.ref().ownerDescriptor());
        if (periodicOwner == null) {
            return Resolution.failed(Failure.MISSING_PERIODIC_SINGLE, "owner missing");
        }

        // 2. PERIODIC_LIST (same owner as PERIODIC_SINGLE)
        UniqueMatch<DexMethod> periodicListMatch = findPeriodicList(periodicOwner);
        if (!periodicListMatch.isUnique()) {
            return Resolution.failed(
                    periodicListMatch.isMissing()
                            ? Failure.MISSING_PERIODIC_LIST
                            : Failure.AMBIGUOUS_PERIODIC_LIST,
                    "matches=" + periodicListMatch.count);
        }
        DexMethod periodicList = periodicListMatch.value;

        // 3. TOURNAMENT_SINGLE (also yields ClearAction base class)
        UniqueMatch<DexMethod> tournamentMatch = findTournamentSingle(allClasses, classIndex);
        if (!tournamentMatch.isUnique()) {
            return Resolution.failed(
                    tournamentMatch.isMissing()
                            ? Failure.MISSING_TOURNAMENT_SINGLE
                            : Failure.AMBIGUOUS_TOURNAMENT_SINGLE,
                    "matches=" + tournamentMatch.count);
        }
        DexMethod tournamentSingle = tournamentMatch.value;
        DexClass tournamentOwner = classIndex.get(tournamentSingle.ref().ownerDescriptor());
        DexClass clearBaseClass = tournamentOwner == null
                ? null : classIndex.get(tournamentOwner.superDescriptor());
        if (clearBaseClass == null) {
            return Resolution.failed(Failure.MISSING_CLEAR_BASE, "tournament superclass missing");
        }

        // 4. MEMORY_PRERELEASE (also yields MemoryReleaser owner and state type)
        UniqueMatch<DexMethod> prereleaseMatch = findMemoryPrerelease(allClasses);
        if (!prereleaseMatch.isUnique()) {
            return Resolution.failed(
                    prereleaseMatch.isMissing()
                            ? Failure.MISSING_MEMORY_PRERELEASE
                            : Failure.AMBIGUOUS_MEMORY_PRERELEASE,
                    "matches=" + prereleaseMatch.count);
        }
        DexMethod memoryPrerelease = prereleaseMatch.value;
        DexClass memoryOwner = classIndex.get(memoryPrerelease.ref().ownerDescriptor());
        String stateTypeDesc = memoryPrerelease.ref().parameterDescriptor(2);
        if (memoryOwner == null) {
            return Resolution.failed(Failure.MISSING_MEMORY_PRERELEASE, "memory owner missing");
        }

        // 5. MEMORY_SINGLE (yields Candidate type)
        UniqueMatch<DexMethod> memorySingleMatch =
                findMemorySingle(memoryOwner, stateTypeDesc, classIndex);
        if (!memorySingleMatch.isUnique()) {
            return Resolution.failed(
                    memorySingleMatch.isMissing()
                            ? Failure.MISSING_MEMORY_SINGLE
                            : Failure.AMBIGUOUS_MEMORY_SINGLE,
                    "matches=" + memorySingleMatch.count);
        }
        DexMethod memorySingle = memorySingleMatch.value;
        DexClass candidateClass = classIndex.get(memorySingle.ref().parameterDescriptor(0));
        if (candidateClass == null) {
            return Resolution.failed(Failure.MISSING_MEMORY_SINGLE, "candidate class missing");
        }

        // 6. MEMORY_GROUP (yields Group type)
        UniqueMatch<DexMethod> memoryGroupMatch = findMemoryGroup(
                memoryOwner, stateTypeDesc, candidateClass.descriptor(), classIndex);
        if (!memoryGroupMatch.isUnique()) {
            return Resolution.failed(
                    memoryGroupMatch.isMissing()
                            ? Failure.MISSING_MEMORY_GROUP
                            : Failure.AMBIGUOUS_MEMORY_GROUP,
                    "matches=" + memoryGroupMatch.count);
        }
        DexMethod memoryGroup = memoryGroupMatch.value;
        DexClass groupClass = classIndex.get(memoryGroup.ref().parameterDescriptor(0));
        if (groupClass == null) {
            return Resolution.failed(Failure.MISSING_MEMORY_GROUP, "group class missing");
        }

        // 7. Discover every direct caller across all DEX images
        EnumMap<Capability, DexMethod> terminalMethods = new EnumMap<>(Capability.class);
        terminalMethods.put(Capability.PERIODIC_SINGLE, periodicSingle);
        terminalMethods.put(Capability.PERIODIC_LIST, periodicList);
        terminalMethods.put(Capability.TOURNAMENT_SINGLE, tournamentSingle);
        terminalMethods.put(Capability.MEMORY_SINGLE, memorySingle);
        terminalMethods.put(Capability.MEMORY_GROUP, memoryGroup);
        terminalMethods.put(Capability.MEMORY_PRERELEASE, memoryPrerelease);

        CallerResolution callers = resolveDirectCallers(images, terminalMethods);
        if (callers.failure != null) {
            return Resolution.failed(callers.failure, callers.detail);
        }

        // 8. Resolve Candidate, Group, and Owner action accessors
        CandidateGetterNames candidateGetters = resolveCandidateGetters(candidateClass);
        if (candidateGetters == null) {
            return Resolution.failed(
                    Failure.INVALID_CANDIDATE_ACCESSORS,
                    "candidate=" + candidateClass.javaName());
        }

        GroupGetterNames groupGetters = resolveGroupGetters(groupClass);
        if (groupGetters == null) {
            return Resolution.failed(
                    Failure.INVALID_GROUP_ACCESSORS,
                    "group=" + groupClass.javaName());
        }

        UniqueMatch<DexField> actionFieldMatch =
                findActionField(memoryOwner, clearBaseClass.descriptor(), classIndex);
        if (!actionFieldMatch.isUnique()) {
            return Resolution.failed(
                    actionFieldMatch.isMissing()
                            ? Failure.MISSING_ACTION_FIELD
                            : Failure.AMBIGUOUS_ACTION_FIELD,
                    "matches=" + actionFieldMatch.count);
        }
        DexField actionField = actionFieldMatch.value;

        UniqueMatch<DexMethod> actionCodeMatch = findActionCodeMethod(clearBaseClass);
        if (!actionCodeMatch.isUnique()) {
            return Resolution.failed(
                    actionCodeMatch.isMissing()
                            ? Failure.MISSING_ACTION_CODE_METHOD
                            : Failure.AMBIGUOUS_ACTION_CODE_METHOD,
                    "matches=" + actionCodeMatch.count);
        }
        DexMethod actionCodeMethod = actionCodeMatch.value;

        // 9. Optional verified shared memory guard executors & clear/overspeed channels
        EnumMap<SharedMemoryCapability, MethodDescriptor> sharedCapabilities =
                resolveOptionalSharedMemory(clearBaseClass);
        EnumMap<OptionalCapability, MethodDescriptor> optionalCapabilities =
                new EnumMap<>(OptionalCapability.class);
        MethodDescriptor clearDispatch = resolveOptionalClearDispatch(
                clearBaseClass, actionCodeMethod);
        if (clearDispatch != null) {
            optionalCapabilities.put(OptionalCapability.CLEAR_ACTION_DISPATCH, clearDispatch);
        }
        MethodDescriptor clearFilter = resolveOptionalClearFilter(clearBaseClass);
        if (clearFilter != null) {
            optionalCapabilities.put(OptionalCapability.CLEAR_ACTION_FILTER, clearFilter);
        }
        OverspeedResolution overspeed = resolveOptionalMemoryOverspeed(
                memoryOwner, stateTypeDesc);
        String overspeedListField = "";
        if (overspeed != null) {
            optionalCapabilities.put(OptionalCapability.MEMORY_OVERSPEED, overspeed.method);
            overspeedListField = overspeed.listFieldName;
        }
        boolean aiBatteryClearPresent = hasAiBatteryClearSubclass(
                allClasses, clearBaseClass.descriptor(), classIndex);

        EnumMap<Capability, MethodDescriptor> capabilityDescriptors =
                new EnumMap<>(Capability.class);
        for (Map.Entry<Capability, DexMethod> entry : terminalMethods.entrySet()) {
            capabilityDescriptors.put(entry.getKey(), toMethodDescriptor(entry.getValue()));
        }

        AccessorSpec accessors = new AccessorSpec(
                memoryOwner.javaName(),
                actionField.ref().name(),
                actionField.ref().typeJavaName(),
                clearBaseClass.javaName(),
                actionCodeMethod.ref().name(),
                candidateGetters.packageName,
                candidateGetters.processName,
                candidateGetters.pid,
                candidateGetters.uid,
                candidateGetters.userId,
                candidateGetters.procDetail,
                groupGetters.packageName,
                groupGetters.userId,
                groupGetters.candidates);

        AthenaProfileSpec profile = new AthenaProfileSpec(
                DYNAMIC_PROFILE_ID,
                true,
                capabilityDescriptors,
                callers.callers,
                sharedCapabilities,
                optionalCapabilities,
                overspeedListField,
                aiBatteryClearPresent,
                accessors);
        return Resolution.resolved(profile);
    }

    private static UniqueMatch<DexMethod> findPeriodicSingle(List<DexClass> allClasses)
            throws DexFormatException {
        UniqueMatch<DexMethod> match = new UniqueMatch<>();
        for (DexClass cls : allClasses) {
            for (DexMethod method : cls.directMethods()) {
                MethodRef ref = method.ref();
                if (!hasInstanceVisibility(method, Modifier.PRIVATE)
                        || !"V".equals(ref.returnDescriptor())
                        || !ref.hasParameterDescriptors(
                                STRING_DESC, "I", PROC_DETAIL_DESC, CLEAR_RECORD_DESC)) {
                    continue;
                }
                CodeSummary code = method.scanCode();
                if ((code.containsString("PeriodicDeepClearAction")
                        || code.containsString("app_periodic_deep_clear"))
                        && code.containsIntConstant(PERIODIC_APP_CODE)) {
                    match.record(method);
                }
            }
        }
        return match;
    }

    private static UniqueMatch<DexMethod> findPeriodicList(DexClass periodicOwner)
            throws DexFormatException {
        UniqueMatch<DexMethod> match = new UniqueMatch<>();
        for (DexMethod method : periodicOwner.directMethods()) {
            MethodRef ref = method.ref();
            if (!hasInstanceVisibility(method, Modifier.PRIVATE)
                    || !"V".equals(ref.returnDescriptor())
                    || !ref.hasParameterDescriptors(
                            LIST_DESC, CLEAR_RECORD_DESC, KEEP_RECORD_DESC, "I")) {
                continue;
            }
            CodeSummary code = method.scanCode();
            if ((code.containsString("PeriodicDeepClearAction")
                    || code.containsString("sys_level_periodic_deep_clear"))
                    && code.containsIntConstant(PERIODIC_SYSTEM_CODE)) {
                match.record(method);
            }
        }
        return match;
    }

    private static UniqueMatch<DexMethod> findTournamentSingle(
            List<DexClass> allClasses, Map<String, DexClass> classIndex)
            throws DexFormatException {
        UniqueMatch<DexMethod> match = new UniqueMatch<>();
        for (DexClass cls : allClasses) {
            String superDesc = cls.superDescriptor();
            if (superDesc == null
                    || OBJECT_DESC.equals(superDesc)
                    || !classIndex.containsKey(superDesc)) {
                continue;
            }
            for (DexMethod method : cls.directMethods()) {
                MethodRef ref = method.ref();
                if (!hasInstanceVisibility(method, Modifier.PRIVATE)
                        || !"V".equals(ref.returnDescriptor())
                        || !ref.hasParameterDescriptors(
                                PROC_DETAIL_DESC,
                                CLEAR_RECORD_DESC,
                                KEEP_RECORD_DESC,
                                "I",
                                "I",
                                STRING_DESC)) {
                    continue;
                }
                CodeSummary code = method.scanCode();
                if (code.containsString("ClearSpecAppAction")) {
                    match.record(method);
                }
            }
        }
        return match;
    }

    private static UniqueMatch<DexMethod> findMemoryPrerelease(List<DexClass> allClasses)
            throws DexFormatException {
        UniqueMatch<DexMethod> match = new UniqueMatch<>();
        for (DexClass cls : allClasses) {
            for (DexMethod method : cls.directMethods()) {
                MethodRef ref = method.ref();
                if (!hasInstanceVisibility(method, Modifier.PRIVATE)
                        || !LIST_DESC.equals(ref.returnDescriptor())
                        || ref.parameterCount() != 4
                        || !LIST_DESC.equals(ref.parameterDescriptor(0))
                        || !MAP_DESC.equals(ref.parameterDescriptor(1))
                        || !MAP_DESC.equals(ref.parameterDescriptor(3))
                        || !isCustomObjectDescriptor(ref.parameterDescriptor(2))) {
                    continue;
                }
                CodeSummary code = method.scanCode();
                if (code.containsString("MemoryGuardAction")
                        && (code.containsString("memory_guard_proc_sort_rule")
                                || code.containsString("releaseMemory kill "))) {
                    match.record(method);
                }
            }
        }
        return match;
    }

    private static UniqueMatch<DexMethod> findMemorySingle(
            DexClass memoryOwner,
            String stateTypeDesc,
            Map<String, DexClass> classIndex) throws DexFormatException {
        UniqueMatch<DexMethod> match = new UniqueMatch<>();
        for (DexMethod method : memoryOwner.directMethods()) {
            MethodRef ref = method.ref();
            if (!hasInstanceVisibility(method, Modifier.PRIVATE)
                    || !"V".equals(ref.returnDescriptor())
                    || ref.parameterCount() != 2
                    || !stateTypeDesc.equals(ref.parameterDescriptor(1))) {
                continue;
            }
            DexClass candidateClass = classIndex.get(ref.parameterDescriptor(0));
            if (candidateClass == null || !hasProcDetailGetter(candidateClass)) continue;
            CodeSummary code = method.scanCode();
            if (code.containsString("MemoryGuardAction")
                    || code.containsString("releaseMemory kill ")) {
                match.record(method);
            }
        }
        return match;
    }

    private static UniqueMatch<DexMethod> findMemoryGroup(
            DexClass memoryOwner,
            String stateTypeDesc,
            String candidateTypeDesc,
            Map<String, DexClass> classIndex) throws DexFormatException {
        UniqueMatch<DexMethod> match = new UniqueMatch<>();
        for (DexMethod method : memoryOwner.directMethods()) {
            MethodRef ref = method.ref();
            if (!hasInstanceVisibility(method, Modifier.PRIVATE)
                    || !"V".equals(ref.returnDescriptor())
                    || ref.parameterCount() != 3
                    || !stateTypeDesc.equals(ref.parameterDescriptor(1))) {
                continue;
            }
            String groupDesc = ref.parameterDescriptor(0);
            if (candidateTypeDesc.equals(groupDesc)) continue;
            DexClass groupClass = classIndex.get(groupDesc);
            if (groupClass == null || !looksLikeGroupClass(groupClass)) continue;
            CodeSummary code = method.scanCode();
            if (code.containsString("MemoryGuardAction")
                    || code.containsString(", FastClear[")) {
                match.record(method);
            }
        }
        return match;
    }

    private static boolean hasProcDetailGetter(DexClass cls) {
        for (DexMethod method : cls.virtualMethods()) {
            MethodRef ref = method.ref();
            if (hasInstanceVisibility(method, Modifier.PUBLIC)
                    && ref.parameterCount() == 0
                    && PROC_DETAIL_DESC.equals(ref.returnDescriptor())) {
                return true;
            }
        }
        return false;
    }

    private static boolean looksLikeGroupClass(DexClass cls) throws DexFormatException {
        boolean hasMapGetter = false;
        boolean hasIdentityToString = false;
        for (DexMethod method : cls.virtualMethods()) {
            MethodRef ref = method.ref();
            if (!hasInstanceVisibility(method, Modifier.PUBLIC) || ref.parameterCount() != 0) {
                continue;
            }
            if (MAP_DESC.equals(ref.returnDescriptor())) {
                hasMapGetter = true;
            } else if ("toString".equals(ref.name()) && STRING_DESC.equals(ref.returnDescriptor())) {
                CodeSummary code = method.scanCode();
                if (code.containsString("packageName:") && code.containsString(", userId:")) {
                    hasIdentityToString = true;
                }
            }
        }
        return hasMapGetter && hasIdentityToString;
    }

    private static CallerResolution resolveDirectCallers(
            List<DexImage> images, EnumMap<Capability, DexMethod> terminals)
            throws DexFormatException {
        Map<MethodRef, Capability> refToCapability = new LinkedHashMap<>();
        for (Map.Entry<Capability, DexMethod> entry : terminals.entrySet()) {
            refToCapability.put(entry.getValue().ref(), entry.getKey());
        }

        EnumMap<Capability, Integer> callerCounts = new EnumMap<>(Capability.class);
        for (Capability cap : Capability.values()) callerCounts.put(cap, 0);

        Map<MethodDescriptor, MethodDescriptor> uniqueCallers = new LinkedHashMap<>();
        Set<MethodRef> syntheticBridges = new LinkedHashSet<>();
        for (DexImage image : images) {
            Map<MethodRef, List<DexMethod>> hits =
                    image.findDirectCallers(refToCapability.keySet());
            for (Map.Entry<MethodRef, List<DexMethod>> entry : hits.entrySet()) {
                Capability cap = refToCapability.get(entry.getKey());
                for (DexMethod caller : entry.getValue()) {
                    String name = caller.ref().name();
                    if ("<init>".equals(name) || "<clinit>".equals(name)) {
                        return CallerResolution.failed(
                                Failure.UNSUPPORTED_CONSTRUCTOR_CALLER,
                                caller.ref().toString());
                    }
                    callerCounts.put(cap, callerCounts.get(cap) + 1);
                    MethodDescriptor descriptor = toMethodDescriptor(caller);
                    uniqueCallers.putIfAbsent(descriptor, descriptor);
                    if (isSyntheticOrBridge(caller)) {
                        syntheticBridges.add(caller.ref());
                    }
                }
            }
        }

        // Also deoptimize direct callers of synthetic/bridge wrappers (up to 2 hops).
        Set<MethodRef> seenBridges = new LinkedHashSet<>(syntheticBridges);
        Set<MethodRef> frontier = syntheticBridges;
        for (int depth = 0; depth < 2 && !frontier.isEmpty(); depth++) {
            Set<MethodRef> nextFrontier = new LinkedHashSet<>();
            for (DexImage image : images) {
                Map<MethodRef, List<DexMethod>> hits = image.findDirectCallers(frontier);
                for (List<DexMethod> bridgeCallers : hits.values()) {
                    for (DexMethod caller : bridgeCallers) {
                        String name = caller.ref().name();
                        if ("<init>".equals(name) || "<clinit>".equals(name)) {
                            return CallerResolution.failed(
                                    Failure.UNSUPPORTED_CONSTRUCTOR_CALLER,
                                    caller.ref().toString());
                        }
                        MethodDescriptor descriptor = toMethodDescriptor(caller);
                        uniqueCallers.putIfAbsent(descriptor, descriptor);
                        if (isSyntheticOrBridge(caller) && seenBridges.add(caller.ref())) {
                            nextFrontier.add(caller.ref());
                        }
                    }
                }
            }
            frontier = nextFrontier;
        }

        for (Capability cap : Capability.values()) {
            if (callerCounts.get(cap) <= 0) {
                return CallerResolution.failed(
                        Failure.MISSING_DIRECT_CALLER, cap.name());
            }
        }
        if (uniqueCallers.size() > MAX_DIRECT_CALLERS) {
            return CallerResolution.failed(
                    Failure.EXCESSIVE_DIRECT_CALLERS,
                    "count=" + uniqueCallers.size());
        }

        List<MethodDescriptor> sorted = new ArrayList<>(uniqueCallers.keySet());
        sorted.sort(Comparator.comparing(MethodDescriptor::signatureKey));
        List<CallerDescriptor> callers = new ArrayList<>(sorted.size());
        for (int index = 0; index < sorted.size(); index++) {
            MethodDescriptor descriptor = sorted.get(index);
            callers.add(new CallerDescriptor("caller_" + index, descriptor));
        }
        return CallerResolution.resolved(callers);
    }

    private static CandidateGetterNames resolveCandidateGetters(DexClass candidateClass)
            throws DexFormatException {
        UniqueMatch<String> procDetail = new UniqueMatch<>();
        UniqueMatch<String> pkgName = new UniqueMatch<>();
        UniqueMatch<String> procName = new UniqueMatch<>();
        UniqueMatch<String> pid = new UniqueMatch<>();
        UniqueMatch<String> uid = new UniqueMatch<>();
        UniqueMatch<String> userId = new UniqueMatch<>();

        String ownerDesc = candidateClass.descriptor();
        for (DexMethod method : candidateClass.virtualMethods()) {
            MethodRef ref = method.ref();
            if (!hasInstanceVisibility(method, Modifier.PUBLIC) || ref.parameterCount() != 0) {
                continue;
            }
            CodeSummary code = method.scanCode();
            if (!code.instanceWrites().isEmpty()
                    || !code.staticReads().isEmpty()
                    || !code.staticWrites().isEmpty()
                    || !code.invokes().isEmpty()) {
                continue;
            }
            List<FieldRef> reads = code.instanceReads();
            if (reads.isEmpty()) continue;

            if (PROC_DETAIL_DESC.equals(ref.returnDescriptor())) {
                if (reads.size() == 1
                        && ownerDesc.equals(reads.get(0).ownerDescriptor())
                        && PROC_DETAIL_DESC.equals(reads.get(0).typeDescriptor())) {
                    procDetail.record(ref.name());
                }
                continue;
            }

            FieldRef procField = extractSingleProcDetailFieldRead(ownerDesc, reads);
            if (procField == null) continue;
            String fieldName = procField.name();
            String returnDesc = ref.returnDescriptor();
            if ("pkgName".equals(fieldName) && STRING_DESC.equals(returnDesc)) {
                pkgName.record(ref.name());
            } else if ("procName".equals(fieldName) && STRING_DESC.equals(returnDesc)) {
                procName.record(ref.name());
            } else if ("pid".equals(fieldName) && "I".equals(returnDesc)) {
                pid.record(ref.name());
            } else if ("uid".equals(fieldName) && "I".equals(returnDesc)) {
                uid.record(ref.name());
            } else if ("userId".equals(fieldName) && "I".equals(returnDesc)) {
                userId.record(ref.name());
            }
        }

        if (!procDetail.isUnique()
                || !pkgName.isUnique()
                || !procName.isUnique()
                || !pid.isUnique()
                || !uid.isUnique()
                || !userId.isUnique()) {
            return null;
        }
        return new CandidateGetterNames(
                pkgName.value,
                procName.value,
                pid.value,
                uid.value,
                userId.value,
                procDetail.value);
    }

    private static FieldRef extractSingleProcDetailFieldRead(
            String candidateOwnerDesc, List<FieldRef> reads) {
        FieldRef procField = null;
        boolean sawOwnerProcRef = false;
        for (FieldRef read : reads) {
            if (candidateOwnerDesc.equals(read.ownerDescriptor())
                    && PROC_DETAIL_DESC.equals(read.typeDescriptor())) {
                sawOwnerProcRef = true;
            } else if (PROC_DETAIL_DESC.equals(read.ownerDescriptor())) {
                if (procField != null && !procField.equals(read)) return null;
                procField = read;
            } else {
                return null;
            }
        }
        return sawOwnerProcRef ? procField : null;
    }

    private static GroupGetterNames resolveGroupGetters(DexClass groupClass)
            throws DexFormatException {
        String ownerDesc = groupClass.descriptor();
        DexMethod toStringMethod = null;
        DexMethod hashCodeMethod = null;
        for (DexMethod method : groupClass.virtualMethods()) {
            MethodRef ref = method.ref();
            if (!hasInstanceVisibility(method, Modifier.PUBLIC) || ref.parameterCount() != 0) {
                continue;
            }
            if ("toString".equals(ref.name()) && STRING_DESC.equals(ref.returnDescriptor())) {
                toStringMethod = method;
            } else if ("hashCode".equals(ref.name()) && "I".equals(ref.returnDescriptor())) {
                hashCodeMethod = method;
            }
        }
        if (toStringMethod == null) return null;

        CodeSummary toStringCode = toStringMethod.scanCode();
        if (!toStringCode.containsString("packageName:")
                || !toStringCode.containsString(", userId:")) {
            return null;
        }
        Set<FieldRef> toStringStringFields = ownerFieldsOfType(
                ownerDesc, toStringCode.instanceReads(), STRING_DESC);
        Set<FieldRef> toStringIntFields = ownerFieldsOfType(
                ownerDesc, toStringCode.instanceReads(), "I");

        if (hashCodeMethod != null) {
            CodeSummary hashCode = hashCodeMethod.scanCode();
            Set<FieldRef> hashStrings = ownerFieldsOfType(
                    ownerDesc, hashCode.instanceReads(), STRING_DESC);
            Set<FieldRef> hashInts = ownerFieldsOfType(
                    ownerDesc, hashCode.instanceReads(), "I");
            if (!hashStrings.isEmpty()) toStringStringFields.retainAll(hashStrings);
            if (!hashInts.isEmpty()) toStringIntFields.retainAll(hashInts);
        }

        if (toStringStringFields.size() != 1 || toStringIntFields.size() != 1) {
            return null;
        }
        FieldRef packageField = toStringStringFields.iterator().next();
        FieldRef userIdField = toStringIntFields.iterator().next();

        UniqueMatch<String> pkgGetter = new UniqueMatch<>();
        UniqueMatch<String> userIdGetter = new UniqueMatch<>();
        UniqueMatch<String> candidatesGetter = new UniqueMatch<>();
        for (DexMethod method : groupClass.virtualMethods()) {
            MethodRef ref = method.ref();
            if (!hasInstanceVisibility(method, Modifier.PUBLIC) || ref.parameterCount() != 0) {
                continue;
            }
            if ("toString".equals(ref.name()) || "hashCode".equals(ref.name())) continue;
            CodeSummary code = method.scanCode();
            if (!code.instanceWrites().isEmpty()
                    || !code.staticReads().isEmpty()
                    || !code.staticWrites().isEmpty()
                    || !code.invokes().isEmpty()) {
                continue;
            }
            List<FieldRef> reads = code.instanceReads();
            if (reads.size() != 1) continue;
            FieldRef read = reads.get(0);
            if (STRING_DESC.equals(ref.returnDescriptor()) && packageField.equals(read)) {
                pkgGetter.record(ref.name());
            } else if ("I".equals(ref.returnDescriptor()) && userIdField.equals(read)) {
                userIdGetter.record(ref.name());
            } else if (MAP_DESC.equals(ref.returnDescriptor())
                    && ownerDesc.equals(read.ownerDescriptor())
                    && MAP_DESC.equals(read.typeDescriptor())) {
                candidatesGetter.record(ref.name());
            }
        }

        if (!pkgGetter.isUnique() || !userIdGetter.isUnique() || !candidatesGetter.isUnique()) {
            return null;
        }
        return new GroupGetterNames(
                pkgGetter.value, userIdGetter.value, candidatesGetter.value);
    }

    private static Set<FieldRef> ownerFieldsOfType(
            String ownerDesc, List<FieldRef> reads, String typeDesc) {
        Set<FieldRef> matched = new LinkedHashSet<>();
        for (FieldRef read : reads) {
            if (ownerDesc.equals(read.ownerDescriptor())
                    && typeDesc.equals(read.typeDescriptor())) {
                matched.add(read);
            }
        }
        return matched;
    }

    private static UniqueMatch<DexField> findActionField(
            DexClass memoryOwner,
            String clearBaseDesc,
            Map<String, DexClass> classIndex) {
        UniqueMatch<DexField> match = new UniqueMatch<>();
        int expectedModifiers = Modifier.PRIVATE | Modifier.FINAL;
        for (DexField field : memoryOwner.instanceFields()) {
            if (field.javaModifiers() != expectedModifiers) continue;
            if (isStrictSubclassOf(field.ref().typeDescriptor(), clearBaseDesc, classIndex)) {
                match.record(field);
            }
        }
        return match;
    }

    private static boolean isStrictSubclassOf(
            String candidateDesc, String baseDesc, Map<String, DexClass> classIndex) {
        if (candidateDesc == null || candidateDesc.equals(baseDesc)) return false;
        String current = candidateDesc;
        Set<String> visited = new HashSet<>();
        for (int depth = 0; depth < MAX_SUPERCLASS_DEPTH && current != null; depth++) {
            if (!visited.add(current)) return false;
            DexClass cls = classIndex.get(current);
            if (cls == null) return false;
            String sup = cls.superDescriptor();
            if (baseDesc.equals(sup)) return true;
            current = sup;
        }
        return false;
    }

    private static UniqueMatch<DexMethod> findActionCodeMethod(DexClass clearBaseClass)
            throws DexFormatException {
        UniqueMatch<DexMethod> match = new UniqueMatch<>();
        String baseDesc = clearBaseClass.descriptor();
        for (DexMethod method : clearBaseClass.virtualMethods()) {
            MethodRef ref = method.ref();
            if (!hasInstanceVisibility(method, Modifier.PUBLIC)
                    || ref.parameterCount() != 0
                    || !"I".equals(ref.returnDescriptor())) {
                continue;
            }
            CodeSummary code = method.scanCode();
            if (!code.hasConditionalBranch()
                    || !code.instanceWrites().isEmpty()
                    || !code.staticReads().isEmpty()
                    || !code.staticWrites().isEmpty()
                    || !code.invokes().isEmpty()) {
                continue;
            }
            Set<FieldRef> distinctIntFields = new LinkedHashSet<>();
            boolean validFields = true;
            for (FieldRef read : code.instanceReads()) {
                if (baseDesc.equals(read.ownerDescriptor())
                        && "I".equals(read.typeDescriptor())) {
                    distinctIntFields.add(read);
                } else {
                    validFields = false;
                    break;
                }
            }
            if (validFields && distinctIntFields.size() == 2) {
                match.record(method);
            }
        }
        return match;
    }

    private static EnumMap<SharedMemoryCapability, MethodDescriptor> resolveOptionalSharedMemory(
            DexClass clearBaseClass) throws DexFormatException {
        UniqueMatch<DexMethod> executorMatch = new UniqueMatch<>();
        UniqueMatch<DexMethod> entryMatch = new UniqueMatch<>();
        for (DexMethod method : clearBaseClass.virtualMethods()) {
            MethodRef ref = method.ref();
            if (!hasInstanceVisibility(method, Modifier.PUBLIC)
                    || !"V".equals(ref.returnDescriptor())) {
                continue;
            }
            if (ref.hasParameterDescriptors(
                    "I", "I", STRING_DESC, "I", "I", "I", "I",
                    STRING_DESC, STRING_DESC, STRING_DESC)) {
                executorMatch.record(method);
            } else if (ref.hasParameterDescriptors(
                    "I", "I", STRING_DESC, "I", "I", "I",
                    STRING_DESC, STRING_DESC, STRING_DESC)) {
                entryMatch.record(method);
            }
        }
        EnumMap<SharedMemoryCapability, MethodDescriptor> out =
                new EnumMap<>(SharedMemoryCapability.class);
        if (!executorMatch.isUnique() || !entryMatch.isUnique()) {
            return out;
        }
        CodeSummary entryCode = entryMatch.value.scanCode();
        CodeSummary executorCode = executorMatch.value.scanCode();
        boolean linked = entryCode.invokes().contains(executorMatch.value.ref());
        boolean hasKillSemantics = executorCode.containsString("pid")
                && executorCode.containsString("uid")
                && executorCode.containsString("pkg")
                && executorCode.containsString("proc");
        if (!linked || !hasKillSemantics) {
            return out;
        }
        out.put(SharedMemoryCapability.MEMORY_SHARED_EXECUTOR,
                toMethodDescriptor(executorMatch.value));
        out.put(SharedMemoryCapability.MEMORY_SHARED_ENTRY,
                toMethodDescriptor(entryMatch.value));
        return out;
    }

    private static MethodDescriptor resolveOptionalClearDispatch(
            DexClass clearBaseClass, DexMethod actionCodeMethod) throws DexFormatException {
        UniqueMatch<DexMethod> match = new UniqueMatch<>();
        for (DexMethod method : clearBaseClass.virtualMethods()) {
            MethodRef ref = method.ref();
            if (!hasInstanceVisibility(method, 0)
                    || !"I".equals(ref.returnDescriptor())
                    || ref.parameterCount() != 8
                    || !PROC_DETAIL_DESC.equals(ref.parameterDescriptor(0))
                    || !CLEAR_RECORD_DESC.equals(ref.parameterDescriptor(1))
                    || !KEEP_RECORD_DESC.equals(ref.parameterDescriptor(2))
                    || !isCustomObjectDescriptor(ref.parameterDescriptor(3))
                    || !LIST_DESC.equals(ref.parameterDescriptor(4))
                    || !"Z".equals(ref.parameterDescriptor(5))
                    || !STRING_DESC.equals(ref.parameterDescriptor(6))
                    || !"Z".equals(ref.parameterDescriptor(7))) {
                continue;
            }
            CodeSummary code = method.scanCode();
            boolean callsActionCode = code.invokes().contains(actionCodeMethod.ref());
            boolean callsGetStopType = false;
            for (MethodRef invoke : code.invokes()) {
                if ("getStopType".equals(invoke.name())) {
                    callsGetStopType = true;
                    break;
                }
            }
            if (callsActionCode || callsGetStopType) {
                match.record(method);
            }
        }
        return match.isUnique() ? toMethodDescriptor(match.value) : null;
    }

    private static MethodDescriptor resolveOptionalClearFilter(DexClass clearBaseClass)
            throws DexFormatException {
        UniqueMatch<DexMethod> match = new UniqueMatch<>();
        for (DexMethod method : clearBaseClass.virtualMethods()) {
            MethodRef ref = method.ref();
            if (!hasInstanceVisibility(method, Modifier.PUBLIC)
                    || !"I".equals(ref.returnDescriptor())
                    || ref.parameterCount() != 5
                    || !isCustomObjectDescriptor(ref.parameterDescriptor(0))
                    || !isCustomObjectDescriptor(ref.parameterDescriptor(1))
                    || !KEEP_RECORD_DESC.equals(ref.parameterDescriptor(2))
                    || !PROC_DETAIL_DESC.equals(ref.parameterDescriptor(3))
                    || !"Z".equals(ref.parameterDescriptor(4))) {
                continue;
            }
            CodeSummary code = method.scanCode();
            if (code.containsString("filter or process info is null, skip")) {
                match.record(method);
            }
        }
        return match.isUnique() ? toMethodDescriptor(match.value) : null;
    }

    private static OverspeedResolution resolveOptionalMemoryOverspeed(
            DexClass memoryOwner, String stateTypeDesc) throws DexFormatException {
        UniqueMatch<OverspeedResolution> match = new UniqueMatch<>();
        String ownerDesc = memoryOwner.descriptor();
        for (DexMethod method : memoryOwner.directMethods()) {
            MethodRef ref = method.ref();
            if (!hasInstanceVisibility(method, Modifier.PRIVATE)
                    || !"V".equals(ref.returnDescriptor())
                    || !ref.hasParameterDescriptors("Z", MAP_DESC, stateTypeDesc)) {
                continue;
            }
            CodeSummary code = method.scanCode();
            if (!code.containsIntConstant(OVERSPEED_CODE)) continue;
            boolean hasAnchor = code.containsString(
                    "updateForbidRestartAppList: killForbidRestartAppList %s");
            if (!hasAnchor) {
                for (String literal : code.strings()) {
                    if (literal.contains("mCanReleasedRestartAppList")
                            || literal.contains("updateForbidRestartAppList")) {
                        hasAnchor = true;
                        break;
                    }
                }
            }
            if (!hasAnchor) continue;
            Set<FieldRef> arrayListFields = ownerFieldsOfType(
                    ownerDesc, code.instanceReads(), ARRAY_LIST_DESC);
            if (arrayListFields.size() != 1) continue;
            match.record(new OverspeedResolution(
                    toMethodDescriptor(method),
                    arrayListFields.iterator().next().name()));
        }
        return match.isUnique() ? match.value : null;
    }

    private static boolean hasAiBatteryClearSubclass(
            List<DexClass> allClasses,
            String clearBaseDesc,
            Map<String, DexClass> classIndex) throws DexFormatException {
        for (DexClass cls : allClasses) {
            if (!isStrictSubclassOf(cls.descriptor(), clearBaseDesc, classIndex)) continue;
            for (DexMethod method : cls.allMethods()) {
                CodeSummary code = method.scanCode();
                if (code.containsString("AiBatteryAdaptiveScroffClear")
                        || code.containsString("ai_battery_adaptive_clear")) {
                    return true;
                }
            }
        }
        return false;
    }

    private static final class OverspeedResolution {
        final MethodDescriptor method;
        final String listFieldName;

        OverspeedResolution(MethodDescriptor method, String listFieldName) {
            this.method = method;
            this.listFieldName = listFieldName;
        }
    }

    private static boolean hasInstanceVisibility(DexMethod method, int requiredVisibility) {
        if (isSyntheticOrBridge(method)) return false;
        int mods = method.javaModifiers() & ~(Modifier.FINAL | Modifier.SYNCHRONIZED);
        return mods == requiredVisibility;
    }

    private static boolean isSyntheticOrBridge(DexMethod method) {
        return (method.accessFlags() & (0x1000 | 0x0040)) != 0;
    }

    private static boolean isCustomObjectDescriptor(String descriptor) {
        return descriptor != null
                && descriptor.startsWith("L")
                && descriptor.endsWith(";")
                && !descriptor.startsWith("Ljava/lang/")
                && !descriptor.startsWith("Ljava/util/");
    }

    private static MethodDescriptor toMethodDescriptor(DexMethod method) {
        MethodRef ref = method.ref();
        return new MethodDescriptor(
                ref.ownerJavaName(),
                ref.name(),
                method.javaModifiers(),
                ref.returnJavaName(),
                ref.parameterJavaNames());
    }

    enum Failure {
        NO_DEX_IMAGES,
        DEX_PARSE_ERROR,
        MISSING_PERIODIC_SINGLE,
        AMBIGUOUS_PERIODIC_SINGLE,
        MISSING_PERIODIC_LIST,
        AMBIGUOUS_PERIODIC_LIST,
        MISSING_TOURNAMENT_SINGLE,
        AMBIGUOUS_TOURNAMENT_SINGLE,
        MISSING_CLEAR_BASE,
        MISSING_MEMORY_PRERELEASE,
        AMBIGUOUS_MEMORY_PRERELEASE,
        MISSING_MEMORY_SINGLE,
        AMBIGUOUS_MEMORY_SINGLE,
        MISSING_MEMORY_GROUP,
        AMBIGUOUS_MEMORY_GROUP,
        MISSING_DIRECT_CALLER,
        UNSUPPORTED_CONSTRUCTOR_CALLER,
        EXCESSIVE_DIRECT_CALLERS,
        INVALID_CANDIDATE_ACCESSORS,
        INVALID_GROUP_ACCESSORS,
        MISSING_ACTION_FIELD,
        AMBIGUOUS_ACTION_FIELD,
        MISSING_ACTION_CODE_METHOD,
        AMBIGUOUS_ACTION_CODE_METHOD,
        INTERNAL_ERROR
    }

    static final class Resolution {
        private final AthenaProfileSpec profile;
        private final Failure failure;
        private final String detail;

        private Resolution(AthenaProfileSpec profile, Failure failure, String detail) {
            this.profile = profile;
            this.failure = failure;
            this.detail = detail == null ? "" : detail;
        }

        static Resolution resolved(AthenaProfileSpec profile) {
            return new Resolution(Objects.requireNonNull(profile, "profile"), null, "");
        }

        static Resolution failed(Failure failure, String detail) {
            return new Resolution(null, Objects.requireNonNull(failure, "failure"), detail);
        }

        boolean isResolved() { return profile != null; }
        AthenaProfileSpec profileOrNull() { return profile; }
        Failure failureOrNull() { return failure; }
        String detail() { return detail; }
    }

    private static final class UniqueMatch<T> {
        T value;
        int count;

        void record(T candidate) {
            count++;
            if (count == 1) value = candidate;
            else value = null;
        }

        boolean isUnique() { return count == 1 && value != null; }
        boolean isMissing() { return count == 0; }
    }

    private static final class CallerResolution {
        final List<CallerDescriptor> callers;
        final Failure failure;
        final String detail;

        private CallerResolution(
                List<CallerDescriptor> callers, Failure failure, String detail) {
            this.callers = callers;
            this.failure = failure;
            this.detail = detail;
        }

        static CallerResolution resolved(List<CallerDescriptor> callers) {
            return new CallerResolution(callers, null, "");
        }

        static CallerResolution failed(Failure failure, String detail) {
            return new CallerResolution(null, failure, detail);
        }
    }

    private static final class CandidateGetterNames {
        final String packageName;
        final String processName;
        final String pid;
        final String uid;
        final String userId;
        final String procDetail;

        CandidateGetterNames(
                String packageName,
                String processName,
                String pid,
                String uid,
                String userId,
                String procDetail) {
            this.packageName = packageName;
            this.processName = processName;
            this.pid = pid;
            this.uid = uid;
            this.userId = userId;
            this.procDetail = procDetail;
        }
    }

    private static final class GroupGetterNames {
        final String packageName;
        final String userId;
        final String candidates;

        GroupGetterNames(String packageName, String userId, String candidates) {
            this.packageName = packageName;
            this.userId = userId;
            this.candidates = candidates;
        }
    }
}
