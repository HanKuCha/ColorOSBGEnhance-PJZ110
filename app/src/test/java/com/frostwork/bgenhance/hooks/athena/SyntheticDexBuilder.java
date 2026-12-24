package com.frostwork.bgenhance.hooks.athena;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.lang.reflect.Modifier;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeSet;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/**
 * Pure-Java synthetic DEX (v035 & v041 container), VDEX (v021 & v027), and APK builder for
 * hermetic JVM unit tests without requiring external Android build-tools binaries.
 */
final class SyntheticDexBuilder {
    private static final int ENDIAN_CONSTANT = 0x12345678;
    private static final int NO_INDEX = 0xFFFFFFFF;

    private final List<ClassSpec> classes = new ArrayList<>();

    ClassBuilder addClass(String descriptor, String superDescriptor, int accessFlags) {
        ClassSpec spec = new ClassSpec(descriptor, superDescriptor, accessFlags);
        classes.add(spec);
        return new ClassBuilder(spec);
    }

    byte[] buildDex35() {
        return buildSingleDex(35, 0, 0);
    }

    static byte[] buildDex41Container(SyntheticDexBuilder... parts) {
        List<byte[]> logical = new ArrayList<>(parts.length);
        int totalSize = 0;
        for (SyntheticDexBuilder part : parts) {
            byte[] preliminary = part.buildSingleDex(41, 0, 0);
            logical.add(preliminary);
            totalSize += preliminary.length;
        }
        // Rebuild each logical header with the actual container base offset and total container size.
        ByteArrayOutputStream out = new ByteArrayOutputStream(totalSize);
        int headerOffset = 0;
        for (SyntheticDexBuilder part : parts) {
            byte[] slice = part.buildSingleDex(41, headerOffset, totalSize);
            out.write(slice, 0, slice.length);
            headerOffset += slice.length;
        }
        return out.toByteArray();
    }

    static byte[] wrapInVdex027(byte[]... dexSlices) {
        ByteArrayOutputStream dexSection = new ByteArrayOutputStream();
        for (byte[] slice : dexSlices) {
            dexSection.write(slice, 0, slice.length);
            pad4(dexSection);
        }
        byte[] payload = dexSection.toByteArray();
        // Header: 12 bytes + 2 section headers (24 bytes) = 36 bytes
        int checksumOff = 36;
        int checksumSize = dexSlices.length * 4;
        int dexOff = checksumOff + checksumSize;
        ByteArrayOutputStream out = new ByteArrayOutputStream(dexOff + payload.length);
        writeAscii(out, "vdex");
        writeAscii(out, "027\0");
        writeLe32(out, 2); // num_sections
        // Section 0: kChecksumSection
        writeLe32(out, 0);
        writeLe32(out, checksumOff);
        writeLe32(out, checksumSize);
        // Section 1: kDexFileSection
        writeLe32(out, 1);
        writeLe32(out, dexOff);
        writeLe32(out, payload.length);
        for (int i = 0; i < dexSlices.length; i++) {
            writeLe32(out, 0x12340000 + i);
        }
        out.write(payload, 0, payload.length);
        return out.toByteArray();
    }

    static byte[] wrapInVdex021(boolean withQuickeningPrefix, byte[]... dexSlices) {
        ByteArrayOutputStream dexSection = new ByteArrayOutputStream();
        for (byte[] slice : dexSlices) {
            if (withQuickeningPrefix) {
                writeLe32(dexSection, 0); // QuickeningTableOffsetType
            }
            dexSection.write(slice, 0, slice.length);
            pad4(dexSection);
        }
        byte[] payload = dexSection.toByteArray();
        ByteArrayOutputStream out = new ByteArrayOutputStream(64 + payload.length);
        writeAscii(out, "vdex");
        writeAscii(out, "021\0");
        writeAscii(out, "002\0");
        writeLe32(out, dexSlices.length);
        writeLe32(out, 0); // verifier_deps_size
        for (int i = 0; i < dexSlices.length; i++) {
            writeLe32(out, 0xABCD0000 + i);
        }
        // DexSectionHeader
        writeLe32(out, payload.length); // dex_size
        writeLe32(out, 0); // dex_shared_data_size
        writeLe32(out, 0); // quickening_info_size
        out.write(payload, 0, payload.length);
        return out.toByteArray();
    }

