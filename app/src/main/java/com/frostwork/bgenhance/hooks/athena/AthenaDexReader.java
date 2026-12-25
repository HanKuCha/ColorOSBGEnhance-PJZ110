package com.frostwork.bgenhance.hooks.athena;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * Pure-Java, bounds-checked read-only DEX (v035–v041, including v041 multi-DEX containers)
 * parser and Dalvik bytecode scanner used for dynamic Athena ABI discovery.
 */
final class AthenaDexReader {
    private static final int DEX_HEADER_MIN_SIZE = 0x70;
    private static final int DEX_V41_HEADER_MIN_SIZE = 0x78;
    private static final int ENDIAN_CONSTANT = 0x12345678;
    private static final int NO_INDEX = -1;
    private static final int MIN_DEX_VERSION = 35;
    private static final int MAX_DEX_VERSION = 45;
    private static final int MAX_CONTAINERS_PER_BLOB = 64;

    private static final int[] OPCODE_LENGTHS = buildOpcodeLengths();

    private AthenaDexReader() {}

    static List<DexImage> parse(byte[] data) throws DexFormatException {
        Objects.requireNonNull(data, "data");
        return parse(data, 0, data.length);
    }

    static List<DexImage> parse(byte[] data, int offset, int length) throws DexFormatException {
        Objects.requireNonNull(data, "data");
        if (offset < 0 || length < 0 || offset > data.length - length) {
            throw new DexFormatException(Reason.MALFORMED_HEADER, "slice out of bounds");
        }
        int end = offset + length;
        if (length < DEX_HEADER_MIN_SIZE) {
            throw new DexFormatException(Reason.MALFORMED_HEADER, "truncated DEX header");
        }
        if (isCompactDex(data, offset, end)) {
            throw new DexFormatException(Reason.UNSUPPORTED_CDEX, "CompactDex is unsupported");
        }

        int firstVersion = parseDexVersion(data, offset, end);
        int firstFileSize = readU32Checked(data, offset + 32, "file_size");
        int firstHeaderSize = readU32Checked(data, offset + 36, "header_size");
        int firstEndian = readI32(data, offset + 40);
        if (firstEndian != ENDIAN_CONSTANT) {
            throw new DexFormatException(Reason.MALFORMED_HEADER, "unexpected endian tag");
        }
        if (firstHeaderSize < DEX_HEADER_MIN_SIZE
                || (firstVersion >= 41 && firstHeaderSize < DEX_V41_HEADER_MIN_SIZE)) {
            throw new DexFormatException(Reason.MALFORMED_HEADER, "invalid header_size");
        }

        int containerSize;
        if (firstVersion >= 41) {
            if (length < DEX_V41_HEADER_MIN_SIZE) {
                throw new DexFormatException(
                        Reason.MALFORMED_HEADER, "truncated v041 DEX header");
            }
            containerSize = readU32Checked(data, offset + 0x70, "container_size");
            int headerOffset = readU32Checked(data, offset + 0x74, "header_offset");
            if (headerOffset != 0) {
                throw new DexFormatException(
                        Reason.MALFORMED_HEADER, "non-zero initial v041 header_offset");
            }
            if (containerSize < firstFileSize || containerSize > length) {
                throw new DexFormatException(
                        Reason.MALFORMED_HEADER, "invalid v041 container_size");
            }
        } else {
            if (firstFileSize < firstHeaderSize || firstFileSize > length) {
                throw new DexFormatException(Reason.MALFORMED_HEADER, "invalid file_size");
            }
            containerSize = firstFileSize;
        }

        int containerEnd = offset + containerSize;
        List<DexImage> images = new ArrayList<>();
        int headerPos = offset;
        while (headerPos < containerEnd) {
            if (images.size() >= MAX_CONTAINERS_PER_BLOB) {
                throw new DexFormatException(
                        Reason.MALFORMED_HEADER, "too many logical DEX headers in container");
            }
            if ((long) headerPos + DEX_HEADER_MIN_SIZE > containerEnd) {
                throw new DexFormatException(
                        Reason.MALFORMED_HEADER, "truncated logical DEX header");
            }
            int version = parseDexVersion(data, headerPos, containerEnd);
            int fileSize = readU32Checked(data, headerPos + 32, "file_size");
            int headerSize = readU32Checked(data, headerPos + 36, "header_size");
            int endian = readI32(data, headerPos + 40);
            if (endian != ENDIAN_CONSTANT
                    || headerSize < DEX_HEADER_MIN_SIZE
                    || fileSize < headerSize
                    || (long) headerPos + fileSize > containerEnd) {
                throw new DexFormatException(
                        Reason.MALFORMED_HEADER, "invalid logical DEX header bounds");
            }
            if (version >= 41) {
                if (headerSize < DEX_V41_HEADER_MIN_SIZE
                        || (long) headerPos + DEX_V41_HEADER_MIN_SIZE > containerEnd) {
                    throw new DexFormatException(
                            Reason.MALFORMED_HEADER, "invalid v041 header_size");
                }
                int declaredContainer = readU32Checked(data, headerPos + 0x70, "container_size");
                int declaredHeaderOff = readU32Checked(data, headerPos + 0x74, "header_offset");
                if (declaredContainer != containerSize
                        || declaredHeaderOff != (headerPos - offset)) {
                    throw new DexFormatException(
                            Reason.MALFORMED_HEADER, "inconsistent v041 container header");
                }
            }
            images.add(new DexImage(data, offset, containerEnd, headerPos, version));
            if (version < 41) break;
            headerPos += fileSize;
        }
        return Collections.unmodifiableList(images);
    }

    static boolean isCompactDex(byte[] data, int offset, int end) {
        return offset + 4 <= end
                && data[offset] == 'c'
                && data[offset + 1] == 'd'
                && data[offset + 2] == 'e'
                && data[offset + 3] == 'x';
    }

