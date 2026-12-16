import { describe, expect, it } from "vitest";
import type { Operation } from "../src/descriptor.js";
import { codes, emit, emitValid } from "./helpers.js";

const ERR = "@cloazure/typespec-emitter/";

/** A versioned Azure.Core service with a widget resource and its status monitor. */
const azureCore = (ops: string) => `
using Azure.Core.Traits;
@service @versioned(V) @server("{endpoint}", "", { endpoint: url })
namespace S;
enum V { v1: "2024-01-01" }
alias Ops = Azure.Core.ResourceOperations<NoRepeatableRequests & NoConditionalRequests & NoClientRequestId>;
@resource("widgets") model Widget { @key("name") @visibility(Lifecycle.Read) name: string; size: int32; }
${ops}
`;

describe("paging", () => {
  it("maps next-link paging with wire-name paths", async () => {
    const { descriptor } = await emitValid(
      `
@service namespace S;
model Page {
  @pageItems @encodedName("application/json", "items") values: string[];
  @nextLink @encodedName("application/json", "@nextLink") next?: url;
}
@list op list(): Page;
`,
      { "api-version": "1" },
    );
    const op = descriptor.operations.list;
    expect(op.kind).toBe("paging");
    expect(op.paging).toEqual({
      "item-path": ["items"],
      "next-link-path": ["@nextLink"],
      "next-link-op": null,
      "next-link-reinject": [],
      continuation: null,
    });
  });

  it("maps Azure.Core resource lists", async () => {
    const { descriptor } = await emitValid(azureCore(`op list is Ops.ResourceList<Widget>;`));
    expect(descriptor.operations.list.paging).toEqual({
      "item-path": ["value"],
      "next-link-path": ["nextLink"],
      "next-link-op": null,
      "next-link-reinject": [],
      continuation: null,
    });
  });

  it("re-injects parameterized next-link parameters by descriptor name", async () => {
    const { descriptor } = await emitValid(
      `
@service namespace S;
model ListOptions { @query includePending?: boolean; }
model Page { @pageItems value: string[]; @nextLink nextLink?: Azure.Core.Legacy.parameterizedNextLink<[ListOptions.includePending]>; }
@list op list(...ListOptions): Page;
`,
      { "api-version": "1" },
    );
    expect(descriptor.operations.list.paging?.["next-link-reinject"]).toEqual(["include-pending"]);
  });

  it("maps header and body continuation tokens to the request parameter name", async () => {
    const { descriptor } = await emitValid(
      `
@service namespace S;
model HeaderPage { @pageItems value: string[]; @header("x-ms-continuation") @continuationToken token?: string; }
model BodyPage { @pageItems value: string[]; @continuationToken @encodedName("application/json", "@nextToken") nextToken?: string; }
@route("/h") @list op listHeader(@query @continuationToken maxPageToken?: string): HeaderPage;
@route("/b") @list op listBody(@query @continuationToken maxPageToken?: string): BodyPage;
`,
      { "api-version": "1" },
    );
    const paging = (op: Operation) => op.paging;
    expect(paging(descriptor.operations["list-header"])).toEqual({
      "item-path": ["value"],
      "next-link-path": null,
      "next-link-op": null,
      "next-link-reinject": [],
      continuation: { "request-param": "max-page-token", response: { in: "header", header: "x-ms-continuation" } },
    });
    expect(paging(descriptor.operations["list-body"])?.continuation).toEqual({
      "request-param": "max-page-token",
      response: { in: "body", path: ["@nextToken"] },
    });
  });

  it("rejects a paging operation without a next link or continuation token", async () => {
    const { descriptor, diagnostics } = await emit(
      `
@service namespace S;
model Page { @pageItems value: string[]; }
@list op list(): Page;
`,
      { "api-version": "1" },
    );
    expect(descriptor).toBeUndefined();
    const errs = diagnostics.filter((d) => d.severity === "error");
    expect(codes(errs)).toEqual([`${ERR}unsupported`]);
    expect(errs[0].message).toContain("without a next link or continuation token");
  });
});

