// SPDX-License-Identifier: Apache-2.0

import { readdirSync, readFileSync, statSync } from "node:fs";
import { basename, join, relative, sep } from "node:path";
import { describe, expect, it } from "vitest";
import { lines } from "./coverage-gate.test.js";
import { type Exclusions, exclusions, javaTests, key, portTests } from "./java-live-parity.test.js";
import { Repo } from "./support/repo.js";

const TESTS = join(Repo.typescript, "test");
const EXCLUDED = "unit-excluded.txt";

/** Java's live tests: test/java-live-parity.test.ts holds this client to those. */
const LIVE = /(Tm1Test|BehaviorTest)$/;

function files(dir: string, suffix: string): string[] {
  const out: string[] = [];
  for (const name of readdirSync(dir).sort()) {
    const path = join(dir, name);
    if (statSync(path).isDirectory()) out.push(...files(path, suffix));
    else if (name.endsWith(suffix)) out.push(path);
  }
  return out;
}

/** Every Java `ClassName#methodName` that recorded calls into `spec/conformance/calls/*.json`
 * (each case's id is `ClassName#methodName#<n>`). */
function recordedConformanceTests(): Set<string> {
  const recorded = new Set<string>();
  const callsDir = join(Repo.conformance, "calls");
  for (const file of files(callsDir, ".json")) {
    const data = JSON.parse(readFileSync(file, "utf8")) as { cases?: Array<{ id?: string }> };
    for (const entry of data.cases ?? []) {
      if (typeof entry.id !== "string") continue;
      const parts = entry.id.split("#");
      if (parts.length >= 2) recorded.add(`${parts[0]}#${parts[1]}`);
    }
  }
  if (recorded.size === 0) throw new Error(`no recorded conformance calls found in ${callsDir}`);
  return recorded;
}

/** Each Java unit test class that is not live, with its unrecorded test methods: a class whose
 * tests are all recorded (or absent) isn't one. */
function javaUnitTests(): Map<string, string[]> {
  const recorded = recordedConformanceTests();
  const out = new Map<string, string[]>();
  for (const file of files(Repo.javaTests, "Test.java")) {
    const cls = basename(file, ".java");
    if (LIVE.test(cls)) continue;
    if (out.has(cls)) throw new Error(`two Java classes named ${cls}`);
    const source = readFileSync(file, "utf8");
    const tests = javaTests(source).filter((method) => !recorded.has(`${cls}#${method}`));
    if (tests.length > 0) out.set(cls, tests);
  }
  return out;
}

/** The runnable titles of every test in test/, outside test/live, counted by key. */
function unitTestsHere(): Map<string, number> {
  const out = new Map<string, number>();
  for (const file of files(TESTS, ".test.ts")) {
    if (relative(TESTS, file).split(sep)[0] === "live") continue;
    for (const title of portTests(readFileSync(file, "utf8")).titles) {
      const k = key(title);
      out.set(k, (out.get(k) ?? 0) + 1);
    }
  }
  return out;
}

/** What keeps the unit tests here from being Java's: `java` is Java's unit test classes and their
 * methods, `here` the count of every runnable unit test of this client by key. */
