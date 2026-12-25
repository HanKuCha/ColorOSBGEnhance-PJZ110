package com.frostwork.bgenhance;

import android.content.pm.ApplicationInfo;
import androidx.annotation.NonNull;
import com.frostwork.bgenhance.hooks.AlarmWakeHook;
import com.frostwork.bgenhance.hooks.CachedAppOptimizerHook;
import com.frostwork.bgenhance.hooks.DiagnosticsBridgeStartupHook;
import com.frostwork.bgenhance.hooks.HansActiveRecoveryHook;
import com.frostwork.bgenhance.hooks.HansExemptionHook;
import com.frostwork.bgenhance.hooks.HansFastFreezeHook;
import com.frostwork.bgenhance.hooks.HansFreezeHook;
import com.frostwork.bgenhance.hooks.HansRefreezeHook;
import com.frostwork.bgenhance.hooks.HansResourceHook;
import com.frostwork.bgenhance.hooks.HansTimingHook;
import com.frostwork.bgenhance.hooks.HansWakeHook;
import com.frostwork.bgenhance.hooks.NirvanaHook;
import com.frostwork.bgenhance.hooks.OguardForceStopHook;
import com.frostwork.bgenhance.hooks.OguardKillHook;
import com.frostwork.bgenhance.hooks.OsenseProcessKillHook;
import com.frostwork.bgenhance.hooks.athena.AthenaSourceContext;
import com.frostwork.bgenhance.hooks.athena.AthenaTerminalGate;
import io.github.libxposed.api.XposedInterface;
import io.github.libxposed.api.XposedModule;
import io.github.libxposed.api.XposedModuleInterface;
import java.lang.ref.WeakReference;
import java.lang.reflect.Executable;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/** Modern libxposed API 102 entry point with dual-ClassLoader system_server hot-reload support. */
public final class MainHook extends XposedModule {
    private static final String SYSTEM_PACKAGE = "android";
    private static final String SYSTEM_PROCESS = "system_server";
    private static final String ATHENA_PACKAGE = "com.oplus.athena";
    static final String STATE_TARGET_CLASS_LOADER = "target_class_loader";
    static final String STATE_ATHENA_CLASS_LOADER = "athena_class_loader";
    static final String STATE_ATHENA_SOURCE_DIR = "athena_source_dir";
    static final String STATE_ATHENA_SPLIT_DIRS = "athena_split_dirs";
    static final String STATE_ATHENA_DATA_DIR = "athena_data_dir";
    static final String STATE_ATHENA_PROFILE_JSON = "athena_profile_json";
    static final String ATHENA_LOADER_WATCHER_TARGET_ID = "athena_loader_watcher";
    private static final long HOT_RELOAD_SHUTDOWN_TIMEOUT_MS = 1_500L;

    private volatile String processName = "";
    private volatile boolean systemServer;
    private volatile ClassLoader systemClassLoader;
    private volatile ClassLoader athenaClassLoader;
    private volatile AthenaSourceContext athenaSourceContext;
    private volatile AthenaTerminalGate athenaGate;
    private volatile XposedInterface.HookHandle athenaWatcherHandle;
    private volatile boolean targetBootstrapped;
    private final Object athenaInstallLock = new Object();
    private final AtomicBoolean athenaBootstrapping = new AtomicBoolean();
    private final AtomicBoolean retiring = new AtomicBoolean();

    @Override
    public void onModuleLoaded(@NonNull XposedModuleInterface.ModuleLoadedParam param) {
        processName = param.getProcessName();
        systemServer = param.isSystemServer();
        if (!isManagedProcess(systemServer, processName)) {
            detachIfSupported();
            return;
        }
        initializeProcessRuntime(processName, false, 0);
    }

    @Override
    public void onSystemServerStarting(
            @NonNull XposedModuleInterface.SystemServerStartingParam param) {
        if (!systemServer || retiring.get()) return;
        ClassLoader loader = param.getClassLoader();
        systemClassLoader = loader;
        if (installSystemServerHooks(loader, false)) {
            targetBootstrapped = true;
        }
        attachAthenaInSystemServer(loader, null, null, null, false);
    }

