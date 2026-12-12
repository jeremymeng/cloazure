import { createTypeSpecLibrary, paramMessage, type JSONSchemaType } from "@typespec/compiler";

export interface CloazureEmitterOptions {
  "service-id": string;
  "api-version"?: string;
  "spec-repo": string;
  "spec-commit": string;
  "spec-directory": string;
  "overlay-path"?: string;
  "overlay-git-blob"?: string;
  "resource-provider-namespace"?: string;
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
        'api-version to emit, or "all" for one descriptor per declared version. Defaults to the latest version of a versioned service; required for an unversioned one.',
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
    "overlay-path": {
      type: "string",
      nullable: true,
      description:
        "Recorded as provenance.overlay.path: the compile entrypoint's path in cloazure-descriptors (e.g. keyvault.secrets/client.tsp). Set together with overlay-git-blob.",
    },
    "overlay-git-blob": {
      type: "string",
      nullable: true,
      description:
        "Recorded as provenance.overlay.git-blob: the overlay's 40-hex git blob SHA (git hash-object). Set together with overlay-path.",
    },
    "resource-provider-namespace": {
      type: "string",
      nullable: true,
      description:
        "Recorded as service.resource-provider-namespace for a data-plane service (e.g. Microsoft.KeyVault), from the cloazure-descriptors manifest. Must be omitted when the service declares @armProviderNamespace or a clojure-scoped @clientOption(\"resource-provider-namespace\").",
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
        overlayPair: "The overlay-path and overlay-git-blob emitter options must be set together.",
        overlayPath: paramMessage`The overlay-path option must be a relative path with "/" separators and no "." or ".." segments; got "${"value"}".`,
        overlayBlob: paramMessage`The overlay-git-blob option must be a 40-character lower-case hex git blob SHA; got "${"value"}".`,
      },
    },
    "resource-provider-namespace": {
      severity: "error",
      messages: {
        default:
          'The service has no resource provider namespace: for a data-plane service, set the resource-provider-namespace emitter option or add @@clientOption(<service namespace>, "resource-provider-namespace", "<value>", "clojure") to the overlay; an ARM service declares @armProviderNamespace.',
        conflict: paramMessage`The resource provider namespace is set by more than one source (${"sources"}); use exactly one.`,
        invalid: paramMessage`Resource provider namespace "${"value"}" (from ${"source"}) must be two or more dot-separated segments of letters and digits, each starting with a letter, e.g. Microsoft.KeyVault.`,
      },
    },
    "missing-api-version": {
      severity: "error",
      messages: {
        default: "The service is not versioned; set the api-version emitter option.",
        unknown: paramMessage`api-version "${"value"}" is not one of the service's versions: ${"versions"}.`,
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
    "lro-custom-operation-reference": {
      severity: "warning",
      messages: {
        default: paramMessage`Operation "${"operation"}" has LRO final state "custom-operation-reference", which descriptor v1 does not define; it is emitted as "operation-location".`,
      },
    },
    "lro-custom-link": {
      severity: "error",
      messages: {
        default: paramMessage`Operation "${"operation"}" has LRO final state "custom-link" (a polling or final-result link in a response-body field or a non-standard header), which descriptor v1 does not support.`,
      },
    },
    "non-success-response": {
      severity: "warning",
      messages: {
        default: paramMessage`Operation "${"operation"}" declares status ${"status"} as a normal response; descriptor v1 responses are 2xx only, so the runtime treats it as an error response.`,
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
