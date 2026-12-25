package com.frostwork.bgenhance.hooks.athena;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.Enumeration;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * Loads DEX images from Athena APK(s), automatically falling back to sibling ART VDEX files
 * ({@code oat/<isa>/<stem>.vdex}, VDEX v021 and v027) when system APKs are dexpreopt-stripped.
 */
final class AthenaDexContainerLoader {
    private static final int MAX_ENTRY_BYTES = 64 * 1024 * 1024;
    private static final long MAX_TOTAL_BYTES = 128L * 1024L * 1024L;
    private static final int MAX_DEX_IMAGES = 64;
    private static final int VDEX_SECTION_DEX_FILE = 1;
    private static final int MAX_VDEX_SECTIONS = 16;
    private static final int MAX_VDEX_DEX_COUNT = 256;

    private AthenaDexContainerLoader() {}

    static LoadResult loadFromApks(List<File> apkFiles, List<String> preferredAbis) {
        if (apkFiles == null || apkFiles.isEmpty()) {
            return LoadResult.failed(Status.NO_SOURCE_APK, "no APK source files supplied");
        }
        try {
            return loadFromApksChecked(apkFiles, preferredAbis);
        } catch (OutOfMemoryError error) {
            return LoadResult.failed(Status.IO_ERROR, "OOM");
        } catch (RuntimeException error) {
            return LoadResult.failed(
                    Status.MALFORMED_CONTAINER, error.getClass().getSimpleName());
        }
    }

    private static LoadResult loadFromApksChecked(
            List<File> apkFiles, List<String> preferredAbis) {
        List<AthenaDexReader.DexImage> images = new ArrayList<>();
        List<FileStamp> sourceStamps = new ArrayList<>();
        long[] remainingTotalBytes = new long[]{MAX_TOTAL_BYTES};

        for (File apk : apkFiles) {
            if (apk == null || !apk.isFile()) continue;
            sourceStamps.add(FileStamp.of(apk));
            int beforeApk = images.size();
            try {
                readDexEntriesFromZip(apk, images, remainingTotalBytes);
            } catch (AthenaDexReader.DexFormatException error) {
                return LoadResult.failed(
                        error.reason() == AthenaDexReader.Reason.UNSUPPORTED_CDEX
                                ? Status.UNSUPPORTED_CDEX
                                : Status.MALFORMED_CONTAINER,
                        error.getMessage());
            } catch (IOException error) {
                return LoadResult.failed(Status.IO_ERROR, error.getClass().getSimpleName());
            }

            if (images.size() > beforeApk) continue;

            // Stripped system APK: try sibling oat/<isa>/<stem>.vdex.
            File vdex = findSiblingVdex(apk, preferredAbis);
            if (vdex == null) continue;
            sourceStamps.add(FileStamp.of(vdex));
            try {
                byte[] vdexBytes = readBoundedFile(vdex, remainingTotalBytes);
                List<AthenaDexReader.DexImage> vdexImages = parseVdex(vdexBytes);
                appendBounded(images, vdexImages);
            } catch (VdexFormatException error) {
                return LoadResult.failed(error.status, error.getMessage());
            } catch (AthenaDexReader.DexFormatException error) {
                return LoadResult.failed(
                        error.reason() == AthenaDexReader.Reason.UNSUPPORTED_CDEX
                                ? Status.UNSUPPORTED_CDEX
                                : Status.MALFORMED_CONTAINER,
                        error.getMessage());
            } catch (IOException error) {
                return LoadResult.failed(Status.IO_ERROR, error.getClass().getSimpleName());
            }
        }

        if (!images.isEmpty()) {
            return LoadResult.loaded(images, sourceStamps);
        }
        return LoadResult.failed(Status.NO_DEX_FOUND, "no DEX or VDEX bytecode found");
    }

    static List<AthenaDexReader.DexImage> parseVdex(byte[] vdexBytes)
            throws VdexFormatException, AthenaDexReader.DexFormatException {
        Objects.requireNonNull(vdexBytes, "vdexBytes");
        if (vdexBytes.length < 12
                || vdexBytes[0] != 'v'
                || vdexBytes[1] != 'd'
                || vdexBytes[2] != 'e'
                || vdexBytes[3] != 'x') {
            throw new VdexFormatException(Status.MALFORMED_CONTAINER, "invalid VDEX magic");
        }
        String version = readAscii4(vdexBytes, 4);
        if ("027".equals(version)) {
            return parseVdex027(vdexBytes);
        }
        if ("021".equals(version)) {
            return parseVdex021(vdexBytes);
        }
        throw new VdexFormatException(
                Status.UNSUPPORTED_VDEX_VERSION, "unsupported VDEX version " + version);
    }

