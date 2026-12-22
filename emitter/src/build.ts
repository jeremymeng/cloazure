import {
  getDeprecationDetails,
  getDoc,
  getService,
  type DiagnosticTarget,
  type ModelProperty as TspModelProperty,
  type Namespace,
  type Operation as TspOperation,
  type Program,
} from "@typespec/compiler";
import { isHeader, isStatusCode, Visibility } from "@typespec/http";
import { getVersions } from "@typespec/versioning";
import { getArmProviderNamespace } from "@azure-tools/typespec-azure-resource-manager";
import {
  getClientOptionValue,
  listAllServiceNamespaces,
  type SdkBodyParameter,
  type SdkClientType,
  type SdkContext,
  type SdkEndpointParameter,
  type SdkEnumType,
  type SdkHeaderParameter,
  type SdkLroServiceMetadata,
  type SdkPagingServiceMetadata,
  type SdkHttpOperation,
  type SdkMethodParameter,
  type SdkModelPropertyType,
  type SdkModelType,
  type SdkPathParameter,
  type SdkQueryParameter,
  type SdkServiceMethod,
  type SdkServiceResponseHeader,
  type SdkType,
} from "@azure-tools/typespec-client-generator-core";
import type {
  Auth,
  Body,
  Client,
  ClientParamRef,
  Descriptor,
  EnumType,
  FinalStateVia,
  JsonValue,
  Lro,
  ModelProperty,
  ModelType,
  Operation,
  Paging,
  Param,
  ParamStyle,
  Response,
  ResponseHeader,
  TypeRef,
} from "./descriptor.js";
import { canonicalJson } from "./json.js";
import { reportDiagnostic, type CloazureEmitterOptions } from "./lib.js";
import { kebabName } from "./naming.js";

export interface ToolVersions {
  "typespec-compiler": string;
  tcgc: string;
  emitter: string;
}

const SERVICE_ID = /^[a-z0-9]+(?:[.-][a-z0-9]+)*$/;
const SPEC_COMMIT = /^[0-9a-f]{40}$/;
const GIT_BLOB = /^[0-9a-f]{40}$/;
// Same rule as the schema's service.resource-provider-namespace (ADR 0028).
const RESOURCE_PROVIDER_NAMESPACE = /^[A-Za-z][A-Za-z0-9]*(?:\.[A-Za-z][A-Za-z0-9]*)+$/;
/** Name of the clojure-scoped `@clientOption` that declares a data-plane namespace in TypeSpec. */
export const RESOURCE_PROVIDER_NAMESPACE_OPTION = "resource-provider-namespace";
const HEADER_PREFIX_OPTION = "collectionHeaderPrefix";
const EXCLUDE_OPTION = "exclude";
// Relative, "/"-separated, no empty, "." or ".." segments; same rule as the schema.
const OVERLAY_PATH = /^(?!\.\.?(?:\/|$))[^/\\]+(?:\/(?!\.\.?(?:\/|$))[^/\\]+)*$/;
/**
 * Default LRO polling interval. TCGC and TypeSpec carry no interval; a
 * Retry-After header on the response overrides it at runtime.
 */
export const DEFAULT_POLLING_INTERVAL_MS = 1000;
const AZURE_ERROR_RESPONSE = "Azure.Core.Foundations.ErrorResponse";

const INT32_KINDS = new Set(["int8", "int16", "int32", "uint8", "uint16"]);
const INT64_KINDS = new Set(["int64", "uint32"]);
const FLOAT64_KINDS = new Set(["float", "float64", "numeric"]);
const DECIMAL_KINDS = new Set(["decimal", "decimal128"]);
const INTEGER_WIRE_KINDS = new Set([...INT32_KINDS, ...INT64_KINDS, "uint64", "integer", "safeint"]);
const FLOAT_WIRE_KINDS = new Set(["float32", ...FLOAT64_KINDS, ...DECIMAL_KINDS]);

const STRING_FORMATS: Record<string, "uuid" | "eTag" | "armId"> = {
  "Azure.Core.uuid": "uuid",
  "Azure.Core.eTag": "eTag",
  "Azure.Core.armResourceIdentifier": "armId",
};

type HttpParam = SdkPathParameter | SdkQueryParameter | SdkHeaderParameter;
type Method = SdkServiceMethod<SdkHttpOperation>;
type SdkClient = SdkClientType<SdkHttpOperation>;
type PagingMetadata = SdkPagingServiceMetadata<SdkHttpOperation>;
type MethodParamSegment = SdkMethodParameter | SdkModelPropertyType;

/**
 * An operation without its own route acts on the endpoint URL itself, which
 * may already address a resource (e.g. a Storage blob URL). HTTP reports that
 * route as "/"; emit it as "" so nothing is appended to the endpoint, like
 * upstream `omitSlashFromEmptyRoute` and the Rust emitter.
 */
function emptyRoute(path: string): string {
  return path === "/" ? "" : path;
}

function docsOf(x: { doc?: string; summary?: string }): string | undefined {
  return x.doc ?? x.summary;
}

function isJsonContentType(contentType: string): boolean {
  return /[/+]json(\s*;.*)?$/i.test(contentType);
}

function isXmlContentType(contentType: string): boolean {
  return /^(?:application|text)\/(?:[^/\s;]+\+)?xml(?:\s*;.*)?$/i.test(contentType.trim());
}

/** True when a bytes payload with these content types is raw binary rather than base64 in JSON. */
function isBinaryPayload(contentTypes: string[] | undefined): boolean {
  return (contentTypes ?? []).length > 0 && !(contentTypes ?? []).some(isJsonContentType);
}

function unwrapNullable(type: SdkType): SdkType {
  return type.kind === "nullable" ? unwrapNullable(type.type) : type;
}

function clientParamName(hp: HttpParam, name: string): string {
  // The public :api-version option binds this descriptor name, not the header wire name.
  return hp.isApiVersionParam && hp.kind === "header" && hp.serializedName.toLowerCase() === "x-ms-version"
    ? "api-version"
    : name;
}

