package com.frostwork.bgenhance.hooks.athena;

import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.Collections;
import java.util.EnumMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;

/** Resolves Athena's six terminal methods and every verified direct caller. */
public final class AthenaTerminalRuntime {
    private AthenaTerminalRuntime() {}

    public static CapabilityMatrix inspect(ClassLoader loader) {
        CapabilityMatrix best = null;
        for (AbiProfile profile : AbiProfile.values()) {
            CapabilityMatrix candidate = inspectProfile(profile, loader);
            if (candidate.allAvailable()) return candidate;
            if (best == null || isBetterDiagnostic(candidate, best)) {
                best = candidate;
            }
        }
        return best;
    }

    private static CapabilityMatrix inspectProfile(AbiProfile profile, ClassLoader loader) {
        EnumMap<Capability, Entry> capabilities = new EnumMap<>(Capability.class);
        for (Capability capability : Capability.values()) {
            capabilities.put(capability, resolve(profile.spec(capability), loader));
        }
        EnumMap<DirectCaller, Entry> callers = new EnumMap<>(DirectCaller.class);
        for (DirectCaller caller : DirectCaller.values()) {
            callers.put(caller, resolve(profile.spec(caller), loader));
        }
        EnumMap<SharedMemoryCapability, Entry> shared =
                new EnumMap<>(SharedMemoryCapability.class);
        for (SharedMemoryCapability sharedCapability : profile.sharedMemoryCapabilities()) {
            shared.put(sharedCapability, resolve(profile.spec(sharedCapability), loader));
        }
        return new CapabilityMatrix(profile, capabilities, callers, shared);
    }

    private static boolean isBetterDiagnostic(
            CapabilityMatrix candidate, CapabilityMatrix current) {
        if (candidate.availableCount() != current.availableCount()) {
            return candidate.availableCount() > current.availableCount();
        }
        if (candidate.foundClassCount() != current.foundClassCount()) {
            return candidate.foundClassCount() > current.foundClassCount();
        }
        if (candidate.lookupFailedCount() != current.lookupFailedCount()) {
            return candidate.lookupFailedCount() > current.lookupFailedCount();
        }
        return false;
    }

    public static boolean matches(AbiProfile profile, Capability capability, Method method) {
        return profile != null
                && capability != null
                && matchesExact(profile.spec(capability), method);
    }

    public static boolean matches(AbiProfile profile, DirectCaller caller, Method method) {
        return profile != null
                && caller != null
                && matchesExact(profile.spec(caller), method);
    }

    public static boolean matches(
            AbiProfile profile, SharedMemoryCapability capability, Method method) {
        return profile != null
                && capability != null
                && matchesExact(profile.spec(capability), method);
    }

    public static boolean matches(Capability capability, Method method) {
        if (capability == null || method == null) return false;
        for (AbiProfile profile : AbiProfile.values()) {
            if (matches(profile, capability, method)) return true;
        }
        return false;
    }

    public static boolean matches(DirectCaller caller, Method method) {
        if (caller == null || method == null) return false;
        for (AbiProfile profile : AbiProfile.values()) {
            if (matches(profile, caller, method)) return true;
        }
        return false;
    }

    public static boolean matches(SharedMemoryCapability capability, Method method) {
        if (capability == null || method == null) return false;
        for (AbiProfile profile : AbiProfile.values()) {
            if (matches(profile, capability, method)) return true;
        }
        return false;
    }

    private static boolean matchesExact(MethodSpec spec, Method method) {
        if (spec == null
                || method == null
                || method.getModifiers() != spec.modifiers()
                || !spec.owner().equals(method.getDeclaringClass().getName())
                || !spec.methodName().equals(method.getName())
                || !spec.returnType().equals(method.getReturnType().getName())) {
            return false;
        }
        Class<?>[] actual = method.getParameterTypes();
        String[] expected = spec.parameterTypes();
        if (actual.length != expected.length) return false;
        for (int index = 0; index < actual.length; index++) {
            if (!expected[index].equals(actual[index].getName())) return false;
        }
        return true;
    }

    private static Entry resolve(MethodSpec spec, ClassLoader loader) {
        Class<?> owner;
        try {
            owner = Class.forName(spec.owner(), false, loader);
        } catch (ClassNotFoundException error) {
            return new Entry(Status.MISSING_CLASS, null);
        } catch (LinkageError | RuntimeException error) {
            return new Entry(Status.LOOKUP_FAILED, null);
        }

        Method found = null;
        try {
            for (Method candidate : owner.getDeclaredMethods()) {
                if (!matchesExact(spec, candidate)) continue;
                if (found != null) return new Entry(Status.AMBIGUOUS_METHOD, null);
                found = candidate;
            }
            if (found == null) return new Entry(Status.MISSING_METHOD, null);
            found.setAccessible(true);
            return new Entry(Status.AVAILABLE, found);
        } catch (LinkageError | RuntimeException error) {
            return new Entry(Status.LOOKUP_FAILED, null);
        }
    }

