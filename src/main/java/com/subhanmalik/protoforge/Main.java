package com.subhanmalik.protoforge;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** ProtoForge CLI: inspect .proto schemas, dump wire bytes schemalessly, and
 *  decode/encode dynamic messages as JSON — no protoc, no generated code. */
public final class Main {
    private Main() {}

    static final String DEMO_SCHEMA = """
            syntax = "proto3";
            package demo;

            enum Role { ROLE_UNSPECIFIED = 0; ADMIN = 1; MEMBER = 2; }

            message Person {
              string name = 1;
              int32 id = 2;
              string email = 3;
              Role role = 4;
              repeated string tags = 5;
              repeated int32 scores = 6;
              map<string, string> attributes = 7;
              int64 balance_cents = 8;
              oneof contact {
                string phone = 9;
                string slack_handle = 10;
              }
              reserved 11 to 13;
              reserved "legacy_code";
            }
            """;

    public static void main(String[] args) {
        try {
            System.exit(run(args));
        } catch (IllegalArgumentException | Wire.FormatException e) {
            System.err.println("error: " + e.getMessage());
            System.exit(1);
        } catch (IOException e) {
            System.err.println("error: " + e.getMessage());
            System.exit(1);
        }
    }

    static int run(String[] args) throws IOException {
        if (args.length == 0) { usage(); return 2; }
        Options o = Options.parse(args);
        return switch (args[0]) {
            case "demo" -> demo();
            case "schema" -> schemaCommand(o);
            case "check" -> checkCommand(o);
            case "wire" -> wireCommand(o);
            case "decode" -> decodeCommand(o);
            case "encode" -> encodeCommand(o);
            case "--help", "-h", "help" -> { usage(); yield 0; }
            default -> { System.err.println("unknown command: " + args[0]); usage(); yield 2; }
        };
    }

    private static void usage() {
        System.out.println("""
                ProtoForge — Protocol Buffers schema parser & dynamic wire codec

                Usage:
                  protoforge demo
                  protoforge schema <file.proto> [--json]
                  protoforge check <file.proto> [--json]
                  protoforge wire <file.bin|-> [--json]
                  protoforge decode --schema <file.proto> --message <pkg.Msg> <file.bin|-> [--compact]
                  protoforge encode --schema <file.proto> --message <pkg.Msg> <file.json|-> [-o out.bin]

                encode prints hex to stdout unless -o is given.
                Exit codes: 0 ok, 1 validation/format error, 2 usage error.""");
    }

    private static int demo() {
        Schema schema = Schema.parse(DEMO_SCHEMA);
        Map<String, Object> person = new LinkedHashMap<>();
        person.put("name", "Ayesha Khan");
        person.put("id", 150L);
        person.put("email", "ayesha@example.com");
        person.put("role", "ADMIN");
        person.put("tags", List.of("founder", "lahore"));
        person.put("scores", List.of(98L, 87L, 100L));
        person.put("attributes", Map.of("team", "core"));
        person.put("balanceCents", "1234567890123");
        person.put("phone", "+92-300-0000000");
        byte[] wire = Dynamic.encode(schema, schema.message("Person"), person);
        System.out.println("schema: demo.Person (" + schema.messages.get("demo.Person").fields.size()
                + " fields, " + schema.validate().size() + " issues)");
        System.out.println("encoded " + wire.length + " bytes: " + Wire.hex(wire));
        System.out.println("decoded:");
        System.out.println(Json.write(
                Dynamic.decode(schema, schema.message("Person"), wire).toJsonTree(), true));
        return 0;
    }

    private static Schema loadSchema(Options o) throws IOException {
        if (o.schemaPath == null) throw new IllegalArgumentException("--schema is required");
        return Schema.parse(Files.readString(Path.of(o.schemaPath)));
    }

