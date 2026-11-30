// SPDX-License-Identifier: Apache-2.0

// Emits support.ts: `Tm1SupportFacts`, every fact of the spec's `support` section, as the Java
// client's generated `Tm1SupportFacts`.

import { HEADER, type Spec } from "./spec.js";

const STATUSES = ["UNSUPPORTED", "INERT", "IGNORED", "REJECTED", "CONDITIONAL", "PARTIAL"];

export function emitSupport(spec: Spec): string {
  const lit = (s: string | null | undefined): string => (s == null ? "null" : JSON.stringify(s));
  const version = (s: string | null | undefined): string => (s == null ? "null" : `Tm1Version.parse(${JSON.stringify(s)})`);
  let out = HEADER;
  out += 'import { Tm1SupportFact, Tm1Version } from "../version/index.js";\n\n';
  out +=
    "/** What each TM1 version does with a feature beyond what its `$metadata` says: endpoints a version\n * declares but answers with nothing, writes it drops or refuses. Each fact is checked against real\n * servers (#494). Generated from `spec/tm1-api.json`'s `support` section. */\n";
  out += "export const Tm1SupportFacts: { readonly ALL: readonly Tm1SupportFact[] } = {\n";
  out += "  /** Every fact, by feature, then range. */\n";
  out += "  ALL: Object.freeze([\n";
  for (const f of spec.doc.support ?? []) {
    const status = f.status.toUpperCase();
    if (!STATUSES.includes(status)) throw new Error(`${f.feature}: unknown support status ${f.status}`);
    const observed = `[${f.observed.map((v) => version(v)).join(", ")}]`;
    out += `    new Tm1SupportFact(${lit(f.feature)}, ${lit(status)}, ${version(f.from)}, ${version(f.before)}, ${observed}, ${lit(f.reason)}, ${lit(f.replacement)}, ${lit(f.condition)}),\n`;
  }
  out += "  ]),\n};\n";
  return out;
}
