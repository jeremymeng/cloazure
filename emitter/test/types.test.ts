import { describe, expect, it } from "vitest";
import type { EnumType, ModelType, Param, TypeRef } from "../src/descriptor.js";
import { emitValid } from "./helpers.js";

const program = `
@service namespace T;

@discriminator("kind")
model Pet { kind: string; displayName: string; }
model Cat extends Pet { kind: "cat"; livesLeft: int32; }
model Dog extends Pet { kind: "dog"; }

enum Color { Red: "red", DarkBlue: "dark-blue" }
union Size { string, Small: "small", Large: "large" }
enum Level { Low: 1, High: 2 }

/** Scalar coverage. */
model Scalars {
  i8: int8; i16: int16; i32: int32; u8: uint8; u16: uint16;
  i64: int64; u32: uint32; u64: uint64; itg: integer; si: safeint;
  f: float; f32: float32; f64: float64; num: numeric; dc: decimal; dc128: decimal128;
  b: boolean; s: string; u: url; id: Azure.Core.uuid; tag: eTag; arm: Azure.Core.armResourceIdentifier;
  by: bytes; @encode("base64url") byu: bytes;
  dt: utcDateTime; @encode("rfc7231") http: utcDateTime; @encode("unixTimestamp", int64) epoch: utcDateTime; odt: offsetDateTime;
  dur: duration; @encode("seconds", int32) secs: duration; @encode("milliseconds", float64) ms: duration;
  @encode("seconds", decimal) decSecs: duration; @encode("milliseconds", uint64) bigMs: duration;
  pd: plainDate; pt: plainTime; unk: unknown;
  arr: string[]; dict: Record<int32>; nul: string | null; un: string | int32; lit: "fixed"; flag: true;
  color: Color; size: Size; level: Level; pet: Pet; self?: Scalars;
}

model Extra { name: string; ...Record<string>; }

@route("/scalars") op scalars(): Scalars;
@route("/extra") op extra(): Extra;
@route("/pet") op pet(): Pet;

model Keyed { @path id: string; @header("ETag") etag?: string; name: string; }
@route("/keyed/{id}") op keyed(@path id: string): Keyed;
`;