    private static List<AthenaDexReader.DexImage> parseVdex027(byte[] data)
            throws VdexFormatException, AthenaDexReader.DexFormatException {
        int sectionCount = AthenaDexReader.readI32(data, 8);
        if (sectionCount <= 0 || sectionCount > MAX_VDEX_SECTIONS) {
            throw new VdexFormatException(
                    Status.MALFORMED_CONTAINER, "invalid VDEX v027 section count");
        }
        long headerTableEnd = 12L + sectionCount * 12L;
        if (headerTableEnd > data.length) {
            throw new VdexFormatException(
                    Status.MALFORMED_CONTAINER, "truncated VDEX v027 section table");
        }
        for (int i = 0; i < sectionCount; i++) {
            int entryPos = 12 + i * 12;
            int kind = AthenaDexReader.readI32(data, entryPos);
            int offset = AthenaDexReader.readI32(data, entryPos + 4);
            int size = AthenaDexReader.readI32(data, entryPos + 8);
            if (kind != VDEX_SECTION_DEX_FILE) continue;
            if (size == 0) {
                throw new VdexFormatException(Status.NO_DEX_FOUND, "empty VDEX v027 dex section");
            }
            if (offset < 0 || size < 0 || (long) offset + size > data.length) {
                throw new VdexFormatException(
                        Status.MALFORMED_CONTAINER, "VDEX v027 dex section out of bounds");
            }
            return parseDexSectionPayload(data, offset, offset + size, false);
        }
        throw new VdexFormatException(Status.NO_DEX_FOUND, "VDEX v027 missing dex section");
    }

    private static List<AthenaDexReader.DexImage> parseVdex021(byte[] data)
            throws VdexFormatException, AthenaDexReader.DexFormatException {
        if (data.length < 20) {
            throw new VdexFormatException(
                    Status.MALFORMED_CONTAINER, "truncated VDEX v021 header");
        }
        String dexSectionVersion = readAscii4(data, 8);
        if ("000".equals(dexSectionVersion)) {
            throw new VdexFormatException(Status.NO_DEX_FOUND, "VDEX v021 has no dex section");
        }
        if (!"002".equals(dexSectionVersion)) {
            throw new VdexFormatException(
                    Status.UNSUPPORTED_VDEX_VERSION,
                    "unsupported VDEX v021 dex section version " + dexSectionVersion);
        }
        int numDexFiles = AthenaDexReader.readI32(data, 12);
        if (numDexFiles <= 0 || numDexFiles > MAX_VDEX_DEX_COUNT) {
            throw new VdexFormatException(
                    Status.MALFORMED_CONTAINER, "invalid VDEX v021 dex file count");
        }
        long dexSectionHeaderOff = 20L + numDexFiles * 4L;
        if (dexSectionHeaderOff + 12L > data.length) {
            throw new VdexFormatException(
                    Status.MALFORMED_CONTAINER, "truncated VDEX v021 dex section header");
        }
        int dexSize = AthenaDexReader.readI32(data, (int) dexSectionHeaderOff);
        int dexSharedDataSize = AthenaDexReader.readI32(data, (int) dexSectionHeaderOff + 4);
        int quickeningInfoSize = AthenaDexReader.readI32(data, (int) dexSectionHeaderOff + 8);
        long dexStart = dexSectionHeaderOff + 12L;
        if (dexSize <= 0
                || dexSharedDataSize < 0
                || quickeningInfoSize < 0
                || dexStart + dexSize + dexSharedDataSize + quickeningInfoSize > data.length) {
            throw new VdexFormatException(
                    Status.MALFORMED_CONTAINER, "invalid VDEX v021 dex section sizes");
        }
        if (quickeningInfoSize > 0) {
            throw new VdexFormatException(
                    Status.UNSUPPORTED_VDEX_VERSION,
                    "quickened VDEX v021 is unsupported");
        }
        return parseDexSectionPayload(data, (int) dexStart, (int) (dexStart + dexSize), true);
    }

