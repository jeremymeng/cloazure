import { resolve } from "node:path";
import { createTester } from "@typespec/compiler/testing";
import { describe, expect, it } from "vitest";
import { emit, emitValid } from "./helpers.js";

const XmlTester = createTester(resolve(import.meta.dirname, ".."), {
  libraries: ["@typespec/http", "@typespec/xml"],
}).importLibraries().using("Http", "Xml");

describe("Storage wire metadata", () => {
  it("keeps XML serialization separate from canonical paging paths and JSON names", async () => {
    const { descriptor } = await emitValid(`
@service namespace S;

@Xml.name("Entry")
model Item {
  @Xml.attribute @Xml.name("Id") id: string;
  @Xml.name("Metadata") metadata?: Record<string>;
  @Xml.name("Timestamp") @encode("rfc3339-fixed-width") expires: utcDateTime;
}

model StringEncoded {
  @Xml.attribute @Xml.name("Encoded") encoded?: boolean;
  @Xml.unwrapped content?: string;
}

@Xml.name("EnumerationResults")
model Page {
  @pageItems @Xml.name("Entries") @encodedName("application/json", "items") entries: Item[];
  @Xml.unwrapped @Xml.name("Label") labels?: string[];
  @Xml.name("Notes") notes?: string[];
  @Xml.name("Prefix") prefix?: StringEncoded;
  @continuationToken @Xml.name("NextMarker") @encodedName("application/json", "next") marker?: string;
}

@get @list @route("?comp=list")
op list(@query @continuationToken marker?: string): {
  @header contentType: "application/xml";
  @body body: Page;
};

@post @route("/entries")
op create(@header contentType: "text/xml", @body body: Item): void;

@get @route("/arrow")
op download(): {
  @header contentType: "application/vnd.apache.arrow.stream" | "application/xml";
  @body body: bytes;
};
`, { "api-version": "1" }, XmlTester);
    const page = descriptor.types.Page;
    const item = descriptor.types.Item;
    const encoded = descriptor.types.StringEncoded;
    expect(page).toMatchObject({ kind: "model", xml: { name: "EnumerationResults" } });
    expect(item).toMatchObject({ kind: "model", xml: { name: "Entry" } });
    if (page.kind !== "model" || item.kind !== "model" || encoded.kind !== "model") throw new Error("Expected models");
    expect(page.properties).toMatchObject([
      { wire: "items", xml: { name: "Entries", "item-name": "Entry" }, type: { kind: "array" } },
      { wire: "labels", xml: { name: "Label", unwrapped: true }, type: { kind: "array" } },
      { wire: "notes", xml: { name: "Notes", "item-name": "string" }, type: { kind: "array" } },
      { wire: "prefix", xml: { name: "Prefix" }, type: { kind: "ref", name: "StringEncoded" } },
      { wire: "next", xml: { name: "NextMarker" } },
    ]);
    expect(page.properties[1].xml).not.toHaveProperty("item-name");
    expect(item.properties).toMatchObject([
      { wire: "id", xml: { name: "Id", attribute: true } },
      { wire: "metadata", xml: { name: "Metadata" }, type: { kind: "dict", values: { kind: "string" } } },
      { wire: "expires", type: { kind: "datetime", encoding: "rfc3339-fixed-width" } },
    ]);
    expect(encoded.properties).toMatchObject([
      { wire: "encoded", xml: { name: "Encoded", attribute: true }, type: { kind: "boolean" } },
      { wire: "content", xml: { unwrapped: true }, type: { kind: "string" } },
    ]);
    const list = descriptor.operations.list;
    expect(list.responses[0]["content-types"]).toEqual(["application/xml"]);
    expect(list.paging).toMatchObject({
      "item-path": ["items"],
      continuation: { "request-param": "marker", response: { in: "body", path: ["next"] } },
    });
    expect(descriptor.operations.create.body?.["content-types"]).toEqual(["text/xml"]);
    expect(descriptor.operations.download.responses[0]).toMatchObject({
      "content-types": ["application/vnd.apache.arrow.stream", "application/xml"],
      type: { kind: "bytes", encoding: "binary" },
    });
  });

    describe("operation exclusion", () => {
      const batch = `
  @service @versioned(V) namespace S;
  enum V { v1: "1", v2: "2" }
  model Options { region: string; }
  model Batch { part: HttpPart<string>; }

  @get @route("/health")
  op health(): void;

  @route("/blobs")
  interface Blobs {
    @post @route("/batch")
    op submitBatch(@query region: string, @header contentType: "multipart/mixed", @multipartBody body: Batch): void;
  }

  @@clientInitialization(Blobs, {parameters: Options});
  @@scope(Blobs.submitBatch, "!rust,!cpp");
  `;

      it("omits an excluded multipart operation before validation and client parameter discovery", async () => {
        const { descriptor, warnings } = await emitValid(batch + `
  #suppress "@azure-tools/typespec-client-generator-core/client-option" "Cloazure operation exclusion"
  @@clientOption(Blobs.submitBatch, "exclude", true, "clojure");
  `, { "api-version": "1" });
        expect(warnings.map((d) => d.code)).toEqual([]);
        expect(Object.keys(descriptor.operations)).toEqual(["health"]);
        expect(descriptor.clients.blobs.operations).toEqual([]);
        expect(descriptor.clients.blobs.params).toEqual([]);
        expect(descriptor.types).not.toHaveProperty("Batch");
      });

      it.each([
        ["true", "java"],
        ["false", "clojure"],
        ['"true"', "clojure"],
      ])("does not exclude an operation for exclude=%s scoped to %s", async (value, scope) => {
        const { descriptor, diagnostics } = await emit(batch + `
  #suppress "@azure-tools/typespec-client-generator-core/client-option" "Cloazure operation exclusion"
  @@clientOption(Blobs.submitBatch, "exclude", ${value}, "${scope}");
  `, { "api-version": "1" });
        expect(descriptor).toBeUndefined();
        expect(diagnostics.map((d) => `${d.code}: ${d.message}`))
          .toEqual([expect.stringMatching(/^@cloazure\/typespec-emitter\/unsupported: .*multipart\/mixed/)]);
      });
    });

  it("lifts literal query pairs and binds a projected x-ms-version header through api-version", async () => {
    const { descriptor } = await emitValid(`
@service @versioned(V) namespace S;
enum V { old: "2025-01-01", current: "2026-01-01" }
alias VersionHeader = { @apiVersion @header("x-ms-version") version: string; };
@get @route("?comp=list&restype=share")
op list(...VersionHeader, @query marker?: string): void;
@get @route("/messages?peekonly=true")
op peek(...VersionHeader): void;
`, { "api-version": "2025-01-01" });
    const list = descriptor.operations.list;
    expect(list.http.path).toBe("");
    expect(list.params).toEqual([
      { name: "api-version", "client-param": true },
      expect.objectContaining({ name: "marker", in: "query" }),
      { name: "comp", wire: "comp", in: "query", type: { kind: "string" }, constant: "list", required: true, "client-param": false, style: null },
      { name: "restype", wire: "restype", in: "query", type: { kind: "string" }, constant: "share", required: true, "client-param": false, style: null },
    ]);
    const peek = descriptor.operations.peek;
    expect(peek.http.path).toBe("/messages");
    expect(peek.params[1]).toMatchObject({ name: "peekonly", constant: "true" });
    expect(descriptor.clients[list.client].params).toMatchObject([
      { name: "api-version", wire: "x-ms-version", in: "header", default: "2025-01-01" },
    ]);
  });

  it("emits routeless and query-only routes as an empty path", async () => {
    const { descriptor } = await emitValid(`
@service @server("{url}", "Resource URL", { url: url }) namespace S;
@put op create(): void;
@get @route("?") op get(): void;
@get @route("?comp=metadata") op props(): void;
@get @route("/children") op children(): void;
`, { "api-version": "1" });
    expect(Object.fromEntries(Object.values(descriptor.operations).map((o) => [o.name, o.http.path]))).toEqual({
      create: "", get: "", props: "", children: "/children",
    });
  });

  it("rejects a query wire collision with a literal route parameter", async () => {
    const { descriptor, diagnostics } = await emit(`
@service namespace S;
@get @route("/things?comp=list")
op list(@query("comp") component?: string): void;
`, { "api-version": "1" });
    expect(descriptor).toBeUndefined();
    expect(diagnostics.map((d) => d.message)).toContainEqual(expect.stringContaining('literal query parameter "comp" that conflicts'));
  });

  it("maps a clojure-scoped prefix on a shared header to request and response dictionaries", async () => {
    const { descriptor } = await emitValid(`
@service namespace S;
alias MetadataHeaders = { @header("x-ms-meta") metadata?: string; };
alias OtherHeaders = { @header("x-ms-other") other?: string; };
#suppress "@azure-tools/typespec-client-generator-core/client-option" "Emitter header collection"
@@clientOption(MetadataHeaders.metadata, "collectionHeaderPrefix", "x-ms-meta-", "clojure");
#suppress "@azure-tools/typespec-client-generator-core/client-option" "Different SDK"
@@clientOption(OtherHeaders.other, "collectionHeaderPrefix", "x-ms-other-", "java");
@put @route("/things")
op set(...MetadataHeaders, ...OtherHeaders): void;
@get @route("/things")
op get(): { @statusCode statusCode: 200; ...MetadataHeaders; ...OtherHeaders; };
`, { "api-version": "1" });
    const metadata = {
      name: "metadata", wire: "x-ms-meta", "header-prefix": "x-ms-meta-",
      type: { kind: "dict", values: { kind: "string" } },
    };
    const other = { name: "other", wire: "x-ms-other", type: { kind: "string" } };
    expect(descriptor.operations.set.params).toMatchObject([metadata, other]);
    expect(descriptor.operations.get.responses[0].headers).toEqual([metadata, other]);
  });
});
