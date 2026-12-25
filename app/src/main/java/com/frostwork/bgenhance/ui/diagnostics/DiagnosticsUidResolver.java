package com.frostwork.bgenhance.ui.diagnostics;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.os.Build;
import android.os.Process;
import android.os.SystemClock;
import com.frostwork.bgenhance.residency.model.AppInstanceKey;
import com.frostwork.bgenhance.ui.residency.ResidencyAppCatalog;
import com.frostwork.bgenhance.ui.residency.ResidencyAppItem;
import com.frostwork.bgenhance.ui.residency.ResidencyAppSafety;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeSet;

/** Resolves diagnostic UIDs away from Hook and main threads. */
final class DiagnosticsUidResolver implements AutoCloseable {
    private static final int MAX_CACHE_ENTRIES = 512;
    private static final int PER_USER_RANGE = AppInstanceKey.PER_USER_RANGE;

    interface ApplicationLookup {
        ResidencyAppItem load(String packageName, int userId);
    }
    private static final int FIRST_APPLICATION_UID = 10_000;
    private static final int LAST_APPLICATION_UID = 19_999;
    private static final int FIRST_SDK_SANDBOX_UID = 20_000;
    private static final int LAST_SDK_SANDBOX_UID = 29_999;
    private static final int FIRST_APP_ZYGOTE_UID = 90_000;
    private static final int LAST_APP_ZYGOTE_UID = 98_999;
    private static final int FIRST_ISOLATED_UID = 99_000;
    private static final int LAST_ISOLATED_UID = 99_999;
    private static final long RESOLVED_CACHE_MILLIS = 5 * 60_000L;
    private static final long UNKNOWN_CACHE_MILLIS = 5_000L;
    private static final long FAILURE_CACHE_MILLIS = 2_000L;

    private final Object lock = new Object();
    private final Context context;
    private final PackageManager packageManager;
    private final ResidencyAppCatalog applicationCatalog;
    private final ApplicationLookup applicationLookup;
    private final LinkedHashMap<Integer, CacheEntry> cache =
            new LinkedHashMap<>();
    private long cacheEpoch;
    private final BroadcastReceiver packageChanges = new BroadcastReceiver() {
        @Override
        public void onReceive(Context ignored, Intent intent) {
            clearCache();
        }
    };
    private boolean receiverRegistered;
    private boolean closed;

    DiagnosticsUidResolver(Context context) {
        this(context, null);
    }

    DiagnosticsUidResolver(Context context, ApplicationLookup applicationLookup) {
        Context requested = Objects.requireNonNull(context, "context");
        Context applicationContext = requested.getApplicationContext();
        this.context = applicationContext == null ? requested : applicationContext;
        this.packageManager = this.context.getPackageManager();
        this.applicationCatalog = new ResidencyAppCatalog(this.context);
        this.applicationLookup = applicationLookup != null
                ? applicationLookup : this::lookupInstalledApplication;
        registerPackageChanges();
    }

    DiagnosticsDataSource.UidResolutionPage resolve(Set<Integer> requestedUids) {
        if (requestedUids == null || requestedUids.isEmpty()) {
            return DiagnosticsDataSource.UidResolutionPage.success(Collections.emptyMap());
        }
        TreeSet<Integer> uids = new TreeSet<>();
        for (Integer uid : requestedUids) {
            if (uid != null && uid >= 0) uids.add(uid);
        }
        LinkedHashMap<Integer, DiagnosticsDataSource.UidResolution> result =
                new LinkedHashMap<>();
        for (int uid : uids) {
            if (Thread.currentThread().isInterrupted()) {
                throw new java.util.concurrent.CancellationException(
                        "UID resolution cancelled");
            }
            result.put(uid, resolveOne(uid));
        }
        return DiagnosticsDataSource.UidResolutionPage.success(result);
    }

