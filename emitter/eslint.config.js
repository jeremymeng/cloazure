import eslint from "@eslint/js";
import tseslint from "typescript-eslint";

export default tseslint.config(
  { ignores: ["dist/", "node_modules/", "test/goldens/.specs/"] },
  eslint.configs.recommended,
  ...tseslint.configs.recommended,
);
