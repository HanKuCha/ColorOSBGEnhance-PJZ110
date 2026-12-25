package com.frostwork.bgenhance;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import android.app.AppComponentFactory;
import android.content.SharedPreferences;
import android.content.pm.ApplicationInfo;
import android.os.Bundle;
import android.os.ParcelFileDescriptor;
import com.frostwork.bgenhance.hooks.athena.DynamicAthenaSupportTest;
import io.github.libxposed.api.XposedInterface;
import io.github.libxposed.api.XposedModuleInterface;
import java.io.File;
import java.io.FileNotFoundException;
import java.io.InputStream;
import java.lang.reflect.Constructor;
import java.lang.reflect.Executable;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.After;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 34, manifest = Config.NONE, application = android.app.Application.class)
public final class MainHookHotReloadTest {
    private static final String ATHENA_PACKAGE = "com.oplus.athena";

    @Rule
    public final TemporaryFolder tempFolder = new TemporaryFolder();

    @Before
    public void setUp() {
        resetProcessSingletons();
    }

    @After
    public void tearDown() {
        resetProcessSingletons();
    }

    @Test
    public void xposedMetadataEnablesApi102AutoHotReloadWithSingleJavaEntry() throws Exception {
        Properties props = new Properties();
        try (InputStream input = getClass().getClassLoader()
                .getResourceAsStream("META-INF/xposed/module.prop")) {
            assertNotNull("META-INF/xposed/module.prop missing", input);
            props.load(input);
        }
        assertEquals("101", props.getProperty("minApiVersion"));
        assertEquals("102", props.getProperty("targetApiVersion"));
        assertEquals("true", props.getProperty("staticScope"));
        assertEquals("true", props.getProperty("autoHotReload"));

        List<String> entries = readNonEmptyLines("META-INF/xposed/java_init.list");
        assertEquals(List.of(MainHook.class.getName()), entries);

        List<String> scope = readNonEmptyLines("META-INF/xposed/scope.list");
        assertEquals(List.of("system"), scope);
    }

    @Test
    public void nonTargetAndStandaloneAthenaProcessesDetachOnLoadAndRejectHotReload() {
        RecordingFramework framework = new RecordingFramework();
        MainHook hook = attach(new MainHook(), framework);

        hook.onModuleLoaded(moduleLoadedParam(false, "com.example.unrelated"));
        assertEquals(1, framework.detachCalls.get());

        RecordingFramework athenaClientFramework = new RecordingFramework();
        MainHook athenaClientHook = attach(new MainHook(), athenaClientFramework);
        athenaClientHook.onModuleLoaded(moduleLoadedParam(false, ATHENA_PACKAGE));
        assertEquals(1, athenaClientFramework.detachCalls.get());

        FakeHotReloadingParam reloading = new FakeHotReloadingParam(false);
        assertFalse(hook.onHotReloading(reloading));
        assertFalse(athenaClientHook.onHotReloading(reloading));

        FakeHandle stale = new FakeHandle(null, "stale");
        RecordingFramework nextFramework = new RecordingFramework();
        MainHook nextHook = attach(new MainHook(), nextFramework);
        nextHook.onHotReloaded(hotReloadedParam(
                false, ATHENA_PACKAGE, null, List.of(stale)));

        assertEquals(1, stale.unhookCount.get());
        assertEquals(1, nextFramework.detachCalls.get());
    }

    @Test
    public void hotReloadingRejectsBeforeBootstrapWithoutStoppingRuntime() {
        RecordingFramework framework = new RecordingFramework();
        MainHook hook = attach(new MainHook(), framework);
        hook.onModuleLoaded(moduleLoadedParam(true, "system_server"));

        FakeHotReloadingParam reloading = new FakeHotReloadingParam(false);
        assertFalse(hook.onHotReloading(reloading));
        assertNotEquals("hot_reloading", HookConfig.error());
        assertEquals(0, framework.detachCalls.get());
    }

