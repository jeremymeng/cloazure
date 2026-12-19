/** TypeScript view of descriptor v1 (docs/descriptor-spec.md, spec/descriptor/v1.schema.json). */

export type JsonValue = string | number | boolean | null | JsonValue[] | { [key: string]: JsonValue };

export type TypeRef =
  | {
      kind:
        | "boolean"
        | "int32"
        | "int64"
        | "uint64"
        | "integer"
        | "safeint"
        | "float32"
        | "float64"
        | "decimal"
        | "date"
        | "time"
        | "unknown";
    }
  | { kind: "string"; format?: "uri" | "uuid" | "url" | "eTag" | "armId" }
  | { kind: "bytes"; encoding: "base64" | "base64url" | "binary" }
  | { kind: "datetime"; encoding: "rfc3339" | "rfc3339-fixed-width" | "rfc7231" }
  | { kind: "datetime"; encoding: "unix-timestamp"; "wire-type": "integer" }
  | { kind: "duration"; encoding: "iso8601" }
  | { kind: "duration"; encoding: "seconds" | "milliseconds"; "wire-type": "integer" | "float" }
  | { kind: "array"; items: TypeRef }
  | { kind: "dict"; values: TypeRef }
  | { kind: "ref"; name: string }
  | { kind: "union"; variants: TypeRef[] }
  | { kind: "constant"; value: string | number | boolean }
  | { kind: "nullable"; type: TypeRef };

export interface ParamStyle {
  collection?: "csv" | "ssv" | "tsv" | "pipes" | "multi";
  "allow-reserved"?: boolean;
}

export interface Param {
  name: string;
  wire: string;
  in: "path" | "query" | "header" | "endpoint" | "body-property";
  required: boolean;
  type: TypeRef;
  docs?: string;
  "header-prefix"?: string;
  default?: JsonValue;
  constant?: JsonValue;
  "client-param": boolean;
  style: ParamStyle | null;
}

export interface ClientParamRef {
  name: string;
  "client-param": true;
}

export interface Client {
  name: string;
  parent: string | null;
  docs?: string;
  endpoint: { template: string; params: Param[] };
  params: Param[];
  operations: string[];
}

export type Body =
  | {
      mode: "param";
      param: { name: string; required: boolean; type: TypeRef };
      "content-types": string[];
    }
  | { mode: "spread"; type: TypeRef; "content-types": string[] };

export interface ResponseHeader {
  name: string;
  wire: string;
  type: TypeRef;
  "header-prefix"?: string;
}

export interface Response {
  status: number[];
  type: TypeRef | null;
  "content-types": string[];
  headers: ResponseHeader[];
}

export interface Operation {
  name: string;
  wire: string;
  client: string;
  kind: "basic" | "paging" | "lro" | "lro-paging";
  docs?: string;
  deprecated: boolean;
  http: { method: string; path: string };
  params: (Param | ClientParamRef)[];
  body: Body | null;
  responses: Response[];
  error: { type: TypeRef } | null;
  paging: Paging | null;
  lro: Lro | null;
}

export type ContinuationResponse = { in: "header"; header: string } | { in: "body"; path: string[] };

export interface Paging {
  "item-path": string[];
  "next-link-path": string[] | null;
  "next-link-op": string | null;
  "next-link-reinject": string[];
  continuation: { "request-param": string; response: ContinuationResponse } | null;
}

export type FinalStateVia = "operation-location" | "azure-async-operation" | "location" | "original-uri";

export interface Lro {
  "final-state-via": FinalStateVia;
  "final-type": TypeRef | null;
  "result-path": string[] | null;
  polling: { "default-interval-ms": number };
}

export interface ModelProperty {
  name: string;
  wire: string;
  type: TypeRef;
  required: boolean;
  "read-only": boolean;
  docs?: string;
  xml?: { name?: string; attribute?: boolean; unwrapped?: boolean; "item-name"?: string };
}

export interface ModelType {
  kind: "model";
  name: string;
  docs?: string;
  xml?: { name: string };
  properties: ModelProperty[];
  "additional-properties": TypeRef | null;
  base: string | null;
  discriminator: { property: string } | null;
  "discriminator-value": string | null;
  subtypes: Record<string, string>;
}

export interface EnumType {
  kind: "enum";
  name: string;
  docs?: string;
  "value-type": "string" | "number";
  extensible: boolean;
  values: { name: string; value: string | number; docs?: string }[];
}

export type Auth =
  | { type: "oauth2"; scopes: string[] }
  | { type: "api-key"; in: "header"; name: string }
  | { type: "none" };

export interface Descriptor {
  "descriptor-version": 1;
  provenance: {
    "spec-repo": string;
    "spec-commit": string;
    "spec-directory": string;
    "typespec-compiler": string;
    tcgc: string;
    emitter: string;
    overlay?: { path: string; "git-blob": string };
  };
  service: {
    id: string;
    title: string;
    "api-version": string;
    "api-versions": string[];
    /** Azure resource provider namespace (e.g. Microsoft.KeyVault); optional in the schema, always emitted. */
    "resource-provider-namespace"?: string;
    docs?: string;
  };
  auth: Auth[];
  clients: Record<string, Client>;
  operations: Record<string, Operation>;
  types: Record<string, ModelType | EnumType>;
}
