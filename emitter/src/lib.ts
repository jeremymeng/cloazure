import { createTypeSpecLibrary, paramMessage, type JSONSchemaType } from "@typespec/compiler";

export interface CloazureEmitterOptions {
  "service-id": string;
  "api-version"?: string;
  "spec-repo": string;
  "spec-commit": string;
  "spec-directory": string;
}

const optionsSchema: JSONSchemaType<CloazureEmitterOptions> = {
  type: "object",
  additionalProperties: true,
  properties: {
    "service-id": {
      type: "string",
      description:
        "Descriptor service id assigned by the cloazure-descriptors manifest: dotted, lower-case (e.g. keyvault.secrets).",
    },
    "api-version": {
      type: "string",
      nullable: true,
      description:
        "api-version to emit. Defaults to the latest version of a versioned service; required for an unversioned one.",
    },
    "spec-repo": {
      type: "string",
      description: "Recorded as provenance.spec-repo: the repository holding the spec (e.g. Azure/azure-rest-api-specs).",
    },
    "spec-commit": {
      type: "string",
      description: "Recorded as provenance.spec-commit: the 40-hex lower-case commit of the spec repository.",
    },
    "spec-directory": {
      type: "string",
      description: "Recorded as provenance.spec-directory: the spec's directory within the repository.",
    },
  },
  required: ["service-id", "spec-repo", "spec-commit", "spec-directory"],
};

export const $lib = createTypeSpecLibrary({
  name: "@cloazure/typespec-emitter",
  diagnostics: {
    "invalid-service-id": {
      severity: "error",
      messages: {
        default: paramMessage`The service-id option must be dotted lower-case (^[a-z0-9]+([.-][a-z0-9]+)*$); got "${"value"}".`,
      },
    },
    "invalid-provenance": {
      severity: "error",
      messages: {
        default: paramMessage`The ${"option"} emitter option is required; it is recorded in the descriptor's provenance.`,
        commit: paramMessage`The spec-commit option must be a 40-character lower-case hex commit SHA; got "${"value"}".`,
      },
    },
    "missing-api-version": {
      severity: "error",
      messages: {
        default: "The service is not versioned; set the api-version emitter option.",
        unknown: paramMessage`api-version "${"value"}" is not one of the service's versions: ${"versions"}.`,
        multiple: paramMessage`api-version "${"value"}" is not supported; emit one api-version per run.`,
      },
    },
    "invalid-name": {
      severity: "error",
      messages: {
        default: paramMessage`${"kind"} name "${"name"}" has no letters or digits, so it has no kebab-case name. Rename it with @clientName.`,
      },
    },
    "name-collision": {
      severity: "error",
      messages: {
        default: paramMessage`${"kind"} "${"first"}" and "${"second"}" in ${"scope"} both map to the name "${"name"}". Rename one with @clientName.`,
      },
    },
    "client-param-shadowed": {
      severity: "warning",
      messages: {
        default: paramMessage`Client "${"client"}" declares client parameter "${"name"}", shadowing the declaration in ancestor client "${"ancestor"}".`,
      },
    },
    "unsupported": {
      severity: "error",
      messages: {
        default: paramMessage`${"feature"} is not supported by descriptor v1 (${"target"}).`,
      },
    },
    "unsupported-method-kind": {
      severity: "error",
      messages: {
        default: paramMessage`Operation "${"operation"}" is a ${"kind"} operation; paging and LRO operations are not emitted yet (work item W3.2).`,
      },
    },
    "multiple-error-types": {
      severity: "warning",
      messages: {
        default: paramMessage`Operation "${"operation"}" declares several error types; the descriptor keeps "${"chosen"}".`,
      },
    },
  },
  emitter: {
    options: optionsSchema,
  },
});

export const { reportDiagnostic, createDiagnostic } = $lib;