    @Test
    public void systemServerHotReloadTransfersClassLoaderReplacesHooksAtomicallyAndRepeats() {
        Set<Thread> baselineThreads = snapshotLiveThreads();
        ClassLoader targetLoader = getClass().getClassLoader();
        RecordingFramework gen1Framework = new RecordingFramework();
        MainHook gen1 = attach(new MainHook(), gen1Framework);

        gen1.onModuleLoaded(moduleLoadedParam(true, "system_server"));
        gen1.onSystemServerStarting(() -> targetLoader);

        List<FakeHandle> gen1Handles = snapshotFakeHandles();
        assertFalse("expected system_server fixture hooks to install", gen1Handles.isEmpty());
        assertTrue(FeatureRegistry.isInstalled(HookTargetIds.DIAGNOSTICS_BRIDGE_STARTUP));
        assertTrue(FeatureRegistry.isInstalled(HookTargetIds.HANS_M_TO_F_TIMING));
        assertTrue(FeatureRegistry.isInstalled(HookTargetIds.HANS_ACTIVE_RECOVERY));
        for (FakeHandle handle : gen1Handles) {
            assertNotNull("API 102 hook must carry deterministic id", handle.getId());
        }

        FakeHotReloadingParam gen1Reloading = new FakeHotReloadingParam(false);
        assertTrue(gen1.onHotReloading(gen1Reloading));
        assertFalse("second reload on retiring generation must be rejected",
                gen1.onHotReloading(new FakeHotReloadingParam(false)));

        // Saved state must be classloader-neutral and carry the target ClassLoader.
        Object savedState = gen1Reloading.savedState.get();
        assertTrue(savedState instanceof Map);
        assertSame(Object.class.getClassLoader(), savedState.getClass().getClassLoader());
        assertSame(targetLoader,
                ((Map<?, ?>) savedState).get(MainHook.STATE_TARGET_CLASS_LOADER));
        // Old handles remain alive for atomic replacement in onHotReloaded.
        for (FakeHandle handle : gen1Handles) {
            assertEquals(0, handle.unhookCount.get());
        }
        assertEquals("hot_reloading", HookConfig.error());
        assertEquals(Collections.emptyList(), newAliveHookWorkerThreadNames(baselineThreads));

        // Simulate a fresh generation ClassLoader while keeping gen1 handles + one stale handle.
        resetProcessSingletonsWithoutUnhooking();
        FakeHandle staleHandle = new FakeHandle(null, "removed_target:stale");
        List<XposedInterface.HookHandle> handedOff = new ArrayList<>(gen1Handles);
        handedOff.add(staleHandle);

        RecordingFramework gen2Framework = new RecordingFramework();
        MainHook gen2 = attach(new MainHook(), gen2Framework);
        gen2.onHotReloaded(hotReloadedParam(true, "system_server", savedState, handedOff));

        assertEquals(0, gen2Framework.survivingNewHookIds().size());
        for (FakeHandle handle : gen1Handles) {
            assertEquals("gen1 handle not replaced: " + handle.getId(),
                    1, handle.replaceCount.get());
            assertEquals("gen1 handle should not be unhooked: " + handle.getId(),
                    0, handle.unhookCount.get());
        }
        assertEquals(1, staleHandle.unhookCount.get());

        List<FakeHandle> gen2Handles = snapshotFakeHandles();
        assertEquals(gen1Handles.size(), gen2Handles.size());
        assertTrue(FeatureRegistry.isInstalled(HookTargetIds.DIAGNOSTICS_BRIDGE_STARTUP));
        assertTrue(FeatureRegistry.isInstalled(HookTargetIds.HANS_M_TO_F_TIMING));
        assertTrue(FeatureRegistry.isInstalled(HookTargetIds.HANS_ACTIVE_RECOVERY));

        // Gen 2 -> Gen 3 hot reload must work identically.
        FakeHotReloadingParam gen2Reloading = new FakeHotReloadingParam(false);
        assertTrue(gen2.onHotReloading(gen2Reloading));
        resetProcessSingletonsWithoutUnhooking();

        RecordingFramework gen3Framework = new RecordingFramework();
        MainHook gen3 = attach(new MainHook(), gen3Framework);
        gen3.onHotReloaded(hotReloadedParam(
                true,
                "system_server",
                gen2Reloading.savedState.get(),
                new ArrayList<>(gen2Handles)));

        assertEquals(0, gen3Framework.survivingNewHookIds().size());
        for (FakeHandle handle : gen2Handles) {
            assertEquals(1, handle.replaceCount.get());
            assertEquals(0, handle.unhookCount.get());
        }
    }

