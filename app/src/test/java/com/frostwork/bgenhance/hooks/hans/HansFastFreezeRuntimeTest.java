package com.frostwork.bgenhance.hooks.hans;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import android.util.SparseArray;
import com.android.server.hans.OplusHansPackage;
import com.android.server.hans.freeze.HansCGroup;
import com.android.server.hans.scene.HansSceneManager;
import com.frostwork.bgenhance.hooks.hans.HansFastFreezeRuntime.Capability;
import com.frostwork.bgenhance.hooks.hans.HansFastFreezeRuntime.CapabilityMatrix;
import com.frostwork.bgenhance.hooks.hans.HansFastFreezeRuntime.Status;
import com.frostwork.bgenhance.testing.InMemoryFixtureClassLoader;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import org.junit.Test;

public final class HansFastFreezeRuntimeTest {
    private static final Set<String> VENDOR_CLASSES = Set.of(
            "com.android.server.hans.OplusHansPackage",
            "com.android.server.hans.freeze.HansCGroup",
            "com.android.server.hans.scene.HansSceneManager");

    @Test
    public void discoversEveryRequiredBehaviorCapability() {
        CapabilityMatrix matrix = HansFastFreezeRuntime.inspect(
                HansSceneManager.class.getClassLoader());

        assertTrue(matrix.allAvailable());
        for (Capability capability : Capability.values()) {
            assertEquals(Status.AVAILABLE, matrix.status(capability));
        }
        assertNull(matrix.methodOrNull(Capability.PACKAGE_ACCESS));
        assertExactMethod(
                matrix,
                Capability.ENTER_FAST_FREEZER,
                HansSceneManager.class,
                "enterFastFreezer",
                String.class,
                true,
                int.class, String.class, int.class, String.class);
        assertExactBridge(matrix);
        assertExactMethod(
                matrix,
                Capability.FILTER_FAST_FREEZER_CANDIDATES,
                HansSceneManager.class,
                "fastFreezeAppList",
                ArrayList.class,
                true,
                SparseArray.class);
        assertExactMethod(
                matrix,
                Capability.FAST_FREEZE_V2_TERMINAL,
                HansCGroup.class,
                "FastFreezeEnter",
                void.class,
                false,
                int.class);
    }

    @Test
    public void everyMethodCapabilityMatchesExactlyOneOverload() {
        assertSingleMatchingOverload(
                Capability.ENTER_FAST_FREEZER,
                HansSceneManager.class,
                "enterFastFreezer");
        assertSingleMatchingBridge();
        assertSingleMatchingOverload(
                Capability.FILTER_FAST_FREEZER_CANDIDATES,
                HansSceneManager.class,
                "fastFreezeAppList");
        assertSingleMatchingOverload(
                Capability.FAST_FREEZE_V2_TERMINAL,
                HansCGroup.class,
                "FastFreezeEnter");
    }