    static boolean hasDexMagic(byte[] data, int offset, int end) {
        return offset + 8 <= end
                && data[offset] == 'd'
                && data[offset + 1] == 'e'
                && data[offset + 2] == 'x'
                && data[offset + 3] == '\n'
                && data[offset + 7] == 0;
    }

    static int parseDexVersion(byte[] data, int offset, int end) throws DexFormatException {
        if (!hasDexMagic(data, offset, end)) {
            throw new DexFormatException(Reason.MALFORMED_HEADER, "invalid DEX magic");
        }
        int d0 = data[offset + 4] - '0';
        int d1 = data[offset + 5] - '0';
        int d2 = data[offset + 6] - '0';
        if (d0 < 0 || d0 > 9 || d1 < 0 || d1 > 9 || d2 < 0 || d2 > 9) {
            throw new DexFormatException(Reason.MALFORMED_HEADER, "non-numeric DEX version");
        }
        int version = d0 * 100 + d1 * 10 + d2;
        if (version < MIN_DEX_VERSION || version > MAX_DEX_VERSION) {
            throw new DexFormatException(
                    Reason.UNSUPPORTED_DEX_VERSION, "unsupported DEX version " + version);
        }
        return version;
    }

    static String descriptorToJavaName(String descriptor) {
        if (descriptor == null || descriptor.isEmpty()) return "";
        char first = descriptor.charAt(0);
        switch (first) {
            case 'V': return "void";
            case 'Z': return "boolean";
            case 'B': return "byte";
            case 'S': return "short";
            case 'C': return "char";
            case 'I': return "int";
            case 'J': return "long";
            case 'F': return "float";
            case 'D': return "double";
            case 'L':
                if (descriptor.endsWith(";") && descriptor.length() > 2) {
                    return descriptor.substring(1, descriptor.length() - 1).replace('/', '.');
                }
                return descriptor;
            case '[':
                return descriptor.replace('/', '.');
            default:
                return descriptor;
        }
    }

    static String javaNameToDescriptor(String javaName) {
        if (javaName == null || javaName.isEmpty()) return "";
        switch (javaName) {
            case "void": return "V";
            case "boolean": return "Z";
            case "byte": return "B";
            case "short": return "S";
            case "char": return "C";
            case "int": return "I";
            case "long": return "J";
            case "float": return "F";
            case "double": return "D";
            default:
                if (javaName.startsWith("[")) {
                    return javaName.replace('.', '/');
                }
                return "L" + javaName.replace('.', '/') + ";";
        }
    }

    enum Reason {
        MALFORMED_HEADER,
        UNSUPPORTED_DEX_VERSION,
        UNSUPPORTED_CDEX,
        MALFORMED_SECTION,
        MALFORMED_BYTECODE
    }

    static final class DexFormatException extends Exception {
        private final Reason reason;

        DexFormatException(Reason reason, String message) {
            super(message);
            this.reason = Objects.requireNonNull(reason, "reason");
        }

        Reason reason() { return reason; }
    }

    static final class DexImage {
        private final byte[] data;
        private final int baseOffset;
        private final int endOffset;
        private final int version;

        private final int stringIdsSize;
        private final int stringIdsOff;
        private final int typeIdsSize;
        private final int typeIdsOff;
        private final int protoIdsSize;
        private final int protoIdsOff;
        private final int fieldIdsSize;
        private final int fieldIdsOff;
        private final int methodIdsSize;
        private final int methodIdsOff;
        private final int classDefsSize;
        private final int classDefsOff;

        private final String[] stringCache;
        private final String[] typeCache;
        private final ProtoInfo[] protoCache;
        private final FieldRef[] fieldCache;
        private final MethodRef[] methodCache;
        private final List<DexClass> classes;
        private final Map<String, DexClass> classesByDescriptor;

        DexImage(byte[] data, int baseOffset, int endOffset, int headerPos, int version)
                throws DexFormatException {
            this.data = data;
            this.baseOffset = baseOffset;
            this.endOffset = endOffset;
            this.version = version;

            this.stringIdsSize = readU32Checked(data, headerPos + 56, "string_ids_size");
            this.stringIdsOff = readU32Checked(data, headerPos + 60, "string_ids_off");
            this.typeIdsSize = readU32Checked(data, headerPos + 64, "type_ids_size");
            this.typeIdsOff = readU32Checked(data, headerPos + 68, "type_ids_off");
            this.protoIdsSize = readU32Checked(data, headerPos + 72, "proto_ids_size");
            this.protoIdsOff = readU32Checked(data, headerPos + 76, "proto_ids_off");
            this.fieldIdsSize = readU32Checked(data, headerPos + 80, "field_ids_size");
            this.fieldIdsOff = readU32Checked(data, headerPos + 84, "field_ids_off");
            this.methodIdsSize = readU32Checked(data, headerPos + 88, "method_ids_size");
            this.methodIdsOff = readU32Checked(data, headerPos + 92, "method_ids_off");
            this.classDefsSize = readU32Checked(data, headerPos + 96, "class_defs_size");
            this.classDefsOff = readU32Checked(data, headerPos + 100, "class_defs_off");

            validateTable(stringIdsOff, stringIdsSize, 4, "string_ids");
            validateTable(typeIdsOff, typeIdsSize, 4, "type_ids");
            validateTable(protoIdsOff, protoIdsSize, 12, "proto_ids");
            validateTable(fieldIdsOff, fieldIdsSize, 8, "field_ids");
            validateTable(methodIdsOff, methodIdsSize, 8, "method_ids");
            validateTable(classDefsOff, classDefsSize, 32, "class_defs");

            this.stringCache = new String[stringIdsSize];
            this.typeCache = new String[typeIdsSize];
            this.protoCache = new ProtoInfo[protoIdsSize];
            this.fieldCache = new FieldRef[fieldIdsSize];
            this.methodCache = new MethodRef[methodIdsSize];

            List<DexClass> parsedClasses = new ArrayList<>(classDefsSize);
            Map<String, DexClass> byDesc = new HashMap<>(Math.max(16, classDefsSize * 2));
            for (int index = 0; index < classDefsSize; index++) {
                DexClass dexClass = parseClassDef(index);
                parsedClasses.add(dexClass);
                byDesc.putIfAbsent(dexClass.descriptor(), dexClass);
            }
            this.classes = Collections.unmodifiableList(parsedClasses);
            this.classesByDescriptor = Collections.unmodifiableMap(byDesc);
        }

