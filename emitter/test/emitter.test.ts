import { describe, expect, it } from "vitest";
import type { Descriptor, Param } from "../src/descriptor.js";
import { canonicalJson } from "../src/json.js";
import { ArmTester, assertValidDescriptor, codes, emit, emitValid, SPEC_OPTIONS, TEST_RP_NAMESPACE } from "./helpers.js";

const widgets = `
/** Widget service. */
@service(#{title: "Widget Service"})
@useAuth(OAuth2Auth<[{type: OAuth2FlowType.clientCredentials, tokenUrl: "https://login/token", scopes: ["https://widgets.test/.default"]}]>)
@server("{vaultBaseUrl}", "Vault endpoint", { vaultBaseUrl: url })
@versioned(Versions)
namespace W;

enum Versions { v1: "2024-01-01", v2: "2024-02-01" }

/** A widget. */
model Widget {
  @visibility(Lifecycle.Read) id: string;
  /** Display name. */
  displayName: string;
  kind?: string;
}

@error model WidgetError { code: string; message: string; }

/** Fetch a widget. */
op getWidget(
  @path widgetName: string,
  @path(#{allowReserved: true}) scope: string,
  @query("api-version") apiVersion: string,
  @query tags?: string[],
  @query(#{explode: true}) ids?: int32[],
  @header("x-ms-client-request-id") requestId?: string,
): {@body body: Widget; @header("ETag") eTag: eTag} | WidgetError;

@put op setWidget(
  @path widgetName: string,
  @query("api-version") apiVersion: string,
  @body parameters: Widget,
): {@statusCode _: 200; @body body: Widget} | {@statusCode _: 201; @body body: Widget} | WidgetError;

@post @route("/update") op updateWidget(@path widgetName: string, @query("api-version") apiVersion: string, ...Widget): Widget;

#deprecated "use getWidget"
op getLegacy(@query("api-version") apiVersion: string): void;

@post @route("/upload") op upload(
  @query("api-version") apiVersion: string,
  @header contentType: "application/octet-stream",
  @body data: bytes,
): void;

interface DeletedWidgets {
  op getDeletedWidget(@path widgetName: string, @query("api-version") apiVersion: string): Widget;
}
`;

