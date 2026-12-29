package com.subhanmalik.protoforge;

import java.math.BigInteger;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Schema-driven dynamic messages: decode wire bytes to an ordered JSON-shaped tree
 *  (and back) without generated code, following the proto3 JSON mapping — 64-bit
 *  integers as strings, bytes as base64, enums by name, field names in camelCase
 *  json_name form. Unknown fields are preserved verbatim and re-emitted on encode,
 *  so a decode/encode round-trip through a newer schema never silently drops data
 *  written by an older one. */
public final class Dynamic {
    private Dynamic() {}

    public static final class Message {
        public final Map<String, Object> fields = new LinkedHashMap<>(); // json_name -> value
        public final List<Wire.RawField> unknown = new ArrayList<>();
        public Map<String, Object> toJsonTree() {
            Map<String, Object> out = new LinkedHashMap<>(fields);
            if (!unknown.isEmpty()) {
                List<Object> list = new ArrayList<>();
                for (Wire.RawField f : unknown) list.add(unknownToJson(f));
                out.put("_unknown", list);
            }
            return out;
        }
    }

    private static Map<String, Object> unknownToJson(Wire.RawField f) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("number", (long) f.number());
        m.put("wire_type", (long) f.wireType());
        switch (f.wireType()) {
            case 0 -> m.put("value", Long.toUnsignedString(f.varint()));
            case 1 -> m.put("value", Long.toUnsignedString(f.fixed64()));
            case 5 -> m.put("value", (long) (f.fixed32() & 0xFFFF_FFFFL));
            case 2 -> m.put("value", Base64.getEncoder().encodeToString(f.bytes()));
            default -> { }
        }
        return m;
    }

    // ---------- decode ----------

    public static Message decode(Schema schema, Schema.MessageDef def, byte[] data) {
        Message msg = new Message();
        Map<String, String> oneofSet = new LinkedHashMap<>(); // oneof name -> json_name set
        for (Wire.RawField raw : Wire.parse(data)) {
            Schema.FieldDef f = def.byNumber.get(raw.number());
            if (f == null) { msg.unknown.add(raw); continue; }
            Object value = readValue(schema, f, raw);
            if (f.repeated || f.map) {
                @SuppressWarnings("unchecked")
                List<Object> list = (List<Object>) msg.fields.computeIfAbsent(
                        f.jsonName, k -> new ArrayList<>());
                if (value instanceof List<?> packed) list.addAll(packed);
                else list.add(value);
            } else if (value instanceof Message sub
                    && msg.fields.get(f.jsonName) instanceof Message existing) {
                merge(existing, sub); // singular embedded messages merge, per spec
            } else {
                msg.fields.put(f.jsonName, value); // singular scalar: last one wins
            }
            if (f.oneof != null) {
                String previous = oneofSet.put(f.oneof, f.jsonName);
                if (previous != null && !previous.equals(f.jsonName))
                    msg.fields.remove(previous);
            }
        }
        // Maps decode as entry lists on the wire; present them as JSON objects.
        for (Schema.FieldDef f : def.fields) {
            if (f.map && msg.fields.get(f.jsonName) instanceof List<?> entries) {
                Map<String, Object> map = new LinkedHashMap<>();
                for (Object e : entries) {
                    Map<?, ?> entry = (Map<?, ?>) e;
                    map.put(String.valueOf(entry.get("key")), entry.get("value"));
                }
                msg.fields.put(f.jsonName, map);
            }
            if (msg.fields.get(f.jsonName) instanceof Message sub)
                msg.fields.put(f.jsonName, sub.toJsonTree());
            else if (msg.fields.get(f.jsonName) instanceof List<?> list)
                msg.fields.put(f.jsonName, deepConvert(list));
        }
        return msg;
    }

    private static List<Object> deepConvert(List<?> list) {
        List<Object> out = new ArrayList<>();
        for (Object item : list)
            out.add(item instanceof Message m ? m.toJsonTree() : item);
        return out;
    }

    private static void merge(Message into, Message from) {
        from.fields.forEach((k, v) -> {
            Object existing = into.fields.get(k);
            if (existing instanceof List<?> a && v instanceof List<?> b) {
                List<Object> merged = new ArrayList<>(a);
                merged.addAll(b);
                into.fields.put(k, merged);
            } else into.fields.put(k, v);
        });
        into.unknown.addAll(from.unknown);
    }

    private static Object readValue(Schema schema, Schema.FieldDef f, Wire.RawField raw) {
        if (f.packable() && raw.wireType() == 2) {
            List<Object> values = new ArrayList<>();
            Wire.Reader r = new Wire.Reader(raw.bytes());
            while (!r.eof()) values.add(readScalar(schema, f, syntheticRaw(f, r)));
            return values;
        }
        int expected = f.wireType(schema);
        if (raw.wireType() != expected)
            throw new Wire.FormatException("field '" + f.name + "' (#" + f.number
                    + ") expects wire type " + expected + " but found " + raw.wireType(), raw.offset());
        if (f.map) return readMapEntry(schema, f, raw.bytes());
        String type = f.typeName;
        if (!Schema.SCALARS.contains(type)) {
            String resolved = schema.resolve(type, f);
            if (schema.enums.containsKey(resolved)) {
                int number = (int) raw.varint();
                for (Map.Entry<String, Integer> e : schema.enums.get(resolved).values.entrySet())
                    if (e.getValue() == number) return e.getKey();
                return (long) number; // unknown enum value stays numeric
            }
            Schema.MessageDef sub = schema.messages.get(resolved);
            if (sub == null) throw new IllegalStateException("unresolved type '" + type + "'");
            return decode(schema, sub, raw.bytes());
        }
        return readScalar(schema, f, raw);
    }

    private static Wire.RawField syntheticRaw(Schema.FieldDef f, Wire.Reader r) {
        return switch (f.typeName) {
            case "double", "fixed64", "sfixed64" ->
                    new Wire.RawField(f.number, 1, 0, r.readFixed64(), null, 0, r.pos());
            case "float", "fixed32", "sfixed32" ->
                    new Wire.RawField(f.number, 5, 0, 0, null, r.readFixed32(), r.pos());
            default -> Wire.RawField.varintField(f.number, r.readVarint());
        };
    }

    private static Object readMapEntry(Schema schema, Schema.FieldDef f, byte[] data) {
        Object key = defaultValue(f.mapKeyType);
        Object value = defaultValue(f.mapValueType);
        for (Wire.RawField raw : Wire.parse(data)) {
            if (raw.number() == 1) key = readTyped(schema, f, f.mapKeyType, raw);
            else if (raw.number() == 2) value = readTyped(schema, f, f.mapValueType, raw);
        }
        Map<String, Object> entry = new LinkedHashMap<>();
        entry.put("key", key);
        entry.put("value", value instanceof Message m ? m.toJsonTree() : value);
        return entry;
    }

    private static Object readTyped(Schema schema, Schema.FieldDef f, String type, Wire.RawField raw) {
        Schema.FieldDef view = new Schema.FieldDef();
        view.name = f.name; view.number = f.number; view.typeName = type; view.scope = f.scope;
        return readValue(schema, view, raw);
    }

    private static Object defaultValue(String type) {
        return switch (type) {
            case "string" -> "";
            case "bool" -> false;
            case "double", "float" -> 0.0;
            default -> 0L;
        };
    }

    private static Object readScalar(Schema schema, Schema.FieldDef f, Wire.RawField raw) {
        return switch (f.typeName) {
            case "int32" -> (long) (int) raw.varint();
            case "int64" -> Long.toString(raw.varint());
            case "uint32" -> raw.varint() & 0xFFFF_FFFFL;
            case "uint64" -> Long.toUnsignedString(raw.varint());
            case "sint32" -> (long) Wire.zigzagDecode32(raw.varint());
            case "sint64" -> Long.toString(Wire.zigzagDecode64(raw.varint()));
            case "bool" -> raw.varint() != 0;
            case "fixed32" -> raw.fixed32() & 0xFFFF_FFFFL;
            case "sfixed32" -> (long) raw.fixed32();
            case "fixed64" -> Long.toUnsignedString(raw.fixed64());
            case "sfixed64" -> Long.toString(raw.fixed64());
            case "float" -> (double) Float.intBitsToFloat(raw.fixed32());
            case "double" -> Double.longBitsToDouble(raw.fixed64());
            case "string" -> decodeUtf8(f, raw);
            case "bytes" -> Base64.getEncoder().encodeToString(raw.bytes());
            default -> throw new IllegalStateException("not a scalar: " + f.typeName);
        };
    }

    private static String decodeUtf8(Schema.FieldDef f, Wire.RawField raw) {
        try {
            return StandardCharsets.UTF_8.newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .decode(ByteBuffer.wrap(raw.bytes())).toString();
        } catch (CharacterCodingException e) {
            throw new Wire.FormatException(
                    "field '" + f.name + "' contains invalid UTF-8", raw.offset());
        }
    }

    // ---------- encode ----------

    @SuppressWarnings("unchecked")
    public static byte[] encode(Schema schema, Schema.MessageDef def, Map<String, Object> json) {
        Wire.Writer w = new Wire.Writer();
        Map<String, String> oneofSeen = new LinkedHashMap<>();
        // Emit in field-number order for deterministic output.
        List<Schema.FieldDef> ordered = new ArrayList<>(def.fields);
        ordered.sort((a, b) -> Integer.compare(a.number, b.number));
        for (String key : json.keySet()) {
            if (!key.equals("_unknown") && def.fieldByJsonKey(key) == null)
                throw new IllegalArgumentException(
                        "unknown field '" + key + "' for message " + def.fullName);
        }
        for (Schema.FieldDef f : ordered) {
            Object value = json.containsKey(f.jsonName) ? json.get(f.jsonName) : json.get(f.name);
            if (value == null) continue;
            if (f.oneof != null) {
                String prev = oneofSeen.put(f.oneof, f.name);
                if (prev != null)
                    throw new IllegalArgumentException("oneof '" + f.oneof
                            + "' has both '" + prev + "' and '" + f.name + "' set");
            }
            writeField(schema, f, value, w);
        }
        if (json.get("_unknown") instanceof List<?> unknown)
            for (Object item : unknown) w.rawField(unknownFromJson((Map<String, Object>) item));
        return w.toBytes();
    }

    private static Wire.RawField unknownFromJson(Map<String, Object> m) {
        int number = ((Number) m.get("number")).intValue();
        int wireType = ((Number) m.get("wire_type")).intValue();
        Object v = m.get("value");
        return switch (wireType) {
            case 0 -> Wire.RawField.varintField(number, parseUnsigned(v));
            case 1 -> new Wire.RawField(number, 1, 0, parseUnsigned(v), null, 0, -1);
            case 5 -> new Wire.RawField(number, 5, 0, 0, null,
                    (int) parseUnsigned(v), -1);
            case 2 -> Wire.RawField.bytesField(number,
                    Base64.getDecoder().decode(String.valueOf(v)));
            default -> throw new IllegalArgumentException("bad wire_type " + wireType);
        };
    }

    private static long parseUnsigned(Object v) {
        if (v instanceof Number n) return n.longValue();
        return Long.parseUnsignedLong(String.valueOf(v));
    }

    private static void writeField(Schema schema, Schema.FieldDef f, Object value, Wire.Writer w) {
        if (f.map) {
            if (!(value instanceof Map<?, ?> map))
                throw new IllegalArgumentException("field '" + f.name + "' must be a JSON object");
            for (Map.Entry<?, ?> e : map.entrySet()) {
                Wire.Writer entry = new Wire.Writer();
                writeTyped(schema, f, f.mapKeyType, 1, parseMapKey(f, String.valueOf(e.getKey())), entry);
                writeTyped(schema, f, f.mapValueType, 2, e.getValue(), entry);
                w.tag(f.number, 2).lengthDelimited(entry.toBytes());
            }
            return;
        }
        if (f.repeated) {
            if (!(value instanceof List<?> list))
                throw new IllegalArgumentException("field '" + f.name + "' must be a JSON array");
            if (list.isEmpty()) return;
            if (f.packedEffective(schema.syntax) && f.packable()) {
                Wire.Writer packed = new Wire.Writer();
                for (Object item : list) writeScalarPayload(schema, f, item, packed);
                w.tag(f.number, 2).lengthDelimited(packed.toBytes());
            } else {
                for (Object item : list) writeTyped(schema, f, f.typeName, f.number, item, w);
            }
            return;
        }
        // proto3 singular scalars equal to the default are omitted unless the field
        // has explicit presence (optional / oneof member).
        if ("proto3".equals(schema.syntax) && !f.optional && f.oneof == null
                && f.isScalar() && isDefault(f.typeName, value)) return;
        if ("proto3".equals(schema.syntax) && !f.optional && f.oneof == null
                && schema.enums.containsKey(schema.resolve(f.typeName, f))) {
            Integer n = value instanceof Number num ? num.intValue()
                    : schema.enums.get(schema.resolve(f.typeName, f)).values.get(String.valueOf(value));
            if (n != null && n == 0) return; // proto3 omits the zero enum value
        }
        writeTyped(schema, f, f.typeName, f.number, value, w);
    }

    private static boolean isDefault(String type, Object value) {
        return switch (type) {
            case "string", "bytes" -> "".equals(value);
            case "bool" -> Boolean.FALSE.equals(value);
            case "double", "float" -> value instanceof Number n && n.doubleValue() == 0.0;
            default -> value instanceof Number n ? n.longValue() == 0
                    : "0".equals(String.valueOf(value));
        };
    }

    private static Object parseMapKey(Schema.FieldDef f, String key) {
        return switch (f.mapKeyType) {
            case "string" -> key;
            case "bool" -> Boolean.parseBoolean(key);
            default -> key; // numeric keys travel as strings; range-checked in writeScalarPayload
        };
    }

    @SuppressWarnings("unchecked")
    private static void writeTyped(Schema schema, Schema.FieldDef f, String type,
                                   int number, Object value, Wire.Writer w) {
        if (!Schema.SCALARS.contains(type)) {
            String resolved = schema.resolve(type, f);
            if (schema.enums.containsKey(resolved)) {
                int enumNumber;
                if (value instanceof Number n) enumNumber = n.intValue();
                else {
                    Integer found = schema.enums.get(resolved).values.get(String.valueOf(value));
                    if (found == null)
                        throw new IllegalArgumentException("unknown value '" + value
                                + "' for enum " + resolved);
                    enumNumber = found;
                }
                w.tag(number, 0).varint(enumNumber); // sign-extends negatives to 10 bytes
                return;
            }
            Schema.MessageDef sub = schema.messages.get(resolved);
            if (sub == null) throw new IllegalStateException("unresolved type '" + type + "'");
            if (!(value instanceof Map<?, ?>))
                throw new IllegalArgumentException("field '" + f.name + "' must be a JSON object");
            w.tag(number, 2).lengthDelimited(encode(schema, sub, (Map<String, Object>) value));
            return;
        }
        Schema.FieldDef view = new Schema.FieldDef();
        view.name = f.name; view.number = number; view.typeName = type; view.scope = f.scope;
        w.tag(number, view.wireType(schema));
        writeScalarPayload(schema, view, value, w);
    }

    private static void writeScalarPayload(Schema schema, Schema.FieldDef f,
                                           Object value, Wire.Writer w) {
        switch (f.typeName) {
            case "int32" -> w.varint(checkRange(f, value, Integer.MIN_VALUE, Integer.MAX_VALUE));
            case "int64" -> w.varint(parseSigned64(f, value));
            case "uint32" -> w.varint(checkRange(f, value, 0, 0xFFFF_FFFFL));
            case "uint64" -> w.varint(parseUnsigned64(f, value));
            case "sint32" -> w.varint(Wire.zigzagEncode32(
                    (int) checkRange(f, value, Integer.MIN_VALUE, Integer.MAX_VALUE)));
            case "sint64" -> w.varint(Wire.zigzagEncode64(parseSigned64(f, value)));
            case "bool" -> {
                if (!(value instanceof Boolean b))
                    throw new IllegalArgumentException("field '" + f.name + "' must be true/false");
                w.varint(b ? 1 : 0);
            }
            case "fixed32" -> w.fixed32((int) checkRange(f, value, 0, 0xFFFF_FFFFL));
            case "sfixed32" -> w.fixed32((int) checkRange(f, value, Integer.MIN_VALUE, Integer.MAX_VALUE));
            case "fixed64" -> w.fixed64(parseUnsigned64(f, value));
            case "sfixed64" -> w.fixed64(parseSigned64(f, value));
            case "float" -> w.fixed32(Float.floatToIntBits((float) parseDouble(f, value)));
            case "double" -> w.fixed64(Double.doubleToLongBits(parseDouble(f, value)));
            case "string" -> w.lengthDelimited(
                    String.valueOf(value).getBytes(StandardCharsets.UTF_8));
            case "bytes" -> w.lengthDelimited(decodeBase64(f, String.valueOf(value)));
            default -> throw new IllegalStateException("not a scalar: " + f.typeName);
        }
    }

    private static byte[] decodeBase64(Schema.FieldDef f, String text) {
        String t = text.replace('-', '+').replace('_', '/');
        while (t.length() % 4 != 0) t += "=";
        try { return Base64.getDecoder().decode(t); }
        catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("field '" + f.name + "' is not valid base64");
        }
    }

    private static double parseDouble(Schema.FieldDef f, Object value) {
        if (value instanceof Number n) return n.doubleValue();
        return switch (String.valueOf(value)) {
            case "NaN" -> Double.NaN;
            case "Infinity" -> Double.POSITIVE_INFINITY;
            case "-Infinity" -> Double.NEGATIVE_INFINITY;
            default -> throw new IllegalArgumentException(
                    "field '" + f.name + "' must be a number");
        };
    }

    private static long checkRange(Schema.FieldDef f, Object value, long min, long max) {
        long v;
        if (value instanceof Number n) v = n.longValue();
        else {
            try { v = Long.parseLong(String.valueOf(value)); }
            catch (NumberFormatException e) {
                throw new IllegalArgumentException("field '" + f.name + "' must be an integer");
            }
        }
        if (v < min || v > max)
            throw new IllegalArgumentException("field '" + f.name + "' value " + v
                    + " outside " + min + ".." + max);
        return v;
    }

    private static long parseSigned64(Schema.FieldDef f, Object value) {
        if (value instanceof BigInteger bi) {
            try { return bi.longValueExact(); }
            catch (ArithmeticException e) {
                throw new IllegalArgumentException("field '" + f.name + "' overflows int64");
            }
        }
        if (value instanceof Number n) return n.longValue();
        try { return Long.parseLong(String.valueOf(value)); }
        catch (NumberFormatException e) {
            throw new IllegalArgumentException("field '" + f.name + "' must be an int64 string");
        }
    }

    private static long parseUnsigned64(Schema.FieldDef f, Object value) {
        if (value instanceof BigInteger bi) {
            if (bi.signum() < 0 || bi.bitLength() > 64)
                throw new IllegalArgumentException("field '" + f.name + "' overflows uint64");
            return bi.longValue();
        }
        if (value instanceof Number n) {
            if (n.longValue() < 0)
                throw new IllegalArgumentException("field '" + f.name + "' must not be negative");
            return n.longValue();
        }
        try { return Long.parseUnsignedLong(String.valueOf(value)); }
        catch (NumberFormatException e) {
            throw new IllegalArgumentException("field '" + f.name + "' must be a uint64 string");
        }
    }
}