    public enum Capability implements MethodSpec {
        PERIODIC_SINGLE(
                "b4.e1",
                "h",
                "void",
                "java.lang.String",
                "int",
                "com.oplus.app.athena.ProcDetailInfo",
                "com.oplus.app.athena.ClearRecord"),
        PERIODIC_LIST(
                "b4.e1",
                "l",
                "void",
                "java.util.List",
                "com.oplus.app.athena.ClearRecord",
                "com.oplus.app.athena.KeepRecord",
                "int"),
        TOURNAMENT_SINGLE(
                "b4.x",
                "C0",
                "void",
                "com.oplus.app.athena.ProcDetailInfo",
                "com.oplus.app.athena.ClearRecord",
                "com.oplus.app.athena.KeepRecord",
                "int",
                "int",
                "java.lang.String"),
        MEMORY_SINGLE(
                "e4.t",
                "T0",
                "void",
                "e4.a0",
                "e4.y"),
        MEMORY_GROUP(
                "e4.t",
                "S0",
                "void",
                "e4.z",
                "e4.y",
                "d3.a"),
        MEMORY_PRERELEASE(
                "e4.t",
                "m1",
                "java.util.List",
                "java.util.List",
                "java.util.Map",
                "e4.y",
                "java.util.Map");

        private final String owner;
        private final String methodName;
        private final String returnType;
        private final String[] parameterTypes;

        Capability(
                String owner,
                String methodName,
                String returnType,
                String... parameterTypes) {
            this.owner = owner;
            this.methodName = methodName;
            this.returnType = returnType;
            this.parameterTypes = parameterTypes.clone();
        }

        @Override public String owner() { return owner; }
        @Override public String methodName() { return methodName; }
        @Override public String returnType() { return returnType; }
        @Override public String[] parameterTypes() { return parameterTypes.clone(); }
        @Override public int modifiers() { return Modifier.PRIVATE; }
    }

    public enum DirectCaller implements MethodSpec {
        PERIODIC_SINGLE_CALLER(
                "b4.e1",
                "j",
                Modifier.PRIVATE,
                "void",
                "java.util.List",
                "java.util.Map",
                "com.oplus.app.athena.ClearRecord",
                "com.oplus.app.athena.KeepRecord",
                "int"),
        PERIODIC_LIST_CALLER(
                "b4.e1",
                "k",
                Modifier.PUBLIC,
                "void"),
        TOURNAMENT_D0_CALLER(
                "b4.x",
                "D0",
                Modifier.PRIVATE,
                "void",
                "com.oplus.app.athena.ClearRecord",
                "int",
                "int",
                "java.lang.String",
                "int",
                "java.lang.String"),
        TOURNAMENT_E0_CALLER(
                "b4.x",
                "E0",
                Modifier.PRIVATE,
                "void",
                "com.oplus.app.athena.ClearRecord",
                "int",
                "int",
                "java.lang.String",
                "int",
                "java.lang.String"),
        TOURNAMENT_F0_CALLER(
                "b4.x",
                "F0",
                Modifier.PRIVATE,
                "void",
                "com.oplus.app.athena.ClearRecord",
                "java.util.ArrayList",
                "java.lang.String",
                "int",
                "java.lang.String",
                "int"),
        TOURNAMENT_P0_CALLER(
                "b4.x",
                "P0",
                Modifier.PRIVATE,
                "void",
                "java.util.ArrayList",
                "int",
                "java.lang.String"),
        TOURNAMENT_R0_CALLER(
                "b4.x",
                "R0",
                Modifier.PRIVATE,
                "void",
                "com.oplus.app.athena.ClearRecord",
                "com.oplus.app.athena.KeepRecord",
                "int",
                "int",
                "java.lang.String",
                "boolean",
                "int",
                "java.lang.String"),
        TOURNAMENT_S0_CALLER(
                "b4.x",
                "S0",
                Modifier.PRIVATE,
                "void",
                "com.oplus.app.athena.ClearRecord",
                "com.oplus.app.athena.KeepRecord",
                "java.util.ArrayList",
                "boolean",
                "int",
                "java.lang.String"),
        TOURNAMENT_Z0_CALLER(
                "b4.x",
                "z0",
                Modifier.PRIVATE,
                "void",
                "com.oplus.app.athena.ClearRecord",
                "com.oplus.app.athena.KeepRecord",
                "int",
                "int",
                "java.lang.String",
                "int",
                "java.lang.String"),
        MEMORY_PRERELEASE_CALLER(
                "e4.t",
                "I",
                Modifier.PRIVATE,
                "java.util.List",
                "java.util.List",
                "java.util.Map",
                "java.util.Map",
                "e4.y",
                "boolean",
                "boolean"),
        MEMORY_TERMINAL_CALLER(
                "e4.t",
                "U0",
                Modifier.PRIVATE,
                "void",
                "java.util.List",
                "e4.y",
                "java.util.Map");

