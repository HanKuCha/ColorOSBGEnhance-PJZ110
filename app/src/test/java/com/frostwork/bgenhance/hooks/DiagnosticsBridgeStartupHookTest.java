package com.frostwork.bgenhance.hooks;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

import android.content.pm.ApplicationInfo;
import android.content.pm.ProviderInfo;
import android.os.Process;
import com.android.server.am.ContentProviderRecord;
import com.android.server.am.OplusAppStartupManager;
import com.android.server.am.ProcessRecord;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import org.junit.Test;

public final class DiagnosticsBridgeStartupHookTest {
    private static final String MODULE_PACKAGE = "com.frostwork.bgenhance";
    private static final String PROVIDER_CLASS =
            "com.frostwork.bgenhance.ModuleBridgeProvider";
    private static final String PROVIDER_AUTHORITY =
            "com.frostwork.bgenhance.bridge";
    private static final String XPOSED_PROVIDER_CLASS =
            "io.github.libxposed.service.XposedProvider";
    private static final String XPOSED_PROVIDER_AUTHORITY =
            "com.frostwork.bgenhance.XposedService";

    @Test
    public void acceptsOnlyExactFiveParameterBooleanAbi() throws Exception {
        Method exact = OplusAppStartupManager.class.getDeclaredMethod(
                "shouldPreventStartProvider",
                ProcessRecord.class,
                ContentProviderRecord.class,
                ApplicationInfo.class,
                String.class,
                int.class);
        Method wrapper = OplusAppStartupManager.class.getDeclaredMethod(
                "shouldPreventStartProvider",
                ProcessRecord.class,
                ContentProviderRecord.class,
                ApplicationInfo.class,
                String.class);

        assertTrue(DiagnosticsBridgeStartupHook.matchesTarget(exact));
        assertFalse(DiagnosticsBridgeStartupHook.matchesTarget(wrapper));
        assertFalse(DiagnosticsBridgeStartupHook.matchesTarget(
                WrongReturn.class.getDeclaredMethods()[0]));
        assertFalse(DiagnosticsBridgeStartupHook.matchesTarget(
                StaticTarget.class.getDeclaredMethods()[0]));
    }

    @Test
    public void matchesOnlyExactSystemDiagnosticsProviderIdentity() {
        assertTrue(DiagnosticsBridgeStartupHook.matchesIdentity(
                Process.SYSTEM_UID, MODULE_PACKAGE, PROVIDER_CLASS, PROVIDER_AUTHORITY));
        assertTrue(DiagnosticsBridgeStartupHook.matchesIdentity(
                Process.SYSTEM_UID, MODULE_PACKAGE, PROVIDER_CLASS,
                "other;" + PROVIDER_AUTHORITY));

        assertFalse(DiagnosticsBridgeStartupHook.matchesIdentity(
                Process.ROOT_UID, MODULE_PACKAGE, PROVIDER_CLASS, PROVIDER_AUTHORITY));
        assertFalse(DiagnosticsBridgeStartupHook.matchesIdentity(
                10_044, MODULE_PACKAGE, PROVIDER_CLASS, PROVIDER_AUTHORITY));
        assertFalse(DiagnosticsBridgeStartupHook.matchesIdentity(
                Process.SYSTEM_UID, "com.example.other", PROVIDER_CLASS, PROVIDER_AUTHORITY));
        assertFalse(DiagnosticsBridgeStartupHook.matchesIdentity(
                Process.SYSTEM_UID, MODULE_PACKAGE,
                "com.example.OtherProvider", PROVIDER_AUTHORITY));
        assertFalse(DiagnosticsBridgeStartupHook.matchesIdentity(
                Process.SYSTEM_UID, MODULE_PACKAGE, PROVIDER_CLASS,
                PROVIDER_AUTHORITY + ".other"));
        assertFalse(DiagnosticsBridgeStartupHook.matchesIdentity(
                Process.SYSTEM_UID, null, PROVIDER_CLASS, PROVIDER_AUTHORITY));
        assertFalse(DiagnosticsBridgeStartupHook.matchesIdentity(
                Process.SYSTEM_UID, MODULE_PACKAGE, PROVIDER_CLASS, null));
    }