    @Test
    public void athenaInSystemServerHotReloadReplacesBothFrameworkAndAthenaHooksFromOldHandles() {
        Set<Thread> baselineThreads = snapshotLiveThreads();
        ClassLoader targetLoader = getClass().getClassLoader();
        RecordingFramework gen1Framework = new RecordingFramework();
        MainHook gen1 = attach(new MainHook(), gen1Framework);

        gen1.onModuleLoaded(moduleLoadedParam(true, "system_server"));
        gen1.onSystemServerStarting(() -> targetLoader);
        int handlesBeforeAthena = snapshotFakeHandles().size();
        gen1.onPackageReady(packageReadyParam(ATHENA_PACKAGE, targetLoader));

        List<FakeHandle> gen1Handles = snapshotFakeHandles();
        assertTrue(gen1Handles.size() >= handlesBeforeAthena + 5);
        assertTrue(FeatureRegistry.isInstalled(HookTargetIds.DIAGNOSTICS_BRIDGE_STARTUP));
        assertTrue(FeatureRegistry.isInstalled(HookTargetIds.ATHENA_PERIODIC));
        assertTrue(FeatureRegistry.isInstalled(HookTargetIds.MEMORY_GUARD_DISPATCH));

        // Even if setSavedInstanceState rejects ClassLoaders, reload proceeds when handles exist
        // and recovers both framework and Athena ClassLoaders from oldHandles.
        FakeHotReloadingParam rejectingReload = new FakeHotReloadingParam(true);
        assertTrue(gen1.onHotReloading(rejectingReload));
        assertEquals(Collections.emptyList(), newAliveHookWorkerThreadNames(baselineThreads));

        resetProcessSingletonsWithoutUnhooking();
        FakeHandle staleHandle = new FakeHandle(null, "athena_removed:stale");
        List<XposedInterface.HookHandle> handedOff = new ArrayList<>(gen1Handles);
        handedOff.add(staleHandle);

        RecordingFramework gen2Framework = new RecordingFramework();
        MainHook gen2 = attach(new MainHook(), gen2Framework);
        gen2.onHotReloaded(hotReloadedParam(true, "system_server", null, handedOff));

        assertEquals(0, gen2Framework.survivingNewHookIds().size());
        for (FakeHandle handle : gen1Handles) {
            assertEquals("handle not replaced: " + handle.getId(), 1, handle.replaceCount.get());
            assertEquals(0, handle.unhookCount.get());
        }
        assertEquals(1, staleHandle.unhookCount.get());
        assertTrue(FeatureRegistry.isInstalled(HookTargetIds.DIAGNOSTICS_BRIDGE_STARTUP));
        assertTrue(FeatureRegistry.isInstalled(HookTargetIds.ATHENA_PERIODIC));
        assertTrue(FeatureRegistry.isInstalled(HookTargetIds.MEMORY_GUARD_DISPATCH));
    }

