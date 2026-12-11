# ADR 0008: Wire serde (JSON, form and scalar codecs)

- Status: proposed (awaiting the user's review)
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
durations, whether seconds/milliseconds are integers or decimals, or how JSON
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
| .NET | `Convert.ToBase64String` | unpadded; read converts `-_` to `+/` and pads, so both alphabets are accepted | `XmlConvert.ToString(TimeSpan)`, with a day component (`P1DT2H`) | not in `Azure.Core`; chosen by the emitter |
| Java | not checked | `Base64Url` ([Base64Url.java][java-b64url]): unpadded | `durationToStringWithDays`: day component, **milliseconds only** (sub-millisecond precision is dropped) | not in `azure-core`; chosen by the emitter |
| Python | `b64encode`; read `b64decode` (padding required) | unpadded; read pads and converts `-_` to `+/`, so both alphabets are accepted | `isodate.duration_isoformat` (generated) or `_timedelta_as_isostr` (`azure-core`): day component, microseconds | separate `_int` and `_float` serializers chosen from the TypeSpec wire type; read with `float(attr)` |
| JS | `encodeByteArray`; read `decodeString` | unpadded (`trimEnd("=")`); read converts `-_` to `+/`, so both alphabets are accepted | passed through as a string | not in `core-client`; chosen by the emitter |
| Go ([exported.go][go-b64]) | `StdEncoding` (padding required) | `RawURLEncoding` (unpadded) | no codec in `azcore/runtime/datetime` | not in `azcore`; chosen by the emitter |
| Rust | not checked | not checked | no ISO 8601 duration codec in `typespec_client_core::time` | not checked |

Common to every SDK: RFC 3339 output is UTC (or the value's own offset) and
valid RFC 3339; unix timestamps are whole seconds, floored; RFC 7231 output is
IMF-fixdate in GMT; base64url output is unpadded. Where the numeric
duration type is visible (Python), the emitter picks an integer or float
serializer from the TypeSpec wire type. The SDKs disagree on fraction digits (0 to 9, fixed 3 or 7), on whether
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

## Decision

Namespaces live under `cloazure.core.serde.*` (architecture section 4.6's
"`cloazure.core.serde` owns wire codecs"):

- `scalar` (`.cljc`): `encode-*`/`decode-*` per encoding, `codecs` keyed by
  descriptor `[kind encoding]` tokens, `codec`, and `wire-string`.
- `json` (`.clj`, jsonista): `encode`, `encode-string`, `decode`.
- `form` (`.cljc`): `encode`, `decode`.
- `body` (`.clj`): reads any ADR 0002 body (`byte[]`, `String`,
  `InputStream`, `(fn [] InputStream)`, nil).

The `.cljc` files keep their JVM interop in one `#?(:clj ...)` branch, as
`cancel.cljc` does; they are pure interop today, so a babashka port only
needs that branch (`java.time`, `java.util.Base64` and `java.net.URLEncoder`
are available in babashka). JSON stays `.clj` because jsonista is JVM-only.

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
4. **`unix-timestamp`** writes whole seconds as a Long, floored, like every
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
7. **`seconds` and `milliseconds`** write a Long when the value is whole and
   an exact BigDecimal otherwise (`1.5`, `1500`, `0.0015`). Reading accepts any
   JSON number or numeric string and rounds half-even to the nanosecond.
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

## Open questions for review

- **Integer or decimal `seconds`/`milliseconds`.** TypeSpec's
  `@encode(DurationKnownEncoding.seconds, int32)` versus `float64` decides the
  wire type in every other SDK, but descriptor v1 TypeRefs carry only the
  encoding. Writing a Long for whole values and a decimal otherwise matches the
  fixture and is valid for float wire types; an `int32` service would receive
  `1.5` if a caller passed a fractional duration. Adding the wire numeric type
  to the descriptor (for example `"wire-type": "int32"`) is a possible
  descriptor change, not made here.
- **Lenient decoding.** Accepting a missing RFC 3339 offset, fractional unix
  timestamps and both base64 alphabets favours reading what services actually
  send over rejecting it.
- **Sorted JSON keys** cost a sort per map on write; this was chosen for
  deterministic bytes over insertion order.

## Consequences

- W3.4 builds model encoding and decoding on `scalar/codec` and
  `json/decode` with `{:bigdecimals? true}`.
- The client (W3.x) serializes path, query and header values with the scalar
  encoders and `scalar/wire-string`.
- The `codec-edge-cases` fixture's scalar values are checked against these
  codecs in `cloazure.core.serde.scalar-test`.
