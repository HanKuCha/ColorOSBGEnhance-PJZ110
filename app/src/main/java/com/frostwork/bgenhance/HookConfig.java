package com.frostwork.bgenhance;

import android.content.ContentResolver;
import android.content.Context;
import android.content.SharedPreferences;
import android.os.Bundle;
import android.os.SystemClock;
import android.os.UserManager;
import android.util.Log;
import com.frostwork.bgenhance.residency.config.GlobalFeatureConfig;
import com.frostwork.bgenhance.residency.config.RuntimeConfigCodec;
import com.frostwork.bgenhance.residency.config.RuntimeConfigDocument;
import com.frostwork.bgenhance.residency.model.ResidencyPolicyDocument;
import com.frostwork.bgenhance.residency.runtime.HookRuntimeConfigState;
import com.frostwork.bgenhance.residency.runtime.RuntimeConfigSnapshot;
import io.github.libxposed.api.XposedModule;
import java.lang.reflect.Method;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Hook-side, read-only configuration snapshot backed by modern RemotePreferences.
 * Hook callbacks only read the immutable in-memory snapshot and always fail open when unavailable.
 */
public final class HookConfig {
    private HookConfig() {}

    private static final RuntimeConfigCodec RUNTIME_CONFIG_CODEC = new RuntimeConfigCodec();
    private static volatile ScheduledExecutorService CONFIG_EXECUTOR = createConfigExecutor();
    private static final AtomicReference<HookRuntimeConfigState> STATE =
            new AtomicReference<>(HookRuntimeConfigState.unavailable(
                    "not_initialized", -1L, 0L));
    private static final AtomicBoolean SHUTDOWN = new AtomicBoolean();
    private static final AtomicBoolean RELOAD_ENQUEUED = new AtomicBoolean();
    private static final AtomicBoolean RELOAD_AGAIN = new AtomicBoolean();
    private static final AtomicBoolean REMOTE_PREF_PUSH_OBSERVED = new AtomicBoolean();
    private static final AtomicBoolean MIRROR_UNSUPPORTED = new AtomicBoolean();
    private static final Object RETRY_LOCK = new Object();
    private static volatile XposedModule sModule;
    private static volatile RemotePreferencesConnection sRemoteConnection;
    private static volatile ContentResolver sResolver;
    private static volatile Context sContext;
    private static volatile String sPackageName = "";
    private static volatile String sProcessName = "";
    private static volatile String sProcessId = "unknown";
    private static final long INITIAL_RETRY_DELAY_MS = 2_000L;
    private static final long MAX_RETRY_DELAY_MS = 60_000L;
    private static final long INITIAL_MIRROR_POLL_DELAY_MS = 1_000L;
    private static final long TORN_MIRROR_RETRY_DELAY_MS = 250L;
    private static final long MAX_MIRROR_POLL_DELAY_MS = 60_000L;
    private static volatile long sMirrorPollBaseDelayMs = INITIAL_MIRROR_POLL_DELAY_MS;
    private static ScheduledFuture<?> sRetryFuture;
    private static long sRetryDelayMs = INITIAL_RETRY_DELAY_MS;
    private static ScheduledFuture<?> sMirrorPollFuture;
    private static long sMirrorPollDelayMs = INITIAL_MIRROR_POLL_DELAY_MS;
    private static boolean sTornMirrorFastRetryPending;

    private static final SharedPreferences.OnSharedPreferenceChangeListener REMOTE_LISTENER =
            HookConfig::onRemotePreferenceChanged;

    private static ScheduledExecutorService createConfigExecutor() {
        ScheduledThreadPoolExecutor executor = new ScheduledThreadPoolExecutor(1, runnable -> {
            Thread thread = new Thread(runnable, "BgEnhanceHookConfig");
            thread.setDaemon(true);
            return thread;
        });
        executor.setRemoveOnCancelPolicy(true);
        executor.setExecuteExistingDelayedTasksAfterShutdownPolicy(false);
        return executor;
    }

