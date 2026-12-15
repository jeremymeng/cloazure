# ADR 0008: Wire serde (JSON, form and scalar codecs)

- Status: accepted (reviewed by the user on 2026-12-11, after a cross-SDK
  review; see "Review outcome")
- Date: 2026-12-11
- Sources: [W1.6](https://github.com/jeremymeng/cloazure/issues/19),
  [architecture section 4.6](../architecture.md),
  [descriptor spec sections 8, 10 and 11](../descriptor-spec.md),
  [ADR 0002](0002-core-contracts.md), [ADR 0003](0003-descriptor-v1.md)

## Context

W1.6 asks for jsonista JSON with string keys, form encoding, and scalar codecs
for every descriptor TypeRef encoding: `rfc3339`, `rfc7231` and
`unix-timestamp` datetimes; `base64` and `base64url` bytes; `iso8601`,
`seconds` and `milliseconds` durations. Each codec needs round-trip property
tests (test.check).

ADR 0003 already fixes some of the contract: base64url encoders write the
URL-safe alphabet without padding and decoders accept padded or unpadded input;
standard base64 keeps padding; RFC 7231 values are IMF-fixdate in GMT. The
`codec-edge-cases` fixture adds golden values: `createdAt`
`"2024-01-02T03:04:05Z"`, `httpDate` `"Tue, 02 Jan 2024 03:04:05 GMT"`,
`epoch` `1704164645` (a JSON number, and `"1704164645"` in a query),
`seconds` `1.5`, `milliseconds` `1500`, `isoDuration` `"PT1.5S"`, `base64`
`"+/8="`, `base64url` `"-_8"`, and compact JSON bodies with sorted keys.

The work item doesn't say how much RFC 3339 precision to write, which offsets
to accept, how to round unix timestamps, how to write long ISO 8601
durations, whether seconds/milliseconds are integers or decimals (descriptor
v1 TypeRefs carried only the encoding, not TypeSpec's numeric wire type), or
how JSON
numbers are read. The other Azure SDKs were compared before deciding.

## Cross-SDK comparison

### Datetimes

| SDK | `rfc3339` write | `rfc3339` read | `rfc7231` | `unix-timestamp` |
|---|---|---|---|---|
| .NET `Azure.Core` ([TypeFormatters.cs][net-tf]) | converted to UTC, always 7 fraction digits, `Z` (`yyyy-MM-ddTHH:mm:ss.fffffffZ`) | `DateTimeOffset.Parse` with `AssumeUniversal`: any offset; no offset is UTC | `"r"` format (IMF-fixdate, GMT) | `ToUnixTimeSeconds()` (whole seconds, floored); read with `long.Parse`, so integers only |
| Java `azure-core` ([CoreUtils.java][java-core], [DateTimeRfc1123.java][java-1123], generated [KeyValue.java][java-kv], [SecretAttributes.java][java-sa]) | `DateTimeFormatter.ISO_OFFSET_DATE_TIME`: keeps the value's offset, minimal fraction digits | `parseBestOffsetDateTime`: any offset; no offset is UTC | write: IMF-fixdate at UTC; read: fast path for IMF-fixdate, else `RFC_1123_DATE_TIME` | `toEpochSecond()` (floored); read `Instant.ofEpochSecond(long)` |
| Python generated `serialization.py` ([serialization.py][py-ser]); `azure-core` ([serialization.py][py-core]) | converted to UTC, `Z`; generated serializer writes 3 to 6 fraction digits, `azure-core` `isoformat()` 0 or 6 | uppercases input, so `t`/`z` are accepted; fraction truncated to 6 digits; no offset gives a naive datetime | write: IMF-fixdate; read: `email.utils.parsedate_tz` (lenient) | `int(calendar.timegm(...))` (floored); read `int(attr)` |
| JS `core-client` ([serializer.ts][js-ser]) | `Date.toISOString()`: UTC, always 3 fraction digits, `Z` | `new Date(s)` | `toUTCString()`; read `new Date(s)` | `Math.floor(ms / 1000)`; read `new Date(n * 1000)`, so fractions are kept |
| Go `azcore` ([RFC3339.go][go-3339], [RFC7231.go][go-7231], [unix.go][go-unix]) | `time.RFC3339Nano`: keeps the offset, minimal fraction digits | any offset; `t` and a space separator are accepted; no offset is UTC ("Azure reports time in UTC but it doesn't include the 'Z' time zone suffix in some cases") | IMF-fixdate in a fixed `GMT` zone; read case-insensitively | `time.Unix()` (floored); read into an `int64`, so integers only |
| Rust `typespec_client_core` ([time/mod.rs][rust-time], [unix_time.rs][rust-unix]) | `time` crate `Rfc3339`: keeps the offset | strict RFC 3339 (an offset is required) | IMF-fixdate (`[weekday repr:short], [day] [month repr:short] [year] [hour]:[minute]:[second] GMT`) | `unix_timestamp()` as `i64`; read `i64` only |

### Bytes and durations

| SDK | `base64` | `base64url` | `iso8601` duration | `seconds` / `milliseconds` |
|---|---|---|---|---|
| .NET | `Convert.ToBase64String` | unpadded; read converts `-_` to `+/` and pads, so both alphabets are accepted | `XmlConvert.ToString(TimeSpan)`, with a day component (`P1DT2H`) | generator: integer wire types write `Convert.ToInt32(Math.Round(TotalSeconds))` (rounds half to even); float types write `TotalSeconds`/`TotalMilliseconds` ([MrwSerializationTypeDefinition.cs][net-mrw], [TypeFormattersDefinition.cs][net-fmt]) |
| Java | not checked | `Base64Url` ([Base64Url.java][java-b64url]): unpadded | `durationToStringWithDays`: day component, **milliseconds only** (sub-millisecond precision is dropped) | generator: integer wire types write `getSeconds()`/`toMillis()`, truncating the fraction ([LossiesImpl.java][java-lossy]) |
| Python | `b64encode`; read `b64decode` (padding required) | unpadded; read pads and converts `-_` to `+/`, so both alphabets are accepted | `isodate.duration_isoformat` (generated) or `_timedelta_as_isostr` (`azure-core`): day component, microseconds | `duration-seconds-int` is `int(seconds)` and `duration-milliseconds-int` is `int(seconds * 1000)`, truncating toward zero; float formats keep the value ([model_base.py.jinja2][py-mb]); read with `float(attr)` |
| JS | `encodeByteArray`; read `decodeString` | unpadded (`trimEnd("=")`); read converts `-_` to `+/`, so both alphabets are accepted | passed through as a string | not determined (chosen by the emitter) |
| Go ([exported.go][go-b64]) | `StdEncoding` (padding required) | `RawURLEncoding` (unpadded) | no codec in `azcore/runtime/datetime` | not determined (chosen by the emitter) |
| Rust | not checked | not checked | no ISO 8601 duration codec in `typespec_client_core::time` | not determined |

TypeSpec itself ([`validateEncodeData`][tsp-encode]) allows any `numeric`
wire type for `seconds` and `milliseconds` durations, but only `integer` types
for `unixTimestamp`. TCGC exposes the chosen type as a required `wireType` on
`SdkDurationType` and `SdkDateTimeType` ([interfaces.ts][tcgc-if],
[types.ts][tcgc-types]). Spector's [`encode/duration`][spector-dur] scenarios
cover `int32` and `float`/`float32`/`float64` seconds and milliseconds, and its
`lossy` scenarios send `36.25` seconds and `36250.25` milliseconds to `int32`
wire types, accepting `36` or `37` and `36250` or `36251`: emitters "may floor,
round, or ceil", but must send an integer ([mockapi.ts][spector-mock]).

Common to every SDK: RFC 3339 output is UTC (or the value's own offset) and
valid RFC 3339; unix timestamps are whole seconds, floored; RFC 7231 output is
IMF-fixdate in GMT; base64url output is unpadded. Every generator picks an
integer or float duration serializer from the TypeSpec wire type; for a
fractional value on an integer type, Java and Python truncate and .NET rounds.
The SDKs disagree on fraction digits (0 to 9, fixed 3 or 7), on whether
a missing offset is accepted, and on whether the decoders are strict.

[net-tf]: https://github.com/Azure/azure-sdk-for-net/blob/main/sdk/core/Azure.Core/src/Shared/TypeFormatters.cs
[java-core]: https://github.com/Azure/azure-sdk-for-java/blob/main/sdk/core/azure-core/src/main/java/com/azure/core/util/CoreUtils.java
[java-1123]: https://github.com/Azure/azure-sdk-for-java/blob/main/sdk/core/azure-core/src/main/java/com/azure/core/util/DateTimeRfc1123.java
[java-b64url]: https://github.com/Azure/azure-sdk-for-java/blob/main/sdk/core/azure-core/src/main/java/com/azure/core/util/Base64Url.java
[java-kv]: https://github.com/Azure/azure-sdk-for-java/blob/main/sdk/appconfiguration/azure-data-appconfiguration/src/main/java/com/azure/data/appconfiguration/implementation/models/KeyValue.java
[java-sa]: https://github.com/Azure/azure-sdk-for-java/blob/main/sdk/keyvault/azure-security-keyvault-secrets/src/main/java/com/azure/security/keyvault/secrets/implementation/models/SecretAttributes.java
[py-ser]: https://github.com/Azure/azure-sdk-for-python/blob/main/sdk/keyvault/azure-keyvault-secrets/azure/keyvault/secrets/_generated/_utils/serialization.py
[py-core]: https://github.com/Azure/azure-sdk-for-python/blob/main/sdk/core/azure-core/azure/core/serialization.py
[js-ser]: https://github.com/Azure/azure-sdk-for-js/blob/main/sdk/core/core-client/src/serializer.ts
[go-3339]: https://github.com/Azure/azure-sdk-for-go/blob/main/sdk/azcore/runtime/datetime/RFC3339.go
[go-7231]: https://github.com/Azure/azure-sdk-for-go/blob/main/sdk/azcore/runtime/datetime/RFC7231.go
[go-unix]: https://github.com/Azure/azure-sdk-for-go/blob/main/sdk/azcore/runtime/datetime/unix.go
[go-b64]: https://github.com/Azure/azure-sdk-for-go/blob/main/sdk/azcore/internal/exported/exported.go
[rust-time]: https://github.com/Azure/azure-sdk-for-rust/blob/main/sdk/core/typespec_client_core/src/time/mod.rs
[rust-unix]: https://github.com/Azure/azure-sdk-for-rust/blob/main/sdk/core/typespec_client_core/src/time/unix_time.rs
[net-mrw]: https://github.com/microsoft/typespec/blob/main/packages/http-client-csharp/generator/Microsoft.TypeSpec.Generator.ClientModel/src/Providers/MrwSerializationTypeDefinition.cs
[net-fmt]: https://github.com/microsoft/typespec/blob/main/packages/http-client-csharp/generator/Microsoft.TypeSpec.Generator.ClientModel/src/Providers/TypeFormattersDefinition.cs
[java-lossy]: https://github.com/microsoft/typespec/blob/main/packages/http-client-java/generator/http-client-generator-test/src/main/java/encode/duration/implementation/LossiesImpl.java
[py-mb]: https://github.com/microsoft/typespec/blob/main/packages/http-client-python/generator/pygen/codegen/templates/model_base.py.jinja2
[tsp-encode]: https://github.com/microsoft/typespec/blob/main/packages/compiler/src/lib/decorators.ts
[tcgc-if]: https://github.com/Azure/typespec-azure/blob/main/packages/typespec-client-generator-core/src/interfaces.ts
[tcgc-types]: https://github.com/Azure/typespec-azure/blob/main/packages/typespec-client-generator-core/src/types.ts
[spector-dur]: https://github.com/microsoft/typespec/blob/main/packages/http-specs/specs/encode/duration/main.tsp
[spector-mock]: https://github.com/microsoft/typespec/blob/main/packages/http-specs/specs/encode/duration/mockapi.ts

## Decision

Namespaces live under `cloazure.core.serde.*` (architecture section 4.6's
"`cloazure.core.serde` owns wire codecs"):

- `scalar` (`.clj`): `encode-*`/`decode-*` per encoding, `codecs` keyed by
  descriptor `[kind encoding wire-type]` tokens, `codec` (which also takes a
  TypeRef map), and `wire-string`.
- `json` (`.clj`, jsonista): `encode`, `encode-string`, `decode`.
- `form` (`.clj`): `encode`, `decode`.
- `body` (`.clj`): reads any ADR 0002 body (`byte[]`, `String`,
  `InputStream`, `(fn [] InputStream)`, nil).

All four are `.clj`: `scalar` and `form` were first written as `.cljc` with
every form inside one `#?(:clj ...)` branch, which made no portable code
available, so they were renamed (architecture §12). Their `java.time`,
`java.util.Base64` and `java.net.URLEncoder` interop is available in
Babashka, so a later port can return them to `.cljc`; JSON stays `.clj`
because jsonista is JVM-only.

### Scalars

1. **Encoders are strict and canonical; decoders are lenient.** Encoders
   reject values of the wrong type with `:cognitect.anomalies/incorrect`.
   Decoders reject malformed wire values with `:cognitect.anomalies/fault`.
   Decoders also accept numeric strings, because headers and query values are
   strings; `wire-string` formats any encoded value for those places
   (BigDecimals without exponent notation).
2. **`rfc3339`** writes UTC with `Z`, using `DateTimeFormatter/ISO_INSTANT`:
   no fraction when it is zero, otherwise 3, 6 or 9 digits (`.500Z`). It
   round-trips `Instant` exactly, which the fixed 3 (JS) or 7 (.NET) digits
   would not, and it is the JDK's canonical form. Years outside 0000 to 9999
   are rejected, since RFC 3339 has four-digit years. Reading accepts any
   offset, lowercase `t`/`z` (Python, Go), a space separator (Go), a missing
   offset as UTC (.NET, Java, Go), and truncates fraction digits beyond 9
   (Python and .NET also truncate).
3. **`rfc7231`** writes IMF-fixdate in GMT with two-digit days, dropping
   fractional seconds. Reading uses `DateTimeFormatter/RFC_1123_DATE_TIME`
   (case insensitive, optional day name, one- or two-digit day, `GMT` or a
   numeric offset), as Java does. The obsolete RFC 850 and asctime forms are not
   accepted; no SDK except Python's lenient `parsedate_tz` reads them.
4. **`unix-timestamp`** (always `wire-type` `integer`) writes whole seconds
   as a Long, floored, like every
   SDK. Reading accepts any JSON number or numeric string and keeps fractional
   seconds to the nanosecond, as JS does, rather than rejecting them (.NET, Go,
   Rust) or truncating them (Python).
5. **`base64`** writes the standard alphabet with padding. Reading accepts
   missing padding (as `java.util.Base64` does) and rejects the URL-safe
   alphabet. **`base64url`** follows ADR 0003; reading also accepts the
   standard `+` and `/`, as .NET, Python and JS do.
6. **`iso8601` durations** write a day component for 24 hours or more
   (`P1DT2H3M4.5S`), like .NET, Java and Python, with nanosecond precision and
   no trailing zeros. Zero is `PT0S`; negative values get a leading `-`
   (`-PT1S`), as Java writes. Reading uses `Duration/parse`: days, hours,
   minutes and fractional seconds, case insensitive. Years, months and weeks
   are rejected because they have no fixed length.
7. **`seconds` and `milliseconds`** follow the descriptor's required
   `wire-type` (decision 15). `float` writes a Long when the value is whole and
   an exact BigDecimal otherwise (`1.5`, `1500`, `0.0015`). `integer` writes a
   whole number, truncating any fraction toward zero (`PT36.25S` is `36`,
   `-PT36.75S` is `-36`), as Java and Python do. .NET rounds half to even
   instead; Spector's `lossy` scenarios accept either. Rejecting fractions was
   ruled out because those scenarios require an integer to be sent, and
   truncation matches how `unix-timestamp` already drops sub-second precision.
   Reading accepts any JSON number or numeric string, for either wire type,
   and rounds half-even to the nanosecond.
8. **`date`** and **`time`** (no encoding token) use ISO 8601
   (`ISO_LOCAL_DATE`, `ISO_LOCAL_TIME`; seconds always written, fraction only
   when non-zero).

### JSON

9. **String keys, not converted.** Reading gives maps with string keys and
   vectors; key mapping is the descriptor codec's job (W3.4).
10. **Writing sorts object keys and is compact.** Output is deterministic, so
    the descriptor fixture bodies (sorted, compact) match byte for byte and
    recordings are stable. Generated SDK models write properties in declaration
    order instead; JSON object order carries no meaning for services. BigDecimals are written without exponent
    notation (`WRITE_BIGDECIMAL_AS_PLAIN`).
11. **Numbers.** Integers read as Long, or BigInteger when larger.
    Floating-point numbers read as Double by default; `{:bigdecimals? true}`
    reads them exactly as BigDecimal. W3.4 should use that option so `decimal`
    values and `seconds`/`milliseconds` durations are exact (double-to-decimal
    conversion is lossless for `float32`/`float64`).
12. **Empty bodies and errors.** A nil, empty or whitespace-only body reads as
    nil. Malformed JSON and trailing content throw
    `:cognitect.anomalies/fault`. Streams are closed after reading, including
    on error. Parsing Azure error bodies is W1.5's job, not this layer's.

### Form

13. **`application/x-www-form-urlencoded`** follows the WHATWG serializer
    through `java.net.URLEncoder` (UTF-8, space as `+`), like
    `FormUrlEncodedContent`, `urlencode`, `URLSearchParams` and
    `url.Values.Encode`. Maps are written in sorted key order (as Go's
    `url.Values.Encode` does), `[key value]` sequences in their own order.
    Sequential values repeat the key; nil values are omitted. Reading gives
    string values, or a vector for a repeated key.

### Dependencies

14. `metosin/jsonista` was already a core dependency (architecture section 3).
    `org.clojure/test.check` 1.1.1 is added to the root `:test` and `:dev`
    aliases only; it is not a runtime dependency of any module.

### Descriptor wire type

15. **Numeric TypeRefs carry a required `wire-type`** (descriptor spec §8,
    amending ADR 0003). `duration` with `seconds`/`milliseconds` takes
    `integer` or `float`; `datetime` with `unix-timestamp` takes only
    `integer`, because TypeSpec allows nothing else; no other TypeRef has it.
    It is the number family of the TCGC `wireType`, not its exact scalar
    (`int32`, `float64`, ...), because the codec only needs to know whether a
    fraction may be sent; the emitter maps integer scalars (`int*`, `uint*`,
    `safeint`, `integer`) to `integer` and the rest (`float*`, `decimal*`,
    `numeric`) to `float`. It is **required**, not optional with a default:
    TCGC always has `wireType`, and a default would be exactly the guess this
    field removes. v1 is pre-release, so section 1's rule allows the change
    with the schema, docs and fixtures updated together. `scalar/codec`
    returns nil for a numeric encoding without a `wire-type`.

## Review outcome (2026-12-11)

1. Integer or decimal `seconds`/`milliseconds`: changed. The descriptor now
   carries `wire-type` (decision 15) instead of the codec writing a decimal
   whenever the value has a fraction, and integer wire types truncate
   (decision 7). The user approved changing the descriptor schema, spec,
   fixtures, ADR 0003 and `docs/plan.md` (W3.1) in this PR.
2. Lenient decoding (a missing RFC 3339 offset read as UTC, fractional unix
   timestamps, both base64url alphabets): accepted.
3. Sorted JSON keys: accepted.
4. RFC 3339 output in UTC with `Z` and 0, 3, 6 or 9 fraction digits: accepted.
5. ISO 8601 durations with a day component: accepted.

## Consequences

- W3.1 maps the TCGC `wireType` of duration and datetime types to
  `wire-type` (`docs/plan.md`).
- W3.4 builds model encoding and decoding on `scalar/codec`, passing each
  TypeRef map, and `json/decode` with `{:bigdecimals? true}`.
- The client (W3.x) serializes path, query and header values with the scalar
  encoders and `scalar/wire-string`.
- The `codec-edge-cases` fixture's scalar values are checked against these
  codecs in `cloazure.core.serde.scalar-test`.
