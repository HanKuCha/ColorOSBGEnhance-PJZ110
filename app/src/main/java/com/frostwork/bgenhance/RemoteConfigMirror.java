package com.frostwork.bgenhance;

import android.os.ParcelFileDescriptor;
import com.frostwork.bgenhance.residency.config.RuntimeConfigCodec;
import com.frostwork.bgenhance.residency.config.RuntimeConfigDocument;
import com.frostwork.bgenhance.residency.config.RuntimeConfigValidator;
import io.github.libxposed.api.XposedModule;
import io.github.libxposed.service.XposedService;
import java.io.ByteArrayOutputStream;
import java.io.FileNotFoundException;
import java.io.IOException;
import java.io.SyncFailedException;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Objects;

/**
 * Integrity-verified remote file mirror for the canonical runtime configuration envelope.
 * Used as a fallback when a framework drops RemotePreferences push callbacks in system_server.
 */
final class RemoteConfigMirror {
    static final String FILE_PREFIX = "runtime_config_v";
    static final String FILE_SUFFIX = ".json";
    static final int HASH_HEX_LENGTH = 8;
    private static final int IO_BUFFER_BYTES = 8 * 1024;
    private static final char[] HEX = "0123456789abcdef".toCharArray();

    private RemoteConfigMirror() {}

    interface WriterBackend {
        String[] listFiles();
        ParcelFileDescriptor openFile(String name);
        boolean deleteFile(String name);

        static WriterBackend forService(XposedService service) {
            Objects.requireNonNull(service, "service");
            return new WriterBackend() {
                @Override
                public String[] listFiles() {
                    return service.listRemoteFiles();
                }

                @Override
                public ParcelFileDescriptor openFile(String name) {
                    return service.openRemoteFile(name);
                }

                @Override
                public boolean deleteFile(String name) {
                    return service.deleteRemoteFile(name);
                }
            };
        }
    }

    interface ReaderBackend {
        String[] listFiles();
        ParcelFileDescriptor openFile(String name) throws FileNotFoundException;

        static ReaderBackend forModule(XposedModule module) {
            Objects.requireNonNull(module, "module");
            return new ReaderBackend() {
                @Override
                public String[] listFiles() {
                    return module.listRemoteFiles();
                }

                @Override
                public ParcelFileDescriptor openFile(String name) throws FileNotFoundException {
                    return module.openRemoteFile(name);
                }
            };
        }
    }

    static final class Descriptor implements Comparable<Descriptor> {
        final String fileName;
        final long revision;
        final String sha256Prefix;

        Descriptor(String fileName, long revision, String sha256Prefix) {
            this.fileName = Objects.requireNonNull(fileName, "fileName");
            this.revision = revision;
            this.sha256Prefix = Objects.requireNonNull(sha256Prefix, "sha256Prefix");
        }

        @Override
        public int compareTo(Descriptor other) {
            int byRevision = Long.compare(other.revision, revision);
            if (byRevision != 0) return byRevision;
            return other.fileName.compareTo(fileName);
        }

        @Override
        public boolean equals(Object obj) {
            if (this == obj) return true;
            if (!(obj instanceof Descriptor)) return false;
            Descriptor other = (Descriptor) obj;
            return revision == other.revision
                    && fileName.equals(other.fileName)
                    && sha256Prefix.equals(other.sha256Prefix);
        }

        @Override
        public int hashCode() {
            return Objects.hash(fileName, revision, sha256Prefix);
        }
    }

    static String fileNameFor(long revision, String encodedJson) {
        if (revision < 0L) throw new IllegalArgumentException("revision < 0");
        byte[] payload = encodeUtf8(encodedJson);
        return FILE_PREFIX + revision + "_" + sha256Prefix(payload) + FILE_SUFFIX;
    }

    static Descriptor parseDescriptor(String fileName) {
        if (fileName == null
                || !fileName.startsWith(FILE_PREFIX)
                || !fileName.endsWith(FILE_SUFFIX)) {
            return null;
        }
        int bodyStart = FILE_PREFIX.length();
        int bodyEnd = fileName.length() - FILE_SUFFIX.length();
        int separator = fileName.indexOf('_', bodyStart);
        if (separator <= bodyStart || separator >= bodyEnd) return null;

        int hashLength = bodyEnd - separator - 1;
        if (hashLength != HASH_HEX_LENGTH) return null;

        String revisionText = fileName.substring(bodyStart, separator);
        for (int i = 0; i < revisionText.length(); i++) {
            char c = revisionText.charAt(i);
            if (c < '0' || c > '9') return null;
        }
        long revision;
        try {
            revision = Long.parseLong(revisionText);
        } catch (NumberFormatException ignored) {
            return null;
        }
        if (revision < 0L) return null;

        String hash = fileName.substring(separator + 1, bodyEnd);
        for (int i = 0; i < hash.length(); i++) {
            char c = hash.charAt(i);
            boolean hex = (c >= '0' && c <= '9') || (c >= 'a' && c <= 'f');
            if (!hex) return null;
        }
        return new Descriptor(fileName, revision, hash);
    }

