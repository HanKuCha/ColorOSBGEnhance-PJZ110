package com.frostwork.bgenhance;

import java.util.Arrays;
import java.util.Collections;
import java.util.List;

/** Stable identifiers for hook installation and support diagnostics. */
public final class HookTargetIds {
    private HookTargetIds() {}

    public static final String STATUS_NOT_APPLICABLE_ROM_ABSENT =
            "NOT_APPLICABLE:ROM_FEATURE_ABSENT";

    public static final String DIAGNOSTICS_BRIDGE_STARTUP = "diagnostics_bridge_startup";
    public static final String ATHENA_PERIODIC = "athena_periodic";
    public static final String ATHENA_ONEKEY_BG = "athena_onekey_bg";
    public static final String ATHENA_DEEP_CLEAR = "athena_deep_clear";
    public static final String ATHENA_AI_BATTERY_CLEAR = "athena_ai_battery_clear";
    public static final String ATHENA_EXTERNAL_CLEAR = "athena_external_clear";
    public static final String OGUARD_KILL = "oguard_kill";
    public static final String OGUARD_FORCE_STOP = "oguard_force_stop";
    public static final String FAST_CLEAR_DISPATCH = "fast_clear_dispatch";
    public static final String TOURNAMENT = "tournament";
    public static final String MEMORY_GUARD_DISPATCH = "memory_guard_dispatch";
    public static final String OSENSE_GROUP_CLEAN = "osense_group_clean";
    public static final String OSENSE_PROCESS_KILL = "osense_process_kill";
    public static final String HANS_FREEZE_DISPATCH = "hans_freeze_dispatch";
    public static final String HANS_FAST_FREEZE_DISPATCH = "hans_fast_freeze_dispatch";
    public static final String ANDROID_FREEZE = "android_freeze";
    public static final String HANS_WAKE_DISPATCH = "hans_wake_dispatch";
    public static final String ALARM_WAKE_DELIVERY = "alarm_wake_delivery";
    public static final String HANS_RESOURCE_DISPATCH = "hans_resource_dispatch";
    public static final String HANS_R_TO_M_TIMING = "hans_r_to_m_timing";
    public static final String HANS_M_TO_F_TIMING = "hans_m_to_f_timing";
    @Deprecated
    public static final String HANS_CORE_EXEMPTION = "hans_core_exemption";
    public static final String HANS_LCD_ON_EXEMPTION = "hans_lcd_on_exemption";
    public static final String HANS_ACTIVE_RECOVERY = "hans_active_recovery";

    private static final List<String> ALL = Collections.unmodifiableList(Arrays.asList(
            DIAGNOSTICS_BRIDGE_STARTUP,
            ATHENA_PERIODIC,
            ATHENA_ONEKEY_BG,
            ATHENA_DEEP_CLEAR,
            ATHENA_AI_BATTERY_CLEAR,
            ATHENA_EXTERNAL_CLEAR,
            OGUARD_KILL,
            OGUARD_FORCE_STOP,
            FAST_CLEAR_DISPATCH,
            TOURNAMENT,
            MEMORY_GUARD_DISPATCH,
            OSENSE_GROUP_CLEAN,
            OSENSE_PROCESS_KILL,
            HANS_FREEZE_DISPATCH,
            HANS_FAST_FREEZE_DISPATCH,
            ANDROID_FREEZE,
            HANS_WAKE_DISPATCH,
            ALARM_WAKE_DELIVERY,
            HANS_R_TO_M_TIMING,
            HANS_M_TO_F_TIMING,
            HANS_LCD_ON_EXEMPTION,
            HANS_RESOURCE_DISPATCH,
            HANS_ACTIVE_RECOVERY
    ));

    private static final List<String> RESIDENCY_REQUIRED =
            Collections.unmodifiableList(Arrays.asList(
                    ATHENA_PERIODIC,
                    OGUARD_KILL,
                    OGUARD_FORCE_STOP,
                    FAST_CLEAR_DISPATCH,
                    TOURNAMENT,
                    MEMORY_GUARD_DISPATCH,
                    OSENSE_PROCESS_KILL,
                    HANS_FREEZE_DISPATCH,
                    HANS_FAST_FREEZE_DISPATCH,
                    HANS_WAKE_DISPATCH,
                    ALARM_WAKE_DELIVERY,
                    HANS_RESOURCE_DISPATCH,
                    HANS_R_TO_M_TIMING,
                    HANS_M_TO_F_TIMING,
                    HANS_LCD_ON_EXEMPTION,
                    HANS_ACTIVE_RECOVERY));

    public static List<String> all() {
        return ALL;
    }

    /** Physical targets needed to apply every application-residency policy section. */
    public static List<String> residencyRequired() {
        return RESIDENCY_REQUIRED;
    }

    /** Returns true if the target hooks classes hosted inside Athena's APK ClassLoader. */
    public static boolean isAthenaTarget(String hookTargetId) {
        return ATHENA_PERIODIC.equals(hookTargetId)
                || ATHENA_ONEKEY_BG.equals(hookTargetId)
                || ATHENA_DEEP_CLEAR.equals(hookTargetId)
                || ATHENA_AI_BATTERY_CLEAR.equals(hookTargetId)
                || ATHENA_EXTERNAL_CLEAR.equals(hookTargetId)
                || FAST_CLEAR_DISPATCH.equals(hookTargetId)
                || TOURNAMENT.equals(hookTargetId)
                || MEMORY_GUARD_DISPATCH.equals(hookTargetId);
    }

    /** Process that owns the physical Hook target, or an empty value for an unknown target. */
    public static String expectedProcessId(String hookTargetId) {
        if (!ALL.contains(hookTargetId)) return "";
        return BridgeContract.PROCESS_SYSTEM_SERVER;
    }
}