    static File writeApk(File apkFile, Map<String, byte[]> entries) throws IOException {
        File parent = apkFile.getParentFile();
        if (parent != null) parent.mkdirs();
        try (ZipOutputStream zip = new ZipOutputStream(new FileOutputStream(apkFile))) {
            for (Map.Entry<String, byte[]> entry : entries.entrySet()) {
                zip.putNextEntry(new ZipEntry(entry.getKey()));
                zip.write(entry.getValue());
                zip.closeEntry();
            }
        }
        return apkFile;
    }

    private byte[] buildSingleDex(int version, int headerOffsetInContainer, int containerSize) {
        int headerSize = version >= 41 ? 0x78 : 0x70;
        TreeSet<String> stringSet = new TreeSet<>();
        TreeSet<String> typeSet = new TreeSet<>();
        Set<ProtoKey> protoSet = new LinkedHashSet<>();
        Set<FieldKey> fieldSet = new LinkedHashSet<>();
        Set<MethodKey> methodSet = new LinkedHashSet<>();

        for (ClassSpec cls : classes) {
            typeSet.add(cls.descriptor);
            if (cls.superDescriptor != null) typeSet.add(cls.superDescriptor);
            for (FieldSpec field : cls.staticFields) {
                fieldSet.add(new FieldKey(cls.descriptor, field.typeDescriptor, field.name));
            }
            for (FieldSpec field : cls.instanceFields) {
                fieldSet.add(new FieldKey(cls.descriptor, field.typeDescriptor, field.name));
            }
            for (MethodSpec method : cls.allMethods()) {
                methodSet.add(new MethodKey(
                        cls.descriptor, method.name, method.returnDescriptor,
                        method.parameterDescriptors));
                for (InsnSpec insn : method.instructions) {
                    insn.collect(stringSet, fieldSet, methodSet);
                }
            }
        }

        for (FieldKey field : fieldSet) {
            typeSet.add(field.ownerDescriptor);
            typeSet.add(field.typeDescriptor);
            stringSet.add(field.name);
        }
        for (MethodKey method : methodSet) {
            typeSet.add(method.ownerDescriptor);
            typeSet.add(method.returnDescriptor);
            stringSet.add(method.name);
            Collections.addAll(typeSet, method.parameterDescriptors);
            protoSet.add(new ProtoKey(method.returnDescriptor, method.parameterDescriptors));
        }
        for (ProtoKey proto : protoSet) {
            stringSet.add(proto.shorty());
        }
        stringSet.addAll(typeSet);

        List<String> strings = new ArrayList<>(stringSet);
        Map<String, Integer> stringIndex = indexOf(strings);

        List<String> types = new ArrayList<>(typeSet);
        Map<String, Integer> typeIndex = indexOf(types);

        List<ProtoKey> protos = new ArrayList<>(protoSet);
        protos.sort(Comparator.comparingInt((ProtoKey p) -> typeIndex.get(p.returnDescriptor))
                .thenComparing(p -> Arrays.toString(p.parameterDescriptors)));
        Map<ProtoKey, Integer> protoIndex = indexOf(protos);

        List<FieldKey> fields = new ArrayList<>(fieldSet);
        fields.sort(Comparator
                .comparingInt((FieldKey f) -> typeIndex.get(f.ownerDescriptor))
                .thenComparingInt(f -> stringIndex.get(f.name))
                .thenComparingInt(f -> typeIndex.get(f.typeDescriptor)));
        Map<FieldKey, Integer> fieldIndex = indexOf(fields);

        List<MethodKey> methods = new ArrayList<>(methodSet);
        methods.sort(Comparator
                .comparingInt((MethodKey m) -> typeIndex.get(m.ownerDescriptor))
                .thenComparingInt(m -> stringIndex.get(m.name))
                .thenComparingInt(m -> protoIndex.get(
                        new ProtoKey(m.returnDescriptor, m.parameterDescriptors))));
        Map<MethodKey, Integer> methodIndex = indexOf(methods);

        int stringIdsOff = headerOffsetInContainer + headerSize;
        int typeIdsOff = stringIdsOff + strings.size() * 4;
        int protoIdsOff = typeIdsOff + types.size() * 4;
        int fieldIdsOff = protoIdsOff + protos.size() * 12;
        int methodIdsOff = fieldIdsOff + fields.size() * 8;
        int classDefsOff = methodIdsOff + methods.size() * 8;
        int dataStart = classDefsOff + classes.size() * 32;

        ByteArrayOutputStream dataSection = new ByteArrayOutputStream();
        int[] stringDataOffs = new int[strings.size()];
        for (int i = 0; i < strings.size(); i++) {
            stringDataOffs[i] = dataStart + dataSection.size();
            writeMutf8StringItem(dataSection, strings.get(i));
        }
        pad4(dataSection);

        int[] protoParamsOffs = new int[protos.size()];
        for (int i = 0; i < protos.size(); i++) {
            ProtoKey proto = protos.get(i);
            if (proto.parameterDescriptors.length == 0) {
                protoParamsOffs[i] = 0;
            } else {
                pad4(dataSection);
                protoParamsOffs[i] = dataStart + dataSection.size();
                writeLe32(dataSection, proto.parameterDescriptors.length);
                for (String param : proto.parameterDescriptors) {
                    writeLe16(dataSection, typeIndex.get(param));
                }
            }
        }
        pad4(dataSection);

        Map<MethodSpec, Integer> codeOffsets = new LinkedHashMap<>();
        for (ClassSpec cls : classes) {
            for (MethodSpec method : cls.allMethods()) {
                if (method.instructions.isEmpty() && !method.forceEmptyCodeItem) {
                    codeOffsets.put(method, 0);
                    continue;
                }
                pad4(dataSection);
                codeOffsets.put(method, dataStart + dataSection.size());
                ByteArrayOutputStream codeUnits = new ByteArrayOutputStream();
                for (InsnSpec insn : method.instructions) {
                    insn.emit(codeUnits, stringIndex, fieldIndex, methodIndex);
                }
                if (codeUnits.size() == 0) {
                    writeLe16(codeUnits, 0x000E); // return-void
                }
                int unitCount = codeUnits.size() / 2;
                writeLe16(dataSection, 4); // registers_size
                writeLe16(dataSection, 1); // ins_size
                writeLe16(dataSection, 4); // outs_size
                writeLe16(dataSection, 0); // tries_size
                writeLe32(dataSection, 0); // debug_info_off
                writeLe32(dataSection, unitCount);
                byte[] insnBytes = codeUnits.toByteArray();
                dataSection.write(insnBytes, 0, insnBytes.length);
            }
        }

        int[] classDataOffs = new int[classes.size()];
        for (int i = 0; i < classes.size(); i++) {
            ClassSpec cls = classes.get(i);
            if (cls.staticFields.isEmpty()
                    && cls.instanceFields.isEmpty()
                    && cls.directMethods.isEmpty()
                    && cls.virtualMethods.isEmpty()) {
                classDataOffs[i] = 0;
                continue;
            }
            classDataOffs[i] = dataStart + dataSection.size();
            writeUleb128(dataSection, cls.staticFields.size());
            writeUleb128(dataSection, cls.instanceFields.size());
            writeUleb128(dataSection, cls.directMethods.size());
            writeUleb128(dataSection, cls.virtualMethods.size());

            writeEncodedFields(dataSection, cls.descriptor, cls.staticFields, fieldIndex);
            writeEncodedFields(dataSection, cls.descriptor, cls.instanceFields, fieldIndex);
            writeEncodedMethods(
                    dataSection, cls.descriptor, cls.directMethods, methodIndex, codeOffsets);
            writeEncodedMethods(
                    dataSection, cls.descriptor, cls.virtualMethods, methodIndex, codeOffsets);
        }
        pad4(dataSection);

        byte[] dataBytes = dataSection.toByteArray();
        int fileSize = (dataStart - headerOffsetInContainer) + dataBytes.length;
        int effectiveContainerSize = containerSize > 0 ? containerSize : fileSize;

        ByteArrayOutputStream dex = new ByteArrayOutputStream(fileSize);
        // Header
        writeAscii(dex, String.format("dex\n%03d\0", version));
        writeLe32(dex, 0); // checksum
        for (int i = 0; i < 20; i++) dex.write(0); // signature
        writeLe32(dex, fileSize);
        writeLe32(dex, headerSize);
        writeLe32(dex, ENDIAN_CONSTANT);
        writeLe32(dex, 0); // link_size
        writeLe32(dex, 0); // link_off
        writeLe32(dex, 0); // map_off
        writeLe32(dex, strings.size());
        writeLe32(dex, strings.isEmpty() ? 0 : stringIdsOff);
        writeLe32(dex, types.size());
        writeLe32(dex, types.isEmpty() ? 0 : typeIdsOff);
        writeLe32(dex, protos.size());
        writeLe32(dex, protos.isEmpty() ? 0 : protoIdsOff);
        writeLe32(dex, fields.size());
        writeLe32(dex, fields.isEmpty() ? 0 : fieldIdsOff);
        writeLe32(dex, methods.size());
        writeLe32(dex, methods.isEmpty() ? 0 : methodIdsOff);
        writeLe32(dex, classes.size());
        writeLe32(dex, classes.isEmpty() ? 0 : classDefsOff);
        writeLe32(dex, dataBytes.length);
        writeLe32(dex, dataStart);
        if (version >= 41) {
            writeLe32(dex, effectiveContainerSize);
            writeLe32(dex, headerOffsetInContainer);
        }

        // Tables
        for (int off : stringDataOffs) writeLe32(dex, off);
        for (String type : types) writeLe32(dex, stringIndex.get(type));
        for (int i = 0; i < protos.size(); i++) {
            ProtoKey proto = protos.get(i);
            writeLe32(dex, stringIndex.get(proto.shorty()));
            writeLe32(dex, typeIndex.get(proto.returnDescriptor));
            writeLe32(dex, protoParamsOffs[i]);
        }
        for (FieldKey field : fields) {
            writeLe16(dex, typeIndex.get(field.ownerDescriptor));
            writeLe16(dex, typeIndex.get(field.typeDescriptor));
            writeLe32(dex, stringIndex.get(field.name));
        }
        for (MethodKey method : methods) {
            writeLe16(dex, typeIndex.get(method.ownerDescriptor));
            writeLe16(dex, protoIndex.get(
                    new ProtoKey(method.returnDescriptor, method.parameterDescriptors)));
            writeLe32(dex, stringIndex.get(method.name));
        }
        for (int i = 0; i < classes.size(); i++) {
            ClassSpec cls = classes.get(i);
            writeLe32(dex, typeIndex.get(cls.descriptor));
            writeLe32(dex, cls.accessFlags);
            writeLe32(dex, cls.superDescriptor == null
                    ? NO_INDEX : typeIndex.get(cls.superDescriptor));
            writeLe32(dex, 0); // interfaces_off
            writeLe32(dex, NO_INDEX); // source_file_idx
            writeLe32(dex, 0); // annotations_off
            writeLe32(dex, classDataOffs[i]);
            writeLe32(dex, 0); // static_values_off
        }
        dex.write(dataBytes, 0, dataBytes.length);
        return dex.toByteArray();
    }