        private final String owner;
        private final String methodName;
        private final int modifiers;
        private final String returnType;
        private final String[] parameterTypes;

        DirectCaller(
                String owner,
                String methodName,
                int modifiers,
                String returnType,
                String... parameterTypes) {
            this.owner = owner;
            this.methodName = methodName;
            this.modifiers = modifiers;
            this.returnType = returnType;
            this.parameterTypes = parameterTypes.clone();
        }

        @Override public String owner() { return owner; }
        @Override public String methodName() { return methodName; }
        @Override public String returnType() { return returnType; }
        @Override public String[] parameterTypes() { return parameterTypes.clone(); }
        @Override public int modifiers() { return modifiers; }
    }

    public enum SharedMemoryCapability {
        MEMORY_SHARED_EXECUTOR,
        MEMORY_SHARED_ENTRY
    }

    public enum Status {
        AVAILABLE,
        MISSING_CLASS,
        MISSING_METHOD,
        AMBIGUOUS_METHOD,
        LOOKUP_FAILED
    }

    public enum AbiProfile {
        LEGACY_B4_E4(
                "legacy_b4_e4",
                "e4.t",
                "d",
                "b4.v0",
                "b4.l",
                "D",
                legacyCapabilities(),
                legacyCallers(),
                new EnumMap<>(SharedMemoryCapability.class)),
        LEGACY_X3_A4(
                "legacy_x3_a4",
                "a4.t",
                "d",
                "x3.w0",
                "x3.m",
                "D",
                legacyX3A4Capabilities(),
                legacyX3A4Callers(),
                new EnumMap<>(SharedMemoryCapability.class)),
        COLOROS17_CLEAR(
                "coloros17_clear",
                COLOROS17_MEMORY_OWNER,
                "d",
                COLOROS17_CLEAR_PACKAGE + "k",
                COLOROS17_CLEAR_PACKAGE + "c",
                "E",
                colorOs17Capabilities(),
                colorOs17Callers(),
                colorOs17SharedMemoryCapabilities());

        private final String id;
        private final String memoryOwner;
        private final String actionFieldName;
        private final String actionFieldType;
        private final String actionCodeDeclaringClass;
        private final String actionCodeMethodName;
        private final Map<Capability, MethodSpec> capabilities;
        private final Map<DirectCaller, MethodSpec> callers;
        private final Map<SharedMemoryCapability, MethodSpec> sharedMemoryCapabilities;
        private final List<SharedMemoryCapability> sharedMemoryCapabilityOrder;

        AbiProfile(
                String id,
                String memoryOwner,
                String actionFieldName,
                String actionFieldType,
                String actionCodeDeclaringClass,
                String actionCodeMethodName,
                EnumMap<Capability, MethodSpec> capabilities,
                EnumMap<DirectCaller, MethodSpec> callers,
                EnumMap<SharedMemoryCapability, MethodSpec> sharedMemoryCapabilities) {
            this.id = Objects.requireNonNull(id, "id");
            this.memoryOwner = Objects.requireNonNull(memoryOwner, "memoryOwner");
            this.actionFieldName = Objects.requireNonNull(actionFieldName, "actionFieldName");
            this.actionFieldType = Objects.requireNonNull(actionFieldType, "actionFieldType");
            this.actionCodeDeclaringClass = Objects.requireNonNull(
                    actionCodeDeclaringClass, "actionCodeDeclaringClass");
            this.actionCodeMethodName = Objects.requireNonNull(
                    actionCodeMethodName, "actionCodeMethodName");
            if (capabilities.size() != Capability.values().length
                    || callers.size() != DirectCaller.values().length) {
                throw new IllegalArgumentException("incomplete ABI profile " + id);
            }
            this.capabilities = Collections.unmodifiableMap(new EnumMap<>(capabilities));
            this.callers = Collections.unmodifiableMap(new EnumMap<>(callers));
            this.sharedMemoryCapabilities = Collections.unmodifiableMap(
                    new EnumMap<>(Objects.requireNonNull(
                            sharedMemoryCapabilities, "sharedMemoryCapabilities")));
            this.sharedMemoryCapabilityOrder = Collections.unmodifiableList(
                    new ArrayList<>(this.sharedMemoryCapabilities.keySet()));
        }