    public static void initialize(XposedModule module, String packageName, String processName) {
        setProcess(packageName, processName);
        if (module == null) {
            markUnavailable("module_unavailable", 0L);
            return;
        }
        synchronized (RETRY_LOCK) {
            SHUTDOWN.set(false);
            REMOTE_PREF_PUSH_OBSERVED.set(false);
            MIRROR_UNSUPPORTED.set(false);
            if (sMirrorPollFuture != null) sMirrorPollFuture.cancel(false);
            sMirrorPollFuture = null;
            sMirrorPollDelayMs = sMirrorPollBaseDelayMs;
            sTornMirrorFastRetryPending = false;
            if (CONFIG_EXECUTOR == null || CONFIG_EXECUTOR.isShutdown()) {
                CONFIG_EXECUTOR = createConfigExecutor();
            }
        }
        RemotePreferencesConnection previous = sRemoteConnection;
        if (previous != null) previous.disconnect();
        sModule = module;
        sRemoteConnection = new RemotePreferencesConnection(
                () -> module.getRemotePreferences(ModuleApplication.REMOTE_CONFIG_GROUP),
                REMOTE_LISTENER);
        try {
            requestReload(true);
        } catch (Throwable t) {
            markUnavailable(errorText(t), 0L);
            scheduleRetry();
        }
    }

    public static void shutdown() {
        SHUTDOWN.set(true);
        sModule = null;
        RELOAD_AGAIN.set(false);
        ScheduledExecutorService executor;
        synchronized (RETRY_LOCK) {
            if (sRetryFuture != null) sRetryFuture.cancel(false);
            sRetryFuture = null;
            sRetryDelayMs = INITIAL_RETRY_DELAY_MS;
            if (sMirrorPollFuture != null) sMirrorPollFuture.cancel(false);
            sMirrorPollFuture = null;
            sMirrorPollDelayMs = sMirrorPollBaseDelayMs;
            sTornMirrorFastRetryPending = false;
            executor = CONFIG_EXECUTOR;
        }
        REMOTE_PREF_PUSH_OBSERVED.set(false);
        MIRROR_UNSUPPORTED.set(false);
        RemotePreferencesConnection connection = sRemoteConnection;
        sRemoteConnection = null;
        if (connection != null) connection.disconnect();
        sContext = null;
        sResolver = null;
        HookRuntimeConfigState previous = STATE.get();
        STATE.set(HookRuntimeConfigState.unavailable(
                "hot_reloading", previous.lastGoodRevision(), safeElapsedRealtime()));
        if (executor != null) executor.shutdownNow();
    }

