package com.frostwork.bgenhance.hooks.athena;

import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Immutable descriptor of a complete Athena ABI layout (six terminals, direct callers to
 * deoptimize, optional shared memory guard executors, and identity/action accessors). Shared
 * uniformly across built-in static profiles, cached profiles, and dynamically resolved profiles.
 */
final class AthenaProfileSpec {
    private final String id;
    private final boolean dynamic;
    private final Map<AthenaTerminalRuntime.Capability, MethodDescriptor> capabilities;
    private final List<CallerDescriptor> callers;
    private final Map<AthenaTerminalRuntime.SharedMemoryCapability, MethodDescriptor>
            sharedMemoryCapabilities;
    private final List<AthenaTerminalRuntime.SharedMemoryCapability> sharedMemoryOrder;
    private final Map<AthenaTerminalRuntime.OptionalCapability, MethodDescriptor>
            optionalCapabilities;
    private final List<AthenaTerminalRuntime.OptionalCapability> optionalCapabilityOrder;
    private final String overspeedListFieldName;
    private final boolean aiBatteryClearPresent;
    private final AccessorSpec accessors;

    AthenaProfileSpec(
            String id,
            boolean dynamic,
            Map<AthenaTerminalRuntime.Capability, MethodDescriptor> capabilities,
            List<CallerDescriptor> callers,
            Map<AthenaTerminalRuntime.SharedMemoryCapability, MethodDescriptor>
                    sharedMemoryCapabilities,
            AccessorSpec accessors) {
        this(
                id,
                dynamic,
                capabilities,
                callers,
                sharedMemoryCapabilities,
                Collections.emptyMap(),
                "",
                false,
                accessors);
    }

    AthenaProfileSpec(
            String id,
            boolean dynamic,
            Map<AthenaTerminalRuntime.Capability, MethodDescriptor> capabilities,
            List<CallerDescriptor> callers,
            Map<AthenaTerminalRuntime.SharedMemoryCapability, MethodDescriptor>
                    sharedMemoryCapabilities,
            Map<AthenaTerminalRuntime.OptionalCapability, MethodDescriptor>
                    optionalCapabilities,
            String overspeedListFieldName,
            boolean aiBatteryClearPresent,
            AccessorSpec accessors) {
        this.id = requireNonEmpty(id, "id");
        this.dynamic = dynamic;
        Objects.requireNonNull(capabilities, "capabilities");
        if (capabilities.size() != AthenaTerminalRuntime.Capability.values().length) {
            throw new IllegalArgumentException("incomplete capability map for profile " + id);
        }
        EnumMap<AthenaTerminalRuntime.Capability, MethodDescriptor> capCopy =
                new EnumMap<>(AthenaTerminalRuntime.Capability.class);
        for (AthenaTerminalRuntime.Capability cap : AthenaTerminalRuntime.Capability.values()) {
            capCopy.put(cap, Objects.requireNonNull(capabilities.get(cap), cap.name()));
        }
        this.capabilities = Collections.unmodifiableMap(capCopy);

        Objects.requireNonNull(callers, "callers");
        if (callers.isEmpty()) {
            throw new IllegalArgumentException("callers must not be empty for profile " + id);
        }
        List<CallerDescriptor> callerCopy = new ArrayList<>(callers.size());
        for (CallerDescriptor caller : callers) {
            callerCopy.add(Objects.requireNonNull(caller, "caller"));
        }
        this.callers = Collections.unmodifiableList(callerCopy);

        EnumMap<AthenaTerminalRuntime.SharedMemoryCapability, MethodDescriptor> sharedCopy =
                new EnumMap<>(AthenaTerminalRuntime.SharedMemoryCapability.class);
        if (sharedMemoryCapabilities != null) {
            for (Map.Entry<AthenaTerminalRuntime.SharedMemoryCapability, MethodDescriptor> entry
                    : sharedMemoryCapabilities.entrySet()) {
                sharedCopy.put(
                        Objects.requireNonNull(entry.getKey(), "sharedKey"),
                        Objects.requireNonNull(entry.getValue(), "sharedValue"));
            }
        }
        this.sharedMemoryCapabilities = Collections.unmodifiableMap(sharedCopy);
        this.sharedMemoryOrder = Collections.unmodifiableList(
                new ArrayList<>(this.sharedMemoryCapabilities.keySet()));

        EnumMap<AthenaTerminalRuntime.OptionalCapability, MethodDescriptor> optionalCopy =
                new EnumMap<>(AthenaTerminalRuntime.OptionalCapability.class);
        if (optionalCapabilities != null) {
            for (Map.Entry<AthenaTerminalRuntime.OptionalCapability, MethodDescriptor> entry
                    : optionalCapabilities.entrySet()) {
                optionalCopy.put(
                        Objects.requireNonNull(entry.getKey(), "optionalKey"),
                        Objects.requireNonNull(entry.getValue(), "optionalValue"));
            }
        }
        this.optionalCapabilities = Collections.unmodifiableMap(optionalCopy);
        this.optionalCapabilityOrder = Collections.unmodifiableList(
                new ArrayList<>(this.optionalCapabilities.keySet()));
        this.overspeedListFieldName =
                overspeedListFieldName == null ? "" : overspeedListFieldName;
        this.aiBatteryClearPresent = aiBatteryClearPresent;
        this.accessors = Objects.requireNonNull(accessors, "accessors");
    }

