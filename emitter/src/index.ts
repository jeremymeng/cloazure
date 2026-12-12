/**
 * @cloazure/typespec-emitter: compiles TypeSpec into cloazure service
 * descriptor JSON (docs/descriptor-spec.md) using TCGC.
 */
export const emitterName = "@cloazure/typespec-emitter";

export { $lib } from "./lib.js";
export type { CloazureEmitterOptions } from "./lib.js";
export { $onEmit, TCGC_EMITTER_NAME } from "./emitter.js";
export { buildDescriptor } from "./build.js";
export { canonicalJson } from "./json.js";
export { kebabName } from "./naming.js";
export type * from "./descriptor.js";