        int version() { return version; }
        int stringCount() { return stringIdsSize; }
        int methodCount() { return methodIdsSize; }
        List<DexClass> classes() { return classes; }

        DexClass findClass(String descriptor) {
            return classesByDescriptor.get(descriptor);
        }

        String stringAt(int index) throws DexFormatException {
            if (index < 0 || index >= stringIdsSize) {
                throw new DexFormatException(Reason.MALFORMED_SECTION, "string index out of bounds");
            }
            String cached = stringCache[index];
            if (cached != null) return cached;
            int dataOff = readU32Checked(
                    data, baseOffset + stringIdsOff + index * 4, "string_data_off");
            int absPos = checkedOffset(dataOff);
            UlebResult utf16Len = readUleb128(data, absPos, endOffset);
            String decoded = decodeMutf8(data, utf16Len.nextPos, endOffset, utf16Len.value);
            stringCache[index] = decoded;
            return decoded;
        }

        String typeDescriptor(int typeIdx) throws DexFormatException {
            if (typeIdx < 0 || typeIdx >= typeIdsSize) {
                throw new DexFormatException(Reason.MALFORMED_SECTION, "type index out of bounds");
            }
            String cached = typeCache[typeIdx];
            if (cached != null) return cached;
            int strIdx = readU32Checked(
                    data, baseOffset + typeIdsOff + typeIdx * 4, "type_descriptor_idx");
            String desc = stringAt(strIdx);
            typeCache[typeIdx] = desc;
            return desc;
        }

        ProtoInfo protoAt(int protoIdx) throws DexFormatException {
            if (protoIdx < 0 || protoIdx >= protoIdsSize) {
                throw new DexFormatException(Reason.MALFORMED_SECTION, "proto index out of bounds");
            }
            ProtoInfo cached = protoCache[protoIdx];
            if (cached != null) return cached;
            int entryPos = baseOffset + protoIdsOff + protoIdx * 12;
            int returnTypeIdx = readU32Checked(data, entryPos + 4, "return_type_idx");
            int paramsOff = readU32Checked(data, entryPos + 8, "parameters_off");
            String returnDesc = typeDescriptor(returnTypeIdx);
            String[] paramDescs;
            if (paramsOff == 0) {
                paramDescs = ProtoInfo.EMPTY_PARAMS;
            } else {
                int absParams = checkedOffset(paramsOff);
                if (absParams + 4 > endOffset) {
                    throw new DexFormatException(
                            Reason.MALFORMED_SECTION, "truncated type_list header");
                }
                int count = readU32Checked(data, absParams, "type_list_size");
                if (count > 256 || absParams + 4L + count * 2L > endOffset) {
                    throw new DexFormatException(
                            Reason.MALFORMED_SECTION, "invalid type_list bounds");
                }
                paramDescs = new String[count];
                for (int i = 0; i < count; i++) {
                    int paramTypeIdx = readU16(data, absParams + 4 + i * 2);
                    paramDescs[i] = typeDescriptor(paramTypeIdx);
                }
            }
            ProtoInfo info = new ProtoInfo(returnDesc, paramDescs);
            protoCache[protoIdx] = info;
            return info;
        }

        FieldRef fieldAt(int fieldIdx) throws DexFormatException {
            if (fieldIdx < 0 || fieldIdx >= fieldIdsSize) {
                throw new DexFormatException(Reason.MALFORMED_SECTION, "field index out of bounds");
            }
            FieldRef cached = fieldCache[fieldIdx];
            if (cached != null) return cached;
            int entryPos = baseOffset + fieldIdsOff + fieldIdx * 8;
            int classIdx = readU16(data, entryPos);
            int typeIdx = readU16(data, entryPos + 2);
            int nameIdx = readU32Checked(data, entryPos + 4, "field_name_idx");
            FieldRef ref = new FieldRef(
                    typeDescriptor(classIdx),
                    typeDescriptor(typeIdx),
                    stringAt(nameIdx));
            fieldCache[fieldIdx] = ref;
            return ref;
        }

        MethodRef methodAt(int methodIdx) throws DexFormatException {
            if (methodIdx < 0 || methodIdx >= methodIdsSize) {
                throw new DexFormatException(Reason.MALFORMED_SECTION, "method index out of bounds");
            }
            MethodRef cached = methodCache[methodIdx];
            if (cached != null) return cached;
            int entryPos = baseOffset + methodIdsOff + methodIdx * 8;
            int classIdx = readU16(data, entryPos);
            int protoIdx = readU16(data, entryPos + 2);
            int nameIdx = readU32Checked(data, entryPos + 4, "method_name_idx");
            ProtoInfo proto = protoAt(protoIdx);
            MethodRef ref = new MethodRef(
                    typeDescriptor(classIdx),
                    stringAt(nameIdx),
                    proto.returnDescriptor,
                    proto.parameterDescriptors);
            methodCache[methodIdx] = ref;
            return ref;
        }