    @Test
    public void matchesOnlyExactPrivilegedXposedServiceProviderIdentity() {
        assertTrue(DiagnosticsBridgeStartupHook.matchesIdentity(
                Process.SYSTEM_UID, MODULE_PACKAGE,
                XPOSED_PROVIDER_CLASS, XPOSED_PROVIDER_AUTHORITY));
        assertTrue(DiagnosticsBridgeStartupHook.matchesIdentity(
                Process.ROOT_UID, MODULE_PACKAGE,
                XPOSED_PROVIDER_CLASS, XPOSED_PROVIDER_AUTHORITY));
        assertTrue(DiagnosticsBridgeStartupHook.matchesIdentity(
                Process.SYSTEM_UID, MODULE_PACKAGE,
                XPOSED_PROVIDER_CLASS, "other;" + XPOSED_PROVIDER_AUTHORITY));

        assertFalse(DiagnosticsBridgeStartupHook.matchesIdentity(
                10_044, MODULE_PACKAGE, XPOSED_PROVIDER_CLASS, XPOSED_PROVIDER_AUTHORITY));
        assertFalse(DiagnosticsBridgeStartupHook.matchesIdentity(
                Process.SYSTEM_UID, "com.example.other",
                XPOSED_PROVIDER_CLASS, XPOSED_PROVIDER_AUTHORITY));
        assertFalse(DiagnosticsBridgeStartupHook.matchesIdentity(
                Process.SYSTEM_UID, MODULE_PACKAGE,
                XPOSED_PROVIDER_CLASS, PROVIDER_AUTHORITY));
        assertFalse(DiagnosticsBridgeStartupHook.matchesIdentity(
                Process.SYSTEM_UID, MODULE_PACKAGE,
                PROVIDER_CLASS, XPOSED_PROVIDER_AUTHORITY));
        assertFalse(DiagnosticsBridgeStartupHook.matchesIdentity(
                Process.SYSTEM_UID, MODULE_PACKAGE,
                XPOSED_PROVIDER_CLASS, XPOSED_PROVIDER_AUTHORITY + ".other"));
        assertFalse(DiagnosticsBridgeStartupHook.matchesIdentity(
                Process.SYSTEM_UID, MODULE_PACKAGE, XPOSED_PROVIDER_CLASS, null));
    }

    @Test
    public void bypassesTargetWithoutProceedAndPassesOthersExactlyOnce() throws Throwable {
        ChainRecorder allowed = new ChainRecorder();
        assertEquals(Boolean.FALSE,
                DiagnosticsBridgeStartupHook.complete(allowed.call(), true));
        assertEquals(0, allowed.proceedCount);

        ChainRecorder unrelated = new ChainRecorder();
        assertSame(unrelated.result,
                DiagnosticsBridgeStartupHook.complete(unrelated.call(), false));
        assertEquals(1, unrelated.proceedCount);
    }

    @Test
    public void exposesProviderAccessorFailureAsFailOpenInstallation() {
        assertEquals("UNSUPPORTED_CLASS", DiagnosticsBridgeStartupHook.status(-1, true));
        assertEquals("UNSUPPORTED_SIGNATURE", DiagnosticsBridgeStartupHook.status(0, true));
        assertEquals("INSTALLED:1", DiagnosticsBridgeStartupHook.status(1, true));
        assertEquals(
                "UNSUPPORTED_SIGNATURE:EXPECTED=1:FOUND=2",
                DiagnosticsBridgeStartupHook.status(2, true));
        assertEquals(
                "FAILED_FAIL_OPEN:PROVIDER_INFO_ACCESSOR:INSTALLED=1",
                DiagnosticsBridgeStartupHook.status(1, false));
    }

    @Test
    public void resolvesInfoAndFallsBackToInstanceProviderInfoField() throws Exception {
        Field legacy = DiagnosticsBridgeStartupHook.resolveProviderInfoField(
                ContentProviderRecord.class);
        assertNotNull(legacy);
        assertEquals("info", legacy.getName());
        assertEquals(ProviderInfo.class, legacy.getType());

        Field modern = DiagnosticsBridgeStartupHook.resolveProviderInfoField(
                ModernProviderRecord.class);
        assertNotNull(modern);
        assertEquals("mProviderInfo", modern.getName());
        ProviderInfo expected = new ProviderInfo();
        expected.name = PROVIDER_CLASS;
        expected.authority = PROVIDER_AUTHORITY;
        ModernProviderRecord record = new ModernProviderRecord(expected);
        assertSame(expected, modern.get(record));

        Field fallbackFromInvalidInfo = DiagnosticsBridgeStartupHook.resolveProviderInfoField(
                WrongInfoWithValidModernRecord.class);
        assertNotNull(fallbackFromInvalidInfo);
        assertEquals("mProviderInfo", fallbackFromInvalidInfo.getName());

        Field fallbackFromStaticInfo = DiagnosticsBridgeStartupHook.resolveProviderInfoField(
                StaticInfoWithValidModernRecord.class);
        assertNotNull(fallbackFromStaticInfo);
        assertEquals("mProviderInfo", fallbackFromStaticInfo.getName());

        assertNull(DiagnosticsBridgeStartupHook.resolveProviderInfoField(
                StaticModernProviderRecord.class));
        assertNull(DiagnosticsBridgeStartupHook.resolveProviderInfoField(
                WrongTypeModernProviderRecord.class));
        assertNull(DiagnosticsBridgeStartupHook.resolveProviderInfoField(
                MissingProviderInfoRecord.class));
        assertNull(DiagnosticsBridgeStartupHook.resolveProviderInfoField(null));
    }

