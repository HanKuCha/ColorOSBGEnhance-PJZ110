package com.frostwork.bgenhance.residency.runtime;

import com.frostwork.bgenhance.residency.model.AppInstanceKey;
import com.frostwork.bgenhance.residency.model.AppResidencyPolicy;
import com.frostwork.bgenhance.residency.model.FreezePolicy;
import com.frostwork.bgenhance.residency.model.FreezeSource;
import com.frostwork.bgenhance.residency.model.RefreezeMode;
import com.frostwork.bgenhance.residency.model.ResourceType;
import com.frostwork.bgenhance.residency.model.ResidencyMode;
import com.frostwork.bgenhance.residency.model.WakeMode;
import com.frostwork.bgenhance.residency.model.WakeSource;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;

/** Package and UID identity index built for one immutable policy revision. */
public final class ResidencyIdentityIndex {
    private static final long INVALIDATED_POLICY_REVISION = -1L;
    private static final int PER_USER_RANGE = 100_000;
    private static final int FIRST_APPLICATION_UID = 10_000;

    private final long policyRevision;
    private final boolean completeUidEnumeration;
    private final Map<AppInstanceKey, AppResidencyPolicy> policiesByInstance;
    private final Map<AppInstanceKey, Integer> instanceUids;
    private final Map<String, Integer> packageAppIds;
    private final Map<Integer, Set<String>> appIdPackages;
    private final Map<Integer, Set<String>> uidPackages;

    private ResidencyIdentityIndex(
            long policyRevision,
            boolean completeUidEnumeration,
            Map<AppInstanceKey, AppResidencyPolicy> policiesByInstance,
            Map<AppInstanceKey, Integer> instanceUids,
            Map<String, Integer> packageAppIds,
            Map<Integer, Set<String>> appIdPackages,
            Map<Integer, Set<String>> uidPackages) {
        this.policyRevision = policyRevision;
        this.completeUidEnumeration = completeUidEnumeration;
        this.policiesByInstance = policiesByInstance;
        this.instanceUids = instanceUids;
        this.packageAppIds = packageAppIds;
        this.appIdPackages = appIdPackages;
        this.uidPackages = uidPackages;
    }

    /** Sentinel used while package identities are unavailable or being rebuilt. */
    public static ResidencyIdentityIndex invalidated() {
        return new ResidencyIdentityIndex(
                INVALIDATED_POLICY_REVISION,
                false,
                Collections.emptyMap(),
                Collections.emptyMap(),
                Collections.emptyMap(),
                Collections.emptyMap(),
                Collections.emptyMap());
    }

    /** Returns the verified full UID for (packageName, userId), or UNKNOWN_UID if unindexed. */
    public int verifiedUidFor(String packageName, int userId) {
        if (packageName == null || packageName.isEmpty() || userId < 0) {
            return ResidencyTarget.UNKNOWN_UID;
        }
        Integer uid = instanceUids.get(new AppInstanceKey(packageName, userId));
        if (uid != null) return uid.intValue();
        Integer appId = packageAppIds.get(packageName);
        if (appId == null) return ResidencyTarget.UNKNOWN_UID;
        int candidateUid = userId * PER_USER_RANGE + appId;
        Set<String> pkgs = uidPackages.get(candidateUid);
        if (pkgs != null && pkgs.contains(packageName)) return candidateUid;
        return ResidencyTarget.UNKNOWN_UID;
    }

    public static ResidencyIdentityIndex build(
            RuntimeConfigSnapshot snapshot,
            Map<String, Integer> packageUids) {
        Objects.requireNonNull(packageUids, "packageUids");
        Map<Integer, Set<String>> verifiedUidPackages = new TreeMap<>();
        for (Map.Entry<String, Integer> entry : packageUids.entrySet()) {
            String packageName = Objects.requireNonNull(entry.getKey(), "packageName");
            Integer uid = Objects.requireNonNull(entry.getValue(), "uid");
            verifiedUidPackages
                    .computeIfAbsent(uid, ignored -> new TreeSet<>())
                    .add(packageName);
        }
        return build(snapshot, packageUids, verifiedUidPackages);
    }

