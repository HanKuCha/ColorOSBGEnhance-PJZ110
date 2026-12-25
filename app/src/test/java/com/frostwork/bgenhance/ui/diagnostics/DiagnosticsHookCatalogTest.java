package com.frostwork.bgenhance.ui.diagnostics;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import com.frostwork.bgenhance.DiagnosticsTargetIds;
import com.frostwork.bgenhance.HookTargetIds;
import java.util.LinkedHashSet;
import java.util.Set;
import org.junit.Test;

public final class DiagnosticsHookCatalogTest {
    @Test
    public void catalogCoversEveryHookTargetExactlyOnce() {
        Set<String> expected = new LinkedHashSet<>(HookTargetIds.all());
        Set<String> actual = new LinkedHashSet<>();
        Set<String> stableIds = new LinkedHashSet<>();

        for (DiagnosticsHookCatalog.Entry entry : DiagnosticsHookCatalog.all()) {
            assertTrue(stableIds.add(entry.stableId()));
            assertFalse(entry.expectedProcessId.isEmpty());
            assertFalse(entry.titleKey.isEmpty());
            assertFalse(entry.fallbackTitle.isEmpty());
            assertNotNull(DiagnosticsHookCatalog.find(
                    entry.expectedProcessId, entry.hookTargetId));
            if (entry.kind == DiagnosticsHookCatalog.Kind.HOOK_TARGET) {
                assertTrue(actual.add(entry.hookTargetId));
                assertNotNull(DiagnosticsHookCatalog.find(entry.hookTargetId));
            }
        }

        assertEquals(expected, actual);
        assertEquals(HookTargetIds.all().size(), DiagnosticsHookCatalog.physicalHooks().size());
        assertEquals(3, DiagnosticsHookCatalog.runtimeRows().size());
        assertEquals(HookTargetIds.all().size() + 3, DiagnosticsHookCatalog.all().size());
    }

    @Test
    public void processOwnershipMatchesInstalledHookProcesses() {
        for (DiagnosticsHookCatalog.Entry entry : DiagnosticsHookCatalog.physicalHooks()) {
            assertEquals(DiagnosticsHookCatalog.PROCESS_SYSTEM_SERVER, entry.expectedProcessId);
            assertEquals(DiagnosticsHookCatalog.PROCESS_SYSTEM_SERVER,
                    HookTargetIds.expectedProcessId(entry.hookTargetId));
        }
        assertEquals("", HookTargetIds.expectedProcessId("unknown_target"));
    }

    @Test
    public void runtimeRowsCoverProcessConfigAndIdentityForSystemServer() {
        Set<String> expected = new LinkedHashSet<>();
        expected.add(DiagnosticsHookCatalog.PROCESS_SYSTEM_SERVER
                + ":" + DiagnosticsTargetIds.RUNTIME_PROCESS);
        expected.add(DiagnosticsHookCatalog.PROCESS_SYSTEM_SERVER
                + ":" + DiagnosticsTargetIds.RUNTIME_CONFIG);
        expected.add(DiagnosticsHookCatalog.PROCESS_SYSTEM_SERVER
                + ":" + DiagnosticsTargetIds.RUNTIME_IDENTITY);

        Set<String> actual = new LinkedHashSet<>();
        for (DiagnosticsHookCatalog.Entry entry : DiagnosticsHookCatalog.runtimeRows()) {
            assertTrue(entry.isRuntime());
            actual.add(entry.expectedProcessId + ":" + entry.hookTargetId);
        }

        assertEquals(expected, actual);
    }
}