export function problems(java: Map<string, string[]>, here: Map<string, number>, excluded: Exclusions): string[] {
  // Keyed by normalized key(method) so acronym casing differences (readsUrl vs readsURL) share one bucket
  const wanting = new Map<string, string[]>();
  for (const [cls, methods] of java) {
    for (const method of methods) {
      if (!excluded.classes.has(cls) && !excluded.methods.has(`${cls}#${method}`)) {
        const k = key(method);
        const list = wanting.get(k) ?? [];
        list.push(`${cls}#${method}`);
        wanting.set(k, list);
      }
    }
  }
  const spare = (method: string): boolean => {
    const k = key(method);
    return (here.get(k) ?? 0) > (wanting.get(k)?.length ?? 0);
  };

  const out = excluded.malformed.map((l) => `${EXCLUDED}: '${l}' isn't 'Class#method: reason' or 'Class: reason', or is there twice`);
  for (const name of excluded.classes.keys()) {
    if (!java.has(name)) out.push(`${EXCLUDED}: Java has no unit test class ${name}`);
    else if (java.get(name)!.length > 0 && java.get(name)!.every(spare))
      out.push(`${EXCLUDED} excludes ${name}, but every test of ${name} is here: take the line off`);
  }
  for (const name of excluded.methods.keys()) {
    const [cls, method] = name.split("#") as [string, string];
    if (!java.has(cls)) out.push(`${EXCLUDED}: Java has no unit test class ${cls}`);
    else if (!java.get(cls)!.includes(method)) out.push(`${EXCLUDED}: ${cls} has no test ${method}`);
    else if (excluded.classes.has(cls)) out.push(`${EXCLUDED} excludes ${name} and the whole of ${cls}`);
    else if (spare(method)) out.push(`${EXCLUDED} excludes ${name}, but it is here: take the line off`);
  }
  for (const [k, owners] of wanting) {
    const count = here.get(k) ?? 0;
    if (count >= owners.length) continue;
    if (owners.length === 1) {
      out.push(`${owners[0]} has no test here: port it (and what it tests), or say why not in ${EXCLUDED}`);
    } else {
      out.push(
        `${owners.join(", ")} each share a test name, so ${owners.length} tests for it belong here, ` +
          `and ${count} ${count === 1 ? "is" : "are"} here: port the missing ones (and what they test), or say why not in ${EXCLUDED}`,
      );
    }
  }
  return out;
}

/** The unit tests are the Java client's, test for test, read from the Java sources
 * (java/tm1-client/src/test/java): it's what keeps a fix made in one client from being left out of
 * another. A behaviour change starts with a Java test, and this fails until that test is here too.
 *
 * Each test method of a Java unit test class has a test of the same name in some file under test/,
 * outside test/live (`followsANextLinkInAResult` is "follows a next link in a result": the same
 * letters and digits), or a line in coverage/unit-excluded.txt says why not: `ClassName#methodName:
 * reason`, or `ClassName: reason` for the whole class. A line for a class or a test Java doesn't
 * have, for a test this client has after all, or for a method of a class excluded whole, fails too,
 * so the list can't rot.
 *
 * Two kinds of Java test are someone else's to check, and aren't read here: the live tests
 * (`*Tm1Test`, `*BehaviorTest`: test/java-live-parity.test.ts), and the service test methods whose
 * calls are recorded in spec/conformance/calls (every client replays those recordings). Unrecorded
 * tests inside a conformance service test class — such as path helpers, client-side validation, or
 * cancellation cleanup — ARE gated here.
 *
 * Unlike the live gate, a test may be in any file: the unit tests here are grouped by what they test,
 * not by Java's classes. This reads sources and the conformance recordings only. */
