package com.frostwork.bgenhance;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import android.content.SharedPreferences;
import android.content.pm.ApplicationInfo;
import android.os.ParcelFileDescriptor;
import com.frostwork.bgenhance.residency.config.GlobalFeatureConfig;
import com.frostwork.bgenhance.residency.config.RuntimeConfigCodec;
import com.frostwork.bgenhance.residency.config.RuntimeConfigDocument;
import com.frostwork.bgenhance.residency.model.ResidencyMode;
import com.frostwork.bgenhance.residency.model.ResidencyPolicyDocument;
import com.frostwork.bgenhance.residency.model.ResidencyPresets;
import io.github.libxposed.api.XposedInterface;
import io.github.libxposed.api.XposedModule;
import java.io.File;
import java.io.FileNotFoundException;
import java.lang.reflect.Constructor;
import java.lang.reflect.Executable;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.After;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 34, manifest = Config.NONE)
public final class HookConfigMirrorFallbackTest {
    private static final RuntimeConfigCodec CODEC = new RuntimeConfigCodec();

    @Rule
    public final TemporaryFolder tempFolder = new TemporaryFolder();

    @Before
    public void setUp() {
        HookConfig.resetForTests();
        HookDiagnostics.resetForTests();
        HookResidencyRuntime.resetForTests();
    }

    @After
    public void tearDown() {
        HookConfig.resetForTests();
        HookResidencyRuntime.resetForTests();
        HookDiagnostics.resetForTests();
    }

    @Test
    public void systemServerReconcilesStaleRemotePreferencesFromMirrorWithoutPushCallbacks()
            throws Exception {
        File remoteDir = tempFolder.newFolder("vector-1083-repro");
        InMemoryPrefs stalePrefs = new InMemoryPrefs();
        RuntimeConfigDocument rev10 = document(10L, 4L, true);
        stalePrefs.putDocument(rev10);

        AtomicInteger listCalls = new AtomicInteger();
        AtomicInteger openCalls = new AtomicInteger();
        XposedModule module = fakeModule(stalePrefs, remoteDir, listCalls, openCalls, false);

        HookConfig.setMirrorPollIntervalForTests(20L);
        HookConfig.initialize(module, "android", "system_server");

        waitUntil(() -> HookConfig.isReady() && HookConfig.revision() == 10, 2_000L);
        assertEquals("runtime_envelope", HookConfig.state().source());
        assertTrue(HookConfig.getBoolean(ModuleSettings.KEY_MASTER_ENABLE));

        // Simulate Vector #1083: module app writes rev25 to the remote file mirror while
        // system_server's RemotePreferences stays stuck at rev10 with no change callback.
        RuntimeConfigDocument rev25 = document(25L, 10L, false);
        RemoteConfigMirror.publish(
                new RemoteConfigMirrorTest.DirectoryBackend(remoteDir),
                rev25,
                CODEC.encode(rev25));

        waitUntil(() -> HookConfig.revision() == 25, 2_000L);
        assertEquals("remote_file_mirror", HookConfig.state().source());
        assertFalse(HookConfig.getBoolean(ModuleSettings.KEY_MASTER_ENABLE));
        assertEquals(10L, HookConfig.runtimeSnapshot().policyRevision());

        // Steady-state polling only lists files and does not re-open the same mirror.
        int opensAfterLoad = openCalls.get();
        int listsBefore = listCalls.get();
        waitUntil(() -> listCalls.get() >= listsBefore + 3, 2_000L);
        assertEquals(opensAfterLoad, openCalls.get());
    }

