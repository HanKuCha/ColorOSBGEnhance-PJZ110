package com.frostwork.bgenhance;

import android.app.Application;
import android.content.Context;
import android.content.SharedPreferences;
import android.util.Log;
import androidx.annotation.NonNull;
import com.frostwork.bgenhance.residency.config.GlobalFeatureConfig;
import com.frostwork.bgenhance.residency.config.RuntimeConfigCodec;
import com.frostwork.bgenhance.residency.config.RuntimeConfigDocument;
import com.frostwork.bgenhance.diagnostics.DiagnosticsBootId;
import com.frostwork.bgenhance.diagnostics.DiagnosticsRetentionPolicy;
import com.frostwork.bgenhance.diagnostics.ResidencyDiagnosticsBackend;
import com.google.android.material.color.DynamicColors;
import io.github.libxposed.service.XposedService;
import io.github.libxposed.service.XposedServiceHelper;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.CopyOnWriteArraySet;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

/** Owns the modern Xposed service connection and mirrors local UI settings to RemotePreferences. */
public final class ModuleApplication extends Application
        implements XposedServiceHelper.OnServiceListener,
        SharedPreferences.OnSharedPreferenceChangeListener {

    public static final String REMOTE_CONFIG_GROUP = "config";

    private static final ScheduledExecutorService SYNC_EXECUTOR =
            Executors.newSingleThreadScheduledExecutor(runnable -> {
        Thread thread = new Thread(runnable, "BgEnhanceRemoteConfig");
        thread.setDaemon(true);
        return thread;
    });
    private static final AtomicBoolean SYNC_RUNNING = new AtomicBoolean();
    private static final AtomicBoolean SYNC_AGAIN = new AtomicBoolean();
    private static final Object SYNC_SCHEDULE_LOCK = new Object();
    private static ScheduledFuture<?> sScheduledSync;
    private static long sScheduledSyncDelayMs = Long.MAX_VALUE;
    private static volatile boolean sMirrorRetryNeeded;
    private static final RuntimeConfigCodec RUNTIME_CONFIG_CODEC = new RuntimeConfigCodec();
    private static final CopyOnWriteArraySet<StateListener> STATE_LISTENERS =
            new CopyOnWriteArraySet<>();
    private static final Object SERVICE_LOCK = new Object();
    private static final Object DIAGNOSTICS_LOCK = new Object();
    private static final AtomicLong DIAGNOSTICS_EPOCH = new AtomicLong(-1L);

    private static volatile XposedService sService;
    private static long sServiceGeneration;
    private static String sLastMirroredFile = "";
    private static long sLastMirroredGeneration = -1L;
    private static volatile int sServiceApi = -1;
    private static volatile int sSyncedRevision = -1;
    private static volatile String sSyncError = "service_not_connected";
    private static volatile ResidencyDiagnosticsBackend sDiagnosticsBackend;
    private static volatile String sDiagnosticsBootId = "";
    private static final long PROCESS_START_ELAPSED_MS = android.os.SystemClock.elapsedRealtime();

    @Override
    public void onCreate() {
        super.onCreate();
        DynamicColors.applyToActivitiesIfAvailable(this);
        initializeDiagnostics(this);
        ModuleSettings.ensureDefaults(this);
        ModuleSettings.prefs(this).registerOnSharedPreferenceChangeListener(this);
        XposedServiceHelper.registerListener(this);
    }

    public static long processElapsedMillis() {
        return Math.max(0L, android.os.SystemClock.elapsedRealtime() - PROCESS_START_ELAPSED_MS);
    }

    public interface StateListener {
        void onStateChanged();
    }

    public static void addStateListener(StateListener listener) {
        if (listener != null) STATE_LISTENERS.add(listener);
    }

    public static void removeStateListener(StateListener listener) {
        if (listener != null) STATE_LISTENERS.remove(listener);
    }

    private static void notifyStateChanged() {
        for (StateListener listener : STATE_LISTENERS) {
            try {
                listener.onStateChanged();
            } catch (Throwable ignored) {}
        }
    }

    @Override
    public void onServiceBind(@NonNull XposedService service) {
        final long generation;
        synchronized (SERVICE_LOCK) {
            sService = service;
            generation = ++sServiceGeneration;
            sServiceApi = -1;
            sSyncedRevision = -1;
            sSyncError = "";
        }
        int apiVersion;
        String error;
        try {
            apiVersion = service.getApiVersion();
            error = "";
        } catch (Throwable t) {
            apiVersion = -1;
            error = errorText(t);
        }
        synchronized (SERVICE_LOCK) {
            if (!isCurrentServiceLocked(service, generation)) return;
            sServiceApi = apiVersion;
            sSyncError = error;
        }
        notifyStateChanged();
        requestConfigSync();
    }

    @Override
    public void onServiceDied(@NonNull XposedService service) {
        boolean changed = false;
        synchronized (SERVICE_LOCK) {
            if (sService != service) return;
            sService = null;
            sServiceGeneration++;
            sServiceApi = -1;
            sSyncedRevision = -1;
            sSyncError = "service_disconnected";
            changed = true;
        }
        if (changed) notifyStateChanged();
    }

    @Override
    public void onSharedPreferenceChanged(SharedPreferences sharedPreferences, String key) {
        if (key == null || ModuleSettings.KEY_CONFIG_REVISION.equals(key)
                || ModuleSettings.KEY_CONFIG_UPDATED_AT.equals(key)
                || ModuleSettings.KEY_RESIDENCY_POLICY_JSON.equals(key)
                || ModuleSettings.KEY_ACTIVE_PRESET.equals(key)
                || ModuleSettings.defaults().containsKey(key)) {
            requestConfigSync();
        }
    }

    public static void requestConfigSync(Context context) {
        if (context == null) return;
        Context application = context.getApplicationContext();
        if (application instanceof ModuleApplication) {
            ((ModuleApplication) application).requestConfigSync();
        }
    }

    public static boolean isServiceConnected() {
        return sService != null;
    }

    public static int serviceApiVersion() {
        return sServiceApi;
    }

    public static int syncedRevision() {
        return sSyncedRevision;
    }

    public static String syncError() {
        return sSyncError;
    }

    public static boolean hasConfigSyncError() {
        return isServiceConnected() && sSyncError != null && !sSyncError.isEmpty();
    }

    public static boolean isConfigSynced(Context context) {
        return isServiceConnected()
                && !hasConfigSyncError()
                && sSyncedRevision >= ModuleSettings.getConfigRevision(context);
    }

    /** Returns the process-wide diagnostics backend, creating it at most once. */
    public static ResidencyDiagnosticsBackend initializeDiagnostics(Context context) {
        if (context == null) throw new IllegalArgumentException("diagnostics context required");
        ResidencyDiagnosticsBackend current = sDiagnosticsBackend;
        synchronized (DIAGNOSTICS_LOCK) {
            current = sDiagnosticsBackend;
            if (current == null) {
                Context application = context.getApplicationContext();
                if (application == null) application = context;
                String bootId = DiagnosticsBootId.readCurrent();
                current = ResidencyDiagnosticsBackend.open(
                        application, DiagnosticsRetentionPolicy.defaults(), bootId);
                sDiagnosticsBootId = bootId;
                sDiagnosticsBackend = current;
                current.currentEpochAsync().whenComplete((epoch, error) -> {
                    if (error == null && epoch != null && epoch >= 0L) {
                        DIAGNOSTICS_EPOCH.set(epoch);
                    } else {
                        DIAGNOSTICS_EPOCH.set(-1L);
                        if (error != null) {
                            Log.w(ModuleSettings.TAG,
                                    "diagnostics epoch initialization failed", error);
                        }
                    }
                });
            }
            return current;
        }
    }

    public static ResidencyDiagnosticsBackend diagnosticsBackend() {
        return sDiagnosticsBackend;
    }

    public static String diagnosticsBootId() {
        return sDiagnosticsBootId;
    }

    public static long diagnosticsEpoch() {
        return DIAGNOSTICS_EPOCH.get();
    }

    public static long diagnosticsEpochCutoffElapsedNanos() {
        ResidencyDiagnosticsBackend backend = sDiagnosticsBackend;
        return backend == null ? -1L : backend.admissionEpochCutoffElapsedNanos();
    }

    public static void publishDiagnosticsEpoch(long epoch) {
        if (epoch >= 0L) DIAGNOSTICS_EPOCH.set(epoch);
    }

    private void requestConfigSync() {
        SYNC_AGAIN.set(true);
        scheduleConfigSync(0L);
    }

    private void scheduleConfigSync(long delayMs) {
        long boundedDelay = Math.max(0L, delayMs);
        synchronized (SYNC_SCHEDULE_LOCK) {
            if (SYNC_RUNNING.get()) {
                if (boundedDelay == 0L) SYNC_AGAIN.set(true);
                return;
            }
            if (sScheduledSync != null && !sScheduledSync.isDone()) {
                if (sScheduledSyncDelayMs <= boundedDelay) return;
                sScheduledSync.cancel(false);
            }
            sScheduledSyncDelayMs = boundedDelay;
            sScheduledSync = SYNC_EXECUTOR.schedule(() -> {
                synchronized (SYNC_SCHEDULE_LOCK) {
                    sScheduledSync = null;
                    sScheduledSyncDelayMs = Long.MAX_VALUE;
                    if (!SYNC_RUNNING.compareAndSet(false, true)) return;
                }
                try {
                    do {
                        SYNC_AGAIN.set(false);
                        syncConfigNow();
                    } while (SYNC_AGAIN.getAndSet(false));
                } finally {
                    SYNC_RUNNING.set(false);
                    if (SYNC_AGAIN.get()) {
                        scheduleConfigSync(0L);
                    } else if (shouldRetryConfigSync(
                            sService != null,
                            sSyncedRevision,
                            ModuleSettings.getConfigRevision(this),
                            sSyncError,
                            sMirrorRetryNeeded)) {
                        scheduleConfigSync(5_000L);
                    }
                }
            }, boundedDelay, TimeUnit.MILLISECONDS);
        }
    }

    private void syncConfigNow() {
        ServiceSession session = currentServiceSession();
        XposedService service = session.service;
        if (service == null) {
            synchronized (SERVICE_LOCK) {
                if (isCurrentServiceLocked(null, session.generation)) {
                    sSyncError = "service_not_connected";
                }
            }
            return;
        }
        ModuleSettings.ensureDefaults(this);
        RuntimeConfigDocument document;
        String encoded;
        try {
            document = ModuleSettings.getRuntimeConfig(this);
            encoded = RUNTIME_CONFIG_CODEC.encode(document);
            int revision = Math.toIntExact(document.revision());
            GlobalFeatureConfig global = document.global();
            SharedPreferences remote = service.getRemotePreferences(REMOTE_CONFIG_GROUP);
            SharedPreferences.Editor editor = remote.edit();
            for (Map.Entry<String, Boolean> entry : ModuleSettings.defaults().entrySet()) {
                String key = entry.getKey();
                boolean value;
                if (ModuleSettings.KEY_MASTER_ENABLE.equals(key)) {
                    value = global.masterEnabled();
                } else if (ModuleSettings.KEY_DRY_RUN.equals(key)) {
                    value = global.dryRun();
                } else if (ModuleSettings.KEY_VERBOSE_LOG.equals(key)) {
                    value = global.verboseDiagnostics();
                } else {
                    value = global.legacyFeatures().getOrDefault(key, entry.getValue());
                }
                editor.putBoolean(key, value);
            }
            editor.putString(ModuleSettings.KEY_ACTIVE_PRESET, global.activePreset());
            editor.putInt(ModuleSettings.KEY_CONFIG_REVISION, revision);
            editor.putString(ModuleSettings.KEY_RUNTIME_CONFIG_JSON, encoded);
            if (!editor.commit()) throw new IllegalStateException("remote preferences commit failed");

            String published = remote.getString(ModuleSettings.KEY_RUNTIME_CONFIG_JSON, null);
            RuntimeConfigDocument verified = RUNTIME_CONFIG_CODEC.decode(published);
            if (verified.revision() != document.revision()
                    || !encoded.equals(RUNTIME_CONFIG_CODEC.encode(verified))) {
                throw new IllegalStateException("remote runtime configuration verification failed");
            }
            mirrorConfigBestEffort(service, session.generation, document, encoded);
            synchronized (SERVICE_LOCK) {
                if (!isCurrentServiceLocked(service, session.generation)) return;
                sSyncedRevision = revision;
                sSyncError = "";
            }
            notifyStateChanged();
        } catch (Throwable t) {
            String error = errorText(t);
            synchronized (SERVICE_LOCK) {
                if (!isCurrentServiceLocked(service, session.generation)) return;
                sSyncError = error;
            }
            notifyStateChanged();
            Log.w(ModuleSettings.TAG, "remote config sync failed", t);
        }
    }

    private static void mirrorConfigBestEffort(
            XposedService service,
            long serviceGeneration,
            RuntimeConfigDocument document,
            String encoded) {
        String previous = sLastMirroredGeneration == serviceGeneration
                ? sLastMirroredFile : "";
        MirrorPublishResult result = publishMirrorWithStatus(
                RemoteConfigMirror.WriterBackend.forService(service),
                document,
                encoded,
                previous);
        if (result.outcome == MirrorOutcome.PUBLISHED) {
            sLastMirroredGeneration = serviceGeneration;
            sLastMirroredFile = result.fileName;
            sMirrorRetryNeeded = false;
        } else if (result.outcome == MirrorOutcome.UNSUPPORTED) {
            sMirrorRetryNeeded = false;
        } else {
            if (sLastMirroredGeneration == serviceGeneration) {
                sLastMirroredFile = "";
            }
            sMirrorRetryNeeded = true;
        }
    }

    static String publishMirrorBestEffort(
            RemoteConfigMirror.WriterBackend backend,
            RuntimeConfigDocument document,
            String encoded,
            String lastMirroredFile) {
        MirrorPublishResult result = publishMirrorWithStatus(
                backend, document, encoded, lastMirroredFile);
        return result.outcome == MirrorOutcome.PUBLISHED ? result.fileName : "";
    }

    static MirrorPublishResult publishMirrorWithStatus(
            RemoteConfigMirror.WriterBackend backend,
            RuntimeConfigDocument document,
            String encoded,
            String lastMirroredFile) {
        try {
            String expectedName = RemoteConfigMirror.fileNameFor(
                    document.revision(), encoded);
            if (expectedName.equals(lastMirroredFile)) {
                return new MirrorPublishResult(MirrorOutcome.PUBLISHED, expectedName);
            }
            String published = RemoteConfigMirror.publish(backend, document, encoded);
            return published.isEmpty()
                    ? new MirrorPublishResult(MirrorOutcome.FAILED, "")
                    : new MirrorPublishResult(MirrorOutcome.PUBLISHED, published);
        } catch (UnsupportedOperationException unsupported) {
            return new MirrorPublishResult(MirrorOutcome.UNSUPPORTED, "");
        } catch (Throwable t) {
            Log.w(ModuleSettings.TAG, "remote config file mirror failed", t);
            return new MirrorPublishResult(MirrorOutcome.FAILED, "");
        }
    }

    enum MirrorOutcome {
        PUBLISHED,
        UNSUPPORTED,
        FAILED
    }

    static final class MirrorPublishResult {
        final MirrorOutcome outcome;
        final String fileName;

        MirrorPublishResult(MirrorOutcome outcome, String fileName) {
            this.outcome = outcome;
            this.fileName = fileName;
        }
    }

    private static ServiceSession currentServiceSession() {
        synchronized (SERVICE_LOCK) {
            return new ServiceSession(sService, sServiceGeneration);
        }
    }

    private static boolean isCurrentServiceLocked(
            XposedService service, long generation) {
        return sService == service && sServiceGeneration == generation;
    }

    private static String errorText(Throwable error) {
        if (error == null) return "unknown";
        String message = error.getMessage();
        return error.getClass().getSimpleName()
                + (message == null || message.isEmpty() ? "" : ":" + message);
    }

    static boolean shouldRetryConfigSync(
            boolean serviceConnected,
            int syncedRevision,
            int localRevision,
            String syncError) {
        return shouldRetryConfigSync(
                serviceConnected, syncedRevision, localRevision, syncError, false);
    }

    static boolean shouldRetryConfigSync(
            boolean serviceConnected,
            int syncedRevision,
            int localRevision,
            String syncError,
            boolean mirrorRetryNeeded) {
        return serviceConnected
                && (syncedRevision < localRevision
                        || mirrorRetryNeeded
                        || syncError != null && !syncError.isEmpty());
    }

    private static final class ServiceSession {
        final XposedService service;
        final long generation;

        ServiceSession(XposedService service, long generation) {
            this.service = service;
            this.generation = generation;
        }
    }
}
