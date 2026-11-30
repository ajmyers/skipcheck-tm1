// SPDX-License-Identifier: Apache-2.0

// The spec (spec/tm1-api.json), with the lookups every emitter needs, as tm1_pygen's spec.py and
// Tm1.Codegen's Spec.cs.

/** A fact of the spec's `support` section: what a range of TM1 versions does with a feature. */
export interface SpecSupportFact {
  feature: string;
  status: string;
  from: string | null;
  before: string | null;
  observed: string[];
  reason: string;
  replacement: string | null;
  condition: string | null;
  evidence: string[];
  source: string;
}

export interface SpecProperty {
  name: string;
  type: string;
  collection?: boolean;
  nullable?: boolean;
  description?: string;
  since?: string;
  deprecated?: { version?: string; reason?: string } | null;
  departure?: { read?: string; note?: string };
  undeclared?: { source?: string; observedIn?: string[] };
  lenientDate?: { note?: string };
  containsTarget?: boolean;
}

export interface SpecType {
  name: string;
  qualifiedName: string;
  kind: "entity" | "complex";
  baseType: string | null;
  abstract?: boolean;
  key?: string[];
  open?: boolean;
  derivedTypes?: string[];
  description?: string;
  since?: string;
  deprecated?: { version?: string; reason?: string } | null;
  properties?: SpecProperty[];
  navigationProperties?: SpecProperty[];
  write?: {
    observedIn?: string[];
    create: { required?: string[]; properties: Record<string, string> };
    patch: { properties: Record<string, string>; nullRefused?: string[]; rename?: string };
    collections?: Record<string, string>;
  };
}

export interface SpecEnum {
  name: string;
  qualifiedName: string;
  flags: boolean;
  description?: string;
  since?: string;
  deprecated?: { version?: string; reason?: string } | null;
  members: { name: string; value: number; description?: string; since?: string }[];
}

export interface SpecOperation {
  kind: "action" | "function";
  name: string;
  qualifiedName: string;
  pathName: string;
  bound: boolean;
  binding?: { type: string; collection: boolean };
  description?: string;
  since?: string;
  deprecated?: { version?: string; reason?: string } | null;
  parameters?: { name: string; type: string; collection?: boolean; nullable?: boolean }[];
  returns?: { type: string; collection?: boolean } | null;
}

export interface SpecDocument {
  specVersion: number;
  source: { schemaVersion: string };
  schemas: { namespace: string; alias?: string }[];
  enums: SpecEnum[];
  types: SpecType[];
  operations: SpecOperation[];
  container: {
    entitySets?: { name: string; entityType: string }[];
    actionImports?: { name: string; operation: string }[];
    functionImports?: { name: string; operation: string }[];
  };
  endpoints: { id: string }[];
  /** The write types to generate (`CubeCreate`), each with the setters it offers, by the JSON
   * name each writes (`Dimensions@odata.bind` for a binding), and why: what the probe verified or
   * an exception kept. A type absent gets no write type. */
  offers?: Record<string, Record<string, Record<string, string>>>;
  /** The write plan, worked out once by tm1-codegen: per write type, everything a generator writes
   * out for it. */
  builders: Record<string, SpecBuilder>;
  /** What each TM1 version does with a feature beyond its `$metadata`, by feature then range. */
  support?: SpecSupportFact[];
}

/** A write type in the write plan (the spec's `builders`). */
export interface SpecBuilder {
  type: string;
  write: "create" | "patch";
  base: string | null;
  odataType: string | null;
  open: boolean;
  /** What `build()` checks is set, without `@odata.bind`. */
  required: string[];
  /** In the order they're declared, the root's level first. */
  setters: {
    json: string;
    declaredOn: string;
    navigation: boolean;
    collection: boolean;
    set: boolean;
    bind: boolean;
    /** The write type a structured value's setter takes. */
    value: string | null;
  }[];
  /** What `builder(read)` does; for a root's patch, what its `of()` falls back to; null for a root's create. */
  fromRead: {
    copy: { json: string; via: "builder" | "of" | null; value: string | null }[];
    bindings: { json: string; collection: boolean; by: "key" | "uniqueName"; set: string; key: string }[];
    undeclared: string[] | null;
  } | null;
  /** A root's: its subtypes' write types, by the read's type. */
  dispatch: { type: string; builder: string }[] | null;
}

export class Spec {
  readonly typeByName = new Map<string, SpecType>();
  readonly enumByName = new Map<string, SpecEnum>();
  readonly aliases = new Map<string, string>();

  constructor(readonly doc: SpecDocument) {
    for (const t of doc.types) this.typeByName.set(t.qualifiedName, t);
    for (const e of doc.enums) this.enumByName.set(e.qualifiedName, e);
    for (const s of doc.schemas) if (s.alias) this.aliases.set(s.namespace, s.alias);
  }

