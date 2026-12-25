package com.frostwork.bgenhance;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;

public final class FeatureRegistry {
    private FeatureRegistry() {}

    private static final Map<String, String> FINAL_INSTALLATION_STATUSES =
            new ConcurrentHashMap<>();
    private static final Map<String, FeatureHook> INSTALLED_HOOKS =
            new ConcurrentHashMap<>();
    private static final Set<String> CLAIMED_TARGETS =
            ConcurrentHashMap.newKeySet();
    private static final Object INSTALL_LOCK = new Object();

    public static void install(FeatureHook hook, ClassLoader classLoader) {
        String hookTargetId = hook.hookTargetId();
        if (!CLAIMED_TARGETS.add(hookTargetId)) return;
        String status;
        Throwable installError = null;
        synchronized (INSTALL_LOCK) {
            int checkpoint = HookUtils.installationCheckpoint();
            String previousTargetId = HookUtils.pushTargetId(hookTargetId);
            try {
                status = hook.install(classLoader);
                if (status == null) status = "UNKNOWN";
            } catch (Throwable t) {
                status = "FAILED_FAIL_OPEN:" + t.getClass().getSimpleName();
                installError = t;
            } finally {
                HookUtils.popTargetId(previousTargetId);
            }
            if (status.startsWith("INSTALLED")) {
                INSTALLED_HOOKS.put(hookTargetId, hook);
            } else if (status.startsWith("NOT_APPLICABLE")) {
                if (!HookUtils.rollbackTo(checkpoint)) {
                    status = "FAILED_PARTIAL_HOOK:ROLLBACK_FAILED:" + status;
                    if (installError == null) {
                        installError = new IllegalStateException("Hook rollback failed");
                    }
                }
            } else {
                shutdownQuietly(hook);
                if (!HookUtils.rollbackTo(checkpoint)) {
                    status = "FAILED_PARTIAL_HOOK:ROLLBACK_FAILED:" + status;
                    if (installError == null) {
                        installError = new IllegalStateException("Hook rollback failed");
                    }
                }
            }
        }

        FINAL_INSTALLATION_STATUSES.put(hookTargetId, status);
        reportInstallation(hookTargetId, status, installError);
    }

    static List<FeatureHook> shutdownAll() {
        List<FeatureHook> hooks = new ArrayList<>(INSTALLED_HOOKS.values());
        INSTALLED_HOOKS.clear();
        for (FeatureHook hook : hooks) {
            shutdownQuietly(hook);
        }
        return hooks;
    }

    static boolean awaitShutdownAll(List<FeatureHook> hooks, long timeoutMs) {
        if (hooks == null || hooks.isEmpty()) return true;
        long deadlineNanos = System.nanoTime()
                + TimeUnit.MILLISECONDS.toNanos(Math.max(0L, timeoutMs));
        boolean allStopped = true;
        for (FeatureHook hook : hooks) {
            long remainingMs = Math.max(
                    0L, TimeUnit.NANOSECONDS.toMillis(deadlineNanos - System.nanoTime()));
            try {
                if (!hook.awaitShutdown(remainingMs)) allStopped = false;
            } catch (Throwable error) {
                allStopped = false;
                safeLogShutdownWarning(hook.hookTargetId(), error);
            }
        }
        return allStopped;
    }

    /** Returns a target's final status, or empty while unknown or still installing. */
    public static Optional<String> installationStatus(String hookTargetId) {
        if (hookTargetId == null) return Optional.empty();
        return Optional.ofNullable(FINAL_INSTALLATION_STATUSES.get(hookTargetId));
    }

    /** Returns true only when the target reported a final status beginning with INSTALLED. */
    public static boolean isInstalled(String hookTargetId) {
        return installationStatus(hookTargetId)
                .map(status -> status.startsWith("INSTALLED"))
                .orElse(false);
    }

    static void resetForTests() {
        awaitShutdownAll(shutdownAll(), 2_000L);
        CLAIMED_TARGETS.clear();
        FINAL_INSTALLATION_STATUSES.clear();
        synchronized (INSTALL_LOCK) {
            HookUtils.rollbackTo(0);
        }
    }

    private static void shutdownQuietly(FeatureHook hook) {
        if (hook == null) return;
        try {
            hook.shutdown();
        } catch (Throwable error) {
            safeLogShutdownWarning(hook.hookTargetId(), error);
        }
    }

    private static void safeLogShutdownWarning(String hookTargetId, Throwable error) {
        try {
            ModuleLog.w("hook shutdown failed target=" + hookTargetId + ": " + error);
        } catch (Throwable ignored) {
            // Shutdown must not depend on logging availability.
        }
    }

    private static void reportInstallation(
            String hookTargetId, String status, Throwable installError) {
        try {
            if (installError == null) {
                ModuleLog.i("hookTarget=" + hookTargetId + " status=" + status);
            } else {
                ModuleLog.e("hook target install failed: " + hookTargetId, installError);
            }
        } catch (Throwable ignored) {
            // Final installation state must not depend on logging availability.
        }
        try {
            HookDiagnostics.reportFeature(hookTargetId, status);
        } catch (Throwable ignored) {
            // Final installation state must not depend on diagnostics availability.
        }
    }
}