    @Test
    public void tornMirrorWritePreservesCurrentConfigUntilWriteCompletes() throws Exception {
        File remoteDir = tempFolder.newFolder("torn-mirror");
        InMemoryPrefs stalePrefs = new InMemoryPrefs();
        stalePrefs.putDocument(document(10L, 4L, true));

        XposedModule module = fakeModule(
                stalePrefs, remoteDir, new AtomicInteger(), new AtomicInteger(), false);
        HookConfig.setMirrorPollIntervalForTests(20L);
        HookConfig.initialize(module, "android", "system_server");
        waitUntil(() -> HookConfig.isReady() && HookConfig.revision() == 10, 2_000L);

        // Write only half of rev26 JSON to simulate an in-flight writer.
        RuntimeConfigDocument rev26 = document(26L, 5L, false);
        String encoded26 = CODEC.encode(rev26);
        String file26 = RemoteConfigMirror.fileNameFor(26L, encoded26);
        Files.writeString(
                new File(remoteDir, file26).toPath(),
                encoded26.substring(0, encoded26.length() / 2),
                StandardCharsets.UTF_8);

        Thread.sleep(100L);
        assertTrue("torn mirror must not fail-open a ready config", HookConfig.isReady());
        assertEquals(10, HookConfig.revision());

        // Finish writing rev26 cleanly; reconciliation picks it up automatically.
        RemoteConfigMirror.publish(
                new RemoteConfigMirrorTest.DirectoryBackend(remoteDir),
                rev26,
                encoded26);
        waitUntil(() -> HookConfig.revision() == 26, 2_000L);
        assertEquals("remote_file_mirror", HookConfig.state().source());
        assertFalse(HookConfig.getBoolean(ModuleSettings.KEY_MASTER_ENABLE));
    }

    @Test
    public void observingRemotePreferencePushDisablesPeriodicMirrorPolling() throws Exception {
        File remoteDir = tempFolder.newFolder("healthy-push");
        InMemoryPrefs livePrefs = new InMemoryPrefs();
        livePrefs.putDocument(document(10L, 4L, true));

        AtomicInteger listCalls = new AtomicInteger();
        XposedModule module = fakeModule(
                livePrefs, remoteDir, listCalls, new AtomicInteger(), false);
        HookConfig.setMirrorPollIntervalForTests(20L);
        HookConfig.initialize(module, "android", "system_server");
        waitUntil(() -> HookConfig.isReady() && HookConfig.revision() == 10, 2_000L);

        // Framework delivers a live RemotePreferences change callback.
        livePrefs.putDocumentAndNotify(document(11L, 5L, false));
        waitUntil(() -> HookConfig.revision() == 11, 2_000L);
        assertTrue(HookConfig.isRemotePrefPushObservedForTests());
        assertFalse(HookConfig.isMirrorPollingScheduledForTests());
        assertEquals("runtime_envelope", HookConfig.state().source());

        int listsAfterPush = listCalls.get();
        Thread.sleep(100L);
        assertEquals(listsAfterPush, listCalls.get());
    }

    @Test
    public void athenaDoesNotSchedulePeriodicMirrorPolling() throws Exception {
        File remoteDir = tempFolder.newFolder("athena-no-poll");
        InMemoryPrefs prefs = new InMemoryPrefs();
        prefs.putDocument(document(10L, 4L, true));

        AtomicInteger listCalls = new AtomicInteger();
        XposedModule module = fakeModule(
                prefs, remoteDir, listCalls, new AtomicInteger(), false);
        HookConfig.setMirrorPollIntervalForTests(20L);
        HookConfig.initialize(module, "com.oplus.athena", "com.oplus.athena");
        waitUntil(() -> HookConfig.isReady() && HookConfig.revision() == 10, 2_000L);

        int initialLists = listCalls.get();
        Thread.sleep(100L);
        assertFalse(HookConfig.isMirrorPollingScheduledForTests());
        assertEquals(initialLists, listCalls.get());
    }

    @Test
    public void unsupportedRemoteFilesStopsPollingWithoutBreakingRemotePreferences()
            throws Exception {
        File remoteDir = tempFolder.newFolder("unsupported-remote-files");
        InMemoryPrefs prefs = new InMemoryPrefs();
        prefs.putDocument(document(10L, 4L, true));

        AtomicInteger listCalls = new AtomicInteger();
        XposedModule module = fakeModule(
                prefs, remoteDir, listCalls, new AtomicInteger(), true);
        HookConfig.setMirrorPollIntervalForTests(20L);
        HookConfig.initialize(module, "android", "system_server");
        waitUntil(() -> HookConfig.isReady() && HookConfig.revision() == 10, 2_000L);

        assertTrue(HookConfig.isMirrorUnsupportedForTests());
        assertFalse(HookConfig.isMirrorPollingScheduledForTests());
        int calls = listCalls.get();
        Thread.sleep(100L);
        assertEquals(calls, listCalls.get());
    }

