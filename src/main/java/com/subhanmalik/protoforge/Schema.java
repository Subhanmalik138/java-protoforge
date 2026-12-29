package com.subhanmalik.protoforge;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** A parsed .proto file: messages, enums, fields, maps, oneofs and reserved ranges,
 *  with the validation protoc applies before code generation (field-number range,
 *  the reserved 19000-19999 band, duplicate numbers/names/json_names, map key types,
 *  unresolved type references). Imports are recorded but not loaded, so a type that
 *  only an import could provide is reported as unresolved rather than guessed. */
public final class Schema {
    public String syntax = "proto2";
    public String packageName = "";
    public final List<String> imports = new ArrayList<>();
    public final Map<String, MessageDef> messages = new LinkedHashMap<>(); // full name -> def
    public final Map<String, EnumDef> enums = new LinkedHashMap<>();

    public static final Set<String> SCALARS = Set.of(
            "double", "float", "int32", "int64", "uint32", "uint64", "sint32", "sint64",
            "fixed32", "fixed64", "sfixed32", "sfixed64", "bool", "string", "bytes");
    public static final Set<String> MAP_KEY_TYPES = Set.of(
            "int32", "int64", "uint32", "uint64", "sint32", "sint64",
            "fixed32", "fixed64", "sfixed32", "sfixed64", "bool", "string");

    public static final class FieldDef {
        public String name, typeName, jsonName, oneof; // oneof null when not a member
        public int number;
        public boolean repeated, optional, required, map;
        public String mapKeyType, mapValueType;
        public Boolean packed; // null = syntax default
        public int line;
        public boolean isScalar() { return !map && SCALARS.contains(typeName); }
        public boolean packable() {
            return repeated && !map && isScalar()
                    && !typeName.equals("string") && !typeName.equals("bytes");
        }
        public boolean packedEffective(String syntax) {
            if (packed != null) return packed;
            return "proto3".equals(syntax) && packable();
        }
        /** Expected wire type for a single (unpacked) occurrence. */
        public int wireType(Schema schema) {
            if (map) return 2;
            return switch (typeName) {
                case "double", "fixed64", "sfixed64" -> 1;
                case "float", "fixed32", "sfixed32" -> 5;
                case "string", "bytes" -> 2;
                default -> schema.enums.containsKey(schema.resolve(typeName, this)) ? 0
                        : SCALARS.contains(typeName) ? 0 : 2;
            };
        }
        String scope; // full name of containing message, for type resolution
    }

    public static final class MessageDef {
        public String name, fullName;
        public final List<FieldDef> fields = new ArrayList<>();
        public final Map<Integer, FieldDef> byNumber = new LinkedHashMap<>();
        public final List<int[]> reservedRanges = new ArrayList<>();
        public final List<String> reservedNames = new ArrayList<>();
        public FieldDef fieldByJsonKey(String key) {
            for (FieldDef f : fields)
                if (f.name.equals(key) || f.jsonName.equals(key)) return f;
            return null;
        }
    }

    public static final class EnumDef {
        public String name, fullName;
        public final Map<String, Integer> values = new LinkedHashMap<>();
        public boolean allowAlias;
    }

    public record Issue(String code, String message, int line) {}

    /** Resolve a type reference written inside {@code from} to a full name, trying
     *  innermost scope first, then the package, then the name as written. */
    public String resolve(String typeName, FieldDef from) {
        if (typeName == null || SCALARS.contains(typeName)) return typeName;
        String t = typeName.startsWith(".") ? typeName.substring(1) : typeName;
        if (messages.containsKey(t) || enums.containsKey(t)) return t;
        String scope = from == null ? packageName : from.scope;
        while (scope != null && !scope.isEmpty()) {
            String candidate = scope + "." + t;
            if (messages.containsKey(candidate) || enums.containsKey(candidate)) return candidate;
            int dot = scope.lastIndexOf('.');
            scope = dot < 0 ? "" : scope.substring(0, dot);
        }
        return t; // unresolved; validate() reports it
    }

