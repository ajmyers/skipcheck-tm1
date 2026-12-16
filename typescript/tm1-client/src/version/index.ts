// SPDX-License-Identifier: Apache-2.0

import { Tm1ProtocolException, Tm1UnsupportedOperationException } from "../errors/index.js";
import { ODataPath } from "../odata/path.js";

/** A TM1 version, such as `11.8.03500.6` or schema `11.8.35`: compared part by part, missing parts
 * as 0, as the Java client's `Tm1Version`. */
export class Tm1Version {
  private constructor(
    private readonly text: string,
    private readonly parts: readonly number[],
  ) {}

  /** Parses a version such as `11.8.03500.6`. Surrounding whitespace is ignored. @throws RangeError
   * if the text isn't dot-separated numbers */
  static parse(text: string): Tm1Version {
    const trimmed = String(text).trim();
    if (!/^\d+(\.\d+)*$/.test(trimmed)) {
      throw new RangeError(`Not a TM1 version: '${text}' (expected numbers separated by dots, like 11.8.03500.6)`);
    }
    const parts = trimmed.split(".").map((p) => {
      const n = Number(p);
      if (n > 2147483647) throw new RangeError(`Not a TM1 version: '${text}' (part '${p}' is too large)`);
      return n;
    });
    return new Tm1Version(trimmed, parts);
  }

  /** True if this version is the same as or newer than `other`. */
  isAtLeast(other: Tm1Version | string): boolean {
    return this.compareTo(other) >= 0;
  }

  /** True if this version is older than `other`. */
  isBefore(other: Tm1Version | string): boolean {
    return this.compareTo(other) < 0;
  }

  /** Negative, zero or positive as this version is older than, the same as or newer than `other`,
   * comparing number by number. */
  compareTo(other: Tm1Version | string): number {
    const o = typeof other === "string" ? Tm1Version.parse(other) : other;
    const length = Math.max(this.parts.length, o.parts.length);
    for (let i = 0; i < length; i++) {
      const a = this.parts[i] ?? 0;
      const b = o.parts[i] ?? 0;
      if (a !== b) return a < b ? -1 : 1;
    }
    return 0;
  }

  /** Whether `other` is the same version, number by number: `11.8.03500.6` equals `11.8.3500.6`. */
  equals(other: unknown): boolean {
    return other instanceof Tm1Version && this.compareTo(other) === 0;
  }

  /** The version exactly as parsed, such as `11.8.03500.6`. */
  toString(): string {
    return this.text;
  }
}

/** How a property departs from `$metadata`, as the Java client's `Tm1Departure.Kind`: TM1 sends
 * it but `$metadata` doesn't declare it, TM1 sends it in another type than declared (it's read as
 * JSON), or it's a date-time TM1 sometimes sends something else in (that reads as null). */
export type Tm1DepartureKind = "UNDECLARED" | "TYPE" | "LENIENT_DATE";

/** A property of the generated model that departs from TM1's `$metadata`, as the Java client's
 * `@Tm1Departure`. TypeScript's types don't survive to run time, so the generated `DEPARTURES`
 * lists every one, and each property's doc says so. Undeclared properties come from probing a running
 * TM1 (`./gradlew probeTm1`); the others from `spec/tm1-overlay.json`. Every client tags the same
 * members. */
export interface Tm1Departure {
  /** The type, such as `Process`. */
  readonly type: string;
  /** The property, by TM1's name, such as `UIData`. */
  readonly property: string;
  /** How it departs. */
  readonly kind: Tm1DepartureKind;
  /** The TM1 schema versions it was seen on, such as `11.8.35`; empty when it wasn't found by a probe. */
  readonly observedIn: readonly string[];
  /** What TM1 does, in words. */
  readonly note: string;
}

/** What a TM1 version does with a feature that its `$metadata` can't say, as the Java client's
 * `Tm1SupportStatus`: one of {@link Tm1SupportFact}'s statuses, or `SUPPORTED` for a feature no fact
 * covers.
 * - `SUPPORTED`: no fact covers it; as far as this client knows, the version does what the
 *   `$metadata` says. Only {@link Tm1Support} has it; a fact never does.
 * - `UNSUPPORTED`: the version refuses it; the request fails.
 * - `INERT`: the version answers, but with nothing; a read gives no rows, whatever there is.
 * - `IGNORED`: the version accepts the write, and leaves the property as it was.
 * - `REJECTED`: the version refuses the write; the whole request fails.
 * - `CONDITIONAL`: it depends on a server setting (`condition`): with it set, the feature is
 *   supported; without it, it's inert.
 * - `PARTIAL`: it depends on the arguments; some work, some fail (`reason`). */
export type Tm1SupportStatus = "SUPPORTED" | "UNSUPPORTED" | "INERT" | "IGNORED" | "REJECTED" | "CONDITIONAL" | "PARTIAL";

/** What a range of TM1 versions does with a feature, beyond what their `$metadata` says: a declared
 * endpoint that answers with nothing, a write a version drops or refuses; as the Java client's
 * `Tm1SupportFact`. The generated `Tm1SupportFacts.ALL` holds every fact, from
 * `spec/tm1-api.json`'s `support` section, which is checked against real servers; every client has
 * the same facts. */
export class Tm1SupportFact {
  /** The versions it was seen on: the range extrapolates from them. */
  readonly observed: readonly Tm1Version[];

  /** @param feature a coverage-gate endpoint ID such as `EntitySet Threads`, or a write, by verb,
   * type and property path, such as `Patch User/Enabled` @param from the first version it holds for,
   * or null for every earlier one @param before the version it no longer holds from, or null for every
   * later one @param observed the versions it was seen on: the range extrapolates from them
   * @param reason what TM1 does, in words @param replacement the feature to use instead, or null
   * @param condition for `CONDITIONAL`: the server setting it depends on, as a path in
   * `ActiveConfiguration`, such as `Administration/LegacyTransactionLog`; otherwise null */
  constructor(
    readonly feature: string,
    readonly status: Tm1SupportStatus,
    readonly from: Tm1Version | null,
    readonly before: Tm1Version | null,
    observed: readonly Tm1Version[],
    readonly reason: string,
    readonly replacement: string | null = null,
    readonly condition: string | null = null,
  ) {
    if (typeof feature !== "string") throw new TypeError("feature is required");
    if (typeof reason !== "string") throw new TypeError("reason is required");
    if (status === "SUPPORTED") throw new RangeError(feature + ": a fact's status isn't SUPPORTED; a supported feature has no fact");
    this.observed = Object.freeze([...observed]);
  }