    @Override
    public void close() {
        boolean unregister;
        synchronized (lock) {
            if (closed) return;
            closed = true;
            cache.clear();
            unregister = receiverRegistered;
            receiverRegistered = false;
        }
        if (unregister) {
            try {
                context.unregisterReceiver(packageChanges);
            } catch (RuntimeException ignored) {
                // Receiver teardown is best effort during Activity destruction.
            }
        }
    }

    static DiagnosticsDataSource.UidKind classifyUid(int uid) {
        if (uid < 0) return DiagnosticsDataSource.UidKind.UNKNOWN;
        int appId = uid % PER_USER_RANGE;
        if (appId < FIRST_APPLICATION_UID) {
            return DiagnosticsDataSource.UidKind.SYSTEM_UID;
        }
        if (appId >= FIRST_SDK_SANDBOX_UID && appId <= LAST_SDK_SANDBOX_UID) {
            return DiagnosticsDataSource.UidKind.SDK_SANDBOX_UID;
        }
        if (appId >= FIRST_APP_ZYGOTE_UID && appId <= LAST_APP_ZYGOTE_UID) {
            return DiagnosticsDataSource.UidKind.APP_ZYGOTE_UID;
        }
        if (appId >= FIRST_ISOLATED_UID && appId <= LAST_ISOLATED_UID) {
            return DiagnosticsDataSource.UidKind.ISOLATED_UID;
        }
        if (appId > LAST_APPLICATION_UID) {
            return DiagnosticsDataSource.UidKind.UNKNOWN;
        }
        return DiagnosticsDataSource.UidKind.SINGLE_APPLICATION;
    }

    private DiagnosticsDataSource.UidResolution resolveOne(int uid) {
        long epoch;
        synchronized (lock) {
            CacheEntry cached = cache.get(uid);
            long now = SystemClock.elapsedRealtime();
            if (cached != null && cached.expiresAt > now) return cached.resolution;
            if (cached != null) cache.remove(uid);
            if (closed) {
                return DiagnosticsDataSource.UidResolution.classified(
                        uid, DiagnosticsDataSource.UidKind.UNKNOWN);
            }
            epoch = cacheEpoch;
        }

        DiagnosticsDataSource.UidResolution resolved = resolveUncached(uid);
        synchronized (lock) {
            if (!closed && cacheEpoch == epoch) {
                cache.put(uid, new CacheEntry(
                        resolved,
                        SystemClock.elapsedRealtime() + cacheDuration(resolved.kind)));
                while (cache.size() > MAX_CACHE_ENTRIES) {
                    Integer eldest = cache.keySet().iterator().next();
                    cache.remove(eldest);
                }
            }
        }
        return resolved;
    }

    private DiagnosticsDataSource.UidResolution resolveUncached(int uid) {
        DiagnosticsDataSource.UidKind uidKind = classifyUid(uid);
        if (uidKind == DiagnosticsDataSource.UidKind.APP_ZYGOTE_UID
                || uidKind == DiagnosticsDataSource.UidKind.ISOLATED_UID
                || uidKind == DiagnosticsDataSource.UidKind.SDK_SANDBOX_UID) {
            return DiagnosticsDataSource.UidResolution.classified(uid, uidKind);
        }
        try {
            String[] packageArray = packageManager.getPackagesForUid(uid);
            if (packageArray == null || packageArray.length == 0) {
                return resolveNonCurrentUserUidFallback(uid, uidKind);
            }
            LinkedHashSet<String> packageNames = new LinkedHashSet<>();
            for (String packageName : packageArray) {
                if (packageName != null && !packageName.trim().isEmpty()) {
                    packageNames.add(packageName.trim());
                }
            }
            if (packageNames.isEmpty()) {
                return resolveNonCurrentUserUidFallback(uid, uidKind);
            }
            ArrayList<String> sortedPackages = new ArrayList<>(packageNames);
            Collections.sort(sortedPackages);
            ArrayList<DiagnosticsDataSource.ResolvedApplication> applications =
                    new ArrayList<>(sortedPackages.size());
            boolean shared = sortedPackages.size() > 1;
            for (String packageName : sortedPackages) {
                applications.add(resolveApplication(packageName, uid, !shared));
            }
            if (uidKind == DiagnosticsDataSource.UidKind.SYSTEM_UID) {
                return DiagnosticsDataSource.UidResolution.classified(
                        uid, uidKind, applications);
            }
            return shared
                    ? DiagnosticsDataSource.UidResolution.shared(uid, applications)
                    : DiagnosticsDataSource.UidResolution.single(uid, applications.get(0));
        } catch (RuntimeException error) {
            return DiagnosticsDataSource.UidResolution.classified(
                    uid, DiagnosticsDataSource.UidKind.RESOLUTION_FAILED);
        }
    }