    String id() { return id; }
    boolean isDynamic() { return dynamic; }

    AthenaProfileSpec withId(String nextId, boolean nextDynamic) {
        return new AthenaProfileSpec(
                nextId,
                nextDynamic,
                capabilities,
                callers,
                sharedMemoryCapabilities,
                optionalCapabilities,
                overspeedListFieldName,
                aiBatteryClearPresent,
                accessors);
    }

    MethodDescriptor capability(AthenaTerminalRuntime.Capability capability) {
        return capabilities.get(Objects.requireNonNull(capability, "capability"));
    }

    List<CallerDescriptor> callers() { return callers; }

    List<AthenaTerminalRuntime.SharedMemoryCapability> sharedMemoryCapabilities() {
        return sharedMemoryOrder;
    }

    MethodDescriptor sharedMemoryCapability(
            AthenaTerminalRuntime.SharedMemoryCapability capability) {
        return sharedMemoryCapabilities.get(Objects.requireNonNull(capability, "capability"));
    }

    List<AthenaTerminalRuntime.OptionalCapability> optionalCapabilities() {
        return optionalCapabilityOrder;
    }

    MethodDescriptor optionalCapability(
            AthenaTerminalRuntime.OptionalCapability capability) {
        return optionalCapabilities.get(Objects.requireNonNull(capability, "capability"));
    }

    String overspeedListFieldName() { return overspeedListFieldName; }
    boolean aiBatteryClearPresent() { return aiBatteryClearPresent; }

    AccessorSpec accessors() { return accessors; }

    @Override
    public boolean equals(Object other) {
        if (this == other) return true;
        if (!(other instanceof AthenaProfileSpec)) return false;
        AthenaProfileSpec that = (AthenaProfileSpec) other;
        return dynamic == that.dynamic
                && aiBatteryClearPresent == that.aiBatteryClearPresent
                && id.equals(that.id)
                && capabilities.equals(that.capabilities)
                && callers.equals(that.callers)
                && sharedMemoryCapabilities.equals(that.sharedMemoryCapabilities)
                && optionalCapabilities.equals(that.optionalCapabilities)
                && overspeedListFieldName.equals(that.overspeedListFieldName)
                && accessors.equals(that.accessors);
    }

    @Override
    public int hashCode() {
        return Objects.hash(
                id,
                dynamic,
                capabilities,
                callers,
                sharedMemoryCapabilities,
                optionalCapabilities,
                overspeedListFieldName,
                aiBatteryClearPresent,
                accessors);
    }

    static final class MethodDescriptor {
        private final String owner;
        private final String methodName;
        private final int modifiers;
        private final String returnType;
        private final String[] parameterTypes;
        private final int hashCode;

        MethodDescriptor(
                String owner,
                String methodName,
                int modifiers,
                String returnType,
                String... parameterTypes) {
            this.owner = requireNonEmpty(owner, "owner");
            this.methodName = requireNonEmpty(methodName, "methodName");
            this.modifiers = modifiers;
            this.returnType = requireNonEmpty(returnType, "returnType");
            Objects.requireNonNull(parameterTypes, "parameterTypes");
            this.parameterTypes = parameterTypes.clone();
            for (String param : this.parameterTypes) {
                requireNonEmpty(param, "parameterType");
            }
            this.hashCode = 31 * Objects.hash(owner, methodName, modifiers, returnType)
                    + Arrays.hashCode(this.parameterTypes);
        }

        String owner() { return owner; }
        String methodName() { return methodName; }
        int modifiers() { return modifiers; }
        String returnType() { return returnType; }
        String[] parameterTypes() { return parameterTypes.clone(); }