    static ResidencyIdentityIndex build(
            RuntimeConfigSnapshot snapshot,
            Map<String, Integer> packageUids,
            Map<Integer, Set<String>> verifiedUidPackages) {
        return build(snapshot, packageUids, verifiedUidPackages, true);
    }

    static ResidencyIdentityIndex build(
            RuntimeConfigSnapshot snapshot,
            Map<String, Integer> packageUids,
            Map<Integer, Set<String>> verifiedUidPackages,
            boolean completeUidEnumeration) {
        Objects.requireNonNull(snapshot, "snapshot");
        Objects.requireNonNull(packageUids, "packageUids");
        Objects.requireNonNull(verifiedUidPackages, "verifiedUidPackages");

        Map<String, Integer> packageAppIdCopy = new TreeMap<>();
        Map<Integer, Set<String>> mutableAppIdPackages = new TreeMap<>();
        for (Map.Entry<String, Integer> entry : packageUids.entrySet()) {
            String packageName = Objects.requireNonNull(entry.getKey(), "packageName");
            Integer uid = Objects.requireNonNull(entry.getValue(), "uid");
            addPackageIdentity(
                    packageAppIdCopy, mutableAppIdPackages, packageName, uid);
        }

        Map<Integer, Set<String>> mutableUidPackages = new TreeMap<>();
        for (Map.Entry<Integer, Set<String>> entry : verifiedUidPackages.entrySet()) {
            Integer uid = Objects.requireNonNull(entry.getKey(), "uid");
            if (uid < 0) throw new IllegalArgumentException("uid < 0");
            Set<String> packages = Objects.requireNonNull(entry.getValue(), "uid packages");
            if (packages.isEmpty()) {
                throw new IllegalArgumentException("empty package set for uid " + uid);
            }
            Set<String> uidPackageCopy = new TreeSet<>();
            for (String packageName : packages) {
                addPackageIdentity(
                        packageAppIdCopy, mutableAppIdPackages, packageName, uid);
                uidPackageCopy.add(packageName);
            }
            mutableUidPackages.put(uid, uidPackageCopy);
        }

        Map<Integer, Set<String>> immutableAppIdPackages =
                immutablePackageSets(mutableAppIdPackages);
        Map<Integer, Set<String>> immutableUidPackages =
                immutablePackageSets(mutableUidPackages);
        Map<AppInstanceKey, Integer> instanceUids = verifiedInstanceUids(
                snapshot.policiesByInstance(), immutableUidPackages);

        return new ResidencyIdentityIndex(
                snapshot.policyRevision(),
                completeUidEnumeration,
                snapshot.policiesByInstance(),
                Collections.unmodifiableMap(instanceUids),
                Collections.unmodifiableMap(new LinkedHashMap<>(packageAppIdCopy)),
                immutableAppIdPackages,
                immutableUidPackages);
    }

    /** Binds a policy only to a full UID already supplied for that same user. */
    private static Map<AppInstanceKey, Integer> verifiedInstanceUids(
            Map<AppInstanceKey, AppResidencyPolicy> policies,
            Map<Integer, Set<String>> uidPackages) {
        Map<AppInstanceKey, Integer> instanceUids = new LinkedHashMap<>();
        for (AppResidencyPolicy policy : policies.values()) {
            AppInstanceKey key = policy.instanceKey();
            Integer matched = null;
            for (Map.Entry<Integer, Set<String>> entry : uidPackages.entrySet()) {
                int uid = entry.getKey();
                if (uid / PER_USER_RANGE != key.userId()) continue;
                if (!entry.getValue().contains(key.packageName())) continue;
                if (matched != null && matched.intValue() != uid) {
                    throw new IllegalStateException(
                            "multiple UIDs for " + key.packageName()
                                    + " user " + key.userId());
                }
                matched = uid;
            }
            if (matched != null) instanceUids.put(key, matched);
        }
        return instanceUids;
    }

