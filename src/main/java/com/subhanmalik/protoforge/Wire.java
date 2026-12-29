package com.subhanmalik.protoforge;

import java.io.ByteArrayOutputStream;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/** Protocol Buffers wire format primitives (protobuf.dev/programming-guides/encoding).
 *
 *  Every field is a varint tag (field_number << 3 | wire_type) followed by a payload
 *  whose shape depends on the wire type: 0 varint, 1 64-bit, 2 length-delimited,
 *  5 32-bit. Wire types 3/4 (groups) are deprecated and rejected; 6/7 never existed.
 *  All parse failures carry the byte offset where the problem was detected. */
public final class Wire {
    private Wire() {}

    public static final int MAX_FIELD_NUMBER = 536_870_911; // 2^29 - 1

    public static final class FormatException extends RuntimeException {
        public final int offset;
        public FormatException(String message, int offset) {
            super(message + " (at byte offset " + offset + ")");
            this.offset = offset;
        }
    }

    /** One schemaless field. Exactly one of varint / fixed64 / bytes / fixed32 is set. */
    public record RawField(int number, int wireType, long varint, long fixed64,
                           byte[] bytes, int fixed32, int offset) {
        public static RawField varintField(int number, long value) {
            return new RawField(number, 0, value, 0, null, 0, -1);
        }
        public static RawField bytesField(int number, byte[] value) {
            return new RawField(number, 2, 0, 0, value.clone(), 0, -1);
        }
        public String wireTypeName() {
            return switch (wireType) {
                case 0 -> "VARINT"; case 1 -> "I64"; case 2 -> "LEN"; case 5 -> "I32";
                default -> "WT" + wireType;
            };
        }
    }

    public static final class Reader {
        private final byte[] data;
        private int pos;
        public Reader(byte[] data) { this.data = data; }
        public int pos() { return pos; }
        public boolean eof() { return pos >= data.length; }
        public int remaining() { return data.length - pos; }

        public long readVarint() {
            int start = pos;
            long result = 0;
            for (int i = 0; i < 10; i++) {
                if (pos >= data.length)
                    throw new FormatException("truncated varint", start);
                int b = data[pos++] & 0xFF;
                if (i == 9 && (b & 0x7E) != 0)
                    throw new FormatException("varint overflows 64 bits", start);
                result |= (long) (b & 0x7F) << (7 * i);
                if ((b & 0x80) == 0) return result;
            }
            throw new FormatException("varint is longer than 10 bytes", start);
        }

        public int readFixed32() {
            if (remaining() < 4) throw new FormatException("truncated 32-bit value", pos);
            int v = (data[pos] & 0xFF) | ((data[pos + 1] & 0xFF) << 8)
                  | ((data[pos + 2] & 0xFF) << 16) | ((data[pos + 3] & 0xFF) << 24);
            pos += 4;
            return v;
        }

        public long readFixed64() {
            if (remaining() < 8) throw new FormatException("truncated 64-bit value", pos);
            long v = 0;
            for (int i = 0; i < 8; i++) v |= (long) (data[pos + i] & 0xFF) << (8 * i);
            pos += 8;
            return v;
        }

        public byte[] readLengthDelimited() {
            int start = pos;
            long len = readVarint();
            if (len < 0 || len > remaining())
                throw new FormatException("length-delimited field declares " + len
                        + " bytes but only " + remaining() + " remain", start);
            byte[] out = Arrays.copyOfRange(data, pos, pos + (int) len);
            pos += (int) len;
            return out;
        }

        public RawField readField() {
            int offset = pos;
            long tag = readVarint();
            int wireType = (int) (tag & 7);
            long number = tag >>> 3;
            if (number == 0) throw new FormatException("field number 0 is invalid", offset);
            if (number > MAX_FIELD_NUMBER)
                throw new FormatException("field number " + number + " exceeds maximum "
                        + MAX_FIELD_NUMBER, offset);
            return switch (wireType) {
                case 0 -> new RawField((int) number, 0, readVarint(), 0, null, 0, offset);
                case 1 -> new RawField((int) number, 1, 0, readFixed64(), null, 0, offset);
                case 2 -> new RawField((int) number, 2, 0, 0, readLengthDelimited(), 0, offset);
                case 5 -> new RawField((int) number, 5, 0, 0, null, readFixed32(), offset);
                case 3, 4 -> throw new FormatException(
                        "wire type " + wireType + " (groups) is deprecated and unsupported", offset);
                default -> throw new FormatException("invalid wire type " + wireType, offset);
            };
        }
    }

    public static List<RawField> parse(byte[] data) {
        Reader r = new Reader(data);
        List<RawField> out = new ArrayList<>();
        while (!r.eof()) out.add(r.readField());
        return out;
    }

    public static final class Writer {
        private final ByteArrayOutputStream out = new ByteArrayOutputStream();
        public Writer tag(int number, int wireType) {
            return varint(((long) number << 3) | wireType);
        }
        public Writer varint(long value) {
            long v = value;
            while (true) {
                if ((v & ~0x7FL) == 0) { out.write((int) v); return this; }
                out.write((int) ((v & 0x7F) | 0x80));
                v >>>= 7;
            }
        }
        public Writer fixed32(int value) {
            for (int i = 0; i < 4; i++) out.write((value >>> (8 * i)) & 0xFF);
            return this;
        }
        public Writer fixed64(long value) {
            for (int i = 0; i < 8; i++) out.write((int) ((value >>> (8 * i)) & 0xFF));
            return this;
        }
        public Writer lengthDelimited(byte[] payload) {
            varint(payload.length);
            out.write(payload, 0, payload.length);
            return this;
        }
        public Writer rawField(RawField f) {
            tag(f.number(), f.wireType());
            switch (f.wireType()) {
                case 0 -> varint(f.varint());
                case 1 -> fixed64(f.fixed64());
                case 2 -> lengthDelimited(f.bytes());
                case 5 -> fixed32(f.fixed32());
                default -> throw new IllegalArgumentException("bad wire type " + f.wireType());
            }
            return this;
        }
        public byte[] toBytes() { return out.toByteArray(); }
    }

    /** ZigZag maps signed values to unsigned so small negatives stay short varints. */
    public static long zigzagEncode32(int v) { return ((v << 1) ^ (v >> 31)) & 0xFFFF_FFFFL; }
    public static int zigzagDecode32(long v) { int u = (int) v; return (u >>> 1) ^ -(u & 1); }
    public static long zigzagEncode64(long v) { return (v << 1) ^ (v >> 63); }
    public static long zigzagDecode64(long v) { return (v >>> 1) ^ -(v & 1); }

    public static String hex(byte[] data) {
        StringBuilder sb = new StringBuilder(data.length * 2);
        for (byte b : data) sb.append(String.format("%02x", b));
        return sb.toString();
    }

    public static byte[] unhex(String s) {
        String t = s.replaceAll("\\s+", "");
        if (t.length() % 2 != 0) throw new IllegalArgumentException("odd-length hex string");
        byte[] out = new byte[t.length() / 2];
        for (int i = 0; i < out.length; i++)
            out[i] = (byte) Integer.parseInt(t.substring(2 * i, 2 * i + 2), 16);
        return out;
    }
}