    private static Schema.MessageDef loadMessage(Schema schema, Options o) {
        if (o.message == null) throw new IllegalArgumentException("--message is required");
        Schema.MessageDef def = schema.message(o.message);
        if (def == null) throw new IllegalArgumentException("message '" + o.message
                + "' not found; schema defines " + schema.messages.keySet());
        return def;
    }

    private static int schemaCommand(Options o) throws IOException {
        Schema schema = Schema.parse(Files.readString(Path.of(o.positional())));
        if (o.json) {
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("syntax", schema.syntax);
            out.put("package", schema.packageName);
            out.put("imports", new ArrayList<>(schema.imports));
            List<Object> messages = new ArrayList<>();
            for (Schema.MessageDef m : schema.messages.values()) {
                Map<String, Object> mm = new LinkedHashMap<>();
                mm.put("name", m.fullName);
                List<Object> fields = new ArrayList<>();
                for (Schema.FieldDef f : m.fields) {
                    Map<String, Object> fm = new LinkedHashMap<>();
                    fm.put("number", (long) f.number);
                    fm.put("name", f.name);
                    fm.put("json_name", f.jsonName);
                    fm.put("type", f.typeName);
                    fm.put("label", f.map ? "map" : f.repeated ? "repeated"
                            : f.required ? "required" : f.optional ? "optional" : "singular");
                    if (f.oneof != null) fm.put("oneof", f.oneof);
                    fields.add(fm);
                }
                mm.put("fields", fields);
                messages.add(mm);
            }
            out.put("messages", messages);
            Map<String, Object> enums = new LinkedHashMap<>();
            schema.enums.forEach((name, e) -> {
                Map<String, Object> values = new LinkedHashMap<>();
                e.values.forEach((k, v) -> values.put(k, (long) v));
                enums.put(name, values);
            });
            out.put("enums", enums);
            System.out.println(Json.write(out, true));
            return 0;
        }
        System.out.println("syntax: " + schema.syntax
                + (schema.packageName.isEmpty() ? "" : "   package: " + schema.packageName));
        for (Schema.MessageDef m : schema.messages.values()) {
            System.out.println("\nmessage " + m.fullName);
            for (Schema.FieldDef f : m.fields)
                System.out.printf("  %3d  %-28s %s%s%n", f.number, f.typeName, f.name,
                        f.repeated ? " (repeated)" : f.oneof != null ? " (oneof " + f.oneof + ")" : "");
        }
        for (Schema.EnumDef e : schema.enums.values()) {
            System.out.println("\nenum " + e.fullName);
            e.values.forEach((k, v) -> System.out.printf("  %3d  %s%n", v, k));
        }
        return 0;
    }

    private static int checkCommand(Options o) throws IOException {
        Schema schema = Schema.parse(Files.readString(Path.of(o.positional())));
        List<Schema.Issue> issues = schema.validate();
        if (o.json) {
            List<Object> list = new ArrayList<>();
            for (Schema.Issue issue : issues) {
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("code", issue.code());
                m.put("message", issue.message());
                m.put("line", (long) issue.line());
                list.add(m);
            }
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("ok", issues.isEmpty());
            out.put("issues", list);
            System.out.println(Json.write(out, true));
        } else if (issues.isEmpty()) {
            System.out.println("OK: " + schema.messages.size() + " message(s), "
                    + schema.enums.size() + " enum(s), no issues");
        } else {
            for (Schema.Issue issue : issues)
                System.out.println(issue.code() + ": " + issue.message()
                        + (issue.line() > 0 ? " (line " + issue.line() + ")" : ""));
        }
        return issues.isEmpty() ? 0 : 1;
    }