    @Test
    public void rejectsStaticBoxedWrongReturnAndWrongParameterDecoys()
            throws Exception {
        Method boxedEntry = HansSceneManager.class.getDeclaredMethod(
                "enterFastFreezer",
                Integer.class, String.class, int.class, String.class);
        Method wrongReturnEntry = HansSceneManager.class.getDeclaredMethod(
                "enterFastFreezer",
                int.class, String.class, long.class, String.class);
        Method wrongParameterEntry = HansSceneManager.class.getDeclaredMethod(
                "enterFastFreezer",
                int.class, CharSequence.class, int.class, String.class);
        Method wrongOwnerBridge = HansSceneManager.class.getDeclaredMethod(
                "access$enterFastFreezer",
                Object.class,
                int.class, String.class, int.class, String.class);
        Method nonSyntheticBridge = HansSceneManager.class.getDeclaredMethod(
                "access$enterFastFreezer",
                HansSceneManager.class,
                int.class, String.class, int.class, String.class);
        Method staticCandidates = HansSceneManager.class.getDeclaredMethod(
                "fastFreezeAppList", Object.class);
        Method wrongReturnCandidates = HansSceneManager.class.getDeclaredMethod(
                "fastFreezeAppList", java.util.List.class);
        Method wrongParameterCandidates = HansSceneManager.class.getDeclaredMethod(
                "fastFreezeAppList", long.class);
        Method boxedTerminal = HansCGroup.class.getDeclaredMethod(
                "FastFreezeEnter", Integer.class);
        Method wrongTerminal = HansCGroup.class.getDeclaredMethod(
                "FastFreezeEnter", long.class);

        assertTrue(Modifier.isStatic(boxedEntry.getModifiers()));
        assertFalse(HansFastFreezeRuntime.matches(
                Capability.ENTER_FAST_FREEZER, boxedEntry));
        assertEquals(CharSequence.class, wrongReturnEntry.getReturnType());
        assertFalse(HansFastFreezeRuntime.matches(
                Capability.ENTER_FAST_FREEZER, wrongReturnEntry));
        assertFalse(HansFastFreezeRuntime.matches(
                Capability.ENTER_FAST_FREEZER, wrongParameterEntry));
        assertFalse(HansFastFreezeRuntime.matches(
                Capability.ENTER_FAST_FREEZER_BRIDGE, wrongOwnerBridge));
        assertFalse(nonSyntheticBridge.isSynthetic());
        assertFalse(HansFastFreezeRuntime.matches(
                Capability.ENTER_FAST_FREEZER_BRIDGE, nonSyntheticBridge));
        assertTrue(Modifier.isStatic(staticCandidates.getModifiers()));
        assertFalse(HansFastFreezeRuntime.matches(
                Capability.FILTER_FAST_FREEZER_CANDIDATES, staticCandidates));
        assertEquals(java.util.List.class, wrongReturnCandidates.getReturnType());
        assertFalse(HansFastFreezeRuntime.matches(
                Capability.FILTER_FAST_FREEZER_CANDIDATES, wrongReturnCandidates));
        assertFalse(HansFastFreezeRuntime.matches(
                Capability.FILTER_FAST_FREEZER_CANDIDATES, wrongParameterCandidates));
        assertTrue(Modifier.isStatic(boxedTerminal.getModifiers()));
        assertFalse(HansFastFreezeRuntime.matches(
                Capability.FAST_FREEZE_V2_TERMINAL, boxedTerminal));
        assertEquals(boolean.class, wrongTerminal.getReturnType());
        assertFalse(HansFastFreezeRuntime.matches(
                Capability.FAST_FREEZE_V2_TERMINAL, wrongTerminal));
    }

    @Test
    public void ownerMismatchNeverMatches() throws Exception {
        Method packageAccessor = OplusHansPackage.class.getDeclaredMethod("getUid");
        for (Capability capability : Capability.values()) {
            assertFalse(HansFastFreezeRuntime.matches(capability, packageAccessor));
        }
        assertFalse(HansFastFreezeRuntime.matches(null, packageAccessor));
        assertFalse(HansFastFreezeRuntime.matches(
                Capability.ENTER_FAST_FREEZER, null));
    }

    @Test
    public void missingFirmwareClassesProduceSafeUnsupportedMatrix() {
        CapabilityMatrix matrix = HansFastFreezeRuntime.inspect(
                new BlockingClassLoader(HansSceneManager.class.getClassLoader()));

        assertFalse(matrix.allAvailable());
        for (Capability capability : Capability.values()) {
            assertEquals(Status.MISSING_CLASS, matrix.status(capability));
            assertNull(matrix.methodOrNull(capability));
        }
    }

