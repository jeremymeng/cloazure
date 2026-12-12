import { createHash } from "node:crypto";
import { existsSync, mkdirSync, readdirSync, readFileSync, rmSync, writeFileSync } from "node:fs";
import { dirname, join, resolve } from "node:path";
import { compile, NodeHost, type EmitContext } from "@typespec/compiler";
import { describe, expect, it } from "vitest";
import { generateDescriptors } from "../src/emitter.js";
import type { Descriptor } from "../src/descriptor.js";
import type { CloazureEmitterOptions } from "../src/lib.js";
import { assertValidDescriptor } from "./helpers.js";

/**
 * Goldens compile pinned Azure specs through an overlay in the
 * cloazure-descriptors layout (ADR 0014): `goldens/<service-id>/client.tsp`
 * imports `../.specs/<spec-directory>/client.tsp`, and `.specs/` is the sparse
 * checkout made by `specs.mjs`. Set UPDATE_GOLDENS=1 to rewrite them.
 */
const root = resolve(import.meta.dirname, "goldens");
const emitterRoot = resolve(import.meta.dirname, "..");
const specsDir = join(root, ".specs");
const outDir = join(root, "descriptors");
const update = process.env.UPDATE_GOLDENS === "1";

interface Specs {
  "spec-repo": string;
  "spec-commit": string;
  lockfile: string;
  /** `resource-provider-namespace` mirrors the manifest entry; ARM services omit it (ADR 0028). */
  services: { "service-id": string; "spec-directory": string; "resource-provider-namespace"?: string }[];
}
const specs = JSON.parse(readFileSync(join(root, "specs.json"), "utf8")) as Specs;

/** `git hash-object` of a file's bytes. */
function gitBlob(path: string): string {
  const bytes = readFileSync(path);
  return createHash("sha1").update(`blob ${bytes.length}\0`).update(bytes).digest("hex");
}

async function generate(service: Specs["services"][number]): Promise<Map<string, string>> {
  const overlay = `${service["service-id"]}/client.tsp`;
  const program = await compile(NodeHost, join(root, overlay), { noEmit: true });
  const errors = program.diagnostics.filter((d) => d.severity === "error");
  expect(errors.map((d) => `${d.code}: ${d.message}`)).toEqual([]);
  const options: CloazureEmitterOptions = {
    "service-id": service["service-id"],
    "api-version": "all",
    "spec-repo": specs["spec-repo"],
    "spec-commit": specs["spec-commit"],
    "spec-directory": service["spec-directory"],
    "overlay-path": overlay,
    "overlay-git-blob": gitBlob(join(root, overlay)),
    ...(service["resource-provider-namespace"] !== undefined
      ? { "resource-provider-namespace": service["resource-provider-namespace"] }
      : {}),
  };
  const generated = await generateDescriptors({
    program,
    emitterOutputDir: "/unused",
    options,
  } as unknown as EmitContext<CloazureEmitterOptions>);
  const emitterErrors = program.diagnostics.filter((d) => d.severity === "error");
  expect(emitterErrors.map((d) => `${d.code}: ${d.message}`)).toEqual([]);
  expect(generated).toBeDefined();
  return new Map(generated!.map((g) => [g.path, g.content]));
}

function committed(serviceId: string): Map<string, string> {
  const dir = join(outDir, serviceId);
  if (!existsSync(dir)) return new Map();
  return new Map(readdirSync(dir).map((f) => [`${serviceId}/${f}`, readFileSync(join(dir, f), "utf8")]));
}

/** Root-importer versions in the specs repo's pnpm lockfile, keyed by package name. */
function lockfileVersions(): Map<string, string> {
  const text = readFileSync(join(specsDir, specs.lockfile), "utf8").replace(/\r\n/g, "\n");
  const start = text.lastIndexOf("\nimporters:\n\n  .:\n");
  const end = text.indexOf("\n\n  ", start + "\nimporters:\n\n  .:\n".length);
  const block = text.slice(start, end);
  const versions = new Map<string, string>();
  for (const m of block.matchAll(/^ {6}'?([^'\n]+?)'?:\n {8}specifier: .*\n {8}version: ([^\s(]+)/gm)) versions.set(m[1], m[2]);
  return versions;
}

function installedVersion(name: string): string {
  return (JSON.parse(readFileSync(join(emitterRoot, "node_modules", name, "package.json"), "utf8")) as { version: string })
    .version;
}