        public String id() { return id; }
        public String memoryOwnerClass() { return memoryOwner; }
        public String actionFieldName() { return actionFieldName; }
        public String actionFieldType() { return actionFieldType; }
        public String actionCodeDeclaringClass() { return actionCodeDeclaringClass; }
        public String actionCodeMethodName() { return actionCodeMethodName; }
        public List<SharedMemoryCapability> sharedMemoryCapabilities() {
            return sharedMemoryCapabilityOrder;
        }

        MethodSpec spec(Capability capability) {
            return capabilities.get(Objects.requireNonNull(capability, "capability"));
        }

        MethodSpec spec(DirectCaller caller) {
            return callers.get(Objects.requireNonNull(caller, "caller"));
        }

        MethodSpec spec(SharedMemoryCapability capability) {
            return sharedMemoryCapabilities.get(
                    Objects.requireNonNull(capability, "capability"));
        }
    }

    private static final String COLOROS17_CLEAR_PACKAGE =
            "com.oplus.athena.systemservice.action.prockill.clear.";
    private static final String COLOROS17_MEMORY_OWNER =
            COLOROS17_CLEAR_PACKAGE + "releasememory.MemoryReleaser";

    private static EnumMap<Capability, MethodSpec> legacyCapabilities() {
        EnumMap<Capability, MethodSpec> specs = new EnumMap<>(Capability.class);
        for (Capability capability : Capability.values()) {
            specs.put(capability, new ResolvedSpec(
                    capability.owner(),
                    capability.methodName(),
                    capability.modifiers(),
                    capability.returnType(),
                    capability.parameterTypes()));
        }
        return specs;
    }

    private static EnumMap<DirectCaller, MethodSpec> legacyCallers() {
        EnumMap<DirectCaller, MethodSpec> specs = new EnumMap<>(DirectCaller.class);
        for (DirectCaller caller : DirectCaller.values()) {
            specs.put(caller, new ResolvedSpec(
                    caller.owner(),
                    caller.methodName(),
                    caller.modifiers(),
                    caller.returnType(),
                    caller.parameterTypes()));
        }
        return specs;
    }

    private static EnumMap<Capability, MethodSpec> legacyX3A4Capabilities() {
        EnumMap<Capability, MethodSpec> specs = new EnumMap<>(Capability.class);
        specs.put(Capability.PERIODIC_SINGLE, new ResolvedSpec(
                "x3.f1",
                "h",
                Modifier.PRIVATE,
                "void",
                "java.lang.String",
                "int",
                "com.oplus.app.athena.ProcDetailInfo",
                "com.oplus.app.athena.ClearRecord"));
        specs.put(Capability.PERIODIC_LIST, new ResolvedSpec(
                "x3.f1",
                "l",
                Modifier.PRIVATE,
                "void",
                "java.util.List",
                "com.oplus.app.athena.ClearRecord",
                "com.oplus.app.athena.KeepRecord",
                "int"));
        specs.put(Capability.TOURNAMENT_SINGLE, new ResolvedSpec(
                "x3.y",
                "C0",
                Modifier.PRIVATE,
                "void",
                "com.oplus.app.athena.ProcDetailInfo",
                "com.oplus.app.athena.ClearRecord",
                "com.oplus.app.athena.KeepRecord",
                "int",
                "int",
                "java.lang.String"));
        specs.put(Capability.MEMORY_SINGLE, new ResolvedSpec(
                "a4.t",
                "T0",
                Modifier.PRIVATE,
                "void",
                "a4.a0",
                "a4.y"));
        specs.put(Capability.MEMORY_GROUP, new ResolvedSpec(
                "a4.t",
                "S0",
                Modifier.PRIVATE,
                "void",
                "a4.z",
                "a4.y",
                "a3.a"));
        specs.put(Capability.MEMORY_PRERELEASE, new ResolvedSpec(
                "a4.t",
                "m1",
                Modifier.PRIVATE,
                "java.util.List",
                "java.util.List",
                "java.util.Map",
                "a4.y",
                "java.util.Map"));
        return specs;
    }