        boolean matches(Method method) {
            if (method == null
                    || method.getModifiers() != modifiers
                    || !owner.equals(method.getDeclaringClass().getName())
                    || !methodName.equals(method.getName())
                    || !returnType.equals(method.getReturnType().getName())) {
                return false;
            }
            Class<?>[] actual = method.getParameterTypes();
            if (actual.length != parameterTypes.length) return false;
            for (int index = 0; index < actual.length; index++) {
                if (!parameterTypes[index].equals(actual[index].getName())) return false;
            }
            return true;
        }

        String signatureKey() {
            StringBuilder out = new StringBuilder(owner)
                    .append('#')
                    .append(methodName)
                    .append('(');
            for (int i = 0; i < parameterTypes.length; i++) {
                if (i > 0) out.append(',');
                out.append(parameterTypes[i]);
            }
            return out.append(")->").append(returnType).toString();
        }

        @Override
        public boolean equals(Object other) {
            if (this == other) return true;
            if (!(other instanceof MethodDescriptor)) return false;
            MethodDescriptor that = (MethodDescriptor) other;
            return modifiers == that.modifiers
                    && owner.equals(that.owner)
                    && methodName.equals(that.methodName)
                    && returnType.equals(that.returnType)
                    && Arrays.equals(parameterTypes, that.parameterTypes);
        }

        @Override
        public int hashCode() {
            return hashCode;
        }

        @Override
        public String toString() {
            return signatureKey();
        }
    }

    static final class CallerDescriptor {
        private final String label;
        private final MethodDescriptor method;

        CallerDescriptor(String label, MethodDescriptor method) {
            this.label = requireNonEmpty(label, "label");
            this.method = Objects.requireNonNull(method, "method");
        }

        String label() { return label; }
        MethodDescriptor method() { return method; }

        @Override
        public boolean equals(Object other) {
            if (this == other) return true;
            if (!(other instanceof CallerDescriptor)) return false;
            CallerDescriptor that = (CallerDescriptor) other;
            return label.equals(that.label) && method.equals(that.method);
        }

        @Override
        public int hashCode() {
            return Objects.hash(label, method);
        }
    }

    static final class AccessorSpec {
        static final String DEFAULT_CANDIDATE_PACKAGE = "h";
        static final String DEFAULT_CANDIDATE_PROCESS = "k";
        static final String DEFAULT_CANDIDATE_PID = "i";
        static final String DEFAULT_CANDIDATE_UID = "p";
        static final String DEFAULT_CANDIDATE_USER_ID = "q";
        static final String DEFAULT_CANDIDATE_PROC_DETAIL = "j";
        static final String DEFAULT_GROUP_PACKAGE = "n";
        static final String DEFAULT_GROUP_USER_ID = "y";
        static final String DEFAULT_GROUP_CANDIDATES = "q";

        private final String memoryOwnerClass;
        private final String actionFieldName;
        private final String actionFieldType;
        private final String actionCodeDeclaringClass;
        private final String actionCodeMethodName;
        private final String candidatePackageMethod;
        private final String candidateProcessMethod;
        private final String candidatePidMethod;
        private final String candidateUidMethod;
        private final String candidateUserIdMethod;
        private final String candidateProcDetailMethod;
        private final String groupPackageMethod;
        private final String groupUserIdMethod;
        private final String groupCandidatesMethod;

        AccessorSpec(
                String memoryOwnerClass,
                String actionFieldName,
                String actionFieldType,
                String actionCodeDeclaringClass,
                String actionCodeMethodName,
                String candidatePackageMethod,
                String candidateProcessMethod,
                String candidatePidMethod,
                String candidateUidMethod,
                String candidateUserIdMethod,
                String candidateProcDetailMethod,
                String groupPackageMethod,
                String groupUserIdMethod,
                String groupCandidatesMethod) {
            this.memoryOwnerClass = requireNonEmpty(memoryOwnerClass, "memoryOwnerClass");
            this.actionFieldName = requireNonEmpty(actionFieldName, "actionFieldName");
            this.actionFieldType = requireNonEmpty(actionFieldType, "actionFieldType");
            this.actionCodeDeclaringClass = requireNonEmpty(
                    actionCodeDeclaringClass, "actionCodeDeclaringClass");
            this.actionCodeMethodName = requireNonEmpty(
                    actionCodeMethodName, "actionCodeMethodName");
            this.candidatePackageMethod = requireNonEmpty(
                    candidatePackageMethod, "candidatePackageMethod");
            this.candidateProcessMethod = requireNonEmpty(
                    candidateProcessMethod, "candidateProcessMethod");
            this.candidatePidMethod = requireNonEmpty(
                    candidatePidMethod, "candidatePidMethod");
            this.candidateUidMethod = requireNonEmpty(
                    candidateUidMethod, "candidateUidMethod");
            this.candidateUserIdMethod = requireNonEmpty(
                    candidateUserIdMethod, "candidateUserIdMethod");
            this.candidateProcDetailMethod = requireNonEmpty(
                    candidateProcDetailMethod, "candidateProcDetailMethod");
            this.groupPackageMethod = requireNonEmpty(
                    groupPackageMethod, "groupPackageMethod");
            this.groupUserIdMethod = requireNonEmpty(
                    groupUserIdMethod, "groupUserIdMethod");
            this.groupCandidatesMethod = requireNonEmpty(
                    groupCandidatesMethod, "groupCandidatesMethod");
        }