    @Test
    public void idleMirrorPollingBacksOffAndResetsWhenNewRevisionArrives() throws Exception {
        File remoteDir = tempFolder.newFolder("idle-backoff");
        InMemoryPrefs stalePrefs = new InMemoryPrefs();
        stalePrefs.putDocument(document(10L, 4L, true));

        AtomicInteger listCalls = new AtomicInteger();
        AtomicInteger openCalls = new AtomicInteger();
        XposedModule module = fakeModule(
                stalePrefs, remoteDir, listCalls, openCalls, false);
        HookConfig.setMirrorPollIntervalForTests(50L);
        HookConfig.initialize(module, "android", "system_server");
        waitUntil(() -> HookConfig.isReady() && HookConfig.revision() == 10, 2_000L);

        // Idle polls should back off exponentially instead of staying pinned at base interval.
        waitUntil(() -> HookConfig.currentMirrorPollDelayForTests() > 200L, 4_000L);
        long backedOff = HookConfig.currentMirrorPollDelayForTests();
        assertTrue("expected idle backoff delay > 200ms, got " + backedOff, backedOff > 200L);

        // Publishing a newer mirror revision resets poll delay back to base interval.
        RuntimeConfigDocument rev12 = document(12L, 5L, false);
        RemoteConfigMirror.publish(
                new RemoteConfigMirrorTest.DirectoryBackend(remoteDir),
                rev12,
                CODEC.encode(rev12));
        long deadline = System.nanoTime() + 4_000L * 1_000_000L;
        boolean sawReset = false;
        while (System.nanoTime() < deadline) {
            if (HookConfig.revision() == 12
                    && HookConfig.currentMirrorPollDelayForTests() < backedOff) {
                sawReset = true;
                break;
            }
            Thread.sleep(10L);
        }
        assertTrue(
                "expected rev=12 and delay<" + backedOff
                        + ", got rev=" + HookConfig.revision()
                        + ", delay=" + HookConfig.currentMirrorPollDelayForTests()
                        + ", listCalls=" + listCalls.get()
                        + ", openCalls=" + openCalls.get()
                        + ", scheduled=" + HookConfig.isMirrorPollingScheduledForTests()
                        + ", unsupported=" + HookConfig.isMirrorUnsupportedForTests()
                        + ", pushObserved=" + HookConfig.isRemotePrefPushObservedForTests(),
                sawReset);
    }

    private static RuntimeConfigDocument document(
            long revision, long policyRevision, boolean masterEnabled) {
        GlobalFeatureConfig global = new GlobalFeatureConfig(
                masterEnabled,
                false,
                false,
                ModuleSettings.PRESET_BALANCED,
                GlobalFeatureConfig.defaults().legacyFeatures());
        ResidencyPolicyDocument residency = new ResidencyPolicyDocument(
                ResidencyPolicyDocument.CURRENT_SCHEMA_VERSION,
                policyRevision,
                true,
                ResidencyMode.BALANCED,
                List.of(ResidencyPresets.create("com.example.app", ResidencyMode.BALANCED)));
        return new RuntimeConfigDocument(
                RuntimeConfigDocument.DOCUMENT_TYPE,
                RuntimeConfigDocument.CURRENT_SCHEMA_VERSION,
                revision,
                1_700_000_000_000L + revision,
                global,
                residency);
    }

    private static void waitUntil(Check condition, long timeoutMs) throws Exception {
        long deadline = System.nanoTime() + timeoutMs * 1_000_000L;
        while (System.nanoTime() < deadline) {
            if (condition.ok()) return;
            Thread.sleep(10L);
        }
        assertTrue("timed out waiting for expected HookConfig state", condition.ok());
    }

    private interface Check {
        boolean ok();
    }

