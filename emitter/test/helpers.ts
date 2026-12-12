import { readFileSync } from "node:fs";
import { resolve } from "node:path";
import { resolvePath, type Diagnostic, type EmitContext } from "@typespec/compiler";
import { createTester } from "@typespec/compiler/testing";
import { Ajv2020 } from "ajv/dist/2020.js";
import { expect } from "vitest";
import { $onEmit } from "../src/emitter.js";
import type { CloazureEmitterOptions } from "../src/lib.js";
import type { Client, Descriptor, Param, TypeRef } from "../src/descriptor.js";

const LIBRARIES = [
  "@typespec/http",
  "@typespec/rest",
  "@typespec/versioning",
  "@azure-tools/typespec-azure-core",
  "@azure-tools/typespec-client-generator-core",
];
const USING = ["Http", "Rest", "Versioning", "Azure.Core", "Azure.ClientGenerator.Core"];
const Tester = createTester(resolve(import.meta.dirname, ".."), { libraries: LIBRARIES })
  .importLibraries()
  .using(...USING);
/** Tester that also imports Azure.ResourceManager, for `@armProviderNamespace` services. */
export const ArmTester = createTester(resolve(import.meta.dirname, ".."), {
  libraries: [...LIBRARIES, "@azure-tools/typespec-azure-resource-manager"],
})
  .importLibraries()
  .using(...USING, "Azure.ResourceManager");

const schema = JSON.parse(
  readFileSync(resolve(import.meta.dirname, "../../spec/descriptor/v1.schema.json"), "utf8"),
) as object;
// Same Ajv settings as spec/descriptor/schema.test.mjs.
const validate = new Ajv2020({ allErrors: true, strict: true, strictTypes: false }).compile(schema);

export interface EmitResult {
  /** The first output (outputs are `<service-id>/<api-version>.json`, in api-version order). */
  descriptor: Descriptor | undefined;
  text: string | undefined;
  /** Every output file, keyed by path relative to the output directory. */
  outputs: Map<string, string>;
  diagnostics: readonly Diagnostic[];
}

/** Spec source options every test run passes; tests override them to check provenance handling. */
export const SPEC_OPTIONS = {
  "spec-repo": "contoso/specs",
  "spec-commit": "0123456789abcdef0123456789abcdef01234567",
  "spec-directory": "specification/test",
} as const;

/** Default data-plane resource provider namespace; ARM tests pass `undefined` to use `@armProviderNamespace`. */
export const TEST_RP_NAMESPACE = "Contoso.Test";

/** Compiles an inline TypeSpec program and runs the emitter on it. */
export async function emit(
  code: string,
  options: Partial<CloazureEmitterOptions> = {},
  tester: typeof Tester = Tester,
): Promise<EmitResult> {
  const [{ program, fs }, compileDiagnostics] = await tester.compileAndDiagnose(code);
  expect(compileDiagnostics.filter((d) => d.severity === "error").map((d) => `${d.code}: ${d.message}`)).toEqual([]);
  const emitterOutputDir = resolvePath("/out");
  await $onEmit({
    program,
    emitterOutputDir,
    options: { "service-id": "test.service", "resource-provider-namespace": TEST_RP_NAMESPACE, ...SPEC_OPTIONS, ...options },
  } as unknown as EmitContext<CloazureEmitterOptions>);
  const outputs = new Map(
    [...fs.fs.entries()]
      .filter(([path]) => path.startsWith(`${emitterOutputDir}/`) && path.endsWith(".json"))
      .map(([path, text]) => [path.slice(emitterOutputDir.length + 1), text] as const),
  );
  const text = outputs.values().next().value;
  return {
    descriptor: text === undefined ? undefined : (JSON.parse(text) as Descriptor),
    text,
    outputs,
    diagnostics: program.diagnostics,
  };
}

