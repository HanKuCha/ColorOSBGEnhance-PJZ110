package com.frostwork.bgenhance.residency.config;

import android.content.Context;
import android.content.SharedPreferences;
import com.frostwork.bgenhance.ModuleSettings;
import com.frostwork.bgenhance.residency.codec.ResidencyPolicyCodec;
import com.frostwork.bgenhance.residency.codec.ResidencyPolicyValidator;
import com.frostwork.bgenhance.residency.model.AppResidencyPolicy;
import com.frostwork.bgenhance.residency.model.ResidencyPolicyDocument;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/** Module-owned configuration repository used before publishing one runtime envelope. */
public final class ModuleConfigRepository {
    private static final ResidencyPolicyCodec POLICY_CODEC = new ResidencyPolicyCodec();
    private static final ResidencyPolicyValidator POLICY_VALIDATOR =
            new ResidencyPolicyValidator();
    private static final RuntimeConfigCodec RUNTIME_CODEC = new RuntimeConfigCodec();

    private ModuleConfigRepository() {}

    public static void ensureInitialized(Context context) {
        synchronized (ModuleSettings.class) {
            ensureInitializedLocked(context);
        }
    }

    private static void ensureInitializedLocked(Context context) {
        Objects.requireNonNull(context, "context");
        SharedPreferences preferences = ModuleSettings.prefs(context);
        SharedPreferences.Editor editor = preferences.edit();
        boolean changed = false;
        boolean existingRevision = preferences.contains(ModuleSettings.KEY_CONFIG_REVISION);

        for (Map.Entry<String, Boolean> entry : ModuleSettings.defaults().entrySet()) {
            if (!preferences.contains(entry.getKey())) {
                editor.putBoolean(entry.getKey(), entry.getValue());
                changed = true;
            }
        }
        if (!preferences.contains(ModuleSettings.KEY_ACTIVE_PRESET)) {
            editor.putString(ModuleSettings.KEY_ACTIVE_PRESET, ModuleSettings.PRESET_BALANCED);
            changed = true;
        }

        boolean addedResidencyPolicy = false;
        if (!preferences.contains(ModuleSettings.KEY_RESIDENCY_POLICY_JSON)) {
            editor.putString(
                    ModuleSettings.KEY_RESIDENCY_POLICY_JSON,
                    POLICY_CODEC.encode(ResidencyPolicyDocument.empty()));
            changed = true;
            addedResidencyPolicy = true;
        }
        if (!preferences.contains(ModuleSettings.KEY_CONFIG_UPDATED_AT)) {
            editor.putLong(ModuleSettings.KEY_CONFIG_UPDATED_AT, 0L);
            changed = true;
        }

        if (!existingRevision) {
            editor.putInt(ModuleSettings.KEY_CONFIG_REVISION, 1);
            changed = true;
        } else if (addedResidencyPolicy) {
            editor.putInt(
                    ModuleSettings.KEY_CONFIG_REVISION,
                    nextConfigRevision(preferences.getInt(ModuleSettings.KEY_CONFIG_REVISION, 1)));
        }
        if (changed && !editor.commit()) {
            throw new IllegalStateException("module configuration initialization failed");
        }
    }

    public static ResidencyPolicyDocument readResidencyPolicy(Context context) {
        synchronized (ModuleSettings.class) {
            return readResidencyPolicyLocked(context);
        }
    }

    private static ResidencyPolicyDocument readResidencyPolicyLocked(Context context) {
        Objects.requireNonNull(context, "context");
        SharedPreferences preferences = ModuleSettings.prefs(context);
        String encoded = preferences.getString(ModuleSettings.KEY_RESIDENCY_POLICY_JSON, null);
        if (encoded == null || encoded.isEmpty()) {
            return ResidencyPolicyDocument.empty();
        }
        return POLICY_CODEC.decode(encoded);
    }

    public static RuntimeConfigDocument readRuntimeConfig(Context context) {
        synchronized (ModuleSettings.class) {
            return readRuntimeConfigLocked(context);
        }
    }

    private static RuntimeConfigDocument readRuntimeConfigLocked(Context context) {
        Objects.requireNonNull(context, "context");
        SharedPreferences preferences = ModuleSettings.prefs(context);
        int revision = Math.max(0, preferences.getInt(ModuleSettings.KEY_CONFIG_REVISION, 1));
        long updatedAt = Math.max(0L, preferences.getLong(ModuleSettings.KEY_CONFIG_UPDATED_AT, 0L));
        return buildRuntimeConfig(
                preferences,
                revision,
                updatedAt,
                readResidencyPolicyLocked(context));
    }