/**
 * Builds descriptor v1 sections 2-5 and 8-9 from a TCGC context. Diagnostics
 * are reported on the program; returns undefined if any error was reported.
 */
export function buildDescriptor(
  sdk: SdkContext<CloazureEmitterOptions>,
  options: CloazureEmitterOptions,
  versions: ToolVersions,
): Descriptor | undefined {
  return new Builder(sdk, options, versions).build();
}

class Builder {
  private readonly program: Program;
  private failed = false;
  private readonly types = new Map<string, ModelType | EnumType>();
  private readonly typeOrigins = new Map<string, SdkType>();
  private readonly clients: Record<string, Client> = {};
  private readonly clientOrigins = new Map<string, string>();
  private readonly operations: Record<string, Operation> = {};
  private readonly operationOrigins = new Map<string, string>();
  /** Descriptor operation name per TCGC method, for next-link operation references. */
  private readonly methodNames = new Map<Method, string>();
  /** Next-link operations to resolve once every client has been visited. */
  private readonly pendingNextLinkOps: { paging: Paging; method: Method; target: Method }[] = [];

  constructor(
    private readonly sdk: SdkContext<CloazureEmitterOptions>,
    private readonly options: CloazureEmitterOptions,
    private readonly versions: ToolVersions,
  ) {
    this.program = sdk.program;
  }

  build(): Descriptor | undefined {
    const service = this.service();
    const provenance = this.provenance();
    const roots = this.sdk.sdkPackage.clients;
    const auth = roots.length > 0 ? this.auth(roots[0]) : [{ type: "none" as const }];
    for (const root of roots) this.client(root, undefined);
    this.resolveNextLinkOps();
    if (this.failed || service === undefined || provenance === undefined) return undefined;
    return {
      "descriptor-version": 1,
      provenance,
      service,
      auth,
      clients: this.clients,
      operations: this.operations,
      types: Object.fromEntries(this.types),
    };
  }

  /** Spec source fields come verbatim from emitter options; the emitter never invents them. */
  private provenance(): Descriptor["provenance"] | undefined {
    const fields = ["spec-repo", "spec-commit", "spec-directory"] as const;
    let ok = true;
    for (const option of fields) {
      const value = this.options[option];
      if (typeof value !== "string" || value.length === 0) {
        this.error("invalid-provenance", { option }, undefined);
        ok = false;
      }
    }
    const commit = this.options["spec-commit"];
    if (typeof commit === "string" && commit.length > 0 && !SPEC_COMMIT.test(commit)) {
      this.error("invalid-provenance", { value: commit }, undefined, "commit");
      ok = false;
    }
    const overlayPath = this.options["overlay-path"];
    const overlayBlob = this.options["overlay-git-blob"];
    if ((overlayPath === undefined) !== (overlayBlob === undefined)) {
      this.error("invalid-provenance", {}, undefined, "overlayPair");
      ok = false;
    }
    if (overlayPath !== undefined && !OVERLAY_PATH.test(overlayPath)) {
      this.error("invalid-provenance", { value: overlayPath }, undefined, "overlayPath");
      ok = false;
    }
    if (overlayBlob !== undefined && !GIT_BLOB.test(overlayBlob)) {
      this.error("invalid-provenance", { value: overlayBlob }, undefined, "overlayBlob");
      ok = false;
    }
    if (!ok) return undefined;
    return {
      "spec-repo": this.options["spec-repo"],
      "spec-commit": commit,
      "spec-directory": this.options["spec-directory"],
      ...this.versions,
      ...(overlayPath !== undefined && overlayBlob !== undefined
        ? { overlay: { path: overlayPath, "git-blob": overlayBlob } }
        : {}),
    };
  }

  // --- diagnostics -------------------------------------------------------

  private error(
    code:
      | "invalid-service-id"
      | "invalid-provenance"
      | "resource-provider-namespace"
      | "missing-api-version"
      | "invalid-name"
      | "name-collision"
      | "unsupported"
      | "lro-custom-link",
    format: Record<string, string>,
    target: DiagnosticTarget | undefined,
    messageId?: "unknown" | "commit" | "overlayPair" | "overlayPath" | "overlayBlob" | "conflict" | "invalid",
  ): void {
    this.failed = true;
    reportDiagnostic(this.program, {
      code,
      format,
      target: target ?? this.program.getGlobalNamespaceType(),
      ...(messageId ? { messageId } : {}),
    } as Parameters<typeof reportDiagnostic>[1]);
  }

  private warn(
    code: "client-param-shadowed" | "multiple-error-types" | "lro-custom-operation-reference",
    format: Record<string, string>,
    target: DiagnosticTarget | undefined,
  ): void {
    reportDiagnostic(this.program, {
      code,
      format,
      target: target ?? this.program.getGlobalNamespaceType(),
    } as Parameters<typeof reportDiagnostic>[1]);
  }

  private unsupported(feature: string, where: string, target: DiagnosticTarget | undefined): void {
    this.error("unsupported", { feature, target: where }, target);
  }

  private name(raw: string, kind: string, target: DiagnosticTarget | undefined): string {
    const name = kebabName(raw);
    if (name === undefined) {
      this.error("invalid-name", { kind, name: raw }, target);
      return "invalid";
    }
    return name;
  }

  /** Reports an error for each `name` shared by two entries of one scope. */
  private checkUnique(
    entries: { name: string; label: string }[],
    kind: string,
    scope: string,
    target: DiagnosticTarget | undefined,
  ): void {
    const seen = new Map<string, string>();
    for (const { name, label } of entries) {
      const first = seen.get(name);
      if (first === undefined) seen.set(name, label);
      else this.error("name-collision", { kind, first, second: label, scope, name }, target);
    }
  }

  // --- service and auth ---------------------------------------------------

