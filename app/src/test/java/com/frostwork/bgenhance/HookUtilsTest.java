package com.frostwork.bgenhance;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertThrows;

import android.content.SharedPreferences;
import android.content.pm.ApplicationInfo;
import android.os.ParcelFileDescriptor;
import io.github.libxposed.api.XposedInterface;
import io.github.libxposed.api.XposedModule;
import java.io.FileNotFoundException;
import java.lang.reflect.Constructor;
import java.lang.reflect.Executable;
import java.lang.reflect.Method;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

public final class HookUtilsTest {
    @Before
    public void setUp() {
        HookUtils.resetForTests();
    }

    @After
    public void tearDown() {
        HookUtils.resetForTests();
    }

    @Test
    public void candidateFailureRollsBackHandlesInstalledByTheSameBatch() {
        FakeHandle first = new FakeHandle(null, "first");
        AtomicInteger attempts = new AtomicInteger();

        assertThrows(HookUtils.HookInstallationException.class, () ->
                HookUtils.hookDeclaredMethods(
                        Fixture.class,
                        method -> method.getName().startsWith("target"),
                        chain -> chain.proceed(),
                        (method, hooker) -> {
                            if (attempts.getAndIncrement() == 0) return first;
                            throw new IllegalStateException("expected install failure");
                        }));

        assertEquals(2, attempts.get());
        assertEquals(1, first.unhookCount.get());
        assertEquals(0, HookUtils.installedHookCount());
    }

    @Test
    public void matcherFailureDoesNotInstallAnyCandidate() {
        AtomicInteger attempts = new AtomicInteger();

        assertThrows(HookUtils.HookInstallationException.class, () ->
                HookUtils.hookDeclaredMethods(
                        Fixture.class,
                        method -> { throw new IllegalArgumentException("bad matcher"); },
                        chain -> chain.proceed(),
                        (method, hooker) -> {
                            attempts.incrementAndGet();
                            return new FakeHandle(method, method.getName());
                        }));

        assertEquals(0, attempts.get());
        assertEquals(0, HookUtils.installedHookCount());
    }

    @Test
    public void api102AssignsDeterministicHookIdAndApi101SkipsSetId() throws Exception {
        Method targetOne = Fixture.class.getDeclaredMethod("targetOne");
        RecordingXposed api102Xposed = new RecordingXposed(false);
        RecordingXposed api101Xposed = new RecordingXposed(true);

        XposedInterface.HookHandle h102 = HookUtils.installMethodHook(
                api102Xposed, "target_scope", targetOne, chain -> chain.proceed(), true);
        XposedInterface.HookHandle h101 = HookUtils.installMethodHook(
                api101Xposed, "target_scope", targetOne, chain -> chain.proceed(), false);

        String expectedId = HookUtils.buildHookId("target_scope", targetOne);
        assertEquals(expectedId, h102.getId());
        assertEquals(1, api102Xposed.setIdCalls.get());
        assertNull(h101.getId());
        assertEquals(0, api101Xposed.setIdCalls.get());
    }

    @Test
    public void hotReloadSessionReplacesMatchingHandlesAndUnhooksStaleOnes() throws Exception {
        Method targetOne = Fixture.class.getDeclaredMethod("targetOne");
        Method targetTwo = Fixture.class.getDeclaredMethod("targetTwo");
        Method ignored = Fixture.class.getDeclaredMethod("ignored");

        String oneId = HookUtils.buildHookId("scope_a", targetOne);
        FakeHandle oldMatching = new FakeHandle(targetOne, oneId);
        FakeHandle oldWithoutId = new FakeHandle(targetTwo, null);
        FakeHandle oldRemoved = new FakeHandle(ignored, HookUtils.buildHookId("scope_a", ignored));
        RecordingXposed xposed = new RecordingXposed(false);
        XposedModule module = attachedModule(xposed);
        HookUtils.initialize(module);

        HookUtils.HotReloadSession session = HookUtils.beginHotReload(
                Arrays.asList(oldMatching, oldWithoutId, oldRemoved));
        String previous = HookUtils.pushTargetId("scope_a");
        try {
            int count = HookUtils.hookMatching(
                    Fixture.class.getName(),
                    Fixture.class.getClassLoader(),
                    method -> method.getName().startsWith("target"),
                    chain -> chain.proceed());
            assertEquals(2, count);
        } finally {
            HookUtils.popTargetId(previous);
        }

        // targetOne replaced atomically in place; targetTwo had null id so installed with id.
        assertEquals(1, oldMatching.replaceCount.get());
        assertEquals(0, oldMatching.unhookCount.get());
        assertEquals(0, oldWithoutId.replaceCount.get());
        assertEquals(1, xposed.hookCalls.get());
        assertEquals(2, HookUtils.installedHookCount());

        int staleUnhooked = session.finish();
        assertEquals(2, staleUnhooked);
        assertEquals(0, oldMatching.unhookCount.get());
        assertEquals(1, oldWithoutId.unhookCount.get());
        assertEquals(1, oldRemoved.unhookCount.get());
        assertEquals(0, session.finish());
    }

