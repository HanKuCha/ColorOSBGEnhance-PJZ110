package com.frostwork.bgenhance;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.ContextWrapper;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.ApplicationInfo;
import android.os.ParcelFileDescriptor;
import io.github.libxposed.api.XposedInterface;
import io.github.libxposed.api.XposedModule;
import java.io.FileNotFoundException;
import java.lang.reflect.Constructor;
import java.lang.reflect.Executable;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 34, manifest = Config.NONE)
public final class HookRuntimeShutdownTest {
    @Before
    public void setUp() {
        HookConfig.resetForTests();
        HookDiagnostics.resetForTests();
        HookResidencyRuntime.resetForTests();
    }

    @After
    public void tearDown() {
        HookConfig.resetForTests();
        HookDiagnostics.resetForTests();
        HookResidencyRuntime.resetForTests();
    }

    @Test
    public void hookConfigShutdownDisconnectsListenerAndStopsExecutor() throws Exception {
        CountDownLatch connected = new CountDownLatch(1);
        AtomicInteger registrations = new AtomicInteger();
        AtomicInteger unregistrations = new AtomicInteger();
        CopyOnWriteArrayList<SharedPreferences.OnSharedPreferenceChangeListener> listeners =
                new CopyOnWriteArrayList<>();
        SharedPreferences prefs = (SharedPreferences) Proxy.newProxyInstance(
                getClass().getClassLoader(),
                new Class<?>[] {SharedPreferences.class},
                (proxy, method, args) -> {
                    switch (method.getName()) {
                        case "registerOnSharedPreferenceChangeListener":
                            registrations.incrementAndGet();
                            listeners.add(
                                    (SharedPreferences.OnSharedPreferenceChangeListener) args[0]);
                            connected.countDown();
                            return null;
                        case "unregisterOnSharedPreferenceChangeListener":
                            unregistrations.incrementAndGet();
                            listeners.remove(args[0]);
                            return null;
                        case "contains":
                            return false;
                        case "getInt":
                            return args[1];
                        case "getString":
                            return args[1];
                        case "getBoolean":
                            return args[1];
                        case "toString":
                            return "fakePrefs";
                        case "hashCode":
                            return System.identityHashCode(proxy);
                        case "equals":
                            return proxy == args[0];
                        default:
                            throw new UnsupportedOperationException(method.getName());
                    }
                });

        XposedModule module = fakeModule(prefs);
        HookConfig.initialize(module, "android", "system_server");
        assertTrue(connected.await(2, TimeUnit.SECONDS));
        assertEquals(1, registrations.get());

        HookConfig.shutdown();

        assertTrue(HookConfig.awaitShutdown(2_000L));
        assertEquals(1, unregistrations.get());
        assertTrue(listeners.isEmpty());
        assertFalse(HookConfig.isReady());
        assertEquals("hot_reloading", HookConfig.error());
    }

    @Test
    public void hookDiagnosticsShutdownStopsExecutorAndIgnoresSubsequentReports() {
        HookConfig.setProcess("android", "system_server");
        HookDiagnostics.reportProcess("ENTRY_LOADED", null);

        HookDiagnostics.shutdown();

        assertTrue(HookDiagnostics.awaitShutdown(2_000L));
        HookDiagnostics.reportProcess("AFTER_SHUTDOWN", null);
        HookDiagnostics.reportFeature(HookTargetIds.OGUARD_KILL, "INSTALLED:2");
        HookDiagnostics.recordRawHookHit(HookTargetIds.OGUARD_KILL, true, true, "");
    }

    @Test
    public void hookResidencyRuntimeShutdownUnregistersReceiverAndStopsExecutors()
            throws Exception {
        AtomicInteger unregistered = new AtomicInteger();
        Context base = RuntimeEnvironment.getApplication();
        ContextWrapper trackingContext = new ContextWrapper(base) {
            @Override
            public Context getApplicationContext() {
                return this;
            }

            @Override
            public void unregisterReceiver(BroadcastReceiver receiver) {
                unregistered.incrementAndGet();
            }
        };

        Field lockField = HookResidencyRuntime.class
                .getDeclaredField("HOST_STATE_LOCK");
        lockField.setAccessible(true);
        Field registeredHost = HookResidencyRuntime.class
                .getDeclaredField("sRegisteredHostContext");
        registeredHost.setAccessible(true);
        synchronized (lockField.get(null)) {
            registeredHost.set(null, trackingContext);
        }

        HookResidencyRuntime.shutdown();

        assertTrue(HookResidencyRuntime.awaitShutdown(2_000L));
        assertEquals(1, unregistered.get());

        // Post-shutdown broadcasts and attach calls become no-ops.
        Field receiverField = HookResidencyRuntime.class
                .getDeclaredField("PACKAGE_CHANGE_RECEIVER");
        receiverField.setAccessible(true);
        BroadcastReceiver receiver = (BroadcastReceiver) receiverField.get(null);
        receiver.onReceive(trackingContext, new Intent("android.intent.action.USER_ADDED"));
        HookResidencyRuntime.attach(trackingContext);
        assertEquals(1, unregistered.get());
    }

    @Test
    public void hookResidencyRuntimeFailOpenStampsCurrentGeneration() {
        HookResidencyRuntime.shutdown();
        long shutdownGeneration = HookResidencyRuntime.state().generation();
        assertTrue(shutdownGeneration > 0L);

        com.frostwork.bgenhance.residency.decision.RefreezeDecision decision =
                HookResidencyRuntime.decideRefreeze(
                        new com.frostwork.bgenhance.residency.decision.RefreezeContext(
                                new com.frostwork.bgenhance.residency.runtime.ResidencyTarget(
                                        "com.example.target", 10_501, -1),
                                com.frostwork.bgenhance.residency.model.WakeSource.PACKET));

        assertEquals(shutdownGeneration, decision.trace().identityGeneration());
        assertEquals(
                com.frostwork.bgenhance.residency.decision.DecisionDisposition.FAIL_OPEN,
                decision.trace().disposition());
    }

    private static XposedModule fakeModule(SharedPreferences preferences) {
        XposedModule module = new XposedModule() {};
        XposedInterface base = new XposedInterface() {
            @Override public String getFrameworkName() { return "LSPosed"; }
            @Override public String getFrameworkVersion() { return "2.0"; }
            @Override public long getFrameworkVersionCode() { return 1L; }
            @Override public long getFrameworkProperties() { return PROP_CAP_SYSTEM | PROP_CAP_REMOTE; }
            @Override public HookBuilder hook(Executable origin) { throw new UnsupportedOperationException(); }
            @Override public HookBuilder hookClassInitializer(Class<?> origin) { throw new UnsupportedOperationException(); }
            @Override public boolean deoptimize(Executable executable) { return true; }
            @Override public Invoker<?, Method> getInvoker(Method method) { throw new UnsupportedOperationException(); }
            @Override public <T> CtorInvoker<T> getInvoker(Constructor<T> constructor) { throw new UnsupportedOperationException(); }
            @Override public void log(int priority, String tag, String msg) {}
            @Override public void log(int priority, String tag, String msg, Throwable tr) {}
            @Override public ApplicationInfo getModuleApplicationInfo() { return new ApplicationInfo(); }
            @Override public SharedPreferences getRemotePreferences(String group) { return preferences; }
            @Override public String[] listRemoteFiles() { return new String[0]; }
            @Override public ParcelFileDescriptor openRemoteFile(String name) throws FileNotFoundException {
                throw new FileNotFoundException(name);
            }
        };
        module.attachFramework(base, () -> {});
        return module;
    }
}