    private static void writeEncodedFields(
            ByteArrayOutputStream out,
            String ownerDescriptor,
            List<FieldSpec> list,
            Map<FieldKey, Integer> fieldIndex) {
        List<FieldSpec> sorted = new ArrayList<>(list);
        sorted.sort(Comparator.comparingInt(
                f -> fieldIndex.get(new FieldKey(ownerDescriptor, f.typeDescriptor, f.name))));
        int prev = 0;
        for (FieldSpec field : sorted) {
            int idx = fieldIndex.get(new FieldKey(ownerDescriptor, field.typeDescriptor, field.name));
            writeUleb128(out, idx - prev);
            writeUleb128(out, field.accessFlags);
            prev = idx;
        }
    }

    private static void writeEncodedMethods(
            ByteArrayOutputStream out,
            String ownerDescriptor,
            List<MethodSpec> list,
            Map<MethodKey, Integer> methodIndex,
            Map<MethodSpec, Integer> codeOffsets) {
        List<MethodSpec> sorted = new ArrayList<>(list);
        sorted.sort(Comparator.comparingInt(m -> methodIndex.get(
                new MethodKey(ownerDescriptor, m.name, m.returnDescriptor,
                        m.parameterDescriptors))));
        int prev = 0;
        for (MethodSpec method : sorted) {
            int idx = methodIndex.get(new MethodKey(
                    ownerDescriptor, method.name, method.returnDescriptor,
                    method.parameterDescriptors));
            writeUleb128(out, idx - prev);
            writeUleb128(out, method.accessFlags);
            writeUleb128(out, codeOffsets.get(method));
            prev = idx;
        }
    }