        CodeSummary scanCode(DexMethod method) throws DexFormatException {
            Objects.requireNonNull(method, "method");
            int codeOff = method.codeOff();
            if (codeOff == 0) return CodeSummary.EMPTY;
            int absCode = checkedOffset(codeOff);
            if (absCode + 16 > endOffset) {
                throw new DexFormatException(Reason.MALFORMED_BYTECODE, "truncated code_item");
            }
            int insnsSize = readU32Checked(data, absCode + 12, "insns_size");
            int insnsBase = absCode + 16;
            if (insnsBase + insnsSize * 2L > endOffset) {
                throw new DexFormatException(
                        Reason.MALFORMED_BYTECODE, "insns array exceeds DEX bounds");
            }

            Set<String> strings = new LinkedHashSet<>();
            List<Integer> intConstants = new ArrayList<>();
            List<FieldRef> instanceReads = new ArrayList<>();
            List<FieldRef> instanceWrites = new ArrayList<>();
            List<FieldRef> staticReads = new ArrayList<>();
            List<FieldRef> staticWrites = new ArrayList<>();
            List<MethodRef> invokes = new ArrayList<>();
            boolean hasConditionalBranch = false;

            int pc = 0;
            while (pc < insnsSize) {
                int unit = readU16(data, insnsBase + pc * 2);
                int op = unit & 0xFF;
                if (op == 0x00 && unit != 0x0000) {
                    int payloadLen = pseudoPayloadLength(insnsBase, pc, insnsSize, unit);
                    if (payloadLen <= 0 || pc + payloadLen > insnsSize) {
                        throw new DexFormatException(
                                Reason.MALFORMED_BYTECODE, "invalid pseudo-instruction payload");
                    }
                    pc += payloadLen;
                    continue;
                }
                int len = OPCODE_LENGTHS[op];
                if (len <= 0 || pc + len > insnsSize) {
                    throw new DexFormatException(
                            Reason.MALFORMED_BYTECODE, "invalid opcode 0x"
                                    + Integer.toHexString(op));
                }
                if (op == 0x12) {
                    int nibble = (unit >>> 12) & 0xF;
                    int value = nibble >= 8 ? nibble - 16 : nibble;
                    intConstants.add(value);
                } else if (op == 0x13) {
                    intConstants.add((int) (short) readU16(data, insnsBase + (pc + 1) * 2));
                } else if (op == 0x14) {
                    intConstants.add(readI32(data, insnsBase + (pc + 1) * 2));
                } else if (op == 0x15) {
                    intConstants.add(readU16(data, insnsBase + (pc + 1) * 2) << 16);
                } else if (op == 0x1A) {
                    strings.add(stringAt(readU16(data, insnsBase + (pc + 1) * 2)));
                } else if (op == 0x1B) {
                    strings.add(stringAt(readU32Checked(
                            data, insnsBase + (pc + 1) * 2, "const_string_jumbo")));
                } else if (op >= 0x32 && op <= 0x3D) {
                    hasConditionalBranch = true;
                } else if (op >= 0x52 && op <= 0x58) {
                    instanceReads.add(fieldAt(readU16(data, insnsBase + (pc + 1) * 2)));
                } else if (op >= 0x59 && op <= 0x5F) {
                    instanceWrites.add(fieldAt(readU16(data, insnsBase + (pc + 1) * 2)));
                } else if (op >= 0x60 && op <= 0x66) {
                    staticReads.add(fieldAt(readU16(data, insnsBase + (pc + 1) * 2)));
                } else if (op >= 0x67 && op <= 0x6D) {
                    staticWrites.add(fieldAt(readU16(data, insnsBase + (pc + 1) * 2)));
                } else if (isInvokeOpcode(op)) {
                    invokes.add(methodAt(readU16(data, insnsBase + (pc + 1) * 2)));
                }
                pc += len;
            }
            return new CodeSummary(
                    insnsSize,
                    strings,
                    intConstants,
                    instanceReads,
                    instanceWrites,
                    staticReads,
                    staticWrites,
                    invokes,
                    hasConditionalBranch);
        }

        /**
         * Scans all methods in this DEX image and returns a map from each requested target method
         * reference to every defined method whose bytecode invokes it.
         */
        Map<MethodRef, List<DexMethod>> findDirectCallers(Set<MethodRef> targets)
                throws DexFormatException {
            Objects.requireNonNull(targets, "targets");
            Map<MethodRef, List<DexMethod>> result = new LinkedHashMap<>();
            for (MethodRef target : targets) {
                result.put(target, new ArrayList<>());
            }
            if (targets.isEmpty() || methodIdsSize == 0) return result;

            Set<String> targetOwners = new LinkedHashSet<>();
            Set<String> targetNames = new LinkedHashSet<>();
            for (MethodRef target : targets) {
                targetOwners.add(target.ownerDescriptor());
                targetNames.add(target.name());
            }

            MethodRef[] targetByMethodIdx = new MethodRef[methodIdsSize];
            int matchedCount = 0;
            for (int mid = 0; mid < methodIdsSize; mid++) {
                int entryPos = baseOffset + methodIdsOff + mid * 8;
                int nameIdx = readU32Checked(data, entryPos + 4, "method_name_idx");
                if (!targetNames.contains(stringAt(nameIdx))) continue;
                int classIdx = readU16(data, entryPos);
                if (!targetOwners.contains(typeDescriptor(classIdx))) continue;
                MethodRef candidate = methodAt(mid);
                if (targets.contains(candidate)) {
                    targetByMethodIdx[mid] = candidate;
                    matchedCount++;
                }
            }
            if (matchedCount == 0) return result;

            for (DexClass dexClass : classes) {
                for (DexMethod method : dexClass.allMethods()) {
                    int codeOff = method.codeOff();
                    if (codeOff == 0) continue;
                    scanInvokesInto(method, codeOff, targetByMethodIdx, result);
                }
            }
            return result;
        }