    private static List<AthenaDexReader.DexImage> parseDexSectionPayload(
            byte[] data, int sectionStart, int sectionEnd, boolean allowQuickeningPrefix)
            throws VdexFormatException, AthenaDexReader.DexFormatException {
        List<AthenaDexReader.DexImage> images = new ArrayList<>();
        int pos = sectionStart;
        while (pos + 0x70 <= sectionEnd) {
            if (allowQuickeningPrefix
                    && !AthenaDexReader.hasDexMagic(data, pos, sectionEnd)
                    && !AthenaDexReader.isCompactDex(data, pos, sectionEnd)
                    && pos + 4 + 0x70 <= sectionEnd
                    && (AthenaDexReader.hasDexMagic(data, pos + 4, sectionEnd)
                            || AthenaDexReader.isCompactDex(data, pos + 4, sectionEnd))) {
                pos += 4;
            }
            if (AthenaDexReader.isCompactDex(data, pos, sectionEnd)) {
                throw new VdexFormatException(
                        Status.UNSUPPORTED_CDEX, "VDEX contains CompactDex");
            }
            if (!AthenaDexReader.hasDexMagic(data, pos, sectionEnd)) {
                break;
            }
            int version = AthenaDexReader.parseDexVersion(data, pos, sectionEnd);
            int headerSize = AthenaDexReader.readU32Checked(data, pos + 36, "header_size");
            int sliceSize;
            if (version >= 41 && headerSize >= 0x78) {
                sliceSize = AthenaDexReader.readU32Checked(data, pos + 0x70, "container_size");
            } else {
                sliceSize = AthenaDexReader.readU32Checked(data, pos + 32, "file_size");
            }
            if (sliceSize < 0x70 || (long) pos + sliceSize > sectionEnd) {
                throw new VdexFormatException(
                        Status.MALFORMED_CONTAINER, "embedded DEX slice out of bounds");
            }
            appendBounded(images, AthenaDexReader.parse(data, pos, sliceSize));
            pos = align4(pos + sliceSize);
        }
        if (images.isEmpty()) {
            throw new VdexFormatException(
                    Status.NO_DEX_FOUND, "no standard DEX found in VDEX section");
        }
        return Collections.unmodifiableList(images);
    }

    private static void readDexEntriesFromZip(
            File apk,
            List<AthenaDexReader.DexImage> out,
            long[] remainingTotalBytes)
            throws IOException, AthenaDexReader.DexFormatException {
        try (ZipFile zip = new ZipFile(apk)) {
            List<ZipEntry> dexEntries = new ArrayList<>();
            Enumeration<? extends ZipEntry> entries = zip.entries();
            while (entries.hasMoreElements()) {
                ZipEntry entry = entries.nextElement();
                if (entry.isDirectory()) continue;
                String name = entry.getName();
                if (isRootDexEntry(name)) {
                    dexEntries.add(entry);
                }
            }
            dexEntries.sort(Comparator.comparingInt(
                    entry -> dexEntryOrder(entry.getName())));
            for (ZipEntry entry : dexEntries) {
                byte[] dexBytes = readBoundedEntry(zip, entry, remainingTotalBytes);
                appendBounded(out, AthenaDexReader.parse(dexBytes));
            }
        }
    }

    static boolean isRootDexEntry(String name) {
        if (name == null || !name.startsWith("classes") || !name.endsWith(".dex")) {
            return false;
        }
        if (name.indexOf('/') >= 0) return false;
        String middle = name.substring("classes".length(), name.length() - ".dex".length());
        if (middle.isEmpty()) return true;
        for (int i = 0; i < middle.length(); i++) {
            char ch = middle.charAt(i);
            if (ch < '0' || ch > '9') return false;
        }
        return true;
    }

    private static int dexEntryOrder(String name) {
        String middle = name.substring("classes".length(), name.length() - ".dex".length());
        if (middle.isEmpty()) return 1;
        try {
            return Integer.parseInt(middle);
        } catch (NumberFormatException ignored) {
            return Integer.MAX_VALUE;
        }
    }

    static File findSiblingVdex(File apk, List<String> preferredAbis) {
        File parent = apk.getParentFile();
        if (parent == null) return null;
        File oatDir = new File(parent, "oat");
        if (!oatDir.isDirectory()) return null;

        String apkName = apk.getName();
        String stem = apkName.toLowerCase(Locale.ROOT).endsWith(".apk")
                ? apkName.substring(0, apkName.length() - 4)
                : apkName;
        String vdexName = stem + ".vdex";

        Set<String> candidateIsas = new LinkedHashSet<>();
        if (preferredAbis != null) {
            for (String abi : preferredAbis) {
                String isa = abiToInstructionSet(abi);
                if (isa != null) candidateIsas.add(isa);
            }
        }
        candidateIsas.add("arm64");
        candidateIsas.add("arm");
        candidateIsas.add("x86_64");
        candidateIsas.add("x86");

        for (String isa : candidateIsas) {
            File candidate = new File(new File(oatDir, isa), vdexName);
            if (candidate.isFile()) return candidate;
        }
        File[] children = oatDir.listFiles();
        if (children != null) {
            for (File child : children) {
                if (!child.isDirectory()) continue;
                File candidate = new File(child, vdexName);
                if (candidate.isFile()) return candidate;
            }
        }
        return null;
    }

    static String abiToInstructionSet(String abi) {
        if (abi == null) return null;
        switch (abi) {
            case "arm64-v8a": return "arm64";
            case "armeabi-v7a":
            case "armeabi": return "arm";
            case "x86_64": return "x86_64";
            case "x86": return "x86";
            case "riscv64": return "riscv64";
            default: return null;
        }
    }