    private static EnumMap<DirectCaller, MethodSpec> legacyX3A4Callers() {
        EnumMap<DirectCaller, MethodSpec> specs = new EnumMap<>(DirectCaller.class);
        specs.put(DirectCaller.PERIODIC_SINGLE_CALLER, new ResolvedSpec(
                "x3.f1",
                "j",
                Modifier.PRIVATE,
                "void",
                "java.util.List",
                "java.util.Map",
                "com.oplus.app.athena.ClearRecord",
                "com.oplus.app.athena.KeepRecord",
                "int"));
        specs.put(DirectCaller.PERIODIC_LIST_CALLER, new ResolvedSpec(
                "x3.f1",
                "k",
                Modifier.PUBLIC,
                "void"));
        specs.put(DirectCaller.TOURNAMENT_D0_CALLER, new ResolvedSpec(
                "x3.y",
                "D0",
                Modifier.PRIVATE,
                "void",
                "com.oplus.app.athena.ClearRecord",
                "int",
                "int",
                "java.lang.String",
                "int",
                "java.lang.String"));
        specs.put(DirectCaller.TOURNAMENT_E0_CALLER, new ResolvedSpec(
                "x3.y",
                "E0",
                Modifier.PRIVATE,
                "void",
                "com.oplus.app.athena.ClearRecord",
                "int",
                "int",
                "java.lang.String",
                "int",
                "java.lang.String"));
        specs.put(DirectCaller.TOURNAMENT_F0_CALLER, new ResolvedSpec(
                "x3.y",
                "F0",
                Modifier.PRIVATE,
                "void",
                "com.oplus.app.athena.ClearRecord",
                "java.util.ArrayList",
                "java.lang.String",
                "int",
                "java.lang.String",
                "int"));
        specs.put(DirectCaller.TOURNAMENT_P0_CALLER, new ResolvedSpec(
                "x3.y",
                "P0",
                Modifier.PRIVATE,
                "void",
                "java.util.ArrayList",
                "int",
                "java.lang.String"));
        specs.put(DirectCaller.TOURNAMENT_R0_CALLER, new ResolvedSpec(
                "x3.y",
                "R0",
                Modifier.PRIVATE,
                "void",
                "com.oplus.app.athena.ClearRecord",
                "com.oplus.app.athena.KeepRecord",
                "int",
                "int",
                "java.lang.String",
                "boolean",
                "int",
                "java.lang.String"));
        specs.put(DirectCaller.TOURNAMENT_S0_CALLER, new ResolvedSpec(
                "x3.y",
                "S0",
                Modifier.PRIVATE,
                "void",
                "com.oplus.app.athena.ClearRecord",
                "com.oplus.app.athena.KeepRecord",
                "java.util.ArrayList",
                "boolean",
                "int",
                "java.lang.String"));
        specs.put(DirectCaller.TOURNAMENT_Z0_CALLER, new ResolvedSpec(
                "x3.y",
                "z0",
                Modifier.PRIVATE,
                "void",
                "com.oplus.app.athena.ClearRecord",
                "com.oplus.app.athena.KeepRecord",
                "int",
                "int",
                "java.lang.String",
                "int",
                "java.lang.String"));
        specs.put(DirectCaller.MEMORY_PRERELEASE_CALLER, new ResolvedSpec(
                "a4.t",
                "I",
                Modifier.PRIVATE,
                "java.util.List",
                "java.util.List",
                "java.util.Map",
                "java.util.Map",
                "a4.y",
                "boolean",
                "boolean"));
        specs.put(DirectCaller.MEMORY_TERMINAL_CALLER, new ResolvedSpec(
                "a4.t",
                "U0",
                Modifier.PRIVATE,
                "void",
                "java.util.List",
                "a4.y",
                "java.util.Map"));
        return specs;
    }