        private void scanInvokesInto(
                DexMethod caller,
                int codeOff,
                MethodRef[] targetByMethodIdx,
                Map<MethodRef, List<DexMethod>> result) throws DexFormatException {
            int absCode = checkedOffset(codeOff);
            if (absCode + 16 > endOffset) {
                throw new DexFormatException(Reason.MALFORMED_BYTECODE, "truncated code_item");
            }
            int insnsSize = readU32Checked(data, absCode + 12, "insns_size");
            int insnsBase = absCode + 16;
            if (insnsBase + insnsSize * 2L > endOffset) {
                throw new DexFormatException(
                        Reason.MALFORMED_BYTECODE, "insns array exceeds DEX bounds");
            }
            Set<MethodRef> seenForCaller = null;
            int pc = 0;
            while (pc < insnsSize) {
                int unit = readU16(data, insnsBase + pc * 2);
                int op = unit & 0xFF;
                if (op == 0x00 && unit != 0x0000) {
                    int payloadLen = pseudoPayloadLength(insnsBase, pc, insnsSize, unit);
                    if (payloadLen <= 0 || pc + payloadLen > insnsSize) {
                        throw new DexFormatException(
                                Reason.MALFORMED_BYTECODE, "invalid pseudo-instruction payload");
                    }
                    pc += payloadLen;
                    continue;
                }
                int len = OPCODE_LENGTHS[op];
                if (len <= 0 || pc + len > insnsSize) {
                    throw new DexFormatException(
                            Reason.MALFORMED_BYTECODE, "invalid opcode 0x"
                                    + Integer.toHexString(op));
                }
                if (isInvokeOpcode(op)) {
                    int mid = readU16(data, insnsBase + (pc + 1) * 2);
                    if (mid < targetByMethodIdx.length) {
                        MethodRef hit = targetByMethodIdx[mid];
                        if (hit != null) {
                            if (seenForCaller == null) seenForCaller = new LinkedHashSet<>();
                            if (seenForCaller.add(hit)) {
                                result.get(hit).add(caller);
                            }
                        }
                    }
                }
                pc += len;
            }
        }

        private int pseudoPayloadLength(int insnsBase, int pc, int insnsSize, int unit) {
            if (unit == 0x0100) {
                if (pc + 2 > insnsSize) return -1;
                int size = readU16(data, insnsBase + (pc + 1) * 2);
                return size * 2 + 4;
            }
            if (unit == 0x0200) {
                if (pc + 2 > insnsSize) return -1;
                int size = readU16(data, insnsBase + (pc + 1) * 2);
                return size * 4 + 2;
            }
            if (unit == 0x0300) {
                if (pc + 4 > insnsSize) return -1;
                int elementWidth = readU16(data, insnsBase + (pc + 1) * 2);
                long size = readI32(data, insnsBase + (pc + 2) * 2) & 0xFFFFFFFFL;
                long codeUnits = (size * elementWidth + 1L) / 2L + 4L;
                if (codeUnits > insnsSize - pc) return -1;
                return (int) codeUnits;
            }
            return -1;
        }

        private DexClass parseClassDef(int index) throws DexFormatException {
            int pos = baseOffset + classDefsOff + index * 32;
            int classIdx = readU32Checked(data, pos, "class_idx");
            int accessFlags = readI32(data, pos + 4);
            int superIdx = readI32(data, pos + 8);
            int classDataOff = readU32Checked(data, pos + 24, "class_data_off");

            String classDesc = typeDescriptor(classIdx);
            String superDesc = superIdx == NO_INDEX ? null : typeDescriptor(superIdx);

            List<DexField> staticFields = Collections.emptyList();
            List<DexField> instanceFields = Collections.emptyList();
            List<DexMethod> directMethods = Collections.emptyList();
            List<DexMethod> virtualMethods = Collections.emptyList();

            if (classDataOff != 0) {
                int cursor = checkedOffset(classDataOff);
                UlebResult sfRes = readUleb128(data, cursor, endOffset);
                UlebResult ifRes = readUleb128(data, sfRes.nextPos, endOffset);
                UlebResult dmRes = readUleb128(data, ifRes.nextPos, endOffset);
                UlebResult vmRes = readUleb128(data, dmRes.nextPos, endOffset);
                cursor = vmRes.nextPos;

                long remaining = endOffset - cursor;
                long totalFields = (long) sfRes.value + ifRes.value;
                long totalMethods = (long) dmRes.value + vmRes.value;
                if (sfRes.value > fieldIdsSize
                        || ifRes.value > fieldIdsSize
                        || totalFields > fieldIdsSize
                        || dmRes.value > methodIdsSize
                        || vmRes.value > methodIdsSize
                        || totalMethods > methodIdsSize
                        || totalFields * 2L + totalMethods * 3L > remaining) {
                    throw new DexFormatException(
                            Reason.MALFORMED_SECTION, "class_data item count exceeds bounds");
                }

                if (sfRes.value > 0) {
                    List<DexField> list = new ArrayList<>(sfRes.value);
                    int fieldIdx = 0;
                    for (int i = 0; i < sfRes.value; i++) {
                        UlebResult diff = readUleb128(data, cursor, endOffset);
                        UlebResult flags = readUleb128(data, diff.nextPos, endOffset);
                        cursor = flags.nextPos;
                        long nextIdx = (long) fieldIdx + diff.value;
                        if (nextIdx >= fieldIdsSize) {
                            throw new DexFormatException(
                                    Reason.MALFORMED_SECTION, "static field index out of bounds");
                        }
                        fieldIdx = (int) nextIdx;
                        list.add(new DexField(fieldAt(fieldIdx), flags.value));
                    }
                    staticFields = Collections.unmodifiableList(list);
                }

                if (ifRes.value > 0) {
                    List<DexField> list = new ArrayList<>(ifRes.value);
                    int fieldIdx = 0;
                    for (int i = 0; i < ifRes.value; i++) {
                        UlebResult diff = readUleb128(data, cursor, endOffset);
                        UlebResult flags = readUleb128(data, diff.nextPos, endOffset);
                        cursor = flags.nextPos;
                        long nextIdx = (long) fieldIdx + diff.value;
                        if (nextIdx >= fieldIdsSize) {
                            throw new DexFormatException(
                                    Reason.MALFORMED_SECTION, "instance field index out of bounds");
                        }
                        fieldIdx = (int) nextIdx;
                        list.add(new DexField(fieldAt(fieldIdx), flags.value));
                    }
                    instanceFields = Collections.unmodifiableList(list);
                }

                if (dmRes.value > 0) {
                    List<DexMethod> list = new ArrayList<>(dmRes.value);
                    int methodIdx = 0;
                    for (int i = 0; i < dmRes.value; i++) {
                        UlebResult diff = readUleb128(data, cursor, endOffset);
                        UlebResult flags = readUleb128(data, diff.nextPos, endOffset);
                        UlebResult codeOff = readUleb128(data, flags.nextPos, endOffset);
                        cursor = codeOff.nextPos;
                        long nextIdx = (long) methodIdx + diff.value;
                        if (nextIdx >= methodIdsSize) {
                            throw new DexFormatException(
                                    Reason.MALFORMED_SECTION, "direct method index out of bounds");
                        }
                        methodIdx = (int) nextIdx;
                        list.add(new DexMethod(this, methodAt(methodIdx), flags.value, codeOff.value));
                    }
                    directMethods = Collections.unmodifiableList(list);
                }

                if (vmRes.value > 0) {
                    List<DexMethod> list = new ArrayList<>(vmRes.value);
                    int methodIdx = 0;
                    for (int i = 0; i < vmRes.value; i++) {
                        UlebResult diff = readUleb128(data, cursor, endOffset);
                        UlebResult flags = readUleb128(data, diff.nextPos, endOffset);
                        UlebResult codeOff = readUleb128(data, flags.nextPos, endOffset);
                        cursor = codeOff.nextPos;
                        long nextIdx = (long) methodIdx + diff.value;
                        if (nextIdx >= methodIdsSize) {
                            throw new DexFormatException(
                                    Reason.MALFORMED_SECTION, "virtual method index out of bounds");
                        }
                        methodIdx = (int) nextIdx;
                        list.add(new DexMethod(this, methodAt(methodIdx), flags.value, codeOff.value));
                    }
                    virtualMethods = Collections.unmodifiableList(list);
                }
            }

            return new DexClass(
                    this,
                    classDesc,
                    superDesc,
                    accessFlags,
                    staticFields,
                    instanceFields,
                    directMethods,
                    virtualMethods);
        }