    @Override
    public void onPackageReady(@NonNull XposedModuleInterface.PackageReadyParam param) {
        if (!systemServer || retiring.get()) return;
        if (!ATHENA_PACKAGE.equals(param.getPackageName())) return;
        ClassLoader loader = param.getClassLoader();
        AthenaSourceContext source = AthenaSourceContext.fromApplicationInfo(
                param.getApplicationInfo(), null);
        installAthenaInSystemServer(loader, source, false);
    }

    @Override
    public boolean onHotReloading(@NonNull XposedModuleInterface.HotReloadingParam param) {
        ClassLoader loader = systemClassLoader;
        if (!isManagedProcess(systemServer, processName)
                || !targetBootstrapped
                || loader == null) {
            return false;
        }
        if (!retiring.compareAndSet(false, true)) return false;

        if (!saveHotReloadState(param, loader)) {
            retiring.set(false);
            return false;
        }

        ModuleLog.i("hot reloading process=" + processName
                + " systemServer=" + systemServer
                + " athenaLoaded=" + (athenaClassLoader != null)
                + " handles=" + HookUtils.installedHookCount());

        // Trigger teardown across every hook and runtime before waiting so worker threads stop
        // in parallel within a shared bounded timeout.
        List<FeatureHook> retiredHooks = FeatureRegistry.shutdownAll();
        HookResidencyRuntime.shutdown();
        HookConfig.shutdown();
        HookDiagnostics.shutdown();

        if (!awaitShutdown(retiredHooks, HOT_RELOAD_SHUTDOWN_TIMEOUT_MS)) {
            ModuleLog.w("hot reload teardown timed out waiting for workers process="
                    + processName);
        }

        // Preserve installed HookHandles so onHotReloaded can replace them atomically.
        athenaWatcherHandle = null;
        HookUtils.shutdown();
        ModuleLog.initialize(null);
        return true;
    }

    @Override
    public void onHotReloaded(@NonNull XposedModuleInterface.HotReloadedParam param) {
        List<XposedInterface.HookHandle> oldHandles = param.getOldHookHandles();
        processName = param.getProcessName();
        systemServer = param.isSystemServer();
        if (!isManagedProcess(systemServer, processName)) {
            unhookAll(oldHandles);
            detachIfSupported();
            return;
        }

        initializeProcessRuntime(processName, true, oldHandles.size());
        ClassLoader loader = resolveHotReloadSystemClassLoader(
                param.getSavedInstanceState(), oldHandles);
        if (loader == null) {
            unhookAll(oldHandles);
            IllegalStateException error = new IllegalStateException(
                    "Target ClassLoader unavailable for hot reload process=" + processName);
            HookDiagnostics.reportProcess("BOOTSTRAP_FAILED", error);
            ModuleLog.e("hot reload failed: target ClassLoader unavailable", error);
            throw error;
        }

        systemClassLoader = loader;
        ClassLoader savedAthenaLoader = resolveHotReloadAthenaClassLoader(
                param.getSavedInstanceState(), oldHandles);
        AthenaSourceContext savedAthenaSource = resolveHotReloadAthenaSourceContext(
                param.getSavedInstanceState());

        HookUtils.HotReloadSession session = HookUtils.beginHotReload(oldHandles);
        try {
            installSystemServerHooks(loader, true);
            targetBootstrapped = true;
            attachAthenaInSystemServer(
                    loader, savedAthenaLoader, savedAthenaSource, param.getSavedInstanceState(),
                    false);
        } finally {
            int staleUnhooked = session.finish();
            if (staleUnhooked > 0) {
                ModuleLog.i("hot reload unhooked stale handles count=" + staleUnhooked);
            }
        }
    }

    private void initializeProcessRuntime(
            String targetProcessName,
            boolean hotReloaded,
            int oldHandleCount) {
        ModuleLog.initialize(this);
        HookUtils.initialize(this);
        HookConfig.initialize(this, SYSTEM_PACKAGE, targetProcessName);
        HookDiagnostics.reportProcess("ENTRY_LOADED", null);
        if (hotReloaded) {
            ModuleLog.i("modern module hot reloaded process=" + targetProcessName
                    + " systemServer=true"
                    + " api=" + getApiVersion()
                    + " oldHandles=" + oldHandleCount);
        } else {
            ModuleLog.i("modern module loaded process=" + targetProcessName
                    + " systemServer=true"
                    + " api=" + getApiVersion());
        }
    }