describe("types (descriptor spec sections 8 and 9)", () => {
  it("maps scalar kinds, encodings, wire types and containers", async () => {
    const { descriptor: d } = await emitValid(program, { "api-version": "1" });
    const scalars = d.types.Scalars as ModelType;
    expect(scalars.docs).toBe("Scalar coverage.");
    const types = Object.fromEntries(scalars.properties.map((p) => [p.wire, p.type]));
    const expected: Record<string, TypeRef> = {
      i8: { kind: "int32" },
      i16: { kind: "int32" },
      i32: { kind: "int32" },
      u8: { kind: "int32" },
      u16: { kind: "int32" },
      i64: { kind: "int64" },
      u32: { kind: "int64" },
      u64: { kind: "uint64" },
      itg: { kind: "integer" },
      si: { kind: "safeint" },
      f: { kind: "float64" },
      f32: { kind: "float32" },
      f64: { kind: "float64" },
      num: { kind: "float64" },
      dc: { kind: "decimal" },
      dc128: { kind: "decimal" },
      b: { kind: "boolean" },
      s: { kind: "string" },
      u: { kind: "string", format: "url" },
      id: { kind: "string", format: "uuid" },
      tag: { kind: "string", format: "eTag" },
      arm: { kind: "string", format: "armId" },
      by: { kind: "bytes", encoding: "base64" },
      byu: { kind: "bytes", encoding: "base64url" },
      dt: { kind: "datetime", encoding: "rfc3339" },
      http: { kind: "datetime", encoding: "rfc7231" },
      epoch: { kind: "datetime", encoding: "unix-timestamp", "wire-type": "integer" },
      odt: { kind: "datetime", encoding: "rfc3339" },
      dur: { kind: "duration", encoding: "iso8601" },
      secs: { kind: "duration", encoding: "seconds", "wire-type": "integer" },
      ms: { kind: "duration", encoding: "milliseconds", "wire-type": "float" },
      decSecs: { kind: "duration", encoding: "seconds", "wire-type": "float" },
      bigMs: { kind: "duration", encoding: "milliseconds", "wire-type": "integer" },
      pd: { kind: "date" },
      pt: { kind: "time" },
      unk: { kind: "unknown" },
      arr: { kind: "array", items: { kind: "string" } },
      dict: { kind: "dict", values: { kind: "int32" } },
      nul: { kind: "nullable", type: { kind: "string" } },
      un: { kind: "union", variants: [{ kind: "string" }, { kind: "int32" }] },
      lit: { kind: "constant", value: "fixed" },
      flag: { kind: "constant", value: true },
      color: { kind: "ref", name: "Color" },
      size: { kind: "ref", name: "Size" },
      level: { kind: "ref", name: "Level" },
      pet: { kind: "ref", name: "Pet" },
      self: { kind: "ref", name: "Scalars" },
    };
    expect(types).toEqual(expected);
    expect(scalars.properties.find((p) => p.wire === "decSecs")?.name).toBe("dec-secs");
    expect(scalars.properties.find((p) => p.wire === "self")?.required).toBe(false);
  });

  it("keeps uint64 and unbounded integer distinct from int64, including derived scalars and params", async () => {
    const { descriptor: d } = await emitValid(
      `
@service namespace T;
scalar Count extends uint64;
scalar BigCount extends integer;
model Big { c: Count; bc: BigCount; sizes: uint64[]; widths: Record<integer>; u32: uint32; }
@route("/big/{id}") op big(@path id: uint64, @query limit?: integer): Big;
`,
      { "api-version": "1" },
    );
    const big = d.types.Big as ModelType;
    expect(Object.fromEntries(big.properties.map((p) => [p.wire, p.type]))).toEqual({
      c: { kind: "uint64" },
      bc: { kind: "integer" },
      sizes: { kind: "array", items: { kind: "uint64" } },
      widths: { kind: "dict", values: { kind: "integer" } },
      u32: { kind: "int64" },
    });
    const params = d.operations.big.params as Param[];
    expect(params.find((p) => p.wire === "id")?.type).toEqual({ kind: "uint64" });
    expect(params.find((p) => p.wire === "limit")?.type).toEqual({ kind: "integer" });
  });

  it("emits fixed, extensible and numeric enums", async () => {
    const { descriptor: d } = await emitValid(program, { "api-version": "1" });
    expect(d.types.Color).toEqual({
      kind: "enum",
      name: "Color",
      "value-type": "string",
      extensible: false,
      values: [
        { name: "red", value: "red" },
        { name: "dark-blue", value: "dark-blue" },
      ],
    } satisfies EnumType);
    expect(d.types.Size).toMatchObject({ kind: "enum", "value-type": "string", extensible: true });
    expect((d.types.Size as EnumType).values.map((v) => v.name)).toEqual(["small", "large"]);
    expect(d.types.Level).toMatchObject({
      "value-type": "number",
      extensible: false,
      values: [
        { name: "low", value: 1 },
        { name: "high", value: 2 },
      ],
    });
  });

  it("flattens inherited properties and emits discriminators and subtypes", async () => {
    const { descriptor: d } = await emitValid(program, { "api-version": "1" });
    expect(d.types.Pet).toMatchObject({
      base: null,
      discriminator: { property: "kind" },
      "discriminator-value": null,
      subtypes: { cat: "Cat", dog: "Dog" },
    });
    const cat = d.types.Cat as ModelType;
    expect(cat).toMatchObject({ base: "Pet", discriminator: null, "discriminator-value": "cat", subtypes: {} });
    expect(cat.properties.map((p) => [p.name, p.type])).toEqual([
      ["kind", { kind: "constant", value: "cat" }],
      ["display-name", { kind: "string" }],
      ["lives-left", { kind: "int32" }],
    ]);
  });

  it("keeps @path properties in body models and drops response headers", async () => {
    const { descriptor: d } = await emitValid(program, { "api-version": "1" });
    expect((d.types.Keyed as ModelType).properties.map((p) => p.wire)).toEqual(["id", "name"]);
    expect(d.operations.keyed.responses[0].headers).toEqual([{ name: "etag", wire: "ETag", type: { kind: "string" } }]);
  });

  it("emits additional properties", async () => {
    const { descriptor: d } = await emitValid(program, { "api-version": "1" });
    expect(d.types.Extra).toMatchObject({
      properties: [{ name: "name", wire: "name" }],
      "additional-properties": { kind: "string" },
    });
    expect((d.types.Scalars as ModelType)["additional-properties"]).toBeNull();
  });
});