        private void validateTable(int relOffset, int count, int entrySize, String name)
                throws DexFormatException {
            if (count == 0) return;
            if (relOffset <= 0) {
                throw new DexFormatException(Reason.MALFORMED_SECTION, name + " offset missing");
            }
            long start = (long) baseOffset + relOffset;
            long bytes = (long) count * entrySize;
            if (start < baseOffset || start + bytes > endOffset) {
                throw new DexFormatException(Reason.MALFORMED_SECTION, name + " out of bounds");
            }
        }

        private int checkedOffset(int relOffset) throws DexFormatException {
            long abs = (long) baseOffset + relOffset;
            if (relOffset < 0 || abs < baseOffset || abs >= endOffset) {
                throw new DexFormatException(Reason.MALFORMED_SECTION, "offset out of bounds");
            }
            return (int) abs;
        }
    }

    static final class ProtoInfo {
        static final String[] EMPTY_PARAMS = new String[0];
        final String returnDescriptor;
        final String[] parameterDescriptors;

        ProtoInfo(String returnDescriptor, String[] parameterDescriptors) {
            this.returnDescriptor = returnDescriptor;
            this.parameterDescriptors = parameterDescriptors;
        }
    }

    static final class FieldRef {
        private final String ownerDescriptor;
        private final String typeDescriptor;
        private final String name;

        FieldRef(String ownerDescriptor, String typeDescriptor, String name) {
            this.ownerDescriptor = Objects.requireNonNull(ownerDescriptor, "ownerDescriptor");
            this.typeDescriptor = Objects.requireNonNull(typeDescriptor, "typeDescriptor");
            this.name = Objects.requireNonNull(name, "name");
        }

        String ownerDescriptor() { return ownerDescriptor; }
        String ownerJavaName() { return descriptorToJavaName(ownerDescriptor); }
        String typeDescriptor() { return typeDescriptor; }
        String typeJavaName() { return descriptorToJavaName(typeDescriptor); }
        String name() { return name; }

        @Override
        public boolean equals(Object other) {
            if (this == other) return true;
            if (!(other instanceof FieldRef)) return false;
            FieldRef that = (FieldRef) other;
            return ownerDescriptor.equals(that.ownerDescriptor)
                    && typeDescriptor.equals(that.typeDescriptor)
                    && name.equals(that.name);
        }

        @Override
        public int hashCode() {
            return Objects.hash(ownerDescriptor, typeDescriptor, name);
        }

        @Override
        public String toString() {
            return ownerJavaName() + "." + name + ":" + typeJavaName();
        }
    }

    static final class MethodRef {
        private final String ownerDescriptor;
        private final String name;
        private final String returnDescriptor;
        private final String[] parameterDescriptors;
        private final int hashCode;

        MethodRef(
                String ownerDescriptor,
                String name,
                String returnDescriptor,
                String[] parameterDescriptors) {
            this.ownerDescriptor = Objects.requireNonNull(ownerDescriptor, "ownerDescriptor");
            this.name = Objects.requireNonNull(name, "name");
            this.returnDescriptor = Objects.requireNonNull(returnDescriptor, "returnDescriptor");
            this.parameterDescriptors = parameterDescriptors.clone();
            this.hashCode = 31 * Objects.hash(ownerDescriptor, name, returnDescriptor)
                    + Arrays.hashCode(this.parameterDescriptors);
        }

        String ownerDescriptor() { return ownerDescriptor; }
        String ownerJavaName() { return descriptorToJavaName(ownerDescriptor); }
        String name() { return name; }
        String returnDescriptor() { return returnDescriptor; }
        String returnJavaName() { return descriptorToJavaName(returnDescriptor); }
        int parameterCount() { return parameterDescriptors.length; }
        String parameterDescriptor(int index) { return parameterDescriptors[index]; }

        String[] parameterJavaNames() {
            String[] out = new String[parameterDescriptors.length];
            for (int i = 0; i < parameterDescriptors.length; i++) {
                out[i] = descriptorToJavaName(parameterDescriptors[i]);
            }
            return out;
        }

        boolean hasParameterDescriptors(String... expected) {
            return Arrays.equals(parameterDescriptors, expected);
        }