describe("LRO", () => {
  it("maps Azure.Core create-or-replace and delete", async () => {
    const { descriptor } = await emitValid(
      azureCore(`
op createOrReplace is Ops.LongRunningResourceCreateOrReplace<Widget>;
op delete is Ops.LongRunningResourceDelete<Widget>;
op getStatus is Ops.GetResourceOperationStatus<Widget>;
`),
    );
    expect(descriptor.operations["create-or-replace"].kind).toBe("lro");
    expect(descriptor.operations["create-or-replace"].lro).toEqual({
      "final-state-via": "original-uri",
      "final-type": { kind: "ref", name: "Widget" },
      "result-path": null,
      polling: { "default-interval-ms": 1000 },
    });
    expect(descriptor.operations.delete.lro).toEqual({
      "final-state-via": "operation-location",
      "final-type": null,
      "result-path": null,
      polling: { "default-interval-ms": 1000 },
    });
  });

  /** A job service whose status monitor carries the result in `result`. */
  const jobs = (op: string) => `
@service @versioned(V) namespace S;
enum V { v1: "2024-01-01" }
@lroStatus enum JobState { @lroSucceeded Succeeded, Failed, Canceled, Running }
model Outcome { count: int32; }
model JobPage { @pageItems value: Outcome[]; @nextLink nextLink?: url; }
model JobStatus { id: string; status: JobState; @lroResult result?: Outcome; }
model PageStatus { id: string; status: JobState; @lroResult result?: JobPage; }
@route("/jobs/{id}/status") @get op getStatus(@path id: string, @query("api-version") apiVersion: string): JobStatus;
@route("/pages/{id}/status") @get op getPageStatus(@path id: string, @query("api-version") apiVersion: string): PageStatus;
${op}
`;

  it("maps an Operation-Location LRO with a nested result", async () => {
    const { descriptor } = await emitValid(
      jobs(
        `@route("/run") @post op run(@query("api-version") apiVersion: string): {@statusCode _: 202; @pollingLocation @header("Operation-Location") loc: ResourceLocation<JobStatus>};`,
      ),
    );
    expect(descriptor.operations.run.lro).toEqual({
      "final-state-via": "operation-location",
      "final-type": { kind: "ref", name: "Outcome" },
      "result-path": ["result"],
      polling: { "default-interval-ms": 1000 },
    });
  });

  it("maps lro-paging with paging describing the final result", async () => {
    const { descriptor } = await emitValid(
      jobs(
        `@route("/pages") @post @list op runPages(@query("api-version") apiVersion: string): JobPage | {@statusCode _: 202; @pollingLocation @header("Operation-Location") loc: ResourceLocation<PageStatus>};`,
      ),
    );
    const op = descriptor.operations["run-pages"];
    expect(op.kind).toBe("lro-paging");
    expect(op.paging).toEqual({
      "item-path": ["value"],
      "next-link-path": ["nextLink"],
      "next-link-op": null,
      "next-link-reinject": [],
      continuation: null,
    });
    expect(op.lro?.["final-type"]).toEqual({ kind: "ref", name: "JobPage" });
    expect(op.lro?.["result-path"]).toEqual(["result"]);
  });

  it("emits custom-operation-reference as operation-location with a warning", async () => {
    const { descriptor, warnings } = await emitValid(
      jobs(
        `@route("/jobs/{id}") @put @pollingOperation(getStatus, {id: RequestParameter<"id">}) op startJob(@path id: string, @query("api-version") apiVersion: string): {@statusCode _: 202; @body body: JobStatus};`,
      ),
    );
    expect(codes(warnings)).toEqual([`${ERR}lro-custom-operation-reference`]);
    expect(warnings[0].message).toContain("S.startJob");
    expect(descriptor.operations["start-job"].lro?.["final-state-via"]).toBe("operation-location");
  });

  it("fails on custom-link with a diagnostic naming the operation", async () => {
    const { descriptor, diagnostics } = await emit(
      jobs(
        `@route("/other") @post op startOther(@query("api-version") apiVersion: string): {@statusCode _: 202; @pollingLocation @header("x-ms-poll") poll: ResourceLocation<JobStatus>};`,
      ),
    );
    expect(descriptor).toBeUndefined();
    const errs = diagnostics.filter((d) => d.severity === "error");
    expect(codes(errs)).toEqual([`${ERR}lro-custom-link`]);
    expect(errs[0].message).toContain("S.startOther");
  });
});

describe("responses", () => {
  it("keeps a non-2xx normal response but excludes declared errors", async () => {
    const { descriptor, warnings } = await emitValid(
      `
@service namespace S;
@error model Forbidden { @statusCode _: 403; }
@head op exists(): { @statusCode _: 204; } | { @statusCode _: 404; } | Forbidden;
`,
      { "api-version": "1" },
    );
    expect(codes(warnings)).toEqual([]);
    expect(descriptor.operations.exists.responses.map((r) => r.status)).toEqual([[204, 404]]);
  });
});