    @Test
    public void supportsColorOs17FastFreezeEnterSignatureAndRejectsDecoys() throws Exception {
        ClassLoader loader = colorOs17CgroupLoader(COLOROS17_CGROUP_WITH_DECOYS);
        CapabilityMatrix matrix = HansFastFreezeRuntime.inspect(loader);

        assertTrue(matrix.summary(), matrix.allAvailable());
        Class<?> cgroup = Class.forName(HansFastFreezeRuntime.CGROUP_CLASS, false, loader);
        Method terminal = matrix.methodOrNull(Capability.FAST_FREEZE_V2_TERMINAL);
        assertNotNull(terminal);
        assertEquals(cgroup, terminal.getDeclaringClass());
        assertEquals("fastFreezeEnter", terminal.getName());
        assertEquals(void.class, terminal.getReturnType());
        assertArrayEquals(
                new Class<?>[]{int.class, String.class},
                terminal.getParameterTypes());

        int matches = 0;
        for (Method candidate : cgroup.getDeclaredMethods()) {
            if (HansFastFreezeRuntime.matches(
                    Capability.FAST_FREEZE_V2_TERMINAL, candidate)) {
                matches++;
                assertEquals(terminal, candidate);
            }
        }
        assertEquals(1, matches);
        assertFalse(HansFastFreezeRuntime.matches(
                Capability.FAST_FREEZE_V2_TERMINAL,
                cgroup.getDeclaredMethod("fastFreezeEnter", int.class)));
        assertFalse(HansFastFreezeRuntime.matches(
                Capability.FAST_FREEZE_V2_TERMINAL,
                cgroup.getDeclaredMethod("fastFreezeEnter", int.class, CharSequence.class)));
        assertFalse(HansFastFreezeRuntime.matches(
                Capability.FAST_FREEZE_V2_TERMINAL,
                cgroup.getDeclaredMethod("fastFreezeEnter", Integer.class, String.class)));
        assertFalse(HansFastFreezeRuntime.matches(
                Capability.FAST_FREEZE_V2_TERMINAL,
                cgroup.getDeclaredMethod("fastFreezeEnter", long.class, String.class)));
    }

    @Test
    public void fallsBackToModernTerminalWhenLegacySignatureIsInvalidAndFailsOpenOtherwise() {
        ClassLoader fallbackLoader = colorOs17CgroupLoader(
                "package com.android.server.hans.freeze;\n"
                        + "public class HansCGroup {\n"
                        + "    public boolean FastFreezeEnter(int uid) { return false; }\n"
                        + "    public void fastFreezeEnter(int uid, String reason) {}\n"
                        + "}\n");
        CapabilityMatrix fallbackMatrix = HansFastFreezeRuntime.inspect(fallbackLoader);
        assertEquals(Status.AVAILABLE,
                fallbackMatrix.status(Capability.FAST_FREEZE_V2_TERMINAL));
        assertEquals("fastFreezeEnter",
                fallbackMatrix.methodOrNull(Capability.FAST_FREEZE_V2_TERMINAL).getName());

        ClassLoader invalidOnlyLoader = colorOs17CgroupLoader(
                "package com.android.server.hans.freeze;\n"
                        + "public class HansCGroup {\n"
                        + "    public static void fastFreezeEnter(int uid, String reason) {}\n"
                        + "}\n");
        CapabilityMatrix invalidMatrix = HansFastFreezeRuntime.inspect(invalidOnlyLoader);
        assertFalse(invalidMatrix.allAvailable());
        assertEquals(Status.INVALID_SIGNATURE,
                invalidMatrix.status(Capability.FAST_FREEZE_V2_TERMINAL));

        ClassLoader missingLoader = colorOs17CgroupLoader(
                "package com.android.server.hans.freeze;\n"
                        + "public class HansCGroup {}\n");
        CapabilityMatrix missingMatrix = HansFastFreezeRuntime.inspect(missingLoader);
        assertFalse(missingMatrix.allAvailable());
        assertEquals(Status.MISSING_METHOD,
                missingMatrix.status(Capability.FAST_FREEZE_V2_TERMINAL));
        assertEquals("terminal=MISSING_METHOD", missingMatrix.unavailableSummary());
        assertEquals("terminal=INVALID_SIGNATURE", invalidMatrix.unavailableSummary());
        assertEquals("all=AVAILABLE", fallbackMatrix.unavailableSummary());
    }

