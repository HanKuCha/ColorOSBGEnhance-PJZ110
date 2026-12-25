package com.frostwork.bgenhance.hooks.athena;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import com.frostwork.bgenhance.hooks.athena.AthenaDexContainerLoader.FileStamp;
import com.frostwork.bgenhance.hooks.athena.AthenaProfileCache.Fingerprint;
import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

public final class AthenaProfileCacheTest {
    @Rule
    public final TemporaryFolder tempFolder = new TemporaryFolder();

    @Test
    public void roundTripsDynamicProfileThroughJsonAndDiskCache() throws Exception {
        AthenaProfileSpec resolved = sampleResolvedProfile(true);
        Fingerprint fp = new Fingerprint(
                10,
                "ColorOS/PJZ110/17",
                Arrays.asList(
                        new FileStamp("/system_ext/priv-app/Athena/Athena.apk", 1_700L, 4096L),
                        new FileStamp("/system_ext/priv-app/Athena/oat/arm64/Athena.vdex",
                                1_701L, 8192L)));

        String json = AthenaProfileCache.encode(fp, resolved);
        assertNotNull(json);

        AthenaProfileSpec fromJson = AthenaProfileCache.decode(json, fp);
        assertNotNull(fromJson);
        assertEquals(AthenaProfileCache.CACHED_PROFILE_ID, fromJson.id());
        assertEquals(
                resolved.withId(AthenaProfileCache.CACHED_PROFILE_ID, true),
                fromJson);

        File cacheDir = new File(tempFolder.getRoot(), "nested/code_cache");
        assertTrue(AthenaProfileCache.writeToDisk(cacheDir, fp, resolved));
        AthenaProfileSpec fromDisk = AthenaProfileCache.readFromDisk(cacheDir, fp);
        assertEquals(fromJson, fromDisk);
    }

    @Test
    public void invalidatesCacheOnAnyFingerprintChange() throws Exception {
        AthenaProfileSpec resolved = sampleResolvedProfile(false);
        FileStamp apkStamp = new FileStamp("/system_ext/priv-app/Athena/Athena.apk", 100L, 200L);
        Fingerprint baseline = new Fingerprint(10, "ROM_A", Collections.singletonList(apkStamp));
        String json = AthenaProfileCache.encode(baseline, resolved);
        assertNotNull(json);

        assertNull(AthenaProfileCache.decode(
                json, new Fingerprint(11, "ROM_A", Collections.singletonList(apkStamp))));
        assertNull(AthenaProfileCache.decode(
                json, new Fingerprint(10, "ROM_B", Collections.singletonList(apkStamp))));
        assertNull(AthenaProfileCache.decode(
                json, new Fingerprint(10, "ROM_A", Collections.singletonList(
                        new FileStamp("/system_ext/priv-app/Athena/Athena.apk", 101L, 200L)))));
        assertNull(AthenaProfileCache.decode(
                json, new Fingerprint(10, "ROM_A", Collections.singletonList(
                        new FileStamp("/system_ext/priv-app/Athena/Athena.apk", 100L, 201L)))));
        assertNull(AthenaProfileCache.decode(
                json, new Fingerprint(10, "ROM_A", Collections.emptyList())));
    }

    @Test
    public void rejectsCorruptOversizedAndSchemaMismatchedPayloadsFailOpen() throws Exception {
        Fingerprint fp = new Fingerprint(10, "ROM_A", Collections.emptyList());
        assertNull(AthenaProfileCache.decode(null, fp));
        assertNull(AthenaProfileCache.decode("", fp));
        assertNull(AthenaProfileCache.decode("{not-json", fp));
        assertNull(AthenaProfileCache.decode("{\"schema\":999}", fp));

        StringBuilder huge = new StringBuilder(70_000);
        for (int i = 0; i < 70_000; i++) huge.append('a');
        assertNull(AthenaProfileCache.decode(huge.toString(), fp));

        File cacheDir = tempFolder.newFolder("corrupt-cache");
        Files.write(
                new File(cacheDir, AthenaProfileCache.CACHE_FILE_NAME).toPath(),
                "{broken".getBytes(StandardCharsets.UTF_8));
        assertNull(AthenaProfileCache.readFromDisk(cacheDir, fp));

        // Unwritable file path passed as cacheDir must fail quietly without throwing.
        File regularFile = tempFolder.newFile("not-a-dir");
        assertFalse(AthenaProfileCache.writeToDisk(
                regularFile, fp, sampleResolvedProfile(false)));

        // Empty sourceStamps must never be cached or accepted.
        assertNull(AthenaProfileCache.encode(fp, sampleResolvedProfile(false)));

        // Structural ABI tampering in cached JSON must be rejected.
        FileStamp stamp = new FileStamp("/system_ext/priv-app/Athena/Athena.apk", 10L, 20L);
        Fingerprint validFp = new Fingerprint(10, "ROM_A", Collections.singletonList(stamp));
        String validJson = AthenaProfileCache.encode(validFp, sampleResolvedProfile(true));
        assertNotNull(validJson);
        String tampered = validJson.replace("\"java.util.List\"", "\"java.lang.String\"");
        assertNull(AthenaProfileCache.decode(tampered, validFp));
    }

    @Test
    public void computeSourceStampsTracksApkAndSiblingVdex() throws Exception {
        File dir = tempFolder.newFolder("athena-pkg");
        File apk = SyntheticDexBuilder.writeApk(
                new File(dir, "Athena.apk"),
                Map.of("AndroidManifest.xml", new byte[]{1, 2, 3}));
        File vdex = new File(new File(dir, "oat/arm64"), "Athena.vdex");
        vdex.getParentFile().mkdirs();
        Files.write(vdex.toPath(), new byte[]{4, 5, 6, 7});

        List<FileStamp> stamps = AthenaProfileCache.computeSourceStamps(
                Collections.singletonList(apk), List.of("arm64-v8a"));
        assertEquals(2, stamps.size());
        assertEquals(apk.getAbsolutePath(), stamps.get(0).path());
        assertEquals(vdex.getAbsolutePath(), stamps.get(1).path());
    }

    private static AthenaProfileSpec sampleResolvedProfile(boolean includeShared) throws Exception {
        byte[] dex = AthenaDexProfileResolverTest.buildNovelAthenaDex(true, includeShared, false);
        AthenaDexProfileResolver.Resolution resolution =
                AthenaDexProfileResolver.resolve(AthenaDexReader.parse(dex));
        assertTrue(String.valueOf(resolution.failureOrNull()), resolution.isResolved());
        return resolution.profileOrNull();
    }
}
