package com.frostwork.bgenhance.hooks.athena;

import com.frostwork.bgenhance.hooks.athena.AthenaDexContainerLoader.FileStamp;
import com.frostwork.bgenhance.hooks.athena.AthenaProfileSpec.AccessorSpec;
import com.frostwork.bgenhance.hooks.athena.AthenaProfileSpec.CallerDescriptor;
import com.frostwork.bgenhance.hooks.athena.AthenaProfileSpec.MethodDescriptor;
import com.frostwork.bgenhance.hooks.athena.AthenaTerminalRuntime.Capability;
import com.frostwork.bgenhance.hooks.athena.AthenaTerminalRuntime.SharedMemoryCapability;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * Fingerprinted JSON codec and best-effort disk cache for dynamically resolved Athena profiles.
 * Cached profiles are still verified via exact reflection before any hook is installed.
 */
final class AthenaProfileCache {
    static final String CACHED_PROFILE_ID = "dynamic_cache";
    static final int SCHEMA_VERSION = 1;
    static final String CACHE_FILE_NAME = "bgenhance_athena_profile_v1.json";
    private static final int MAX_CACHE_BYTES = 64 * 1024;
    private static final int MAX_CALLERS = 64;
    private static final int MAX_PARAMS = 32;

    private AthenaProfileCache() {}

    static List<FileStamp> computeSourceStamps(List<File> apkFiles, List<String> preferredAbis) {
        if (apkFiles == null || apkFiles.isEmpty()) return Collections.emptyList();
        List<FileStamp> stamps = new ArrayList<>();
        for (File apk : apkFiles) {
            if (apk == null || !apk.isFile()) continue;
            stamps.add(FileStamp.of(apk));
            File vdex = AthenaDexContainerLoader.findSiblingVdex(apk, preferredAbis);
            if (vdex != null && vdex.isFile()) {
                stamps.add(FileStamp.of(vdex));
            }
        }
        stamps.sort(Comparator.comparing(FileStamp::path));
        return Collections.unmodifiableList(stamps);
    }

    static String encode(Fingerprint fingerprint, AthenaProfileSpec profile) {
        Objects.requireNonNull(fingerprint, "fingerprint");
        Objects.requireNonNull(profile, "profile");
        try {
            JSONObject root = new JSONObject();
            root.put("schema", SCHEMA_VERSION);
            root.put("fingerprint", encodeFingerprint(fingerprint));
            root.put("profile", encodeProfile(profile));
            String json = root.toString();
            byte[] utf8 = json.getBytes(StandardCharsets.UTF_8);
            if (utf8.length > MAX_CACHE_BYTES) return null;
            return json;
        } catch (JSONException | RuntimeException error) {
            return null;
        }
    }

    static AthenaProfileSpec decode(String json, Fingerprint expectedFingerprint) {
        if (json == null || json.isEmpty() || expectedFingerprint == null) return null;
        if (json.getBytes(StandardCharsets.UTF_8).length > MAX_CACHE_BYTES) return null;
        try {
            JSONObject root = new JSONObject(json);
            if (root.optInt("schema", -1) != SCHEMA_VERSION) return null;
            Fingerprint stored = decodeFingerprint(root.optJSONObject("fingerprint"));
            if (!expectedFingerprint.equals(stored)) return null;
            AthenaProfileSpec decoded = decodeProfile(root.optJSONObject("profile"));
            return decoded == null ? null : decoded.withId(CACHED_PROFILE_ID, true);
        } catch (JSONException | IllegalArgumentException error) {
            return null;
        }
    }

