package com.frostwork.bgenhance.hooks.athena;

import com.frostwork.bgenhance.hooks.athena.AthenaDexContainerLoader.FileStamp;
import com.frostwork.bgenhance.hooks.athena.AthenaProfileSpec.AccessorSpec;
import com.frostwork.bgenhance.hooks.athena.AthenaProfileSpec.CallerDescriptor;
import com.frostwork.bgenhance.hooks.athena.AthenaProfileSpec.MethodDescriptor;
import com.frostwork.bgenhance.hooks.athena.AthenaTerminalRuntime.Capability;
import com.frostwork.bgenhance.hooks.athena.AthenaTerminalRuntime.OptionalCapability;
import com.frostwork.bgenhance.hooks.athena.AthenaTerminalRuntime.SharedMemoryCapability;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.lang.reflect.Modifier;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Arrays;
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
    static final int SCHEMA_VERSION = 2;
    static final String CACHE_FILE_NAME = "bgenhance_athena_profile_v1.json";
    private static final int MAX_CACHE_BYTES = 64 * 1024;
    private static final int MAX_CALLERS = 64;
    private static final int MAX_PARAMS = 32;
    private static final String PROC_DETAIL_CLASS = "com.oplus.app.athena.ProcDetailInfo";
    private static final String CLEAR_RECORD_CLASS = "com.oplus.app.athena.ClearRecord";
    private static final String KEEP_RECORD_CLASS = "com.oplus.app.athena.KeepRecord";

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
        if (fingerprint.sourceStamps().isEmpty()) return null;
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
        if (json == null || json.isEmpty() || expectedFingerprint == null
                || expectedFingerprint.sourceStamps().isEmpty()) {
            return null;
        }
        if (json.getBytes(StandardCharsets.UTF_8).length > MAX_CACHE_BYTES) return null;
        try {
            JSONObject root = new JSONObject(json);
            if (root.optInt("schema", -1) != SCHEMA_VERSION) return null;
            Fingerprint stored = decodeFingerprint(root.optJSONObject("fingerprint"));
            if (stored == null || stored.sourceStamps().isEmpty()
                    || !expectedFingerprint.equals(stored)) {
                return null;
            }
            AthenaProfileSpec decoded = decodeProfile(root.optJSONObject("profile"));
            return decoded == null ? null : decoded.withId(CACHED_PROFILE_ID, true);
        } catch (JSONException | IllegalArgumentException error) {
            return null;
        }
    }

    static AthenaProfileSpec readFromDisk(File cacheDir, Fingerprint expectedFingerprint) {
        if (cacheDir == null || expectedFingerprint == null
                || expectedFingerprint.sourceStamps().isEmpty()) {
            return null;
        }
        File file = new File(cacheDir, CACHE_FILE_NAME);
        try {
            Path dirPath = cacheDir.toPath();
            Path filePath = file.toPath();
            if (Files.isSymbolicLink(dirPath) || Files.isSymbolicLink(filePath)) {
                return null;
            }
        } catch (RuntimeException error) {
            return null;
        }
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
        if (cacheDir == null || fingerprint == null || profile == null
                || fingerprint.sourceStamps().isEmpty()) {
            return false;
        }
        String encoded = encode(fingerprint, profile);
        if (encoded == null) return false;
        byte[] bytes = encoded.getBytes(StandardCharsets.UTF_8);
        if (bytes.length > MAX_CACHE_BYTES) return false;

        File temp = null;
        try {
            if (!cacheDir.isDirectory() && !cacheDir.mkdirs() && !cacheDir.isDirectory()) {
                return false;
            }
            Path dirPath = cacheDir.toPath();
            if (Files.isSymbolicLink(dirPath)) return false;
            File target = new File(cacheDir, CACHE_FILE_NAME);
            Path targetPath = target.toPath();
            if (Files.isSymbolicLink(targetPath)) return false;
            temp = new File(
                    cacheDir,
                    CACHE_FILE_NAME + ".tmp." + System.identityHashCode(Thread.currentThread())
                            + "." + System.nanoTime());
            try (FileOutputStream fos = new FileOutputStream(temp)) {
                fos.write(bytes);
                fos.getFD().sync();
            }
            Path tempPath = temp.toPath();
            try {
                Files.move(
                        tempPath,
                        targetPath,
                        StandardCopyOption.ATOMIC_MOVE,
                        StandardCopyOption.REPLACE_EXISTING);
            } catch (AtomicMoveNotSupportedException fallback) {
                Files.move(tempPath, targetPath, StandardCopyOption.REPLACE_EXISTING);
            }
            temp = null;
            return true;
        } catch (IOException | RuntimeException error) {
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

        JSONObject optional = new JSONObject();
        for (OptionalCapability cap : profile.optionalCapabilities()) {
            optional.put(cap.name(), encodeMethod(profile.optionalCapability(cap)));
        }
        out.put("optional", optional);
        out.put("overspeedListField", profile.overspeedListFieldName());
        out.put("aiBatteryClearPresent", profile.aiBatteryClearPresent());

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
        JSONObject optionalObj = obj.optJSONObject("optional");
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

        EnumMap<OptionalCapability, MethodDescriptor> optional =
                new EnumMap<>(OptionalCapability.class);
        if (optionalObj != null && optionalObj.length() > 0) {
            for (OptionalCapability cap : OptionalCapability.values()) {
                if (!optionalObj.has(cap.name())) continue;
                MethodDescriptor desc = decodeMethod(optionalObj.optJSONObject(cap.name()));
                if (desc == null) return null;
                optional.put(cap, desc);
            }
            if (optional.size() != optionalObj.length()) return null;
        }
        String overspeedListField = obj.optString("overspeedListField", "");
        boolean aiBatteryClearPresent = obj.optBoolean("aiBatteryClearPresent", false);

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

        AthenaProfileSpec spec = new AthenaProfileSpec(
                CACHED_PROFILE_ID,
                true,
                caps,
                callers,
                shared,
                optional,
                overspeedListField,
                aiBatteryClearPresent,
                acc);
        return hasValidAbiStructure(spec) ? spec : null;
    }

    private static boolean hasValidAbiStructure(AthenaProfileSpec spec) {
        MethodDescriptor periodicSingle = spec.capability(Capability.PERIODIC_SINGLE);
        if (!hasPrivateInstanceSig(periodicSingle, "void",
                "java.lang.String", "int", PROC_DETAIL_CLASS, CLEAR_RECORD_CLASS)) {
            return false;
        }
        MethodDescriptor periodicList = spec.capability(Capability.PERIODIC_LIST);
        if (!periodicList.owner().equals(periodicSingle.owner())
                || !hasPrivateInstanceSig(periodicList, "void",
                        "java.util.List", CLEAR_RECORD_CLASS, KEEP_RECORD_CLASS, "int")) {
            return false;
        }
        MethodDescriptor tournament = spec.capability(Capability.TOURNAMENT_SINGLE);
        if (!hasPrivateInstanceSig(tournament, "void",
                PROC_DETAIL_CLASS, CLEAR_RECORD_CLASS, KEEP_RECORD_CLASS,
                "int", "int", "java.lang.String")) {
            return false;
        }
        MethodDescriptor memPrerelease = spec.capability(Capability.MEMORY_PRERELEASE);
        MethodDescriptor memSingle = spec.capability(Capability.MEMORY_SINGLE);
        MethodDescriptor memGroup = spec.capability(Capability.MEMORY_GROUP);
        String memOwner = spec.accessors().memoryOwnerClass();
        if (!memOwner.equals(memPrerelease.owner())
                || !memOwner.equals(memSingle.owner())
                || !memOwner.equals(memGroup.owner())) {
            return false;
        }
        String[] prereleaseParams = memPrerelease.parameterTypes();
        String[] singleParams = memSingle.parameterTypes();
        String[] groupParams = memGroup.parameterTypes();
        if (!isPrivateInstance(memPrerelease.modifiers())
                || !"java.util.List".equals(memPrerelease.returnType())
                || prereleaseParams.length != 4
                || !"java.util.List".equals(prereleaseParams[0])
                || !"java.util.Map".equals(prereleaseParams[1])
                || !"java.util.Map".equals(prereleaseParams[3])) {
            return false;
        }
        String stateType = prereleaseParams[2];
        if (!isPrivateInstance(memSingle.modifiers())
                || !"void".equals(memSingle.returnType())
                || singleParams.length != 2
                || !stateType.equals(singleParams[1])) {
            return false;
        }
        if (!isPrivateInstance(memGroup.modifiers())
                || !"void".equals(memGroup.returnType())
                || groupParams.length != 3
                || !stateType.equals(groupParams[1])
                || singleParams[0].equals(groupParams[0])) {
            return false;
        }

        List<SharedMemoryCapability> sharedCaps = spec.sharedMemoryCapabilities();
        if (!sharedCaps.isEmpty()) {
            if (sharedCaps.size() != SharedMemoryCapability.values().length) return false;
            MethodDescriptor exec = spec.sharedMemoryCapability(
                    SharedMemoryCapability.MEMORY_SHARED_EXECUTOR);
            MethodDescriptor entry = spec.sharedMemoryCapability(
                    SharedMemoryCapability.MEMORY_SHARED_ENTRY);
            String baseClass = spec.accessors().actionCodeDeclaringClass();
            if (exec == null || entry == null
                    || !baseClass.equals(exec.owner())
                    || !baseClass.equals(entry.owner())
                    || !hasPublicInstanceSig(exec, "void",
                            "int", "int", "java.lang.String", "int", "int", "int", "int",
                            "java.lang.String", "java.lang.String", "java.lang.String")
                    || !hasPublicInstanceSig(entry, "void",
                            "int", "int", "java.lang.String", "int", "int", "int",
                            "java.lang.String", "java.lang.String", "java.lang.String")) {
                return false;
            }
        }

        String baseClass = spec.accessors().actionCodeDeclaringClass();
        MethodDescriptor clearDispatch = spec.optionalCapability(
                OptionalCapability.CLEAR_ACTION_DISPATCH);
        if (clearDispatch != null) {
            int masked = clearDispatch.modifiers() & ~(Modifier.FINAL | Modifier.SYNCHRONIZED);
            String[] params = clearDispatch.parameterTypes();
            if (!baseClass.equals(clearDispatch.owner())
                    || masked != 0
                    || !"int".equals(clearDispatch.returnType())
                    || params.length != 8
                    || !PROC_DETAIL_CLASS.equals(params[0])
                    || !CLEAR_RECORD_CLASS.equals(params[1])
                    || !KEEP_RECORD_CLASS.equals(params[2])
                    || !"java.util.List".equals(params[4])
                    || !"boolean".equals(params[5])
                    || !"java.lang.String".equals(params[6])
                    || !"boolean".equals(params[7])) {
                return false;
            }
        }

        MethodDescriptor clearFilter = spec.optionalCapability(
                OptionalCapability.CLEAR_ACTION_FILTER);
        if (clearFilter != null) {
            int masked = clearFilter.modifiers() & ~(Modifier.FINAL | Modifier.SYNCHRONIZED);
            String[] params = clearFilter.parameterTypes();
            if (!baseClass.equals(clearFilter.owner())
                    || masked != Modifier.PUBLIC
                    || !"int".equals(clearFilter.returnType())
                    || params.length != 5
                    || !KEEP_RECORD_CLASS.equals(params[2])
                    || !PROC_DETAIL_CLASS.equals(params[3])
                    || !"boolean".equals(params[4])) {
                return false;
            }
        }

        MethodDescriptor overspeed = spec.optionalCapability(
                OptionalCapability.MEMORY_OVERSPEED);
        if (overspeed != null) {
            String[] params = overspeed.parameterTypes();
            if (!memOwner.equals(overspeed.owner())
                    || !isPrivateInstance(overspeed.modifiers())
                    || !"void".equals(overspeed.returnType())
                    || params.length != 3
                    || !"boolean".equals(params[0])
                    || !"java.util.Map".equals(params[1])
                    || !stateType.equals(params[2])
                    || spec.overspeedListFieldName().isEmpty()) {
                return false;
            }
        }
        return true;
    }

    private static boolean isPrivateInstance(int modifiers) {
        int masked = modifiers & ~(Modifier.FINAL | Modifier.SYNCHRONIZED);
        return masked == Modifier.PRIVATE;
    }

    private static boolean hasPrivateInstanceSig(
            MethodDescriptor desc, String returnType, String... params) {
        return desc != null
                && isPrivateInstance(desc.modifiers())
                && returnType.equals(desc.returnType())
                && Arrays.equals(params, desc.parameterTypes());
    }

    private static boolean hasPublicInstanceSig(
            MethodDescriptor desc, String returnType, String... params) {
        int masked = desc == null ? -1 : (desc.modifiers() & ~(Modifier.FINAL | Modifier.SYNCHRONIZED));
        return desc != null
                && masked == Modifier.PUBLIC
                && returnType.equals(desc.returnType())
                && Arrays.equals(params, desc.parameterTypes());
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