  /** Whether `other` is the same fact: every component equal, versions number by number, as the
   * Java record's `equals`. */
  equals(other: unknown): boolean {
    const same = (a: Tm1Version | null, b: Tm1Version | null): boolean => (a === null ? b === null : b !== null && a.equals(b));
    return (
      other instanceof Tm1SupportFact &&
      other.feature === this.feature &&
      other.status === this.status &&
      same(other.from, this.from) &&
      same(other.before, this.before) &&
      other.observed.length === this.observed.length &&
      other.observed.every((v, i) => v.equals(this.observed[i])) &&
      other.reason === this.reason &&
      other.replacement === this.replacement &&
      other.condition === this.condition
    );
  }

  /** Whether the fact holds for a version: it's in `[from, before)`. */
  appliesTo(version: Tm1Version | string): boolean {
    const v = typeof version === "string" ? Tm1Version.parse(version) : version;
    return (this.from === null || v.isAtLeast(this.from)) && (this.before === null || v.isBefore(this.before));
  }

  /** Whether the fact was seen on this very version, compared as versions are (so `11.8.3500.6` is
   * `11.8.03500.6`), rather than extrapolated to it. */
  observedOn(version: Tm1Version | string): boolean {
    const v = typeof version === "string" ? Tm1Version.parse(version) : version;
    return this.observed.some((o) => o.equals(v));
  }
}

const NAME = "[A-Za-z_][A-Za-z0-9_.]*";
/** An endpoint ID: its kind, then a name, or a type and a name. */
const ENDPOINT = new RegExp(
  `^(?:(EntitySet|Singleton|ActionImport|FunctionImport) (${NAME})|(Action|Function|Navigation) (${NAME}|Collection\\(${NAME}\\))/(${NAME}))$`,
);
/** A write: its verb, a type, and a property path. */
const WRITE = new RegExp(`^(?:Create|Patch) ${NAME}(?:/${NAME})+$`);

function requireFeature(feature: string): string {
  if (typeof feature !== "string") throw new TypeError("feature is required");
  if (!ENDPOINT.test(feature) && !WRITE.test(feature)) {
    throw new RangeError(
      `Not a feature: '${feature}' (expected an endpoint ID such as 'EntitySet Threads' or 'Action Cube/Unload', or a write such as 'Patch User/Enabled')`,
    );
  }
  return feature;
}

/** What a feature that's an endpoint needs the server's `$metadata` to define, qualified with TM1's
 * `tm1` alias where it's a type's; undefined for a write, which only the facts say anything about. */
function featureCapability(feature: string): Tm1Capability | undefined {
  const m = ENDPOINT.exec(requireFeature(feature));
  if (m === null) return undefined;
  if (m[1] !== undefined) {
    if (m[1] === "EntitySet") return Tm1Capability.entitySet(m[2]!);
    if (m[1] === "Singleton") return Tm1Capability.singleton(m[2]!);
    return Tm1Capability.unboundOperation(m[2]!);
  }
  // An operation bound to a collection is found on its element type
  const type = "tm1." + m[4]!.replace(/^Collection\((.*)\)$/, "$1");
  return m[3] === "Navigation" ? Tm1Capability.property(type, m[5]!) : Tm1Capability.boundOperation(type, "tm1." + m[5]!);
}

/** What a TM1 server does with one feature: the answer to {@link Tm1Capabilities.status}, as the
 * Java client's `Tm1Support`. A feature is a coverage-gate endpoint ID, such as `EntitySet Threads`
 * or `Action Cube/Unload`, or a write, by verb, type and property path, such as `Patch User/Enabled`. */
export class Tm1Support {
  /** @param feature the feature @param status what the server does with it: `SUPPORTED` if nothing
   * says otherwise @param fact the fact the status comes from, or null if it comes from the server's
   * `$metadata` or no fact covers the feature @param certified whether the status was seen on this
   * very version: the server's own `$metadata` says so, or the fact was observed on it. A status
   * extrapolated from other versions isn't, nor is `SUPPORTED` for want of a fact
   * @throws RangeError if the feature isn't an endpoint ID or a write, or a fact is given for
   * `SUPPORTED`, or one for another feature */
  constructor(
    readonly feature: string,
    readonly status: Tm1SupportStatus,
    readonly fact: Tm1SupportFact | null,
    readonly certified: boolean,
  ) {
    requireFeature(feature);
    if (fact !== null && (status === "SUPPORTED" || fact.feature !== feature)) {
      throw new RangeError(`A ${status} answer for ${feature} can't come from the fact for ${fact.feature} (${fact.status})`);
    }
  }

  /** What the facts say a version does with a feature, without its `$metadata`: the status of the
   * fact whose range holds the version, or `SUPPORTED` if none does. Certified if the fact was
   * observed on that very version. With no version, no fact applies.
   * @throws RangeError if the feature isn't an endpoint ID or a write, or two facts for it hold the
   * version */
  static of(feature: string, productVersion: Tm1Version | string | null | undefined, facts: readonly Tm1SupportFact[]): Tm1Support {
    requireFeature(feature);
    if (productVersion === null || productVersion === undefined) return new Tm1Support(feature, "SUPPORTED", null, false);
    const version = typeof productVersion === "string" ? Tm1Version.parse(productVersion) : productVersion;
    const applying = facts.filter((f) => f.feature === feature && f.appliesTo(version));
    if (applying.length > 1) throw new RangeError(`Two facts for ${feature} hold version ${version.toString()}`);
    const fact = applying[0];
    if (fact === undefined) return new Tm1Support(feature, "SUPPORTED", null, false);
    return new Tm1Support(feature, fact.status, fact, fact.observedOn(version));
  }

  /** Whether `other` is the same answer: every component equal, the fact by value, as the Java
   * record's `equals`. */
  equals(other: unknown): boolean {
    return (
      other instanceof Tm1Support &&
      other.feature === this.feature &&
      other.status === this.status &&
      other.certified === this.certified &&
      (other.fact === null ? this.fact === null : this.fact !== null && other.fact.equals(this.fact))
    );
  }
}

