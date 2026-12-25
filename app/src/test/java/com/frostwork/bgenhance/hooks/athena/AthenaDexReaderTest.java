package com.frostwork.bgenhance.hooks.athena;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import java.io.File;
import java.io.FileOutputStream;
import java.lang.reflect.Modifier;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

public final class AthenaDexReaderTest {
    @Rule
    public final TemporaryFolder tempFolder = new TemporaryFolder();

    @Test
    public void parsesDex35ClassesInstructionsPayloadsAndDirectCallers() throws Exception {
        SyntheticDexBuilder builder = new SyntheticDexBuilder();
        SyntheticDexBuilder.ClassBuilder cls = builder.addClass(
                "Lz9/Sample;", "Ljava/lang/Object;", Modifier.PUBLIC);
        cls.instanceField("count", "I", Modifier.PRIVATE);
        cls.method("target", Modifier.PRIVATE, "V", "Ljava/lang/String;", "I")
                .constString("hello_dex")
                .constStringJumbo("jumbo_text_中文")
                .constInt(-3)
                .constInt(321)
                .constInt(100_000)
                .iget("Lz9/Sample;", "I", "count")
                .ifLez()
                .packedSwitchPayload(2)
                .sparseSwitchPayload(2)
                .fillArrayDataPayload(4, 3)
                .returnVoid();
        cls.method("caller", Modifier.PUBLIC, "V")
                .invokeDirect("Lz9/Sample;", "target", "V", "Ljava/lang/String;", "I")
                .returnVoid();

        List<AthenaDexReader.DexImage> images = AthenaDexReader.parse(builder.buildDex35());
        assertEquals(1, images.size());

        AthenaDexReader.DexImage image = images.get(0);
        assertEquals(35, image.version());
        AthenaDexReader.DexClass dexClass = image.findClass("Lz9/Sample;");
        assertNotNull(dexClass);
        assertEquals("z9.Sample", dexClass.javaName());
        assertEquals("Ljava/lang/Object;", dexClass.superDescriptor());

        AthenaDexReader.DexMethod target = dexClass.directMethods().get(0);
        AthenaDexReader.CodeSummary code = target.scanCode();
        assertTrue(code.containsString("hello_dex"));
        assertTrue(code.containsString("jumbo_text_中文"));
        assertTrue(code.containsIntConstant(-3));
        assertTrue(code.containsIntConstant(321));
        assertTrue(code.containsIntConstant(100_000));
        assertTrue(code.hasConditionalBranch());
        assertEquals(1, code.instanceReads().size());
        assertEquals("count", code.instanceReads().get(0).name());

        Map<AthenaDexReader.MethodRef, List<AthenaDexReader.DexMethod>> callers =
                image.findDirectCallers(Set.of(target.ref()));
        List<AthenaDexReader.DexMethod> hitCallers = callers.get(target.ref());
        assertEquals(1, hitCallers.size());
        assertEquals("caller", hitCallers.get(0).ref().name());
    }

    @Test
    public void parsesDex41MultiDexContainer() throws Exception {
        SyntheticDexBuilder part1 = new SyntheticDexBuilder();
        part1.addClass("Lp1/Alpha;", "Ljava/lang/Object;", Modifier.PUBLIC)
                .method("first", Modifier.PRIVATE, "V")
                .constString("from_part_1")
                .returnVoid();

        SyntheticDexBuilder part2 = new SyntheticDexBuilder();
        part2.addClass("Lp2/Beta;", "Ljava/lang/Object;", Modifier.PUBLIC)
                .method("second", Modifier.PUBLIC, "V")
                .constString("from_part_2")
                .invokeDirect("Lp1/Alpha;", "first", "V")
                .returnVoid();

        byte[] container = SyntheticDexBuilder.buildDex41Container(part1, part2);
        List<AthenaDexReader.DexImage> images = AthenaDexReader.parse(container);
        assertEquals(2, images.size());
        assertEquals(41, images.get(0).version());
        assertEquals(41, images.get(1).version());
        assertNotNull(images.get(0).findClass("Lp1/Alpha;"));
        assertNotNull(images.get(1).findClass("Lp2/Beta;"));

        AthenaDexReader.DexMethod first = images.get(0).findClass("Lp1/Alpha;")
                .directMethods().get(0);
        assertTrue(first.scanCode().containsString("from_part_1"));
        List<AthenaDexReader.DexMethod> callers = images.get(1)
                .findDirectCallers(Set.of(first.ref()))
                .get(first.ref());
        assertEquals(1, callers.size());
        assertEquals("second", callers.get(0).ref().name());
    }