    @Test
    public void supportsColorOs17FastFreezeAppListSignatureAndRejectsDecoys() throws Exception {
        ClassLoader loader = colorOs17SceneLoader(COLOROS17_SCENE_WITH_DECOYS);
        CapabilityMatrix matrix = HansFastFreezeRuntime.inspect(loader);

        assertTrue(matrix.summary(), matrix.allAvailable());
        Class<?> scene = Class.forName(HansFastFreezeRuntime.SCENE_CLASS, false, loader);
        Method candidates = matrix.methodOrNull(Capability.FILTER_FAST_FREEZER_CANDIDATES);
        assertNotNull(candidates);
        assertEquals(scene, candidates.getDeclaringClass());
        assertEquals("fastFreezeAppList", candidates.getName());
        assertEquals(ArrayList.class, candidates.getReturnType());
        assertTrue(Modifier.isPrivate(candidates.getModifiers()));
        assertFalse(Modifier.isStatic(candidates.getModifiers()));
        assertArrayEquals(
                new Class<?>[]{String.class, SparseArray.class},
                candidates.getParameterTypes());

        int matches = 0;
        for (Method candidate : scene.getDeclaredMethods()) {
            if (HansFastFreezeRuntime.matches(
                    Capability.FILTER_FAST_FREEZER_CANDIDATES, candidate)) {
                matches++;
                assertEquals(candidates, candidate);
            }
        }
        assertEquals(1, matches);
        assertFalse(HansFastFreezeRuntime.matches(
                Capability.FILTER_FAST_FREEZER_CANDIDATES,
                scene.getDeclaredMethod("fastFreezeAppList", CharSequence.class, SparseArray.class)));
        assertFalse(HansFastFreezeRuntime.matches(
                Capability.FILTER_FAST_FREEZER_CANDIDATES,
                scene.getDeclaredMethod("fastFreezeAppList", String.class, java.util.List.class)));
        assertFalse(HansFastFreezeRuntime.matches(
                Capability.FILTER_FAST_FREEZER_CANDIDATES,
                scene.getDeclaredMethod("fastFreezeAppList", String.class, Object.class)));
    }

    @Test
    public void fallsBackToModernFastFreezeAppListWhenLegacySignatureIsInvalid() {
        ClassLoader fallbackLoader = colorOs17SceneLoader(
                "package com.android.server.hans.scene;\n"
                        + "import android.util.SparseArray;\n"
                        + "import java.util.ArrayList;\n"
                        + "import java.util.List;\n"
                        + "public class HansSceneManager {\n"
                        + "    private String enterFastFreezer("
                        + "int uid, String pkg, int level, String reason) { return pkg; }\n"
                        + "    static Bridge enterFastFreezer() {\n"
                        + "        return (m, u, p, l, r) -> m.enterFastFreezer(u, p, l, r);\n"
                        + "    }\n"
                        + "    public List<Object> fastFreezeAppList(SparseArray<Object> c) {\n"
                        + "        return new ArrayList<>();\n"
                        + "    }\n"
                        + "    private ArrayList<Object> fastFreezeAppList("
                        + "String reason, SparseArray<Object> c) {\n"
                        + "        return new ArrayList<>();\n"
                        + "    }\n"
                        + "    interface Bridge {\n"
                        + "        String call(HansSceneManager m, int u, String p, int l, String r);\n"
                        + "    }\n"
                        + "}\n");
        CapabilityMatrix fallbackMatrix = HansFastFreezeRuntime.inspect(fallbackLoader);
        assertTrue(fallbackMatrix.summary(), fallbackMatrix.allAvailable());
        assertArrayEquals(
                new Class<?>[]{String.class, SparseArray.class},
                fallbackMatrix.methodOrNull(Capability.FILTER_FAST_FREEZER_CANDIDATES)
                        .getParameterTypes());

        ClassLoader invalidOnlyLoader = colorOs17SceneLoader(
                "package com.android.server.hans.scene;\n"
                        + "import android.util.SparseArray;\n"
                        + "import java.util.ArrayList;\n"
                        + "public class HansSceneManager {\n"
                        + "    private String enterFastFreezer("
                        + "int uid, String pkg, int level, String reason) { return pkg; }\n"
                        + "    static Bridge enterFastFreezer() {\n"
                        + "        return (m, u, p, l, r) -> m.enterFastFreezer(u, p, l, r);\n"
                        + "    }\n"
                        + "    public ArrayList<Object> fastFreezeAppList("
                        + "String reason, SparseArray<Object> c) {\n"
                        + "        return new ArrayList<>();\n"
                        + "    }\n"
                        + "    interface Bridge {\n"
                        + "        String call(HansSceneManager m, int u, String p, int l, String r);\n"
                        + "    }\n"
                        + "}\n");
        CapabilityMatrix invalidMatrix = HansFastFreezeRuntime.inspect(invalidOnlyLoader);
        assertFalse(invalidMatrix.allAvailable());
        assertEquals(Status.INVALID_SIGNATURE,
                invalidMatrix.status(Capability.FILTER_FAST_FREEZER_CANDIDATES));
        assertEquals("candidates=INVALID_SIGNATURE", invalidMatrix.unavailableSummary());
    }