    private static XposedModule fakeModule(
            InMemoryPrefs prefs,
            File remoteDir,
            AtomicInteger listCalls,
            AtomicInteger openCalls,
            boolean unsupportedRemoteFiles) {
        XposedModule module = new XposedModule() {};
        XposedInterface base = new XposedInterface() {
            @Override public String getFrameworkName() { return "Vector"; }
            @Override public String getFrameworkVersion() { return "2.2"; }
            @Override public long getFrameworkVersionCode() { return 3080L; }
            @Override public long getFrameworkProperties() {
                return PROP_CAP_SYSTEM | PROP_CAP_REMOTE;
            }
            @Override public HookBuilder hook(Executable origin) {
                throw new UnsupportedOperationException();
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
            @Override public ApplicationInfo getModuleApplicationInfo() {
                return new ApplicationInfo();
            }
            @Override public SharedPreferences getRemotePreferences(String group) {
                return prefs.asSharedPreferences();
            }
            @Override public String[] listRemoteFiles() {
                listCalls.incrementAndGet();
                if (unsupportedRemoteFiles) {
                    throw new UnsupportedOperationException("remote files unsupported");
                }
                String[] names = remoteDir.list();
                return names == null ? new String[0] : names;
            }
            @Override public ParcelFileDescriptor openRemoteFile(String name)
                    throws FileNotFoundException {
                openCalls.incrementAndGet();
                if (unsupportedRemoteFiles) {
                    throw new UnsupportedOperationException("remote files unsupported");
                }
                File file = new File(remoteDir, name);
                if (!file.isFile()) throw new FileNotFoundException(name);
                return ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY);
            }
        };
        module.attachFramework(base, () -> {});
        return module;
    }

    private static final class InMemoryPrefs {
        private final Map<String, Object> values = new ConcurrentHashMap<>();
        private final CopyOnWriteArrayList<SharedPreferences.OnSharedPreferenceChangeListener>
                listeners = new CopyOnWriteArrayList<>();
        private final SharedPreferences proxy = (SharedPreferences) Proxy.newProxyInstance(
                HookConfigMirrorFallbackTest.class.getClassLoader(),
                new Class<?>[] {SharedPreferences.class},
                (target, method, args) -> {
                    switch (method.getName()) {
                        case "registerOnSharedPreferenceChangeListener":
                            listeners.add(
                                    (SharedPreferences.OnSharedPreferenceChangeListener) args[0]);
                            return null;
                        case "unregisterOnSharedPreferenceChangeListener":
                            listeners.remove(args[0]);
                            return null;
                        case "contains":
                            return values.containsKey(args[0]);
                        case "getString":
                            Object str = values.get(args[0]);
                            return str instanceof String ? str : args[1];
                        case "getInt":
                            Object integer = values.get(args[0]);
                            return integer instanceof Integer ? integer : args[1];
                        case "getBoolean":
                            Object bool = values.get(args[0]);
                            return bool instanceof Boolean ? bool : args[1];
                        case "getAll":
                            return Collections.unmodifiableMap(values);
                        case "toString":
                            return "InMemoryPrefs";
                        case "hashCode":
                            return System.identityHashCode(target);
                        case "equals":
                            return target == args[0];
                        default:
                            throw new UnsupportedOperationException(method.getName());
                    }
                });

        SharedPreferences asSharedPreferences() {
            return proxy;
        }

        void putDocument(RuntimeConfigDocument document) {
            values.put(ModuleSettings.KEY_CONFIG_REVISION, (int) document.revision());
            values.put(ModuleSettings.KEY_RUNTIME_CONFIG_JSON, CODEC.encode(document));
        }

        void putDocumentAndNotify(RuntimeConfigDocument document) {
            putDocument(document);
            for (SharedPreferences.OnSharedPreferenceChangeListener listener : listeners) {
                listener.onSharedPreferenceChanged(proxy, ModuleSettings.KEY_CONFIG_REVISION);
                listener.onSharedPreferenceChanged(proxy, ModuleSettings.KEY_RUNTIME_CONFIG_JSON);
            }
        }
    }
}
