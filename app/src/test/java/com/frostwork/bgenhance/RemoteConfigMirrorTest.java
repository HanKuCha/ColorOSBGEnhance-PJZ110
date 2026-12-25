package com.frostwork.bgenhance;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import android.os.ParcelFileDescriptor;
import com.frostwork.bgenhance.residency.config.GlobalFeatureConfig;
import com.frostwork.bgenhance.residency.config.RuntimeConfigCodec;
import com.frostwork.bgenhance.residency.config.RuntimeConfigDocument;
import com.frostwork.bgenhance.residency.config.RuntimeConfigValidator;
import com.frostwork.bgenhance.residency.model.ResidencyPolicyDocument;
import java.io.File;
import java.io.FileNotFoundException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.List;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 34, manifest = Config.NONE)
public final class RemoteConfigMirrorTest {
    private static final RuntimeConfigCodec CODEC = new RuntimeConfigCodec();

    @Rule
    public final TemporaryFolder tempFolder = new TemporaryFolder();

    @Test
    public void parseDescriptorValidatesStrictMirrorFilenameFormat() {
        RemoteConfigMirror.Descriptor parsed = RemoteConfigMirror.parseDescriptor(
                "runtime_config_v25_0123abcd.json");
        assertNotNull(parsed);
        assertEquals("runtime_config_v25_0123abcd.json", parsed.fileName);
        assertEquals(25L, parsed.revision);
        assertEquals("0123abcd", parsed.sha256Prefix);

        assertNull(RemoteConfigMirror.parseDescriptor(null));
        assertNull(RemoteConfigMirror.parseDescriptor("other_file.json"));
        assertNull(RemoteConfigMirror.parseDescriptor("runtime_config_v25.json"));
        assertNull(RemoteConfigMirror.parseDescriptor("runtime_config_v-1_0123abcd.json"));
        assertNull(RemoteConfigMirror.parseDescriptor("runtime_config_v25_0123ABCD.json"));
        assertNull(RemoteConfigMirror.parseDescriptor("runtime_config_v25_0123abc.json"));
        assertNull(RemoteConfigMirror.parseDescriptor("runtime_config_v25_0123abcde.json"));
        assertNull(RemoteConfigMirror.parseDescriptor("../runtime_config_v25_0123abcd.json"));
    }

    @Test
    public void publishTruncatesExistingContentPrunesOldMirrorsAndReadsBack() throws Exception {
        File dir = tempFolder.newFolder("remote-files");
        File unrelated = new File(dir, "unrelated_cache.json");
        Files.writeString(unrelated.toPath(), "keep-me", StandardCharsets.UTF_8);

        DirectoryBackend backend = new DirectoryBackend(dir);
        RuntimeConfigDocument rev10 = sampleDocument(10L, true);
        String encoded10 = CODEC.encode(rev10);
        String file10 = RemoteConfigMirror.publish(backend, rev10, encoded10);

        // Pre-populate rev25 with longer garbage to verify MODE_READ_WRITE without MODE_TRUNCATE
        // still leaves clean JSON after publish().
        RuntimeConfigDocument rev25 = sampleDocument(25L, false);
        String encoded25 = CODEC.encode(rev25);
        String expected25 = RemoteConfigMirror.fileNameFor(25L, encoded25);
        Files.writeString(
                new File(dir, expected25).toPath(),
                encoded25 + "TRAILING_GARBAGE_THAT_MUST_BE_TRUNCATED",
                StandardCharsets.UTF_8);

        String file25 = RemoteConfigMirror.publish(backend, rev25, encoded25);
        assertEquals(expected25, file25);
        assertFalse("stale mirror must be pruned", new File(dir, file10).exists());
        assertTrue("unrelated remote files must stay intact", unrelated.exists());

        List<RemoteConfigMirror.Descriptor> candidates =
                RemoteConfigMirror.listCandidates(backend);
        assertEquals(1, candidates.size());
        assertEquals(25L, candidates.get(0).revision);

        RuntimeConfigDocument decoded = RemoteConfigMirror.readDocument(
                backend, candidates.get(0), CODEC);
        assertEquals(rev25, decoded);
    }

