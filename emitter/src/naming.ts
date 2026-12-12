/**
 * Descriptor naming algorithm (descriptor spec section 1).
 *
 * 1. Split on `_`, `-`, `.`, spaces (and, as a superset, any other character
 *    that is not an ASCII letter or digit).
 * 2. Split lower/digit -> upper boundaries (`displayName` -> `display`,`Name`).
 * 3. Split acronym -> word boundaries (`HTTPProxy` -> `HTTP`,`Proxy`).
 * 4. Lower-case and join with `-`.
 *
 * Returns `undefined` when the input has no letters or digits.
 */
export function kebabName(input: string): string | undefined {
  const words = input
    .split(/[^A-Za-z0-9]+/)
    .flatMap((part) => part.split(/(?<=[a-z0-9])(?=[A-Z])/))
    .flatMap((part) => part.split(/(?<=[A-Z])(?=[A-Z][a-z])/))
    .filter((word) => word.length > 0)
    .map((word) => word.toLowerCase());
  return words.length === 0 ? undefined : words.join("-");
}
