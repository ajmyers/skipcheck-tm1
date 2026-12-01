// SPDX-License-Identifier: Apache-2.0

import type { Tm1Operation } from "../operation.js";
import type { Tm1Capabilities, Tm1SupportFact } from "../version/index.js";

const FIRST = /^([A-Za-z_][A-Za-z0-9_]*)(\()?/;

/** @internal The features a request uses, derived from the request itself (#506), as the Java
 * client's `RequestFeatures`: its operation, the endpoint its first path segment names (as each kind
 * it could be: a guess of the wrong kind matches no fact), and for a write to a set, an entity or a
 * singleton, the property paths its body sets. Derived without I/O; a write's type comes from
 * `$metadata` later. */
export class RequestFeatures {
  private constructor(
    readonly endpoints: readonly string[],
    readonly verb: string | undefined,
    readonly target: string | undefined,
    readonly keyed: boolean,
    readonly properties: readonly string[],
  ) {}

  /** The features of a request with this method, path (relative to the service root), operation and
   * JSON body (as it's written). */
  static of(method: string, path: string, operation: Tm1Operation | undefined, body: () => unknown): RequestFeatures {
    method = method.toUpperCase();
    const endpoints: string[] = operation === undefined ? [] : [endpoint(operation)];
    const end = segmentEnd(path);
    const first = FIRST.exec(path.slice(0, end));
    if (!first) return new RequestFeatures(endpoints, undefined, undefined, false, []);
    const name = first[1]!;
    const parens = first[2] !== undefined;
    const alone = end === path.length || path[end] === "?";
    // A read of the set, an entity, or one of TM1's options on them (!delta, $count): not a
    // navigation or a bound operation under them, which a read fact says nothing of
    const option = !alone && path[end] === "/" && (path[end + 1] === "!" || path[end + 1] === "$");
    if (method === "GET" && (alone || option)) endpoints.push(`EntitySet ${name}`, `Singleton ${name}`);
    if (parens && method === "GET") endpoints.push(`FunctionImport ${name}`);
    if (method === "POST" && alone && !parens) endpoints.push(`ActionImport ${name}`);
    const verb = !alone ? undefined : method === "PATCH" ? "Patch" : method === "POST" && !parens ? "Create" : undefined;
    const properties: string[] = [];
    // Only now, for a write that could matter, is the body written
    const written = verb === undefined ? undefined : body();
    if (isObject(written)) walk(written, "", properties);
    return verb === undefined || properties.length === 0
      ? new RequestFeatures(endpoints, undefined, undefined, false, [])
      : new RequestFeatures(endpoints, verb, name, parens, properties);
  }

  /** Whether any of these could be one of the facts' features, whatever the write's type: if not,
   * nothing need be read to check the request. */
  couldMatch(facts: readonly Tm1SupportFact[]): boolean {
    return facts.some((fact) => this.endpoints.includes(fact.feature)) || this.writeCouldMatch(facts);
  }

  /** Whether a property the write sets could be one of the facts' write features, whatever its
   * type: only then is `$metadata` read, for the type. */
  writeCouldMatch(facts: readonly Tm1SupportFact[]): boolean {
    if (this.verb === undefined) return false;
    return facts.some((fact) => {
      const slash = fact.feature.indexOf("/");
      return fact.feature.startsWith(this.verb + " ") && slash > 0 && this.properties.includes(fact.feature.slice(slash + 1));
    });
  }

  /** The features, the write's with its target's type; the endpoints alone without `$metadata`, or
   * for a target it doesn't type. */
  features(capabilities: Tm1Capabilities | undefined): string[] {
    const type = this.verb === undefined || this.target === undefined ? undefined : capabilities?.targetType(this.target, this.verb, this.keyed);
    if (type === undefined) return [...this.endpoints];
    return [...this.endpoints, ...this.properties.map((p) => `${this.verb} ${type}/${p}`)];
  }
}

function endpoint(operation: Tm1Operation): string {
  const binding = operation.bindingType;
  if (binding !== undefined && binding !== null && binding.startsWith("Collection(") && binding.endsWith(")")) {
    const kind = operation.kind === "Action" ? "Action" : "Function";
    return `${kind} Collection(${simple(binding.slice(11, -1))})/${simple(operation.name)}`;
  }
  return operation.endpoint();
}

function isObject(value: unknown): value is Record<string, unknown> {
  return value !== null && typeof value === "object" && !Array.isArray(value) && !(value instanceof Uint8Array);
}

/** Every property path an object sets, recursing into objects; not arrays, nor annotations. */
function walk(obj: Record<string, unknown>, prefix: string, out: string[]): void {
  for (const [name, value] of Object.entries(obj)) {
    if (name.includes("@") || name.includes("/")) continue;
    out.push(prefix + name);
    if (isObject(value)) walk(value, prefix + name + "/", out);
  }
}

/** Where the first segment ends: at a slash or query outside parentheses and quotes. */
function segmentEnd(path: string): number {
  let depth = 0;
  let quoted = false;
  for (let i = 0; i < path.length; i++) {
    const c = path[i];
    if (c === "'") quoted = !quoted;
    else if (!quoted && c === "(") depth++;
    else if (!quoted && c === ")") depth--;
    else if (!quoted && depth === 0 && (c === "/" || c === "?")) return i;
  }
  return path.length;
}

function simple(qualified: string): string {
  return qualified.slice(qualified.lastIndexOf(".") + 1);
}
