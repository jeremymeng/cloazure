import assert from "node:assert/strict";
import { readFileSync, readdirSync } from "node:fs";
import { test } from "node:test";
import Ajv2020 from "ajv/dist/2020.js";

const root = new URL("./", import.meta.url);
const read = (path) => JSON.parse(readFileSync(new URL(path, root), "utf8"));
const files = readdirSync(new URL("fixtures/", root)).filter((f) => f.endsWith(".json")).sort();
const schema = read("v1.schema.json");
// Conditional subschemas intentionally inherit their instance type from a parent.
const ajv = new Ajv2020({ allErrors: true, strict: true, strictTypes: false });
const validate = ajv.compile(schema);
const fixtures = new Map(files.map((file) => [file, read(`fixtures/${file}`)]));

for (const [file, descriptor] of fixtures) {
  test(`${file} validates`, () => {
    assert.ok(validate(descriptor), JSON.stringify(validate.errors, null, 2));
  });
  test(`${file} has canonical bytes and an EDN companion`, () => {
    const sort = (x) => Array.isArray(x) ? x.map(sort)
      : x !== null && typeof x === "object"
        ? Object.fromEntries(Object.keys(x).sort().map((k) => [k, sort(x[k])])) : x;
    assert.equal(readFileSync(new URL(`fixtures/${file}`, root), "utf8"),
      `${JSON.stringify(sort(descriptor), null, 2)}\n`);
    assert.ok(readFileSync(new URL(`fixtures/${file.replace(".json", ".examples.edn")}`, root), "utf8").length);
  });
  test(`${file} references resolve and declared names are unique`, () => {
    const uniqueNames = (xs) => assert.equal(new Set(xs.map((x) => x.name)).size, xs.length);
    for (const [name, client] of Object.entries(descriptor.clients)) {
      assert.equal(client.name, name);
      if (client.parent !== null) assert.ok(descriptor.clients[client.parent], client.parent);
      uniqueNames(client.params);
      uniqueNames(client.endpoint.params);
      for (const op of client.operations) assert.equal(descriptor.operations[op]?.client, name);
    }
    for (const [name, op] of Object.entries(descriptor.operations)) {
      assert.equal(op.name, name);
      const owner = descriptor.clients[op.client];
      assert.ok(owner?.operations.includes(name));
      uniqueNames(op.params);
      for (const p of op.params.filter((p) => p["client-param"] && !p.type)) {
        assert.ok(resolveClientParam(descriptor, owner, p.name), `unresolved client parameter ${p.name}`);
      }
      if (op.paging?.["next-link-op"]) assert.ok(descriptor.operations[op.paging["next-link-op"]]);
      if (op.paging?.continuation) {
        assert.ok(op.params.some((p) => p.name === op.paging.continuation["request-param"]));
      }
    }
    for (const [name, type] of Object.entries(descriptor.types)) {
      assert.equal(type.name, name);
      if (type.kind === "model") {
        uniqueNames(type.properties);
        if (type.base) {
          assert.ok(descriptor.types[type.base]);
          for (const property of descriptor.types[type.base].properties) {
            assert.ok(type.properties.some((p) => p.name === property.name), "inherited property missing");
          }
        }
        if (type.discriminator) assert.ok(type.properties.some((p) => p.name === type.discriminator.property));
        for (const [value, subtype] of Object.entries(type.subtypes)) {
          assert.equal(descriptor.types[subtype]?.["discriminator-value"], value);
        }
      } else {
        uniqueNames(type.values);
      }
    }
    for (const node of walk(descriptor)) {
      if (node.kind === "ref") assert.ok(descriptor.types[node.name], node.name);
    }
  });
}

test("the ARM descriptor validates with a declared 404", () => {
  const descriptor = read("../../emitter/test/goldens/descriptors/arm.resources/2025-04-01.json");
  assert.ok(descriptor.operations["resource-groups-check-existence"].responses.some((r) => r.status.includes(404)));
  assert.ok(validate(descriptor), JSON.stringify(validate.errors, null, 2));
});

for (const { name, fixture, path, value, remove } of read("invalid-cases.json")) {
  test(name, () => {
    const descriptor = structuredClone(fixtures.get(fixture));
    const parent = path.slice(0, -1).reduce((node, key) => node[key], descriptor);
    assert.ok(Object.hasOwn(parent, path.at(-1)) || !remove, "mutation must target an existing field");
    if (remove) delete parent[path.at(-1)];
    else parent[path.at(-1)] = value;
    assert.equal(validate(descriptor), false, "invalid mutation unexpectedly passed");
  });
}

// Descriptor spec §3: nearest client first, then ancestors; the first declaration wins.
function resolveClientParam(descriptor, owner, name) {
  const seen = new Set();
  for (let client = owner; client; client = descriptor.clients[client.parent]) {
    assert.ok(!seen.has(client.name), "client parent cycle");
    seen.add(client.name);
    const param = client.params.find((candidate) => candidate.name === name);
    if (param) return param;
  }
  return undefined;
}

test("a sub-client client param shadows its ancestor's", () => {
  const descriptor = structuredClone(fixtures.get("kv-secrets-mini.json"));
  const parent = descriptor.clients["secret-client"];
  const child = descriptor.clients["deleted-secrets"];
  const shadow = { ...parent.params.find((p) => p.name === "api-version"), default: "7.4" };
  child.params.push(shadow);
  assert.ok(validate(descriptor), JSON.stringify(validate.errors, null, 2));
  assert.equal(resolveClientParam(descriptor, child, "api-version"), shadow);
  assert.equal(resolveClientParam(descriptor, parent, "api-version").default, "7.5");
});

function* walk(node) {
  if (node !== null && typeof node === "object") {
    if (!Array.isArray(node)) yield node;
    for (const child of Object.values(node)) yield* walk(child);
  }
}

test("fixtures cover every TypeRef, encoding, format and strategy", () => {
  assert.deepEqual(files, [
    "arm-resource-group-mini.json", "codec-edge-cases.json", "kv-secrets-mini.json",
    "lro-operation-location.json", "paging-continuation.json", "paging-next-link.json", "polymorphic.json", "storage-xml.json",
  ]);
  const nodes = [...fixtures.values()].flatMap((descriptor) => [...walk(descriptor)]);
  const covers = (key, values) => {
    const actual = new Set(nodes.map((n) => n[key]));
    for (const value of values) assert.ok(actual.has(value), `missing ${key}: ${value}`);
  };
  covers("kind", ["string", "boolean", "int32", "int64", "uint64", "integer", "safeint", "float32", "float64", "decimal",
    "bytes", "datetime", "date", "time", "duration", "array", "dict", "ref", "union", "constant",
    "nullable", "unknown", "model", "enum", "basic", "paging", "lro", "lro-paging"]);
  covers("encoding", ["base64", "base64url", "binary", "rfc3339", "rfc3339-fixed-width", "rfc7231", "unix-timestamp",
    "iso8601", "seconds", "milliseconds"]);
  covers("wire-type", ["integer", "float"]);
  covers("format", ["uri", "uuid", "url", "eTag", "armId"]);
  covers("collection", ["csv", "ssv", "tsv", "pipes", "multi"]);
  covers("final-state-via", ["operation-location", "azure-async-operation", "location",
    "original-uri"]);
  covers("type", ["oauth2", "api-key", "none"]);
  covers("in", ["endpoint", "path", "query", "header", "body-property", "body"]);
  covers("mode", ["param", "spread"]);
});

test("schema is a valid 2020-12 schema", () => {
  assert.ok(ajv.validateSchema(schema), ajv.errorsText());
});