    private boolean installSystemServerHooks(ClassLoader loader, boolean rethrowOnFailure) {
        HookConfig.setProcess(SYSTEM_PACKAGE, SYSTEM_PROCESS);
        try {
            ModuleLog.i("installing system_server hooks");
            for (FeatureHook hook : systemServerHooks()) {
                FeatureRegistry.install(hook, loader);
            }
            HookConfig.ensureDiagnosticsContext();
            HookDiagnostics.reportProcess(
                    ModuleRuntimeStatus.featuresInstalled(BuildConfig.VERSION_CODE), null);
            return true;
        } catch (Throwable t) {
            HookDiagnostics.reportProcess("BOOTSTRAP_FAILED", t);
            ModuleLog.e("system_server bootstrap failed", t);
            if (rethrowOnFailure) rethrow(t);
            return false;
        }
    }

    private void attachAthenaInSystemServer(
            ClassLoader frameworkLoader,
            ClassLoader savedAthenaLoader,
            AthenaSourceContext savedAthenaSource,
            Object savedState,
            boolean rethrowOnFailure) {
        if (retiring.get()) return;
        ClassLoader resolvedLoader = savedAthenaLoader;
        AthenaSourceContext resolvedSource = savedAthenaSource;

        LoadedAthenaInfo probed = null;
        if (resolvedLoader == null || resolvedSource == null) {
            probed = probeLoadedAthenaInSystemServer();
        }
        if (resolvedLoader == null && probed != null) {
            resolvedLoader = probed.classLoader;
        }
        if (resolvedSource == null && probed != null && probed.applicationInfo != null) {
            resolvedSource = AthenaSourceContext.fromApplicationInfo(
                    probed.applicationInfo, savedProfileJsonFromState(savedState));
        }

        if (resolvedLoader != null) {
            installAthenaInSystemServer(resolvedLoader, resolvedSource, rethrowOnFailure);
            return;
        }
        installAthenaLoaderWatcher(frameworkLoader);
    }

    private void installAthenaInSystemServer(
            ClassLoader loader,
            AthenaSourceContext sourceContext,
            boolean rethrowOnFailure) {
        if (loader == null || retiring.get()) return;
        synchronized (athenaInstallLock) {
            if (retiring.get()) return;
            if (athenaGate != null && athenaClassLoader == loader) {
                clearAthenaWatcher();
                return;
            }
            if (!athenaBootstrapping.compareAndSet(false, true)) return;
            try {
                athenaClassLoader = loader;
                athenaSourceContext = sourceContext;
                AthenaTerminalGate gate = new AthenaTerminalGate(sourceContext);
                athenaGate = gate;
                ModuleLog.i("installing Athena hooks inside system_server");
                for (FeatureHook hook : gate.targetHooks()) {
                    FeatureRegistry.install(hook, loader);
                }
                clearAthenaWatcher();
                HookConfig.ensureDiagnosticsContext();
                HookDiagnostics.reportProcess(
                        ModuleRuntimeStatus.featuresInstalled(BuildConfig.VERSION_CODE), null);
            } catch (Throwable t) {
                HookDiagnostics.reportProcess("BOOTSTRAP_FAILED", t);
                ModuleLog.e("Athena in-system_server bootstrap failed", t);
                if (rethrowOnFailure) rethrow(t);
            } finally {
                athenaBootstrapping.set(false);
            }
        }
    }

    private void installAthenaLoaderWatcher(ClassLoader frameworkLoader) {
        synchronized (athenaInstallLock) {
            if (retiring.get() || athenaGate != null || athenaWatcherHandle != null) return;
            try {
                Class<?> loadedApkClass = Class.forName(
                        "android.app.LoadedApk", false, frameworkLoader);
                Method getClassLoader = loadedApkClass.getDeclaredMethod("getClassLoader");
                athenaWatcherHandle = HookUtils.hookMethodTracked(
                        ATHENA_LOADER_WATCHER_TARGET_ID,
                        getClassLoader,
                        this::interceptLoadedApkGetClassLoader);
                ModuleLog.i("installed one-shot Athena LoadedApk watcher inside system_server");
            } catch (Throwable t) {
                ModuleLog.w("Athena LoadedApk watcher unavailable: " + t);
            }
        }
    }