    private static EnumMap<Capability, MethodSpec> colorOs17Capabilities() {
        String periodicOwner = COLOROS17_CLEAR_PACKAGE + "m";
        String tournamentOwner = COLOROS17_CLEAR_PACKAGE + "e";
        String groupType = COLOROS17_CLEAR_PACKAGE + "releasememory.c";
        EnumMap<Capability, MethodSpec> specs = new EnumMap<>(Capability.class);
        specs.put(Capability.PERIODIC_SINGLE, new ResolvedSpec(
                periodicOwner,
                "h",
                Modifier.PRIVATE,
                "void",
                "java.lang.String",
                "int",
                "com.oplus.app.athena.ProcDetailInfo",
                "com.oplus.app.athena.ClearRecord"));
        specs.put(Capability.PERIODIC_LIST, new ResolvedSpec(
                periodicOwner,
                "l",
                Modifier.PRIVATE,
                "void",
                "java.util.List",
                "com.oplus.app.athena.ClearRecord",
                "com.oplus.app.athena.KeepRecord",
                "int"));
        specs.put(Capability.TOURNAMENT_SINGLE, new ResolvedSpec(
                tournamentOwner,
                "I0",
                Modifier.PRIVATE,
                "void",
                "com.oplus.app.athena.ProcDetailInfo",
                "com.oplus.app.athena.ClearRecord",
                "com.oplus.app.athena.KeepRecord",
                "int",
                "int",
                "java.lang.String"));
        specs.put(Capability.MEMORY_SINGLE, new ResolvedSpec(
                COLOROS17_MEMORY_OWNER,
                "S0",
                Modifier.PRIVATE,
                "void",
                "s1.z",
                "s1.y"));
        specs.put(Capability.MEMORY_GROUP, new ResolvedSpec(
                COLOROS17_MEMORY_OWNER,
                "R0",
                Modifier.PRIVATE,
                "void",
                groupType,
                "s1.y",
                "r0.a"));
        specs.put(Capability.MEMORY_PRERELEASE, new ResolvedSpec(
                COLOROS17_MEMORY_OWNER,
                "h1",
                Modifier.PRIVATE,
                "java.util.List",
                "java.util.List",
                "java.util.Map",
                "s1.y",
                "java.util.Map"));
        return specs;
    }

    private static EnumMap<DirectCaller, MethodSpec> colorOs17Callers() {
        String periodicOwner = COLOROS17_CLEAR_PACKAGE + "m";
        String tournamentOwner = COLOROS17_CLEAR_PACKAGE + "e";
        EnumMap<DirectCaller, MethodSpec> specs = new EnumMap<>(DirectCaller.class);
        specs.put(DirectCaller.PERIODIC_SINGLE_CALLER, new ResolvedSpec(
                periodicOwner,
                "j",
                Modifier.PRIVATE,
                "void",
                "java.util.List",
                "java.util.Map",
                "com.oplus.app.athena.ClearRecord",
                "com.oplus.app.athena.KeepRecord",
                "int"));
        specs.put(DirectCaller.PERIODIC_LIST_CALLER, new ResolvedSpec(
                periodicOwner,
                "k",
                Modifier.PUBLIC,
                "void"));
        specs.put(DirectCaller.TOURNAMENT_D0_CALLER, new ResolvedSpec(
                tournamentOwner,
                "J0",
                Modifier.PRIVATE,
                "void",
                "android.os.Bundle",
                "int",
                "int",
                "java.lang.String",
                "int",
                "java.lang.String"));
        specs.put(DirectCaller.TOURNAMENT_E0_CALLER, new ResolvedSpec(
                tournamentOwner,
                "K0",
                Modifier.PRIVATE,
                "void",
                "android.os.Bundle",
                "int",
                "int",
                "java.lang.String",
                "int",
                "java.lang.String"));
        specs.put(DirectCaller.TOURNAMENT_F0_CALLER, new ResolvedSpec(
                tournamentOwner,
                "M0",
                Modifier.PRIVATE,
                "void",
                "android.os.Bundle",
                "java.util.ArrayList",
                "java.lang.String",
                "int",
                "java.lang.String",
                "int"));
        specs.put(DirectCaller.TOURNAMENT_P0_CALLER, new ResolvedSpec(
                tournamentOwner,
                "W0",
                Modifier.PRIVATE,
                "void",
                "java.util.ArrayList",
                "int",
                "java.lang.String"));
        specs.put(DirectCaller.TOURNAMENT_R0_CALLER, new ResolvedSpec(
                tournamentOwner,
                "Y0",
                Modifier.PRIVATE,
                "void",
                "com.oplus.app.athena.ClearRecord",
                "com.oplus.app.athena.KeepRecord",
                "int",
                "int",
                "java.lang.String",
                "boolean",
                "int",
                "java.lang.String"));
        specs.put(DirectCaller.TOURNAMENT_S0_CALLER, new ResolvedSpec(
                tournamentOwner,
                "Z0",
                Modifier.PRIVATE,
                "void",
                "com.oplus.app.athena.ClearRecord",
                "com.oplus.app.athena.KeepRecord",
                "java.util.ArrayList",
                "boolean",
                "int",
                "java.lang.String"));
        specs.put(DirectCaller.TOURNAMENT_Z0_CALLER, new ResolvedSpec(
                tournamentOwner,
                "E0",
                Modifier.PRIVATE,
                "void",
                "com.oplus.app.athena.ClearRecord",
                "com.oplus.app.athena.KeepRecord",
                "int",
                "int",
                "java.lang.String",
                "int",
                "java.lang.String"));
        specs.put(DirectCaller.MEMORY_PRERELEASE_CALLER, new ResolvedSpec(
                COLOROS17_MEMORY_OWNER,
                "J",
                Modifier.PRIVATE,
                "java.util.List",
                "java.util.List",
                "java.util.Map",
                "java.util.Map",
                "s1.y",
                "boolean",
                "boolean"));
        specs.put(DirectCaller.MEMORY_TERMINAL_CALLER, new ResolvedSpec(
                COLOROS17_MEMORY_OWNER,
                "T0",
                Modifier.PRIVATE,
                "void",
                "java.util.List",
                "s1.y",
                "java.util.Map"));
        return specs;
    }