    /**
     * Resolves clone/profile UIDs (e.g. ColorOS user 999) when {@code PackageManager
     * .getPackagesForUid(uid)} returns {@code null} across users, by mapping the shared
     * {@code appId} in the current user and verifying the exact full UID in the target user
     * via {@link ApplicationLookup}.
     */
    private DiagnosticsDataSource.UidResolution resolveNonCurrentUserUidFallback(
            int uid, DiagnosticsDataSource.UidKind uidKind) {
        if (uid < 0 || isCurrentUserUid(uid)
                || uidKind == DiagnosticsDataSource.UidKind.SYSTEM_UID) {
            return DiagnosticsDataSource.UidResolution.classified(
                    uid, DiagnosticsDataSource.UidKind.UNKNOWN);
        }
        int currentUser = Process.myUid() / PER_USER_RANGE;
        int currentUserBaseUid = currentUser * PER_USER_RANGE + (uid % PER_USER_RANGE);
        String[] basePackages = packageManager.getPackagesForUid(currentUserBaseUid);
        if (basePackages == null || basePackages.length == 0) {
            return DiagnosticsDataSource.UidResolution.classified(
                    uid, DiagnosticsDataSource.UidKind.UNKNOWN);
        }
        LinkedHashSet<String> candidates = new LinkedHashSet<>();
        for (String pkg : basePackages) {
            if (pkg != null && !pkg.trim().isEmpty()) candidates.add(pkg.trim());
        }
        if (candidates.isEmpty()) {
            return DiagnosticsDataSource.UidResolution.classified(
                    uid, DiagnosticsDataSource.UidKind.UNKNOWN);
        }
        ArrayList<String> sortedCandidates = new ArrayList<>(candidates);
        Collections.sort(sortedCandidates);
        boolean baseShared = sortedCandidates.size() > 1;
        ArrayList<DiagnosticsDataSource.ResolvedApplication> confirmed = new ArrayList<>();
        for (String pkg : sortedCandidates) {
            DiagnosticsDataSource.ResolvedApplication resolved =
                    resolveApplication(pkg, uid, !baseShared);
            if (resolved.identityConfirmed) {
                confirmed.add(resolved);
            }
        }
        if (confirmed.isEmpty()) {
            return DiagnosticsDataSource.UidResolution.classified(
                    uid, DiagnosticsDataSource.UidKind.UNKNOWN);
        }
        if (confirmed.size() == 1) {
            return DiagnosticsDataSource.UidResolution.single(uid, confirmed.get(0));
        }
        return DiagnosticsDataSource.UidResolution.shared(uid, confirmed);
    }

    private ResidencyAppItem lookupInstalledApplication(String packageName, int userId) {
        if (!AppInstanceKey.isRepresentableUserId(userId)) return null;
        if (isCurrentProcessUser(userId)) return lookupCurrentUser(packageName, userId);
        try {
            return applicationCatalog.loadSingle(packageName, userId);
        } catch (RuntimeException ignored) {
            return null;
        }
    }