    public MessageDef message(String name) {
        MessageDef m = messages.get(name);
        if (m == null && !packageName.isEmpty()) m = messages.get(packageName + "." + name);
        if (m == null) {
            for (MessageDef candidate : messages.values())
                if (candidate.name.equals(name)) return candidate;
        }
        return m;
    }

    public List<Issue> validate() {
        List<Issue> issues = new ArrayList<>();
        for (MessageDef m : messages.values()) {
            Map<String, FieldDef> names = new LinkedHashMap<>();
            Map<String, FieldDef> jsonNames = new LinkedHashMap<>();
            for (FieldDef f : m.fields) {
                if (f.number < 1 || f.number > Wire.MAX_FIELD_NUMBER)
                    issues.add(new Issue("FIELD_NUMBER_RANGE",
                            m.fullName + "." + f.name + ": field number " + f.number
                                    + " outside 1.." + Wire.MAX_FIELD_NUMBER, f.line));
                if (f.number >= 19000 && f.number <= 19999)
                    issues.add(new Issue("FIELD_NUMBER_RESERVED_BAND",
                            m.fullName + "." + f.name + ": field numbers 19000-19999 are reserved"
                                    + " for the protobuf implementation", f.line));
                FieldDef clash = m.byNumber.get(f.number);
                if (clash != null && clash != f)
                    issues.add(new Issue("DUPLICATE_FIELD_NUMBER",
                            m.fullName + ": fields '" + clash.name + "' and '" + f.name
                                    + "' share number " + f.number, f.line));
                if (names.putIfAbsent(f.name, f) != null)
                    issues.add(new Issue("DUPLICATE_FIELD_NAME",
                            m.fullName + ": duplicate field name '" + f.name + "'", f.line));
                if (jsonNames.putIfAbsent(f.jsonName, f) != null)
                    issues.add(new Issue("DUPLICATE_JSON_NAME",
                            m.fullName + ": duplicate json_name '" + f.jsonName + "'", f.line));
                for (int[] range : m.reservedRanges)
                    if (f.number >= range[0] && f.number <= range[1])
                        issues.add(new Issue("FIELD_IN_RESERVED_RANGE",
                                m.fullName + "." + f.name + ": number " + f.number
                                        + " is in reserved range " + range[0] + " to " + range[1], f.line));
                if (m.reservedNames.contains(f.name))
                    issues.add(new Issue("FIELD_NAME_RESERVED",
                            m.fullName + "." + f.name + ": name is reserved", f.line));
                if (f.map) {
                    if (!MAP_KEY_TYPES.contains(f.mapKeyType))
                        issues.add(new Issue("BAD_MAP_KEY_TYPE",
                                m.fullName + "." + f.name + ": map key type '" + f.mapKeyType
                                        + "' is not allowed", f.line));
                    checkType(issues, m, f, f.mapValueType);
                } else {
                    checkType(issues, m, f, f.typeName);
                }
                if ("proto3".equals(syntax) && f.required)
                    issues.add(new Issue("REQUIRED_IN_PROTO3",
                            m.fullName + "." + f.name + ": 'required' is not allowed in proto3", f.line));
                if (f.oneof != null && f.repeated)
                    issues.add(new Issue("REPEATED_IN_ONEOF",
                            m.fullName + "." + f.name + ": oneof fields cannot be repeated", f.line));
            }
        }
        for (EnumDef e : enums.values()) {
            if ("proto3".equals(syntax) && !e.values.isEmpty()
                    && e.values.values().iterator().next() != 0)
                issues.add(new Issue("ENUM_FIRST_VALUE_NOT_ZERO",
                        e.fullName + ": first enum value must be zero in proto3", 0));
            if (!e.allowAlias) {
                Map<Integer, String> seen = new LinkedHashMap<>();
                for (Map.Entry<String, Integer> v : e.values.entrySet()) {
                    String prev = seen.putIfAbsent(v.getValue(), v.getKey());
                    if (prev != null)
                        issues.add(new Issue("DUPLICATE_ENUM_NUMBER",
                                e.fullName + ": '" + prev + "' and '" + v.getKey() + "' share number "
                                        + v.getValue() + " (set option allow_alias = true to permit)", 0));
                }
            }
        }
        return issues;
    }