    private Object interceptLoadedApkGetClassLoader(XposedInterface.Chain chain)
            throws Throwable {
        Object result = chain.proceed();
        if (retiring.get() || athenaGate != null || athenaBootstrapping.get()) return result;
        if (!(result instanceof ClassLoader)) return result;
        Object loadedApk = chain.getThisObject();
        if (loadedApk == null) return result;
        if (!ATHENA_PACKAGE.equals(readLoadedApkPackageName(loadedApk))) return result;
        ApplicationInfo appInfo = readLoadedApkApplicationInfo(loadedApk);
        installAthenaInSystemServer(
                (ClassLoader) result,
                AthenaSourceContext.fromApplicationInfo(appInfo, null),
                false);
        return result;
    }

    private void clearAthenaWatcher() {
        XposedInterface.HookHandle handle = athenaWatcherHandle;
        athenaWatcherHandle = null;
        if (handle != null) {
            HookUtils.unhookTrackedHandle(handle);
        }
    }

    private boolean saveHotReloadState(
            XposedModuleInterface.HotReloadingParam param, ClassLoader loader) {
        HashMap<String, Object> athenaMetadata = buildAthenaSavedMetadata();
        HashMap<String, Object> state = new HashMap<>(athenaMetadata.size() + 2);
        state.put(STATE_TARGET_CLASS_LOADER, loader);
        ClassLoader athenaLoader = athenaClassLoader;
        if (athenaLoader != null) {
            state.put(STATE_ATHENA_CLASS_LOADER, athenaLoader);
        }
        state.putAll(athenaMetadata);
        try {
            param.setSavedInstanceState(state);
            return true;
        } catch (IllegalArgumentException rejected) {
            if (HookUtils.installedHookCount() > 0) {
                ModuleLog.w("savedInstanceState rejected ClassLoader; "
                        + "falling back to hook handle recovery: " + rejected);
                try {
                    param.setSavedInstanceState(
                            athenaMetadata.isEmpty() ? null : athenaMetadata);
                } catch (Throwable ignored) {
                    try {
                        param.setSavedInstanceState(null);
                    } catch (Throwable ignoredFallback) {}
                }
                return true;
            }
            ModuleLog.w("hot reload rejected: cannot transfer target ClassLoader: " + rejected);
            return false;
        }
    }

    private HashMap<String, Object> buildAthenaSavedMetadata() {
        HashMap<String, Object> out = new HashMap<>(4);
        AthenaSourceContext source = athenaSourceContext;
        if (source != null) {
            String sourceDir = source.sourceDirOrNull();
            if (sourceDir != null) out.put(STATE_ATHENA_SOURCE_DIR, sourceDir);
            String[] splits = source.splitSourceDirsOrNull();
            if (splits != null) out.put(STATE_ATHENA_SPLIT_DIRS, splits);
            String dataDir = source.cacheDataDirOrNull();
            if (dataDir != null) out.put(STATE_ATHENA_DATA_DIR, dataDir);
        }
        AthenaTerminalGate gate = athenaGate;
        String profileJson = gate == null ? null : gate.resolvedProfileJson();
        if (profileJson == null && source != null) {
            profileJson = source.savedProfileJson();
        }
        if (profileJson != null && !profileJson.isEmpty()) {
            out.put(STATE_ATHENA_PROFILE_JSON, profileJson);
        }
        return out;
    }

    private void detachIfSupported() {
        if (getApiVersion() >= XposedInterface.API_102) {
            detach();
        }
    }

    private static boolean isManagedProcess(boolean isSystemServer, String targetProcessName) {
        return isSystemServer;
    }

    static ClassLoader resolveHotReloadSystemClassLoader(
            Object savedState,
            List<XposedInterface.HookHandle> oldHandles) {
        ClassLoader fromState = classLoaderFromSavedState(savedState, STATE_TARGET_CLASS_LOADER);
        if (fromState != null) return fromState;
        return classLoaderFromHandles(oldHandles, false);
    }

    static ClassLoader resolveHotReloadAthenaClassLoader(
            Object savedState,
            List<XposedInterface.HookHandle> oldHandles) {
        ClassLoader fromState = classLoaderFromSavedState(savedState, STATE_ATHENA_CLASS_LOADER);
        if (fromState != null) return fromState;
        return classLoaderFromHandles(oldHandles, true);
    }

