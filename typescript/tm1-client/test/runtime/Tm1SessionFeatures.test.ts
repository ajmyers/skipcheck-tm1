// SPDX-License-Identifier: Apache-2.0

import { readFileSync } from "node:fs";
import { describe, expect, it } from "vitest";
import { ODataPath, ODataQuery, Tm1Operations, Tm1Request, Tm1SupportWarning, Tm1UnsupportedOperationException } from "../../src/index.js";
import { Repo } from "../support/repo.js";
import { ScriptedTm1 } from "../support/scripted-tm1.js";

const VERSION = "GET Server?$select=ProductVersion";

const scripted = (): ScriptedTm1 =>
  new ScriptedTm1()
    .on(VERSION, () => ScriptedTm1.json(200, '{"ProductVersion":"12.6.7"}'))
    .on("GET $metadata", () => ScriptedTm1.xml(readFileSync(Repo.snapshotFor("12.6.0"), "utf8")))
    .on("GET ActiveConfiguration/Administration/LegacyTransactionLog", () => ScriptedTm1.status(204))
    .on("GET Threads", () => ScriptedTm1.json(200, '{"value":[]}'))
    .on("GET Cubes", () => ScriptedTm1.json(200, '{"value":[]}'))
    .on("PATCH Users('alice')", () => ScriptedTm1.status(204))
    .on("PATCH StaticConfiguration", () => ScriptedTm1.status(204))
    .on("POST Cubes('Sales')/tm1.Unload", () => ScriptedTm1.status(204));

const patchUser = (): Tm1Request<void> => Tm1Request.patch(ODataPath.of("Users").key("alice"), { Enabled: false });

async function refusal(promise: Promise<unknown>): Promise<Tm1UnsupportedOperationException> {
  const error: unknown = await promise.then(
    () => undefined,
    (e: unknown) => e,
  );
  expect(error).toBeInstanceOf(Tm1UnsupportedOperationException);
  return error as Tm1UnsupportedOperationException;
}

/** The Java client's `Tm1SessionFeaturesTest`: each request's features, derived from the request and
 * checked before it's sent (#506), against a scripted TM1 12.6.7 and the generated facts. */
describe("Tm1SessionFeatures", () => {
  it("sends a read that answers with nothing and warns", async () => {
    const tm1 = scripted();
    const heard: Tm1SupportWarning[] = [];
    const session = tm1.session((b) => b.onWarning((w) => heard.push(w)));
    expect(await session.stream(Tm1Request.list(ODataPath.of("Threads"), ODataQuery.none())).toArray()).toEqual([]);
    expect(tm1.requests("GET Threads")).toHaveLength(1);
    expect(heard.map((w) => [w.feature, w.status])).toEqual([["EntitySet Threads", "INERT"]]);
  });

  it("refuses a write the version rejects without sending it", async () => {
    const tm1 = scripted();
    expect((await refusal(tm1.session().execute(patchUser()))).missing).toBe("Patch User/Enabled");
    expect(tm1.requests("PATCH Users('alice')")).toEqual([]);
  });

  it("warns about a nested setting the version drops", async () => {
    const tm1 = scripted();
    const heard: Tm1SupportWarning[] = [];
    const session = tm1.session((b) => b.onWarning((w) => heard.push(w)));
    await session.execute(Tm1Request.patch(ODataPath.of("StaticConfiguration"), { Administration: { StartupChores: "Nightly" } }));
    expect(tm1.requests("PATCH StaticConfiguration")).toHaveLength(1);
    expect(heard.map((w) => w.feature)).toEqual(["Patch ServerSettings/Administration/StartupChores"]);
  });

  it("refuses an operation the version refuses", async () => {
    const tm1 = scripted();
    const unload = Tm1Request.post(ODataPath.of("Cubes").key("Sales").action("tm1.Unload"), {}).requires(Tm1Operations.CubeUnload);
    expect((await refusal(tm1.session().execute(unload))).missing).toBe("Action Cube/Unload");
    expect(tm1.requests("POST Cubes('Sales')/tm1.Unload")).toEqual([]);
  });

  it("sends everything when off", async () => {
    const tm1 = scripted();
    const heard: Tm1SupportWarning[] = [];
    await tm1.session((b) => b.supportMode("OFF").onWarning((w) => heard.push(w))).execute(patchUser());
    expect(tm1.requests("PATCH Users('alice')")).toHaveLength(1);
    expect(heard).toEqual([]);
  });

  it("reads nothing when no fact could match", async () => {
    const tm1 = scripted();
    await tm1
      .session()
      .stream(Tm1Request.list(ODataPath.of("Cubes"), ODataQuery.none()))
      .toArray();
    expect(tm1.requests(VERSION)).toEqual([]);
    expect(tm1.requests("GET $metadata")).toEqual([]);
  });

  it("sends a request unchecked when what the check needs cant be read", async () => {
    const tm1 = scripted().on(VERSION, () => ScriptedTm1.json(503, '{"error":{"code":"","message":"Busy"}}'));
    const heard: Tm1SupportWarning[] = [];
    const session = tm1.session((b) => b.onWarning((w) => heard.push(w)));
    expect(await session.stream(Tm1Request.list(ODataPath.of("Threads"), ODataQuery.none())).toArray()).toEqual([]);
    expect(tm1.requests("GET Threads")).toHaveLength(1);
    expect(heard).toEqual([]);
  });

  it("a batched call is checked as the view that queued it says", async () => {
    const tm1 = scripted().on("POST $batch", () => ScriptedTm1.json(200, '{"responses":[{"id":"1","status":204}]}'));
    const batch = tm1.session().batch();
    const sent = batch.session.withSupportMode("OFF").execute(patchUser());
    await batch.run();
    await sent;
    expect(JSON.stringify(tm1.requests("POST $batch")[0]!.json)).toContain("Users");
  });

  it("sends a call under a read fact that isnt a read", async () => {
    const tm1 = scripted().on("POST Threads('7')/tm1.CancelOperation", () => ScriptedTm1.status(204));
    const session = tm1.session((b) => b.supportMode("STRICT"));
    await session.execute(Tm1Request.post(ODataPath.of("Threads").key("7").action("tm1.CancelOperation"), {}));
    expect(tm1.requests("POST Threads('7')/tm1.CancelOperation")).toHaveLength(1);
  });

  it("fails only the refused entry of a batch", async () => {
    const tm1 = scripted().on("POST $batch", () =>
      ScriptedTm1.json(200, '{"responses":[{"id":"1","status":200,"body":{"value":[]}},{"id":"2","status":200,"body":{"value":[]}}]}'),
    );
    const batch = tm1.session().batch();
    const refused = refusal(batch.session.execute(patchUser()));
    const cubes = batch.session.stream(Tm1Request.list(ODataPath.of("Cubes"), ODataQuery.none())).toArray();
    await batch.run();
    await refused;
    expect(await cubes).toEqual([]);
    const sent = JSON.stringify(tm1.requests("POST $batch")[0]!.json);
    expect(sent).toContain("Cubes");
    expect(sent).not.toContain("Users");
  });
});
