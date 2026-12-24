package com.frostwork.bgenhance;

import android.content.Context;
import androidx.annotation.NonNull;
import com.frostwork.bgenhance.hooks.AlarmWakeHook;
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
import com.frostwork.bgenhance.hooks.athena.AthenaTerminalGate;
import io.github.libxposed.api.XposedInterface;
import io.github.libxposed.api.XposedModule;
import io.github.libxposed.api.XposedModuleInterface;
import java.lang.reflect.Executable;
import java.lang.reflect.Method;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/** Modern libxposed API 102 entry point with hot-reload lifecycle support. */
public final class MainHook extends XposedModule {
    private static final String SYSTEM_PACKAGE = "android";
    private static final String SYSTEM_PROCESS = "system_server";
    private static final String ATHENA_PACKAGE = "com.oplus.athena";
    static final String STATE_TARGET_CLASS_LOADER = "target_class_loader";
    private static final long HOT_RELOAD_SHUTDOWN_TIMEOUT_MS = 1_500L;

    private volatile String processName = "";
    private volatile boolean systemServer;
    private volatile ClassLoader targetClassLoader;
    private volatile boolean targetBootstrapped;
    private final AtomicBoolean retiring = new AtomicBoolean();

    @Override
    public void onModuleLoaded(@NonNull XposedModuleInterface.ModuleLoadedParam param) {
        processName = param.getProcessName();
        systemServer = param.isSystemServer();
        if (!isManagedProcess(systemServer, processName)) {
            detachIfSupported();
            return;
        }
        initializeProcessRuntime(systemServer, processName, false, 0);
    }

    @Override
    public void onSystemServerStarting(
            @NonNull XposedModuleInterface.SystemServerStartingParam param) {
        if (!systemServer) return;
        ClassLoader loader = param.getClassLoader();
        targetClassLoader = loader;
        targetBootstrapped = true;
        installTargetHooks(true, SYSTEM_PACKAGE, SYSTEM_PROCESS, loader, false);
    }

    @Override
    public void onPackageReady(@NonNull XposedModuleInterface.PackageReadyParam param) {
        if (systemServer
                || !ATHENA_PACKAGE.equals(processName)
                || !ATHENA_PACKAGE.equals(param.getPackageName())) return;
        ClassLoader loader = param.getClassLoader();
        targetClassLoader = loader;
        targetBootstrapped = true;
        installTargetHooks(false, param.getPackageName(), processName, loader, false);
    }

    @Override
    public boolean onHotReloading(@NonNull XposedModuleInterface.HotReloadingParam param) {
        ClassLoader loader = targetClassLoader;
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

        initializeProcessRuntime(systemServer, processName, true, oldHandles.size());
        ClassLoader loader = resolveHotReloadClassLoader(
                param.getSavedInstanceState(), oldHandles, systemServer, processName);
        if (loader == null) {
            unhookAll(oldHandles);
            IllegalStateException error = new IllegalStateException(
                    "Target ClassLoader unavailable for hot reload process=" + processName);
            HookDiagnostics.reportProcess("BOOTSTRAP_FAILED", error);
            ModuleLog.e("hot reload failed: target ClassLoader unavailable", error);
            throw error;
        }

        targetClassLoader = loader;
        targetBootstrapped = true;

        HookUtils.HotReloadSession session = HookUtils.beginHotReload(oldHandles);
        try {
            String packageName = systemServer ? SYSTEM_PACKAGE : ATHENA_PACKAGE;
            String reportedProcess = systemServer ? SYSTEM_PROCESS : processName;
            installTargetHooks(systemServer, packageName, reportedProcess, loader, true);
        } finally {
            int staleUnhooked = session.finish();
            if (staleUnhooked > 0) {
                ModuleLog.i("hot reload unhooked stale handles count=" + staleUnhooked);
            }
        }
    }

    private void initializeProcessRuntime(
            boolean isSystemServer,
            String targetProcessName,
            boolean hotReloaded,
            int oldHandleCount) {
        ModuleLog.initialize(this);
        HookUtils.initialize(this);
        String packageName = isSystemServer ? SYSTEM_PACKAGE : ATHENA_PACKAGE;
        HookConfig.initialize(this, packageName, targetProcessName);
        HookDiagnostics.reportProcess("ENTRY_LOADED", null);
        if (hotReloaded) {
            ModuleLog.i("modern module hot reloaded process=" + targetProcessName
                    + " systemServer=" + isSystemServer
                    + " api=" + getApiVersion()
                    + " oldHandles=" + oldHandleCount);
        } else {
            ModuleLog.i("modern module loaded process=" + targetProcessName
                    + " systemServer=" + isSystemServer
                    + " api=" + getApiVersion());
        }
    }