    private static ClassLoader colorOs17SceneLoader(String source) {
        return InMemoryFixtureClassLoader.compile(
                HansSceneManager.class.getClassLoader(),
                Map.of(HansFastFreezeRuntime.SCENE_CLASS, source),
                Set.of(HansFastFreezeRuntime.SCENE_CLASS));
    }

    private static final String COLOROS17_SCENE_WITH_DECOYS =
            "package com.android.server.hans.scene;\n"
                    + "import android.util.SparseArray;\n"
                    + "import java.util.ArrayList;\n"
                    + "import java.util.List;\n"
                    + "public class HansSceneManager {\n"
                    + "    private String enterFastFreezer("
                    + "int uid, String pkg, int level, String reason) { return pkg; }\n"
                    + "    static Bridge enterFastFreezer() {\n"
                    + "        return (m, u, p, l, r) -> m.enterFastFreezer(u, p, l, r);\n"
                    + "    }\n"
                    + "    private ArrayList<Object> fastFreezeAppList("
                    + "String reason, SparseArray<Object> candidates) {\n"
                    + "        return new ArrayList<>();\n"
                    + "    }\n"
                    + "    private ArrayList<Object> fastFreezeAppList("
                    + "CharSequence reason, SparseArray<Object> candidates) {\n"
                    + "        return new ArrayList<>();\n"
                    + "    }\n"
                    + "    private List<Object> fastFreezeAppList("
                    + "String reason, List<Object> candidates) {\n"
                    + "        return candidates;\n"
                    + "    }\n"
                    + "    private static ArrayList<Object> fastFreezeAppList("
                    + "String reason, Object candidates) {\n"
                    + "        return new ArrayList<>();\n"
                    + "    }\n"
                    + "    interface Bridge {\n"
                    + "        String call(HansSceneManager m, int u, String p, int l, String r);\n"
                    + "    }\n"
                    + "}\n";

    private static ClassLoader colorOs17CgroupLoader(String source) {
        return InMemoryFixtureClassLoader.compile(
                HansSceneManager.class.getClassLoader(),
                Map.of(HansFastFreezeRuntime.CGROUP_CLASS, source),
                Set.of(HansFastFreezeRuntime.CGROUP_CLASS));
    }

    private static final String COLOROS17_CGROUP_WITH_DECOYS =
            "package com.android.server.hans.freeze;\n"
                    + "public class HansCGroup {\n"
                    + "    public void fastFreezeEnter(int uid, String reason) {}\n"
                    + "    public static void fastFreezeEnter(Integer uid, String reason) {}\n"
                    + "    public boolean fastFreezeEnter(long uid, String reason) { return false; }\n"
                    + "    public void fastFreezeEnter(int uid, CharSequence reason) {}\n"
                    + "    public void fastFreezeEnter(int uid) {}\n"
                    + "}\n";