    private static <T> Map<T, Integer> indexOf(List<T> items) {
        Map<T, Integer> map = new LinkedHashMap<>(items.size() * 2);
        for (int i = 0; i < items.size(); i++) map.put(items.get(i), i);
        return map;
    }

    private static void writeMutf8StringItem(ByteArrayOutputStream out, String value) {
        writeUleb128(out, value.length());
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (c != 0 && c <= 0x7F) {
                out.write(c);
            } else if (c <= 0x7FF) {
                out.write(0xC0 | ((c >> 6) & 0x1F));
                out.write(0x80 | (c & 0x3F));
            } else {
                out.write(0xE0 | ((c >> 12) & 0x0F));
                out.write(0x80 | ((c >> 6) & 0x3F));
                out.write(0x80 | (c & 0x3F));
            }
        }
        out.write(0);
    }

    private static void writeUleb128(ByteArrayOutputStream out, int value) {
        int remaining = value;
        do {
            int b = remaining & 0x7F;
            remaining >>>= 7;
            if (remaining != 0) b |= 0x80;
            out.write(b);
        } while (remaining != 0);
    }

    private static void writeAscii(ByteArrayOutputStream out, String s) {
        byte[] bytes = s.getBytes(StandardCharsets.ISO_8859_1);
        out.write(bytes, 0, bytes.length);
    }

    private static void writeLe16(ByteArrayOutputStream out, int value) {
        out.write(value & 0xFF);
        out.write((value >>> 8) & 0xFF);
    }

    private static void writeLe32(ByteArrayOutputStream out, int value) {
        out.write(value & 0xFF);
        out.write((value >>> 8) & 0xFF);
        out.write((value >>> 16) & 0xFF);
        out.write((value >>> 24) & 0xFF);
    }

    private static void pad4(ByteArrayOutputStream out) {
        while ((out.size() & 3) != 0) out.write(0);
    }

    static final class ClassBuilder {
        private final ClassSpec spec;

        ClassBuilder(ClassSpec spec) {
            this.spec = spec;
        }

        ClassBuilder instanceField(String name, String typeDescriptor, int accessFlags) {
            spec.instanceFields.add(new FieldSpec(name, typeDescriptor, accessFlags));
            return this;
        }

        ClassBuilder staticField(String name, String typeDescriptor, int accessFlags) {
            spec.staticFields.add(new FieldSpec(name, typeDescriptor, accessFlags));
            return this;
        }

        MethodBuilder method(
                String name,
                int accessFlags,
                String returnDescriptor,
                String... parameterDescriptors) {
            MethodSpec method = new MethodSpec(
                    name, accessFlags, returnDescriptor, parameterDescriptors);
            boolean direct = (accessFlags & (Modifier.STATIC | Modifier.PRIVATE)) != 0
                    || "<init>".equals(name)
                    || "<clinit>".equals(name);
            if (direct) {
                spec.directMethods.add(method);
            } else {
                spec.virtualMethods.add(method);
            }
            return new MethodBuilder(method);
        }
    }

    static final class MethodBuilder {
        private final MethodSpec spec;

        MethodBuilder(MethodSpec spec) {
            this.spec = spec;
        }

        MethodBuilder constString(String literal) {
            spec.instructions.add(InsnSpec.constString(literal));
            return this;
        }

        MethodBuilder constStringJumbo(String literal) {
            spec.instructions.add(InsnSpec.constStringJumbo(literal));
            return this;
        }

        MethodBuilder constInt(int value) {
            spec.instructions.add(InsnSpec.constInt(value));
            return this;
        }

        MethodBuilder iget(String ownerDescriptor, String typeDescriptor, String fieldName) {
            spec.instructions.add(InsnSpec.fieldOp(0x52, ownerDescriptor, typeDescriptor, fieldName));
            return this;
        }

        MethodBuilder iput(String ownerDescriptor, String typeDescriptor, String fieldName) {
            spec.instructions.add(InsnSpec.fieldOp(0x59, ownerDescriptor, typeDescriptor, fieldName));
            return this;
        }

        MethodBuilder sget(String ownerDescriptor, String typeDescriptor, String fieldName) {
            spec.instructions.add(InsnSpec.fieldOp(0x60, ownerDescriptor, typeDescriptor, fieldName));
            return this;
        }

        MethodBuilder ifLez() {
            spec.instructions.add(InsnSpec.rawUnits(0x003B, 0x0002));
            return this;
        }

        MethodBuilder invokeDirect(
                String ownerDescriptor,
                String methodName,
                String returnDescriptor,
                String... parameterDescriptors) {
            spec.instructions.add(InsnSpec.invoke(
                    0x70, ownerDescriptor, methodName, returnDescriptor, parameterDescriptors));
            return this;
        }

        MethodBuilder invokeVirtual(
                String ownerDescriptor,
                String methodName,
                String returnDescriptor,
                String... parameterDescriptors) {
            spec.instructions.add(InsnSpec.invoke(
                    0x6E, ownerDescriptor, methodName, returnDescriptor, parameterDescriptors));
            return this;
        }

        MethodBuilder invokeStaticRange(
                String ownerDescriptor,
                String methodName,
                String returnDescriptor,
                String... parameterDescriptors) {
            spec.instructions.add(InsnSpec.invoke(
                    0x77, ownerDescriptor, methodName, returnDescriptor, parameterDescriptors));
            return this;
        }

        MethodBuilder packedSwitchPayload(int caseCount) {
            int[] units = new int[caseCount * 2 + 4];
            units[0] = 0x0100;
            units[1] = caseCount;
            spec.instructions.add(InsnSpec.rawUnits(units));
            return this;
        }

        MethodBuilder sparseSwitchPayload(int caseCount) {
            int[] units = new int[caseCount * 4 + 2];
            units[0] = 0x0200;
            units[1] = caseCount;
            spec.instructions.add(InsnSpec.rawUnits(units));
            return this;
        }

        MethodBuilder fillArrayDataPayload(int elementWidth, int count) {
            int dataUnits = (count * elementWidth + 1) / 2;
            int[] units = new int[4 + dataUnits];
            units[0] = 0x0300;
            units[1] = elementWidth;
            units[2] = count & 0xFFFF;
            units[3] = (count >>> 16) & 0xFFFF;
            spec.instructions.add(InsnSpec.rawUnits(units));
            return this;
        }

        MethodBuilder returnVoid() {
            spec.instructions.add(InsnSpec.rawUnits(0x000E));
            return this;
        }
    }

    private static final class ClassSpec {
        final String descriptor;
        final String superDescriptor;
        final int accessFlags;
        final List<FieldSpec> staticFields = new ArrayList<>();
        final List<FieldSpec> instanceFields = new ArrayList<>();
        final List<MethodSpec> directMethods = new ArrayList<>();
        final List<MethodSpec> virtualMethods = new ArrayList<>();

        ClassSpec(String descriptor, String superDescriptor, int accessFlags) {
            this.descriptor = descriptor;
            this.superDescriptor = superDescriptor;
            this.accessFlags = accessFlags;
        }

        List<MethodSpec> allMethods() {
            List<MethodSpec> all = new ArrayList<>(directMethods.size() + virtualMethods.size());
            all.addAll(directMethods);
            all.addAll(virtualMethods);
            return all;
        }
    }

    private static final class FieldSpec {
        final String name;
        final String typeDescriptor;
        final int accessFlags;

        FieldSpec(String name, String typeDescriptor, int accessFlags) {
            this.name = name;
            this.typeDescriptor = typeDescriptor;
            this.accessFlags = accessFlags;
        }
    }

    private static final class MethodSpec {
        final String name;
        final int accessFlags;
        final String returnDescriptor;
        final String[] parameterDescriptors;
        final List<InsnSpec> instructions = new ArrayList<>();
        boolean forceEmptyCodeItem = true;

        MethodSpec(
                String name,
                int accessFlags,
                String returnDescriptor,
                String[] parameterDescriptors) {
            this.name = name;
            this.accessFlags = accessFlags;
            this.returnDescriptor = returnDescriptor;
            this.parameterDescriptors = parameterDescriptors.clone();
        }
    }

    private static final class ProtoKey {
        final String returnDescriptor;
        final String[] parameterDescriptors;

        ProtoKey(String returnDescriptor, String[] parameterDescriptors) {
            this.returnDescriptor = returnDescriptor;
            this.parameterDescriptors = parameterDescriptors.clone();
        }

        String shorty() {
            StringBuilder out = new StringBuilder(1 + parameterDescriptors.length);
            out.append(shortyChar(returnDescriptor));
            for (String p : parameterDescriptors) out.append(shortyChar(p));
            return out.toString();
        }

        private static char shortyChar(String descriptor) {
            char ch = descriptor.charAt(0);
            return (ch == '[' || ch == 'L') ? 'L' : ch;
        }

        @Override
        public boolean equals(Object other) {
            if (this == other) return true;
            if (!(other instanceof ProtoKey)) return false;
            ProtoKey that = (ProtoKey) other;
            return returnDescriptor.equals(that.returnDescriptor)
                    && Arrays.equals(parameterDescriptors, that.parameterDescriptors);
        }

        @Override
        public int hashCode() {
            return 31 * returnDescriptor.hashCode() + Arrays.hashCode(parameterDescriptors);
        }
    }

    private static final class FieldKey {
        final String ownerDescriptor;
        final String typeDescriptor;
        final String name;

        FieldKey(String ownerDescriptor, String typeDescriptor, String name) {
            this.ownerDescriptor = ownerDescriptor;
            this.typeDescriptor = typeDescriptor;
            this.name = name;
        }

        @Override
        public boolean equals(Object other) {
            if (this == other) return true;
            if (!(other instanceof FieldKey)) return false;
            FieldKey that = (FieldKey) other;
            return ownerDescriptor.equals(that.ownerDescriptor)
                    && typeDescriptor.equals(that.typeDescriptor)
                    && name.equals(that.name);
        }

        @Override
        public int hashCode() {
            return Objects.hash(ownerDescriptor, typeDescriptor, name);
        }
    }

    private static final class MethodKey {
        final String ownerDescriptor;
        final String name;
        final String returnDescriptor;
        final String[] parameterDescriptors;

        MethodKey(
                String ownerDescriptor,
                String name,
                String returnDescriptor,
                String[] parameterDescriptors) {
            this.ownerDescriptor = ownerDescriptor;
            this.name = name;
            this.returnDescriptor = returnDescriptor;
            this.parameterDescriptors = parameterDescriptors.clone();
        }

        @Override
        public boolean equals(Object other) {
            if (this == other) return true;
            if (!(other instanceof MethodKey)) return false;
            MethodKey that = (MethodKey) other;
            return ownerDescriptor.equals(that.ownerDescriptor)
                    && name.equals(that.name)
                    && returnDescriptor.equals(that.returnDescriptor)
                    && Arrays.equals(parameterDescriptors, that.parameterDescriptors);
        }

        @Override
        public int hashCode() {
            return 31 * Objects.hash(ownerDescriptor, name, returnDescriptor)
                    + Arrays.hashCode(parameterDescriptors);
        }
    }

    private interface InsnSpec {
        void collect(Set<String> strings, Set<FieldKey> fields, Set<MethodKey> methods);
        void emit(
                ByteArrayOutputStream out,
                Map<String, Integer> stringIndex,
                Map<FieldKey, Integer> fieldIndex,
                Map<MethodKey, Integer> methodIndex);

        static InsnSpec constString(String literal) {
            return new InsnSpec() {
                @Override
                public void collect(
                        Set<String> strings, Set<FieldKey> fields, Set<MethodKey> methods) {
                    strings.add(literal);
                }

                @Override
                public void emit(
                        ByteArrayOutputStream out,
                        Map<String, Integer> stringIndex,
                        Map<FieldKey, Integer> fieldIndex,
                        Map<MethodKey, Integer> methodIndex) {
                    writeLe16(out, 0x001A);
                    writeLe16(out, stringIndex.get(literal));
                }
            };
        }

        static InsnSpec constStringJumbo(String literal) {
            return new InsnSpec() {
                @Override
                public void collect(
                        Set<String> strings, Set<FieldKey> fields, Set<MethodKey> methods) {
                    strings.add(literal);
                }

                @Override
                public void emit(
                        ByteArrayOutputStream out,
                        Map<String, Integer> stringIndex,
                        Map<FieldKey, Integer> fieldIndex,
                        Map<MethodKey, Integer> methodIndex) {
                    writeLe16(out, 0x001B);
                    writeLe32(out, stringIndex.get(literal));
                }
            };
        }

        static InsnSpec constInt(int value) {
            return new InsnSpec() {
                @Override
                public void collect(
                        Set<String> strings, Set<FieldKey> fields, Set<MethodKey> methods) {}

                @Override
                public void emit(
                        ByteArrayOutputStream out,
                        Map<String, Integer> stringIndex,
                        Map<FieldKey, Integer> fieldIndex,
                        Map<MethodKey, Integer> methodIndex) {
                    if (value >= -8 && value <= 7) {
                        writeLe16(out, 0x12 | ((value & 0xF) << 12));
                    } else if (value >= Short.MIN_VALUE && value <= Short.MAX_VALUE) {
                        writeLe16(out, 0x0013);
                        writeLe16(out, value & 0xFFFF);
                    } else {
                        writeLe16(out, 0x0014);
                        writeLe32(out, value);
                    }
                }
            };
        }

        static InsnSpec fieldOp(
                int opcode, String ownerDescriptor, String typeDescriptor, String fieldName) {
            FieldKey key = new FieldKey(ownerDescriptor, typeDescriptor, fieldName);
            return new InsnSpec() {
                @Override
                public void collect(
                        Set<String> strings, Set<FieldKey> fields, Set<MethodKey> methods) {
                    fields.add(key);
                }

                @Override
                public void emit(
                        ByteArrayOutputStream out,
                        Map<String, Integer> stringIndex,
                        Map<FieldKey, Integer> fieldIndex,
                        Map<MethodKey, Integer> methodIndex) {
                    writeLe16(out, opcode);
                    writeLe16(out, fieldIndex.get(key));
                }
            };
        }

        static InsnSpec invoke(
                int opcode,
                String ownerDescriptor,
                String methodName,
                String returnDescriptor,
                String... parameterDescriptors) {
            MethodKey key = new MethodKey(
                    ownerDescriptor, methodName, returnDescriptor, parameterDescriptors);
            return new InsnSpec() {
                @Override
                public void collect(
                        Set<String> strings, Set<FieldKey> fields, Set<MethodKey> methods) {
                    methods.add(key);
                }

                @Override
                public void emit(
                        ByteArrayOutputStream out,
                        Map<String, Integer> stringIndex,
                        Map<FieldKey, Integer> fieldIndex,
                        Map<MethodKey, Integer> methodIndex) {
                    writeLe16(out, opcode);
                    writeLe16(out, methodIndex.get(key));
                    writeLe16(out, 0);
                }
            };
        }

        static InsnSpec rawUnits(int... units) {
            int[] copy = units.clone();
            return new InsnSpec() {
                @Override
                public void collect(
                        Set<String> strings, Set<FieldKey> fields, Set<MethodKey> methods) {}

                @Override
                public void emit(
                        ByteArrayOutputStream out,
                        Map<String, Integer> stringIndex,
                        Map<FieldKey, Integer> fieldIndex,
                        Map<MethodKey, Integer> methodIndex) {
                    for (int unit : copy) writeLe16(out, unit);
                }
            };
        }
    }
}
