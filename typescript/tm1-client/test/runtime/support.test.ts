// SPDX-License-Identifier: Apache-2.0

import { readFileSync } from "node:fs";
import { describe, expect, it } from "vitest";
import { Tm1SupportFacts } from "../../src/generated/index.js";
import { Tm1SupportFact, Tm1Version } from "../../src/index.js";
import { Repo } from "../support/repo.js";

function fact(from: string | null, before: string | null): Tm1SupportFact {
  return new Tm1SupportFact(
    "EntitySet Threads",
    "INERT",
    from === null ? null : Tm1Version.parse(from),
    before === null ? null : Tm1Version.parse(before),
    [Tm1Version.parse("12.6.7")],
    "r",
  );
}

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

/** The Java client's `Tm1SupportFactTest`. */
describe("Tm1SupportFact", () => {
  it("applies from its first version up to not including its last", () => {
    const f = fact("12.0", "12.7");
    expect(f.appliesTo(Tm1Version.parse("11.8.03500.6"))).toBe(false);
    expect(f.appliesTo(Tm1Version.parse("12"))).toBe(true);
    expect(f.appliesTo(Tm1Version.parse("12.6.7"))).toBe(true);
    expect(f.appliesTo(Tm1Version.parse("12.7.0"))).toBe(false);
    expect(f.appliesTo("12.10")).toBe(false);
  });

  it("refuses a fact without its feature or reason", () => {
    const observed = [Tm1Version.parse("12.6.7")];
    expect(() => new Tm1SupportFact(null as unknown as string, "INERT", null, null, observed, "r")).toThrow(TypeError);
    expect(() => new Tm1SupportFact("EntitySet Threads", "INERT", null, null, observed, null as unknown as string)).toThrow(TypeError);
  });

  it("compares by value", () => {
    expect(fact("12.0", null).equals(fact("12.0", null))).toBe(true);
    expect(fact("12.0", null).equals(fact("12.1", null))).toBe(false);
  });

  it("an open end reaches every version that way", () => {
    expect(fact(null, "12.0").appliesTo(Tm1Version.parse("11.8.02900.8"))).toBe(true);
    expect(fact("12.0", null).appliesTo(Tm1Version.parse("99"))).toBe(true);
  });

  it("the generated facts are the spec's", () => {
    const spec = JSON.parse(readFileSync(Repo.spec, "utf8")) as { support: SpecFact[] };
    const line = (f: SpecFact): string =>
      [f.feature, f.status.toUpperCase(), f.from ?? "-", f.before ?? "-", f.observed.join(","), f.reason, f.replacement ?? "-", f.condition ?? "-"].join("|");
    const expected = spec.support.map(line);
    const generated = Tm1SupportFacts.ALL.map((f) =>
      [
        f.feature,
        f.status,
        f.from?.toString() ?? "-",
        f.before?.toString() ?? "-",
        f.observed.map(String).join(","),
        f.reason,
        f.replacement ?? "-",
        f.condition ?? "-",
      ].join("|"),
    );
    expect(expected.length).toBeGreaterThan(0);
    expect(generated).toEqual(expected);
  });
});