        @Override
        public boolean equals(Object other) {
            if (this == other) return true;
            if (!(other instanceof MethodRef)) return false;
            MethodRef that = (MethodRef) other;
            return ownerDescriptor.equals(that.ownerDescriptor)
                    && name.equals(that.name)
                    && returnDescriptor.equals(that.returnDescriptor)
                    && Arrays.equals(parameterDescriptors, that.parameterDescriptors);
        }

        @Override
        public int hashCode() {
            return hashCode;
        }

        @Override
        public String toString() {
            StringBuilder out = new StringBuilder(ownerJavaName())
                    .append('#')
                    .append(name)
                    .append('(');
            for (int i = 0; i < parameterDescriptors.length; i++) {
                if (i > 0) out.append(',');
                out.append(descriptorToJavaName(parameterDescriptors[i]));
            }
            return out.append(")->").append(returnJavaName()).toString();
        }
    }

    static final class DexField {
        private final FieldRef ref;
        private final int accessFlags;

        DexField(FieldRef ref, int accessFlags) {
            this.ref = ref;
            this.accessFlags = accessFlags;
        }

        FieldRef ref() { return ref; }
        int accessFlags() { return accessFlags; }
        int javaModifiers() { return accessFlags & 0x1FFF; }
    }

    static final class DexMethod {
        private final DexImage image;
        private final MethodRef ref;
        private final int accessFlags;
        private final int codeOff;

        DexMethod(DexImage image, MethodRef ref, int accessFlags, int codeOff) {
            this.image = image;
            this.ref = ref;
            this.accessFlags = accessFlags;
            this.codeOff = codeOff;
        }

        DexImage image() { return image; }
        MethodRef ref() { return ref; }
        int accessFlags() { return accessFlags; }
        int javaModifiers() {
            int mods = accessFlags & 0x1FFF;
            if ((accessFlags & 0x20000) != 0) {
                mods |= java.lang.reflect.Modifier.SYNCHRONIZED;
            }
            return mods;
        }
        int codeOff() { return codeOff; }

        CodeSummary scanCode() throws DexFormatException {
            return image.scanCode(this);
        }
    }

    static final class DexClass {
        private final DexImage image;
        private final String descriptor;
        private final String superDescriptor;
        private final int accessFlags;
        private final List<DexField> staticFields;
        private final List<DexField> instanceFields;
        private final List<DexMethod> directMethods;
        private final List<DexMethod> virtualMethods;
        private final List<DexMethod> allMethods;

        DexClass(
                DexImage image,
                String descriptor,
                String superDescriptor,
                int accessFlags,
                List<DexField> staticFields,
                List<DexField> instanceFields,
                List<DexMethod> directMethods,
                List<DexMethod> virtualMethods) {
            this.image = image;
            this.descriptor = descriptor;
            this.superDescriptor = superDescriptor;
            this.accessFlags = accessFlags;
            this.staticFields = staticFields;
            this.instanceFields = instanceFields;
            this.directMethods = directMethods;
            this.virtualMethods = virtualMethods;
            List<DexMethod> combined = new ArrayList<>(
                    directMethods.size() + virtualMethods.size());
            combined.addAll(directMethods);
            combined.addAll(virtualMethods);
            this.allMethods = Collections.unmodifiableList(combined);
        }

        DexImage image() { return image; }
        String descriptor() { return descriptor; }
        String javaName() { return descriptorToJavaName(descriptor); }
        String superDescriptor() { return superDescriptor; }
        int accessFlags() { return accessFlags; }
        List<DexField> staticFields() { return staticFields; }
        List<DexField> instanceFields() { return instanceFields; }
        List<DexMethod> directMethods() { return directMethods; }
        List<DexMethod> virtualMethods() { return virtualMethods; }
        List<DexMethod> allMethods() { return allMethods; }
    }

    static final class CodeSummary {
        static final CodeSummary EMPTY = new CodeSummary(
                0,
                Collections.emptySet(),
                Collections.emptyList(),
                Collections.emptyList(),
                Collections.emptyList(),
                Collections.emptyList(),
                Collections.emptyList(),
                Collections.emptyList(),
                false);

        private final int insnsSize;
        private final Set<String> strings;
        private final List<Integer> intConstants;
        private final List<FieldRef> instanceReads;
        private final List<FieldRef> instanceWrites;
        private final List<FieldRef> staticReads;
        private final List<FieldRef> staticWrites;
        private final List<MethodRef> invokes;
        private final boolean hasConditionalBranch;

        CodeSummary(
                int insnsSize,
                Set<String> strings,
                List<Integer> intConstants,
                List<FieldRef> instanceReads,
                List<FieldRef> instanceWrites,
                List<FieldRef> staticReads,
                List<FieldRef> staticWrites,
                List<MethodRef> invokes,
                boolean hasConditionalBranch) {
            this.insnsSize = insnsSize;
            this.strings = Collections.unmodifiableSet(new LinkedHashSet<>(strings));
            this.intConstants = Collections.unmodifiableList(new ArrayList<>(intConstants));
            this.instanceReads = Collections.unmodifiableList(new ArrayList<>(instanceReads));
            this.instanceWrites = Collections.unmodifiableList(new ArrayList<>(instanceWrites));
            this.staticReads = Collections.unmodifiableList(new ArrayList<>(staticReads));
            this.staticWrites = Collections.unmodifiableList(new ArrayList<>(staticWrites));
            this.invokes = Collections.unmodifiableList(new ArrayList<>(invokes));
            this.hasConditionalBranch = hasConditionalBranch;
        }

        int insnsSize() { return insnsSize; }
        Set<String> strings() { return strings; }
        List<Integer> intConstants() { return intConstants; }
        List<FieldRef> instanceReads() { return instanceReads; }
        List<FieldRef> instanceWrites() { return instanceWrites; }
        List<FieldRef> staticReads() { return staticReads; }
        List<FieldRef> staticWrites() { return staticWrites; }
        List<MethodRef> invokes() { return invokes; }
        boolean hasConditionalBranch() { return hasConditionalBranch; }

        boolean containsString(String literal) {
            return strings.contains(literal);
        }