    static boolean awaitShutdown(long timeoutMs) {
        ScheduledExecutorService executor = CONFIG_EXECUTOR;
        if (executor == null) return true;
        try {
            return executor.awaitTermination(
                    Math.max(0L, timeoutMs), TimeUnit.MILLISECONDS);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    static void resetForTests() {
        shutdown();
        awaitShutdown(2_000L);
        synchronized (RETRY_LOCK) {
            CONFIG_EXECUTOR = createConfigExecutor();
            SHUTDOWN.set(false);
            RELOAD_ENQUEUED.set(false);
            RELOAD_AGAIN.set(false);
            REMOTE_PREF_PUSH_OBSERVED.set(false);
            MIRROR_UNSUPPORTED.set(false);
            sMirrorPollBaseDelayMs = INITIAL_MIRROR_POLL_DELAY_MS;
            sRetryFuture = null;
            sRetryDelayMs = INITIAL_RETRY_DELAY_MS;
            sMirrorPollFuture = null;
            sMirrorPollDelayMs = INITIAL_MIRROR_POLL_DELAY_MS;
            sTornMirrorFastRetryPending = false;
        }
        sPackageName = "";
        sProcessName = "";
        sProcessId = "unknown";
        STATE.set(HookRuntimeConfigState.unavailable("not_initialized", -1L, 0L));
    }

    public static void setProcess(String packageName, String processName) {
        sPackageName = packageName == null ? "" : packageName;
        sProcessName = processName == null ? "" : processName;
        sProcessId = BridgeContract.processId(sPackageName, sProcessName);
    }

    public static void attach(Context context) {
        if (context == null || SHUTDOWN.get()) return;
        Context app = context.getApplicationContext();
        Context resolverContext = app != null ? app : context;
        sContext = resolverContext;
        HookDiagnostics.cacheModuleUid(resolverContext);
        try {
            ContentResolver previous = sResolver;
            ContentResolver resolved = resolverContext.getContentResolver();
            sResolver = resolved;
            if (previous == null && resolved != null) {
                HookDiagnostics.onDiagnosticsContextReady();
            }
        } catch (Throwable t) {
            Log.w(ModuleSettings.TAG, "diagnostics context attach failed", t);
        }
        HookResidencyRuntime.attach(resolverContext);
        reportCurrentConfig();
    }

    public static void ensureDiagnosticsContext() {
        ensureContext();
    }

    public static ContentResolver resolver() {
        ensureContext();
        return sResolver;
    }

    public static boolean isUserUnlocked() {
        ensureContext();
        Context context = sContext;
        if (context == null) return false;
        try {
            UserManager userManager = context.getSystemService(UserManager.class);
            return userManager != null && userManager.isUserUnlocked();
        } catch (Throwable ignored) {
            return false;
        }
    }

    public static boolean isReady() {
        return STATE.get().available();
    }

    public static int revision() {
        return diagnosticRevision(STATE.get().revision());
    }

    public static String error() {
        return STATE.get().error();
    }

    public static boolean getBoolean(String key) {
        HookRuntimeConfigState state = STATE.get();
        RuntimeConfigDocument document = state.document();
        if (!state.available() || document == null) return ModuleSettings.defaultFor(key);
        GlobalFeatureConfig global = document.global();
        if (ModuleSettings.KEY_MASTER_ENABLE.equals(key)) return global.masterEnabled();
        if (ModuleSettings.KEY_DRY_RUN.equals(key)) return global.dryRun();
        if (ModuleSettings.KEY_VERBOSE_LOG.equals(key)) return global.verboseDiagnostics();
        Boolean value = global.legacyFeatures().get(key);
        return value != null ? value : ModuleSettings.defaultFor(key);
    }

    public static RuntimeConfigSnapshot runtimeSnapshot() {
        return STATE.get().snapshot();
    }

    public static HookRuntimeConfigState state() {
        return STATE.get();
    }

    static void setMirrorPollIntervalForTests(long intervalMs) {
        long bounded = Math.max(1L, intervalMs);
        synchronized (RETRY_LOCK) {
            sMirrorPollBaseDelayMs = bounded;
            sMirrorPollDelayMs = bounded;
        }
    }

    static boolean isMirrorPollingScheduledForTests() {
        synchronized (RETRY_LOCK) {
            return sMirrorPollFuture != null && !sMirrorPollFuture.isDone();
        }
    }

    static boolean isMirrorUnsupportedForTests() {
        return MIRROR_UNSUPPORTED.get();
    }

    static boolean isRemotePrefPushObservedForTests() {
        return REMOTE_PREF_PUSH_OBSERVED.get();
    }

    static long currentMirrorPollDelayForTests() {
        synchronized (RETRY_LOCK) {
            return sMirrorPollDelayMs;
        }
    }

    private static void onRemotePreferenceChanged(
            SharedPreferences preferences, String key) {
        if (preferences == null || SHUTDOWN.get()) return;
        if (key == null || ModuleSettings.KEY_RUNTIME_CONFIG_JSON.equals(key)) {
            REMOTE_PREF_PUSH_OBSERVED.set(true);
            cancelMirrorPoll();
        }
        HookRuntimeConfigState state = STATE.get();
        if (key == null
                || ModuleSettings.KEY_RUNTIME_CONFIG_JSON.equals(key)
                || !state.available()
                || "legacy_preferences".equals(state.source())) {
            requestReload(true);
        }
    }

    private static void requestReload(boolean resetBackoff) {
        if (SHUTDOWN.get() || sModule == null) return;
        if (resetBackoff) resetRetryBackoff();
        RELOAD_AGAIN.set(true);
        if (RELOAD_ENQUEUED.compareAndSet(false, true)) {
            ScheduledExecutorService executor = CONFIG_EXECUTOR;
            if (SHUTDOWN.get() || executor == null || executor.isShutdown()) {
                RELOAD_ENQUEUED.set(false);
                return;
            }
            try {
                executor.execute(HookConfig::drainReloadRequests);
            } catch (RejectedExecutionException ignored) {
                RELOAD_ENQUEUED.set(false);
            }
        }
    }

    private static void drainReloadRequests() {
        try {
            while (!SHUTDOWN.get() && RELOAD_AGAIN.getAndSet(false)) {
                reloadConfiguration();
            }
        } finally {
            RELOAD_ENQUEUED.set(false);
            if (!SHUTDOWN.get()) {
                if (RELOAD_AGAIN.get()) requestReload(false);
                if (STATE.get().available()) {
                    resetRetryBackoff();
                } else {
                    scheduleRetry();
                }
                scheduleMirrorPollIfNeeded(sMirrorPollBaseDelayMs);
            }
        }
    }

    private static void scheduleRetry() {
        if (SHUTDOWN.get() || sModule == null) return;
        synchronized (RETRY_LOCK) {
            if (SHUTDOWN.get() || (sRetryFuture != null && !sRetryFuture.isDone())) return;
            ScheduledExecutorService executor = CONFIG_EXECUTOR;
            if (executor == null || executor.isShutdown()) return;
            long delayMs = sRetryDelayMs;
            sRetryDelayMs = Math.min(MAX_RETRY_DELAY_MS, delayMs * 2L);
            try {
                sRetryFuture = executor.schedule(() -> {
                    synchronized (RETRY_LOCK) {
                        sRetryFuture = null;
                    }
                    requestReload(false);
                }, delayMs, TimeUnit.MILLISECONDS);
            } catch (RejectedExecutionException ignored) {
                sRetryFuture = null;
            }
        }
    }

    private static void resetRetryBackoff() {
        synchronized (RETRY_LOCK) {
            if (sRetryFuture != null) sRetryFuture.cancel(false);
            sRetryFuture = null;
            sRetryDelayMs = INITIAL_RETRY_DELAY_MS;
        }
    }

    private static void reloadConfiguration() {
        long started = SystemClock.elapsedRealtime();
        RuntimeConfigDocument preferredDocument = null;
        String preferredSource = "";
        Throwable preferencesError = null;
        try {
            SharedPreferences preferences = ensureRemotePreferences();
            if (preferences == null) {
                preferencesError = new IllegalStateException("remote_preferences_unavailable");
            } else if (preferences.contains(ModuleSettings.KEY_RUNTIME_CONFIG_JSON)) {
                String encoded = preferences.getString(
                        ModuleSettings.KEY_RUNTIME_CONFIG_JSON, null);
                preferredDocument = RUNTIME_CONFIG_CODEC.decode(encoded);
                preferredSource = "runtime_envelope";
            } else {
                preferredDocument = readLegacyDocument(preferences);
                preferredSource = "legacy_preferences";
            }
        } catch (Throwable t) {
            preferencesError = t;
        }

        if (SHUTDOWN.get()) return;

        if (preferredDocument != null) {
            RuntimeConfigDocument mirrorDocument =
                    readNewerMirrorDocument(preferredDocument.revision());
            if (SHUTDOWN.get()) return;
            if (mirrorDocument != null) {
                applyLoadedDocument(
                        mirrorDocument,
                        "remote_file_mirror",
                        SystemClock.elapsedRealtime() - started);
            } else {
                applyLoadedDocument(
                        preferredDocument,
                        preferredSource,
                        SystemClock.elapsedRealtime() - started);
            }
            return;
        }

        if (shouldPollRemoteMirror()) {
            RuntimeConfigDocument mirrorDocument = readNewerMirrorDocument(-1L);
            if (SHUTDOWN.get()) return;
            if (mirrorDocument != null) {
                applyLoadedDocument(
                        mirrorDocument,
                        "remote_file_mirror",
                        SystemClock.elapsedRealtime() - started);
                return;
            }
        }

        markUnavailable(errorText(preferencesError), SystemClock.elapsedRealtime() - started);
    }

    private static SharedPreferences ensureRemotePreferences() {
        RemotePreferencesConnection connection = sRemoteConnection;
        if (connection == null) throw new IllegalStateException("module_unavailable");
        return connection.ensureConnected();
    }

    private static void applyLoadedDocument(
            RuntimeConfigDocument document, String source, long latencyMs) {
        if (SHUTDOWN.get()) return;
        HookRuntimeConfigState next = HookRuntimeConfigState.available(
                document, source, SystemClock.elapsedRealtime());
        STATE.set(next);
        HookResidencyRuntime.updateConfig(next);
        HookDiagnostics.reportConfig(diagnosticRevision(document.revision()), source,
                ModuleApplication.REMOTE_CONFIG_GROUP, latencyMs, "");
    }

    private static boolean shouldPollRemoteMirror() {
        return !SHUTDOWN.get()
                && sModule != null
                && BridgeContract.PROCESS_SYSTEM_SERVER.equals(sProcessId)
                && !REMOTE_PREF_PUSH_OBSERVED.get()
                && !MIRROR_UNSUPPORTED.get();
    }

    private static void scheduleMirrorPollIfNeeded(long delayMs) {
        if (!shouldPollRemoteMirror()) return;
        synchronized (RETRY_LOCK) {
            if (!shouldPollRemoteMirror()
                    || (sMirrorPollFuture != null && !sMirrorPollFuture.isDone())) {
                return;
            }
            ScheduledExecutorService executor = CONFIG_EXECUTOR;
            if (executor == null || executor.isShutdown()) return;
            try {
                sMirrorPollFuture = executor.schedule(() -> {
                    synchronized (RETRY_LOCK) {
                        sMirrorPollFuture = null;
                    }
                    pollRemoteMirror();
                }, Math.max(1L, delayMs), TimeUnit.MILLISECONDS);
            } catch (RejectedExecutionException ignored) {
                sMirrorPollFuture = null;
            }
        }
    }

    private static void cancelMirrorPoll() {
        synchronized (RETRY_LOCK) {
            if (sMirrorPollFuture != null) sMirrorPollFuture.cancel(false);
            sMirrorPollFuture = null;
            sMirrorPollDelayMs = sMirrorPollBaseDelayMs;
            sTornMirrorFastRetryPending = false;
        }
    }

    private static long nextMirrorPollBackoffDelay() {
        synchronized (RETRY_LOCK) {
            long delay = sMirrorPollDelayMs;
            long maxDelay = Math.max(
                    sMirrorPollBaseDelayMs,
                    Math.min(MAX_MIRROR_POLL_DELAY_MS, sMirrorPollBaseDelayMs * 60L));
            sMirrorPollDelayMs = delay >= maxDelay / 2L ? maxDelay : Math.max(delay * 2L, 1L);
            return delay;
        }
    }

    private static void resetMirrorPollBackoff() {
        synchronized (RETRY_LOCK) {
            sMirrorPollDelayMs = sMirrorPollBaseDelayMs;
        }
    }

    private static void pollRemoteMirror() {
        if (!shouldPollRemoteMirror()) return;
        long started = SystemClock.elapsedRealtime();
        long nextDelayMs;
        try {
            XposedModule module = sModule;
            if (module == null || SHUTDOWN.get()) return;
            RemoteConfigMirror.ReaderBackend backend =
                    RemoteConfigMirror.ReaderBackend.forModule(module);
            List<RemoteConfigMirror.Descriptor> candidates =
                    RemoteConfigMirror.listCandidates(backend);
            HookRuntimeConfigState current = STATE.get();
            long baselineRevision = current.available() ? current.revision() : -1L;
            boolean sawUnreadableNewerCandidate = false;
            boolean appliedNewer = false;
            for (RemoteConfigMirror.Descriptor candidate : candidates) {
                if (SHUTDOWN.get()) return;
                if (candidate.revision <= baselineRevision) break;
                RuntimeConfigDocument decoded = RemoteConfigMirror.readDocument(
                        backend, candidate, RUNTIME_CONFIG_CODEC);
                if (decoded != null) {
                    sTornMirrorFastRetryPending = false;
                    resetMirrorPollBackoff();
                    applyLoadedDocument(
                            decoded,
                            "remote_file_mirror",
                            SystemClock.elapsedRealtime() - started);
                    sawUnreadableNewerCandidate = false;
                    appliedNewer = true;
                    break;
                }
                sawUnreadableNewerCandidate = true;
            }
            if (appliedNewer) {
                nextDelayMs = sMirrorPollBaseDelayMs;
            } else if (sawUnreadableNewerCandidate) {
                if (!sTornMirrorFastRetryPending) {
                    sTornMirrorFastRetryPending = true;
                    nextDelayMs = Math.min(TORN_MIRROR_RETRY_DELAY_MS, sMirrorPollBaseDelayMs);
                } else {
                    nextDelayMs = nextMirrorPollBackoffDelay();
                }
            } else {
                sTornMirrorFastRetryPending = false;
                nextDelayMs = nextMirrorPollBackoffDelay();
            }
        } catch (UnsupportedOperationException unsupported) {
            MIRROR_UNSUPPORTED.set(true);
            cancelMirrorPoll();
            return;
        } catch (Throwable ignored) {
            nextDelayMs = nextMirrorPollBackoffDelay();
        }
        scheduleMirrorPollIfNeeded(nextDelayMs);
    }

    private static RuntimeConfigDocument readNewerMirrorDocument(long baselineRevision) {
        XposedModule module = sModule;
        if (SHUTDOWN.get() || module == null || MIRROR_UNSUPPORTED.get()) return null;
        try {
            RemoteConfigMirror.ReaderBackend backend =
                    RemoteConfigMirror.ReaderBackend.forModule(module);
            List<RemoteConfigMirror.Descriptor> candidates =
                    RemoteConfigMirror.listCandidates(backend);
            for (RemoteConfigMirror.Descriptor candidate : candidates) {
                if (SHUTDOWN.get()) return null;
                if (candidate.revision <= baselineRevision) break;
                RuntimeConfigDocument decoded = RemoteConfigMirror.readDocument(
                        backend, candidate, RUNTIME_CONFIG_CODEC);
                if (decoded != null) return decoded;
            }
        } catch (UnsupportedOperationException unsupported) {
            MIRROR_UNSUPPORTED.set(true);
            cancelMirrorPoll();
        } catch (Throwable ignored) {
            // Remote file mirror is an optional fallback; keep RemotePreferences authoritative.
        }
        return null;
    }

    private static void markUnavailable(String error, long latencyMs) {
        if (SHUTDOWN.get()) return;
        HookRuntimeConfigState previous = STATE.get();
        String message = error == null ? "unknown" : error;
        HookRuntimeConfigState unavailable = HookRuntimeConfigState.unavailable(
                message, previous.lastGoodRevision(), SystemClock.elapsedRealtime());
        STATE.set(unavailable);
        HookResidencyRuntime.updateConfig(unavailable);
        HookDiagnostics.reportConfig(diagnosticRevision(unavailable.lastGoodRevision()),
                "remote_preferences", ModuleApplication.REMOTE_CONFIG_GROUP,
                latencyMs, message);
        Log.w(ModuleSettings.TAG, "remote config unavailable; fail-open: " + message);
    }

    private static void reportCurrentConfig() {
        HookRuntimeConfigState state = STATE.get();
        HookDiagnostics.forceReportConfig(diagnosticRevision(state.revision()), state.source(),
                ModuleApplication.REMOTE_CONFIG_GROUP, 0L,
                state.available() ? "" : state.error());
    }

    private static RuntimeConfigDocument readLegacyDocument(SharedPreferences preferences) {
        if (!preferences.contains(ModuleSettings.KEY_CONFIG_REVISION)) {
            throw new IllegalStateException("remote_preferences_not_initialized");
        }
        int revision = preferences.getInt(ModuleSettings.KEY_CONFIG_REVISION, -1);
        if (revision < 0) throw new IllegalStateException("invalid config revision");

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
                preferences.getString(
                        ModuleSettings.KEY_ACTIVE_PRESET,
                        ModuleSettings.PRESET_BALANCED),
                featureFlags);
        return new RuntimeConfigDocument(
                RuntimeConfigDocument.DOCUMENT_TYPE,
                RuntimeConfigDocument.CURRENT_SCHEMA_VERSION,
                revision,
                0L,
                global,
                ResidencyPolicyDocument.empty());
    }

    private static int diagnosticRevision(long revision) {
        if (revision < 0L) return -1;
        return revision > Integer.MAX_VALUE ? Integer.MAX_VALUE : (int) revision;
    }

    static Bundle processExtras() {
        Bundle extras = new Bundle();
        extras.putString(BridgeContract.EXTRA_PROCESS_ID, sProcessId);
        extras.putString(BridgeContract.EXTRA_PACKAGE, sPackageName);
        extras.putString(BridgeContract.EXTRA_PROCESS, sProcessName);
        return extras;
    }

    private static void ensureContext() {
        if (SHUTDOWN.get() || sResolver != null) return;
        try {
            Class<?> activityThread = Class.forName("android.app.ActivityThread");
            Method currentApplication = activityThread.getDeclaredMethod("currentApplication");
            currentApplication.setAccessible(true);
            Object application = currentApplication.invoke(null);
            if (application instanceof Context) {
                attach((Context) application);
                return;
            }
        } catch (Throwable ignored) {}
        try {
            Class<?> activityThread = Class.forName("android.app.ActivityThread");
            Method current = activityThread.getDeclaredMethod("currentActivityThread");
            current.setAccessible(true);
            Object thread = current.invoke(null);
            if (thread != null) {
                Method getSystemContext = activityThread.getDeclaredMethod("getSystemContext");
                getSystemContext.setAccessible(true);
                Object context = getSystemContext.invoke(thread);
                if (context instanceof Context) attach((Context) context);
            }
        } catch (Throwable ignored) {}
    }

    private static long safeElapsedRealtime() {
        try {
            return SystemClock.elapsedRealtime();
        } catch (Throwable ignored) {
            return 0L;
        }
    }

    private static String errorText(Throwable error) {
        if (error == null) return "unknown";
        String message = error.getMessage();
        return error.getClass().getSimpleName()
                + (message == null || message.isEmpty() ? "" : ":" + message);
    }
}
