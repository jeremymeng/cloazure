import { readFileSync } from "node:fs";
import { createRequire } from "node:module";
import { dirname, join } from "node:path";
import { fileURLToPath } from "node:url";
import { emitFile, listServices, MANIFEST, resolvePath, type EmitContext, type Program } from "@typespec/compiler";
import { getVersions } from "@typespec/versioning";
import { createSdkContext } from "@azure-tools/typespec-client-generator-core";
import { buildDescriptor, type ToolVersions } from "./build.js";
import type { Descriptor } from "./descriptor.js";
import { canonicalJson } from "./json.js";
import type { CloazureEmitterOptions } from "./lib.js";

/**
 * Name passed to TCGC. TCGC derives the language scope from it ("clojure"),
 * so specs can scope `@clientName(..., "clojure")` and similar decorators.
 */
export const TCGC_EMITTER_NAME = "@cloazure/typespec-clojure";

/** Version of the nearest package.json named `name`, searching upwards from `start`. */
function packageVersion(start: string, name: string): string {
  for (let dir = start; ; dir = dirname(dir)) {
    try {
      const manifest = JSON.parse(readFileSync(join(dir, "package.json"), "utf8")) as { name?: string; version?: string };
      if (manifest.name === name && manifest.version !== undefined) return manifest.version;
    } catch {
      // No package.json here; keep looking.
    }
    if (dirname(dir) === dir) return "unknown";
  }
}

export function toolVersions(): ToolVersions {
  const tcgcEntry = createRequire(import.meta.url).resolve("@azure-tools/typespec-client-generator-core");
  return {
    "typespec-compiler": MANIFEST.version,
    tcgc: packageVersion(dirname(tcgcEntry), "@azure-tools/typespec-client-generator-core"),
    emitter: packageVersion(dirname(fileURLToPath(import.meta.url)), "@cloazure/typespec-emitter"),
  };
}

/** Versions declared with `@versioned` on the single service namespace, or undefined. */
function declaredVersions(program: Program): string[] | undefined {
  const services = listServices(program);
  if (services.length !== 1) return undefined;
  return getVersions(program, services[0].type)[1]?.getVersions().map((v) => v.value);
}

export interface GeneratedDescriptor {
  /** Output path relative to the emitter output directory: `<service-id>/<api-version>.json`. */
  path: string;
  descriptor: Descriptor;
  content: string;
}

/**
 * Builds one descriptor per requested api-version: the given version, the
 * latest by default, or every declared version for `api-version: all`.
 * Returns undefined if any error was reported.
 */
export async function generateDescriptors(
  context: EmitContext<CloazureEmitterOptions>,
): Promise<GeneratedDescriptor[] | undefined> {
  const program = context.program;
  const requested = context.options["api-version"];
  const all = requested === "all" ? declaredVersions(program) : undefined;
  // Each version gets its own TCGC context, so TCGC projects the program to that version.
  const selected: (string | undefined)[] = all !== undefined && all.length > 0 ? all : [requested];
  const versions = toolVersions();
  const results: GeneratedDescriptor[] = [];
  for (const apiVersion of selected) {
    const options = { ...context.options, "api-version": apiVersion };
    const sdk = await createSdkContext({ ...context, options }, TCGC_EMITTER_NAME);
    program.reportDiagnostics(sdk.diagnostics);
    const descriptor = buildDescriptor(sdk, options, versions);
    if (descriptor === undefined) return undefined;
    results.push({
      path: `${descriptor.service.id}/${descriptor.service["api-version"]}.json`,
      descriptor,
      content: canonicalJson(descriptor),
    });
  }
  return program.hasError() ? undefined : results;
}

export async function $onEmit(context: EmitContext<CloazureEmitterOptions>): Promise<void> {
  const program = context.program;
  const generated = await generateDescriptors(context);
  if (generated === undefined || program.compilerOptions.noEmit) return;
  for (const { path, content } of generated) {
    await emitFile(program, { path: resolvePath(context.emitterOutputDir, path), content });
  }
}