    @Test
    public void loadsMultiDexApkAndFallsBackToVdex027AndVdex021ForStrippedApks() throws Exception {
        SyntheticDexBuilder dex1 = new SyntheticDexBuilder();
        dex1.addClass("La/One;", "Ljava/lang/Object;", Modifier.PUBLIC)
                .method("m1", Modifier.PUBLIC, "V")
                .constString("dex_one")
                .returnVoid();
        SyntheticDexBuilder dex2 = new SyntheticDexBuilder();
        dex2.addClass("Lb/Two;", "Ljava/lang/Object;", Modifier.PUBLIC)
                .method("m2", Modifier.PUBLIC, "V")
                .constString("dex_two")
                .returnVoid();

        byte[] dex1Bytes = dex1.buildDex35();
        byte[] dex2Bytes = dex2.buildDex35();

        // 1. Multi-DEX APK
        Map<String, byte[]> entries = new LinkedHashMap<>();
        entries.put("classes2.dex", dex2Bytes);
        entries.put("classes.dex", dex1Bytes);
        entries.put("assets/classes3.dex", new byte[]{1, 2, 3});
        File apk = SyntheticDexBuilder.writeApk(
                new File(tempFolder.newFolder("apk-multi"), "Athena.apk"), entries);
        AthenaDexContainerLoader.LoadResult apkResult = AthenaDexContainerLoader.loadFromApks(
                Collections.singletonList(apk), List.of("arm64-v8a"));
        assertTrue(apkResult.status().name(), apkResult.isLoaded());
        assertEquals(2, apkResult.images().size());
        assertNotNull(apkResult.images().get(0).findClass("La/One;"));
        assertNotNull(apkResult.images().get(1).findClass("Lb/Two;"));

        // 2. Stripped APK + VDEX v027
        File v027Dir = tempFolder.newFolder("stripped-v027");
        File strippedV027Apk = SyntheticDexBuilder.writeApk(
                new File(v027Dir, "Athena.apk"),
                Map.of("AndroidManifest.xml", new byte[]{0, 1, 2, 3}));
        File v027File = new File(new File(v027Dir, "oat/arm64"), "Athena.vdex");
        v027File.getParentFile().mkdirs();
        Files.write(v027File.toPath(), SyntheticDexBuilder.wrapInVdex027(dex1Bytes, dex2Bytes));

        AthenaDexContainerLoader.LoadResult v027Result = AthenaDexContainerLoader.loadFromApks(
                Collections.singletonList(strippedV027Apk), List.of("arm64-v8a"));
        assertTrue(v027Result.status().name(), v027Result.isLoaded());
        assertEquals(2, v027Result.images().size());
        assertEquals(2, v027Result.sourceStamps().size());
        assertNotNull(v027Result.images().get(0).findClass("La/One;"));
        assertNotNull(v027Result.images().get(1).findClass("Lb/Two;"));

        // 3. Stripped APK + VDEX v021 (with quickening offset prefix)
        File v021Dir = tempFolder.newFolder("stripped-v021");
        File strippedV021Apk = SyntheticDexBuilder.writeApk(
                new File(v021Dir, "Athena.apk"),
                Map.of("AndroidManifest.xml", new byte[]{0, 1, 2, 3}));
        File v021File = new File(new File(v021Dir, "oat/arm64"), "Athena.vdex");
        v021File.getParentFile().mkdirs();
        Files.write(v021File.toPath(),
                SyntheticDexBuilder.wrapInVdex021(true, dex1Bytes, dex2Bytes));

        AthenaDexContainerLoader.LoadResult v021Result = AthenaDexContainerLoader.loadFromApks(
                Collections.singletonList(strippedV021Apk), List.of("arm64-v8a"));
        assertTrue(v021Result.status().name(), v021Result.isLoaded());
        assertEquals(2, v021Result.images().size());
        assertNotNull(v021Result.images().get(0).findClass("La/One;"));
        assertNotNull(v021Result.images().get(1).findClass("Lb/Two;"));
    }

