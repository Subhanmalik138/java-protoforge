package com.subhanmalik.protoforge;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class ProtoForgeTest {

    private static Schema schema(String body) {
        return Schema.parse("syntax = \"proto3\"; package t; " + body);
    }

    private static Map<String, Object> decode(Schema s, String msg, byte[] wire) {
        return Dynamic.decode(s, s.message(msg), wire).toJsonTree();
    }

    // ---- canonical vectors from the protobuf encoding guide ----

    @Test void canonicalVarintExample() {
        // message Test1 { int32 a = 1; } with a = 150  ->  08 96 01
        Schema s = schema("message Test1 { int32 a = 1; }");
        byte[] wire = Dynamic.encode(s, s.message("Test1"), Map.of("a", 150L));
        assertEquals("089601", Wire.hex(wire));
        assertEquals(150L, decode(s, "Test1", Wire.unhex("089601")).get("a"));
    }

    @Test void canonicalStringExample() {
        // message Test2 { string b = 2; } with b = "testing"
        Schema s = schema("message Test2 { string b = 2; }");
        byte[] wire = Dynamic.encode(s, s.message("Test2"), Map.of("b", "testing"));
        assertEquals("120774657374696e67", Wire.hex(wire));
    }

    @Test void canonicalEmbeddedMessageExample() {
        // message Test3 { Test1 c = 3; } with c.a = 150
        Schema s = schema("message Test1 { int32 a = 1; } message Test3 { Test1 c = 3; }");
        byte[] wire = Dynamic.encode(s, s.message("Test3"),
                Map.of("c", Map.of("a", 150L)));
        assertEquals("1a03089601", Wire.hex(wire));
        assertEquals(Map.of("a", 150L), decode(s, "Test3", wire).get("c"));
    }

    @Test void negativeInt32SignExtendsToTenBytes() {
        Schema s = schema("message M { int32 a = 1; }");
        byte[] wire = Dynamic.encode(s, s.message("M"), Map.of("a", -1L));
        assertEquals(11, wire.length); // tag + 10-byte varint
        assertEquals(-1L, decode(s, "M", wire).get("a"));
    }

    @Test void sintZigzagKeepsNegativesShort() {
        Schema s = schema("message M { sint32 a = 1; sint64 b = 2; }");
        byte[] wire = Dynamic.encode(s, s.message("M"), Map.of("a", -1L, "b", "-2"));
        assertEquals("08011003", Wire.hex(wire)); // zigzag(-1)=1, zigzag(-2)=3
        Map<String, Object> back = decode(s, "M", wire);
        assertEquals(-1L, back.get("a"));
        assertEquals("-2", back.get("b"));
    }

    @Test void packedRepeatedByDefaultInProto3() {
        Schema s = schema("message M { repeated int32 d = 4; }");
        byte[] wire = Dynamic.encode(s, s.message("M"), Map.of("d", List.of(3L, 270L, 86942L)));
        // guide example: 22 06 03 8e02 9ea705
        assertEquals("2206038e029ea705", Wire.hex(wire));
        assertEquals(List.of(3L, 270L, 86942L), decode(s, "M", wire).get("d"));
    }

    @Test void unpackedRepeatedStillDecodes() {
        Schema s = schema("message M { repeated int32 d = 4; }");
        byte[] wire = Wire.unhex("2003208e02209ea705"); // three separate varint fields
        assertEquals(List.of(3L, 270L, 86942L), decode(s, "M", wire).get("d"));
    }

    @Test void fixedAndFloatingPoint() {
        Schema s = schema("message M { double d = 1; float f = 2; fixed32 x = 3; sfixed64 y = 4; }");
        byte[] wire = Dynamic.encode(s, s.message("M"),
                Map.of("d", 1.5, "f", 2.5, "x", 42L, "y", "-7"));
        Map<String, Object> back = decode(s, "M", wire);
        assertEquals(1.5, back.get("d"));
        assertEquals(2.5, back.get("f"));
        assertEquals(42L, back.get("x"));
        assertEquals("-7", back.get("y"));
    }

    @Test void int64AndUint64TravelAsStrings() {
        Schema s = schema("message M { int64 a = 1; uint64 b = 2; }");
        byte[] wire = Dynamic.encode(s, s.message("M"),
                Map.of("a", "-9223372036854775808", "b", "18446744073709551615"));
        Map<String, Object> back = decode(s, "M", wire);
        assertEquals("-9223372036854775808", back.get("a"));
        assertEquals("18446744073709551615", back.get("b"));
    }

    @Test void bytesAreBase64() {
        Schema s = schema("message M { bytes blob = 1; }");
        byte[] wire = Dynamic.encode(s, s.message("M"), Map.of("blob", "AAEC")); // 00 01 02
        assertEquals("0a03000102", Wire.hex(wire));
        assertEquals("AAEC", decode(s, "M", wire).get("blob"));
    }

    // ---- schema features ----

    @Test void enumByNameAndUnknownNumeric() {
        Schema s = schema("enum Role { UNSPEC = 0; ADMIN = 1; } message M { Role role = 1; }");
        assertEquals("0801", Wire.hex(Dynamic.encode(s, s.message("M"), Map.of("role", "ADMIN"))));
        assertEquals("ADMIN", decode(s, "M", Wire.unhex("0801")).get("role"));
        assertEquals(7L, decode(s, "M", Wire.unhex("0807")).get("role"));
        assertThrows(IllegalArgumentException.class,
                () -> Dynamic.encode(s, s.message("M"), Map.of("role", "ROOT")));
    }

    @Test void proto3DefaultsAreOmittedButOptionalPresenceIsKept() {
        Schema s = schema("message M { int32 a = 1; optional int32 b = 2; string c = 3; }");
        byte[] wire = Dynamic.encode(s, s.message("M"), Map.of("a", 0L, "b", 0L, "c", ""));
        assertEquals("1000", Wire.hex(wire)); // only the optional field survives
    }

    @Test void mapFieldsRoundTrip() {
        Schema s = schema("message M { map<string, int32> counts = 1; map<int32, string> labels = 2; }");
        byte[] wire = Dynamic.encode(s, s.message("M"), Map.of(
                "counts", Map.of("apples", 3L),
                "labels", Map.of("7", "seven")));
        Map<String, Object> back = decode(s, "M", wire);
        assertEquals(Map.of("apples", 3L), back.get("counts"));
        assertEquals(Map.of("7", "seven"), back.get("labels"));
    }

    @Test void oneofLastWinsOnDecodeAndConflictsOnEncode() {
        Schema s = schema("message M { oneof c { string phone = 1; string email = 2; } }");
        byte[] both = Wire.unhex("0a0131120132"); // phone="1" then email="2"
        Map<String, Object> back = decode(s, "M", both);
        assertEquals("2", back.get("email"));
        assertTrue(!back.containsKey("phone"));
        assertThrows(IllegalArgumentException.class, () -> Dynamic.encode(s, s.message("M"),
                Map.of("phone", "1", "email", "2")));
    }

    @Test void nestedMessagesAndScopeResolution() {
        Schema s = schema("""
                message Outer {
                  message Inner { int32 v = 1; }
                  Inner inner = 1;
                }
                message Other { Outer.Inner ref = 1; }
                """);
        assertTrue(s.validate().isEmpty(), s.validate().toString());
        byte[] wire = Dynamic.encode(s, s.message("Other"),
                Map.of("ref", Map.of("v", 9L)));
        assertEquals(Map.of("v", 9L), decode(s, "Other", wire).get("ref"));
    }

    @Test void jsonNameDerivationAndExplicitOverride() {
        Schema s = schema("message M { string first_name = 1; string x = 2 [json_name = \"ex\"]; }");
        byte[] wire = Dynamic.encode(s, s.message("M"),
                Map.of("firstName", "Subhan", "ex", "y"));
        Map<String, Object> back = decode(s, "M", wire);
        assertEquals("Subhan", back.get("firstName"));
        assertEquals("y", back.get("ex"));
    }

    @Test void unknownFieldsSurviveRoundTrip() {
        Schema s = schema("message M { int32 a = 1; }");
        byte[] wire = Wire.unhex("089601" + "98062a"); // a=150, unknown #99 varint 42
        Map<String, Object> decoded = decode(s, "M", wire);
        assertTrue(decoded.containsKey("_unknown"));
        byte[] reEncoded = Dynamic.encode(s, s.message("M"), decoded);
        assertArrayEquals(wire, reEncoded);
    }

    @Test void singularMessageOccurrencesMerge() {
        Schema s = schema("message Inner { int32 a = 1; int32 b = 2; }"
                + " message M { Inner inner = 1; }");
        // inner{a=1} then inner{b=2} on the wire must merge into inner{a=1,b=2}
        byte[] wire = Wire.unhex("0a020801" + "0a021002");
        assertEquals(Map.of("a", 1L, "b", 2L), decode(s, "M", wire).get("inner"));
    }

    // ---- validation ----

    @Test void validationCatchesReservedBandAndDuplicates() {
        Schema s = schema("message M { int32 a = 19000; int32 b = 1; string c = 1; }");
        List<String> codes = s.validate().stream().map(Schema.Issue::code).toList();
        assertTrue(codes.contains("FIELD_NUMBER_RESERVED_BAND"), codes.toString());
        assertTrue(codes.contains("DUPLICATE_FIELD_NUMBER"), codes.toString());
    }

    @Test void validationCatchesReservedRangesAndBadMapKeys() {
        Schema s = schema("message M { reserved 5 to 8; int32 a = 6;"
                + " map<float, string> bad = 2; Missing thing = 3; }");
        List<String> codes = s.validate().stream().map(Schema.Issue::code).toList();
        assertTrue(codes.contains("FIELD_IN_RESERVED_RANGE"), codes.toString());
        assertTrue(codes.contains("BAD_MAP_KEY_TYPE"), codes.toString());
        assertTrue(codes.contains("UNRESOLVED_TYPE"), codes.toString());
    }

    @Test void validationCatchesEnumProblems() {
        Schema s = schema("enum E { A = 1; B = 1; }");
        List<String> codes = s.validate().stream().map(Schema.Issue::code).toList();
        assertTrue(codes.contains("ENUM_FIRST_VALUE_NOT_ZERO"), codes.toString());
        assertTrue(codes.contains("DUPLICATE_ENUM_NUMBER"), codes.toString());
        Schema ok = schema("enum E { option allow_alias = true; A = 0; B = 0; }");
        assertTrue(ok.validate().isEmpty(), ok.validate().toString());
    }

    @Test void rangeChecksOnEncode() {
        Schema s = schema("message M { int32 a = 1; uint32 b = 2; }");
        assertThrows(IllegalArgumentException.class,
                () -> Dynamic.encode(s, s.message("M"), Map.of("a", 3_000_000_000L)));
        assertThrows(IllegalArgumentException.class,
                () -> Dynamic.encode(s, s.message("M"), Map.of("b", -1L)));
        assertThrows(IllegalArgumentException.class,
                () -> Dynamic.encode(s, s.message("M"), Map.of("nope", 1L)));
    }

    // ---- wire strictness ----

    @Test void malformedWireIsRejectedWithOffsets() {
        assertThrows(Wire.FormatException.class, () -> Wire.parse(Wire.unhex("08"))); // truncated varint
        assertThrows(Wire.FormatException.class, () -> Wire.parse(Wire.unhex("0e00"))); // wire type 6
        assertThrows(Wire.FormatException.class, () -> Wire.parse(Wire.unhex("0b"))); // group start
        assertThrows(Wire.FormatException.class, () -> Wire.parse(Wire.unhex("00"))); // field 0
        assertThrows(Wire.FormatException.class, () -> Wire.parse(Wire.unhex("0a05aabb"))); // short LEN
        assertThrows(Wire.FormatException.class,
                () -> Wire.parse(Wire.unhex("08ffffffffffffffffffff01"))); // varint overflow
    }

    @Test void wrongWireTypeForFieldIsRejected() {
        Schema s = schema("message M { string name = 1; }");
        assertThrows(Wire.FormatException.class,
                () -> Dynamic.decode(s, s.message("M"), Wire.unhex("0801")));
    }

    @Test void invalidUtf8InStringIsRejected() {
        Schema s = schema("message M { string name = 1; }");
        assertThrows(Wire.FormatException.class,
                () -> Dynamic.decode(s, s.message("M"), Wire.unhex("0a02fffe")));
    }

    @Test void demoSchemaIsValid() {
        Schema s = Schema.parse(Main.DEMO_SCHEMA);
        assertTrue(s.validate().isEmpty(), s.validate().toString());
        assertEquals(10, s.message("Person").fields.size());
    }
}