  get types(): SpecType[] {
    return this.doc.types;
  }

  get enums(): SpecEnum[] {
    return this.doc.enums;
  }

  base(t: SpecType): SpecType | undefined {
    return t.baseType ? this.typeByName.get(t.baseType) : undefined;
  }

  root(t: SpecType): SpecType {
    let current = t;
    for (let b = this.base(current); b; b = this.base(current)) current = b;
    return current;
  }

  /** The type and the types it derives from, root first. */
  chain(t: SpecType): SpecType[] {
    const chain = [t];
    for (let b = this.base(t); b; b = this.base(b)) chain.unshift(b);
    return chain;
  }

  derived(t: SpecType): SpecType[] {
    return (t.derivedTypes ?? []).map((d) => this.typeByName.get(d)!);
  }

  /** A write type's plan (`CubeCreate`); undefined for one that isn't generated. */
  builder(name: string): SpecBuilder | undefined {
    return this.doc.builders[name];
  }

  aliasName(qualified: string): string {
    for (const [ns, alias] of this.aliases) {
      if (qualified.startsWith(ns + ".")) return alias + qualified.slice(ns.length);
    }
    return qualified;
  }
}

/** TypeScript names for TM1's, by the Java client's rules. */
export const Names = {
  /** The Java client's `componentName`, capitalized: `ID` → `Id`, `UIData` → `UiData`. */
  member(property: string): string {
    let upper = 0;
    while (upper < property.length && /[A-Z]/.test(property[upper]!)) upper++;
    let camel: string;
    if (upper === property.length) camel = property.toLowerCase();
    else if (upper <= 1) camel = property[0]!.toLowerCase() + property.slice(1);
    else camel = property.slice(0, upper - 1).toLowerCase() + property.slice(upper - 1);
    const pascal = camel[0]!.toUpperCase() + camel.slice(1);
    return pascal.replace(/[^A-Za-z0-9_]/g, "_");
  },

  /** The Java client's `componentName`: a builder method, `ID` → `id`, `Name` → `name`. */
  method(property: string): string {
    const m = Names.member(property);
    return m[0]!.toLowerCase() + m.slice(1);
  },

  /** The Java client's `constantName` words, in Pascal case: `Chore` + `Activate` → `ChoreActivate`. */
  constant(name: string): string {
    let snake = name.replace(/([a-z])([A-Z])/g, "$1_$2");
    snake = snake.replace(/([A-Z]+)([A-Z][a-z])/g, "$1_$2");
    snake = snake.replace(/[^A-Za-z0-9_]/g, "_");
    const s = snake
      .split("_")
      .filter((w) => w.length > 0)
      .map((w) => w[0]!.toUpperCase() + w.slice(1).toLowerCase())
      .join("");
    return /^[0-9]/.test(s) ? "_" + s : s;
  },

  unique(name: string, taken: Set<string>): string {
    let candidate = name;
    for (let n = 2; taken.has(candidate); n++) candidate = name + n;
    taken.add(candidate);
    return candidate;
  },

  /** A property key: bare when it's an identifier, quoted otherwise. */
  key(name: string): string {
    return /^[A-Za-z_$][A-Za-z0-9_$]*$/.test(name) ? name : JSON.stringify(name);
  },

  /** Text for a JSDoc comment. */
  doc(text: string): string {
    return text.replace(/\*\//g, "*\\/").replace(/\s+/g, " ").trim();
  },
};

export const HEADER =
  "// SPDX-License-Identifier: Apache-2.0\n\n// Generated from spec/tm1-api.json by the TypeScript client's codegen: don't edit, don't commit.\n/* eslint-disable */\n";

/** A JSDoc comment from a description and the item's since/deprecated notes, or nothing. */
export function jsdoc(indent: string, text: string | undefined, item: { since?: string; deprecated?: { version?: string; reason?: string } | null }): string {
  const parts: string[] = [];
  if (text && text.trim()) parts.push(Names.doc(text));
  if (item.since) parts.push(`Since TM1 schema ${item.since}.`);
  let deprecated = "";
  if (item.deprecated && typeof item.deprecated === "object") {
    deprecated = `Deprecated in TM1 schema ${item.deprecated.version}` + (item.deprecated.reason ? ": " + Names.doc(item.deprecated.reason) : ".");
  }
  if (parts.length === 0 && !deprecated) return "";
  let out = `${indent}/** ${parts.join(" ")}`;
  if (deprecated) out += `${parts.length ? ` @deprecated ` : `@deprecated `}${deprecated}`;
  return out + " */\n";
}