    private static ClassLoader classLoaderFromSavedState(Object savedState, String key) {
        if (STATE_TARGET_CLASS_LOADER.equals(key) && savedState instanceof ClassLoader) {
            return (ClassLoader) savedState;
        }
        if (savedState instanceof Map<?, ?>) {
            Object value = ((Map<?, ?>) savedState).get(key);
            if (value instanceof ClassLoader) return (ClassLoader) value;
        }
        return null;
    }

    private static ClassLoader classLoaderFromHandles(
            List<XposedInterface.HookHandle> oldHandles, boolean wantAthena) {
        if (oldHandles == null) return null;
        ClassLoader boot = Object.class.getClassLoader();
        ClassLoader fallback = null;
        for (XposedInterface.HookHandle handle : oldHandles) {
            if (handle == null) continue;
            if (isAthenaHandle(handle) != wantAthena) continue;
            try {
                Executable executable = handle.getExecutable();
                if (executable == null) continue;
                Class<?> declaring = executable.getDeclaringClass();
                if (declaring == null) continue;
                ClassLoader loader = declaring.getClassLoader();
                if (loader == null) continue;
                if (loader != boot) return loader;
                if (fallback == null) fallback = loader;
            } catch (Throwable ignored) {
                // Continue inspecting remaining handles.
            }
        }
        return fallback;
    }

    static boolean isAthenaHandle(XposedInterface.HookHandle handle) {
        if (handle == null) return false;
        try {
            String id = handle.getId();
            if (id == null || id.isEmpty()) return false;
            int sep = id.indexOf(':');
            String targetId = sep > 0 ? id.substring(0, sep) : id;
            return HookTargetIds.isAthenaTarget(targetId);
        } catch (Throwable ignored) {
            return false;
        }
    }

    static AthenaSourceContext resolveHotReloadAthenaSourceContext(Object savedState) {
        String sourceDir = null;
        String[] splitDirs = null;
        String dataDir = null;
        String profileJson = savedProfileJsonFromState(savedState);
        if (savedState instanceof Map<?, ?>) {
            Map<?, ?> map = (Map<?, ?>) savedState;
            Object rawSource = map.get(STATE_ATHENA_SOURCE_DIR);
            if (rawSource instanceof String) sourceDir = (String) rawSource;
            Object rawSplits = map.get(STATE_ATHENA_SPLIT_DIRS);
            if (rawSplits instanceof String[]) splitDirs = ((String[]) rawSplits).clone();
            Object rawData = map.get(STATE_ATHENA_DATA_DIR);
            if (rawData instanceof String) dataDir = (String) rawData;
        }
        return AthenaSourceContext.fromPaths(sourceDir, splitDirs, dataDir, profileJson);
    }

    private static String savedProfileJsonFromState(Object savedState) {
        if (!(savedState instanceof Map<?, ?>)) return null;
        Object rawJson = ((Map<?, ?>) savedState).get(STATE_ATHENA_PROFILE_JSON);
        return rawJson instanceof String ? (String) rawJson : null;
    }