        boolean containsIntConstant(int value) {
            return intConstants.contains(value);
        }
    }

    private static boolean isInvokeOpcode(int op) {
        return (op >= 0x6E && op <= 0x72) || (op >= 0x74 && op <= 0x78);
    }

    private static int readU16(byte[] data, int offset) {
        return (data[offset] & 0xFF) | ((data[offset + 1] & 0xFF) << 8);
    }

    static int readI32(byte[] data, int offset) {
        return (data[offset] & 0xFF)
                | ((data[offset + 1] & 0xFF) << 8)
                | ((data[offset + 2] & 0xFF) << 16)
                | ((data[offset + 3] & 0xFF) << 24);
    }

    static int readU32Checked(byte[] data, int offset, String fieldName)
            throws DexFormatException {
        int value = readI32(data, offset);
        if (value < 0) {
            throw new DexFormatException(
                    Reason.MALFORMED_SECTION, fieldName + " exceeds signed 32-bit range");
        }
        return value;
    }

    private static UlebResult readUleb128(byte[] data, int start, int end)
            throws DexFormatException {
        int result = 0;
        int shift = 0;
        int pos = start;
        for (int count = 0; count < 5; count++) {
            if (pos >= end) {
                throw new DexFormatException(Reason.MALFORMED_SECTION, "truncated ULEB128");
            }
            int b = data[pos++] & 0xFF;
            result |= (b & 0x7F) << shift;
            if ((b & 0x80) == 0) {
                if (result < 0) {
                    throw new DexFormatException(
                            Reason.MALFORMED_SECTION, "ULEB128 exceeds signed 32-bit range");
                }
                return new UlebResult(result, pos);
            }
            shift += 7;
        }
        throw new DexFormatException(Reason.MALFORMED_SECTION, "overlong ULEB128");
    }

    private static String decodeMutf8(byte[] data, int start, int end, int expectedUtf16Len)
            throws DexFormatException {
        if (expectedUtf16Len < 0 || expectedUtf16Len > end - start) {
            // MUTF-8 uses at least 1 byte per UTF-16 code unit.
            throw new DexFormatException(Reason.MALFORMED_SECTION, "invalid MUTF-8 length");
        }
        char[] out = new char[expectedUtf16Len];
        int outIndex = 0;
        int pos = start;
        while (pos < end) {
            int a = data[pos++] & 0xFF;
            if (a == 0) {
                return new String(out, 0, outIndex);
            }
            if (outIndex >= out.length) {
                int maxPossible = end - start;
                int doubled = out.length > Integer.MAX_VALUE / 2
                        ? maxPossible
                        : Math.max(out.length + 16, out.length * 2);
                int nextLen = Math.max(outIndex + 1, Math.min(doubled, maxPossible));
                out = Arrays.copyOf(out, nextLen);
            }
            if ((a & 0x80) == 0) {
                out[outIndex++] = (char) a;
            } else if ((a & 0xE0) == 0xC0) {
                if (pos >= end) {
                    throw new DexFormatException(Reason.MALFORMED_SECTION, "truncated MUTF-8");
                }
                int b = data[pos++] & 0xFF;
                out[outIndex++] = (char) (((a & 0x1F) << 6) | (b & 0x3F));
            } else if ((a & 0xF0) == 0xE0) {
                if (pos + 1 >= end) {
                    throw new DexFormatException(Reason.MALFORMED_SECTION, "truncated MUTF-8");
                }
                int b = data[pos++] & 0xFF;
                int c = data[pos++] & 0xFF;
                out[outIndex++] = (char) (((a & 0x0F) << 12) | ((b & 0x3F) << 6) | (c & 0x3F));
            } else {
                out[outIndex++] = '\uFFFD';
            }
        }
        throw new DexFormatException(Reason.MALFORMED_SECTION, "unterminated MUTF-8 string");
    }

    private static final class UlebResult {
        final int value;
        final int nextPos;

        UlebResult(int value, int nextPos) {
            this.value = value;
            this.nextPos = nextPos;
        }
    }

    private static int[] buildOpcodeLengths() {
        int[] len = new int[256];
        // 1-unit instructions
        for (int op : new int[]{
                0x00, 0x01, 0x04, 0x07, 0x0A, 0x0B, 0x0C, 0x0D,
                0x0E, 0x0F, 0x10, 0x11, 0x12, 0x1D, 0x1E, 0x21,
                0x27, 0x28}) {
            len[op] = 1;
        }
        for (int op = 0x7B; op <= 0x8F; op++) len[op] = 1;
        for (int op = 0xB0; op <= 0xCF; op++) len[op] = 1;

        // 2-unit instructions
        for (int op : new int[]{
                0x02, 0x05, 0x08, 0x13, 0x15, 0x16, 0x19, 0x1A,
                0x1C, 0x1F, 0x20, 0x22, 0x23, 0x29, 0x2D, 0x2E,
                0x2F, 0x30, 0x31, 0xFE, 0xFF}) {
            len[op] = 2;
        }
        for (int op = 0x32; op <= 0x3D; op++) len[op] = 2;
        for (int op = 0x44; op <= 0x6D; op++) len[op] = 2;
        for (int op = 0x90; op <= 0xAF; op++) len[op] = 2;
        for (int op = 0xD0; op <= 0xE2; op++) len[op] = 2;

        // 3-unit instructions
        for (int op : new int[]{
                0x03, 0x06, 0x09, 0x14, 0x17, 0x1B, 0x24, 0x25,
                0x26, 0x2A, 0x2B, 0x2C, 0xFC, 0xFD}) {
            len[op] = 3;
        }
        for (int op = 0x6E; op <= 0x72; op++) len[op] = 3;
        for (int op = 0x74; op <= 0x78; op++) len[op] = 3;

        // 4-unit instructions (invoke-polymorphic)
        len[0xFA] = 4;
        len[0xFB] = 4;

        // 5-unit instructions (const-wide)
        len[0x18] = 5;
        return len;
    }
}