    private void checkType(List<Issue> issues, MessageDef m, FieldDef f, String type) {
        if (SCALARS.contains(type)) return;
        String resolved = resolve(type, f);
        if (!messages.containsKey(resolved) && !enums.containsKey(resolved))
            issues.add(new Issue("UNRESOLVED_TYPE",
                    m.fullName + "." + f.name + ": type '" + type + "' is not defined"
                            + (imports.isEmpty() ? "" : " (imports are not loaded)"), f.line));
    }

    /** Default JSON name: snake_case -> camelCase, per the proto JSON mapping spec. */
    public static String defaultJsonName(String fieldName) {
        StringBuilder sb = new StringBuilder();
        boolean upperNext = false;
        for (char c : fieldName.toCharArray()) {
            if (c == '_') { upperNext = true; continue; }
            sb.append(upperNext ? Character.toUpperCase(c) : c);
            upperNext = false;
        }
        return sb.toString();
    }

    // ---------- parser ----------

    private record Token(String text, int line, boolean string) {}

    public static Schema parse(String source) {
        return new Parser(tokenize(source)).parseFile();
    }

    private static List<Token> tokenize(String src) {
        List<Token> out = new ArrayList<>();
        int i = 0, line = 1, n = src.length();
        while (i < n) {
            char c = src.charAt(i);
            if (c == '\n') { line++; i++; continue; }
            if (Character.isWhitespace(c)) { i++; continue; }
            if (c == '/' && i + 1 < n && src.charAt(i + 1) == '/') {
                while (i < n && src.charAt(i) != '\n') i++;
                continue;
            }
            if (c == '/' && i + 1 < n && src.charAt(i + 1) == '*') {
                i += 2;
                while (i + 1 < n && !(src.charAt(i) == '*' && src.charAt(i + 1) == '/')) {
                    if (src.charAt(i) == '\n') line++;
                    i++;
                }
                i = Math.min(n, i + 2);
                continue;
            }
            if (c == '"' || c == '\'') {
                char quote = c;
                StringBuilder sb = new StringBuilder();
                i++;
                while (i < n && src.charAt(i) != quote) {
                    if (src.charAt(i) == '\\' && i + 1 < n) {
                        char e = src.charAt(i + 1);
                        sb.append(switch (e) {
                            case 'n' -> '\n'; case 't' -> '\t'; case 'r' -> '\r';
                            default -> e;
                        });
                        i += 2;
                    } else sb.append(src.charAt(i++));
                }
                i++; // closing quote
                out.add(new Token(sb.toString(), line, true));
                continue;
            }
            if (Character.isLetter(c) || c == '_') {
                int start = i;
                while (i < n && (Character.isLetterOrDigit(src.charAt(i)) || src.charAt(i) == '_')) i++;
                out.add(new Token(src.substring(start, i), line, false));
                continue;
            }
            if (Character.isDigit(c)) {
                int start = i;
                while (i < n && (Character.isLetterOrDigit(src.charAt(i)) || src.charAt(i) == '.')) i++;
                out.add(new Token(src.substring(start, i), line, false));
                continue;
            }
            out.add(new Token(String.valueOf(c), line, false));
            i++;
        }
        return out;
    }

    private static final class Parser {
        private final List<Token> tokens;
        private int pos;
        private final Schema schema = new Schema();
        Parser(List<Token> tokens) { this.tokens = tokens; }