    private void installTargetHooks(
            boolean isSystemServer,
            String packageName,
            String reportedProcessName,
            ClassLoader loader,
            boolean rethrowOnFailure) {
        HookConfig.setProcess(packageName, reportedProcessName);
        try {
            List<FeatureHook> hooks = isSystemServer ? systemServerHooks() : athenaHooks();
            ModuleLog.i(isSystemServer
                    ? "installing system_server hooks"
                    : "installing Athena hooks process=" + reportedProcessName);
            for (FeatureHook hook : hooks) {
                FeatureRegistry.install(hook, loader);
            }
            HookConfig.ensureDiagnosticsContext();
            HookDiagnostics.reportProcess(
                    ModuleRuntimeStatus.featuresInstalled(BuildConfig.VERSION_CODE), null);
        } catch (Throwable t) {
            HookDiagnostics.reportProcess("BOOTSTRAP_FAILED", t);
            ModuleLog.e(isSystemServer
                    ? "system_server bootstrap failed"
                    : "Athena bootstrap failed", t);
            if (rethrowOnFailure) rethrow(t);
        }
    }

    private boolean saveHotReloadState(
            XposedModuleInterface.HotReloadingParam param, ClassLoader loader) {
        HashMap<String, Object> state = new HashMap<>(2);
        state.put(STATE_TARGET_CLASS_LOADER, loader);
        try {
            param.setSavedInstanceState(state);
            return true;
        } catch (IllegalArgumentException rejected) {
            if (HookUtils.installedHookCount() > 0 || !systemServer) {
                ModuleLog.w("savedInstanceState rejected target ClassLoader; "
                        + "falling back to hook handle recovery: " + rejected);
                try {
                    param.setSavedInstanceState(null);
                } catch (Throwable ignored) {}
                return true;
            }
            ModuleLog.w("hot reload rejected: cannot transfer target ClassLoader: " + rejected);
            return false;
        }
    }

    private void detachIfSupported() {
        if (getApiVersion() >= XposedInterface.API_102) {
            detach();
        }
    }

    private static boolean isManagedProcess(boolean isSystemServer, String targetProcessName) {
        return isSystemServer || ATHENA_PACKAGE.equals(targetProcessName);
    }

    static ClassLoader resolveHotReloadClassLoader(
            Object savedState,
            List<XposedInterface.HookHandle> oldHandles,
            boolean isSystemServer,
            String targetProcessName) {
        ClassLoader fromState = classLoaderFromSavedState(savedState);
        if (fromState != null) return fromState;

        ClassLoader fromHandles = classLoaderFromHandles(oldHandles);
        if (fromHandles != null) return fromHandles;

        if (!isSystemServer && ATHENA_PACKAGE.equals(targetProcessName)) {
            return resolveCurrentApplicationClassLoader(ATHENA_PACKAGE);
        }
        return null;
    }

    private static ClassLoader classLoaderFromSavedState(Object savedState) {
        if (savedState instanceof ClassLoader) return (ClassLoader) savedState;
        if (savedState instanceof Map<?, ?>) {
            Object value = ((Map<?, ?>) savedState).get(STATE_TARGET_CLASS_LOADER);
            if (value instanceof ClassLoader) return (ClassLoader) value;
        }
        return null;
    }

    private static ClassLoader classLoaderFromHandles(
            List<XposedInterface.HookHandle> oldHandles) {
        if (oldHandles == null) return null;
        ClassLoader boot = Object.class.getClassLoader();
        ClassLoader fallback = null;
        for (XposedInterface.HookHandle handle : oldHandles) {
            if (handle == null) continue;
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

    private static ClassLoader resolveCurrentApplicationClassLoader(String expectedPackage) {
        try {
            Class<?> activityThread = Class.forName("android.app.ActivityThread");
            Method currentApplication = activityThread.getDeclaredMethod("currentApplication");
            currentApplication.setAccessible(true);
            Object app = currentApplication.invoke(null);
            if (app instanceof Context) {
                Context context = (Context) app;
                if (expectedPackage.equals(context.getPackageName())) {
                    return context.getClassLoader();
                }
            }
        } catch (Throwable ignored) {}
        return null;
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
                new HansWakeHook(),
                new AlarmWakeHook(),
                new HansResourceHook(),
                HansTimingHook.rToM(),
                new HansRefreezeHook(),
                HansExemptionHook.core(),
                HansExemptionHook.lcdOn(),
                new HansActiveRecoveryHook()));
    }

    static List<FeatureHook> athenaHooks() {
        return AthenaTerminalGate.featureHooks();
    }
}