  private service(): Descriptor["service"] | undefined {
    const id = this.options["service-id"];
    if (typeof id !== "string" || !SERVICE_ID.test(id)) {
      this.error("invalid-service-id", { value: String(id ?? "") }, undefined);
    }
    const namespaces = listAllServiceNamespaces(this.sdk);
    if (namespaces.length !== 1) {
      this.unsupported(`${namespaces.length} service namespaces (exactly one is required)`, "@service", undefined);
      return undefined;
    }
    const ns = namespaces[0];
    const rpNamespace = this.resourceProviderNamespace(ns);
    const root = this.sdk.sdkPackage.clients[0];
    const requested = this.options["api-version"];
    // Every version the service declares, not TCGC's client list trimmed to <= the selected one,
    // so all per-version descriptors of a service agree on api-versions.
    const declared = getVersions(this.program, ns)[1]?.getVersions().map((v) => v.value);
    const known = declared ?? root?.apiVersions ?? [];
    let apiVersion: string | undefined;
    let apiVersions: string[];
    if (known.length === 0) {
      if (requested === undefined || requested === "latest" || requested === "all") {
        this.error("missing-api-version", {}, ns);
        return undefined;
      }
      apiVersion = requested;
      apiVersions = [requested];
    } else {
      apiVersion = requested === undefined || requested === "latest" ? this.sdk.sdkPackage.metadata.apiVersion : requested;
      apiVersions = [...known];
      if (apiVersion === undefined || !apiVersions.includes(apiVersion)) {
        this.error("missing-api-version", { value: String(apiVersion), versions: apiVersions.join(", ") }, ns, "unknown");
        return undefined;
      }
    }
    return {
      id,
      title: getService(this.program, ns)?.title ?? ns.name,
      "api-version": apiVersion,
      "api-versions": apiVersions,
      "resource-provider-namespace": rpNamespace,
      docs: getDoc(this.program, ns),
    };
  }

  /**
   * The Azure resource provider namespace from exactly one source: the
   * service's `@armProviderNamespace` (ARM), a clojure-scoped
   * `@clientOption("resource-provider-namespace", ...)` on the service
   * namespace (an overlay), or the resource-provider-namespace emitter option
   * set by the cloazure-descriptors manifest. ADR 0028.
   */
  private resourceProviderNamespace(ns: Namespace): string | undefined {
    const sources: [string, unknown][] = [];
    const option = this.options["resource-provider-namespace"] ?? undefined;
    if (option !== undefined) sources.push(["the resource-provider-namespace option", option]);
    // getClientOptionValue resolves the clojure scope and walks up from the target's namespace.
    const decorated = getClientOptionValue(this.sdk, { namespace: ns } as TspOperation, RESOURCE_PROVIDER_NAMESPACE_OPTION);
    if (decorated !== undefined) sources.push([`@clientOption("${RESOURCE_PROVIDER_NAMESPACE_OPTION}")`, decorated]);
    const arm = getArmProviderNamespace(this.program, ns);
    if (arm !== undefined) sources.push(["@armProviderNamespace", arm]);
    if (sources.length > 1) {
      const list = sources.map(([source, value]) => `${source} "${String(value)}"`).join(", ");
      this.error("resource-provider-namespace", { sources: list }, ns, "conflict");
      return undefined;
    }
    if (sources.length === 0) {
      this.error("resource-provider-namespace", {}, ns);
      return undefined;
    }
    const [source, value] = sources[0];
    if (typeof value !== "string" || !RESOURCE_PROVIDER_NAMESPACE.test(value)) {
      this.error("resource-provider-namespace", { value: String(value), source }, ns, "invalid");
      return undefined;
    }
    return value;
  }

  private auth(root: SdkClient): Auth[] {
    const credential = root.clientInitialization.parameters.find((p) => p.kind === "credential");
    if (credential === undefined) return [{ type: "none" }];
    const variants = credential.type.kind === "union" ? credential.type.variantTypes : [credential.type];
    const result: Auth[] = [];
    for (const variant of variants) {
      const scheme = variant.scheme;
      let entry: Auth | undefined;
      if (scheme.type === "oauth2") {
        const scopes = [...new Set(scheme.flows.flatMap((flow) => flow.scopes.map((s) => s.value)))];
        if (scopes.length > 0) entry = { type: "oauth2", scopes };
        else this.unsupported("OAuth2 authentication without scopes", root.name, root.__raw.type);
      } else if (scheme.type === "apiKey" && scheme.in === "header") {
        entry = { type: "api-key", in: "header", name: scheme.name };
      } else if (scheme.type === "noAuth") {
        entry = { type: "none" };
      } else {
        const detail = scheme.type === "apiKey" ? `apiKey in ${scheme.in}` : scheme.type === "http" ? `http ${scheme.scheme}` : scheme.type;
        this.unsupported(`Authentication scheme "${detail}"`, root.name, root.__raw.type);
      }
      if (entry && !result.some((r) => canonicalJson(r) === canonicalJson(entry))) result.push(entry);
    }
    return result;
  }

  // --- clients ------------------------------------------------------------

  private client(client: SdkClient, parent: Client | undefined): void {
    const target = client.__raw.type;
    const name = this.name(client.name, "Client", target);
    const existing = this.clientOrigins.get(name);
    if (existing !== undefined) {
      this.error("name-collision", { kind: "Client", first: existing, second: client.name, scope: "the service", name }, target);
      return;
    }
    this.clientOrigins.set(name, client.name);

    const endpoint = this.endpoint(client, parent);
    const descriptorClient: Client = {
      name,
      parent: parent?.name ?? null,
      docs: docsOf(client),
      endpoint,
      params: this.clientParams(client, name, parent),
      operations: [],
    };
    this.clients[name] = descriptorClient;

    for (const method of client.methods) {
      if (this.isExcluded(method)) continue;
      const op = this.operation(method, descriptorClient, parent !== undefined);
      if (op !== undefined) descriptorClient.operations.push(op.name);
    }
    for (const child of client.children ?? []) this.client(child, descriptorClient);
  }

  private isExcluded(method: Method): boolean {
    return method.__raw !== undefined && getClientOptionValue(this.sdk, method.__raw, EXCLUDE_OPTION) === true;
  }