/** What a client does with a call to a feature, by its {@link Tm1Support} and the
 * {@link Tm1SupportMode}, as the Java client's `Tm1SupportOutcome`: `SEND` sends it, saying nothing;
 * `WARN` sends it and warns the caller with a {@link Tm1SupportWarning}; `REFUSE` refuses it before
 * sending, with a `Tm1UnsupportedOperationException`. */
export type Tm1SupportOutcome = "SEND" | "WARN" | "REFUSE";

/** How strictly a client holds calls to what the connected TM1 version does, as the Java client's
 * `Tm1SupportMode`: a feature the server would refuse anyway is refused before sending, and one it
 * would accept and then drop or answer with nothing is sent with a warning.
 * - `WARN`, the default: a refusal the facts certify for this version is refused; one they only
 *   extrapolate to it is sent with a warning, as is a read that answers with nothing (`INERT`) and a
 *   write that's dropped (`IGNORED`).
 * - `STRICT`, for tests and CI: every warning of `WARN` is a refusal instead, except a `CONDITIONAL`
 *   feature whose setting couldn't be read, which is only ever a warning.
 * - `OFF`, the escape hatch for facts that are out of date: every call is sent, and the facts aren't
 *   checked.
 *
 * What the server's own `$metadata` lacks (`UNSUPPORTED` with no fact) is refused in every mode: the
 * modes govern the support facts, which can be out of date, not `$metadata`, which can't. `PARTIAL`
 * depends on the call's arguments, so it's never held in any mode. {@link Tm1SupportModes.outcome}
 * decides. */
export type Tm1SupportMode = "WARN" | "STRICT" | "OFF";

/** What each {@link Tm1SupportMode} does with a call: the Java enum's method. */
export class Tm1SupportModes {
  /** Every mode, in Java's order. */
  static readonly ALL: readonly Tm1SupportMode[] = ["WARN", "STRICT", "OFF"];

  private constructor() {}

  /** What a mode does with a call to a feature. `setting` is, for a `CONDITIONAL` feature, whether
   * the setting it depends on is on, or null if it couldn't be read; it's ignored otherwise. */
  static outcome(mode: Tm1SupportMode, support: Tm1Support, setting: boolean | null): Tm1SupportOutcome {
    if (!Tm1SupportModes.ALL.includes(mode)) throw new RangeError(`Not a support mode: ${String(mode)}`);
    const status = support.status;
    // From $metadata, not the facts: the server doesn't declare it, whatever the mode
    if (status === "UNSUPPORTED" && support.fact === null) return "REFUSE";
    if (mode === "OFF") return "SEND";
    let warned: Tm1SupportOutcome;
    switch (status) {
      case "SUPPORTED":
      case "PARTIAL":
        warned = "SEND";
        break;
      case "INERT":
      case "IGNORED":
        warned = "WARN";
        break;
      case "UNSUPPORTED":
      case "REJECTED":
        warned = support.certified ? "REFUSE" : "WARN";
        break;
      case "CONDITIONAL":
        // On, it works; off, it answers with nothing, as INERT
        warned = setting === true ? "SEND" : "WARN";
        break;
    }
    const unread = status === "CONDITIONAL" && setting === null;
    return mode === "STRICT" && warned === "WARN" && !unread ? "REFUSE" : warned;
  }
}

const DOES: Record<Exclude<Tm1SupportStatus, "CONDITIONAL">, string> = {
  SUPPORTED: "is supported",
  UNSUPPORTED: "is refused",
  INERT: "answers with nothing",
  IGNORED: "is accepted and dropped",
  REJECTED: "fails the request",
  PARTIAL: "depends on its arguments",
};

/** A call the connected TM1 version may not do what the caller expects with, sent anyway because
 * {@link Tm1SupportMode} says so, as the Java client's `Tm1SupportWarning`: a read that answers with
 * nothing, a write that's dropped, or a refusal the facts only extrapolate to this version. */
export class Tm1SupportWarning {
  /** @param feature the feature, such as `EntitySet Threads` @param status what the server does with
   * it @param productVersion the server's product version, or null if not known @param reason what
   * TM1 does, in words @param replacement the feature to use instead, or null @param condition for
   * `CONDITIONAL`: the server setting it depends on, as a path in `ActiveConfiguration`; otherwise
   * null @param certified whether the status was seen on this very version, rather than extrapolated
   * from others */
  constructor(
    readonly feature: string,
    readonly status: Tm1SupportStatus,
    readonly productVersion: Tm1Version | null,
    readonly reason: string,
    readonly replacement: string | null,
    readonly condition: string | null,
    readonly certified: boolean,
  ) {
    if (typeof feature !== "string" || typeof reason !== "string") throw new TypeError("feature and reason are required");
  }

  /** The warning for a support answer, with the fact's reason, replacement and condition. */
  static of(support: Tm1Support, productVersion: Tm1Version | null | undefined): Tm1SupportWarning {
    const fact = support.fact;
    return new Tm1SupportWarning(
      support.feature,
      support.status,
      productVersion ?? null,
      fact?.reason ?? "The server's $metadata doesn't declare it.",
      fact?.replacement ?? null,
      fact?.condition ?? null,
      support.certified,
    );
  }

  /** The warning in words, such as `EntitySet Threads answers with nothing on TM1 12.6.7: TM1 12
   * lists running work as jobs. Use EntitySet Jobs instead.` */
  message(): string {
    const does = this.status === "CONDITIONAL" ? `depends on the setting ActiveConfiguration/${this.condition}` : DOES[this.status];
    let message = `${this.feature} ${does} on TM1 ${this.productVersion === null ? "(version unknown)" : this.productVersion.toString()}`;
    if (!this.certified) message += " (seen on other versions, not this one)";
    message += `: ${this.reason}`;
    if (this.replacement !== null) message += ` Use ${this.replacement} instead.`;
    return message;
  }

  /** The refusal of a call to the feature, before sending it: its `missing` is the feature. */
  refusal(): Tm1UnsupportedOperationException {
    return new Tm1UnsupportedOperationException(this.message(), this.feature);
  }

  /** Whether `other` is the same warning: every component equal, the version by value, as the Java
   * record's `equals`. */
  equals(other: unknown): boolean {
    return (
      other instanceof Tm1SupportWarning &&
      other.feature === this.feature &&
      other.status === this.status &&
      (other.productVersion === null ? this.productVersion === null : this.productVersion !== null && other.productVersion.equals(this.productVersion)) &&
      other.reason === this.reason &&
      other.replacement === this.replacement &&
      other.condition === this.condition &&
      other.certified === this.certified
    );
  }
}

