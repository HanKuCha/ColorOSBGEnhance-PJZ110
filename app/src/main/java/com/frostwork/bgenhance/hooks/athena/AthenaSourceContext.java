package com.frostwork.bgenhance.hooks.athena;

import android.content.pm.ApplicationInfo;
import android.os.Build;
import com.frostwork.bgenhance.BuildConfig;
import java.io.File;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

/**
 * Immutable description of Athena's on-disk package sources, cache location, and runtime
 * fingerprint used for cached and dynamic DEX/VDEX ABI resolution.
 */
public final class AthenaSourceContext {
    private final List<File> apkFiles;
    private final File cacheDir;
    private final List<String> preferredAbis;
    private final String buildFingerprint;
    private final int moduleVersionCode;
    private final String savedProfileJson;

    private AthenaSourceContext(
            List<File> apkFiles,
            File cacheDir,
            List<String> preferredAbis,
            String buildFingerprint,
            int moduleVersionCode,
            String savedProfileJson) {
        this.apkFiles = Collections.unmodifiableList(new ArrayList<>(apkFiles));
        this.cacheDir = cacheDir;
        this.preferredAbis = Collections.unmodifiableList(new ArrayList<>(preferredAbis));
        this.buildFingerprint = buildFingerprint == null ? "" : buildFingerprint;
        this.moduleVersionCode = Math.max(0, moduleVersionCode);
        this.savedProfileJson =
                savedProfileJson == null || savedProfileJson.isEmpty() ? null : savedProfileJson;
    }

    public static AthenaSourceContext fromApplicationInfo(
            ApplicationInfo info, String savedProfileJson) {
        if (info == null) return null;
        return fromPaths(
                info.sourceDir,
                info.splitSourceDirs,
                preferredDataDir(info),
                savedProfileJson);
    }

    public static AthenaSourceContext fromPaths(
            String sourceDir,
            String[] splitSourceDirs,
            String dataDir,
            String savedProfileJson) {
        List<File> apks = collectApkFiles(sourceDir, splitSourceDirs);
        if (apks.isEmpty()) return null;
        File cacheDir = resolveCacheDir(dataDir);
        return new AthenaSourceContext(
                apks,
                cacheDir,
                defaultSupportedAbis(),
                safeBuildFingerprint(),
                BuildConfig.VERSION_CODE,
                savedProfileJson);
    }

    static AthenaSourceContext forTesting(
            List<File> apkFiles,
            File cacheDir,
            List<String> preferredAbis,
            String buildFingerprint,
            int moduleVersionCode,
            String savedProfileJson) {
        return new AthenaSourceContext(
                apkFiles == null ? Collections.emptyList() : apkFiles,
                cacheDir,
                preferredAbis == null ? Collections.emptyList() : preferredAbis,
                buildFingerprint,
                moduleVersionCode,
                savedProfileJson);
    }

    public List<File> apkFiles() { return apkFiles; }
    public File cacheDir() { return cacheDir; }
    public List<String> preferredAbis() { return preferredAbis; }
    public String buildFingerprint() { return buildFingerprint; }
    public int moduleVersionCode() { return moduleVersionCode; }
    public String savedProfileJson() { return savedProfileJson; }

    public boolean hasApkSources() {
        return !apkFiles.isEmpty();
    }

    public String sourceDirOrNull() {
        return apkFiles.isEmpty() ? null : apkFiles.get(0).getPath();
    }

    public String[] splitSourceDirsOrNull() {
        if (apkFiles.size() <= 1) return null;
        String[] splits = new String[apkFiles.size() - 1];
        for (int i = 1; i < apkFiles.size(); i++) {
            splits[i - 1] = apkFiles.get(i).getPath();
        }
        return splits;
    }

    public String cacheDataDirOrNull() {
        if (cacheDir == null) return null;
        File parent = cacheDir.getParentFile();
        return parent == null ? cacheDir.getPath() : parent.getPath();
    }

    private static List<File> collectApkFiles(String sourceDir, String[] splitSourceDirs) {
        List<File> files = new ArrayList<>();
        if (sourceDir != null && !sourceDir.isEmpty()) {
            files.add(new File(sourceDir));
        }
        if (splitSourceDirs != null) {
            for (String split : splitSourceDirs) {
                if (split != null && !split.isEmpty()) {
                    files.add(new File(split));
                }
            }
        }
        return files;
    }

    private static String preferredDataDir(ApplicationInfo info) {
        if (info.deviceProtectedDataDir != null && !info.deviceProtectedDataDir.isEmpty()) {
            return info.deviceProtectedDataDir;
        }
        if (info.dataDir != null && !info.dataDir.isEmpty()) {
            return info.dataDir;
        }
        return null;
    }

    private static File resolveCacheDir(String dataDir) {
        if (dataDir == null || dataDir.isEmpty()) return null;
        return new File(dataDir, "code_cache");
    }

    private static List<String> defaultSupportedAbis() {
        try {
            String[] abis = Build.SUPPORTED_ABIS;
            if (abis != null && abis.length > 0) {
                return Arrays.asList(abis);
            }
        } catch (Throwable ignored) {}
        return Collections.emptyList();
    }

    private static String safeBuildFingerprint() {
        try {
            return Build.FINGERPRINT == null ? "" : Build.FINGERPRINT;
        } catch (Throwable ignored) {
            return "";
        }
    }
}