    private static RuntimeConfigDocument buildRuntimeConfig(
            SharedPreferences preferences,
            long revision,
            long updatedAtEpochMs,
            ResidencyPolicyDocument residency) {
        Map<String, Boolean> featureFlags = new LinkedHashMap<>();
        for (Map.Entry<String, Boolean> entry : ModuleSettings.defaults().entrySet()) {
            String key = entry.getKey();
            if (ModuleSettings.KEY_MASTER_ENABLE.equals(key)
                    || ModuleSettings.KEY_DRY_RUN.equals(key)
                    || ModuleSettings.KEY_VERBOSE_LOG.equals(key)) {
                continue;
            }
            featureFlags.put(key, preferences.getBoolean(key, entry.getValue()));
        }
        String activePreset = preferences.getString(
                ModuleSettings.KEY_ACTIVE_PRESET,
                ModuleSettings.PRESET_BALANCED);
        if (activePreset == null || activePreset.isEmpty()) {
            activePreset = ModuleSettings.PRESET_BALANCED;
        }
        GlobalFeatureConfig global = new GlobalFeatureConfig(
                preferences.getBoolean(
                        ModuleSettings.KEY_MASTER_ENABLE,
                        ModuleSettings.defaultFor(ModuleSettings.KEY_MASTER_ENABLE)),
                preferences.getBoolean(
                        ModuleSettings.KEY_DRY_RUN,
                        ModuleSettings.defaultFor(ModuleSettings.KEY_DRY_RUN)),
                preferences.getBoolean(
                        ModuleSettings.KEY_VERBOSE_LOG,
                        ModuleSettings.defaultFor(ModuleSettings.KEY_VERBOSE_LOG)),
                activePreset,
                featureFlags);
        return new RuntimeConfigDocument(
                RuntimeConfigDocument.DOCUMENT_TYPE,
                RuntimeConfigDocument.CURRENT_SCHEMA_VERSION,
                Math.max(0L, revision),
                Math.max(0L, updatedAtEpochMs),
                global,
                residency);
    }

    public static String readRuntimeConfigJson(Context context) {
        synchronized (ModuleSettings.class) {
            return RUNTIME_CODEC.encode(readRuntimeConfigLocked(context));
        }
    }

    public static boolean writeResidencyPolicy(
            Context context, ResidencyPolicyDocument candidate) {
        synchronized (ModuleSettings.class) {
            return writeResidencyPolicyLocked(context, candidate);
        }
    }

    private static boolean writeResidencyPolicyLocked(
            Context context, ResidencyPolicyDocument candidate) {
        Objects.requireNonNull(context, "context");
        Objects.requireNonNull(candidate, "candidate");
        SharedPreferences preferences = ModuleSettings.prefs(context);
        ResidencyPolicyDocument current = readResidencyPolicyLocked(context);
        ResidencyPolicyDocument next = nextPolicy(current, candidate);
        if (next == current) return true;

        int nextRevision = nextConfigRevision(
                preferences.getInt(ModuleSettings.KEY_CONFIG_REVISION, 1));
        long updatedAt = Math.max(0L, System.currentTimeMillis());
        String encodedPolicy = POLICY_CODEC.encode(next);
        // Validate the complete outer runtime envelope before committing local storage.
        RUNTIME_CODEC.encode(buildRuntimeConfig(preferences, nextRevision, updatedAt, next));
        boolean saved = preferences.edit()
                .putString(ModuleSettings.KEY_RESIDENCY_POLICY_JSON, encodedPolicy)
                .putInt(ModuleSettings.KEY_CONFIG_REVISION, nextRevision)
                .putLong(ModuleSettings.KEY_CONFIG_UPDATED_AT, updatedAt)
                .commit();
        if (saved) ModuleSettings.notifyConfigChanged(context);
        return saved;
    }

    static ResidencyPolicyDocument nextPolicy(
            ResidencyPolicyDocument current, ResidencyPolicyDocument candidate) {
        ResidencyPolicyDocument normalizedCurrent = POLICY_VALIDATOR.validate(
                Objects.requireNonNull(current, "current"));
        ResidencyPolicyDocument normalizedCandidate = POLICY_VALIDATOR.validate(
                Objects.requireNonNull(candidate, "candidate"));
        if (samePolicyContent(normalizedCurrent, normalizedCandidate)) {
            return current;
        }
        if (normalizedCurrent.policyRevision() == Long.MAX_VALUE) {
            throw new IllegalStateException("residency policy revision exhausted");
        }
        return new ResidencyPolicyDocument(
                ResidencyPolicyDocument.CURRENT_SCHEMA_VERSION,
                normalizedCurrent.policyRevision() + 1L,
                normalizedCandidate.enabled(),
                normalizedCandidate.defaultNewRuleMode(),
                normalizedCandidate.rules());
    }

    private static boolean samePolicyContent(
            ResidencyPolicyDocument first, ResidencyPolicyDocument second) {
        if (first.enabled() != second.enabled()
                || first.defaultNewRuleMode() != second.defaultNewRuleMode()) {
            return false;
        }
        List<AppResidencyPolicy> firstRules = first.rules();
        List<AppResidencyPolicy> secondRules = second.rules();
        return firstRules.equals(secondRules);
    }

    public static int nextConfigRevision(int current) {
        if (current >= Integer.MAX_VALUE) {
            throw new IllegalStateException("configuration revision exhausted");
        }
        return Math.max(1, current + 1);
    }
}