    private ResidencyAppItem lookupCurrentUser(String packageName, int userId) {
        try {
            ApplicationInfo info = packageManager.getApplicationInfo(packageName, 0);
            if (info == null || info.packageName == null || info.uid < 0
                    || info.uid / PER_USER_RANGE != userId
                    || !packageName.equals(info.packageName)) {
                return null;
            }
            String label = packageName;
            CharSequence loaded = info.loadLabel(packageManager);
            if (loaded != null && loaded.length() > 0) label = loaded.toString();
            int systemMask = ApplicationInfo.FLAG_SYSTEM
                    | ApplicationInfo.FLAG_UPDATED_SYSTEM_APP;
            return new ResidencyAppItem(
                    label,
                    info.packageName,
                    userId,
                    info.uid,
                    true,
                    (info.flags & systemMask) != 0,
                    false,
                    ResidencyAppSafety.inspect(context, packageName),
                    null);
        } catch (PackageManager.NameNotFoundException | RuntimeException ignored) {
            return null;
        }
    }

    private static boolean isCurrentProcessUser(int userId) {
        int uid = Process.myUid();
        return uid >= 0 && uid / PER_USER_RANGE == userId;
    }

    private DiagnosticsDataSource.ResolvedApplication resolveApplication(
            String packageName, int requestedUid, boolean allowManagement) {
        String label = packageName;
        boolean currentUser = isCurrentUserUid(requestedUid);
        int userId = requestedUid / PER_USER_RANGE;
        boolean identityConfirmed = false;
        boolean safeToManage = false;
        try {
            ResidencyAppItem item = applicationLookup.load(packageName, userId);
            identityConfirmed = item != null && item.installed()
                    && packageName.equals(item.packageName())
                    && item.userId() == userId && item.uid() == requestedUid;
            if (identityConfirmed) {
                label = item.label();
                safeToManage = !item.safety().isRestricted();
            }
        } catch (RuntimeException ignored) {
            // Full UID membership remains available when profile metadata cannot be read.
        }
        return new DiagnosticsDataSource.ResolvedApplication(
                packageName, userId, label, allowManagement && safeToManage,
                currentUser, identityConfirmed);
    }

    private void clearCache() {
        synchronized (lock) {
            cacheEpoch++;
            cache.clear();
        }
    }

    private static boolean isCurrentUserUid(int uid) {
        return uid >= 0
                && uid / PER_USER_RANGE == Process.myUid() / PER_USER_RANGE;
    }

    private static long cacheDuration(DiagnosticsDataSource.UidKind kind) {
        if (kind == DiagnosticsDataSource.UidKind.RESOLUTION_FAILED) {
            return FAILURE_CACHE_MILLIS;
        }
        if (kind == DiagnosticsDataSource.UidKind.UNKNOWN) {
            return UNKNOWN_CACHE_MILLIS;
        }
        return RESOLVED_CACHE_MILLIS;
    }

    private static final class CacheEntry {
        final DiagnosticsDataSource.UidResolution resolution;
        final long expiresAt;

        CacheEntry(DiagnosticsDataSource.UidResolution resolution, long expiresAt) {
            this.resolution = Objects.requireNonNull(resolution, "resolution");
            this.expiresAt = expiresAt;
        }
    }

    private void registerPackageChanges() {
        IntentFilter filter = new IntentFilter();
        filter.addAction(Intent.ACTION_PACKAGE_ADDED);
        filter.addAction(Intent.ACTION_PACKAGE_REMOVED);
        filter.addAction(Intent.ACTION_PACKAGE_CHANGED);
        filter.addAction(Intent.ACTION_PACKAGE_REPLACED);
        filter.addAction(Intent.ACTION_PACKAGE_FULLY_REMOVED);
        filter.addDataScheme("package");
        try {
            if (Build.VERSION.SDK_INT >= 33) {
                context.registerReceiver(
                        packageChanges, filter, Context.RECEIVER_NOT_EXPORTED);
            } else {
                context.registerReceiver(packageChanges, filter);
            }
            synchronized (lock) {
                if (!closed) receiverRegistered = true;
            }
        } catch (RuntimeException ignored) {
            // A short-lived cache remains correct for the current package snapshot.
        }
    }
}
