/* global console */
// Checks out the spec directories pinned in specs.json into .specs/ (gitignored):
// a sparse (cone), blobless, depth-1 checkout at the pinned commit, as in ADR 0014.
// It is a no-op when .specs/ is already at that commit with those directories.
import { execFileSync } from "node:child_process";
import { existsSync, mkdirSync, readFileSync } from "node:fs";
import { join } from "node:path";

const here = import.meta.dirname;
const specs = JSON.parse(readFileSync(join(here, "specs.json"), "utf8"));
const dir = join(here, ".specs");
const directories = specs.services.map((s) => s["spec-directory"]).sort();
const remote = `https://github.com/${specs["spec-repo"]}.git`;

const git = (...args) => execFileSync("git", ["-C", dir, ...args], { encoding: "utf8" }).trim();

function current() {
  if (!existsSync(join(dir, ".git"))) return false;
  try {
    const sparse = git("sparse-checkout", "list").split("\n").filter(Boolean).sort();
    return git("rev-parse", "HEAD") === specs["spec-commit"] && sparse.join("\n") === directories.join("\n");
  } catch {
    return false;
  }
}

if (!current()) {
  mkdirSync(dir, { recursive: true });
  if (!existsSync(join(dir, ".git"))) {
    git("init", "--quiet");
    git("remote", "add", "origin", remote);
  }
  git("sparse-checkout", "set", "--cone", ...directories);
  git("fetch", "--quiet", "--depth", "1", "--filter=blob:none", "origin", specs["spec-commit"]);
  git("checkout", "--quiet", "--force", "FETCH_HEAD");
  if (!current()) throw new Error(`.specs is not at ${specs["spec-commit"]} with ${directories.join(", ")}`);
}
// A node_modules inside .specs would shadow the emitter's pinned toolchain (ADR 0014 decision 4).
if (existsSync(join(dir, "node_modules"))) throw new Error(`${join(dir, "node_modules")} must not exist`);
console.log(`.specs at ${specs["spec-commit"]}: ${directories.join(", ")}`);