    static AthenaProfileSpec readFromDisk(File cacheDir, Fingerprint expectedFingerprint) {
        if (cacheDir == null || expectedFingerprint == null) return null;
        File file = new File(cacheDir, CACHE_FILE_NAME);
        if (!file.isFile() || file.length() <= 0 || file.length() > MAX_CACHE_BYTES) {
            return null;
        }
        try (FileInputStream input = new FileInputStream(file)) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buf = new byte[4096];
            int total = 0;
            int read;
            while ((read = input.read(buf)) != -1) {
                total += read;
                if (total > MAX_CACHE_BYTES) return null;
                out.write(buf, 0, read);
            }
            return decode(new String(out.toByteArray(), StandardCharsets.UTF_8), expectedFingerprint);
        } catch (IOException | SecurityException error) {
            return null;
        }
    }

    static boolean writeToDisk(
            File cacheDir, Fingerprint fingerprint, AthenaProfileSpec profile) {
        if (cacheDir == null || fingerprint == null || profile == null) return false;
        String encoded = encode(fingerprint, profile);
        if (encoded == null) return false;
        byte[] bytes = encoded.getBytes(StandardCharsets.UTF_8);
        if (bytes.length > MAX_CACHE_BYTES) return false;

        File temp = null;
        try {
            if (!cacheDir.isDirectory() && !cacheDir.mkdirs() && !cacheDir.isDirectory()) {
                return false;
            }
            File target = new File(cacheDir, CACHE_FILE_NAME);
            temp = new File(
                    cacheDir,
                    CACHE_FILE_NAME + ".tmp." + System.identityHashCode(Thread.currentThread())
                            + "." + System.nanoTime());
            try (FileOutputStream fos = new FileOutputStream(temp)) {
                fos.write(bytes);
                fos.getFD().sync();
            }
            if (temp.renameTo(target)) {
                temp = null;
                return true;
            }
            // Fallback on filesystems where rename over an existing file fails.
            if (target.exists() && target.delete() && temp.renameTo(target)) {
                temp = null;
                return true;
            }
            return false;
        } catch (IOException | SecurityException error) {
            return false;
        } finally {
            if (temp != null) {
                try {
                    // Best-effort cleanup of incomplete temp cache file.
                    temp.delete();
                } catch (SecurityException ignored) {}
            }
        }
    }

    private static JSONObject encodeFingerprint(Fingerprint fp) throws JSONException {
        JSONObject out = new JSONObject();
        out.put("moduleVersionCode", fp.moduleVersionCode);
        out.put("buildFingerprint", fp.buildFingerprint);
        JSONArray files = new JSONArray();
        for (FileStamp stamp : fp.sourceStamps) {
            JSONObject item = new JSONObject();
            item.put("path", stamp.path());
            item.put("lastModified", stamp.lastModified());
            item.put("size", stamp.size());
            files.put(item);
        }
        out.put("sources", files);
        return out;
    }

    private static Fingerprint decodeFingerprint(JSONObject obj) {
        if (obj == null) return null;
        if (!obj.has("moduleVersionCode") || !obj.has("buildFingerprint")) return null;
        int moduleVersionCode = obj.optInt("moduleVersionCode", -1);
        String buildFingerprint = obj.optString("buildFingerprint", null);
        JSONArray sources = obj.optJSONArray("sources");
        if (moduleVersionCode < 0 || buildFingerprint == null || sources == null) return null;
        List<FileStamp> stamps = new ArrayList<>(sources.length());
        for (int i = 0; i < sources.length(); i++) {
            JSONObject item = sources.optJSONObject(i);
            if (item == null) return null;
            String path = item.optString("path", "");
            long lastModified = item.optLong("lastModified", -1L);
            long size = item.optLong("size", -1L);
            if (path.isEmpty() || lastModified < 0L || size < 0L) return null;
            stamps.add(new FileStamp(path, lastModified, size));
        }
        return new Fingerprint(moduleVersionCode, buildFingerprint, stamps);
    }

    private static JSONObject encodeProfile(AthenaProfileSpec profile) throws JSONException {
        JSONObject out = new JSONObject();
        JSONObject caps = new JSONObject();
        for (Capability cap : Capability.values()) {
            caps.put(cap.name(), encodeMethod(profile.capability(cap)));
        }
        out.put("capabilities", caps);

        JSONArray callers = new JSONArray();
        for (CallerDescriptor caller : profile.callers()) {
            JSONObject item = new JSONObject();
            item.put("label", caller.label());
            item.put("method", encodeMethod(caller.method()));
            callers.put(item);
        }
        out.put("callers", callers);

        JSONObject shared = new JSONObject();
        for (SharedMemoryCapability cap : profile.sharedMemoryCapabilities()) {
            shared.put(cap.name(), encodeMethod(profile.sharedMemoryCapability(cap)));
        }
        out.put("shared", shared);

        AccessorSpec acc = profile.accessors();
        JSONObject accObj = new JSONObject();
        accObj.put("memoryOwnerClass", acc.memoryOwnerClass());
        accObj.put("actionFieldName", acc.actionFieldName());
        accObj.put("actionFieldType", acc.actionFieldType());
        accObj.put("actionCodeDeclaringClass", acc.actionCodeDeclaringClass());
        accObj.put("actionCodeMethodName", acc.actionCodeMethodName());
        accObj.put("candidatePackageMethod", acc.candidatePackageMethod());
        accObj.put("candidateProcessMethod", acc.candidateProcessMethod());
        accObj.put("candidatePidMethod", acc.candidatePidMethod());
        accObj.put("candidateUidMethod", acc.candidateUidMethod());
        accObj.put("candidateUserIdMethod", acc.candidateUserIdMethod());
        accObj.put("candidateProcDetailMethod", acc.candidateProcDetailMethod());
        accObj.put("groupPackageMethod", acc.groupPackageMethod());
        accObj.put("groupUserIdMethod", acc.groupUserIdMethod());
        accObj.put("groupCandidatesMethod", acc.groupCandidatesMethod());
        out.put("accessors", accObj);
        return out;
    }

    private static AthenaProfileSpec decodeProfile(JSONObject obj) {
        if (obj == null) return null;
        JSONObject capsObj = obj.optJSONObject("capabilities");
        JSONArray callersArr = obj.optJSONArray("callers");
        JSONObject sharedObj = obj.optJSONObject("shared");
        JSONObject accObj = obj.optJSONObject("accessors");
        if (capsObj == null || callersArr == null || accObj == null) return null;

        EnumMap<Capability, MethodDescriptor> caps = new EnumMap<>(Capability.class);
        for (Capability cap : Capability.values()) {
            MethodDescriptor desc = decodeMethod(capsObj.optJSONObject(cap.name()));
            if (desc == null) return null;
            caps.put(cap, desc);
        }

        if (callersArr.length() == 0 || callersArr.length() > MAX_CALLERS) return null;
        List<CallerDescriptor> callers = new ArrayList<>(callersArr.length());
        for (int i = 0; i < callersArr.length(); i++) {
            JSONObject item = callersArr.optJSONObject(i);
            if (item == null) return null;
            String label = item.optString("label", "");
            MethodDescriptor method = decodeMethod(item.optJSONObject("method"));
            if (label.isEmpty() || method == null) return null;
            callers.add(new CallerDescriptor(label, method));
        }

        EnumMap<SharedMemoryCapability, MethodDescriptor> shared =
                new EnumMap<>(SharedMemoryCapability.class);
        if (sharedObj != null && sharedObj.length() > 0) {
            for (SharedMemoryCapability cap : SharedMemoryCapability.values()) {
                if (!sharedObj.has(cap.name())) continue;
                MethodDescriptor desc = decodeMethod(sharedObj.optJSONObject(cap.name()));
                if (desc == null) return null;
                shared.put(cap, desc);
            }
            if (shared.size() != sharedObj.length()) return null;
        }

        AccessorSpec acc = new AccessorSpec(
                accObj.optString("memoryOwnerClass", ""),
                accObj.optString("actionFieldName", ""),
                accObj.optString("actionFieldType", ""),
                accObj.optString("actionCodeDeclaringClass", ""),
                accObj.optString("actionCodeMethodName", ""),
                accObj.optString("candidatePackageMethod", ""),
                accObj.optString("candidateProcessMethod", ""),
                accObj.optString("candidatePidMethod", ""),
                accObj.optString("candidateUidMethod", ""),
                accObj.optString("candidateUserIdMethod", ""),
                accObj.optString("candidateProcDetailMethod", ""),
                accObj.optString("groupPackageMethod", ""),
                accObj.optString("groupUserIdMethod", ""),
                accObj.optString("groupCandidatesMethod", ""));

        return new AthenaProfileSpec(CACHED_PROFILE_ID, true, caps, callers, shared, acc);
    }

    private static JSONObject encodeMethod(MethodDescriptor desc) throws JSONException {
        JSONObject out = new JSONObject();
        out.put("owner", desc.owner());
        out.put("name", desc.methodName());
        out.put("modifiers", desc.modifiers());
        out.put("returnType", desc.returnType());
        JSONArray params = new JSONArray();
        for (String param : desc.parameterTypes()) params.put(param);
        out.put("params", params);
        return out;
    }

    private static MethodDescriptor decodeMethod(JSONObject obj) {
        if (obj == null || !obj.has("modifiers")) return null;
        String owner = obj.optString("owner", "");
        String name = obj.optString("name", "");
        int modifiers = obj.optInt("modifiers", -1);
        String returnType = obj.optString("returnType", "");
        JSONArray paramsArr = obj.optJSONArray("params");
        if (owner.isEmpty() || name.isEmpty() || modifiers < 0
                || returnType.isEmpty() || paramsArr == null
                || paramsArr.length() > MAX_PARAMS) {
            return null;
        }
        String[] params = new String[paramsArr.length()];
        for (int i = 0; i < paramsArr.length(); i++) {
            String p = paramsArr.optString(i, "");
            if (p.isEmpty()) return null;
            params[i] = p;
        }
        return new MethodDescriptor(owner, name, modifiers, returnType, params);
    }

    static final class Fingerprint {
        private final int moduleVersionCode;
        private final String buildFingerprint;
        private final List<FileStamp> sourceStamps;

        Fingerprint(
                int moduleVersionCode,
                String buildFingerprint,
                List<FileStamp> sourceStamps) {
            this.moduleVersionCode = moduleVersionCode;
            this.buildFingerprint = buildFingerprint == null ? "" : buildFingerprint;
            List<FileStamp> copy = new ArrayList<>(
                    sourceStamps == null ? Collections.emptyList() : sourceStamps);
            copy.sort(Comparator.comparing(FileStamp::path));
            this.sourceStamps = Collections.unmodifiableList(copy);
        }

        int moduleVersionCode() { return moduleVersionCode; }
        String buildFingerprint() { return buildFingerprint; }
        List<FileStamp> sourceStamps() { return sourceStamps; }

        @Override
        public boolean equals(Object other) {
            if (this == other) return true;
            if (!(other instanceof Fingerprint)) return false;
            Fingerprint that = (Fingerprint) other;
            return moduleVersionCode == that.moduleVersionCode
                    && buildFingerprint.equals(that.buildFingerprint)
                    && sourceStamps.equals(that.sourceStamps);
        }

        @Override
        public int hashCode() {
            return Objects.hash(moduleVersionCode, buildFingerprint, sourceStamps);
        }
    }
}