    private static void addPackageIdentity(
            Map<String, Integer> packageAppIds,
            Map<Integer, Set<String>> appIdPackages,
            String packageName,
            int uid) {
        Objects.requireNonNull(packageName, "packageName");
        if (packageName.isEmpty()) throw new IllegalArgumentException("empty packageName");
        if (uid < 0) throw new IllegalArgumentException("uid < 0 for " + packageName);
        int appId = appId(uid);
        Integer previous = packageAppIds.putIfAbsent(packageName, appId);
        if (previous != null && previous != appId) {
            throw new IllegalStateException("conflicting appId for " + packageName);
        }
        appIdPackages
                .computeIfAbsent(appId, ignored -> new TreeSet<>())
                .add(packageName);
    }

    private static Map<Integer, Set<String>> immutablePackageSets(
            Map<Integer, Set<String>> source) {
        Map<Integer, Set<String>> result = new LinkedHashMap<>();
        for (Map.Entry<Integer, Set<String>> entry : source.entrySet()) {
            result.put(
                    entry.getKey(),
                    Collections.unmodifiableSet(new LinkedHashSet<>(entry.getValue())));
        }
        return Collections.unmodifiableMap(result);
    }

    public ResidencyIdentityResolution resolve(ResidencyTarget target) {
        Objects.requireNonNull(target, "target");
        String packageName = target.packageName();
        Integer indexedAppId = packageName == null ? null : packageAppIds.get(packageName);
        int targetAppId = target.hasUid() ? appId(target.uid()) : ResidencyTarget.UNKNOWN_UID;

        if (target.hasUid() && indexedAppId != null && targetAppId != indexedAppId) {
            return resolution(
                    IdentityResolutionStatus.UID_MISMATCH,
                    target,
                    null,
                    Collections.singleton(packageName),
                    null);
        }

        int effectiveAppId = target.hasUid()
                ? targetAppId
                : indexedAppId == null ? ResidencyTarget.UNKNOWN_UID : indexedAppId;
        if (effectiveAppId != ResidencyTarget.UNKNOWN_UID && isSystemUid(effectiveAppId)) {
            return resolution(
                    IdentityResolutionStatus.SYSTEM_UID,
                    target,
                    null,
                    packageName == null
                            ? packagesForAppId(effectiveAppId)
                            : Collections.singleton(packageName),
                    null);
        }

        if (!target.hasUid()) {
            return resolution(
                    packageName != null
                            && indexedAppId != null
                            && !hasPolicyForPackage(packageName)
                            ? IdentityResolutionStatus.UNMANAGED
                            : IdentityResolutionStatus.UNKNOWN,
                    target,
                    null,
                    packageName == null
                            ? Collections.emptySet()
                            : Collections.singleton(packageName),
                    null);
        }

        Set<String> uidCandidates = packagesForUid(target.uid());
        if (packageName != null) {
            AppResidencyPolicy policy = verifiedPolicy(packageName, target.uid());
            if (policy != null) {
                return resolution(
                        IdentityResolutionStatus.EXACT_PACKAGE,
                        target,
                        packageName,
                        Collections.singleton(packageName),
                        policy);
            }
            AppInstanceKey key = AppInstanceKey.fromUid(packageName, target.uid());
            if (policiesByInstance.containsKey(key)) {
                return resolution(
                        IdentityResolutionStatus.UNKNOWN,
                        target,
                        null,
                        Collections.singleton(packageName),
                        null);
            }
            if (!uidCandidates.isEmpty() && !uidCandidates.contains(packageName)) {
                return resolution(
                        completeUidEnumeration
                                ? IdentityResolutionStatus.UID_MISMATCH
                                : IdentityResolutionStatus.UNKNOWN,
                        target,
                        null,
                        Collections.singleton(packageName),
                        null);
            }
            return resolution(
                    IdentityResolutionStatus.UNMANAGED,
                    target,
                    null,
                    Collections.singleton(packageName),
                    null);
        }

        if (!completeUidEnumeration) {
            return resolution(
                    IdentityResolutionStatus.UNKNOWN,
                    target,
                    null,
                    Collections.emptySet(),
                    null);
        }
        return resolveUidCandidates(
                target, uidCandidates, UidPolicyScope.FULL);
    }

    /** Resolves policy for a UID-wide vendor action without trusting one package hint. */
    public ResidencyIdentityResolution resolveUidScoped(ResidencyTarget target) {
        return resolveUidScoped(target, UidPolicyScope.FULL);
    }