  private endpoint(client: SdkClient, parent: Client | undefined): Client["endpoint"] {
    const param = client.clientInitialization.parameters.find(
      (p): p is SdkEndpointParameter => p.kind === "endpoint",
    );
    if (param === undefined) {
      if (parent !== undefined) return parent.endpoint;
      this.unsupported("A client without an endpoint", client.name, client.__raw.type);
      return { template: "{endpoint}", params: [] };
    }
    // Like the C#, Python and TS emitters, use the first variant: the declared
    // @server. TCGC appends a generic "{endpoint}" variant as an override.
    const type = param.type.kind === "union" ? param.type.variantTypes[0] : param.type;
    const params = type.templateArguments.map((arg) => {
      const p = this.httpParam(arg, `client ${client.name}`, "endpoint");
      p["client-param"] = true;
      return p;
    });
    this.checkUnique(
      params.map((p) => ({ name: p.name, label: p.wire })),
      "Endpoint parameters",
      `client ${client.name}`,
      client.__raw.type,
    );
    return { template: type.serverUrl, params };
  }

  /** Every HTTP parameter in `client` and its descendants that is bound to client parameter `param`. */
  private httpParamsFor(client: SdkClient, param: SdkMethodParameter): HttpParam[] {
    const found: HttpParam[] = [];
    const visit = (c: SdkClient) => {
      for (const method of c.methods) {
        if (this.isExcluded(method)) continue;
        for (const hp of method.operation.parameters) {
          if (hp.kind === "cookie" || !hp.onClient) continue;
          if (hp.correspondingMethodParams.some((m) => m === param || m.name === param.name)) found.push(hp);
        }
      }
      for (const child of c.children ?? []) visit(child);
    };
    visit(client);
    return found;
  }

  private clientParams(client: SdkClient, clientName: string, parent: Client | undefined): Param[] {
    const params: Param[] = [];
    for (const p of client.clientInitialization.parameters) {
      if (p.kind !== "method") continue;
      const http = this.httpParamsFor(client, p);
      // A client parameter no operation sends has no location; skip it.
      if (http.length === 0) continue;
      const param = this.httpParam(http[0], `client ${client.name}`);
      param.name = this.name(clientParamName(http[0], p.name), "Client parameter", p.__raw);
      // TCGC marks a client parameter optional when it has a default (api-version);
      // `required` describes the wire, so keep the HTTP parameter's optionality.
      param.docs = docsOf(p) ?? param.docs;
      param["client-param"] = true;
      const fallback = p.clientDefaultValue ?? http[0].clientDefaultValue;
      if (fallback !== undefined && param.constant === undefined) param.default = fallback as JsonValue;

      const inherited = this.resolveClientParam(parent, param.name);
      if (inherited !== undefined) {
        if (canonicalJson(inherited.param) === canonicalJson(param)) continue;
        this.warn("client-param-shadowed", { client: clientName, name: param.name, ancestor: inherited.client }, p.__raw);
      }
      params.push(param);
    }
    this.checkUnique(
      params.map((p) => ({ name: p.name, label: p.wire })),
      "Client parameters",
      `client ${client.name}`,
      client.__raw.type,
    );
    return params;
  }

  /** Descriptor spec section 3: own client first, then ancestors, nearest first. */
  private resolveClientParam(client: Client | undefined, name: string): { client: string; param: Param } | undefined {
    for (let c = client; c !== undefined; c = c.parent === null ? undefined : this.clients[c.parent]) {
      const param = c.params.find((p) => p.name === name);
      if (param !== undefined) return { client: c.name, param };
    }
    return undefined;
  }

  // --- operations ---------------------------------------------------------

  private operation(method: Method, client: Client, isSubClient: boolean): Operation | undefined {
    const target = method.__raw;
    const methodName = this.name(method.name, "Operation", target);
    const name = isSubClient ? `${client.name}-${methodName}` : methodName;
    const existing = this.operationOrigins.get(name);
    if (existing !== undefined) {
      this.error(
        "name-collision",
        { kind: "Operation", first: existing, second: method.crossLanguageDefinitionId, scope: "the service", name },
        target,
      );
      return undefined;
    }
    this.operationOrigins.set(name, method.crossLanguageDefinitionId);
    this.methodNames.set(method, name);

    const http = method.operation;
    const where = `operation ${method.crossLanguageDefinitionId}`;
    const params: (Param | ClientParamRef)[] = [];
    for (const hp of http.parameters) {
      if (hp.kind === "cookie") {
        this.unsupported("Cookie parameter", where, hp.__raw);
        continue;
      }
      if (hp.onClient) {
        const ref = this.name(clientParamName(hp, hp.correspondingMethodParams[0]?.name ?? hp.name), "Client parameter", hp.__raw);
        if (this.resolveClientParam(client, ref) === undefined) {
          this.unsupported(`Client parameter "${ref}" that no client declares`, where, hp.__raw);
        }
        params.push({ name: ref, "client-param": true });
      } else {
        params.push(this.httpParam(hp, where));
      }
    }

    const path = emptyRoute(this.addLiteralQuery(http, params, where, target));
    const body = this.body(http.bodyParam, where, params);
    const labels = params.map((p) => ({ name: p.name, label: "wire" in p ? p.wire : p.name }));
    if (body?.mode === "param") labels.push({ name: body.param.name, label: http.bodyParam?.name ?? body.param.name });
    this.checkUnique(labels, "Parameters", where, target);

    const paging = method.kind === "paging" || method.kind === "lropaging" ? this.paging(method, params, where) : null;
    const lro = method.kind === "lro" || method.kind === "lropaging" ? this.lro(method.lroMetadata, where, method) : null;
    const op: Operation = {
      name,
      wire: method.__raw?.name ?? method.name,
      client: client.name,
      kind: method.kind === "lropaging" ? "lro-paging" : method.kind,
      docs: docsOf(method),
      deprecated: method.__raw !== undefined && getDeprecationDetails(this.program, method.__raw) !== undefined,
      http: { method: http.verb.toLowerCase(), path },
      params,
      body,
      responses: this.responses(method, where),
      error: this.errorType(method, where),
      paging,
      lro,
    };
    this.operations[name] = op;
    return op;
  }