    @Test
    public void rejectsCompactDexAndMalformedHeadersCleanly() throws Exception {
        byte[] cdex = new byte[0x80];
        System.arraycopy("cdex001\0".getBytes(StandardCharsets.ISO_8859_1), 0, cdex, 0, 8);
        AthenaDexReader.DexFormatException cdexErr = assertThrows(
                AthenaDexReader.DexFormatException.class,
                () -> AthenaDexReader.parse(cdex));
        assertEquals(AthenaDexReader.Reason.UNSUPPORTED_CDEX, cdexErr.reason());

        File cdexDir = tempFolder.newFolder("stripped-cdex");
        File strippedApk = SyntheticDexBuilder.writeApk(
                new File(cdexDir, "Athena.apk"),
                Map.of("AndroidManifest.xml", new byte[]{0, 1}));
        File cdexVdex = new File(new File(cdexDir, "oat/arm64"), "Athena.vdex");
        cdexVdex.getParentFile().mkdirs();
        try (FileOutputStream fos = new FileOutputStream(cdexVdex)) {
            fos.write(SyntheticDexBuilder.wrapInVdex027(cdex));
        }

        AthenaDexContainerLoader.LoadResult cdexResult = AthenaDexContainerLoader.loadFromApks(
                Collections.singletonList(strippedApk), List.of("arm64-v8a"));
        assertFalse(cdexResult.isLoaded());
        assertEquals(AthenaDexContainerLoader.Status.UNSUPPORTED_CDEX, cdexResult.status());

        AthenaDexReader.DexFormatException truncated = assertThrows(
                AthenaDexReader.DexFormatException.class,
                () -> AthenaDexReader.parse(new byte[]{1, 2, 3}));
        assertEquals(AthenaDexReader.Reason.MALFORMED_HEADER, truncated.reason());

        Path corruptVdex = tempFolder.newFile("bad.vdex").toPath();
        Files.write(corruptVdex, "vdex099\0extra12345678".getBytes(StandardCharsets.ISO_8859_1));
        AthenaDexContainerLoader.LoadResult badSource = AthenaDexContainerLoader.loadFromApks(
                Collections.emptyList(), List.of("arm64-v8a"));
        assertEquals(AthenaDexContainerLoader.Status.NO_SOURCE_APK, badSource.status());

        // Truncated v041 header (0x70 bytes instead of 0x78) must fail cleanly without OOB.
        byte[] truncatedV41 = new byte[0x70];
        System.arraycopy("dex\n041\0".getBytes(StandardCharsets.ISO_8859_1), 0, truncatedV41, 0, 8);
        truncatedV41[32] = 0x78; // file_size = 0x78
        truncatedV41[36] = 0x78; // header_size = 0x78
        truncatedV41[40] = 0x78;
        truncatedV41[41] = 0x56;
        truncatedV41[42] = 0x34;
        truncatedV41[43] = 0x12;
        AthenaDexReader.DexFormatException v41Err = assertThrows(
                AthenaDexReader.DexFormatException.class,
                () -> AthenaDexReader.parse(truncatedV41));
        assertEquals(AthenaDexReader.Reason.MALFORMED_HEADER, v41Err.reason());

        // Quickened VDEX v021 (quickening_info_size > 0) must be rejected cleanly.
        SyntheticDexBuilder sample = new SyntheticDexBuilder();
        sample.addClass("La/Q;", "Ljava/lang/Object;", Modifier.PUBLIC)
                .method("m", Modifier.PUBLIC, "V")
                .returnVoid();
        byte[] v021 = SyntheticDexBuilder.wrapInVdex021(false, sample.buildDex35());
        // quickening_info_size is at header offset 20 + 4 * numDexFiles + 8 = 32
        byte[] quickened = new byte[v021.length + 4];
        System.arraycopy(v021, 0, quickened, 0, v021.length);
        quickened[32] = 4; // quickening_info_size = 4
        File qDir = tempFolder.newFolder("stripped-v021-quickened");
        File qApk = SyntheticDexBuilder.writeApk(
                new File(qDir, "Athena.apk"),
                Map.of("AndroidManifest.xml", new byte[]{1, 2}));
        File qVdex = new File(new File(qDir, "oat/arm64"), "Athena.vdex");
        qVdex.getParentFile().mkdirs();
        Files.write(qVdex.toPath(), quickened);
        AthenaDexContainerLoader.LoadResult quickenedResult =
                AthenaDexContainerLoader.loadFromApks(
                        Collections.singletonList(qApk), List.of("arm64-v8a"));
        assertFalse(quickenedResult.isLoaded());
        assertEquals(
                AthenaDexContainerLoader.Status.UNSUPPORTED_VDEX_VERSION,
                quickenedResult.status());

        // All-or-nothing split loading: corrupt second APK fails the entire load.
        File goodSplit = SyntheticDexBuilder.writeApk(
                new File(tempFolder.newFolder("split-good"), "base.apk"),
                Map.of("classes.dex", sample.buildDex35()));
        File badSplit = SyntheticDexBuilder.writeApk(
                new File(tempFolder.newFolder("split-bad"), "split.apk"),
                Map.of("classes.dex", new byte[]{1, 2, 3, 4}));
        AthenaDexContainerLoader.LoadResult splitResult =
                AthenaDexContainerLoader.loadFromApks(
                        List.of(goodSplit, badSplit), List.of("arm64-v8a"));
        assertFalse(splitResult.isLoaded());
        assertEquals(
                AthenaDexContainerLoader.Status.MALFORMED_CONTAINER,
                splitResult.status());
    }
}