    static String publish(
            WriterBackend backend,
            RuntimeConfigDocument document,
            String encodedJson) throws IOException {
        Objects.requireNonNull(backend, "backend");
        Objects.requireNonNull(document, "document");
        byte[] payload = encodeUtf8(encodedJson);
        String targetName = FILE_PREFIX + document.revision()
                + "_" + sha256Prefix(payload) + FILE_SUFFIX;

        ParcelFileDescriptor descriptor = backend.openFile(targetName);
        if (descriptor == null) {
            throw new IOException("remote file unavailable: " + targetName);
        }
        try (ParcelFileDescriptor.AutoCloseOutputStream output =
                new ParcelFileDescriptor.AutoCloseOutputStream(descriptor)) {
            FileChannel channel = output.getChannel();
            channel.position(0L);
            channel.truncate(0L);
            output.write(payload);
            output.flush();
            try {
                output.getFD().sync();
            } catch (SyncFailedException ignored) {
                // Not every remote backing store exposes fsync semantics.
            }
        }

        pruneObsoleteFiles(backend, targetName);
        return targetName;
    }

    static List<Descriptor> listCandidates(ReaderBackend backend) {
        Objects.requireNonNull(backend, "backend");
        String[] names = backend.listFiles();
        if (names == null || names.length == 0) return Collections.emptyList();
        ArrayList<Descriptor> candidates = new ArrayList<>();
        for (String name : names) {
            Descriptor descriptor = parseDescriptor(name);
            if (descriptor != null) candidates.add(descriptor);
        }
        if (candidates.size() > 1) Collections.sort(candidates);
        return candidates;
    }

    static RuntimeConfigDocument readDocument(
            ReaderBackend backend,
            Descriptor descriptor,
            RuntimeConfigCodec codec) {
        Objects.requireNonNull(backend, "backend");
        Objects.requireNonNull(descriptor, "descriptor");
        Objects.requireNonNull(codec, "codec");
        try {
            ParcelFileDescriptor pfd = backend.openFile(descriptor.fileName);
            if (pfd == null) return null;
            byte[] payload = readBoundedBytes(pfd, RuntimeConfigValidator.MAX_JSON_BYTES);
            if (payload == null || payload.length == 0) return null;
            if (!descriptor.sha256Prefix.equals(sha256Prefix(payload))) return null;
            RuntimeConfigDocument decoded = codec.decode(
                    new String(payload, StandardCharsets.UTF_8));
            if (decoded.revision() != descriptor.revision) return null;
            return decoded;
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static void pruneObsoleteFiles(WriterBackend backend, String keepFileName) {
        String[] existing;
        try {
            existing = backend.listFiles();
        } catch (Throwable ignored) {
            return;
        }
        if (existing == null) return;
        for (String name : existing) {
            if (keepFileName.equals(name) || parseDescriptor(name) == null) continue;
            try {
                backend.deleteFile(name);
            } catch (Throwable ignored) {
                // Cleanup is best effort and cannot undo a newly published mirror.
            }
        }
    }

    private static byte[] encodeUtf8(String encodedJson) {
        if (encodedJson == null || encodedJson.isEmpty()) {
            throw new IllegalArgumentException("encoded runtime config must not be empty");
        }
        byte[] payload = encodedJson.getBytes(StandardCharsets.UTF_8);
        if (payload.length > RuntimeConfigValidator.MAX_JSON_BYTES) {
            throw new IllegalArgumentException("encoded runtime config exceeds size limit");
        }
        return payload;
    }

    private static byte[] readBoundedBytes(ParcelFileDescriptor pfd, int maxBytes)
            throws IOException {
        try (ParcelFileDescriptor.AutoCloseInputStream input =
                new ParcelFileDescriptor.AutoCloseInputStream(pfd)) {
            ByteArrayOutputStream output = new ByteArrayOutputStream();
            byte[] buffer = new byte[IO_BUFFER_BYTES];
            int total = 0;
            int read;
            while ((read = input.read(buffer)) != -1) {
                total += read;
                if (total > maxBytes) return null;
                output.write(buffer, 0, read);
            }
            return output.toByteArray();
        }
    }

    static String sha256Prefix(byte[] payload) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(payload);
            char[] out = new char[HASH_HEX_LENGTH];
            for (int i = 0; i < HASH_HEX_LENGTH / 2; i++) {
                int value = digest[i] & 0xFF;
                out[i * 2] = HEX[value >>> 4];
                out[i * 2 + 1] = HEX[value & 0x0F];
            }
            return new String(out);
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("SHA-256 unavailable", impossible);
        }
    }
}