  /** TCGC leaves fixed query pairs from @route in the path, not in the HTTP parameters. */
  private addLiteralQuery(
    http: SdkHttpOperation,
    params: (Param | ClientParamRef)[],
    where: string,
    target: DiagnosticTarget | undefined,
  ): string {
    const i = http.path.indexOf("?");
    if (i < 0) return http.path;
    const query = http.path.slice(i + 1);
    if (/[{}#]/.test(query)) {
      this.unsupported("A route query with a template expression or fragment", where, target);
      return http.path;
    }
    const wires = new Set(http.parameters.filter((p) => p.kind === "query").map((p) => p.serializedName));
    for (const [wire, value] of new URLSearchParams(query)) {
      if (wires.has(wire)) {
        this.unsupported(`A literal query parameter "${wire}" that conflicts with another query parameter`, where, target);
        continue;
      }
      wires.add(wire);
      params.push({
        name: this.name(wire, "Literal query parameter", target),
        wire,
        in: "query",
        required: true,
        type: { kind: "string" },
        constant: value,
        "client-param": false,
        style: null,
      });
    }
    return http.path.slice(0, i);
  }

  // --- paging and LRO (descriptor spec sections 6-7) -----------------------

  private paging(
    method: Method & { pagingMetadata: PagingMetadata },
    params: (Param | ClientParamRef)[],
    where: string,
  ): Paging | null {
    const meta = method.pagingMetadata;
    const target = method.__raw;
    const itemPath = this.bodyPath(meta.pageItemsSegments ?? [], "Page items", where, target);
    if (itemPath === undefined || itemPath.length === 0) {
      this.unsupported("A paging operation without a page items property", where, target);
      return null;
    }
    const nextLink = meta.nextLinkSegments ?? [];
    const tokenParam = meta.continuationTokenParameterSegments ?? [];
    const tokenResponse = meta.continuationTokenResponseSegments ?? [];
    if (nextLink.length > 0 && (tokenParam.length > 0 || tokenResponse.length > 0)) {
      this.unsupported("Paging with both a next link and a continuation token", where, target);
      return null;
    }
    if (nextLink.length > 0) {
      const nextLinkPath = this.bodyPath(nextLink, "Next link", where, target);
      if (nextLinkPath === undefined) return null;
      if (meta.nextLinkVerb !== undefined && meta.nextLinkVerb !== "GET") {
        this.unsupported(`A ${meta.nextLinkVerb} next-link request`, where, target);
        return null;
      }
      const reinject: string[] = [];
      for (const segments of meta.nextLinkReInjectedParametersSegments ?? []) {
        const name = this.paramNameFor(method, segments, params);
        if (name === undefined) {
          this.unsupported("A re-injected next-link parameter that is not an operation parameter", where, target);
          return null;
        }
        if (!reinject.includes(name)) reinject.push(name);
      }
      const paging: Paging = {
        "item-path": itemPath,
        "next-link-path": nextLinkPath,
        "next-link-op": null,
        "next-link-reinject": reinject,
        continuation: null,
      };
      if (meta.nextLinkOperation !== undefined && meta.nextLinkOperation !== method) {
        this.pendingNextLinkOps.push({ paging, method, target: meta.nextLinkOperation });
      }
      return paging;
    }
    if (tokenParam.length > 0 && tokenResponse.length > 0) {
      const requestParam = this.paramNameFor(method, tokenParam, params);
      if (requestParam === undefined) {
        this.unsupported("A continuation token parameter that is not an operation parameter", where, target);
        return null;
      }
      const first = tokenResponse[0];
      let response: NonNullable<Paging["continuation"]>["response"];
      if (first.kind === "responseheader") {
        if (tokenResponse.length !== 1) {
          this.unsupported("A continuation token nested in a response header", where, target);
          return null;
        }
        response = { in: "header", header: (first as SdkServiceResponseHeader).serializedName };
      } else {
        const path = this.bodyPath(tokenResponse, "Continuation token", where, target);
        if (path === undefined) return null;
        response = { in: "body", path };
      }
      return {
        "item-path": itemPath,
        "next-link-path": null,
        "next-link-op": null,
        "next-link-reinject": [],
        continuation: { "request-param": requestParam, response },
      };
    }
    // Descriptor v1 paging needs a next link or a continuation token; a
    // single-page list has neither, so it is rejected rather than guessed.
    this.unsupported("A paging operation without a next link or continuation token", where, target);
    return null;
  }

  /** Canonical wire names, including for XML bodies decoded into the same logical wire map. */
  private bodyPath(
    segments: (SdkModelPropertyType | SdkServiceResponseHeader)[],
    label: string,
    where: string,
    target: DiagnosticTarget | undefined,
  ): string[] | undefined {
    const path: string[] = [];
    for (const segment of segments) {
      if (segment.kind === "responseheader") {
        this.unsupported(`${label} in a response header`, where, target);
        return undefined;
      }
      path.push(this.wireName(segment));
    }
    return path;
  }

  /**
   * The descriptor name of the operation parameter (or client parameter
   * reference) that carries the method parameter at the end of `segments`.
   */
  private paramNameFor(
    method: Method,
    segments: MethodParamSegment[],
    params: (Param | ClientParamRef)[],
  ): string | undefined {
    const leaf = segments[segments.length - 1];
    if (leaf === undefined) return undefined;
    const matches = (m: MethodParamSegment) => m === leaf || (leaf.kind === "method" && m.kind === "method" && m.name === leaf.name);
    const http = method.operation.parameters.find((hp) => hp.kind !== "cookie" && hp.correspondingMethodParams.some(matches));
    let name: string | undefined;
    if (http !== undefined && http.kind !== "cookie") {
      name = http.onClient
        ? kebabName(clientParamName(http, http.correspondingMethodParams[0]?.name ?? http.name))
        : kebabName(http.name);
    } else if (leaf.kind === "property") {
      name = kebabName(leaf.name);
    }
    return name !== undefined && params.some((p) => p.name === name) ? name : undefined;
  }

  private resolveNextLinkOps(): void {
    for (const { paging, method, target } of this.pendingNextLinkOps) {
      const name = this.methodNames.get(target);
      if (name === undefined) {
        this.unsupported(
          `Next-link operation "${target.crossLanguageDefinitionId}", which is not an operation of any client`,
          `operation ${method.crossLanguageDefinitionId}`,
          method.__raw,
        );
        continue;
      }
      paging["next-link-op"] = name;
    }
  }

  private lro(meta: SdkLroServiceMetadata, where: string, method: Method): Lro | null {
    const finalStateVia = this.finalStateVia(meta, method);
    if (finalStateVia === undefined) return null;
    const final = meta.finalResponse;
    let finalType: TypeRef | null = null;
    let resultPath: string[] | null = null;
    if (final !== undefined) {
      finalType = this.typeRef(final.result, where);
      const segments = final.resultSegments ?? [];
      if (segments.length > 0) resultPath = segments.map((s) => this.wireName(s));
    }
    return {
      "final-state-via": finalStateVia,
      "final-type": finalType,
      "result-path": resultPath,
      polling: { "default-interval-ms": DEFAULT_POLLING_INTERVAL_MS },
    };
  }

  /** Descriptor spec section 7: custom-operation-reference maps to operation-location with a warning; custom-link fails. */
  private finalStateVia(meta: SdkLroServiceMetadata, method: Method): FinalStateVia | undefined {
    const value = meta.finalStateVia as string;
    switch (value) {
      case "operation-location":
      case "azure-async-operation":
      case "location":
      case "original-uri":
        return value;
      case "custom-operation-reference":
        this.warn("lro-custom-operation-reference", { operation: method.crossLanguageDefinitionId }, method.__raw);
        return "operation-location";
      case "custom-link":
        this.error("lro-custom-link", { operation: method.crossLanguageDefinitionId }, method.__raw);
        return undefined;
      default:
        this.unsupported(`LRO final state "${value}"`, `operation ${method.crossLanguageDefinitionId}`, method.__raw);
        return undefined;
    }
  }

  private body(bp: SdkBodyParameter | undefined, where: string, params: (Param | ClientParamRef)[]): Body | null {
    if (bp === undefined) return null;
    const contentTypes = [...bp.contentTypes];
    const binary = isBinaryPayload(contentTypes);
    this.checkPayload(bp.type, contentTypes, where, bp.__raw);
    const corresponding = bp.correspondingMethodParams;
    // Same rule as the C#, Python and Go emitters: a model body that is not
    // exactly one method parameter of the body's own type is a spread body.
    const spread =
      bp.type.kind === "model" &&
      (corresponding.length !== 1 || corresponding[0].kind !== "method" || corresponding[0].type !== bp.type);
    if (!spread) {
      const source = corresponding[0] ?? bp;
      return {
        mode: "param",
        param: {
          name: this.name(source.name, "Body parameter", source.__raw),
          required: !source.optional,
          type: this.typeRef(bp.type, where, binary),
        },
        "content-types": contentTypes,
      };
    }
    const type = this.typeRef(bp.type, where, binary);
    const model = type.kind === "ref" ? this.types.get(type.name) : undefined;
    if (model?.kind === "model") {
      for (const prop of model.properties) {
        params.push({
          name: prop.name,
          wire: prop.wire,
          in: "body-property",
          required: prop.required,
          type: prop.type,
          docs: prop.docs,
          "client-param": false,
          style: null,
        });
      }
    }
    return { mode: "spread", type, "content-types": contentTypes };
  }

  private httpParam(hp: HttpParam, where: string, location?: "endpoint"): Param {
    let type: TypeRef;
    let constant: JsonValue | undefined;
    if (hp.type.kind === "constant") {
      type = this.typeRef(hp.type.valueType, where);
      constant = hp.type.value;
    } else if (hp.type.kind === "enumvalue") {
      type = this.typeRef(hp.type.enumType, where);
      constant = hp.type.value;
    } else {
      type = this.typeRef(hp.type, where);
    }
    const corresponding = hp.correspondingMethodParams[0];
    const fallback = hp.clientDefaultValue ?? corresponding?.clientDefaultValue;
    const prefix = hp.kind === "header" ? this.headerPrefix(hp.__raw, type, where) : undefined;
    const param: Param = {
      name: this.name(hp.name, "Parameter", hp.__raw),
      wire: hp.serializedName,
      in: location ?? hp.kind,
      required: !hp.optional,
      type: prefix?.type ?? type,
      ...(prefix !== undefined && { "header-prefix": prefix.value }),
      docs: docsOf(hp),
      "client-param": false,
      style: location === undefined ? this.style(hp) : null,
    };
    if (constant !== undefined) param.constant = constant;
    else if (fallback !== undefined) param.default = fallback as JsonValue;
    return param;
  }

  private headerPrefix(
    raw: TspModelProperty | undefined,
    type: TypeRef,
    where: string,
  ): { value: string; type: TypeRef } | undefined {
    // An overlay usually decorates the shared source property before it is spread into an envelope.
    for (let p = raw; p !== undefined; p = p?.sourceProperty) {
      // The TCGC getter is typed for operations, but also reads options on a ModelProperty target.
      const value = getClientOptionValue(this.sdk, p as unknown as TspOperation, HEADER_PREFIX_OPTION);
      if (value === undefined) continue;
      if (typeof value !== "string" || !/^[!#$%&'*+.^_`|~0-9A-Za-z-]+$/.test(value)) {
        this.unsupported(`An invalid header prefix "${String(value)}"`, where, raw);
        return undefined;
      }
      if (type.kind === "string") return { value, type: { kind: "dict", values: type } };
      if (type.kind === "dict" && type.values.kind === "string") return { value, type };
      this.unsupported("A prefixed header without a string or string dictionary type", where, raw);
      return undefined;
    }
    return undefined;
  }

  private style(hp: HttpParam): ParamStyle | null {
    const style: ParamStyle = {};
    if (unwrapNullable(hp.type).kind === "array") {
      const format = hp.kind === "path" ? undefined : hp.collectionFormat;
      // simple -> csv and form -> multi (exploded), as in the C#, Go and Rust emitters.
      style.collection = format === undefined || format === "simple" ? "csv" : format === "form" ? "multi" : format;
    }
    if (hp.kind === "path" && hp.allowReserved) style["allow-reserved"] = true;
    return Object.keys(style).length === 0 ? null : style;
  }

  private responses(method: Method, where: string): Response[] {
    const responses: Response[] = [];
    for (const r of method.operation.responses) {
      if (typeof r.statusCodes !== "number") {
        this.unsupported("A status code range", where, method.__raw);
        continue;
      }
      const contentTypes = [...(r.contentTypes ?? [])];
      const headers: ResponseHeader[] = r.headers.map((h) => {
        const type = this.typeRef(h.type, where);
        const prefix = this.headerPrefix(h.__raw, type, where);
        return {
          name: this.name(h.name, "Response header", h.__raw),
          wire: h.serializedName,
          type: prefix?.type ?? type,
          ...(prefix !== undefined && { "header-prefix": prefix.value }),
        };
      });
      this.checkUnique(
        headers.map((h) => ({ name: h.name, label: h.wire })),
        "Response headers",
        `${where} (status ${r.statusCodes})`,
        method.__raw,
      );
      const candidate: Response = {
        status: [r.statusCodes],
        type: r.type === undefined ? null : this.payloadRef(r.type, contentTypes, where, method.__raw),
        "content-types": contentTypes,
        headers,
      };
      // Responses that differ only in status code share one entry, as in the WC.2 fixtures.
      const key = canonicalJson({ ...candidate, status: [] });
      const same = responses.find((x) => canonicalJson({ ...x, status: [] }) === key);
      if (same !== undefined) {
        if (!same.status.includes(r.statusCodes)) same.status.push(r.statusCodes);
      } else {
        responses.push(candidate);
      }
    }
    if (responses.length === 0 && method.operation.responses.length === 0) {
      this.unsupported("An operation without a normal response", where, method.__raw);
    }
    return responses;
  }

  private errorType(method: Method, where: string): Operation["error"] {
    const typed = method.operation.exceptions.filter((e) => e.type !== undefined);
    const distinct = [...new Set(typed.map((e) => e.type as SdkType))];
    if (distinct.length === 0) return null;
    let chosen = distinct[0];
    if (distinct.length > 1) {
      chosen = (typed.find((e) => e.statusCodes === "*") ?? typed[0]).type as SdkType;
      const label = "name" in chosen ? String(chosen.name) : chosen.kind;
      this.warn("multiple-error-types", { operation: method.crossLanguageDefinitionId, chosen: label }, method.__raw);
    }
    if (chosen.kind === "model" && chosen.crossLanguageDefinitionId === AZURE_ERROR_RESPONSE) return null;
    return { type: this.typeRef(chosen, where) };
  }

  // --- types --------------------------------------------------------------

  private typeRef(type: SdkType, where: string, binary = false): TypeRef {
    const kind = type.kind;
    switch (kind) {
      case "boolean":
      case "safeint":
      case "uint64":
      case "integer":
      case "float32":
      case "unknown":
        return { kind };
      case "string":
        return this.stringRef(type);
      case "url":
        return { kind: "string", format: "url" };
      case "plainDate":
        return { kind: "date" };
      case "plainTime":
        return { kind: "time" };
      case "bytes":
        if (type.encode === "base64url") return { kind: "bytes", encoding: "base64url" };
        return { kind: "bytes", encoding: binary ? "binary" : "base64" };
      case "utcDateTime":
      case "offsetDateTime":
        switch (type.encode) {
          case "rfc3339":
          case "rfc3339-fixed-width":
          case "rfc7231":
            return { kind: "datetime", encoding: type.encode };
          case "unixTimestamp":
            return { kind: "datetime", encoding: "unix-timestamp", "wire-type": "integer" };
        }
        this.unsupported(`Datetime encoding "${type.encode}"`, where, type.__raw);
        return { kind: "unknown" };
      case "duration": {
        if (type.encode === "ISO8601") return { kind: "duration", encoding: "iso8601" };
        if (type.encode === "seconds" || type.encode === "milliseconds") {
          const wire = this.wireNumberKind(type.wireType);
          if (wire !== undefined) return { kind: "duration", encoding: type.encode, "wire-type": wire };
        }
        this.unsupported(`Duration encoding "${type.encode}" with wire type ${type.wireType?.kind}`, where, type.__raw);
        return { kind: "unknown" };
      }
      case "array":
        return { kind: "array", items: this.typeRef(type.valueType, where) };
      case "dict":
        return { kind: "dict", values: this.typeRef(type.valueType, where) };
      case "nullable":
        return { kind: "nullable", type: this.typeRef(type.type, where, binary) };
      case "constant":
        return { kind: "constant", value: type.value };
      case "enumvalue":
        return { kind: "constant", value: type.value };
      case "enum":
        this.registerEnum(type);
        return { kind: "ref", name: type.name };
      case "model":
        this.registerModel(type);
        return { kind: "ref", name: type.name };
      case "union":
        return { kind: "union", variants: type.variantTypes.map((v) => this.typeRef(v, where, binary)) };
      default:
        if (INT32_KINDS.has(kind)) return { kind: "int32" };
        if (INT64_KINDS.has(kind)) return { kind: "int64" };
        if (FLOAT64_KINDS.has(kind)) return { kind: "float64" };
        if (DECIMAL_KINDS.has(kind)) return { kind: "decimal" };
        this.unsupported(`Type kind "${kind}"`, where, type.__raw);
        return { kind: "unknown" };
    }
  }

  private wireNumberKind(wire: SdkType | undefined): "integer" | "float" | undefined {
    if (wire === undefined) return undefined;
    if (INTEGER_WIRE_KINDS.has(wire.kind)) return "integer";
    if (FLOAT_WIRE_KINDS.has(wire.kind)) return "float";
    return undefined;
  }

  private stringRef(type: SdkType): TypeRef {
    for (let t: SdkType | undefined = type; t !== undefined; t = "baseType" in t ? (t.baseType as SdkType | undefined) : undefined) {
      const id = "crossLanguageDefinitionId" in t ? t.crossLanguageDefinitionId : undefined;
      const format = id === undefined ? undefined : STRING_FORMATS[id];
      if (format !== undefined) return { kind: "string", format };
    }
    return { kind: "string" };
  }

  /** Returns false (after reporting) if another type already uses this name. */
  private claimTypeName(type: SdkModelType | SdkEnumType): boolean {
    const origin = this.typeOrigins.get(type.name);
    if (origin === type) return false;
    if (origin !== undefined) {
      const first = "crossLanguageDefinitionId" in origin ? origin.crossLanguageDefinitionId : type.name;
      this.error(
        "name-collision",
        { kind: "Type", first, second: type.crossLanguageDefinitionId, scope: "the service", name: type.name },
        type.__raw,
      );
      return false;
    }
    this.typeOrigins.set(type.name, type);
    return true;
  }

  private registerEnum(type: SdkEnumType): void {
    if (!this.claimTypeName(type)) return;
    const values = type.values.map((v) => ({
      name: this.name(v.name, "Enum value", v.__raw),
      value: v.value,
      docs: docsOf(v),
    }));
    this.checkUnique(
      values.map((v) => ({ name: v.name, label: String(v.value) })),
      "Enum values",
      `enum ${type.name}`,
      type.__raw,
    );
    this.types.set(type.name, {
      kind: "enum",
      name: type.name,
      docs: docsOf(type),
      "value-type": type.valueType.kind === "string" ? "string" : "number",
      extensible: !type.isFixed,
      values,
    });
  }

  private registerModel(type: SdkModelType): void {
    if (!this.claimTypeName(type)) return;
    const where = `model ${type.name}`;
    const placeholder: ModelType = {
      kind: "model",
      name: type.name,
      docs: docsOf(type),
      ...(type.serializationOptions.xml?.name && { xml: { name: type.serializationOptions.xml.name } }),
      properties: [],
      "additional-properties": null,
      base: null,
      discriminator: null,
      "discriminator-value": type.discriminatorValue ?? null,
      subtypes: {},
    };
    // Registered before its members, so recursive references terminate.
    this.types.set(type.name, placeholder);

    const chain: SdkModelType[] = [];
    for (let m: SdkModelType | undefined = type; m !== undefined; m = m.baseModel) chain.unshift(m);
    // Inherited properties first; a redeclared wire name replaces the base property in place.
    const byWire = new Map<string, SdkModelPropertyType>();
    for (const m of chain) {
      for (const p of m.properties) {
        if (p.kind !== "property" || this.isEnvelopeMetadata(p)) continue;
        byWire.set(this.wireName(p), p);
      }
    }
    placeholder.properties = [...byWire.values()].map((p) => this.property(p, where));
    this.checkUnique(
      placeholder.properties.map((p) => ({ name: p.name, label: p.wire })),
      "Properties",
      where,
      type.__raw,
    );

    const additional = chain.map((m) => m.additionalProperties).filter((x) => x !== undefined).pop();
    placeholder["additional-properties"] = additional === undefined ? null : this.typeRef(additional, where);
    if (type.baseModel !== undefined) {
      this.registerModel(type.baseModel);
      placeholder.base = type.baseModel.name;
    }
    if (type.discriminatorProperty !== undefined) {
      placeholder.discriminator = { property: this.name(type.discriminatorProperty.name, "Property", type.discriminatorProperty.__raw) };
    }
    for (const [value, subtype] of Object.entries(type.discriminatedSubtypes ?? {})) {
      this.registerModel(subtype);
      placeholder.subtypes[value] = subtype.name;
    }
  }

  /**
   * Response headers and status codes declared on a model never appear in a
   * body. `@path`/`@query` properties stay: TypeSpec serializes them in
   * response bodies and in nested or explicit `@body` models.
   */
  private isEnvelopeMetadata(p: SdkModelPropertyType): boolean {
    return p.__raw !== undefined && (isHeader(this.program, p.__raw) || isStatusCode(this.program, p.__raw));
  }

  /**
   * Payloads are JSON, XML, raw bytes or text. Other structured payloads would be serialized by
   * the runtime under the wrong content type, so they are rejected.
   */
  private checkPayload(type: SdkType, contentTypes: string[], where: string, target: DiagnosticTarget | undefined): void {
    if (contentTypes.length === 0 || contentTypes.some(isJsonContentType)) return;
    const kind = unwrapNullable(type).kind;
    if (kind === "bytes" || kind === "string" || kind === "constant") return;
    if (kind === "model" && contentTypes.some(isXmlContentType)) return;
    this.unsupported(`A ${kind} payload with content types ${contentTypes.join(", ")}`, where, target);
  }

  private payloadRef(type: SdkType, contentTypes: string[], where: string, target: DiagnosticTarget | undefined): TypeRef {
    this.checkPayload(type, contentTypes, where, target);
    return this.typeRef(type, where, isBinaryPayload(contentTypes));
  }

  private wireName(p: SdkModelPropertyType): string {
    return p.serializationOptions.json?.name ?? p.serializedName;
  }

  private property(p: SdkModelPropertyType, where: string): ModelProperty {
    const visibility = p.visibility;
    const xml = p.serializationOptions.xml;
    return {
      name: this.name(p.name, "Property", p.__raw),
      wire: this.wireName(p),
      type: this.typeRef(p.type, where),
      required: !p.optional,
      "read-only": visibility !== undefined && visibility.length > 0 && visibility.every((v) => v === Visibility.Read),
      docs: docsOf(p),
      ...(xml !== undefined && {
        xml: {
          name: xml.name || undefined,
          attribute: xml.attribute || undefined,
          unwrapped: xml.unwrapped || undefined,
          "item-name": xml.unwrapped ? undefined : xml.itemsName || undefined,
        },
      }),
    };
  }
}