    @Test
    public void athenaDynamicProfileInSystemServerTransfersClassLoaderNeutralCacheAcrossHotReload()
            throws Exception {
        ClassLoader frameworkLoader = getClass().getClassLoader();
        ClassLoader novelLoader = DynamicAthenaSupportTest.createNovelAthenaLoader(
                frameworkLoader, true);
        File pkgDir = tempFolder.newFolder("athena-dynamic");
        File apk = DynamicAthenaSupportTest.writeNovelStrippedVdexPackage(pkgDir, true);
        File vdex = new File(new File(pkgDir, "oat/arm64"), "Athena.vdex");

        ApplicationInfo appInfo = new ApplicationInfo();
        appInfo.sourceDir = apk.getAbsolutePath();
        appInfo.dataDir = tempFolder.newFolder("athena-data").getAbsolutePath();

        RecordingFramework gen1Framework = new RecordingFramework();
        MainHook gen1 = attach(new MainHook(), gen1Framework);
        gen1.onModuleLoaded(moduleLoadedParam(true, "system_server"));
        gen1.onSystemServerStarting(() -> frameworkLoader);
        gen1.onPackageReady(packageReadyParam(ATHENA_PACKAGE, novelLoader, appInfo));

        List<FakeHandle> gen1Handles = snapshotFakeHandles();
        assertTrue(gen1Handles.size() >= 8);
        assertEquals(
                "INSTALLED:profile=dynamic_dex,terminals=6,deopt=12,shared=2",
                FeatureRegistry.installationStatus(HookTargetIds.ATHENA_PERIODIC).orElse(""));

        FakeHotReloadingParam gen1Reloading = new FakeHotReloadingParam(false);
        assertTrue(gen1.onHotReloading(gen1Reloading));
        Object savedState = gen1Reloading.savedState.get();
        assertTrue(savedState instanceof Map);
        Map<?, ?> savedMap = (Map<?, ?>) savedState;
        assertSame(Object.class.getClassLoader(), savedMap.getClass().getClassLoader());
        assertSame(frameworkLoader, savedMap.get(MainHook.STATE_TARGET_CLASS_LOADER));
        assertSame(novelLoader, savedMap.get(MainHook.STATE_ATHENA_CLASS_LOADER));
        assertEquals(apk.getAbsolutePath(), savedMap.get(MainHook.STATE_ATHENA_SOURCE_DIR));
        assertTrue(savedMap.get(MainHook.STATE_ATHENA_PROFILE_JSON) instanceof String);

        // Overwrite VDEX payload with zeros (same length + mtime) and clear disk cache to prove
        // Gen 2 hot reload serves purely from classloader-neutral savedInstanceState cache.
        long vdexMtime = vdex.lastModified();
        long vdexLen = vdex.length();
        Files.write(vdex.toPath(), new byte[(int) vdexLen]);
        assertTrue(vdex.setLastModified(vdexMtime));
        File diskCache = new File(appInfo.dataDir, "code_cache/bgenhance_athena_profile_v1.json");
        assertTrue(diskCache.isFile());
        assertTrue(diskCache.delete());

        resetProcessSingletonsWithoutUnhooking();
        RecordingFramework gen2Framework = new RecordingFramework();
        MainHook gen2 = attach(new MainHook(), gen2Framework);
        gen2.onHotReloaded(hotReloadedParam(
                true, "system_server", savedState, new ArrayList<>(gen1Handles)));

        assertEquals(0, gen2Framework.survivingNewHookIds().size());
        for (FakeHandle handle : gen1Handles) {
            assertEquals("handle not replaced: " + handle.getId(), 1, handle.replaceCount.get());
            assertEquals(0, handle.unhookCount.get());
        }
        assertEquals(
                "INSTALLED:profile=dynamic_cache,terminals=6,deopt=12,shared=2",
                FeatureRegistry.installationStatus(HookTargetIds.ATHENA_PERIODIC).orElse(""));
    }

    @Test
    public void hotReloadedWithoutResolvableClassLoaderUnhooksOldHandlesAndThrows() {
        FakeHandle stale = new FakeHandle(null, "old_hook");
        RecordingFramework framework = new RecordingFramework();
        MainHook hook = attach(new MainHook(), framework);

        assertThrows(IllegalStateException.class, () -> hook.onHotReloaded(
                hotReloadedParam(true, "system_server", null, List.of(stale))));

        assertEquals(1, stale.unhookCount.get());
    }

    private static Set<Thread> snapshotLiveThreads() {
        Set<Thread> threads = Collections.newSetFromMap(new IdentityHashMap<>());
        threads.addAll(Thread.getAllStackTraces().keySet());
        return threads;
    }

    private static List<String> newAliveHookWorkerThreadNames(Set<Thread> baselineThreads) {
        List<String> names = new ArrayList<>();
        for (Thread thread : Thread.getAllStackTraces().keySet()) {
            if (baselineThreads.contains(thread)) continue;
            String name = thread.getName();
            if (thread.isAlive()
                    && name.startsWith("BgEnhance")
                    && !"BgEnhanceDiagnosticsDb".equals(name)
                    && !"BgEnhanceRemoteConfig".equals(name)) {
                names.add(name);
            }
        }
        Collections.sort(names);
        return names;
    }

