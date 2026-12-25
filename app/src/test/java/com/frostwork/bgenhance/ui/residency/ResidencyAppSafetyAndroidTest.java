package com.frostwork.bgenhance.ui.residency;

import static org.junit.Assert.assertEquals;

import android.app.Application;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageInfo;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import org.robolectric.shadow.api.Shadow;
import org.robolectric.shadows.ShadowPackageManager;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 34, application = Application.class)
public final class ResidencyAppSafetyAndroidTest {
    @Test
    public void sharedUidCannotBeConfiguredAsOneIndependentApplication() {
        Application application = RuntimeEnvironment.getApplication();
        install(application, "com.example.shared.one", 10_777);
        install(application, "com.example.shared.two", 10_777);

        assertEquals(
                ResidencyAppSafety.Restriction.SHARED_UID,
                ResidencyAppSafety.inspect(application, "com.example.shared.one")
                        .restriction());
    }

    @Test
    public void cloneWithSharedUserIdManifestIsRejectedAsSharedUid() {
        Application application = RuntimeEnvironment.getApplication();
        install(application, "com.example.clone.shared", 10_801, "com.example.shared.id");

        ApplicationInfo cloneInfo = new ApplicationInfo();
        cloneInfo.packageName = "com.example.clone.shared";
        cloneInfo.uid = 99_910_801;

        assertEquals(
                ResidencyAppSafety.Restriction.SHARED_UID,
                ResidencyAppSafety.inspect(application, cloneInfo).restriction());
    }

    @Test
    public void cloneWithUnverifiablePackageInfoFailsClosed() {
        Application application = RuntimeEnvironment.getApplication();
        ApplicationInfo unknownClone = new ApplicationInfo();
        unknownClone.packageName = "com.example.clone.unverifiable";
        unknownClone.uid = 99_910_802;

        assertEquals(
                ResidencyAppSafety.Restriction.IDENTITY_UNAVAILABLE,
                ResidencyAppSafety.inspect(application, unknownClone).restriction());
    }

    @Test
    public void cloneWithVerifiedNonSharedUserZeroPackageIsAllowed() {
        Application application = RuntimeEnvironment.getApplication();
        install(application, "com.example.clone.clean", 10_803, null);

        ApplicationInfo cloneInfo = new ApplicationInfo();
        cloneInfo.packageName = "com.example.clone.clean";
        cloneInfo.uid = 99_910_803;

        assertEquals(
                ResidencyAppSafety.Restriction.NONE,
                ResidencyAppSafety.inspect(application, cloneInfo).restriction());
    }

    private static void install(Application application, String packageName, int uid) {
        install(application, packageName, uid, null);
    }

    private static void install(
            Application application, String packageName, int uid, String sharedUserId) {
        PackageInfo packageInfo = new PackageInfo();
        packageInfo.packageName = packageName;
        packageInfo.sharedUserId = sharedUserId;
        packageInfo.applicationInfo = new ApplicationInfo();
        packageInfo.applicationInfo.packageName = packageName;
        packageInfo.applicationInfo.uid = uid;
        ((ShadowPackageManager) Shadow.extract(application.getPackageManager()))
                .installPackage(packageInfo);
    }
}