        private boolean eof() { return pos >= tokens.size(); }
        private Token peek() { return eof() ? new Token("", -1, false) : tokens.get(pos); }
        private Token next() { return tokens.get(pos++); }
        private boolean accept(String text) {
            if (!eof() && peek().text().equals(text) && !peek().string()) { pos++; return true; }
            return false;
        }
        private void expect(String text) {
            if (!accept(text))
                throw new IllegalArgumentException("expected '" + text + "' but found '"
                        + peek().text() + "' (line " + peek().line() + ")");
        }
        private String ident() {
            Token t = next();
            if (t.string()) throw new IllegalArgumentException(
                    "expected identifier, found string (line " + t.line() + ")");
            return t.text();
        }
        /** Dotted type/package name, optionally leading-dot qualified. */
        private String dottedName() {
            StringBuilder sb = new StringBuilder();
            if (accept(".")) sb.append('.');
            sb.append(ident());
            while (accept(".")) sb.append('.').append(ident());
            return sb.toString();
        }
        private int intLiteral() {
            boolean negative = accept("-");
            String text = next().text();
            int value = text.startsWith("0x") || text.startsWith("0X")
                    ? Integer.parseInt(text.substring(2), 16) : Integer.parseInt(text);
            return negative ? -value : value;
        }
        private void skipToSemicolon() {
            int depth = 0;
            while (!eof()) {
                String t = next().text();
                if (t.equals("{") || t.equals("[") || t.equals("(")) depth++;
                else if (t.equals("}") || t.equals("]") || t.equals(")")) depth--;
                else if (t.equals(";") && depth == 0) return;
            }
        }
        private void skipBlock() { // assumes '{' already consumed
            int depth = 1;
            while (!eof() && depth > 0) {
                String t = next().text();
                if (t.equals("{")) depth++;
                else if (t.equals("}")) depth--;
            }
        }

        Schema parseFile() {
            while (!eof()) {
                if (accept(";")) continue;
                String kw = peek().text();
                switch (kw) {
                    case "syntax" -> { next(); expect("="); schema.syntax = next().text(); expect(";"); }
                    case "package" -> { next(); schema.packageName = dottedName(); expect(";"); }
                    case "import" -> {
                        next();
                        accept("public"); accept("weak");
                        schema.imports.add(next().text());
                        expect(";");
                    }
                    case "option" -> skipToSemicolon();
                    case "message" -> parseMessage(schema.packageName);
                    case "enum" -> parseEnum(schema.packageName);
                    case "service", "extend" -> { next(); ident(); expect("{"); skipBlock(); }
                    default -> throw new IllegalArgumentException(
                            "unexpected '" + kw + "' at top level (line " + peek().line() + ")");
                }
            }
            return schema;
        }

        private String qualify(String scope, String name) {
            return scope == null || scope.isEmpty() ? name : scope + "." + name;
        }

        private void parseMessage(String scope) {
            next(); // message
            MessageDef m = new MessageDef();
            m.name = ident();
            m.fullName = qualify(scope, m.name);
            schema.messages.put(m.fullName, m);
            expect("{");
            while (!accept("}")) {
                if (eof()) throw new IllegalArgumentException("unterminated message " + m.fullName);
                if (accept(";")) continue;
                switch (peek().text()) {
                    case "message" -> parseMessage(m.fullName);
                    case "enum" -> parseEnum(m.fullName);
                    case "option", "extensions" -> skipToSemicolon();
                    case "reserved" -> parseReserved(m);
                    case "oneof" -> parseOneof(m);
                    case "extend" -> { next(); dottedName(); expect("{"); skipBlock(); }
                    case "map" -> m.fields.add(parseMapField(m));
                    default -> m.fields.add(parseField(m, null));
                }
            }
            for (FieldDef f : m.fields) m.byNumber.putIfAbsent(f.number, f);
        }

        private void parseReserved(MessageDef m) {
            next(); // reserved
            if (peek().string()) {
                while (true) {
                    m.reservedNames.add(next().text());
                    if (!accept(",")) break;
                }
            } else {
                while (true) {
                    int from = intLiteral();
                    int to = from;
                    if (accept("to")) {
                        if (peek().text().equals("max")) { next(); to = Wire.MAX_FIELD_NUMBER; }
                        else to = intLiteral();
                    }
                    m.reservedRanges.add(new int[]{from, to});
                    if (!accept(",")) break;
                }
            }
            expect(";");
        }

