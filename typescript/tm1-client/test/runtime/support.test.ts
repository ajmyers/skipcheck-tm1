// SPDX-License-Identifier: Apache-2.0

import { readFileSync } from "node:fs";
import { describe, expect, it } from "vitest";
import { Tm1SupportFacts } from "../../src/generated/index.js";
import {
  Tm1Support,
  Tm1SupportFact,
  type Tm1SupportMode,
  Tm1SupportModes,
  type Tm1SupportOutcome,
  type Tm1SupportStatus,
  Tm1SupportWarning,
  Tm1UnsupportedOperationException,
  Tm1Version,
} from "../../src/index.js";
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
  it("refuses the supported status", () => {
    expect(() => new Tm1SupportFact("EntitySet Threads", "SUPPORTED", null, null, [], "r")).toThrow(RangeError);
  });

  it("is observed on the versions it lists compared as versions", () => {
    const f = new Tm1SupportFact("Patch Link/URL", "REJECTED", null, Tm1Version.parse("12.0"), [Tm1Version.parse("11.8.03500.6")], "r");
    expect(f.observedOn(Tm1Version.parse("11.8.3500.6"))).toBe(true);
    expect(f.observedOn("11.8.03500.6.0")).toBe(true);
    expect(f.observedOn("11.8.02900.8")).toBe(false);
  });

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

const THREADS = new Tm1SupportFact("EntitySet Threads", "INERT", Tm1Version.parse("12.0"), null, [Tm1Version.parse("12.6.7")], "r", "EntitySet Jobs");

/** The Java client's `Tm1SupportTest`: what it answers for each version is in
 * spec/conformance/support.json (test/conformance/support.test.ts). */
describe("Tm1Support", () => {
  it("refuses a fact for another feature or a supported answer with a fact", () => {
    expect(() => new Tm1Support("EntitySet Jobs", "INERT", THREADS, true)).toThrow(RangeError);
    expect(() => new Tm1Support("EntitySet Threads", "SUPPORTED", THREADS, false)).toThrow(RangeError);
  });

  it.each(["", "Threads", "EntitySet", "EntitySet Threads extra", "Action Unload", "Patch User", "Delete User/Name", "entityset Threads"])(
    "refuses what isn't a feature: '%s'",
    (notOne) => {
      expect(() => Tm1Support.of(notOne, "12.6.7", [])).toThrow(RangeError);
    },
  );

  it("the generated facts are all features", () => {
    for (const f of Tm1SupportFacts.ALL) expect(Tm1Support.of(f.feature, null, Tm1SupportFacts.ALL).status, f.feature).toBe("SUPPORTED");
  });

  it("compares by value", () => {
    expect(Tm1Support.of("EntitySet Threads", "12.6.7", [THREADS]).equals(new Tm1Support("EntitySet Threads", "INERT", THREADS, true))).toBe(true);
    expect(Tm1Support.of("EntitySet Threads", "12.0", [THREADS]).equals(new Tm1Support("EntitySet Threads", "INERT", THREADS, true))).toBe(false);
  });
});

const V12 = Tm1Version.parse("12.6.7");
const V13 = Tm1Version.parse("13.0");

const modeFact = (feature: string, status: Tm1SupportStatus): Tm1SupportFact =>
  new Tm1SupportFact(feature, status, Tm1Version.parse("12.0"), null, [V12], "Because.");

const outcomes = (support: Tm1Support, setting: boolean | null): Tm1SupportOutcome[] =>
  (["WARN", "STRICT", "OFF"] as Tm1SupportMode[]).map((mode) => Tm1SupportModes.outcome(mode, support, setting));

const factOutcomes = (f: Tm1SupportFact, version: Tm1Version, setting: boolean | null): Tm1SupportOutcome[] =>
  outcomes(Tm1Support.of(f.feature, version, [f]), setting);