        static AccessorSpec withDefaultModelGetters(
                String memoryOwnerClass,
                String actionFieldName,
                String actionFieldType,
                String actionCodeDeclaringClass,
                String actionCodeMethodName) {
            return new AccessorSpec(
                    memoryOwnerClass,
                    actionFieldName,
                    actionFieldType,
                    actionCodeDeclaringClass,
                    actionCodeMethodName,
                    DEFAULT_CANDIDATE_PACKAGE,
                    DEFAULT_CANDIDATE_PROCESS,
                    DEFAULT_CANDIDATE_PID,
                    DEFAULT_CANDIDATE_UID,
                    DEFAULT_CANDIDATE_USER_ID,
                    DEFAULT_CANDIDATE_PROC_DETAIL,
                    DEFAULT_GROUP_PACKAGE,
                    DEFAULT_GROUP_USER_ID,
                    DEFAULT_GROUP_CANDIDATES);
        }

        String memoryOwnerClass() { return memoryOwnerClass; }
        String actionFieldName() { return actionFieldName; }
        String actionFieldType() { return actionFieldType; }
        String actionCodeDeclaringClass() { return actionCodeDeclaringClass; }
        String actionCodeMethodName() { return actionCodeMethodName; }
        String candidatePackageMethod() { return candidatePackageMethod; }
        String candidateProcessMethod() { return candidateProcessMethod; }
        String candidatePidMethod() { return candidatePidMethod; }
        String candidateUidMethod() { return candidateUidMethod; }
        String candidateUserIdMethod() { return candidateUserIdMethod; }
        String candidateProcDetailMethod() { return candidateProcDetailMethod; }
        String groupPackageMethod() { return groupPackageMethod; }
        String groupUserIdMethod() { return groupUserIdMethod; }
        String groupCandidatesMethod() { return groupCandidatesMethod; }

        @Override
        public boolean equals(Object other) {
            if (this == other) return true;
            if (!(other instanceof AccessorSpec)) return false;
            AccessorSpec that = (AccessorSpec) other;
            return memoryOwnerClass.equals(that.memoryOwnerClass)
                    && actionFieldName.equals(that.actionFieldName)
                    && actionFieldType.equals(that.actionFieldType)
                    && actionCodeDeclaringClass.equals(that.actionCodeDeclaringClass)
                    && actionCodeMethodName.equals(that.actionCodeMethodName)
                    && candidatePackageMethod.equals(that.candidatePackageMethod)
                    && candidateProcessMethod.equals(that.candidateProcessMethod)
                    && candidatePidMethod.equals(that.candidatePidMethod)
                    && candidateUidMethod.equals(that.candidateUidMethod)
                    && candidateUserIdMethod.equals(that.candidateUserIdMethod)
                    && candidateProcDetailMethod.equals(that.candidateProcDetailMethod)
                    && groupPackageMethod.equals(that.groupPackageMethod)
                    && groupUserIdMethod.equals(that.groupUserIdMethod)
                    && groupCandidatesMethod.equals(that.groupCandidatesMethod);
        }

        @Override
        public int hashCode() {
            return Objects.hash(
                    memoryOwnerClass,
                    actionFieldName,
                    actionFieldType,
                    actionCodeDeclaringClass,
                    actionCodeMethodName,
                    candidatePackageMethod,
                    candidateProcessMethod,
                    candidatePidMethod,
                    candidateUidMethod,
                    candidateUserIdMethod,
                    candidateProcDetailMethod,
                    groupPackageMethod,
                    groupUserIdMethod,
                    groupCandidatesMethod);
        }
    }

    private static String requireNonEmpty(String value, String name) {
        if (value == null || value.isEmpty()) {
            throw new IllegalArgumentException(name + " must not be empty");
        }
        return value;
    }
}