    @Test
    public void listCandidatesSortsHighestRevisionFirstAndRejectsCorruptOrOversizedFiles()
            throws Exception {
        File dir = tempFolder.newFolder("remote-files-read");
        DirectoryBackend backend = new DirectoryBackend(dir);

        RuntimeConfigDocument rev10 = sampleDocument(10L, true);
        String encoded10 = CODEC.encode(rev10);
        String name10 = RemoteConfigMirror.fileNameFor(10L, encoded10);
        Files.writeString(new File(dir, name10).toPath(), encoded10, StandardCharsets.UTF_8);

        // Torn write at revision 26 (prefix of valid JSON).
        RuntimeConfigDocument rev26 = sampleDocument(26L, false);
        String encoded26 = CODEC.encode(rev26);
        String name26 = RemoteConfigMirror.fileNameFor(26L, encoded26);
        Files.writeString(
                new File(dir, name26).toPath(),
                encoded26.substring(0, encoded26.length() / 2),
                StandardCharsets.UTF_8);

        // Mismatched revision header vs filename (filename claims v27, payload is rev 10).
        String name27 = "runtime_config_v27_"
                + RemoteConfigMirror.sha256Prefix(encoded10.getBytes(StandardCharsets.UTF_8))
                + ".json";
        Files.writeString(new File(dir, name27).toPath(), encoded10, StandardCharsets.UTF_8);

        // Oversized payload at revision 28.
        byte[] huge = new byte[RuntimeConfigValidator.MAX_JSON_BYTES + 16];
        String name28 = "runtime_config_v28_" + RemoteConfigMirror.sha256Prefix(huge) + ".json";
        Files.write(new File(dir, name28).toPath(), huge);

        List<RemoteConfigMirror.Descriptor> candidates =
                RemoteConfigMirror.listCandidates(backend);
        assertEquals(4, candidates.size());
        assertEquals(28L, candidates.get(0).revision);
        assertEquals(27L, candidates.get(1).revision);
        assertEquals(26L, candidates.get(2).revision);
        assertEquals(10L, candidates.get(3).revision);

        assertNull(RemoteConfigMirror.readDocument(backend, candidates.get(0), CODEC));
        assertNull(RemoteConfigMirror.readDocument(backend, candidates.get(1), CODEC));
        assertNull(RemoteConfigMirror.readDocument(backend, candidates.get(2), CODEC));
        assertEquals(rev10, RemoteConfigMirror.readDocument(backend, candidates.get(3), CODEC));
    }

    private static RuntimeConfigDocument sampleDocument(long revision, boolean masterEnabled) {
        GlobalFeatureConfig global = new GlobalFeatureConfig(
                masterEnabled,
                false,
                false,
                ModuleSettings.PRESET_BALANCED,
                GlobalFeatureConfig.defaults().legacyFeatures());
        return new RuntimeConfigDocument(
                RuntimeConfigDocument.DOCUMENT_TYPE,
                RuntimeConfigDocument.CURRENT_SCHEMA_VERSION,
                revision,
                1_700_000_000_000L + revision,
                global,
                ResidencyPolicyDocument.empty());
    }

    static final class DirectoryBackend
            implements RemoteConfigMirror.WriterBackend, RemoteConfigMirror.ReaderBackend {
        private final File dir;

        DirectoryBackend(File dir) {
            this.dir = dir;
        }

        @Override
        public String[] listFiles() {
            String[] names = dir.list();
            return names == null ? new String[0] : names;
        }

        @Override
        public ParcelFileDescriptor openFile(String name) {
            try {
                File file = new File(dir, name);
                return ParcelFileDescriptor.open(
                        file,
                        ParcelFileDescriptor.MODE_CREATE | ParcelFileDescriptor.MODE_READ_WRITE);
            } catch (FileNotFoundException error) {
                throw new IllegalStateException(error);
            }
        }

        @Override
        public boolean deleteFile(String name) {
            return new File(dir, name).delete();
        }
    }
}