describe("clients, operations and parameters", () => {
  it("emits a schema-valid descriptor for a representative service", async () => {
    const { descriptor: d, warnings } = await emitValid(widgets, { "service-id": "widgets.test" });
    expect(codes(warnings)).toEqual([]);
    expect(d["descriptor-version"]).toBe(1);
    expect(d.service).toEqual({
      id: "widgets.test",
      title: "Widget Service",
      "api-version": "2024-02-01",
      "api-versions": ["2024-01-01", "2024-02-01"],
      "resource-provider-namespace": TEST_RP_NAMESPACE,
      docs: "Widget service.",
    });
    expect(d.auth).toEqual([{ type: "oauth2", scopes: ["https://widgets.test/.default"] }]);
    expect(Object.keys(d.clients).sort()).toEqual(["deleted-widgets", "w-client"]);
    expect(d.provenance).toMatchObject(SPEC_OPTIONS);
  });

  it("emits the root client with endpoint, api-version client param and own operations", async () => {
    const { descriptor: d } = await emitValid(widgets);
    const root = d.clients["w-client"];
    expect(root.parent).toBeNull();
    expect(root.endpoint).toEqual({
      template: "{vaultBaseUrl}",
      params: [
        {
          name: "vault-base-url",
          wire: "vaultBaseUrl",
          in: "endpoint",
          required: true,
          type: { kind: "string", format: "url" },
          docs: undefined,
          "client-param": true,
          style: null,
        },
      ].map((p) => JSON.parse(JSON.stringify(p))),
    });
    expect(root.params).toEqual([
      {
        name: "api-version",
        wire: "api-version",
        in: "query",
        required: true,
        type: { kind: "string" },
        default: "2024-02-01",
        "client-param": true,
        style: null,
      },
    ]);
    expect(root.operations).toEqual(["get-widget", "set-widget", "update-widget", "get-legacy", "upload"]);
  });

  it("nests operation groups as sub-clients, inheriting client params and prefixing operation names", async () => {
    const { descriptor: d } = await emitValid(widgets);
    const sub = d.clients["deleted-widgets"];
    expect(sub.parent).toBe("w-client");
    expect(sub.params).toEqual([]);
    expect(sub.endpoint).toEqual(d.clients["w-client"].endpoint);
    expect(sub.operations).toEqual(["deleted-widgets-get-deleted-widget"]);
    const op = d.operations["deleted-widgets-get-deleted-widget"];
    expect(op.client).toBe("deleted-widgets");
    expect(op.wire).toBe("getDeletedWidget");
    expect(op.params).toContainEqual({ name: "api-version", "client-param": true });
  });

  it("emits path, query and header params with styles, constants and client-param references", async () => {
    const { descriptor: d } = await emitValid(widgets);
    const op = d.operations["get-widget"];
    expect(op).toMatchObject({
      wire: "getWidget",
      client: "w-client",
      kind: "basic",
      docs: "Fetch a widget.",
      deprecated: false,
      http: { method: "get", path: "/{widgetName}/{scope}" },
      body: null,
      error: { type: { kind: "ref", name: "WidgetError" } },
      paging: null,
      lro: null,
    });
    const byName = Object.fromEntries(op.params.map((p) => [p.name, p]));
    expect(Object.keys(byName)).toEqual(["widget-name", "scope", "api-version", "tags", "ids", "request-id", "accept"]);
    expect(byName["api-version"]).toEqual({ name: "api-version", "client-param": true });
    expect(byName["widget-name"]).toMatchObject({ wire: "widgetName", in: "path", required: true, style: null });
    expect(byName.scope).toMatchObject({ in: "path", style: { "allow-reserved": true } });
    expect(byName.tags).toMatchObject({ in: "query", required: false, style: { collection: "csv" } });
    expect(byName.ids).toMatchObject({ style: { collection: "multi" }, type: { kind: "array", items: { kind: "int32" } } });
    expect(byName["request-id"]).toMatchObject({ wire: "x-ms-client-request-id", in: "header", required: false });
    expect(byName.accept).toMatchObject({
      wire: "Accept",
      in: "header",
      required: true,
      type: { kind: "string" },
      constant: "application/json",
    });
    expect(op.responses).toEqual([
      {
        status: [200],
        type: { kind: "ref", name: "Widget" },
        "content-types": ["application/json"],
        headers: [{ name: "e-tag", wire: "ETag", type: { kind: "string", format: "eTag" } }],
      },
    ]);
  });

  it("emits param-mode bodies and merges responses that differ only in status", async () => {
    const { descriptor: d } = await emitValid(widgets);
    const op = d.operations["set-widget"];
    expect(op.http).toEqual({ method: "put", path: "/{widgetName}" });
    expect(op.body).toEqual({
      mode: "param",
      param: { name: "parameters", required: true, type: { kind: "ref", name: "Widget" } },
      "content-types": ["application/json"],
    });
    expect(op.params.find((p) => p.name === "content-type")).toMatchObject({
      wire: "Content-Type",
      constant: "application/json",
    });
    expect(op.responses).toEqual([
      { status: [200, 201], type: { kind: "ref", name: "Widget" }, "content-types": ["application/json"], headers: [] },
    ]);
  });

  it("preserves the MergePatchUpdate media type and projected property types", async () => {
    const { descriptor } = await emitValid(
      `
      @service namespace PatchTest;
      model Widget { title: string; note?: string; }
      @patch op updateWidget(@body widget: MergePatchUpdate<Widget>): Widget;
    `,
      { "api-version": "2024-01-01" },
    );
    const operation = descriptor.operations["update-widget"];
    expect(operation.body).toMatchObject({
      mode: "param",
      "content-types": ["application/merge-patch+json"],
      param: { type: { kind: "ref", name: "WidgetMergePatchUpdate" } },
    });
    expect(operation.params).toContainEqual(
      expect.objectContaining({ in: "header", wire: "Content-Type", constant: "application/merge-patch+json" }),
    );
    expect(descriptor.types.WidgetMergePatchUpdate).toMatchObject({
      kind: "model",
      properties: expect.arrayContaining([
        expect.objectContaining({ name: "title", required: false, type: { kind: "string" } }),
        expect.objectContaining({ name: "note", required: false, type: { kind: "nullable", type: { kind: "string" } } }),
      ]),
    });
  });

  it("emits spread bodies with body-property params", async () => {
    const { descriptor: d } = await emitValid(widgets);
    const op = d.operations["update-widget"];
    expect(op.body?.mode).toBe("spread");
    const bodyType = op.body?.mode === "spread" ? op.body.type : undefined;
    expect(bodyType?.kind).toBe("ref");
    const props = op.params.filter((p): p is Param => "in" in p && p.in === "body-property");
    expect(props.map((p) => [p.name, p.wire, p.required])).toEqual([
      ["display-name", "displayName", true],
      ["kind", "kind", false],
    ]);
    expect(props[0].docs).toBe("Display name.");
  });

  it("emits binary bodies, void responses and deprecation", async () => {
    const { descriptor: d } = await emitValid(widgets);
    expect(d.operations.upload.body).toEqual({
      mode: "param",
      param: { name: "data", required: true, type: { kind: "bytes", encoding: "binary" } },
      "content-types": ["application/octet-stream"],
    });
    expect(d.operations.upload.responses).toEqual([{ status: [204], type: null, "content-types": [], headers: [] }]);
    expect(d.operations["get-legacy"].deprecated).toBe(true);
  });

  it("is deterministic and canonical", async () => {
    const first = await emit(widgets);
    const second = await emit(widgets);
    expect(first.text).toBeDefined();
    expect(second.text).toBe(first.text);
    expect(canonicalJson(JSON.parse(first.text!))).toBe(first.text);
  });

  it("honours the api-version option", async () => {
    const { descriptor: d } = await emitValid(widgets, { "api-version": "2024-01-01" });
    expect(d.service["api-version"]).toBe("2024-01-01");
    expect(d.service["api-versions"]).toEqual(["2024-01-01", "2024-02-01"]);
    expect(d.clients["w-client"].params[0].default).toBe("2024-01-01");
  });

  it("emits one descriptor per declared version for api-version all", async () => {
    const { outputs, diagnostics } = await emit(
      `${widgets}
@added(Versions.v2) @route("/v2") op ping(@query("api-version") apiVersion: string): void;
`,
      { "service-id": "widgets.test", "api-version": "all" },
    );
    expect(diagnostics.filter((d) => d.severity === "error")).toEqual([]);
    expect([...outputs.keys()]).toEqual(["widgets.test/2024-01-01.json", "widgets.test/2024-02-01.json"]);
    const [v1, v2] = [...outputs.values()].map((t) => JSON.parse(t) as Descriptor);
    for (const d of [v1, v2]) assertValidDescriptor(d);
    expect([v1.service["api-version"], v2.service["api-version"]]).toEqual(["2024-01-01", "2024-02-01"]);
    expect(v1.service["api-versions"]).toEqual(v2.service["api-versions"]);
    expect(v1.operations.ping).toBeUndefined();
    expect(v2.operations.ping).toBeDefined();
  });

  it("records the overlay path and git blob in provenance", async () => {
    const blob = "07f532949e24950ce522a1b383f41913994783ff";
    const { descriptor: d } = await emitValid(widgets, { "overlay-path": "widgets.test/client.tsp", "overlay-git-blob": blob });
    expect(d.provenance.overlay).toEqual({ path: "widgets.test/client.tsp", "git-blob": blob });
    const { descriptor: without } = await emitValid(widgets);
    expect(without.provenance).not.toHaveProperty("overlay");
  });

  it("applies @clientName scoped to clojure", async () => {
    const { descriptor: d } = await emitValid(`${widgets}
@@clientName(W.getWidget, "fetchWidget", "clojure");
@@clientName(Widget.displayName, "title", "clojure");
@@clientName(W.getWidget::parameters.widgetName, "id", "python");
`);
    expect(d.operations["fetch-widget"].wire).toBe("getWidget");
    expect(d.operations["get-widget"]).toBeUndefined();
    expect(d.operations["fetch-widget"].params.map((p) => p.name)).toContain("widget-name");
    const widget = d.types.Widget;
    expect(widget.kind === "model" && widget.properties.map((p) => [p.name, p.wire])).toContainEqual([
      "title",
      "displayName",
    ]);
  });

  it("maps Azure.Core ErrorResponse to the generic error shape", async () => {
    const { descriptor: d } = await emitValid(`
@service namespace S;
model Thing { name: string; }
op get(): Thing | Azure.Core.Foundations.ErrorResponse;
`, { "api-version": "1" });
    expect(d.operations.get.error).toBeNull();
    expect(d.types.ErrorResponse).toBeUndefined();
    expect(d.auth).toEqual([{ type: "none" }]);
  });

  it("emits api-key auth", async () => {
    const { descriptor: d } = await emitValid(`
@service @useAuth(ApiKeyAuth<ApiKeyLocation.header, "x-api-key">) namespace S;
op ping(): void;
`, { "api-version": "1.0" });
    expect(d.auth).toEqual([{ type: "api-key", in: "header", name: "x-api-key" }]);
  });

  it("uses the api-version option for an unversioned service", async () => {
    const { descriptor: d } = await emitValid(
      `@service namespace S; op ping(): void;`,
      { "api-version": "2020-01-01" },
    );
    expect(d.service["api-version"]).toBe("2020-01-01");
    expect(d.service["api-versions"]).toEqual(["2020-01-01"]);
    expect(d.clients["s-client"].endpoint).toMatchObject({ template: "{endpoint}" });
  });
});

