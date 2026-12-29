# ProtoForge — Protocol Buffers Schema Parser & Dynamic Wire Codec CLI

A zero-dependency Java 17 tool that parses `.proto` schemas and encodes/decodes
Protocol Buffers messages dynamically — no `protoc`, no generated code. Point it at a
schema and a binary payload and get JSON back; feed it JSON and get wire bytes. It also
dumps unknown wire bytes field-by-field and validates schemas the way `protoc` does
before code generation.

## Why

Protobuf's wire format is simple — a varint tag, then a payload shaped by the wire
type — but the details are where real systems break: a negative `int32` sign-extends
to a 10-byte varint while `sint32` ZigZag-encodes to one byte, proto3 silently omits
default values unless a field is `optional`, repeated numeric fields may arrive packed
or unpacked regardless of what the schema declares, singular embedded messages merge
instead of replacing, and field numbers 19000–19999 are reserved for the
implementation itself. ProtoForge makes each of those rules explicit, with byte-offset
errors instead of silent misreads, so a payload can be inspected or repaired without
regenerating code.

## Features

- **`.proto` parser** — proto2/proto3, packages, nested messages and enums, `map<k, v>`
  fields, `oneof`, `reserved` ranges and names, `packed` / `json_name` field options,
  `allow_alias` enums, imports recorded (not loaded).
- **Schema validation (`check`)** — field-number range and the reserved 19000–19999
  band, duplicate numbers/names/`json_name`s, fields inside reserved ranges, illegal
  map key types, unresolved type references, `required` in proto3, repeated fields in
  a `oneof`, proto3 enum first-value-zero and duplicate enum numbers. Stable issue
  codes, `--json` output, CI-friendly exit codes.
- **Dynamic decode/encode** — full scalar coverage (`int32/64`, `uint32/64`,
  `sint32/64` ZigZag, `fixed/sfixed`, `float/double`, `bool`, `string`, `bytes`),
  enums by name (unknown values stay numeric), packed and unpacked repeated fields,
  maps, oneofs (last-one-wins on decode, conflict rejected on encode), singular
  message merging, and scope-aware type resolution for nested types.
- **Proto3 JSON mapping** — 64-bit integers as strings, `bytes` as base64, camelCase
  `json_name`s, default-value omission with `optional` presence preserved, range
  checks on encode (`int32` overflow and negative `uint32` are errors, not wraps).
- **Unknown-field preservation** — fields the schema does not know are kept verbatim
  under `_unknown` and re-emitted on encode, so round-tripping a newer payload
  through an older schema never drops data.
- **Schemaless `wire` dump** — every field with offset, number, wire type and decoded
  varint/ZigZag/fixed/float interpretations, for payloads whose schema is lost.
- **Strict wire reader** — truncated varints, >10-byte or overflowing varints, field
  number 0, invalid wire types 6/7, deprecated groups (3/4), over-long
  length-delimited fields, wrong wire type for a known field, and invalid UTF-8 in
  `string` fields are all rejected with the byte offset.

## Usage

```bash
./build.sh                     # compile + jar (JDK 17+)
java -jar out/protoforge.jar demo
java -jar out/protoforge.jar check examples/addressbook.proto
java -jar out/protoforge.jar schema examples/addressbook.proto
java -jar out/protoforge.jar encode --schema examples/addressbook.proto \
    --message tutorial.Person examples/person.json -o person.bin
java -jar out/protoforge.jar decode --schema examples/addressbook.proto \
    --message tutorial.Person person.bin
java -jar out/protoforge.jar wire person.bin
```

`encode` prints hex unless `-o` is given. Input files may be `-` for stdin.
Exit codes: `0` ok, `1` validation/format error, `2` usage error.

## Design decisions

- **JSON tree as the dynamic representation.** Decoded messages are ordered
  `Map`/`List` trees in proto3 JSON-mapping shape, so the same value prints, diffs
  and re-encodes without a second model. The cost is a small hand-rolled JSON
  reader/writer — kept deliberately minimal, with `BigInteger` for integers that
  overflow `long`.
- **Imports are recorded, not loaded.** Resolving imports needs search paths and
  well-known types; pretending otherwise would guess. A type only an import could
  provide is reported as `UNRESOLVED_TYPE` with a note, and everything defined in
  the file itself works fully.
- **Deterministic encode order.** Fields are emitted in field-number order and
  unknown fields last, so encoded output is byte-stable for a given input (map
  entry order follows the input JSON, as in the reference implementation).

## Verification

26 JUnit tests, including the canonical vectors from the protobuf encoding guide
(`Test1{a:150}` → `08 96 01`, packed repeated `22 06 03 8e02 9ea705`, embedded
message `1a 03 08 96 01`). Interop was verified in both directions against the
reference Protocol Buffers Python runtime (7.37.1): ProtoForge's encoding of
`examples/person.json` parses identically in the reference implementation, and the
reference encoding decodes identically here — byte-identical modulo map entry order.

## Tests

```bash
./build.sh test    # downloads the JUnit console jar on first run
```

## Tech stack

Java 17, zero runtime dependencies. JUnit 5 for tests only.

## License

MIT — see [LICENSE](LICENSE).
