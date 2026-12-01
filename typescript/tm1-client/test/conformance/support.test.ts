// SPDX-License-Identifier: Apache-2.0

import { readFileSync } from "node:fs";
import { join } from "node:path";
import { describe, expect, it } from "vitest";
import { Tm1Capabilities, Tm1Support, Tm1SupportFact, Tm1SupportModes, type Tm1SupportStatus, Tm1Version } from "../../src/index.js";
import { Repo } from "../support/repo.js";

interface SpecFact {
  feature: string;
  status: string;
  from: string | null;
  before: string | null;
  observed: string[];
  reason: string;
  replacement: string | null;
  condition: string | null;
}

interface Case {
  id: string;
  feature: string;
  productVersion: string | null;
  schema?: string;
  condition?: "on" | "off" | "unreadable";
  facts: SpecFact[];
  expect: { status: string; fact: number | null; certified: boolean; outcomes: Record<string, string> } | { error: string };
}

const FILE = JSON.parse(readFileSync(join(Repo.conformance, "support.json"), "utf8")) as { specVersion: number; cases: Case[] };

const version = (text: string | null): Tm1Version | null => (text === null ? null : Tm1Version.parse(text));

const fact = (f: SpecFact): Tm1SupportFact =>
  new Tm1SupportFact(
    f.feature,
    f.status.toUpperCase() as Tm1SupportStatus,
    version(f.from),
    version(f.before),
    f.observed.map((v) => Tm1Version.parse(v)),
    f.reason,
    f.replacement,
    f.condition,
  );

function answer(c: Case, facts: Tm1SupportFact[]): Tm1Support {
  const v = version(c.productVersion);
  if (c.schema !== undefined) return Tm1Capabilities.parse(readFileSync(Repo.snapshotFor(c.schema), "utf8"), v ?? undefined, facts).status(c.feature);
  return Tm1Support.of(c.feature, v, facts);
}

/** Every case of spec/conformance/support.json, as the Java client's `SupportConformanceTest`: what a
 * server's support status is for a feature, from the case's own facts, and its `$metadata` where the
 * case has a schema, and what each `Tm1SupportMode` does with a call to it. */
describe("SupportConformance", () => {
  it("reads the file it knows", () => {
    expect(FILE.specVersion).toBe(1);
    expect(FILE.cases.length).toBeGreaterThan(0);
  });

  it.each(FILE.cases.map((c) => [c.id, c] as const))("answers every case: %s", (_id, c) => {
    const facts = c.facts.map(fact);
    if ("error" in c.expect) {
      expect(c.expect.error).toBe("argument");
      expect(() => answer(c, facts)).toThrow(RangeError);
      return;
    }
    const support = answer(c, facts);
    expect(support.feature).toBe(c.feature);
    expect(support.status.toLowerCase()).toBe(c.expect.status);
    expect(support.certified).toBe(c.expect.certified);
    const expected = c.expect.fact === null ? null : facts[c.expect.fact]!;
    expect(support.fact === null ? null : support.fact.equals(expected!) ? "same" : "other").toBe(expected === null ? null : "same");
    const setting = { on: true, off: false, unreadable: null }[c.condition ?? "unreadable"];
    expect(Object.keys(c.expect.outcomes)).toHaveLength(Tm1SupportModes.ALL.length);
    for (const mode of Tm1SupportModes.ALL) {
      expect(Tm1SupportModes.outcome(mode, support, setting).toLowerCase(), mode).toBe(c.expect.outcomes[mode.toLowerCase()]);
    }
  });
});