    private static LoadedAthenaInfo probeLoadedAthenaInSystemServer() {
        try {
            Class<?> activityThreadClass = Class.forName("android.app.ActivityThread");
            Method currentActivityThread =
                    activityThreadClass.getDeclaredMethod("currentActivityThread");
            currentActivityThread.setAccessible(true);
            Object thread = currentActivityThread.invoke(null);
            if (thread == null) return null;
            Field packagesField = findField(activityThreadClass, "mPackages");
            if (packagesField == null) return null;
            Object rawMap = packagesField.get(thread);
            if (!(rawMap instanceof Map<?, ?>)) return null;
            Object ref = ((Map<?, ?>) rawMap).get(ATHENA_PACKAGE);
            Object loadedApk = ref instanceof WeakReference<?>
                    ? ((WeakReference<?>) ref).get()
                    : ref;
            if (loadedApk == null) return null;
            ClassLoader loader = readLoadedApkExistingClassLoader(loadedApk);
            if (loader == null) return null;
            ApplicationInfo appInfo = readLoadedApkApplicationInfo(loadedApk);
            return new LoadedAthenaInfo(loader, appInfo);
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static ClassLoader readLoadedApkExistingClassLoader(Object loadedApk) {
        try {
            Field classLoaderField = findField(loadedApk.getClass(), "mClassLoader");
            if (classLoaderField != null) {
                Object value = classLoaderField.get(loadedApk);
                if (value instanceof ClassLoader) return (ClassLoader) value;
            }
        } catch (Throwable ignored) {}
        return null;
    }

    private static String readLoadedApkPackageName(Object loadedApk) {
        try {
            Field pkgField = findField(loadedApk.getClass(), "mPackageName");
            if (pkgField != null) {
                Object value = pkgField.get(loadedApk);
                if (value instanceof String) return (String) value;
            }
            Method getter = loadedApk.getClass().getDeclaredMethod("getPackageName");
            getter.setAccessible(true);
            Object value = getter.invoke(loadedApk);
            return value instanceof String ? (String) value : null;
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static ApplicationInfo readLoadedApkApplicationInfo(Object loadedApk) {
        try {
            Field infoField = findField(loadedApk.getClass(), "mApplicationInfo");
            if (infoField != null) {
                Object value = infoField.get(loadedApk);
                if (value instanceof ApplicationInfo) return (ApplicationInfo) value;
            }
            Method getter = loadedApk.getClass().getDeclaredMethod("getApplicationInfo");
            getter.setAccessible(true);
            Object value = getter.invoke(loadedApk);
            return value instanceof ApplicationInfo ? (ApplicationInfo) value : null;
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static Field findField(Class<?> type, String name) {
        Class<?> current = type;
        while (current != null) {
            try {
                Field field = current.getDeclaredField(name);
                field.setAccessible(true);
                return field;
            } catch (NoSuchFieldException ignored) {
                current = current.getSuperclass();
            }
        }
        return null;
    }

    private static final class LoadedAthenaInfo {
        final ClassLoader classLoader;
        final ApplicationInfo applicationInfo;

        LoadedAthenaInfo(ClassLoader classLoader, ApplicationInfo applicationInfo) {
            this.classLoader = classLoader;
            this.applicationInfo = applicationInfo;
        }
    }

    private static boolean awaitShutdown(List<FeatureHook> retiredHooks, long timeoutMs) {
        long deadlineNanos = System.nanoTime()
                + TimeUnit.MILLISECONDS.toNanos(Math.max(0L, timeoutMs));
        boolean hooksStopped = FeatureRegistry.awaitShutdownAll(
                retiredHooks, remainingMs(deadlineNanos));
        boolean residencyStopped = HookResidencyRuntime.awaitShutdown(remainingMs(deadlineNanos));
        boolean configStopped = HookConfig.awaitShutdown(remainingMs(deadlineNanos));
        boolean diagnosticsStopped = HookDiagnostics.awaitShutdown(remainingMs(deadlineNanos));
        return hooksStopped && residencyStopped && configStopped && diagnosticsStopped;
    }

    private static long remainingMs(long deadlineNanos) {
        return Math.max(0L, TimeUnit.NANOSECONDS.toMillis(deadlineNanos - System.nanoTime()));
    }

    private static void unhookAll(List<XposedInterface.HookHandle> handles) {
        if (handles == null) return;
        for (XposedInterface.HookHandle handle : handles) {
            if (handle == null) continue;
            try {
                handle.unhook();
            } catch (Throwable ignored) {}
        }
    }

    private static void rethrow(Throwable error) {
        if (error instanceof RuntimeException) throw (RuntimeException) error;
        if (error instanceof Error) throw (Error) error;
        throw new IllegalStateException("Hot reload bootstrap failed", error);
    }

    static List<FeatureHook> systemServerHooks() {
        return Collections.unmodifiableList(Arrays.asList(
                new DiagnosticsBridgeStartupHook(),
                new OguardKillHook(),
                new OguardForceStopHook(),
                new NirvanaHook(),
                new OsenseProcessKillHook(),
                new HansFreezeHook(),
                new HansFastFreezeHook(),
                new CachedAppOptimizerHook(),
                new HansWakeHook(),
                new AlarmWakeHook(),
                new HansResourceHook(),
                HansTimingHook.rToM(),
                new HansRefreezeHook(),
                HansExemptionHook.lcdOn(),
                new HansActiveRecoveryHook()));
    }

    static List<FeatureHook> athenaHooks() {
        return AthenaTerminalGate.featureHooks();
    }
}