    private static EnumMap<SharedMemoryCapability, MethodSpec>
            colorOs17SharedMemoryCapabilities() {
        String sharedOwner = COLOROS17_CLEAR_PACKAGE + "c";
        EnumMap<SharedMemoryCapability, MethodSpec> specs =
                new EnumMap<>(SharedMemoryCapability.class);
        specs.put(SharedMemoryCapability.MEMORY_SHARED_EXECUTOR, new ResolvedSpec(
                sharedOwner,
                "h",
                Modifier.PUBLIC,
                "void",
                "int",
                "int",
                "java.lang.String",
                "int",
                "int",
                "int",
                "int",
                "java.lang.String",
                "java.lang.String",
                "java.lang.String"));
        specs.put(SharedMemoryCapability.MEMORY_SHARED_ENTRY, new ResolvedSpec(
                sharedOwner,
                "i",
                Modifier.PUBLIC,
                "void",
                "int",
                "int",
                "java.lang.String",
                "int",
                "int",
                "int",
                "java.lang.String",
                "java.lang.String",
                "java.lang.String"));
        return specs;
    }

    public static final class CapabilityMatrix {
        private final AbiProfile profile;
        private final Map<Capability, Entry> capabilities;
        private final Map<DirectCaller, Entry> callers;
        private final Map<SharedMemoryCapability, Entry> sharedMemoryCapabilities;

        private CapabilityMatrix(
                AbiProfile profile,
                EnumMap<Capability, Entry> capabilities,
                EnumMap<DirectCaller, Entry> callers,
                EnumMap<SharedMemoryCapability, Entry> sharedMemoryCapabilities) {
            this.profile = Objects.requireNonNull(profile, "profile");
            this.capabilities = Collections.unmodifiableMap(new EnumMap<>(capabilities));
            this.callers = Collections.unmodifiableMap(new EnumMap<>(callers));
            this.sharedMemoryCapabilities = Collections.unmodifiableMap(
                    new EnumMap<>(Objects.requireNonNull(
                            sharedMemoryCapabilities, "sharedMemoryCapabilities")));
        }

        public AbiProfile profile() { return profile; }

        public List<SharedMemoryCapability> sharedMemoryCapabilities() {
            return profile.sharedMemoryCapabilities();
        }

        public boolean matches(Capability capability, Method method) {
            return AthenaTerminalRuntime.matches(profile, capability, method);
        }

        public boolean matches(DirectCaller caller, Method method) {
            return AthenaTerminalRuntime.matches(profile, caller, method);
        }

        public boolean matches(SharedMemoryCapability capability, Method method) {
            return AthenaTerminalRuntime.matches(profile, capability, method);
        }

        public Status status(Capability capability) {
            Entry entry = capabilities.get(Objects.requireNonNull(capability, "capability"));
            return entry == null ? Status.LOOKUP_FAILED : entry.status;
        }

        public Method methodOrNull(Capability capability) {
            Entry entry = capabilities.get(Objects.requireNonNull(capability, "capability"));
            return entry == null ? null : entry.method;
        }

        public Status callerStatus(DirectCaller caller) {
            Entry entry = callers.get(Objects.requireNonNull(caller, "caller"));
            return entry == null ? Status.LOOKUP_FAILED : entry.status;
        }

        public Method callerMethodOrNull(DirectCaller caller) {
            Entry entry = callers.get(Objects.requireNonNull(caller, "caller"));
            return entry == null ? null : entry.method;
        }