    /** Resolves one behavior projection across every known package sharing the target UID. */
    public ResidencyIdentityResolution resolveUidScoped(
            ResidencyTarget target, UidPolicyScope policyScope) {
        Objects.requireNonNull(target, "target");
        Objects.requireNonNull(policyScope, "policyScope");
        if (isInvalidated()) return ResidencyIdentityResolution.notEvaluated(target);

        String packageName = target.packageName();
        if (!target.hasUid()) {
            return resolution(
                    IdentityResolutionStatus.UNKNOWN,
                    target,
                    null,
                    packageName == null
                            ? Collections.emptySet()
                            : Collections.singleton(packageName),
                    null);
        }

        int targetAppId = appId(target.uid());
        Set<String> uidCandidates = packagesForUid(target.uid());
        Integer indexedAppId = packageName == null ? null : packageAppIds.get(packageName);
        if (indexedAppId != null && targetAppId != indexedAppId) {
            return resolution(
                    IdentityResolutionStatus.UID_MISMATCH,
                    target,
                    null,
                    Collections.singleton(packageName),
                    null);
        }
        if (isSystemUid(targetAppId)) {
            return resolution(
                    IdentityResolutionStatus.SYSTEM_UID,
                    target,
                    null,
                    packageName == null
                            ? uidCandidates
                            : Collections.singleton(packageName),
                    null);
        }
        if (!completeUidEnumeration) {
            return resolution(
                    IdentityResolutionStatus.UNKNOWN,
                    target,
                    null,
                    packageName == null
                            ? Collections.emptySet()
                            : Collections.singleton(packageName),
                    null);
        }
        if (packageName != null) {
            if (!uidCandidates.isEmpty()) {
                if (!uidCandidates.contains(packageName)) {
                    return resolution(
                            IdentityResolutionStatus.UID_MISMATCH,
                            target,
                            null,
                            Collections.singleton(packageName),
                            null);
                }
                return resolveUidCandidates(target, uidCandidates, policyScope);
            }
            AppInstanceKey key = AppInstanceKey.fromUid(packageName, target.uid());
            if (policiesByInstance.containsKey(key)) {
                return resolution(
                        IdentityResolutionStatus.UNKNOWN,
                        target,
                        null,
                        Collections.singleton(packageName),
                        null);
            }
            return resolution(
                    IdentityResolutionStatus.UNMANAGED,
                    target,
                    null,
                    Collections.singleton(packageName),
                    null);
        }
        return resolveUidCandidates(
                target, uidCandidates, policyScope);
    }

    /**
     * Validates basic target safety even when per-app residency rules are disabled,
     * ensuring global fallback protection can never apply to system, missing, or mismatched UIDs.
     */
    public ResidencyIdentityResolution validateTargetSafety(
            ResidencyTarget target, boolean trustIndexedMappings) {
        Objects.requireNonNull(target, "target");
        String packageName = target.packageName();
        if (!target.hasUid()) {
            return resolution(
                    IdentityResolutionStatus.UNKNOWN,
                    target,
                    null,
                    packageName == null
                            ? Collections.emptySet()
                            : Collections.singleton(packageName),
                    null);
        }
        int targetAppId = appId(target.uid());
        if (isSystemUid(targetAppId)) {
            return resolution(
                    IdentityResolutionStatus.SYSTEM_UID,
                    target,
                    null,
                    packageName == null
                            ? packagesForUid(target.uid())
                            : Collections.singleton(packageName),
                    null);
        }
        if (trustIndexedMappings && packageName != null && !isInvalidated()) {
            Integer indexedAppId = packageAppIds.get(packageName);
            if (indexedAppId != null && targetAppId != indexedAppId) {
                return resolution(
                        IdentityResolutionStatus.UID_MISMATCH,
                        target,
                        null,
                        Collections.singleton(packageName),
                        null);
            }
            Set<String> uidCandidates = packagesForUid(target.uid());
            if (completeUidEnumeration
                    && !uidCandidates.isEmpty()
                    && !uidCandidates.contains(packageName)) {
                return resolution(
                        IdentityResolutionStatus.UID_MISMATCH,
                        target,
                        null,
                        Collections.singleton(packageName),
                        null);
            }
        }
        return null;
    }