        private void parseOneof(MessageDef m) {
            next(); // oneof
            String name = ident();
            expect("{");
            while (!accept("}")) {
                if (accept(";")) continue;
                if (peek().text().equals("option")) { skipToSemicolon(); continue; }
                m.fields.add(parseField(m, name));
            }
        }

        private FieldDef parseMapField(MessageDef m) {
            int line = peek().line();
            next(); // map
            expect("<");
            String key = dottedName();
            expect(",");
            String value = dottedName();
            expect(">");
            FieldDef f = new FieldDef();
            f.map = true;
            f.mapKeyType = key;
            f.mapValueType = value;
            f.typeName = "map<" + key + ", " + value + ">";
            f.name = ident();
            expect("=");
            f.number = intLiteral();
            f.line = line;
            f.scope = m.fullName;
            parseFieldOptions(f);
            expect(";");
            f.jsonName = f.jsonName == null ? defaultJsonName(f.name) : f.jsonName;
            return f;
        }

        private FieldDef parseField(MessageDef m, String oneof) {
            FieldDef f = new FieldDef();
            f.line = peek().line();
            f.scope = m.fullName;
            f.oneof = oneof;
            if (accept("repeated")) f.repeated = true;
            else if (accept("optional")) f.optional = true;
            else if (accept("required")) f.required = true;
            if (peek().text().equals("map")) { // map inside oneof is illegal; still parse to report
                FieldDef map = parseMapField(m);
                map.oneof = oneof;
                map.repeated = f.repeated;
                return map;
            }
            f.typeName = dottedName();
            f.name = ident();
            expect("=");
            f.number = intLiteral();
            parseFieldOptions(f);
            expect(";");
            if (f.jsonName == null) f.jsonName = defaultJsonName(f.name);
            return f;
        }

        /** [packed = true, json_name = "x", deprecated = true, (custom) = {...}] */
        private void parseFieldOptions(FieldDef f) {
            if (!accept("[")) return;
            while (!accept("]")) {
                String opt = dottedName();
                expect("=");
                if (opt.equals("json_name")) f.jsonName = next().text();
                else if (opt.equals("packed")) f.packed = Boolean.parseBoolean(next().text());
                else skipOptionValue();
                accept(",");
            }
        }

        private void skipOptionValue() {
            if (accept("{")) { skipBlock(); return; }
            if (accept("[")) {
                int depth = 1;
                while (!eof() && depth > 0) {
                    String t = next().text();
                    if (t.equals("[")) depth++;
                    else if (t.equals("]")) depth--;
                }
                return;
            }
            accept("-");
            next(); // literal
        }

        private void parseEnum(String scope) {
            next(); // enum
            EnumDef e = new EnumDef();
            e.name = ident();
            e.fullName = qualify(scope, e.name);
            schema.enums.put(e.fullName, e);
            expect("{");
            while (!accept("}")) {
                if (eof()) throw new IllegalArgumentException("unterminated enum " + e.fullName);
                if (accept(";")) continue;
                if (peek().text().equals("option")) {
                    // capture allow_alias, skip the rest
                    List<Token> lookahead = tokens.subList(pos, Math.min(tokens.size(), pos + 5));
                    if (lookahead.stream().anyMatch(t -> t.text().equals("allow_alias"))
                            && lookahead.stream().anyMatch(t -> t.text().equals("true")))
                        e.allowAlias = true;
                    skipToSemicolon();
                    continue;
                }
                if (peek().text().equals("reserved")) { skipToSemicolon(); continue; }
                String name = ident();
                expect("=");
                int number = intLiteral();
                if (accept("[")) { // value options
                    int depth = 1;
                    while (!eof() && depth > 0) {
                        String t = next().text();
                        if (t.equals("[")) depth++;
                        else if (t.equals("]")) depth--;
                    }
                }
                expect(";");
                e.values.put(name, number);
            }
        }
    }
}