    private static void appendBounded(
            List<AthenaDexReader.DexImage> target, List<AthenaDexReader.DexImage> added)
            throws AthenaDexReader.DexFormatException {
        if (target.size() + added.size() > MAX_DEX_IMAGES) {
            throw new AthenaDexReader.DexFormatException(
                    AthenaDexReader.Reason.MALFORMED_SECTION, "too many DEX images");
        }
        target.addAll(added);
    }

    private static byte[] readBoundedEntry(
            ZipFile zip, ZipEntry entry, long[] remainingTotalBytes) throws IOException {
        long declared = entry.getSize();
        if (declared > MAX_ENTRY_BYTES || declared > remainingTotalBytes[0]) {
            throw new IOException("DEX entry exceeds size limit");
        }
        try (InputStream input = zip.getInputStream(entry)) {
            return readBoundedStream(input, remainingTotalBytes);
        }
    }

    private static byte[] readBoundedFile(File file, long[] remainingTotalBytes)
            throws IOException {
        long length = file.length();
        if (length > MAX_ENTRY_BYTES || length > remainingTotalBytes[0]) {
            throw new IOException("VDEX file exceeds size limit");
        }
        try (InputStream input = new FileInputStream(file)) {
            return readBoundedStream(input, remainingTotalBytes);
        }
    }

    private static byte[] readBoundedStream(InputStream input, long[] remainingTotalBytes)
            throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buffer = new byte[8192];
        int total = 0;
        int read;
        while ((read = input.read(buffer)) != -1) {
            total += read;
            remainingTotalBytes[0] -= read;
            if (total > MAX_ENTRY_BYTES || remainingTotalBytes[0] < 0L) {
                throw new IOException("bytecode stream exceeds size limit");
            }
            out.write(buffer, 0, read);
        }
        return out.toByteArray();
    }

    private static String readAscii4(byte[] data, int offset) {
        StringBuilder out = new StringBuilder(4);
        for (int i = 0; i < 4; i++) {
            byte b = data[offset + i];
            if (b == 0) break;
            out.append((char) (b & 0xFF));
        }
        return out.toString();
    }

    private static int align4(int value) {
        return (value + 3) & ~3;
    }

    enum Status {
        LOADED,
        NO_SOURCE_APK,
        NO_DEX_FOUND,
        UNSUPPORTED_CDEX,
        UNSUPPORTED_VDEX_VERSION,
        MALFORMED_CONTAINER,
        IO_ERROR
    }

    static final class FileStamp {
        private final String path;
        private final long lastModified;
        private final long size;

        FileStamp(String path, long lastModified, long size) {
            this.path = Objects.requireNonNull(path, "path");
            this.lastModified = lastModified;
            this.size = size;
        }

        static FileStamp of(File file) {
            return new FileStamp(file.getAbsolutePath(), file.lastModified(), file.length());
        }

        String path() { return path; }
        long lastModified() { return lastModified; }
        long size() { return size; }

        @Override
        public boolean equals(Object other) {
            if (this == other) return true;
            if (!(other instanceof FileStamp)) return false;
            FileStamp that = (FileStamp) other;
            return lastModified == that.lastModified
                    && size == that.size
                    && path.equals(that.path);
        }

        @Override
        public int hashCode() {
            return Objects.hash(path, lastModified, size);
        }
    }

    static final class LoadResult {
        private final Status status;
        private final List<AthenaDexReader.DexImage> images;
        private final List<FileStamp> sourceStamps;
        private final String detail;

        private LoadResult(
                Status status,
                List<AthenaDexReader.DexImage> images,
                List<FileStamp> sourceStamps,
                String detail) {
            this.status = Objects.requireNonNull(status, "status");
            this.images = Collections.unmodifiableList(new ArrayList<>(images));
            this.sourceStamps = Collections.unmodifiableList(new ArrayList<>(sourceStamps));
            this.detail = detail == null ? "" : detail;
        }

        static LoadResult loaded(
                List<AthenaDexReader.DexImage> images, List<FileStamp> sourceStamps) {
            return new LoadResult(Status.LOADED, images, sourceStamps, "");
        }

        static LoadResult failed(Status status, String detail) {
            return new LoadResult(
                    status, Collections.emptyList(), Collections.emptyList(), detail);
        }

        Status status() { return status; }
        boolean isLoaded() { return status == Status.LOADED && !images.isEmpty(); }
        List<AthenaDexReader.DexImage> images() { return images; }
        List<FileStamp> sourceStamps() { return sourceStamps; }
        String detail() { return detail; }
    }

    private static final class VdexFormatException extends Exception {
        private final Status status;

        VdexFormatException(Status status, String message) {
            super(message);
            this.status = status;
        }
    }
}