    @Test
    public void hotReloadSessionKeepsHandleForCleanupWhenReplaceHookFails() throws Exception {
        Method targetOne = Fixture.class.getDeclaredMethod("targetOne");
        String oneId = HookUtils.buildHookId("scope_fail", targetOne);
        FakeHandle failingHandle = new FakeHandle(targetOne, oneId);
        failingHandle.failReplace = true;
        RecordingXposed xposed = new RecordingXposed(false);
        HookUtils.initialize(attachedModule(xposed));

        HookUtils.HotReloadSession session = HookUtils.beginHotReload(List.of(failingHandle));
        String previous = HookUtils.pushTargetId("scope_fail");
        try {
            assertThrows(HookUtils.HookInstallationException.class, () ->
                    HookUtils.hookMatching(
                            Fixture.class.getName(),
                            Fixture.class.getClassLoader(),
                            targetOne::equals,
                            chain -> chain.proceed()));
        } finally {
            HookUtils.popTargetId(previous);
        }

        assertEquals(1, session.finish());
        assertEquals(1, failingHandle.unhookCount.get());
    }

    @Test
    public void shutdownClearsModuleWithoutUnhookingInstalledHandles() throws Exception {
        Method targetOne = Fixture.class.getDeclaredMethod("targetOne");
        FakeHandle handle = new FakeHandle(targetOne, "id");
        HookUtils.trackHandle(handle);
        HookUtils.initialize(attachedModule(new RecordingXposed(false)));

        HookUtils.shutdown();

        assertEquals(0, handle.unhookCount.get());
        assertEquals(1, HookUtils.installedHookCount());
        assertThrows(IllegalStateException.class, () -> HookUtils.hookMatching(
                Fixture.class.getName(),
                Fixture.class.getClassLoader(),
                targetOne::equals,
                chain -> chain.proceed()));
    }

    @Test
    public void featureRegistryScopesHookIdsByHookTargetId() throws Exception {
        Method targetOne = Fixture.class.getDeclaredMethod("targetOne");
        RecordingXposed xposed = new RecordingXposed(false);
        HookUtils.initialize(attachedModule(xposed));
        FeatureRegistry.resetForTests();
        HookUtils.initialize(attachedModule(xposed));
        try {
            FeatureRegistry.install(new FeatureHook() {
                @Override public String hookTargetId() { return "scoped_target"; }
                @Override public String prefKey() { return ""; }
                @Override public String install(ClassLoader loader) {
                    int count = HookUtils.hookMatching(
                            Fixture.class.getName(), loader, targetOne::equals,
                            XposedInterface.Chain::proceed);
                    return "INSTALLED:" + count;
                }
            }, Fixture.class.getClassLoader());

            assertEquals(1, HookUtils.installedHookCount());
            assertEquals(
                    HookUtils.buildHookId("scoped_target", targetOne),
                    HookUtils.hookHandles().get(0).getId());
            assertEquals(targetOne, HookUtils.hookHandles().get(0).getExecutable());
        } finally {
            FeatureRegistry.resetForTests();
        }
    }

    private static XposedModule attachedModule(XposedInterface base) {
        XposedModule module = new XposedModule() {};
        module.attachFramework(base, () -> {});
        return module;
    }

    private static final class Fixture {
        void targetOne() {}
        void targetTwo() {}
        void ignored() {}
    }

    private static final class RecordingXposed implements XposedInterface {
        private final boolean forbidSetId;
        private final AtomicInteger hookCalls = new AtomicInteger();
        private final AtomicInteger setIdCalls = new AtomicInteger();

        RecordingXposed(boolean forbidSetId) {
            this.forbidSetId = forbidSetId;
        }

        @Override public String getFrameworkName() { return "LSPosed"; }
        @Override public String getFrameworkVersion() { return "2.0"; }
        @Override public long getFrameworkVersionCode() { return 1L; }
        @Override public long getFrameworkProperties() { return PROP_CAP_SYSTEM; }

        @Override
        public HookBuilder hook(Executable origin) {
            hookCalls.incrementAndGet();
            AtomicReference<String> id = new AtomicReference<>();
            return new HookBuilder() {
                @Override public HookBuilder setPriority(int priority) { return this; }
                @Override public HookBuilder setExceptionMode(ExceptionMode mode) { return this; }
                @Override public HookBuilder setId(String value) {
                    if (forbidSetId) throw new NoSuchMethodError("setId requires API 102");
                    setIdCalls.incrementAndGet();
                    id.set(value);
                    return this;
                }
                @Override public HookHandle intercept(Hooker hooker) {
                    return new FakeHandle(origin, id.get());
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
        @Override public SharedPreferences getRemotePreferences(String group) {
            throw new UnsupportedOperationException();
        }
        @Override public String[] listRemoteFiles() { return new String[0]; }
        @Override public ParcelFileDescriptor openRemoteFile(String name)
                throws FileNotFoundException {
            throw new FileNotFoundException(name);
        }
    }

    private static final class FakeHandle implements XposedInterface.HookHandle {
        private final Executable executable;
        private final String id;
        private final AtomicInteger unhookCount = new AtomicInteger();
        private final AtomicInteger replaceCount = new AtomicInteger();
        private boolean failReplace;

        FakeHandle(Executable executable, String id) {
            this.executable = executable;
            this.id = id;
        }

        @Override public Executable getExecutable() { return executable; }
        @Override public void unhook() { unhookCount.incrementAndGet(); }
        @Override public String getId() { return id; }

        @Override
        public XposedInterface.HookHandle replaceHook(XposedInterface.Hooker hooker) {
            replaceCount.incrementAndGet();
            if (failReplace) throw new IllegalStateException("replace failed");
            return new FakeHandle(executable, id);
        }
    }
}