    private static int wireCommand(Options o) throws IOException {
        byte[] data = readInput(o.positional());
        List<Wire.RawField> fields = Wire.parse(data);
        if (o.json) {
            List<Object> list = new ArrayList<>();
            for (Wire.RawField f : fields) {
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("number", (long) f.number());
                m.put("wire_type", f.wireTypeName());
                m.put("offset", (long) f.offset());
                switch (f.wireType()) {
                    case 0 -> m.put("varint", Long.toUnsignedString(f.varint()));
                    case 1 -> m.put("fixed64", Long.toUnsignedString(f.fixed64()));
                    case 5 -> m.put("fixed32", (long) (f.fixed32() & 0xFFFF_FFFFL));
                    case 2 -> {
                        m.put("length", (long) f.bytes().length);
                        m.put("base64", Base64.getEncoder().encodeToString(f.bytes()));
                    }
                    default -> { }
                }
                list.add(m);
            }
            System.out.println(Json.write(list, true));
            return 0;
        }
        for (Wire.RawField f : fields) {
            String value = switch (f.wireType()) {
                case 0 -> "varint " + Long.toUnsignedString(f.varint())
                        + " (zigzag " + Wire.zigzagDecode64(f.varint()) + ")";
                case 1 -> "fixed64 " + Long.toUnsignedString(f.fixed64())
                        + " (double " + Double.longBitsToDouble(f.fixed64()) + ")";
                case 5 -> "fixed32 " + (f.fixed32() & 0xFFFF_FFFFL)
                        + " (float " + Float.intBitsToFloat(f.fixed32()) + ")";
                case 2 -> "len " + f.bytes().length + " bytes: " + preview(f.bytes());
                default -> "?";
            };
            System.out.printf("@%-5d #%-4d %-6s %s%n", f.offset(), f.number(),
                    f.wireTypeName(), value);
        }
        System.out.println(fields.size() + " field(s), " + data.length + " byte(s)");
        return 0;
    }

    private static String preview(byte[] bytes) {
        for (byte b : bytes)
            if (b < 0x20 || b > 0x7E) return "hex " + Wire.hex(bytes);
        return "\"" + new String(bytes, java.nio.charset.StandardCharsets.UTF_8) + "\"";
    }

    private static int decodeCommand(Options o) throws IOException {
        Schema schema = loadSchema(o);
        Schema.MessageDef def = loadMessage(schema, o);
        Dynamic.Message msg = Dynamic.decode(schema, def, readInput(o.positional()));
        System.out.println(Json.write(msg.toJsonTree(), !o.compact));
        return 0;
    }

    @SuppressWarnings("unchecked")
    private static int encodeCommand(Options o) throws IOException {
        Schema schema = loadSchema(o);
        Schema.MessageDef def = loadMessage(schema, o);
        String text = new String(readInput(o.positional()),
                java.nio.charset.StandardCharsets.UTF_8);
        Object parsed = Json.parse(text);
        if (!(parsed instanceof Map<?, ?>))
            throw new IllegalArgumentException("input JSON must be an object");
        byte[] wire = Dynamic.encode(schema, def, (Map<String, Object>) parsed);
        if (o.output != null) {
            Files.write(Path.of(o.output), wire);
            System.out.println("wrote " + wire.length + " bytes to " + o.output);
        } else {
            System.out.println(Wire.hex(wire));
        }
        return 0;
    }

    private static byte[] readInput(String path) throws IOException {
        if (path.equals("-")) return System.in.readAllBytes();
        return Files.readAllBytes(Path.of(path));
    }

    private static final class Options {
        boolean json, compact;
        String schemaPath, message, output;
        final List<String> positional = new ArrayList<>();
        String positional() {
            if (positional.size() != 1)
                throw new IllegalArgumentException("expected exactly one input file");
            return positional.get(0);
        }
        static Options parse(String[] args) {
            Options o = new Options();
            for (int i = 1; i < args.length; i++) {
                switch (args[i]) {
                    case "--json" -> o.json = true;
                    case "--compact" -> o.compact = true;
                    case "--schema" -> o.schemaPath = args[++i];
                    case "--message" -> o.message = args[++i];
                    case "-o" -> o.output = args[++i];
                    default -> o.positional.add(args[i]);
                }
            }
            return o;
        }
    }
}
