import { describe, expect, it } from "vitest";
import { canonicalJson } from "../src/json.js";
import { kebabName } from "../src/naming.js";

describe("kebabName (descriptor spec section 1)", () => {
  it.each([
    ["eTag", "e-tag"],
    ["nextLink", "next-link"],
    ["x-ms-client-request-id", "x-ms-client-request-id"],
    ["IPv6Address", "i-pv6-address"],
    ["displayName", "display-name"],
    ["HTTPProxy", "http-proxy"],
    ["SecretClient", "secret-client"],
    ["api-version", "api-version"],
    ["apiVersion", "api-version"],
    ["snake_case_name", "snake-case-name"],
    ["dotted.name here", "dotted-name-here"],
    ["@odata.nextLink", "odata-next-link"],
    ["int32Value", "int32-value"],
    ["Content-Type", "content-type"],
  ])("%s -> %s", (input, expected) => {
    expect(kebabName(input)).toBe(expected);
  });

  it("returns undefined when there are no letters or digits", () => {
    expect(kebabName("$_-")).toBeUndefined();
  });
});

describe("canonicalJson", () => {
  it("sorts keys recursively, keeps array order, drops undefined and ends with a newline", () => {
    expect(canonicalJson({ b: [{ z: 1, a: 2 }, 3], a: undefined, c: null })).toBe(
      '{\n  "b": [\n    {\n      "a": 2,\n      "z": 1\n    },\n    3\n  ],\n  "c": null\n}\n',
    );
  });
});