/** What a {@link Tm1Capability} names: an entity set, a singleton, a bound or unbound operation,
 * a property, or a referenced schema namespace. */
export type Tm1CapabilityKind = "EntitySet" | "Singleton" | "BoundOperation" | "UnboundOperation" | "Property" | "Reference";

function simple(qualified: string): string {
  return qualified.slice(qualified.lastIndexOf(".") + 1);
}

/** Something a request needs the server's `$metadata` to define, as the Java client's `Tm1Capability`. */
export class Tm1Capability {
  /** Something a request needs the server to define in its `$metadata`; made by the static methods.
   * Names are qualified by namespace or alias (`tm1.Cube` or `ibm.tm1.api.v1.Cube`), as in
   * `$metadata`. */
  constructor(
    readonly kind: Tm1CapabilityKind,
    readonly type: string | null,
    readonly name: string,
    readonly addedIn: string | null = null,
  ) {
    if ((kind === "BoundOperation" || kind === "Property") && type === null) throw new TypeError(kind + " needs the type it belongs to");
  }

  /** An entity set, such as `GitPlans`. */
  static entitySet(name: string): Tm1Capability {
    return new Tm1Capability("EntitySet", null, name);
  }

  /** A singleton, such as `ActiveSession`. */
  static singleton(name: string): Tm1Capability {
    return new Tm1Capability("Singleton", null, name);
  }

  /** An action or function bound to a type, or to one of its base types. @param bindingType the
   * qualified type, such as `tm1.Cube` @param operation the qualified operation name, such as
   * `tm1.Reserve` */
  static boundOperation(bindingType: string, operation: string): Tm1Capability {
    return new Tm1Capability("BoundOperation", bindingType, operation);
  }

  /** An action or function import, invoked from the service root, such as `ExecuteMDX`. */
  static unboundOperation(name: string): Tm1Capability {
    return new Tm1Capability("UnboundOperation", null, name);
  }

  /** A structural or navigation property of a type, or of one of its base types. @param type the
   * qualified type, such as `tm1.Cube` @param property the property's name, such as `Rules` */
  static property(type: string, property: string): Tm1Capability {
    return new Tm1Capability("Property", type, property);
  }

  /** A schema namespace defined or referenced by `$metadata`, such as `ibm.odata.mpu.v1`. */
  static reference(namespace: string): Tm1Capability {
    return new Tm1Capability("Reference", null, namespace);
  }

  /** A copy recording the schema version that added it: the version from `Core.Revisions`, such as
   * `11.8.34`. */
  since(schemaVersion: string): Tm1Capability {
    return new Tm1Capability(this.kind, this.type, this.name, schemaVersion);
  }

  /** The schema version that added it, or undefined if not known. */
  addedInVersion(): string | undefined {
    return this.addedIn ?? undefined;
  }

  /** How it reads in messages, with aliases and namespaces dropped: `Cube.Reserve`, `entity set
   * GitPlans`. */
  describe(): string {
    switch (this.kind) {
      case "EntitySet":
        return "entity set " + this.name;
      case "Singleton":
        return "singleton " + this.name;
      case "UnboundOperation":
        return "operation " + this.name;
      case "Reference":
        return "reference " + this.name;
      default:
        return simple(this.type!) + "." + simple(this.name);
    }
  }

  /** The capability, as {@link describe} reads, for logs. */
  toString(): string {
    return `Tm1Capability[${this.describe()}]`;
  }
}

interface XmlElement {
  name: string;
  attributes: Record<string, string>;
  children: XmlElement[];
  text: string;
}

function decodeEntities(s: string): string {
  return s.replace(/&(lt|gt|amp|quot|apos|#\d+|#x[0-9a-fA-F]+);/g, (_, e: string) => {
    switch (e) {
      case "lt":
        return "<";
      case "gt":
        return ">";
      case "amp":
        return "&";
      case "quot":
        return '"';
      case "apos":
        return "'";
    }
    return String.fromCodePoint(e.startsWith("#x") ? parseInt(e.slice(2), 16) : parseInt(e.slice(1), 10));
  });
}