    @Test
    public void summaryContainsEveryCapabilityAndStatusIsComplete() {
        assertEquals(
                EnumSet.of(
                        Status.AVAILABLE,
                        Status.MISSING_CLASS,
                        Status.MISSING_METHOD,
                        Status.INVALID_SIGNATURE,
                        Status.ACCESSOR_UNAVAILABLE,
                        Status.LOOKUP_FAILED),
                EnumSet.allOf(Status.class));
        String summary = HansFastFreezeRuntime.inspect(
                HansSceneManager.class.getClassLoader()).summary();
        for (Capability capability : Capability.values()) {
            assertTrue(summary.contains(
                    capability.name().toLowerCase(Locale.ROOT) + "="));
        }
    }

    private static void assertExactMethod(
            CapabilityMatrix matrix,
            Capability capability,
            Class<?> owner,
            String name,
            Class<?> returnType,
            boolean privateMethod,
            Class<?>... parameters) {
        Method method = matrix.methodOrNull(capability);
        assertNotNull(method);
        assertEquals(owner, method.getDeclaringClass());
        assertEquals(name, method.getName());
        assertEquals(returnType, method.getReturnType());
        assertArrayEquals(parameters, method.getParameterTypes());
        assertEquals(privateMethod, Modifier.isPrivate(method.getModifiers()));
        assertFalse(Modifier.isStatic(method.getModifiers()));
        assertTrue(HansFastFreezeRuntime.matches(capability, method));
    }

    private static void assertExactBridge(CapabilityMatrix matrix) {
        Method method = matrix.methodOrNull(Capability.ENTER_FAST_FREEZER_BRIDGE);
        assertNotNull(method);
        assertEquals(HansSceneManager.class, method.getDeclaringClass());
        assertTrue(method.getName().contains("enterFastFreezer"));
        assertTrue(method.isSynthetic());
        assertEquals(String.class, method.getReturnType());
        assertArrayEquals(
                new Class<?>[] {
                        HansSceneManager.class,
                        int.class,
                        String.class,
                        int.class,
                        String.class
                },
                method.getParameterTypes());
        assertTrue(Modifier.isStatic(method.getModifiers()));
        assertTrue(HansFastFreezeRuntime.matches(
                Capability.ENTER_FAST_FREEZER_BRIDGE, method));
    }

    private static void assertSingleMatchingBridge() {
        int candidates = 0;
        int matches = 0;
        for (Method method : HansSceneManager.class.getDeclaredMethods()) {
            if (!method.getName().contains("enterFastFreezer")) continue;
            candidates++;
            if (HansFastFreezeRuntime.matches(
                    Capability.ENTER_FAST_FREEZER_BRIDGE, method)) {
                matches++;
            }
        }
        assertTrue("fixture must contain bridge decoys", candidates > 1);
        assertEquals(1, matches);
    }

    private static void assertSingleMatchingOverload(
            Capability capability, Class<?> owner, String methodName) {
        int candidates = 0;
        int matches = 0;
        for (Method method : owner.getDeclaredMethods()) {
            if (!methodName.equals(method.getName())) continue;
            candidates++;
            if (HansFastFreezeRuntime.matches(capability, method)) matches++;
        }
        assertTrue("fixture must contain decoy overloads", candidates > 1);
        assertEquals(1, matches);
    }

    private static final class BlockingClassLoader extends ClassLoader {
        private BlockingClassLoader(ClassLoader parent) {
            super(parent);
        }

        @Override
        protected Class<?> loadClass(String name, boolean resolve)
                throws ClassNotFoundException {
            if (VENDOR_CLASSES.contains(name)) {
                throw new ClassNotFoundException("blocked fixture: " + name);
            }
            return super.loadClass(name, resolve);
        }
    }
}