    private static List<String> readNonEmptyLines(String resourcePath) throws Exception {
        try (InputStream input = MainHookHotReloadTest.class.getClassLoader()
                .getResourceAsStream(resourcePath)) {
            assertNotNull(resourcePath + " missing", input);
            String content = new String(input.readAllBytes(), StandardCharsets.UTF_8);
            List<String> lines = new ArrayList<>();
            for (String line : content.split("\\R")) {
                String trimmed = line.trim();
                if (!trimmed.isEmpty()) lines.add(trimmed);
            }
            return lines;
        }
    }

    private static MainHook attach(MainHook hook, RecordingFramework framework) {
        hook.attachFramework(framework, framework.detachCalls::incrementAndGet);
        return hook;
    }

    private static List<FakeHandle> snapshotFakeHandles() {
        List<FakeHandle> handles = new ArrayList<>();
        for (XposedInterface.HookHandle handle : HookUtils.hookHandles()) {
            handles.add((FakeHandle) handle);
        }
        return handles;
    }

    private static void resetProcessSingletons() {
        FeatureRegistry.resetForTests();
        HookUtils.resetForTests();
        HookConfig.resetForTests();
        HookDiagnostics.resetForTests();
        HookResidencyRuntime.resetForTests();
        ModuleLog.initialize(null);
    }

    private static void resetProcessSingletonsWithoutUnhooking() {
        // Clear HookUtils tracking without unhooking old handles to simulate a new ClassLoader.
        try {
            java.lang.reflect.Field handlesField = HookUtils.class.getDeclaredField("HANDLES");
            handlesField.setAccessible(true);
            ((List<?>) handlesField.get(null)).clear();
        } catch (ReflectiveOperationException error) {
            throw new AssertionError(error);
        }
        FeatureRegistry.resetForTests();
        HookUtils.shutdown();
        HookConfig.resetForTests();
        HookDiagnostics.resetForTests();
        HookResidencyRuntime.resetForTests();
        ModuleLog.initialize(null);
    }

    private static XposedModuleInterface.ModuleLoadedParam moduleLoadedParam(
            boolean isSystemServer, String processName) {
        return new XposedModuleInterface.ModuleLoadedParam() {
            @Override public boolean isSystemServer() { return isSystemServer; }
            @Override public String getProcessName() { return processName; }
        };
    }

    private static XposedModuleInterface.PackageReadyParam packageReadyParam(
            String packageName, ClassLoader loader) {
        return packageReadyParam(packageName, loader, new ApplicationInfo());
    }

    private static XposedModuleInterface.PackageReadyParam packageReadyParam(
            String packageName, ClassLoader loader, ApplicationInfo appInfo) {
        return new XposedModuleInterface.PackageReadyParam() {
            @Override public ClassLoader getClassLoader() { return loader; }
            @Override public AppComponentFactory getAppComponentFactory() {
                return new AppComponentFactory();
            }
            @Override public String getPackageName() { return packageName; }
            @Override public ApplicationInfo getApplicationInfo() { return appInfo; }
            @Override public boolean isFirstPackage() { return true; }
            @Override public ClassLoader getDefaultClassLoader() { return loader; }
        };
    }

    private static XposedModuleInterface.HotReloadedParam hotReloadedParam(
            boolean isSystemServer,
            String processName,
            Object savedState,
            List<XposedInterface.HookHandle> oldHandles) {
        return new XposedModuleInterface.HotReloadedParam() {
            @Override public boolean isSystemServer() { return isSystemServer; }
            @Override public String getProcessName() { return processName; }
            @Override public Bundle getExtras() { return null; }
            @Override public Object getSavedInstanceState() { return savedState; }
            @Override public List<XposedInterface.HookHandle> getOldHookHandles() {
                return Collections.unmodifiableList(oldHandles);
            }
        };
    }

    private static final class FakeHotReloadingParam
            implements XposedModuleInterface.HotReloadingParam {
        private final boolean rejectNonNullState;
        private final AtomicReference<Object> savedState = new AtomicReference<>();

        FakeHotReloadingParam(boolean rejectNonNullState) {
            this.rejectNonNullState = rejectNonNullState;
        }

        @Override public Bundle getExtras() { return null; }

        @Override
        public void setSavedInstanceState(Object outState) {
            if (rejectNonNullState && outState != null) {
                throw new IllegalArgumentException("rejected state");
            }
            savedState.set(outState);
        }
    }