    @Test
    public void rejectsCloneUserAndMismatchedProviderPackage() {
        ApplicationInfo user0App = new ApplicationInfo();
        user0App.packageName = MODULE_PACKAGE;
        user0App.uid = 10_200;

        ProviderInfo bridgeProvider = new ProviderInfo();
        bridgeProvider.packageName = MODULE_PACKAGE;
        bridgeProvider.name = PROVIDER_CLASS;
        bridgeProvider.authority = PROVIDER_AUTHORITY;
        bridgeProvider.applicationInfo = user0App;

        assertTrue(DiagnosticsBridgeStartupHook.isDiagnosticsBridgeProvider(
                Process.SYSTEM_UID, bridgeProvider));

        ApplicationInfo cloneApp = new ApplicationInfo();
        cloneApp.packageName = MODULE_PACKAGE;
        cloneApp.uid = 999 * 100_000 + 10_200;
        assertFalse(DiagnosticsBridgeStartupHook.isDiagnosticsBridgeRequest(
                Process.SYSTEM_UID, cloneApp, bridgeProvider));

        ProviderInfo spoofedPackage = new ProviderInfo();
        spoofedPackage.packageName = "com.example.spoof";
        spoofedPackage.name = PROVIDER_CLASS;
        spoofedPackage.authority = PROVIDER_AUTHORITY;
        spoofedPackage.applicationInfo = user0App;
        assertFalse(DiagnosticsBridgeStartupHook.isDiagnosticsBridgeProvider(
                Process.SYSTEM_UID, spoofedPackage));
    }

    @Test
    public void matchesContentProviderHelperExtSignatures() throws Exception {
        Method hookHans = FakeContentProviderHelperExt.class.getDeclaredMethod(
                "hookHansProviderIfNeeded",
                ProviderInfo.class,
                int.class,
                int.class,
                String.class,
                ContentProviderRecord.class);
        assertTrue(DiagnosticsBridgeStartupHook.matchesHookHansProvider(hookHans));
        assertFalse(DiagnosticsBridgeStartupHook.matchesInterceptStartProvider(hookHans));
    }

    private static final class FakeContentProviderHelperExt {
        public boolean hookHansProviderIfNeeded(
                ProviderInfo info,
                int callingPid,
                int callingUid,
                String callingPackage,
                ContentProviderRecord cpr) {
            return false;
        }
    }

    private static final class ModernProviderRecord {
        private final ProviderInfo mProviderInfo;

        private ModernProviderRecord(ProviderInfo info) {
            this.mProviderInfo = info;
        }
    }

    private static final class WrongInfoWithValidModernRecord {
        private Object info;
        private ProviderInfo mProviderInfo;
    }

    private static final class StaticInfoWithValidModernRecord {
        private static ProviderInfo info;
        private ProviderInfo mProviderInfo;
    }

    private static final class StaticModernProviderRecord {
        private static ProviderInfo mProviderInfo;
    }

    private static final class WrongTypeModernProviderRecord {
        private Object mProviderInfo;
    }

    private static final class MissingProviderInfoRecord {
        private Object other;
    }

    private static final class ChainRecorder {
        private final Object result = new Object();
        private int proceedCount;

        DiagnosticsBridgeStartupHook.OriginalCall call() {
            return () -> {
                proceedCount++;
                return result;
            };
        }
    }

    private static final class WrongReturn {
        public void shouldPreventStartProvider(
                ProcessRecord process,
                ContentProviderRecord provider,
                ApplicationInfo applicationInfo,
                String callingPackage,
                int callingUid) {}
    }

    private static final class StaticTarget {
        public static boolean shouldPreventStartProvider(
                ProcessRecord process,
                ContentProviderRecord provider,
                ApplicationInfo applicationInfo,
                String callingPackage,
                int callingUid) {
            return true;
        }
    }
}
