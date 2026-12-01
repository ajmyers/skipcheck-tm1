// SPDX-License-Identifier: Apache-2.0

import { readFileSync } from "node:fs";
import { describe, expect, it } from "vitest";
import { Tm1SupportWarning, Tm1UnsupportedOperationException, Tm1Version, type Tm1SupportMode } from "../../src/index.js";
import { Repo } from "../support/repo.js";
import { ScriptedTm1 } from "../support/scripted-tm1.js";

const SETTING = "GET ActiveConfiguration/Administration/LegacyTransactionLog";
const THREADS = "EntitySet Threads";
const LOG_ENTRIES = "EntitySet TransactionLogEntries";

const scripted = (): ScriptedTm1 =>
  new ScriptedTm1()
    .on("GET Server?$select=ProductVersion", () => ScriptedTm1.json(200, '{"ProductVersion":"12.6.7"}'))
    .on("GET $metadata", () => ScriptedTm1.xml(readFileSync(Repo.snapshotFor("12.6.0"), "utf8")));

async function refusal(promise: Promise<unknown>): Promise<Tm1UnsupportedOperationException> {
  const error: unknown = await promise.then(
    () => undefined,
    (e: unknown) => e,
  );
  expect(error).toBeInstanceOf(Tm1UnsupportedOperationException);
  return error as Tm1UnsupportedOperationException;
}

/** The Java client's `Tm1SessionSupportTest`: checking calls to features through the session, by its
 * support mode, against a scripted TM1 12.6.7 and the generated facts. */
describe("Tm1SessionSupport", () => {
  it("warns the listener of each call about what is lost", async () => {
    const heard: Tm1SupportWarning[] = [];
    const session = scripted().session((b) => b.onWarning((w) => heard.push(w)));
    expect(session.supportMode()).toBe("WARN");
    const warnings = await session.checkSupport([THREADS, "EntitySet Cubes"]);
    expect(warnings).toHaveLength(1);
    expect(warnings[0]!.equals(new Tm1SupportWarning(THREADS, "INERT", Tm1Version.parse("12.6.7"), warnings[0]!.reason, "EntitySet Jobs", null, true))).toBe(
      true,
    );
    expect(await session.checkSupport([THREADS])).toHaveLength(1);
    expect(heard.map((w) => w.feature)).toEqual([THREADS, THREADS]);
  });

  it("refuses what the version rejects without warning", async () => {
    const heard: Tm1SupportWarning[] = [];
    const session = scripted().session((b) => b.onWarning((w) => heard.push(w)));
    expect((await refusal(session.checkSupport([THREADS, "Patch User/Enabled"]))).missing).toBe("Patch User/Enabled");
    expect(heard, "a refused call isn't warned about").toEqual([]);
  });

  it("each view holds calls as its mode says", async () => {
    const session = scripted().session((b) => b.supportMode("STRICT"));
    await refusal(session.checkSupport([THREADS]));
    const heard: Tm1SupportWarning[] = [];
    const off = session.withSupportMode("OFF").withOnWarning((w) => heard.push(w));
    expect(off.supportMode()).toBe("OFF");
    expect(off.withSandbox("Mine").supportMode(), "other views keep it").toBe("OFF");
    expect(await off.checkSupport([THREADS, "Patch User/Enabled"])).toEqual([]);
    expect(heard).toEqual([]);
    // $metadata isn't out of date: what it lacks is refused in every mode
    expect((await refusal(off.checkSupport(["EntitySet Bananas"]))).missing).toBe("EntitySet Bananas");
  });

  it("reads a conditional setting once per session", async () => {
    const tm1 = scripted().on(SETTING, () => ScriptedTm1.status(204));
    const session = tm1.session();
    const [first, second] = await Promise.all([session.checkSupport([LOG_ENTRIES]), session.withSandbox("Mine").checkSupport([LOG_ENTRIES])]);
    expect(first).toHaveLength(1);
    expect(first[0]!.status).toBe("CONDITIONAL");
    expect(first[0]!.condition).toBe("Administration/LegacyTransactionLog");
    expect(second).toHaveLength(1);
    // Off, it answers with nothing
    await refusal(session.withSupportMode("STRICT").checkSupport([LOG_ENTRIES]));
    expect(tm1.requests(SETTING)).toHaveLength(1);
  });

  it("sends a conditional feature whose setting is on", async () => {
    const tm1 = scripted().on(SETTING, () => ScriptedTm1.json(200, '{"value":"PT1H"}'));
    expect(await tm1.session((b) => b.supportMode("STRICT")).checkSupport([LOG_ENTRIES])).toEqual([]);
  });

  it("only warns of a setting it cant read", async () => {
    const tm1 = scripted().on(SETTING, () => ScriptedTm1.json(403, '{"error":{"code":"","message":"No"}}'));
    const session = tm1.session((b) => b.supportMode("STRICT"));
    expect(await session.checkSupport([LOG_ENTRIES])).toHaveLength(1);
    expect(await session.checkSupport([LOG_ENTRIES])).toHaveLength(1);
    expect(tm1.requests(SETTING), "not tried again").toHaveLength(1);
  });

  it("a listener that throws doesnt fail the call", async () => {
    const session = scripted().session((b) =>
      b.onWarning(() => {
        throw new Error("listener bug");
      }),
    );
    expect(await session.checkSupport([THREADS])).toHaveLength(1);
  });

  it("checks nothing without features", async () => {
    const tm1 = scripted();
    expect(await tm1.session().checkSupport([])).toEqual([]);
    expect(tm1.requests("GET $metadata")).toEqual([]);
  });

  it("answers from the facts alone without checking capabilities", async () => {
    const tm1 = scripted();
    const warnings = await tm1.session((b) => b.checkCapabilities(false)).checkSupport([THREADS]);
    expect(warnings.map((w) => w.status)).toEqual(["INERT"]);
    expect(tm1.requests("GET $metadata")).toEqual([]);
  });

  it("refuses what isn't a mode or a listener", () => {
    const session = scripted().session();
    expect(() => session.withSupportMode("LOUD" as Tm1SupportMode)).toThrow(RangeError);
    expect(() => session.withOnWarning(undefined as unknown as (w: Tm1SupportWarning) => void)).toThrow(TypeError);
  });
});