    private ResidencyIdentityResolution resolveUidCandidates(
            ResidencyTarget target,
            Set<String> uidCandidates,
            UidPolicyScope policyScope) {
        if (uidCandidates.isEmpty()) {
            return resolution(
                    IdentityResolutionStatus.UNKNOWN,
                    target,
                    null,
                    Collections.emptySet(),
                    null);
        }

        List<AppResidencyPolicy> managedPolicies = new ArrayList<>();
        for (String candidate : uidCandidates) {
            AppResidencyPolicy policy = verifiedPolicy(candidate, target.uid());
            if (policy != null) managedPolicies.add(policy);
        }
        if (managedPolicies.isEmpty()) {
            return resolution(
                    IdentityResolutionStatus.UNMANAGED,
                    target,
                    null,
                    uidCandidates,
                    null);
        }
        if (managedPolicies.size() != uidCandidates.size()) {
            return resolution(
                    IdentityResolutionStatus.SHARED_UID_CONFLICT,
                    target,
                    null,
                    uidCandidates,
                    null);
        }
        if (managedPolicies.size() == 1) {
            AppResidencyPolicy policy = managedPolicies.get(0);
            return resolution(
                    IdentityResolutionStatus.UID_SINGLE_RULE,
                    target,
                    policy.packageName(),
                    uidCandidates,
                    policy);
        }

        AppResidencyPolicy representative = managedPolicies.get(0);
        for (int i = 1; i < managedPolicies.size(); i++) {
            if (!sameEffectivePolicy(
                    representative, managedPolicies.get(i), policyScope)) {
                return resolution(
                        IdentityResolutionStatus.SHARED_UID_CONFLICT,
                        target,
                        null,
                        uidCandidates,
                        null);
            }
        }
        return resolution(
                IdentityResolutionStatus.SHARED_UID_SAME_POLICY,
                target,
                representative.packageName(),
                uidCandidates,
                representative);
    }

    private Set<String> packagesForAppId(int appId) {
        Set<String> packages = appIdPackages.get(appId);
        return packages == null ? Collections.emptySet() : packages;
    }

    private Set<String> packagesForUid(int uid) {
        Set<String> packages = uidPackages.get(uid);
        return packages == null ? Collections.emptySet() : packages;
    }

    private boolean hasPolicyForPackage(String packageName) {
        for (AppInstanceKey key : policiesByInstance.keySet()) {
            if (packageName.equals(key.packageName())) return true;
        }
        return false;
    }

    private AppResidencyPolicy verifiedPolicy(String packageName, int uid) {
        AppInstanceKey key = AppInstanceKey.fromUid(packageName, uid);
        AppResidencyPolicy policy = policiesByInstance.get(key);
        if (policy == null) return null;
        Integer verifiedUid = instanceUids.get(key);
        if (verifiedUid == null || verifiedUid.intValue() != uid) return null;
        return policy;
    }

    private static ResidencyIdentityResolution resolution(
            IdentityResolutionStatus status,
            ResidencyTarget target,
            String matchedPackageName,
            Set<String> candidates,
            AppResidencyPolicy policy) {
        return new ResidencyIdentityResolution(
                status, target, matchedPackageName, candidates, policy);
    }