describe("Tm1SupportMode", () => {
  it("warns about what is lost and refuses what would fail", () => {
    expect(factOutcomes(modeFact("EntitySet Threads", "INERT"), V12, null)).toEqual(["WARN", "REFUSE", "SEND"]);
    expect(factOutcomes(modeFact("Patch Cube/Rules", "IGNORED"), V12, null)).toEqual(["WARN", "REFUSE", "SEND"]);
    expect(factOutcomes(modeFact("Patch User/Enabled", "REJECTED"), V12, null)).toEqual(["REFUSE", "REFUSE", "SEND"]);
    expect(factOutcomes(modeFact("Action Cube/Unload", "UNSUPPORTED"), V12, null)).toEqual(["REFUSE", "REFUSE", "SEND"]);
  });

  it("only warns of a refusal not seen on the version", () => {
    expect(factOutcomes(modeFact("Patch User/Enabled", "REJECTED"), V13, null)).toEqual(["WARN", "REFUSE", "SEND"]);
  });

  it("refuses what the metadata lacks in every mode", () => {
    const missing = new Tm1Support("EntitySet Jobs", "UNSUPPORTED", null, true);
    expect(outcomes(missing, null)).toEqual(["REFUSE", "REFUSE", "REFUSE"]);
  });

  it("sends what is supported or partial in every mode", () => {
    expect(outcomes(Tm1Support.of("EntitySet Cubes", V12, []), null)).toEqual(["SEND", "SEND", "SEND"]);
    expect(factOutcomes(modeFact("ActionImport ExecuteMDXStatement", "PARTIAL"), V12, null)).toEqual(["SEND", "SEND", "SEND"]);
  });

  it("holds a conditional feature by its setting", () => {
    const conditional = new Tm1SupportFact(
      "EntitySet TransactionLogEntries",
      "CONDITIONAL",
      Tm1Version.parse("12.0"),
      null,
      [V12],
      "Needs the setting.",
      null,
      "Administration/LegacyTransactionLog",
    );
    const support = Tm1Support.of(conditional.feature, V12, [conditional]);
    expect(outcomes(support, true)).toEqual(["SEND", "SEND", "SEND"]);
    expect(outcomes(support, false)).toEqual(["WARN", "REFUSE", "SEND"]);
    // A setting that can't be read is never a refusal
    expect(outcomes(support, null)).toEqual(["WARN", "WARN", "SEND"]);
  });

  it("refuses what isn't a mode", () => {
    expect(() => Tm1SupportModes.outcome("LOUD" as Tm1SupportMode, Tm1Support.of("EntitySet Cubes", V12, []), null)).toThrow(RangeError);
  });
});

const THREADS_FACT = new Tm1SupportFact(
  "EntitySet Threads",
  "INERT",
  Tm1Version.parse("12.0"),
  null,
  [V12],
  "TM1 12 lists running work as jobs.",
  "EntitySet Jobs",
);

describe("Tm1SupportWarning", () => {
  it("carries the facts reason replacement and certification", () => {
    const warning = Tm1SupportWarning.of(Tm1Support.of("EntitySet Threads", V12, [THREADS_FACT]), V12);
    expect(warning.equals(new Tm1SupportWarning("EntitySet Threads", "INERT", V12, "TM1 12 lists running work as jobs.", "EntitySet Jobs", null, true))).toBe(
      true,
    );
    expect(warning.message()).toBe("EntitySet Threads answers with nothing on TM1 12.6.7: TM1 12 lists running work as jobs. Use EntitySet Jobs instead.");
  });

  it("says when it wasnt seen on the version", () => {
    const warning = Tm1SupportWarning.of(Tm1Support.of("EntitySet Threads", V13, [THREADS_FACT]), V13);
    expect(warning.certified).toBe(false);
    expect(warning.message()).toBe(
      "EntitySet Threads answers with nothing on TM1 13.0 (seen on other versions, not this one): TM1 12 lists running work as jobs. Use EntitySet Jobs instead.",
    );
  });

  it("refuses with the feature as what is missing", () => {
    const enabled = new Tm1SupportFact("Patch User/Enabled", "REJECTED", Tm1Version.parse("12.0"), null, [V12], "TM1 12 refuses it as deprecated.");
    const refusal = Tm1SupportWarning.of(Tm1Support.of("Patch User/Enabled", V12, [enabled]), V12).refusal();
    expect(refusal).toBeInstanceOf(Tm1UnsupportedOperationException);
    expect(refusal.missing).toBe("Patch User/Enabled");
    expect(refusal.message).toBe("Patch User/Enabled fails the request on TM1 12.6.7: TM1 12 refuses it as deprecated.");
    expect(refusal.mayHaveApplied()).toBe(false);
  });

  it("names the setting a conditional feature depends on", () => {
    const log = new Tm1SupportFact(
      "EntitySet TransactionLogEntries",
      "CONDITIONAL",
      Tm1Version.parse("12.0"),
      null,
      [V12],
      "Needs the setting.",
      null,
      "Administration/LegacyTransactionLog",
    );
    const warning = Tm1SupportWarning.of(Tm1Support.of(log.feature, V12, [log]), V12);
    expect(warning.condition).toBe("Administration/LegacyTransactionLog");
    expect(warning.message()).toBe(
      "EntitySet TransactionLogEntries depends on the setting ActiveConfiguration/Administration/LegacyTransactionLog on TM1 12.6.7: Needs the setting.",
    );
  });
});