describe("Java unit test parity", () => {
  const java = javaUnitTests();

  it("reads Java's unit tests", () => {
    expect(java.size).toBeGreaterThan(20);
    expect([...java.values()].reduce((n, methods) => n + methods.length, 0)).toBeGreaterThan(150);
    expect(java.has("GroupServiceTest")).toBe(false); // every test records its calls
    expect(java.get("ChangeSetServiceTest")).toContain("worksWithinAChangeSetAndEndsIt"); // unrecorded test in a Conformance class is gated
    expect(java.get("ChangeSetServiceTest")).not.toContain("beginsEndsAndUndoes"); // recorded method in the same class is not gated here
  });

  it("has every Java unit test, by its name, or says why not", () => {
    expect(problems(java, unitTestsHere(), exclusions(lines(EXCLUDED)))).toEqual([]);
  });

  describe("the check itself", () => {
    const java = new Map([
      ["Tm1SessionBatchTest", ["splitsABigQueue", "refusesCallsAfterItRan"]],
      ["MetadataSnapshotTest", ["readsTheSnapshot"]],
    ]);
    const counts = (names: Iterable<string>): Map<string, number> => {
      const m = new Map<string, number>();
      for (const n of names) m.set(n, (m.get(n) ?? 0) + 1);
      return m;
    };
    const complete = ["splitsabigqueue", "refusescallsafteritran", "readsthesnapshot"];
    const check = (here: Iterable<string>, ...excluded: string[]): string[] => problems(java, counts(here), exclusions(excluded));
    const without = (k: string): string[] => complete.filter((c) => c !== k);

    it("passes when every test is here, whatever its file", () => {
      expect(check(complete)).toEqual([]);
      expect(check([...complete, "onlytypescripthasthis"])).toEqual([]);
    });

    it("reads a test's title as Java's name", () => {
      const titles = portTests('it("splits a big queue", f);\ntest.each([1])("refuses calls after it ran: %s", f);\n').titles;
      expect(check([...titles.map(key), "readsthesnapshot"])).toEqual([]);
    });

    it("leaves out a parameter's placeholder, but not a $ of the title's own", () => {
      const source = 'it.each(xs)("reads $name: %j", f);\nit(`reads ${name}`, f);\nit("reads $metadata", f);\n';
      expect(portTests(source).titles.map(key)).toEqual(["reads", "reads", "readsmetadata"]);
    });

    it("fails on a Java test that isn't here", () => {
      expect(check(without("splitsabigqueue"))).toEqual([
        `Tm1SessionBatchTest#splitsABigQueue has no test here: port it (and what it tests), or say why not in ${EXCLUDED}`,
      ]);
    });

    it("counts duplicate test names across Java classes", () => {
      const dup = new Map([
        ["Tm1RequestTest", ["isImmutable"]],
        ["ODataQueryTest", ["isImmutable"]],
      ]);
      expect(problems(dup, counts(["isimmutable"]), exclusions([]))).toEqual([
        `Tm1RequestTest#isImmutable, ODataQueryTest#isImmutable each share a test name, so 2 tests for it belong here, and 1 is here: port the missing ones (and what they test), or say why not in ${EXCLUDED}`,
      ]);
      expect(problems(dup, counts(["isimmutable", "isimmutable"]), exclusions([]))).toEqual([]);
    });

    it("accepts an exclusion with a reason, for a test or a class", () => {
      expect(
        check(
          ["refusescallsafteritran"],
          "Tm1SessionBatchTest#splitsABigQueue: this client sends a batch whole",
          "MetadataSnapshotTest: tests Java's snapshot",
        ),
      ).toEqual([]);
    });

    it("fails on an exclusion that has rotted", () => {
      expect(check(complete, "Tm1SessionBatchTest#splitsABigQueue"), "no reason").toHaveLength(1);
      expect(check(complete, "Tm1SessionBatchTest#splitsABigQueue:  "), "an empty reason").toHaveLength(1);
      expect(check(complete, "GoneTest: was removed")).toEqual([`${EXCLUDED}: Java has no unit test class GoneTest`]);
      expect(check(complete, "GoneTest#gone: was removed")).toEqual([`${EXCLUDED}: Java has no unit test class GoneTest`]);
      expect(check(complete, "Tm1SessionBatchTest#renamedSince: no counterpart")).toEqual([`${EXCLUDED}: Tm1SessionBatchTest has no test renamedSince`]);
      expect(check(complete, "Tm1SessionBatchTest#splitsABigQueue: no counterpart")).toEqual([
        `${EXCLUDED} excludes Tm1SessionBatchTest#splitsABigQueue, but it is here: take the line off`,
      ]);
      expect(check(complete, "MetadataSnapshotTest: tests Java's snapshot")).toEqual([
        `${EXCLUDED} excludes MetadataSnapshotTest, but every test of MetadataSnapshotTest is here: take the line off`,
      ]);
      expect(check(without("readsthesnapshot"), "MetadataSnapshotTest: tests Java's snapshot", "MetadataSnapshotTest#readsTheSnapshot: and again")).toEqual([
        `${EXCLUDED} excludes MetadataSnapshotTest#readsTheSnapshot and the whole of MetadataSnapshotTest`,
      ]);
      expect(check(without("readsthesnapshot"), "MetadataSnapshotTest: a", "MetadataSnapshotTest: b"), "twice").toHaveLength(1);
    });
  });
});