    private static boolean sameEffectivePolicy(
            AppResidencyPolicy first,
            AppResidencyPolicy second,
            UidPolicyScope policyScope) {
        boolean firstSystemManaged = first.mode() == ResidencyMode.SYSTEM;
        boolean secondSystemManaged = second.mode() == ResidencyMode.SYSTEM;
        if (first.enabled() != second.enabled()
                || firstSystemManaged != secondSystemManaged) {
            return false;
        }
        if (!first.enabled() || firstSystemManaged) return true;
        switch (policyScope) {
            case NORMAL_FREEZE:
                return sameFreezeAction(
                        first.freezePolicy(), second.freezePolicy(), FreezeSource.NORMAL);
            case FAST_FREEZE:
                return sameFreezeAction(
                        first.freezePolicy(), second.freezePolicy(), FreezeSource.FAST);
            case SUPER_FREEZE:
                return sameFreezeAction(
                        first.freezePolicy(), second.freezePolicy(), FreezeSource.SUPER);
            case PRELOAD_FREEZE:
                return sameFreezeAction(
                        first.freezePolicy(), second.freezePolicy(), FreezeSource.PRELOAD);
            case R_TO_M_TIMING:
                return sameFreezeTiming(
                        first.freezePolicy(), second.freezePolicy(), true);
            case M_TO_F_TIMING:
                return sameFreezeTiming(
                        first.freezePolicy(), second.freezePolicy(), false);
            case CORE_EXEMPTION:
                return first.freezePolicy().fullExemption()
                        == second.freezePolicy().fullExemption();
            case LCD_ON_EXEMPTION:
                return isLcdOnExempt(first.freezePolicy())
                        == isLcdOnExempt(second.freezePolicy());
            case RESOURCE_NETWORK:
                return first.resourcePolicy().keepNetwork()
                        == second.resourcePolicy().keepNetwork();
            case RESOURCE_SERVICE:
            case RESOURCE_BROADCAST:
            case RESOURCE_JOB:
            case RESOURCE_SENSOR:
            case RESOURCE_BINDER:
            case RESOURCE_ALARM:
            case RESOURCE_WAKE_LOCK:
            case RESOURCE_GPS:
            case RESOURCE_AUDIO:
            case RESOURCE_BLUETOOTH_SCAN:
                ResourceType resource = Objects.requireNonNull(
                        policyScope.resourceTypeOrNull(), "resourceType");
                return first.resourcePolicy().keeps(resource)
                        == second.resourcePolicy().keeps(resource);
            case WAKE_PACKET:
            case WAKE_ALARM:
            case WAKE_ASYNC_BINDER:
            case WAKE_SYNC_BINDER:
            case WAKE_TRANSACTION_BINDER:
            case WAKE_SIGNAL:
            case WAKE_ACTIVITY_INPUT:
            case WAKE_SERVICE:
            case WAKE_BROADCAST:
            case WAKE_PROVIDER:
            case WAKE_JOB_SYNC:
            case WAKE_LOCK:
            case WAKE_AUDIO_MEDIA:
            case WAKE_CONNECTIVITY:
            case WAKE_SYSTEM_SCENE:
            case WAKE_INTERNAL_OPERATION:
            case WAKE_OTHER:
                return sameWakeAction(
                        first, second, Objects.requireNonNull(
                                policyScope.wakeSourceOrNull(), "wakeSource"));
            case REFREEZE_PACKET:
            case REFREEZE_ALARM:
            case REFREEZE_ASYNC_BINDER:
            case REFREEZE_SYNC_BINDER:
            case REFREEZE_TRANSACTION_BINDER:
            case REFREEZE_SIGNAL:
            case REFREEZE_ACTIVITY_INPUT:
            case REFREEZE_SERVICE:
            case REFREEZE_BROADCAST:
            case REFREEZE_PROVIDER:
            case REFREEZE_JOB_SYNC:
            case REFREEZE_WAKE_LOCK:
            case REFREEZE_AUDIO_MEDIA:
            case REFREEZE_CONNECTIVITY:
            case REFREEZE_SYSTEM_SCENE:
            case REFREEZE_INTERNAL_OPERATION:
            case REFREEZE_OTHER:
                return sameRefreezeAction(
                        first,
                        second,
                        Objects.requireNonNull(
                                policyScope.refreezeSourceOrNull(), "refreezeSource"));
            case FULL:
            default:
                return first.killPolicy().equals(second.killPolicy())
                        && first.freezePolicy().equals(second.freezePolicy())
                        && first.wakePolicy().equals(second.wakePolicy())
                        && first.resourcePolicy().equals(second.resourcePolicy())
                        && first.refreezePolicy().equals(second.refreezePolicy());
        }
    }

