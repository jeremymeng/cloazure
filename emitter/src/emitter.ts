import { readFileSync } from "node:fs";
import { createRequire } from "node:module";
import { dirname, join } from "node:path";
import { fileURLToPath } from "node:url";
import { emitFile, MANIFEST, resolvePath, type EmitContext } from "@typespec/compiler";
import { createSdkContext } from "@azure-tools/typespec-client-generator-core";
import { buildDescriptor, type ToolVersions } from "./build.js";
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

export async function $onEmit(context: EmitContext<CloazureEmitterOptions>): Promise<void> {
  const program = context.program;
  const sdk = await createSdkContext(context, TCGC_EMITTER_NAME);
  program.reportDiagnostics(sdk.diagnostics);
  const descriptor = buildDescriptor(sdk, context.options, toolVersions());
  if (descriptor === undefined || program.hasError() || program.compilerOptions.noEmit) return;
  await emitFile(program, {
    path: resolvePath(context.emitterOutputDir, `${descriptor.service.id}.json`),
    content: canonicalJson(descriptor),
  });
}