    private static final class RecordingFramework implements XposedInterface {
        private final AtomicInteger hookCalls = new AtomicInteger();
        private final AtomicInteger detachCalls = new AtomicInteger();
        private final List<FakeHandle> createdHandles = Collections.synchronizedList(new ArrayList<>());
        private final SharedPreferences prefs = emptyPrefs();

        List<String> survivingNewHookIds() {
            List<String> ids = new ArrayList<>();
            synchronized (createdHandles) {
                for (FakeHandle handle : createdHandles) {
                    if (handle.unhookCount.get() == 0) ids.add(handle.getId());
                }
            }
            return ids;
        }

        @Override public String getFrameworkName() { return "LSPosed"; }
        @Override public String getFrameworkVersion() { return "2.0"; }
        @Override public long getFrameworkVersionCode() { return 1L; }
        @Override public long getFrameworkProperties() {
            return PROP_CAP_SYSTEM | PROP_CAP_REMOTE;
        }

        @Override
        public HookBuilder hook(Executable origin) {
            hookCalls.incrementAndGet();
            AtomicReference<String> id = new AtomicReference<>();
            return new HookBuilder() {
                @Override public HookBuilder setPriority(int priority) { return this; }
                @Override public HookBuilder setExceptionMode(ExceptionMode mode) { return this; }
                @Override public HookBuilder setId(String value) {
                    id.set(value);
                    return this;
                }
                @Override public HookHandle intercept(Hooker hooker) {
                    FakeHandle handle = new FakeHandle(origin, id.get());
                    createdHandles.add(handle);
                    return handle;
                }
            };
        }

        @Override public HookBuilder hookClassInitializer(Class<?> origin) {
            throw new UnsupportedOperationException();
        }
        @Override public boolean deoptimize(Executable executable) { return true; }
        @Override public Invoker<?, Method> getInvoker(Method method) {
            throw new UnsupportedOperationException();
        }
        @Override public <T> CtorInvoker<T> getInvoker(Constructor<T> constructor) {
            throw new UnsupportedOperationException();
        }
        @Override public void log(int priority, String tag, String msg) {}
        @Override public void log(int priority, String tag, String msg, Throwable tr) {}
        @Override public ApplicationInfo getModuleApplicationInfo() { return new ApplicationInfo(); }
        @Override public SharedPreferences getRemotePreferences(String group) { return prefs; }
        @Override public String[] listRemoteFiles() { return new String[0]; }
        @Override public ParcelFileDescriptor openRemoteFile(String name)
                throws FileNotFoundException {
            throw new FileNotFoundException(name);
        }

        private static SharedPreferences emptyPrefs() {
            return (SharedPreferences) Proxy.newProxyInstance(
                    MainHookHotReloadTest.class.getClassLoader(),
                    new Class<?>[] {SharedPreferences.class},
                    (proxy, method, args) -> {
                        switch (method.getName()) {
                            case "registerOnSharedPreferenceChangeListener":
                            case "unregisterOnSharedPreferenceChangeListener":
                                return null;
                            case "contains":
                                return false;
                            case "getInt":
                            case "getString":
                            case "getBoolean":
                                return args[1];
                            case "toString":
                                return "emptyPrefs";
                            case "hashCode":
                                return System.identityHashCode(proxy);
                            case "equals":
                                return proxy == args[0];
                            default:
                                throw new UnsupportedOperationException(method.getName());
                        }
                    });
        }
    }

    private static final class FakeHandle implements XposedInterface.HookHandle {
        private final Executable executable;
        private final String id;
        private final AtomicInteger unhookCount = new AtomicInteger();
        private final AtomicInteger replaceCount = new AtomicInteger();
        private final AtomicBoolean replaced = new AtomicBoolean();

        FakeHandle(Executable executable, String id) {
            this.executable = executable;
            this.id = id;
        }

        @Override public Executable getExecutable() { return executable; }
        @Override public void unhook() { unhookCount.incrementAndGet(); }
        @Override public String getId() { return id; }

        @Override
        public XposedInterface.HookHandle replaceHook(XposedInterface.Hooker hooker) {
            if (!replaced.compareAndSet(false, true)) {
                throw new IllegalStateException("handle already replaced");
            }
            replaceCount.incrementAndGet();
            return new FakeHandle(executable, id);
        }
    }
}