describe("resource provider namespace (ADR 0028)", () => {
  const ERR = "@cloazure/typespec-emitter/resource-provider-namespace";
  const arm = (decorator: string) => `
${decorator}
@service(#{ title: "Contoso Widgets" })
@versioned(Versions)
namespace Contoso.Widgets;
enum Versions { v2024_01_01: "2024-01-01" }
interface Operations extends Azure.ResourceManager.Operations {}
`;
  const dataPlane = `
@service namespace S;
@route("/x") op get(): void;
`;
  async function errorsOf(code: string, options: Record<string, string | undefined>) {
    const result = await emit(code, options, ArmTester);
    expect(result.text).toBeUndefined();
    return result.diagnostics.filter((d) => d.severity === "error");
  }

  const clientOption = (value: string, scope = "clojure") => `
#suppress "@azure-tools/typespec-client-generator-core/client-option" "cloazure resource provider namespace"
@@clientOption(S, "resource-provider-namespace", "${value}", "${scope}");
`;

  it("records the resource-provider-namespace option for a data-plane service", async () => {
    const { descriptor: d } = await emitValid(dataPlane, {
      "api-version": "1",
      "resource-provider-namespace": "Dynatrace.Observability",
    });
    expect(d.service["resource-provider-namespace"]).toBe("Dynatrace.Observability");
  });

  it("accepts lower-case segments", async () => {
    const { descriptor: d } = await emitValid(dataPlane, {
      "api-version": "1",
      "resource-provider-namespace": "microsoft.insights",
    });
    expect(d.service["resource-provider-namespace"]).toBe("microsoft.insights");
  });

  it("takes a data-plane namespace from a clojure-scoped @clientOption in TypeSpec", async () => {
    const { descriptor: d, warnings } = await emitValid(dataPlane + clientOption("Microsoft.Widgets"), {
      "api-version": "1",
      "resource-provider-namespace": undefined,
    });
    expect(d.service["resource-provider-namespace"]).toBe("Microsoft.Widgets");
    expect(codes(warnings)).toEqual([]);
  });

  it("ignores a @clientOption scoped to another language", async () => {
    const errs = await errorsOf(dataPlane + clientOption("Microsoft.Widgets", "python"), {
      "api-version": "1",
      "resource-provider-namespace": undefined,
    });
    expect(codes(errs)).toEqual([ERR]);
    expect(errs[0].message).toContain("has no resource provider namespace");
  });

  it("derives the namespace from @armProviderNamespace for an ARM service", async () => {
    const { descriptor: d } = await emitValid(
      arm(`@armProviderNamespace("Microsoft.ContosoWidgets")`),
      { "resource-provider-namespace": undefined },
      ArmTester,
    );
    expect(d.service["resource-provider-namespace"]).toBe("Microsoft.ContosoWidgets");
  });

  it("uses the TypeSpec namespace when @armProviderNamespace has no argument", async () => {
    const { descriptor: d } = await emitValid(
      arm("@armProviderNamespace"),
      { "resource-provider-namespace": undefined },
      ArmTester,
    );
    expect(d.service["resource-provider-namespace"]).toBe("Contoso.Widgets");
  });

  it("fails when both the option and @armProviderNamespace are present, even if equal", async () => {
    const errs = await errorsOf(arm(`@armProviderNamespace("Microsoft.ContosoWidgets")`), {
      "resource-provider-namespace": "Microsoft.ContosoWidgets",
    });
    expect(codes(errs)).toEqual([ERR]);
    expect(errs[0].message).toContain(
      'the resource-provider-namespace option "Microsoft.ContosoWidgets", @armProviderNamespace "Microsoft.ContosoWidgets"',
    );
  });

  it("fails when both the option and a @clientOption are present", async () => {
    const errs = await errorsOf(dataPlane + clientOption("Microsoft.Widgets"), {
      "api-version": "1",
      "resource-provider-namespace": "Microsoft.Widgets",
    });
    expect(codes(errs)).toEqual([ERR]);
    expect(errs[0].message).toContain('@clientOption("resource-provider-namespace") "Microsoft.Widgets"');
  });

  it("fails when no source is present", async () => {
    const errs = await errorsOf(dataPlane, { "api-version": "1", "resource-provider-namespace": undefined });
    expect(codes(errs)).toEqual([ERR]);
    expect(errs[0].message).toContain("has no resource provider namespace");
  });

  it("rejects a malformed option, @clientOption or @armProviderNamespace value", async () => {
    for (const value of ["KeyVault", "Microsoft..KeyVault", "Microsoft.Key-Vault", "1Microsoft.KeyVault"]) {
      const errs = await errorsOf(dataPlane, { "api-version": "1", "resource-provider-namespace": value });
      expect(codes(errs), value).toEqual([ERR]);
      expect(errs[0].message).toContain(`"${value}" (from the resource-provider-namespace option)`);
    }
    const decorated = await errorsOf(dataPlane + clientOption("Widgets"), {
      "api-version": "1",
      "resource-provider-namespace": undefined,
    });
    expect(codes(decorated)).toEqual([ERR]);
    expect(decorated[0].message).toContain('(from @clientOption("resource-provider-namespace"))');
    const errs = await errorsOf(arm(`@armProviderNamespace("Microsoft.Contoso-Widgets")`), {
      "resource-provider-namespace": undefined,
    });
    expect(codes(errs)).toEqual([ERR]);
    expect(errs[0].message).toContain("(from @armProviderNamespace)");
  });
});
describe("client parameter shadowing (descriptor spec section 3)", () => {
  it("warns when a sub-client declares a client param that differs from its ancestor's", async () => {
    const { descriptor: d, warnings } = await emitValid(`
@service namespace S;
model ParentOptions { region: string; }
model ChildOptions { region: string; }
op ping(@query region: string): void;
@route("/child") interface Child { op pong(@header("x-region") region: string): void; }
@@clientInitialization(S, {parameters: ParentOptions});
@@clientInitialization(S.Child, {parameters: ChildOptions});
`, { "api-version": "1" });
    expect(d.clients["s-client"].params).toMatchObject([{ name: "region", in: "query", wire: "region" }]);
    expect(d.clients.child.params).toMatchObject([{ name: "region", in: "header", wire: "x-region" }]);
    expect(d.operations["child-pong"].params).toEqual([{ name: "region", "client-param": true }]);
    expect(codes(warnings)).toEqual(["@cloazure/typespec-emitter/client-param-shadowed"]);
    expect(warnings[0].message).toContain('Client "child"');
    expect(warnings[0].message).toContain('ancestor client "s-client"');
  });
});