/** Just enough XML for CSDL: elements, attributes and text, namespaces by local name. */
function parseXml(text: string): XmlElement {
  const root: XmlElement = { name: "#document", attributes: {}, children: [], text: "" };
  const stack = [root];
  const tag =
    /<!--[\s\S]*?-->|<\?[\s\S]*?\?>|<!\[CDATA\[([\s\S]*?)\]\]>|<!DOCTYPE[^>]*>|<(\/?)([A-Za-z_][\w.:-]*)((?:\s+[^\s=/>]+\s*=\s*(?:"[^"]*"|'[^']*'))*)\s*(\/?)>|([^<]+)/g;
  let m: RegExpExecArray | null;
  let last = 0;
  while ((m = tag.exec(text)) !== null) {
    if (m.index !== last) throw new SyntaxError("Not XML near offset " + last);
    last = tag.lastIndex;
    const top = stack[stack.length - 1]!;
    // Refused, as the Java and .NET clients refuse it: with no DOCTYPE there are no entities of the
    // document's own to expand, and nothing outside it to fetch
    if (m[0].startsWith("<!DOCTYPE")) throw new Tm1ProtocolException("TM1's $metadata has a DOCTYPE, which this client refuses to read");
    if (m[1] !== undefined) top.text += m[1];
    else if (m[6] !== undefined) top.text += decodeEntities(m[6]);
    else if (m[3] !== undefined) {
      const name = m[3].includes(":") ? m[3].slice(m[3].indexOf(":") + 1) : m[3];
      if (m[2] === "/") {
        if (stack.length < 2 || top.name !== name) throw new SyntaxError(`Unexpected </${m[3]}>`);
        stack.pop();
        continue;
      }
      const attributes: Record<string, string> = {};
      for (const a of (m[4] ?? "").matchAll(/([^\s=]+)\s*=\s*(?:"([^"]*)"|'([^']*)')/g)) {
        const key = a[1]!.includes(":") && !a[1]!.startsWith("xmlns") ? a[1]!.slice(a[1]!.indexOf(":") + 1) : a[1]!;
        attributes[key] = decodeEntities(a[2] ?? a[3] ?? "");
      }
      const element: XmlElement = { name, attributes, children: [], text: "" };
      top.children.push(element);
      if (m[5] !== "/") stack.push(element);
    }
  }
  if (last !== text.length || stack.length !== 1) throw new SyntaxError("Unterminated XML");
  return root;
}

function descendants(e: XmlElement, name: string): XmlElement[] {
  const out: XmlElement[] = [];
  const walk = (x: XmlElement): void => {
    for (const c of x.children) {
      if (c.name === name) out.push(c);
      walk(c);
    }
  };
  walk(e);
  return out;
}

const textOf = (e: XmlElement): string => e.text + e.children.map(textOf).join("");

const childrenOf = (e: XmlElement, name: string): XmlElement[] => e.children.filter((c) => c.name === name);

/** What a server's `$metadata` defines, and its versions: what requests check before they're sent,
 * as the Java client's `Tm1Capabilities`. {@link endpoints} are made the way the spec's inventory is. */
export class Tm1Capabilities {
  private constructor(
    readonly schemaVersion: string | undefined,
    readonly productVersion: Tm1Version | undefined,
    /** The endpoints, as coverage-gate IDs. */
    readonly endpoints: ReadonlySet<string>,
    private readonly types: Map<string, { base: string | undefined; members: Set<string> }>,
    private readonly bound: Map<string, Set<string>>,
    private readonly entitySets: Set<string>,
    private readonly singletons: Set<string>,
    private readonly imports: Set<string>,
    private readonly references: Set<string>,
    private readonly aliases: Map<string, string>,
    /** Each operation's parameters, by "binding type/name" or by import name, one set per
     * overload, without the binding parameter. */
    private readonly parameters: Map<string, Set<string>[]> = new Map(),
    /** What TM1 versions do beyond their `$metadata`, for {@link status}; possibly empty. */
    readonly facts: readonly Tm1SupportFact[] = [],
  ) {}

  /** @internal Each entity set's and singleton's type, unqualified, by `EntitySet name` or
   * `Singleton name`: what a write to it sets the properties of (#506). */
  containerTypes: ReadonlyMap<string, string> = new Map();

  /** @internal The type a write sets the properties of: `Create` into an entity set, `Patch` of
   * one of its entities (`keyed`) or of a singleton; undefined for anything else. */
  targetType(target: string, verb: string, keyed: boolean): string | undefined {
    if ((verb === "Create") !== keyed && this.containerTypes.has("EntitySet " + target)) return this.containerTypes.get("EntitySet " + target);
    return verb === "Patch" && !keyed ? this.containerTypes.get("Singleton " + target) : undefined;
  }

  private carrying(copy: Tm1Capabilities): Tm1Capabilities {
    copy.containerTypes = this.containerTypes;
    return copy;
  }

  /** Reads a `$metadata` document.
   * @throws Tm1ProtocolException if it isn't XML, has a DOCTYPE, isn't CSDL, or defines something this
   * client can't model, such as a bound operation with no binding parameter: never any other error */
  static parse(metadata: string, productVersion?: Tm1Version, facts: readonly Tm1SupportFact[] = []): Tm1Capabilities {
    let doc: XmlElement;
    try {
      doc = parseXml(metadata.replace(/^\uFEFF/, ""));
    } catch (e) {
      if (e instanceof Tm1ProtocolException) throw e;
      throw new Tm1ProtocolException("TM1's $metadata isn't XML: " + (e as Error).message);
    }
    const top = doc.children[0];
    if (top?.name !== "Edmx") throw new Tm1ProtocolException("TM1's $metadata isn't CSDL: its root is " + top?.name);
    try {
      return Tm1Capabilities.model(top, productVersion).withFacts(facts);
    } catch (e) {
      if (e instanceof Tm1ProtocolException) throw e;
      // Whatever else reading the model trips over: the document's fault, not a bug to pass on
      throw new Tm1ProtocolException("TM1's $metadata isn't valid CSDL: " + (e as Error).message, undefined, undefined, undefined, e);
    }
  }

  /** What the CSDL document under `top` defines. */
  private static model(top: XmlElement, productVersion: Tm1Version | undefined): Tm1Capabilities {
    const schemas = descendants(top, "Schema");
    const aliases = new Map<string, string>();
    for (const s of schemas) if (s.attributes["Alias"]) aliases.set(s.attributes["Alias"], s.attributes["Namespace"]!);
    const qualify = (name: string): string => {
      const dot = name.lastIndexOf(".");
      if (dot < 0) return name;
      const prefix = name.slice(0, dot);
      return (aliases.get(prefix) ?? prefix) + name.slice(dot);
    };
    const endpoints = new Set<string>();
    const types = new Map<string, { base: string | undefined; members: Set<string> }>();
    const bound = new Map<string, Set<string>>();
    const sets = new Set<string>();
    const singletons = new Set<string>();
    const containerTypes = new Map<string, string>();
    const imports = new Set<string>();
    const references = new Set<string>();
    for (const include of descendants(top, "Include")) {
      const includeNs = include.attributes["Namespace"];
      if (includeNs) references.add(includeNs);
    }
    const parameters = new Map<string, Set<string>[]>();
    const unbound = new Map<string, Set<string>[]>();
    const importsOf = new Map<string, string>();
    const add = (to: Map<string, Set<string>[]>, key: string, names: string[]): void => {
      if (!to.has(key)) to.set(key, []);
      to.get(key)!.push(new Set(names));
    };
    let version: string | undefined;
    for (const schema of schemas) {
      const ns = schema.attributes["Namespace"]!;
      if (ns) references.add(ns);
      for (const a of childrenOf(schema, "Annotation")) {
        if ((a.attributes["Term"] ?? "").endsWith("SchemaVersion")) version = a.attributes["String"] ?? textOf(a).trim();
      }
      for (const kind of ["Action", "Function"]) {
        for (const op of childrenOf(schema, kind)) {
          if (op.attributes["IsBound"] !== "true") {
            // An unbound operation's parameters, by its qualified name, for its import
            add(
              unbound,
              `${ns}.${op.attributes["Name"]}`,
              childrenOf(op, "Parameter").map((p) => p.attributes["Name"]!),
            );
            continue;
          }
          // An operation is bound to its first parameter: one without it, or without that
          // parameter's type, is bound to nothing
          const binding = childrenOf(op, "Parameter")[0]?.attributes["Type"];
          if (binding === undefined) {
            throw new Tm1ProtocolException(
              `TM1's $metadata isn't valid CSDL: the bound ${kind.toLowerCase()} ${op.attributes["Name"]} has no binding parameter`,
            );
          }
          const collection = binding.startsWith("Collection(");
          const inner = collection ? binding.slice("Collection(".length, -1) : binding;
          const s = inner.slice(inner.lastIndexOf(".") + 1);
          endpoints.add(`${kind} ${collection ? `Collection(${s})` : s}/${op.attributes["Name"]}`);
          const key = qualify(inner);
          if (!bound.has(key)) bound.set(key, new Set());
          bound.get(key)!.add(op.attributes["Name"]!);
          if (!collection)
            add(
              parameters,
              key + "/" + op.attributes["Name"],
              childrenOf(op, "Parameter")
                .slice(1)
                .map((p) => p.attributes["Name"]!),
            );
        }
      }
      for (const t of [...childrenOf(schema, "EntityType"), ...childrenOf(schema, "ComplexType")]) {
        const name = t.attributes["Name"]!;
        const members = new Set<string>();
        for (const p of childrenOf(t, "Property")) members.add(p.attributes["Name"]!);
        for (const n of childrenOf(t, "NavigationProperty")) {
          members.add(n.attributes["Name"]!);
          endpoints.add(`Navigation ${name}/${n.attributes["Name"]}`);
        }
        const base = t.attributes["BaseType"];
        types.set(`${ns}.${name}`, { base: base === undefined ? undefined : qualify(base), members });
      }
      for (const c of childrenOf(schema, "EntityContainer")) {
        for (const [tag, set] of [
          ["EntitySet", sets],
          ["Singleton", singletons],
          ["ActionImport", imports],
          ["FunctionImport", imports],
        ] as const) {
          for (const item of childrenOf(c, tag)) {
            endpoints.add(`${tag} ${item.attributes["Name"]}`);
            set.add(item.attributes["Name"]!);
            const typed = item.attributes["EntityType"] ?? item.attributes["Type"];
            if (typed !== undefined && !tag.endsWith("Import")) containerTypes.set(`${tag} ${item.attributes["Name"]}`, simple(typed));
            const imported = item.attributes["Action"] ?? item.attributes["Function"];
            if (imported !== undefined) importsOf.set(item.attributes["Name"]!, qualify(imported));
          }
        }
      }
    }
    // An import's parameters, under its own name, once every schema is read
    for (const [name, imported] of importsOf) parameters.set(name, unbound.get(imported) ?? []);
    const capabilities = new Tm1Capabilities(version, productVersion, endpoints, types, bound, sets, singletons, imports, references, aliases, parameters);
    capabilities.containerTypes = containerTypes;
    return capabilities;
  }

  /** A copy that knows the server's product version, for the message of a refusal and for which
   * facts hold. */
  withProductVersion(productVersion: Tm1Version | undefined): Tm1Capabilities {
    return this.carrying(
      new Tm1Capabilities(
        this.schemaVersion,
        productVersion,
        this.endpoints,
        this.types,
        this.bound,
        this.entitySets,
        this.singletons,
        this.imports,
        this.references,
        this.aliases,
        this.parameters,
        this.facts,
      ),
    );
  }

  /** A copy that knows what TM1 versions do beyond their `$metadata`, for {@link status}: the session
   * gives `Tm1SupportFacts.ALL`. */
  withFacts(facts: readonly Tm1SupportFact[]): Tm1Capabilities {
    return this.carrying(
      new Tm1Capabilities(
        this.schemaVersion,
        this.productVersion,
        this.endpoints,
        this.types,
        this.bound,
        this.entitySets,
        this.singletons,
        this.imports,
        this.references,
        this.aliases,
        this.parameters,
        Object.freeze([...facts]),
      ),
    );
  }

  /** What the server does with a feature. Its `$metadata` comes first: an endpoint it doesn't define
   * is `UNSUPPORTED`, and certified. Otherwise the facts for its product version say, as
   * {@link Tm1Support.of}: a write is checked against the facts only. Nothing is sent: a `CONDITIONAL`
   * feature is answered as that, whatever the server's setting.
   * @throws RangeError if the feature isn't an endpoint ID or a write */
  status(feature: string): Tm1Support {
    const needed = featureCapability(feature);
    if (needed !== undefined && !this.supports(needed)) return new Tm1Support(feature, "UNSUPPORTED", null, true);
    return Tm1Support.of(feature, this.productVersion, this.facts);
  }

  /** Whether the server's `$metadata` defines `capability`. */
  supports(capability: Tm1Capability): boolean {
    switch (capability.kind) {
      case "EntitySet":
        return this.entitySets.has(capability.name);
      case "Singleton":
        return this.singletons.has(capability.name);
      case "UnboundOperation":
        return this.imports.has(capability.name);
      case "Reference":
        return this.references.has(capability.name);
      case "BoundOperation":
        return this.hierarchy(capability.type!).some((t) => this.bound.get(t)?.has(simple(capability.name)) ?? false);
      default:
        return this.hierarchy(capability.type!).some((t) => this.types.get(t)!.members.has(capability.name));
    }
  }

  /** Undefined if the server has it; otherwise the error saying what's missing, as Java's. */
  check(capability: Tm1Capability, server: string): Tm1UnsupportedOperationException | undefined {
    if (this.supports(capability)) return undefined;
    const missing = capability.describe();
    const added = capability.addedInVersion();
    let message = `${missing} isn't defined by the TM1 server at ${server}` + (added !== undefined ? `: it was added in schema ${added}, and ` : " (");
    message += this.schemaVersion !== undefined ? "the server reports schema " + this.schemaVersion : "the server reports no schema version";
    if (this.productVersion) message += ", product version " + this.productVersion.toString();
    message += added !== undefined ? "" : ")";
    return new Tm1UnsupportedOperationException(message, missing);
  }

  /** Whether the server's definition of an operation has `parameter`. For a bound operation, any
   * operation of that name bound to the type or one of its base types counts; for an operation
   * import, the operation it imports.
   * @throws TypeError if `operation` isn't an operation */
  supportsParameter(operation: Tm1Capability, parameter: string): boolean {
    let defined: Set<string>[];
    if (operation.kind === "BoundOperation") {
      defined = this.hierarchy(operation.type!).flatMap((t) => this.parameters.get(t + "/" + simple(operation.name)) ?? []);
    } else if (operation.kind === "UnboundOperation") {
      defined = this.parameters.get(operation.name) ?? [];
    } else {
      throw new TypeError(operation.describe() + " isn't an operation");
    }
    return defined.some((names) => names.has(parameter));
  }

  /** Undefined if the server's definition of the operation has the parameter; otherwise the error
   * saying what's missing and which schema version the server reports, as Java's. */
  checkParameter(operation: Tm1Capability, parameter: string, server: string): Tm1UnsupportedOperationException | undefined {
    if (this.supportsParameter(operation, parameter)) return undefined;
    const missing = `parameter ${parameter} of ${operation.describe()}`;
    let message = `${missing} isn't defined by the TM1 server at ${server} (`;
    message += this.schemaVersion !== undefined ? "the server reports schema " + this.schemaVersion : "the server reports no schema version";
    if (this.productVersion) message += ", product version " + this.productVersion.toString();
    return new Tm1UnsupportedOperationException(message + ")", missing);
  }

  /** How much the server defines, for logs. */
  toString(): string {
    return `Tm1Capabilities[schema ${this.schemaVersion ?? "unknown"}, product ${this.productVersion?.toString() ?? "unknown"}]`;
  }

  private hierarchy(type: string): string[] {
    const result: string[] = [];
    let current: string | undefined = this.qualify(type);
    while (current !== undefined && this.types.has(current)) {
      result.push(current);
      current = this.types.get(current)!.base;
    }
    return result;
  }

  private qualify(name: string): string {
    const dot = name.lastIndexOf(".");
    if (dot < 0) return name;
    const prefix = name.slice(0, dot);
    return (this.aliases.get(prefix) ?? prefix) + name.slice(dot);
  }
}

const INSTANCE_SEGMENT = /^[A-Za-z0-9._~-]+$/;
const DATABASE_ROOT_SUFFIX = /\/api\/v1\/Databases\([^/]+\)$/;
const PERCENT_HEX = /%[0-9a-fA-F]{2}/g;

function parseAbsoluteUrl(raw: string, paramName: string, message: string): URL {
  if (typeof raw !== "string") throw new TypeError(`${paramName} is required`);
  const trimmed = raw.trim();
  // eslint-disable-next-line no-control-regex
  if (!trimmed || trimmed.includes("?") || trimmed.includes("#") || /[\x00-\x20]/.test(trimmed) || /^[a-z][a-z0-9+.-]*:\/\/\//i.test(trimmed)) {
    throw new RangeError(message);
  }
  let url: URL | undefined;
  try {
    url = new URL(trimmed);
  } catch {
    url = undefined;
  }
  if (!url || !url.hostname) {
    throw new RangeError(message);
  }
  return url;
}

function parseHttpUrl(raw: string, paramName: string, message: string): URL {
  const url = parseAbsoluteUrl(raw, paramName, message);
  if (url.protocol !== "http:" && url.protocol !== "https:") {
    throw new RangeError(message);
  }
  return url;
}

/** How a server's address becomes its REST API's service root and how a session is closed, as the
 * Java client's `Tm1Dialect`: {@link Tm1Dialect.V11} is TM1 11 on-premises and
 * {@link Tm1Dialect.v12} is TM1 12 (Planning Analytics Engine). */
export abstract class Tm1Dialect {
  /** TM1 11 on-premises: the REST API is at `http(s)://host:port/api/v1/`. */
  static readonly V11: Tm1Dialect = new (class extends Tm1Dialect {
    name(): string {
      return "TM1 11";
    }

    serviceRoot(address: string): string {
      const url = parseHttpUrl(address, "address", "A TM1 11 address is the server's scheme, host and HTTP port, such as http://tm1:8010: " + address);
      let path = url.pathname.replace(/\/+$/, "");
      if (!path.endsWith("/api/v1")) path += "/api/v1";
      return `${url.protocol}//${url.host}${path}/`;
    }
  })();

  /** TM1 12 (Planning Analytics Engine) for a database in the default `tm1` instance. */
  static v12(database: string): Tm1Dialect;
  /** TM1 12 (Planning Analytics Engine) for a database in a named instance. */
  static v12(instance: string, database: string): Tm1Dialect;
  static v12(instanceOrDatabase: string, database?: string): Tm1Dialect {
    const instance = database === undefined ? "tm1" : instanceOrDatabase;
    const db = database === undefined ? instanceOrDatabase : database;
    return new V12Dialect(instance, db);
  }

  /** SalTyDB with its default database (`http(s)://host:port/api/v1/`). Uses the
   * `SalTyDBSessionToken` session cookie and skips pre-flight `$metadata` and TM1 support-fact
   * checks. */
  static saltyDb(): Tm1Dialect;
  /** SalTyDB with a named database (`http(s)://host:port/<database>/api/v1/`). Uses the
   * `SalTyDBSessionToken` session cookie and skips pre-flight `$metadata` and TM1 support-fact
   * checks. */
  static saltyDb(database: string): Tm1Dialect;
  static saltyDb(database?: string): Tm1Dialect {
    return database === undefined ? SaltyDbDialect.DEFAULT : new SaltyDbDialect(database);
  }

  abstract name(): string;

  abstract serviceRoot(address: string): string;

  /** The URL a session posts to in order to close itself on TM1. TM1 11 closes at
   * `<serviceRoot>ActiveSession/tm1.Close`; TM1 12 closes at `/<instance>/api/v1/ActiveSession/tm1s.Close`. */
  closeUrl(serviceRoot: string): string {
    const url = parseAbsoluteUrl(serviceRoot, "serviceRoot", "Not a service root: " + serviceRoot);
    const path = url.pathname.replace(/\/+$/, "");
    return `${url.protocol}//${url.host}${path}/ActiveSession/tm1.Close`;
  }

  /** The URL a session posts to in order to log in with application (service-to-service)
   * credentials, or undefined if this deployment doesn't have one. TM1 12 uses
   * `/<instance>/auth/v1/session`. */
  authSessionUrl(serviceRoot: string): string | undefined {
    parseAbsoluteUrl(serviceRoot, "serviceRoot", "Not a service root: " + serviceRoot);
    return undefined;
  }

  /** The HTTP cookie name that carries the session token: `TM1SessionId` for TM1 11 and TM1 12,
   * `SalTyDBSessionToken` for SalTyDB. */
  sessionCookieName(): string {
    return "TM1SessionId";
  }

  /** Whether sessions check requests against the server's `$metadata` and TM1 support facts before
   * sending. `true` for TM1 11 and TM1 12; `false` for SalTyDB. */
  checksMetadata(): boolean {
    return true;
  }

  /** Whether `other` is the same dialect. */
  equals(other: unknown): boolean {
    return other === this;
  }

  /** The dialect's name. */
  toString(): string {
    return `Tm1Dialect[${this.name()}]`;
  }
}

class V12Dialect extends Tm1Dialect {
  private readonly instancePath: string;
  private readonly databaseSegment: string;

  constructor(
    private readonly instance: string,
    private readonly database: string,
  ) {
    super();
    if (typeof instance !== "string") throw new TypeError("instance is required");
    if (typeof database !== "string") throw new TypeError("database is required");
    if (!instance.trim()) throw new RangeError("instance must not be blank");
    if (instance === "." || instance === ".." || !INSTANCE_SEGMENT.test(instance)) {
      throw new RangeError("A TM1 12 instance name must be a single URL path segment: " + instance);
    }
    if (!database.trim()) throw new RangeError("database must not be blank");
    this.instancePath = `/${instance}/api/v1`;
    this.databaseSegment = "/" + ODataPath.of("Databases").key(database).toString();
  }

  name(): string {
    return "TM1 12";
  }

  serviceRoot(address: string): string {
    const url = parseHttpUrl(address, "address", "A TM1 12 address is the gateway's scheme, host and HTTP port, such as http://tm1:4444: " + address);
    let path = url.pathname.replace(/\/+$/, "");
    const fullSuffix = this.instancePath + this.databaseSegment;
    const normalizedPath = path.replace(PERCENT_HEX, (m) => m.toUpperCase());
    if (normalizedPath.endsWith(fullSuffix)) {
      path = path.slice(0, path.length - fullSuffix.length) + fullSuffix;
    } else if (DATABASE_ROOT_SUFFIX.test(path)) {
      throw new RangeError("The address already names another TM1 12 database: " + address);
    } else if (path.endsWith(this.instancePath)) {
      path += this.databaseSegment;
    } else {
      path += fullSuffix;
    }
    return `${url.protocol}//${url.host}${path}/`;
  }

  override closeUrl(serviceRoot: string): string {
    const { origin, instanceRoot } = this.parseInstanceRoot(serviceRoot);
    return `${origin}${instanceRoot}/ActiveSession/tm1s.Close`;
  }

  override authSessionUrl(serviceRoot: string): string {
    const { origin, instanceRoot } = this.parseInstanceRoot(serviceRoot);
    const prefix = instanceRoot.slice(0, instanceRoot.length - "/api/v1".length);
    return `${origin}${prefix}/auth/v1/session`;
  }

  private parseInstanceRoot(serviceRoot: string): { origin: string; instanceRoot: string } {
    const url = parseHttpUrl(serviceRoot, "serviceRoot", "Not a TM1 12 service root: " + serviceRoot);
    const path = url.pathname.replace(/\/+$/, "");
    const lastSlash = path.lastIndexOf("/");
    if (lastSlash <= 0) {
      throw new RangeError("A TM1 12 database service root must include its instance API path: " + serviceRoot);
    }
    const instanceRoot = path.slice(0, lastSlash);
    const lastSegment = path.slice(lastSlash + 1);
    if (!instanceRoot.endsWith("/api/v1") || !lastSegment.startsWith("Databases(") || !lastSegment.endsWith(")")) {
      throw new RangeError("A TM1 12 database service root must end with /<instance>/api/v1/Databases('<db>')/: " + serviceRoot);
    }
    const instancePrefix = instanceRoot.slice(0, instanceRoot.length - "/api/v1".length);
    const prefixSlash = instancePrefix.lastIndexOf("/");
    const instanceSegment = prefixSlash < 0 ? "" : instancePrefix.slice(prefixSlash + 1);
    if (!instanceSegment || instanceSegment === "." || instanceSegment === ".." || !INSTANCE_SEGMENT.test(instanceSegment)) {
      throw new RangeError("A TM1 12 database service root must include a valid instance segment before /api/v1: " + serviceRoot);
    }
    return { origin: `${url.protocol}//${url.host}`, instanceRoot };
  }

  override equals(other: unknown): boolean {
    return other instanceof V12Dialect && other.instance === this.instance && other.database === this.database;
  }

  override toString(): string {
    return `Tm1Dialect[${this.name()}, ${this.instance}/${this.database}]`;
  }
}

class SaltyDbDialect extends Tm1Dialect {
  static readonly DEFAULT = new SaltyDbDialect(undefined);

  private readonly databaseSuffix: string | undefined;

  constructor(private readonly database: string | undefined) {
    super();
    if (database !== undefined) {
      if (typeof database !== "string") throw new TypeError("database is required");
      if (!database.trim()) throw new RangeError("database must not be blank");
      if (database === "." || database === ".." || !INSTANCE_SEGMENT.test(database)) {
        throw new RangeError("A SalTyDB database name must be a single URL path segment: " + database);
      }
      this.databaseSuffix = `/${database}/api/v1`;
    }
  }

  name(): string {
    return "SalTyDB";
  }

  serviceRoot(address: string): string {
    const url = parseHttpUrl(address, "address", "A SalTyDB address is the server's scheme, host and HTTP port, such as http://saltydb:8080: " + address);
    let path = url.pathname.replace(/\/+$/, "");
    if (this.databaseSuffix === undefined) {
      if (!path.endsWith("/api/v1")) path += "/api/v1";
    } else if (path.endsWith(this.databaseSuffix)) {
      // Already addresses this database's API root
    } else if (path.endsWith("/api/v1")) {
      throw new RangeError("The address already names another SalTyDB API root: " + address);
    } else {
      path += this.databaseSuffix;
    }
    return `${url.protocol}//${url.host}${path}/`;
  }

  override sessionCookieName(): string {
    return "SalTyDBSessionToken";
  }

  override checksMetadata(): boolean {
    return false;
  }

  override equals(other: unknown): boolean {
    return other instanceof SaltyDbDialect && other.database === this.database;
  }

  override toString(): string {
    return this.database === undefined ? `Tm1Dialect[${this.name()}]` : `Tm1Dialect[${this.name()}, ${this.database}]`;
  }
}