/** Emits, asserts no errors and a valid descriptor, and returns it with any warnings. */
export async function emitValid(
  code: string,
  options: Partial<CloazureEmitterOptions> = {},
  tester: typeof Tester = Tester,
): Promise<{ descriptor: Descriptor; warnings: readonly Diagnostic[] }> {
  const { descriptor, diagnostics } = await emit(code, options, tester);
  expect(diagnostics.filter((d) => d.severity === "error").map((d) => `${d.code}: ${d.message}`)).toEqual([]);
  expect(descriptor).toBeDefined();
  assertValidDescriptor(descriptor!);
  return { descriptor: descriptor!, warnings: diagnostics.filter((d) => d.severity === "warning") };
}

export function codes(diagnostics: readonly Diagnostic[]): string[] {
  return diagnostics.map((d) => d.code);
}

function typeRefs(ref: TypeRef, out: string[]): void {
  switch (ref.kind) {
    case "ref":
      out.push(ref.name);
      break;
    case "array":
      typeRefs(ref.items, out);
      break;
    case "dict":
      typeRefs(ref.values, out);
      break;
    case "nullable":
      typeRefs(ref.type, out);
      break;
    case "union":
      ref.variants.forEach((v) => typeRefs(v, out));
      break;
  }
}

/** JSON Schema validation plus the semantic checks schema validation cannot express (descriptor spec section 1). */
export function assertValidDescriptor(d: Descriptor): void {
  expect(validate(d), JSON.stringify(validate.errors, null, 2)).toBe(true);
  expect(d.service["api-versions"]).toContain(d.service["api-version"]);
  const refs: string[] = [];
  const unique = (names: string[]) => expect(new Set(names).size).toBe(names.length);
  const ancestors = (c: Client): Client[] => (c.parent === null ? [c] : [c, ...ancestors(d.clients[c.parent])]);

  for (const [name, client] of Object.entries(d.clients)) {
    expect(client.name).toBe(name);
    if (client.parent !== null) expect(d.clients[client.parent]).toBeDefined();
    unique(client.params.map((p) => p.name));
    unique(client.endpoint.params.map((p) => p.name));
    for (const p of client.endpoint.params) expect(client.endpoint.template).toContain(`{${p.wire}}`);
    for (const op of client.operations) expect(d.operations[op]?.client).toBe(name);
    [...client.params, ...client.endpoint.params].forEach((p) => typeRefs(p.type, refs));
  }
  for (const [name, op] of Object.entries(d.operations)) {
    expect(op.name).toBe(name);
    expect(d.clients[op.client].operations).toContain(name);
    unique([...op.params.map((p) => p.name), ...(op.body?.mode === "param" ? [op.body.param.name] : [])]);
    for (const p of op.params) {
      if (!("wire" in p)) {
        const owner = ancestors(d.clients[op.client]).find((c) => c.params.some((cp) => cp.name === p.name));
        expect(owner, `client param ${p.name} of ${name}`).toBeDefined();
      } else {
        typeRefs((p as Param).type, refs);
        if (p.in === "path") expect(op.http.path).toContain(`{${p.wire}}`);
      }
    }
    if (op.body) typeRefs(op.body.mode === "param" ? op.body.param.type : op.body.type, refs);
    for (const r of op.responses) {
      if (r.type) typeRefs(r.type, refs);
      r.headers.forEach((h) => typeRefs(h.type, refs));
    }
    if (op.error) typeRefs(op.error.type, refs);
  }
  for (const [name, type] of Object.entries(d.types)) {
    expect(type.name).toBe(name);
    if (type.kind === "enum") {
      unique(type.values.map((v) => v.name));
      continue;
    }
    unique(type.properties.map((p) => p.name));
    type.properties.forEach((p) => typeRefs(p.type, refs));
    if (type["additional-properties"]) typeRefs(type["additional-properties"], refs);
    if (type.base !== null) refs.push(type.base);
    Object.values(type.subtypes).forEach((s) => refs.push(s));
    if (type.discriminator) expect(type.properties.map((p) => p.name)).toContain(type.discriminator.property);
  }
  for (const ref of refs) expect(d.types[ref], `type ${ref}`).toBeDefined();
}
