// SPDX-License-Identifier: Apache-2.0

import { afterAll, beforeAll, describe, expect } from "vitest";
import {
  AdministrationSettingsPatch,
  LogLevel,
  ODataPath,
  ODataQuery,
  ServerSettingsPatch,
  Tm1BadRequestException,
  Tm1Operations,
  Tm1Request,
  type Tm1Client,
} from "../../src/index.js";
import { Live, liveReason, tm1Test } from "./live.js";
import { isV12, lacks } from "./server-assumptions.js";

/** ServerService against a real TM1: the server, its configurations and loggers. The Java client's
 * `ServerServiceTm1Test`. */
describe("ServerService on TM1" + liveReason, () => {
  let tm1: Tm1Client;

  beforeAll(async () => {
    if (!Live.configured) return;
    tm1 = await Live.client();
  });

  afterAll(async () => {
    if (tm1) await tm1.close();
  });

  tm1Test("reads the server and its configurations", async () => {
    const v12 = await isV12(tm1);
    const read = await tm1.server.server(ODataQuery.none());
    // The Java test compares with the container's version; here, with the version the session read
    const version = (await tm1.session.version()).toString();
    if (v12) {
      expect((await tm1.server.server(ODataQuery.none().select("ProductVersion"))).ProductVersion).toBe(version);
    } else {
      expect(read.ProductVersion).toBe(version);
    }
    expect(read["@odata.etag"], "none for the Server").toBeUndefined();
    const fixed = await tm1.server.staticConfiguration(ODataQuery.none());
    const active = await tm1.server.activeConfiguration(ODataQuery.none());
    expect(fixed.ServerName).toBe(read.Name);
    expect(active.ServerName).toBe(read.Name);
    expect((await tm1.server.configuration(ODataQuery.none())).ServerName).toBe(read.Name);

    await tm1.server.updateStaticConfiguration(
      ServerSettingsPatch.builder()
        .administration(
          AdministrationSettingsPatch.builder()
            .serverName(fixed.Administration?.ServerName ?? null)
            .build(),
        )
        .build(),
    );
    await expect(
      tm1.session.execute(
        Tm1Request.patch(
          ODataPath.of("ActiveConfiguration"),
          ServerSettingsPatch.builder()
            .administration(
              AdministrationSettingsPatch.builder()
                .serverName(active.Administration?.ServerName ?? null)
                .build(),
            )
            .build(),
        ),
      ),
      "the active configuration is read only",
    ).rejects.toBeInstanceOf(Tm1BadRequestException);
    if (v12) {
      expect(active.Access, "TM1 v12 omits Access from ActiveConfiguration").toBeUndefined();
    } else {
      expect(typeof active.Access?.CAM?.ClientPingCAMPassport, "a duration here, though declared Int32").toBe("string");
    }
  });

  tm1Test("reads and sets logger levels", async () => {
    const loggers = await tm1.server.loggers(ODataQuery.none()).toArray();
    expect(loggers.length).toBeGreaterThan(0);
    // Not the first, TM1's root logger: at DEBUG it floods the message log of the server every
    // test shares, with lines alike to the millisecond
    const first = loggers.find((l) => l.Name === "TM1.Blob")!;
    expect((await tm1.server.logger(first.Name!, ODataQuery.none())).Level).toBe(first.Level);
    const other = first.Level === LogLevel.Debug ? LogLevel.Info : LogLevel.Debug;
    await tm1.server.setLoggerLevel(first.Name!, other);
    try {
      expect((await tm1.server.logger(first.Name!, ODataQuery.none())).Level).toBe(other);
    } finally {
      await tm1.server.setLoggerLevel(first.Name!, first.Level!);
    }
  });

  tm1Test("reads metrics", async (context) => {
    const why = await lacks(tm1, Tm1Operations.Metrics);
    if (why) return context.skip(why);
    const metrics = await tm1.server.metrics(ODataQuery.none()).toArray();
    expect(metrics.length).toBeGreaterThan(0);
    expect(metrics[0]!.Name?.trim()).toBeTruthy();
  });
});