    private static boolean sameFreezeAction(
            FreezePolicy first, FreezePolicy second, FreezeSource source) {
        if (first.fullExemption() != second.fullExemption()) return false;
        if (first.fullExemption()) return true;
        if (first.allows(source) != second.allows(source)) return false;
        if (!first.allows(source)) return true;
        if (first.customTiming() != second.customTiming()) return false;
        if (!first.customTiming()) return true;
        return first.rToMDelayMs() == second.rToMDelayMs()
                && first.mToFDelayMs() == second.mToFDelayMs();
    }

    private static boolean sameFreezeTiming(
            FreezePolicy first, FreezePolicy second, boolean rToM) {
        boolean firstApplies = !first.fullExemption() && first.customTiming();
        boolean secondApplies = !second.fullExemption() && second.customTiming();
        if (firstApplies != secondApplies) return false;
        if (!firstApplies) return true;
        return rToM
                ? first.rToMDelayMs() == second.rToMDelayMs()
                : first.mToFDelayMs() == second.mToFDelayMs();
    }

    private static boolean isLcdOnExempt(FreezePolicy policy) {
        return policy.fullExemption() || policy.lcdOnExemption();
    }

    private static boolean sameWakeAction(
            AppResidencyPolicy first,
            AppResidencyPolicy second,
            WakeSource source) {
        if (first.freezePolicy().fullExemption()
                != second.freezePolicy().fullExemption()) {
            return false;
        }
        if (first.freezePolicy().fullExemption()) return true;
        if (source.isAlwaysAllowed()) return true;
        WakeMode firstMode = effectiveWakeMode(first, source);
        WakeMode secondMode = effectiveWakeMode(second, source);
        if (firstMode != secondMode) return false;
        if (firstMode != WakeMode.THROTTLE) return true;
        return first.wakePolicy().modeFor(source) == WakeMode.THROTTLE
                && second.wakePolicy().modeFor(source) == WakeMode.THROTTLE
                && wakeCooldown(first, source) == wakeCooldown(second, source);
    }

    private static WakeMode effectiveWakeMode(
            AppResidencyPolicy policy, WakeSource source) {
        return policy.wakePolicy().modeFor(source);
    }

    private static long wakeCooldown(AppResidencyPolicy policy, WakeSource source) {
        switch (source) {
            case PACKET: return policy.wakePolicy().packet().cooldownMs();
            case ALARM: return policy.wakePolicy().alarm().cooldownMs();
            default: return 0L;
        }
    }

    private static boolean sameRefreezeAction(
            AppResidencyPolicy first,
            AppResidencyPolicy second,
            WakeSource source) {
        boolean firstDisabled = first.freezePolicy().fullExemption()
                || first.refreezePolicy().mode() == RefreezeMode.DISABLED;
        boolean secondDisabled = second.freezePolicy().fullExemption()
                || second.refreezePolicy().mode() == RefreezeMode.DISABLED;
        if (firstDisabled || secondDisabled) return firstDisabled == secondDisabled;

        long firstDelay = first.refreezePolicy().mode() == RefreezeMode.AFTER_WAKE
                ? Math.max(0L, first.refreezePolicy().delayFor(source)) : 0L;
        long secondDelay = second.refreezePolicy().mode() == RefreezeMode.AFTER_WAKE
                ? Math.max(0L, second.refreezePolicy().delayFor(source)) : 0L;
        return firstDelay == secondDelay;
    }

    public static boolean isSystemUid(int uid) {
        if (uid < 0) return false;
        return appId(uid) < FIRST_APPLICATION_UID;
    }

    public static int appId(int uid) {
        if (uid < 0) throw new IllegalArgumentException("uid < 0");
        return uid % PER_USER_RANGE;
    }

    public long policyRevision() { return policyRevision; }
    public boolean hasCompleteUidEnumeration() { return completeUidEnumeration; }
    public boolean isInvalidated() { return policyRevision == INVALIDATED_POLICY_REVISION; }
    public Map<String, Integer> packageAppIds() { return packageAppIds; }
    public Map<Integer, Set<String>> appIdPackages() { return appIdPackages; }
    public Map<Integer, Set<String>> uidPackages() { return uidPackages; }
    public Map<AppInstanceKey, Integer> instanceUids() { return instanceUids; }
}
