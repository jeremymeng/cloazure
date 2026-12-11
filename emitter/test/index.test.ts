import { describe, expect, it } from "vitest";
import { emitterName } from "../src/index.js";

describe("emitter scaffold", () => {
  it("loads the entry point", () => {
    expect(emitterName).toBe("@cloazure/typespec-emitter");
  });
});
