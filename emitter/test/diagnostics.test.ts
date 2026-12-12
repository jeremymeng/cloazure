import { describe, expect, it } from "vitest";
import { codes, emit } from "./helpers.js";

const ERR = "@cloazure/typespec-emitter/";

async function errors(code: string, options: Record<string, string> = { "api-version": "1" }) {
  const result = await emit(code, options);
  expect(result.text).toBeUndefined();
  const errs = result.diagnostics.filter((d) => d.severity === "error");
  return { codes: codes(errs), messages: errs.map((d) => d.message) };
}

describe("emitter diagnostics", () => {
  it("fails when two properties of one model map to the same name", async () => {
    const e = await errors(`
@service namespace S;
model M { fooBar: string; foo_bar: string; }
op get(): M;
`);
    expect(e.codes).toEqual([`${ERR}name-collision`]);
    expect(e.messages[0]).toContain('Properties "fooBar" and "foo_bar" in model M both map to the name "foo-bar"');
  });

  it("fails when two params of one operation map to the same name", async () => {
    const e = await errors(`
@service namespace S;
op get(@query fooBar: string, @header("foo-bar") foo_bar: string): void;
`);
    expect(e.codes).toEqual([`${ERR}name-collision`]);
    expect(e.messages[0]).toContain('both map to the name "foo-bar"');
  });

  it("fails when a spread body property collides with a header param", async () => {
    const e = await errors(`
@service namespace S;
model Thing { contentType?: string; }
op put(...Thing): void;
`);
    expect(e.codes).toEqual([`${ERR}name-collision`]);
    expect(e.messages[0]).toContain('"content-type"');
  });

  it("fails when two operations map to the same name", async () => {
    const e = await errors(`
@service namespace S;
@route("/a") op getThing(): void;
@route("/b") op get_thing(): void;
`);
    expect(e.codes).toEqual([`${ERR}name-collision`]);
    expect(e.messages[0]).toContain('both map to the name "get-thing"');
  });

  it("fails when two types share a name", async () => {
    const e = await errors(`
@service namespace S;
namespace A { model M { a: string; } }
namespace B { model M { b: string; } }
@route("/a") op a(): A.M;
@route("/b") op b(): B.M;
`);
    expect(e.codes).toContain(`${ERR}name-collision`);
  });

  it("fails when a name has no letters or digits", async () => {
    const e = await errors(`
@service namespace S;
model M { \`$_\`: string; }
op get(): M;
`);
    expect(e.codes).toEqual([`${ERR}invalid-name`]);
  });

  it("requires a valid service-id", async () => {
    const e = await errors(`@service namespace S; op ping(): void;`, { "api-version": "1", "service-id": "Bad_Id" });
    expect(e.codes).toEqual([`${ERR}invalid-service-id`]);
  });

  it("requires the spec source options instead of inventing provenance", async () => {
    const e = await errors(`@service namespace S; op ping(): void;`, {
      "api-version": "1",
      "spec-repo": "",
      "spec-directory": "",
    });
    expect(e.codes).toEqual([`${ERR}invalid-provenance`, `${ERR}invalid-provenance`]);
    expect(e.messages.join("\n")).toContain("spec-repo");
    expect(e.messages.join("\n")).toContain("spec-directory");
  });

  it("requires spec-commit to be a full lower-case commit SHA", async () => {
    const e = await errors(`@service namespace S; op ping(): void;`, { "api-version": "1", "spec-commit": "abc123" });
    expect(e.codes).toEqual([`${ERR}invalid-provenance`]);
    expect(e.messages[0]).toContain('"abc123"');
  });

  it("requires api-version for an unversioned service", async () => {
    const e = await errors(`@service namespace S; op ping(): void;`, {});
    expect(e.codes).toEqual([`${ERR}missing-api-version`]);
  });

  it("rejects an api-version the service does not declare", async () => {
    const e = await errors(
      `@service @versioned(V) namespace S; enum V { v1: "2024-01-01" } op ping(@query("api-version") v: string): void;`,
      { "api-version": "1999-01-01" },
    );
    expect(e.codes).toContain(`${ERR}missing-api-version`);
  });

  it("requires the overlay options together and well-formed", async () => {
    const ping = `@service namespace S; op ping(): void;`;
    const pair = await errors(ping, { "api-version": "1", "overlay-path": "s/client.tsp" });
    expect(pair.codes).toEqual([`${ERR}invalid-provenance`]);
    expect(pair.messages[0]).toContain("set together");
    const blob = "0123456789abcdef0123456789abcdef01234567";
    for (const path of ["/s/client.tsp", "../s/client.tsp", "s\\client.tsp", "s/./client.tsp"]) {
      const bad = await errors(ping, { "api-version": "1", "overlay-path": path, "overlay-git-blob": blob });
      expect(bad.messages, path).toEqual([expect.stringContaining("overlay-path")]);
    }
    const badBlob = await errors(ping, { "api-version": "1", "overlay-path": "s/client.tsp", "overlay-git-blob": "ABC" });
    expect(badBlob.messages).toEqual([expect.stringContaining("overlay-git-blob")]);
  });

  it("requires api-version for an unversioned service even with api-version all", async () => {
    const e = await errors(`@service namespace S; op ping(): void;`, { "api-version": "all" });
    expect(e.codes).toEqual([`${ERR}missing-api-version`]);
  });

  it("rejects unsupported auth schemes", async () => {
    const e = await errors(`@service @useAuth(BearerAuth) namespace S; op ping(): void;`);
    expect(e.codes).toEqual([`${ERR}unsupported`]);
    expect(e.messages[0]).toContain("http Bearer");
  });

  it("rejects structured payloads without a JSON content type", async () => {
    const e = await errors(`
@service namespace S;
model Form { name: HttpPart<string>; file: HttpPart<bytes>; }
op upload(@header contentType: "multipart/form-data", @multipartBody body: Form): void;
`);
    expect(e.codes).toEqual([`${ERR}unsupported`]);
    expect(e.messages[0]).toContain("multipart/form-data");
  });

  it("warns when an operation declares several error types", async () => {
    const result = await emit(
      `
@service namespace S;
@error model Conflict { @statusCode _: 409; reason: string; }
@error model Other { code: string; }
op get(): void | Conflict | Other;
`,
      { "api-version": "1" },
    );
    expect(codes(result.diagnostics)).toEqual([`${ERR}multiple-error-types`]);
    expect(result.descriptor?.operations.get.error).toEqual({ type: { kind: "ref", name: "Other" } });
  });
});