// `npm test` runs specs.mjs first; a bare `vitest` without .specs skips locally but fails in CI.
describe.skipIf(!existsSync(join(specsDir, ".git")) && !process.env.CI)("goldens", () => {
  it("pins one specs commit and an overlay per service that imports its spec directory", () => {
    expect(specs["spec-commit"]).toMatch(/^[0-9a-f]{40}$/);
    for (const service of specs.services) {
      const overlay = readFileSync(join(root, service["service-id"], "client.tsp"), "utf8");
      const imports = [...overlay.matchAll(/^import "(\.\.\/\.specs\/[^"]+)";$/gm)].map((m) => m[1]);
      expect(imports).toEqual([`../.specs/${service["spec-directory"]}/client.tsp`]);
    }
  });

  it("uses the TypeSpec libraries that the specs repo's lockfile pins at that commit", () => {
    const pinned = lockfileVersions();
    const libraries = [
      "@typespec/compiler",
      "@typespec/http",
      "@typespec/rest",
      "@typespec/versioning",
      "@typespec/openapi",
      "@typespec/events",
      "@typespec/sse",
      "@typespec/streams",
      "@typespec/xml",
      "@azure-tools/typespec-azure-core",
      "@azure-tools/typespec-azure-resource-manager",
      "@azure-tools/typespec-client-generator-core",
    ];
    expect(Object.fromEntries(libraries.map((l) => [l, installedVersion(l)]))).toEqual(
      Object.fromEntries(libraries.map((l) => [l, pinned.get(l)])),
    );
  });

  for (const service of specs.services) {
    it(`${service["service-id"]}: schema-valid, stable across two runs and equal to the committed goldens`, async () => {
      const first = await generate(service);
      const second = await generate(service);
      expect([...second.entries()]).toEqual([...first.entries()]);
      for (const content of first.values()) assertValidDescriptor(JSON.parse(content));
      if (update) {
        rmSync(join(outDir, service["service-id"]), { recursive: true, force: true });
        for (const [path, content] of first) {
          mkdirSync(dirname(join(outDir, path)), { recursive: true });
          writeFileSync(join(outDir, path), content);
        }
      }
      const golden = committed(service["service-id"]);
      expect([...golden.keys()].sort()).toEqual([...first.keys()].sort());
      for (const [path, content] of first) expect(golden.get(path) === content, `${path} differs from the golden`).toBe(true);
    }, 300_000);
  }

  // Pins how upstream models resource groups at the pinned commit. ResourceGroup.tsp declares
  // createOrUpdate as ArmResourceCreateOrReplaceSync (not an LRO), list as ArmResourceListByParent
  // (paging) and delete as ArmResourceDeleteWithoutOkAsync (an LRO with a Location header).
  it("arm.resources: resource-group list is paging, delete is an LRO, create is synchronous upstream", () => {
    const golden = committed("arm.resources");
    const latest = [...golden.keys()].sort().pop()!;
    const d = JSON.parse(golden.get(latest)!) as Descriptor;
    const ops = d.operations;
    expect(ops["resource-groups-list"]).toMatchObject({
      kind: "paging",
      http: { method: "get", path: "/subscriptions/{subscriptionId}/resourcegroups" },
      paging: { "item-path": ["value"], "next-link-path": ["nextLink"] },
    });
    expect(ops["resource-groups-delete"]).toMatchObject({
      kind: "lro",
      http: { method: "delete" },
      lro: { "final-state-via": "location", "final-type": null },
    });
    expect(ops["resource-groups-create-or-update"]).toMatchObject({ kind: "basic", http: { method: "put" }, lro: null });
    expect(ops["resource-groups-create-or-update"].responses.map((r) => r.status)).toEqual([[200, 201]]);
  });

  it("records each service's resource provider namespace; ARM derives it from @armProviderNamespace", () => {
    const expected: Record<string, string> = {
      "keyvault.secrets": "Microsoft.KeyVault",
      appconfig: "Microsoft.AppConfiguration",
      "arm.resources": "Microsoft.Resources",
    };
    for (const service of specs.services) {
      for (const content of committed(service["service-id"]).values()) {
        expect((JSON.parse(content) as Descriptor).service["resource-provider-namespace"]).toBe(
          expected[service["service-id"]],
        );
      }
    }
    expect(specs.services.find((s) => s["service-id"] === "arm.resources")).not.toHaveProperty("resource-provider-namespace");
  });
});
