package com.frostwork.bgenhance;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import android.os.ParcelFileDescriptor;
import com.frostwork.bgenhance.residency.config.GlobalFeatureConfig;
import com.frostwork.bgenhance.residency.config.RuntimeConfigCodec;
import com.frostwork.bgenhance.residency.config.RuntimeConfigDocument;
import com.frostwork.bgenhance.residency.model.ResidencyPolicyDocument;
import java.io.File;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 34, manifest = Config.NONE)
public final class ModuleApplicationSyncTest {
    private static final RuntimeConfigCodec CODEC = new RuntimeConfigCodec();

    @Rule
    public final TemporaryFolder tempFolder = new TemporaryFolder();
    @Test
    public void connectedSyncErrorRetriesEvenWhenRevisionAlreadyMatches() {
        assertTrue(ModuleApplication.shouldRetryConfigSync(true, 8, 8, "commit_failed"));
    }

    @Test
    public void staleRevisionRetriesWithoutAnExplicitError() {
        assertTrue(ModuleApplication.shouldRetryConfigSync(true, 7, 8, ""));
    }

    @Test
    public void successfulCurrentRevisionDoesNotRetry() {
        assertFalse(ModuleApplication.shouldRetryConfigSync(true, 8, 8, ""));
        assertFalse(ModuleApplication.shouldRetryConfigSync(true, 9, 8, null));
    }

    @Test
    public void disconnectedServiceNeverSchedulesSyncWork() {
        assertFalse(ModuleApplication.shouldRetryConfigSync(false, 7, 8, "disconnected"));
    }

    @Test
    public void publishMirrorBestEffortSkipsIdenticalMirrorAndWritesNewRevision()
            throws Exception {
        File dir = tempFolder.newFolder("mirror-sync");
        AtomicInteger opens = new AtomicInteger();
        RemoteConfigMirrorTest.DirectoryBackend delegate =
                new RemoteConfigMirrorTest.DirectoryBackend(dir);
        RemoteConfigMirror.WriterBackend counting = new RemoteConfigMirror.WriterBackend() {
            @Override
            public String[] listFiles() {
                return delegate.listFiles();
            }

            @Override
            public ParcelFileDescriptor openFile(String name) {
                opens.incrementAndGet();
                return delegate.openFile(name);
            }

            @Override
            public boolean deleteFile(String name) {
                return delegate.deleteFile(name);
            }
        };

        RuntimeConfigDocument rev10 = sampleDocument(10L);
        String encoded10 = CODEC.encode(rev10);
        String first = ModuleApplication.publishMirrorBestEffort(counting, rev10, encoded10, "");
        assertFalse(first.isEmpty());
        assertEquals(1, opens.get());

        // Identical revision + content within the same service session skips redundant writes.
        String skipped = ModuleApplication.publishMirrorBestEffort(
                counting, rev10, encoded10, first);
        assertEquals(first, skipped);
        assertEquals(1, opens.get());

        RuntimeConfigDocument rev11 = sampleDocument(11L);
        String encoded11 = CODEC.encode(rev11);
        String second = ModuleApplication.publishMirrorBestEffort(
                counting, rev11, encoded11, first);
        assertFalse(second.isEmpty());
        assertEquals(2, opens.get());
        assertFalse(new File(dir, first).exists());
        assertTrue(new File(dir, second).exists());
    }

    @Test
    public void publishMirrorBestEffortSwallowsUnsupportedRemoteFileFailure() {
        RuntimeConfigDocument rev10 = sampleDocument(10L);
        String encoded10 = CODEC.encode(rev10);
        RemoteConfigMirror.WriterBackend unsupported = new RemoteConfigMirror.WriterBackend() {
            @Override public String[] listFiles() { throw new UnsupportedOperationException(); }
            @Override public ParcelFileDescriptor openFile(String name) {
                throw new UnsupportedOperationException("remote files unsupported");
            }
            @Override public boolean deleteFile(String name) {
                throw new UnsupportedOperationException();
            }
        };

        assertEquals("", ModuleApplication.publishMirrorBestEffort(
                unsupported, rev10, encoded10, ""));
        assertEquals(
                ModuleApplication.MirrorOutcome.UNSUPPORTED,
                ModuleApplication.publishMirrorWithStatus(unsupported, rev10, encoded10, "").outcome);
    }

    @Test
    public void transientMirrorFailureMarksRetryNeededWithoutBreakingUnsupportedPath() {
        RuntimeConfigDocument rev10 = sampleDocument(10L);
        String encoded10 = CODEC.encode(rev10);
        RemoteConfigMirror.WriterBackend failing = new RemoteConfigMirror.WriterBackend() {
            @Override public String[] listFiles() { return new String[0]; }
            @Override public ParcelFileDescriptor openFile(String name) {
                throw new IllegalStateException("io_busy");
            }
            @Override public boolean deleteFile(String name) { return false; }
        };

        assertEquals(
                ModuleApplication.MirrorOutcome.FAILED,
                ModuleApplication.publishMirrorWithStatus(failing, rev10, encoded10, "").outcome);
        assertTrue(ModuleApplication.shouldRetryConfigSync(true, 10, 10, "", true));
        assertFalse(ModuleApplication.shouldRetryConfigSync(false, 10, 10, "", true));
    }

    private static RuntimeConfigDocument sampleDocument(long revision) {
        return new RuntimeConfigDocument(
                RuntimeConfigDocument.DOCUMENT_TYPE,
                RuntimeConfigDocument.CURRENT_SCHEMA_VERSION,
                revision,
                1_700_000_000_000L + revision,
                GlobalFeatureConfig.defaults(),
                ResidencyPolicyDocument.empty());
    }
}