        public Status sharedMemoryStatus(SharedMemoryCapability capability) {
            Objects.requireNonNull(capability, "capability");
            if (!profile.sharedMemoryCapabilities.containsKey(capability)) {
                return Status.MISSING_METHOD;
            }
            Entry entry = sharedMemoryCapabilities.get(capability);
            return entry == null ? Status.LOOKUP_FAILED : entry.status;
        }

        public Method sharedMemoryMethodOrNull(SharedMemoryCapability capability) {
            Entry entry = sharedMemoryCapabilities.get(
                    Objects.requireNonNull(capability, "capability"));
            return entry == null ? null : entry.method;
        }

        public boolean allAvailable() {
            for (Capability capability : Capability.values()) {
                if (status(capability) != Status.AVAILABLE) return false;
            }
            for (DirectCaller caller : DirectCaller.values()) {
                if (callerStatus(caller) != Status.AVAILABLE) return false;
            }
            for (SharedMemoryCapability shared : profile.sharedMemoryCapabilities()) {
                if (sharedMemoryStatus(shared) != Status.AVAILABLE) return false;
            }
            return true;
        }

        private int availableCount() {
            int count = 0;
            for (Capability capability : Capability.values()) {
                if (status(capability) == Status.AVAILABLE) count++;
            }
            for (DirectCaller caller : DirectCaller.values()) {
                if (callerStatus(caller) == Status.AVAILABLE) count++;
            }
            for (SharedMemoryCapability shared : profile.sharedMemoryCapabilities()) {
                if (sharedMemoryStatus(shared) == Status.AVAILABLE) count++;
            }
            return count;
        }

        private int foundClassCount() {
            int count = 0;
            for (Capability capability : Capability.values()) {
                if (status(capability) != Status.MISSING_CLASS) count++;
            }
            for (DirectCaller caller : DirectCaller.values()) {
                if (callerStatus(caller) != Status.MISSING_CLASS) count++;
            }
            for (SharedMemoryCapability shared : profile.sharedMemoryCapabilities()) {
                if (sharedMemoryStatus(shared) != Status.MISSING_CLASS) count++;
            }
            return count;
        }

        private int lookupFailedCount() {
            int count = 0;
            for (Capability capability : Capability.values()) {
                if (status(capability) == Status.LOOKUP_FAILED) count++;
            }
            for (DirectCaller caller : DirectCaller.values()) {
                if (callerStatus(caller) == Status.LOOKUP_FAILED) count++;
            }
            for (SharedMemoryCapability shared : profile.sharedMemoryCapabilities()) {
                if (sharedMemoryStatus(shared) == Status.LOOKUP_FAILED) count++;
            }
            return count;
        }

        public String summary() {
            StringBuilder out = new StringBuilder();
            out.append("profile=").append(profile.id());
            for (Capability capability : Capability.values()) {
                appendSummary(out, "terminal_" + capability.name(), status(capability));
            }
            for (DirectCaller caller : DirectCaller.values()) {
                appendSummary(out, "caller_" + caller.name(), callerStatus(caller));
            }
            for (SharedMemoryCapability shared : profile.sharedMemoryCapabilities()) {
                appendSummary(out, "shared_" + shared.name(), sharedMemoryStatus(shared));
            }
            return out.toString();
        }

        private static void appendSummary(StringBuilder out, String name, Status status) {
            if (out.length() > 0) out.append(',');
            out.append(name.toLowerCase(Locale.ROOT))
                    .append('=')
                    .append(status.name());
        }
    }

    private interface MethodSpec {
        String owner();
        String methodName();
        String returnType();
        String[] parameterTypes();
        int modifiers();
    }

    private static final class ResolvedSpec implements MethodSpec {
        private final String owner;
        private final String methodName;
        private final int modifiers;
        private final String returnType;
        private final String[] parameterTypes;

        private ResolvedSpec(
                String owner,
                String methodName,
                int modifiers,
                String returnType,
                String... parameterTypes) {
            this.owner = Objects.requireNonNull(owner, "owner");
            this.methodName = Objects.requireNonNull(methodName, "methodName");
            this.modifiers = modifiers;
            this.returnType = Objects.requireNonNull(returnType, "returnType");
            this.parameterTypes = parameterTypes.clone();
        }

        @Override public String owner() { return owner; }
        @Override public String methodName() { return methodName; }
        @Override public String returnType() { return returnType; }
        @Override public String[] parameterTypes() { return parameterTypes.clone(); }
        @Override public int modifiers() { return modifiers; }
    }

    private static final class Entry {
        private final Status status;
        private final Method method;

        private Entry(Status status, Method method) {
            this.status = Objects.requireNonNull(status, "status");
            this.method = method;
        }
    }
}
