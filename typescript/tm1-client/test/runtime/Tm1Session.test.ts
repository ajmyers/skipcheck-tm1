// SPDX-License-Identifier: Apache-2.0

import { readFileSync } from "node:fs";
import { createServer } from "node:http";
import { createServer as createTcpServer, type AddressInfo, type Socket } from "node:net";
import { gzipSync } from "node:zlib";
import { describe, expect, it } from "vitest";
import {
  CognosPassports,
  Json,
  ODataLiterals,
  ODataPath,
  ODataQuery,
  Tm1ApiException,
  Tm1AuthenticationException,
  Tm1Authenticator,
  Tm1BadRequestException,
  Tm1Capabilities,
  Tm1Capability,
  Tm1Client,
  Tm1Dialect,
  Tm1ForbiddenException,
  Tm1NotFoundException,
  Tm1ProtocolException,
  Tm1Request,
  Tm1ServerException,
  Tm1Session,
  Tm1SessionBatch,
  Tm1SessionClosedException,
  Tm1Timeouts,
  Tm1TransportException,
  Tm1UnsupportedOperationException,
  Tm1Version,
  type Tm1Exception,
  type Tm1HttpResponse,
} from "../../src/index.js";
import { CheckFeedersSelection, Cube, Tm1Operations, Tm1SupportFacts } from "../../src/generated/index.js";
import { CubeService } from "../../src/services/cube/CubeService.js";
import { asyncResult } from "../../src/session/connection.js";
import { Repo } from "../support/repo.js";
import { eventually, Pending, type ScriptedRequest, ScriptedTm1, seeded, settle } from "../support/scripted-tm1.js";

const { LOGIN, CLOSE, ROOT } = ScriptedTm1;
const SNAPSHOT = readFileSync(Repo.snapshot, "utf8");

/** What a promise failed with; fails the test if it didn't. */
async function failure(promise: Promise<unknown>): Promise<unknown> {
  return promise.then(
    (v) => expect.fail("expected a failure, got " + JSON.stringify(v)),
    (e: unknown) => e,
  );
}

/** A Node system error, as `fetch` and sockets raise them. */
function systemError(code: string, message: string): Error {
  return Object.assign(new Error(message), { code });
}

/** The Java client's `Tm1SessionTest`: login, cookie, errors, reading, streaming and closing. */
/** A paged action, with headers a next page keeps (`X-Trace`) and leaves off, and a timeout of its
 * own, longer than the sessions of the next-page tests. */
function checkFeeders(): Tm1Request<{ Name: string }> {
  return Tm1Request.postList<{ Name: string }>(ODataPath.of("Cubes").key("Sales").action("tm1.CheckFeeders"), {})
    .withHeader("X-Trace", "t1")
    .withHeader("If-Match", "*")
    .withHeader("Content-Type", "application/json")
    .withTimeout(10_000);
}

/** Answers after 500 ms, past a session's timeout of 100 ms: only a request that keeps its own timeout
 * gets the answer. (Java checks the timeout set on the request instead, which its fake can read.) */
function slowerThanTheSessionsTimeout(body: string): () => Promise<Tm1HttpResponse> {
  return async () => {
    await new Promise((resolve) => setTimeout(resolve, 500));
    return ScriptedTm1.json(200, body);
  };
}

function expectNextPage(next: ScriptedRequest): void {
  expect(next.text).toBe("");
  expect(next.header("Content-Type")).toBeUndefined();
  expect(next.header("If-Match")).toBeUndefined();
  expect(next.header("X-Trace")).toBe("t1");
}

describe("Tm1Session", () => {
  const SERVER = Tm1Request.get(ODataPath.of("Server"), ODataQuery.none().select("Name"));
  const scripted = (): ScriptedTm1 => new ScriptedTm1().on("GET Server?$select=Name", () => ScriptedTm1.json(200, '{"Name":"tm1"}'));

  it("gives up on an authenticator that never answers", async () => {
    const tm1 = scripted();
    let cancelled: AbortSignal | undefined;
    const never = new (class extends Tm1Authenticator {
      authorization(signal?: AbortSignal): Promise<string> {
        cancelled = signal;
        return new Promise<string>(() => undefined);
      }

      describe(): string {
        return "Never";
      }
    })();
    const session = tm1.sessionWithOwnCredentials((b) => b.authenticator(never).timeouts(Tm1Timeouts.builder().login(100).build()));
    const within = <T>(promise: Promise<T>): Promise<T | string> =>
      Promise.race([promise, new Promise<string>((r) => setTimeout(() => r("still waiting"), 3_000))]);

    const e = await within(failure(session.execute(SERVER)));
    expect(e).toBeInstanceOf(Tm1TransportException);
    const t = e as Tm1TransportException;
    expect(t.phase).toBe("Connect");
    expect(t.isRetryable(), "nothing was sent to TM1").toBe(true);
    expect(t.mayHaveApplied()).toBe(false);
    expect(t.message).toContain("Never");
    expect(cancelled?.aborted, "the authenticator is told to stop").toBe(true);
    expect(await within(session.close())).toBeUndefined();
    expect(tm1.requests(LOGIN)).toHaveLength(0);
  });

  it("logs in once for concurrent first requests and sends only the cookie afterwards", async () => {
    const tm1 = scripted();
    const login = new Pending();
    tm1.on(LOGIN, login.reply);
    const session = tm1.session();

    const three = Promise.all([session.execute(SERVER), session.execute(SERVER), session.execute(SERVER)]);
    await settle();
    login.answer(ScriptedTm1.json(200, '{"ID":7}', "TM1SessionId=abc; Path=/api/; HttpOnly"));
    expect(await three).toHaveLength(3);

    expect(tm1.requests(LOGIN)).toHaveLength(1);
    expect(tm1.requests(LOGIN)[0]!.authorization).toBe("Basic YWRtaW46YXBwbGU=");
    const reads = tm1.requests("GET Server?$select=Name");
    expect(reads).toHaveLength(3);
    for (const r of reads) {
      expect(r.cookie).toBe("abc");
      expect(r.authorization, "no credentials after login").toBeUndefined();
      expect(r.header("OData-Version")).toBe("4.0");
      expect(r.header("OData-MaxVersion")).toBe("4.0");
    }
    expect(await session.sessionId()).toBe(7);
  });

  it("finds the session cookie by name among others", async () => {
    const tm1 = scripted().on(LOGIN, () => ScriptedTm1.json(200, '{"ID":3}', "other=1; Path=/", "TM1SessionId=right; Path=/api/; HttpOnly", "more=2"));
    await tm1.session().execute(SERVER);
    expect(tm1.requests("GET Server?$select=Name")[0]!.cookie).toBe("right");
  });

  it("reports refused credentials and can try again on the next request", async () => {
    const tm1 = scripted().onEach(
      LOGIN,
      () => ScriptedTm1.status(401, "TM1SessionId=anon; Path=/api/"),
      () => ScriptedTm1.json(200, '{"ID":2}', "TM1SessionId=ok; Path=/api/"),
    );
    // With the refused-login back-off off; the impersonation tests cover the back-off
    const session = tm1.session((b) => b.timeouts(Tm1Timeouts.builder().refusedLogin(0).build()));

    const e = await failure(session.execute(SERVER));
    expect(e).toBeInstanceOf(Tm1AuthenticationException);
    expect((e as Tm1AuthenticationException).kind).toBe("CredentialRejected");
    expect(tm1.requests("GET Server?$select=Name"), "nothing sent without a session").toHaveLength(0);

    await session.execute(SERVER);
    expect(tm1.requests(LOGIN)).toHaveLength(2);
  });

  it("maps error responses through the classifier", async () => {
    const tm1 = scripted().on("GET Cubes('Nope')", () =>
      ScriptedTm1.json(404, `{"error":{"code":"278","message":"'Nope' can not be found in collection of type 'Cube'."}}`),
    );
    const e = await failure(tm1.session().execute(Tm1Request.get(ODataPath.of("Cubes").key("Nope"), ODataQuery.none())));
    expect(e).toBeInstanceOf(Tm1NotFoundException);
    const n = e as Tm1NotFoundException;
    expect(n.status).toBe(404);
    expect(n.error!.code).toBe("278");
    expect(n.url).toBe(ROOT + "Cubes('Nope')");
  });

  it("reads a plain-text error body as the message", async () => {
    const tm1 = scripted().on("GET Cubes('x')", () => ScriptedTm1.text("Error: Bad Request\r\nSomething TM1 says in plain text.\r\n", 400));
    const e = await failure(tm1.session().execute(Tm1Request.get(ODataPath.of("Cubes").key("x"), ODataQuery.none())));
    expect(e).toBeInstanceOf(Tm1ApiException);
    expect((e as Tm1ApiException).error!.message).toBe("Something TM1 says in plain text.");
  });

  it("reads text and no content and sends JSON bodies", async () => {
    const tm1 = scripted()
      .on("GET Configuration/ProductVersion/$value", () => ScriptedTm1.text("11.8.03500.6"))
      .on("POST Cubes('Sales')/tm1.Lock", () => ScriptedTm1.status(204));
    const session = tm1.session();

    expect(await session.execute(Tm1Request.text(ODataPath.of("Configuration").nav("ProductVersion").value()))).toBe("11.8.03500.6");
    expect(await session.execute(Tm1Request.post(ODataPath.of("Cubes").key("Sales").action("tm1.Lock"), null))).toBeUndefined();

    expect(tm1.requests("GET Configuration/ProductVersion/$value")[0]!.header("Accept")).toMatch(/^text\/plain/);
    const lock = tm1.requests("POST Cubes('Sales')/tm1.Lock")[0]!;
    expect(lock.header("Content-Type")).toBe("application/json");
    expect(lock.text).toBe("{}");
  });

  it("streams collections across next links", async () => {
    const tm1 = scripted()
      .on("GET Dimensions?$select=Name", () =>
        ScriptedTm1.json(
          200,
          '{"@odata.context":"$metadata#Dimensions(Name)","value":[{"Name":"a"},{"Name":"b"}],"@odata.nextLink":"Dimensions?$skiptoken=2"}',
        ),
      )
      .on("GET Dimensions?$skiptoken=2", () => ScriptedTm1.json(200, '{"value":[{"Name":"c"}]}'));
    const names = await tm1
      .session()
      .stream(Tm1Request.list<{ Name: string }>(ODataPath.of("Dimensions"), ODataQuery.none().select("Name")))
      .map((d) => d.Name)
      .toArray();
    expect(names).toEqual(["a", "b", "c"]);
  });

  // A next link names a page to read: it's followed with a GET, with no body, whatever the request
  // was. Sending the original POST to it would run the action again, or be refused. The request's
  // own headers and timeout go with it, but those about a body and the conditions on the first
  // request's resource.
  it("follows a next link with a get without the body", async () => {
    const next = "GET Cubes('Sales')/tm1.CheckFeeders?$skiptoken=2";
    const tm1 = scripted()
      .on("POST Cubes('Sales')/tm1.CheckFeeders", () =>
        ScriptedTm1.json(200, '{"value":[{"Name":"a"}],"@odata.nextLink":"Cubes(\'Sales\')/tm1.CheckFeeders?$skiptoken=2"}'),
      )
      .on(next, slowerThanTheSessionsTimeout('{"value":[{"Name":"b"}]}'));

    const names = await tm1
      .session((b) => b.timeouts(Tm1Timeouts.builder().request(100).build()))
      .stream(checkFeeders())
      .map((d) => d.Name)
      .toArray();

    expect(names).toEqual(["a", "b"]);
    expect(tm1.requests("POST Cubes('Sales')/tm1.CheckFeeders")).toHaveLength(1);
    expectNextPage(tm1.requests(next)[0]!);
  });

  it("refuses to stream a single response", () => {
    const tm1 = scripted();
    expect(() => tm1.session().stream(SERVER)).toThrow(TypeError);
    expect(tm1.requests()).toHaveLength(0);
  });

  it("refuses to execute a collection without sending it", async () => {
    const tm1 = scripted();
    await expect(tm1.session().execute(Tm1Request.list(ODataPath.of("Cubes"), ODataQuery.none()))).rejects.toBeInstanceOf(TypeError);
    expect(tm1.requests()).toHaveLength(0);
  });

  it("reads bytes that aren't UTF-8 as the replacement character", async () => {
    // As TM1's transaction log gives a password's hash, with "é" (two bytes) beside it
    const utf8 = new TextEncoder();
    const body = Uint8Array.from([...utf8.encode('{"Name":"é'), 0xe0, 0xec, 0x72, 0xff, 0xff, ...utf8.encode('"}')]);
    const tm1 = new ScriptedTm1().on("GET Server?$select=Name", () => ScriptedTm1.bytes(200, body, "application/json"));
    const replacement = String.fromCharCode(0xfffd);
    expect(await tm1.session().execute(SERVER)).toEqual({ Name: "é" + replacement.repeat(2) + "r" + replacement.repeat(2) });
  });

  it("reports a body that isn't JSON as the caller's mistake, not a transport failure", async () => {
    const unwritable = {
      get Name(): string {
        throw new Error("not readable");
      },
    };
    const e = await failure(
      scripted()
        .session()
        .execute(Tm1Request.post(ODataPath.of("Cubes"), unwritable)),
    );
    expect(e).toBeInstanceOf(TypeError);
    expect(e).not.toBeInstanceOf(Tm1TransportException);
  });

  it("passes other failures through unwrapped", async () => {
    const bug = new RangeError("a bug, not the network");
    const tm1 = scripted().on("GET Server?$select=Name", () => {
      throw bug;
    });
    expect(await failure(tm1.session().execute(SERVER))).toBe(bug);
  });

  it("maps connect failures and other transport failures", async () => {
    const tm1 = scripted()
      .on("GET Server?$select=Name", () => {
        throw new TypeError("fetch failed", { cause: systemError("ECONNREFUSED", "connect ECONNREFUSED 127.0.0.1:8010") });
      })
      .on("POST Processes('p')/tm1.ExecuteWithReturn", () => {
        throw systemError("ECONNRESET", "Connection reset");
      });
    const session = tm1.session();

    const connect = await failure(session.execute(SERVER));
    expect(connect).toBeInstanceOf(Tm1TransportException);
    expect((connect as Tm1TransportException).phase).toBe("Connect");
    expect((connect as Tm1TransportException).mayHaveApplied()).toBe(false);

    const reset = await failure(session.execute(Tm1Request.post(ODataPath.of("Processes").key("p").action("tm1.ExecuteWithReturn"), null)));
    expect(reset).toBeInstanceOf(Tm1TransportException);
    const t = reset as Tm1TransportException;
    expect(t.phase).toBe("Response");
    expect(t.mayHaveApplied()).toBe(true);
    expect(t.isRetryable(), "a POST that may have run").toBe(false);
  });

  it("gives up on a request that gets no answer within its timeout", async () => {
    const tm1 = scripted().on("GET Server?$select=Name", () => new Pending().promise);
    const e = await failure(tm1.session().execute(SERVER.withTimeout(20)));
    expect(e).toBeInstanceOf(Tm1TransportException);
    expect((e as Tm1TransportException).phase).toBe("Response");
    expect((e as Tm1TransportException).isRetryable(), "a GET").toBe(true);
  });

  it("rejects not modified as a protocol error", async () => {
    const tm1 = scripted().on("GET Server?$select=Name", () => ScriptedTm1.status(304));
    const e = await failure(tm1.session().execute(SERVER));
    expect(e).toBeInstanceOf(Tm1ProtocolException);
    const p = e as Tm1ProtocolException;
    expect(p.isRetryable()).toBe(false);
    expect(p.mayHaveApplied()).toBe(true);
  });

  it("reads an empty single response as empty", async () => {
    const cube = Tm1Request.get(ODataPath.of("Cubes").key("Sales"), ODataQuery.none(), Cube);
    const tm1 = scripted()
      .onEach(
        "GET Server?$select=Name",
        () => ScriptedTm1.status(204),
        () => ScriptedTm1.status(200),
      )
      .onEach(
        "GET Cubes('Sales')",
        () => ScriptedTm1.status(204),
        () => ScriptedTm1.status(200),
      );
    const session = tm1.session();
    expect(await session.execute(SERVER)).toBeUndefined();
    expect(await session.execute(SERVER)).toBeUndefined();
    expect(await session.execute(cube)).toBeUndefined();
    expect(await session.execute(cube)).toBeUndefined();
  });

  it("maps TLS handshake and connect timeout failures to Connect phase", async () => {
    const post = Tm1Request.post(ODataPath.of("Cubes"), { Name: "Sales" }, Json);
    for (const code of [
      "CERT_HAS_EXPIRED",
      "UNABLE_TO_VERIFY_LEAF_SIGNATURE",
      "ERR_TLS_CERT_ALTNAME_INVALID",
      "ERR_SSL_WRONG_VERSION_NUMBER",
      "UND_ERR_CONNECT_TIMEOUT",
    ]) {
      const tm1 = scripted().on("POST Cubes", () => {
        throw systemError(code, `failed with ${code}`);
      });
      const e = await failure(tm1.session().execute(post));
      expect(e, code).toBeInstanceOf(Tm1TransportException);
      const t = e as Tm1TransportException;
      expect(t.phase, code).toBe("Connect");
      expect(t.isRetryable(), code).toBe(true);
      expect(t.mayHaveApplied(), code).toBe(false);
    }

    // Post-handshake TLS EOF / record errors must NOT be classified as Connect
    // (a non-idempotent POST may already have been received by TM1).
    for (const code of ["ERR_SSL_UNEXPECTED_EOF_WHILE_READING", "ERR_SSL_BAD_RECORD_MAC"]) {
      const tm1 = scripted().on("POST Cubes", () => {
        throw systemError(code, `failed with ${code}`);
      });
      const e = await failure(tm1.session().execute(post));
      expect(e, code).toBeInstanceOf(Tm1TransportException);
      const t = e as Tm1TransportException;
      expect(t.phase, code).toBe("Response");
      expect(t.isRetryable(), code).toBe(false);
      expect(t.mayHaveApplied(), code).toBe(true);
    }
  });

  it("reports malformed JSON on single and login as protocol errors", async () => {
    const badSingle = scripted().on("GET Server?$select=Name", () => ScriptedTm1.json(200, "{not json"));
    const singleErr = await failure(badSingle.session().execute(SERVER));
    expect(singleErr).toBeInstanceOf(Tm1ProtocolException);
    expect((singleErr as Tm1ProtocolException).isRetryable()).toBe(false);
    expect((singleErr as Tm1ProtocolException).mayHaveApplied()).toBe(true);

    const badLogin = new ScriptedTm1().on(LOGIN, () => ScriptedTm1.json(200, "{not json", "TM1SessionId=s1; Path=/api/; HttpOnly"));
    const loginErr = await failure(badLogin.session().connect());
    expect(loginErr).toBeInstanceOf(Tm1ProtocolException);
    expect((loginErr as Tm1ProtocolException).isRetryable()).toBe(false);
    expect((loginErr as Tm1ProtocolException).mayHaveApplied()).toBe(true);

    const emptyLogin = new ScriptedTm1().on(LOGIN, () => ScriptedTm1.status(200, "TM1SessionId=s1; Path=/api/; HttpOnly"));
    const emptyErr = await failure(emptyLogin.session().connect());
    expect(emptyErr).toBeInstanceOf(Tm1ProtocolException);
    expect((emptyErr as Tm1ProtocolException).isRetryable()).toBe(false);
    expect((emptyErr as Tm1ProtocolException).mayHaveApplied()).toBe(true);
  });

  it("sends nothing on close if it never logged in", async () => {
    const tm1 = scripted();
    const session = tm1.session();
    await session.close();
    expect(tm1.requests()).toHaveLength(0);
    expect(session.isClosed()).toBe(true);
    await expect(session.execute(SERVER)).rejects.toBeInstanceOf(Tm1SessionClosedException);
    expect(tm1.requests()).toHaveLength(0);
  });

  it("closes the session once with a JSON body and refuses requests afterwards", async () => {
    const tm1 = scripted();
    const session = tm1.session();
    await session.execute(SERVER);

    await Promise.all([session.close(), session.close()]);
    await session.close();

    const closes = tm1.requests(CLOSE);
    expect(closes).toHaveLength(1);
    expect(closes[0]!.cookie).toBe("c1");
    expect(closes[0]!.header("Content-Type")).toBe("application/json");
    expect(closes[0]!.text).toBe("{}");
    expect(closes[0]!.closeConnection, "not reused after a close").toBe(true);
    await expect(session.execute(SERVER)).rejects.toBeInstanceOf(Tm1SessionClosedException);
    expect(tm1.requests(LOGIN), "a closed session doesn't log in again").toHaveLength(1);
  });

  it("waits for a login in progress and closes it", async () => {
    const tm1 = scripted();
    const login = new Pending();
    tm1.on(LOGIN, login.reply);
    const session = tm1.session();

    const first = session.execute(SERVER).catch(() => undefined);
    await settle();
    let closed = false;
    const close = session.close().then(() => (closed = true));
    await settle();
    expect(closed).toBe(false);
    expect(tm1.requests(CLOSE)).toHaveLength(0);
    login.answer(ScriptedTm1.json(200, '{"ID":5}', "TM1SessionId=late; Path=/api/"));
    await close;
    await first;

    expect(tm1.requests(CLOSE)).toHaveLength(1);
    expect(tm1.requests(CLOSE)[0]!.cookie).toBe("late");
  });

  it("finishes a login whose request was cancelled, so close can end it", async () => {
    const tm1 = scripted();
    const login = new Pending();
    tm1.on(LOGIN, login.reply);
    const session = tm1.session();

    const cancel = new AbortController();
    const first = session.execute(SERVER, { signal: cancel.signal });
    await settle();
    cancel.abort();
    await expect(first).rejects.toBeDefined();
    login.answer(ScriptedTm1.json(200, '{"ID":6}', "TM1SessionId=orphan; Path=/api/"));
    await session.close();

    expect(tm1.requests(CLOSE)).toHaveLength(1);
    expect(tm1.requests(CLOSE)[0]!.cookie).toBe("orphan");
    expect(tm1.requests("GET Server?$select=Name"), "the cancelled request isn't sent").toHaveLength(0);
  });

  it("treats a 401 on close as already closed", async () => {
    const tm1 = scripted().on(CLOSE, () => ScriptedTm1.status(401));
    const session = await tm1.session().connect();
    await session.close();
  });

  it("closes TM1 12 sessions at the instance level", async () => {
    const dbRoot = "http://tm1.test/tm1/api/v1/Databases('sales')/";
    const instClose = "POST http://tm1.test/tm1/api/v1/ActiveSession/tm1s.Close";
    const v12 = new ScriptedTm1()
      .on("GET " + dbRoot + "ActiveSession?$select=ID", () => ScriptedTm1.json(200, '{"ID":9}', "TM1SessionId=s9; Path=/; HttpOnly"))
      .on("GET " + dbRoot + "Server?$select=Name", () => ScriptedTm1.json(200, '{"Name":"sales"}'))
      .on(instClose, () => ScriptedTm1.status(204, "TM1SessionId=s9; Path=/; Max-Age=0"));

    const session = Tm1Session.builder().dialect(Tm1Dialect.v12("sales")).address("http://tm1.test").basicAuth("admin", "apple").transport(v12).build();
    await session.execute(SERVER);
    await session.close();

    const closes = v12.requests(instClose);
    expect(closes).toHaveLength(1);
    expect(closes[0]!.cookie).toBe("s9");
    expect(v12.requests("POST " + dbRoot + "ActiveSession/tm1.Close")).toHaveLength(0);
  });

  it("talks to SalTyDB with its cookie and without metadata checks", async () => {
    const dbRoot = "http://saltydb.test/Planning/api/v1/";
    const login = "GET " + dbRoot + "ActiveSession?$select=ID";
    const action = "POST " + dbRoot + "Cubes('Sales')/tm1.Lock";
    const version = "GET " + dbRoot + "Server?$select=ProductVersion";
    const metadata = "GET " + dbRoot + "$metadata";
    const close = "POST " + dbRoot + "ActiveSession/tm1.Close";
    const minimalCsdl =
      '<?xml version="1.0" encoding="utf-8"?>' +
      '<edmx:Edmx Version="4.01" xmlns:edmx="http://docs.oasis-open.org/odata/ns/edmx">' +
      "<edmx:DataServices>" +
      '<Schema Namespace="tm1" xmlns="http://docs.oasis-open.org/odata/ns/edm">' +
      '<EntityType Name="Cube"><Key><PropertyRef Name="Name"/></Key><Property Name="Name" Type="Edm.String" Nullable="false"/></EntityType>' +
      '<EntityContainer Name="API"><EntitySet Name="Cubes" EntityType="tm1.Cube"/></EntityContainer>' +
      "</Schema>" +
      "</edmx:DataServices>" +
      "</edmx:Edmx>";
    const salty = new ScriptedTm1()
      .on(login, () => ScriptedTm1.json(200, '{"ID":1}', "SalTyDBSessionToken=jwt-1; Path=/; HttpOnly"))
      .on(action, () => ScriptedTm1.status(204))
      .on(version, () => ScriptedTm1.json(200, '{"ProductVersion":"0.9.0-beta.24"}'))
      .on(metadata, () => ({ status: 200, headers: { "content-type": "application/xml" }, body: new TextEncoder().encode(minimalCsdl) }))
      .on(close, () => ScriptedTm1.status(204));

    const session = Tm1Session.builder()
      .dialect(Tm1Dialect.saltyDb("Planning"))
      .address("http://saltydb.test")
      .basicAuth("Admin", "secret")
      .transport(salty)
      .build();

    const lock = Tm1Request.post(ODataPath.of("Cubes").key("Sales").action("tm1.Lock"), undefined).requires(
      Tm1Capability.boundOperation("ibm.tm1.api.v1.Cube", "ibm.tm1.api.v1.Lock"),
    );
    await session.execute(lock);
    expect(salty.requests(metadata)).toHaveLength(0);
    const actions = salty.requests(action);
    expect(actions).toHaveLength(1);
    expect(actions[0]!.header("cookie")).toBe("SalTyDBSessionToken=jwt-1");

    const caps = await session.capabilities();
    expect(caps.productVersion).toBeUndefined();
    expect(caps.facts).toHaveLength(0);

    await session.close();
    const closes = salty.requests(close);
    expect(closes).toHaveLength(1);
    expect(closes[0]!.header("cookie")).toBe("SalTyDBSessionToken=jwt-1");
  });

  it("reads TM1 12 auth error details on login 401", async () => {
    const tm1 = scripted().on(LOGIN, () => ScriptedTm1.json(401, '{"error":"invalid_token","error_details":"Unable to validate authorization header"}'));
    const e = await failure(tm1.session().execute(SERVER));
    expect(e).toBeInstanceOf(Tm1AuthenticationException);
    const auth = e as Tm1AuthenticationException;
    expect(auth.kind).toBe("CredentialRejected");
    expect(auth.error).toBeDefined();
    expect(auth.error!.code).toBe("invalid_token");
    expect(auth.error!.message).toBe("Unable to validate authorization header");
  });

  it("logs in with bearer token and refreshes on expiry", async () => {
    const dbRoot = "http://tm1.test/tm1/api/v1/Databases('sales')/";
    const login = "GET " + dbRoot + "ActiveSession?$select=ID";
    const server = "GET " + dbRoot + "Server?$select=Name";
    let issued = 0;
    const v12 = new ScriptedTm1()
      .onEach(
        login,
        () => ScriptedTm1.json(200, '{"ID":10}', "TM1SessionId=s10; Path=/; HttpOnly"),
        () => ScriptedTm1.json(200, '{"ID":11}', "TM1SessionId=s11; Path=/; HttpOnly"),
      )
      .onEach(
        server,
        () => ScriptedTm1.json(200, '{"Name":"sales"}'),
        () => ScriptedTm1.status(401, "TM1SessionId=s10; Path=/; Max-Age=0"),
        () => ScriptedTm1.json(200, '{"Name":"sales"}'),
      );

    const session = Tm1Session.builder()
      .dialect(Tm1Dialect.v12("sales"))
      .address("http://tm1.test")
      .authenticator(Tm1Authenticator.bearer(() => `jwt-${++issued}`))
      .transport(v12)
      .build();

    await session.execute(SERVER);
    await session.execute(SERVER);

    const logins = v12.requests(login);
    expect(logins).toHaveLength(2);
    expect(logins[0]!.authorization).toBe("Bearer jwt-1");
    expect(logins[1]!.authorization).toBe("Bearer jwt-2");
    expect(logins[1]!.cookie).toBeUndefined();
    const reads = v12.requests(server);
    expect(reads).toHaveLength(3);
    expect(reads[0]!.cookie).toBe("s10");
    expect(reads[0]!.authorization).toBeUndefined();
    expect(reads[2]!.cookie).toBe("s11");
  });

  it("logs in with application credentials and sets session context", async () => {
    const dbRoot = "http://tm1.test/tm1/api/v1/Databases('sales')/";
    const authUrl = "POST http://tm1.test/tm1/auth/v1/session";
    const activeUrl = "GET " + dbRoot + "ActiveSession?$select=ID";
    const serverUrl = "GET " + dbRoot + "Server?$select=Name";
    const closeUrl = "POST http://tm1.test/tm1/api/v1/ActiveSession/tm1s.Close";
    const v12 = new ScriptedTm1()
      .on(authUrl, () => ScriptedTm1.status(201, "TM1SessionId=app1; Path=/; HttpOnly"))
      .on(activeUrl, () => ScriptedTm1.json(200, '{"ID":42}'))
      .on(serverUrl, () => ScriptedTm1.json(200, '{"Name":"sales"}'))
      .on(closeUrl, () => ScriptedTm1.status(204, "TM1SessionId=app1; Path=/; Max-Age=0"));

    const session = Tm1Session.builder()
      .dialect(Tm1Dialect.v12("sales"))
      .address("http://tm1.test")
      .authenticator(Tm1Authenticator.application("my-app", "s3cr3t", "analyst"))
      .sessionContext("reporting-service")
      .transport(v12)
      .build();

    expect(await session.execute(SERVER)).toEqual({ Name: "sales" });
    expect(await session.sessionId()).toBe(42);
    await session.close();

    const authReq = v12.requests(authUrl)[0]!;
    expect(authReq.authorization).toBe("Basic " + Buffer.from("my-app:s3cr3t", "utf8").toString("base64"));
    expect(authReq.header("TM1-SessionContext")).toBeUndefined();
    expect(authReq.json).toEqual({ User: "analyst" });

    const activeReq = v12.requests(activeUrl)[0]!;
    expect(activeReq.cookie).toBe("app1");
    expect(activeReq.authorization).toBeUndefined();
    expect(activeReq.header("TM1-SessionContext")).toBe("reporting-service");

    const closes = v12.requests(closeUrl);
    expect(closes).toHaveLength(1);
    expect(closes[0]!.cookie).toBe("app1");
  });

  it("fails fast when application user is forbidden in database", async () => {
    const dbRoot = "http://tm1.test/tm1/api/v1/Databases('sales')/";
    const v12 = new ScriptedTm1()
      .on("POST http://tm1.test/tm1/auth/v1/session", () => ScriptedTm1.status(201, "TM1SessionId=app2; Path=/; HttpOnly"))
      .on("GET " + dbRoot + "ActiveSession?$select=ID", () => ScriptedTm1.json(403, '{"error":{"code":"","message":"Forbidden"}}'));

    const session = Tm1Session.builder()
      .dialect(Tm1Dialect.v12("sales"))
      .address("http://tm1.test")
      .authenticator(Tm1Authenticator.application("my-app", "s3cr3t", "ghost"))
      .transport(v12)
      .build();

    expect(await failure(session.execute(SERVER))).toBeInstanceOf(Tm1ForbiddenException);
    expect(v12.requests("GET " + dbRoot + "Server?$select=Name")).toHaveLength(0);
  });

  it("reports refused application credentials", async () => {
    const v12 = new ScriptedTm1().on("POST http://tm1.test/tm1/auth/v1/session", () =>
      ScriptedTm1.json(401, '{"error":"invalid_client","error_details":"Invalid client credentials"}'),
    );

    const session = Tm1Session.builder()
      .dialect(Tm1Dialect.v12("sales"))
      .address("http://tm1.test")
      .authenticator(Tm1Authenticator.application("my-app", "wrong", "analyst"))
      .transport(v12)
      .build();

    const e = await failure(session.execute(SERVER));
    expect(e).toBeInstanceOf(Tm1AuthenticationException);
    const auth = e as Tm1AuthenticationException;
    expect(auth.kind).toBe("CredentialRejected");
    expect(auth.error?.code).toBe("invalid_client");
    expect(auth.error?.message).toBe("Invalid client credentials");
  });

  it("refuses application auth without TM1 12 dialect or with impersonate", () => {
    expect(() =>
      Tm1Session.builder()
        .address("http://tm1.test:8010")
        .authenticator(Tm1Authenticator.application("my-app", "s3cr3t", "analyst"))
        .build(),
    ).toThrow(Error);
    expect(() =>
      Tm1Session.builder()
        .dialect(Tm1Dialect.v12("sales"))
        .address("http://tm1.test")
        .authenticator(Tm1Authenticator.application("my-app", "s3cr3t", "analyst"))
        .impersonate("someone-else")
        .build(),
    ).toThrow(Error);
  });

  it("relogs in with application credentials after Max-Age zero 401", async () => {
    const dbRoot = "http://tm1.test/tm1/api/v1/Databases('sales')/";
    const authUrl = "POST http://tm1.test/tm1/auth/v1/session";
    const activeUrl = "GET " + dbRoot + "ActiveSession?$select=ID";
    const serverUrl = "GET " + dbRoot + "Server?$select=Name";
    const v12 = new ScriptedTm1()
      .onEach(
        authUrl,
        () => ScriptedTm1.status(201, "TM1SessionId=a1; Path=/; HttpOnly"),
        () => ScriptedTm1.status(201, "TM1SessionId=a2; Path=/; HttpOnly"),
      )
      .onEach(
        activeUrl,
        () => ScriptedTm1.json(200, '{"ID":1}'),
        () => ScriptedTm1.json(200, '{"ID":2}'),
      )
      .onEach(
        serverUrl,
        () => ScriptedTm1.json(200, '{"Name":"sales"}'),
        () => ScriptedTm1.status(401, "TM1SessionId=a1; Path=/; Max-Age=0"),
        () => ScriptedTm1.json(200, '{"Name":"sales"}'),
      );

    const session = Tm1Session.builder()
      .dialect(Tm1Dialect.v12("sales"))
      .address("http://tm1.test")
      .authenticator(Tm1Authenticator.application("my-app", "s3cr3t", "analyst"))
      .transport(v12)
      .build();

    await session.execute(SERVER);
    await session.execute(SERVER);

    const authReqs = v12.requests(authUrl);
    expect(authReqs).toHaveLength(2);
    expect(authReqs[1]!.cookie).toBeUndefined();
    const activeReqs = v12.requests(activeUrl);
    expect(activeReqs).toHaveLength(2);
    expect(activeReqs[1]!.cookie).toBe("a2");
    expect(v12.requests(serverUrl)[2]!.cookie).toBe("a2");
    expect(await session.sessionId()).toBe(2);
  });

  it("reports protocol error when application login sets no cookie", async () => {
    const v12 = new ScriptedTm1().on("POST http://tm1.test/tm1/auth/v1/session", () => ScriptedTm1.status(201));
    const session = Tm1Session.builder()
      .dialect(Tm1Dialect.v12("sales"))
      .address("http://tm1.test")
      .authenticator(Tm1Authenticator.application("my-app", "s3cr3t", "analyst"))
      .transport(v12)
      .build();

    expect(await failure(session.execute(SERVER))).toBeInstanceOf(Tm1ProtocolException);
  });

  it("does not follow redirects", async () => {
    let redirectLogin = true;
    let redirectedHits = 0;
    const server = createServer((request, response) => {
      request.resume();
      const base = `http://127.0.0.1:${(server.address() as AddressInfo).port}`;
      if (request.url?.startsWith("/redirected")) {
        redirectedHits++;
        response
          .writeHead(200, {
            "Content-Type": "application/json",
            "Set-Cookie": ["TM1SessionId=redirected; Path=/api/; HttpOnly", "cam_passport=redirected; Path=/; HttpOnly"],
          })
          .end('{"ID":99,"Name":"redirected"}');
        return;
      }
      if (request.url?.includes("tm1.Close")) {
        response.writeHead(204).end();
        return;
      }
      if (request.url?.startsWith("/api/v1/ActiveSession")) {
        if (redirectLogin) {
          response.writeHead(302, { Location: `${base}/redirected` }).end();
          return;
        }
        response.writeHead(200, { "Content-Type": "application/json", "Set-Cookie": "TM1SessionId=s1; Path=/api/; HttpOnly" }).end('{"ID":1}');
        return;
      }
      if (request.url?.startsWith("/api/v1/Server")) {
        response.writeHead(302, { Location: `${base}/redirected` }).end();
        return;
      }
      if (request.url?.startsWith("/cognos/api/v1/session")) {
        response.writeHead(307, { Location: `${base}/redirected` }).end();
        return;
      }
      response.writeHead(404).end();
    });
    await new Promise<void>((resolve) => server.listen(0, "127.0.0.1", resolve));
    try {
      const base = `http://127.0.0.1:${(server.address() as AddressInfo).port}`;
      const loginRedirect = Tm1Session.builder().baseUrl(`${base}/api/v1/`).basicAuth("admin", "apple").build();
      try {
        expect(await failure(loginRedirect.connect())).toBeInstanceOf(Tm1ProtocolException);
      } finally {
        await loginRedirect.close();
      }

      redirectLogin = false;
      const requestRedirect = Tm1Session.builder().baseUrl(`${base}/api/v1/`).basicAuth("admin", "apple").build();
      try {
        expect(await failure(requestRedirect.execute(SERVER))).toBeInstanceOf(Tm1ProtocolException);
      } finally {
        await requestRedirect.close();
      }

      const cognos = CognosPassports.password(`${base}/cognos`, "LDAP", "viewer", "viewerpw");
      expect(await failure(cognos())).toBeInstanceOf(Tm1ProtocolException);
      expect(redirectedHits, "redirect target must never be requested").toBe(0);
    } finally {
      server.closeAllConnections();
      await new Promise((resolve) => server.close(resolve));
    }
  });

  it("uses browser-managed cookies for application login when transport keeps cookies", async () => {
    const dbRoot = "http://tm1.test/tm1/api/v1/Databases('sales')/";
    const authUrl = "POST http://tm1.test/tm1/auth/v1/session";
    const activeUrl = "GET " + dbRoot + "ActiveSession?$select=ID";
    const serverUrl = "GET " + dbRoot + "Server?$select=Name";
    const v12 = new ScriptedTm1()
      .on(authUrl, () => ScriptedTm1.status(201))
      .on(activeUrl, () => ScriptedTm1.json(200, '{"ID":77}'))
      .on(serverUrl, () => ScriptedTm1.json(200, '{"Name":"sales"}'));
    const browserTransport = { keepsCookies: true, send: (r: Parameters<typeof v12.send>[0]) => v12.send(r) };

    const session = Tm1Session.builder()
      .dialect(Tm1Dialect.v12("sales"))
      .address("http://tm1.test")
      .authenticator(Tm1Authenticator.application("my-app", "s3cr3t", "analyst"))
      .transport(browserTransport)
      .build();

    expect(await session.execute(SERVER)).toEqual({ Name: "sales" });
    expect(await session.sessionId()).toBe(77);
    expect(v12.requests(activeUrl)[0]!.cookie).toBeUndefined();
  });

  it("refuses a base URL that isn't an absolute URL, and settings without a server or credentials", () => {
    expect(Tm1Session.builder().baseUrl("http://tm1:8010/api/v1").basicAuth("a", "").build().serviceRoot()).toBe("http://tm1:8010/api/v1/");
    for (const bad of ["tm1/api/v1/", "/api/v1/", "http://tm1:8010/api/v1/?x=1", "http://tm1:8010/api/v1/#top"]) {
      expect(() => Tm1Session.builder().baseUrl(bad), bad).toThrow(RangeError);
    }
    expect(() => Tm1Session.builder().basicAuth("a", "").build()).toThrow("baseUrl is required");
    expect(() => Tm1Session.builder().baseUrl(ROOT).build()).toThrow("credentials are required");
  });
});

/** The Java client's `Tm1SessionReloginTest`: logging in again when TM1 drops the session. */
describe("Tm1Session logging in again", () => {
  const CREATE_KEY = "POST Dimensions";
  const CREATE = Tm1Request.post(ODataPath.of("Dimensions"), { Name: "d" }, Json);
  const SERVER = Tm1Request.get(ODataPath.of("Server"), ODataQuery.none());

  it("logs in again with the cookie from the 401 and replays the POST once", async () => {
    const tm1 = new ScriptedTm1().onEach(
      CREATE_KEY,
      () => ScriptedTm1.status(401, "TM1SessionId=fresh; Path=/api/; HttpOnly"),
      () => ScriptedTm1.json(201, '{"Name":"d"}'),
    );
    const session = tm1.session();
    await session.connect();
    await session.execute(CREATE);

    const logins = tm1.requests(LOGIN);
    expect(logins).toHaveLength(2);
    expect(logins[1]!.cookie, "the re-login logs in the session TM1 opened for the 401").toBe("fresh");
    expect(logins[1]!.authorization).toBeDefined();
    const creates = tm1.requests(CREATE_KEY);
    expect(creates).toHaveLength(2);
    expect(creates[0]!.cookie).toBe("c1");
    expect(creates[1]!.cookie).toBe("fresh");
    expect(creates[1]!.authorization).toBeUndefined();
    expect(creates[1]!.json).toEqual({ Name: "d" });
    expect(await session.sessionId()).toBe(2);
  });

  it("shares one re-login between requests that saw the same expiry", async () => {
    const relogin = new Pending();
    let anon = 0;
    const tm1 = new ScriptedTm1()
      .onEach(LOGIN, () => ScriptedTm1.json(200, '{"ID":1}', "TM1SessionId=old; Path=/api/"), relogin.reply)
      .on("GET Server", (r) => (r.cookie === "old" ? ScriptedTm1.status(401, "TM1SessionId=anon" + ++anon) : ScriptedTm1.json(200, "{}")));
    const session = tm1.session();
    await session.connect();

    const three = Promise.all([session.execute(SERVER), session.execute(SERVER), session.execute(SERVER)]);
    await settle();
    relogin.answer(ScriptedTm1.json(200, '{"ID":2}', "TM1SessionId=new; Path=/api/"));
    expect(await three).toHaveLength(3);
    expect(tm1.requests(LOGIN)).toHaveLength(2);
  });

  it("gives up if the replay is refused too, without logging in again", async () => {
    const tm1 = new ScriptedTm1().on("GET Server", () => ScriptedTm1.status(401, "TM1SessionId=anon; Path=/api/"));
    const e = await failure(tm1.session().execute(SERVER));
    expect(e).toBeInstanceOf(Tm1AuthenticationException);
    expect((e as Tm1AuthenticationException).kind).toBe("Unauthenticated");
    expect(tm1.requests(LOGIN)).toHaveLength(2);
    expect(tm1.requests("GET Server")).toHaveLength(2);
  });

  it("reports refused credentials on re-login without replaying", async () => {
    const tm1 = new ScriptedTm1()
      .onEach(
        LOGIN,
        () => ScriptedTm1.json(200, '{"ID":1}', "TM1SessionId=c1; Path=/api/"),
        () => ScriptedTm1.status(401),
      )
      .on(CREATE_KEY, () => ScriptedTm1.status(401, "TM1SessionId=anon; Path=/api/"));
    const session = tm1.session();
    await session.connect();
    const e = await failure(session.execute(CREATE));
    expect(e).toBeInstanceOf(Tm1AuthenticationException);
    expect((e as Tm1AuthenticationException).kind).toBe("CredentialRejected");
    expect(tm1.requests(CREATE_KEY), "the POST is sent once").toHaveLength(1);
  });

  it("closes a session logged in again rather than the expired one", async () => {
    const tm1 = new ScriptedTm1().onEach(
      CREATE_KEY,
      () => ScriptedTm1.status(401, "TM1SessionId=fresh; Path=/api/"),
      () => ScriptedTm1.json(201, "{}"),
    );
    const session = tm1.session();
    await session.connect();
    await session.execute(CREATE);
    await session.close();

    expect(tm1.requests(CLOSE)).toHaveLength(1);
    expect(tm1.requests(CLOSE)[0]!.cookie).toBe("fresh");
  });

  it("doesn't log in again once closed", async () => {
    const response = new Pending();
    const tm1 = new ScriptedTm1().on("GET Server", response.reply);
    const session = tm1.session();
    await session.connect();

    const read = session.execute(SERVER);
    await settle();
    await session.close();
    response.answer(ScriptedTm1.status(401, "TM1SessionId=anon; Path=/api/"));
    await expect(read).rejects.toBeInstanceOf(Tm1SessionClosedException);
    expect(tm1.requests(LOGIN)).toHaveLength(1);
  });

  it("asks the authenticator for fresh credentials on each login", async () => {
    let issued = 0;
    const tm1 = new ScriptedTm1().onEach(
      CREATE_KEY,
      () => ScriptedTm1.status(401, "TM1SessionId=fresh; Path=/api/"),
      () => ScriptedTm1.json(201, "{}"),
    );
    const session = tm1.sessionWithOwnCredentials((b) => b.authenticator(Tm1Authenticator.camPassport(() => Promise.resolve("passport" + ++issued))));
    await session.connect();
    await session.execute(CREATE);

    const logins = tm1.requests(LOGIN);
    expect(logins[0]!.authorization).toBe("CAMPassport passport1");
    expect(logins[1]!.authorization).toBe("CAMPassport passport2");
  });

  it("passes an authenticator failure through without sending a login", async () => {
    const noPassport = new Error("Cognos is down");
    const tm1 = new ScriptedTm1();
    const session = tm1.sessionWithOwnCredentials((b) => b.authenticator(Tm1Authenticator.camPassport(() => Promise.reject(noPassport))));
    expect(await failure(session.connect())).toBe(noPassport);
    expect(tm1.requests(LOGIN)).toHaveLength(0);
  });
});

/** The Java client's `Tm1SessionImpersonationTest`: `TM1-Impersonate` at login, and how the session
 * treats a login TM1 refuses. */
describe("Tm1Session impersonating", () => {
  const SERVER = Tm1Request.get(ODataPath.of("Server"), ODataQuery.none());
  const scripted = (): ScriptedTm1 => new ScriptedTm1().on("GET Server", () => ScriptedTm1.json(200, "{}"));
  let now = 0;
  const session = (tm1: ScriptedTm1, timeouts: Tm1Timeouts): Tm1Session => tm1.session((b) => b.timeouts(timeouts).clock(() => now));

  it("impersonates at login only", async () => {
    const tm1 = scripted();
    await tm1.session((b) => b.impersonate("alice")).execute(SERVER);
    expect(tm1.requests(LOGIN)[0]!.header("TM1-Impersonate")).toBe("alice");
    expect(tm1.requests("GET Server")[0]!.header("TM1-Impersonate")).toBeUndefined();
  });

  it("refuses names TM1 would misread", () => {
    expect(() => Tm1Session.builder().impersonate("")).toThrow(/no impersonation/);
    expect(() => Tm1Session.builder().impersonate("  ")).toThrow(RangeError);
    expect(() => Tm1Session.builder().impersonate("a\nb")).toThrow(/control character/);
    Tm1Session.builder().impersonate("carol smith");
  });

  it("sends a name outside ASCII as its UTF-8 bytes", async () => {
    const tm1 = scripted();
    await tm1.session((b) => b.impersonate("zoë").sessionContext("café")).execute(SERVER);

    // One character for each UTF-8 byte: fetch writes a header's characters as bytes
    const login = tm1.requests(LOGIN)[0]!;
    expect(Buffer.from(login.header("TM1-Impersonate")!, "latin1")).toEqual(Buffer.from("zoë", "utf8"));
    expect(Buffer.from(login.header("TM1-SessionContext")!, "latin1")).toEqual(Buffer.from("café", "utf8"));
  });

  it("puts those bytes on the wire with Node's fetch", async () => {
    // A real server: Node reads a header's bytes as Latin-1, one character each
    const seen: Record<string, string | undefined>[] = [];
    const server = createServer((request, response) => {
      seen.push({
        impersonate: request.headers["tm1-impersonate"] as string | undefined,
        context: request.headers["tm1-sessioncontext"] as string | undefined,
      });
      request.resume();
      if (request.method === "GET")
        response.writeHead(200, { "Content-Type": "application/json", "Set-Cookie": "TM1SessionId=c1; Path=/api/; HttpOnly" }).end('{"ID":1}');
      else response.writeHead(204).end();
    });
    await new Promise<void>((resolve) => server.listen(0, "127.0.0.1", resolve));
    try {
      const root = `http://127.0.0.1:${(server.address() as AddressInfo).port}/api/v1/`;
      const session = Tm1Session.builder().baseUrl(root).basicAuth("admin", "").impersonate("zoë_日本").sessionContext("café").build();
      await session.connect();
      await session.close();
      expect(Buffer.from(seen[0]!.impersonate!, "latin1").toString("utf8")).toBe("zoë_日本");
      expect(Buffer.from(seen[0]!.context!, "latin1").toString("utf8")).toBe("café");
    } finally {
      await new Promise((resolve) => server.close(resolve));
    }
  });

  it("reports an unknown user", async () => {
    const tm1 = scripted().on(LOGIN, () => ScriptedTm1.text("Error: Bad Request\r\nThe user specified in the impersonation request does not exist.\r\n", 400));
    const e = await failure(tm1.session((b) => b.impersonate("nobody")).execute(SERVER));
    expect(e).toBeInstanceOf(Tm1BadRequestException);
    expect((e as Tm1BadRequestException).kind).toBe("UnknownUser");
  });

  it("reports a refused impersonation whatever the wording", async () => {
    const tm1 = scripted().on(LOGIN, () => ScriptedTm1.text("Error: Forbidden\r\nSome other version's words.\r\n", 403));
    const e = await failure(tm1.session((b) => b.impersonate("Admin")).execute(SERVER));
    expect(e).toBeInstanceOf(Tm1ForbiddenException);
    expect((e as Tm1ForbiddenException).kind).toBe("ImpersonationRefused");
  });

  it("names both causes of a 401 when impersonating", async () => {
    const tm1 = scripted().on(LOGIN, () => ScriptedTm1.status(401));
    const e = await failure(tm1.session((b) => b.impersonate("bob")).execute(SERVER));
    expect(e).toBeInstanceOf(Tm1AuthenticationException);
    expect((e as Tm1AuthenticationException).kind).toBe("CredentialRejected");
    expect((e as Error).message).toContain("bob");
    expect((e as Error).message).toContain("disabled");
  });

  it("remembers a refused login and fails fast until the back-off ends", async () => {
    now = 0;
    const tm1 = scripted().onEach(
      LOGIN,
      () => ScriptedTm1.status(401),
      () => ScriptedTm1.status(401),
      () => ScriptedTm1.json(200, '{"ID":9}', "TM1SessionId=ok; Path=/api/"),
    );
    const s = session(tm1, Tm1Timeouts.builder().refusedLogin(30_000).build());

    await expect(s.execute(SERVER)).rejects.toBeInstanceOf(Tm1AuthenticationException);
    now += 29_000;
    await expect(s.execute(SERVER)).rejects.toBeInstanceOf(Tm1AuthenticationException);
    expect(tm1.requests(LOGIN), "within the back-off: no new login").toHaveLength(1);

    now += 2_000;
    await expect(s.execute(SERVER)).rejects.toBeInstanceOf(Tm1AuthenticationException);
    expect(tm1.requests(LOGIN), "after the back-off: tried again").toHaveLength(2);

    now += 31_000;
    await s.execute(SERVER);
  });

  it("retries at once after a failure that isn't a refusal", async () => {
    const tm1 = scripted().onEach(
      LOGIN,
      () => {
        throw systemError("ECONNRESET", "Connection reset");
      },
      () => ScriptedTm1.json(200, '{"ID":9}', "TM1SessionId=ok; Path=/api/"),
    );
    const s = session(tm1, Tm1Timeouts.DEFAULTS);
    await expect(s.execute(SERVER)).rejects.toBeInstanceOf(Tm1TransportException);
    await s.execute(SERVER);
  });

  it("tries again at once when the back-off is zero", async () => {
    const tm1 = scripted().onEach(
      LOGIN,
      () => ScriptedTm1.status(401),
      () => ScriptedTm1.json(200, '{"ID":9}', "TM1SessionId=ok; Path=/api/"),
    );
    const s = session(tm1, Tm1Timeouts.builder().refusedLogin(0).build());
    await expect(s.execute(SERVER)).rejects.toBeInstanceOf(Tm1ApiException);
    await s.execute(SERVER);
  });
});

/** The Java client's `Tm1SessionViewsTest`: sandbox views sharing one login, and the session context. */
describe("Tm1Session views", () => {
  const CUBE = Tm1Request.get(ODataPath.of("Cubes").key("Sales"), ODataQuery.none().select("Name"));
  const scripted = (): ScriptedTm1 =>
    new ScriptedTm1()
      .on("GET Cubes('Sales')?$select=Name", () => ScriptedTm1.json(200, "{}"))
      .on("GET Cubes('Sales')?$select=Name&!sandbox=What-if%201", () => ScriptedTm1.json(200, "{}"))
      .on("GET Cubes('Sales')?$select=Name&!sandbox=Mine", () => ScriptedTm1.json(200, "{}"));

  it("adds the sandbox to every request of the view and shares the login", async () => {
    const tm1 = scripted();
    const base = tm1.session();
    const whatIf = base.withSandbox("What-if 1");

    await whatIf.execute(CUBE);
    await base.execute(CUBE);
    await whatIf.withoutSandbox().execute(CUBE);

    expect(tm1.requests("GET Cubes('Sales')?$select=Name&!sandbox=What-if%201")).toHaveLength(1);
    expect(tm1.requests("GET Cubes('Sales')?$select=Name")).toHaveLength(2);
    expect(tm1.requests(LOGIN), "views share one login").toHaveLength(1);
    expect(whatIf.sandbox()).toBe("What-if 1");
    expect(base.sandbox()).toBeUndefined();
    expect(whatIf.toString()).toBe(`Tm1Session[${ROOT}, sandbox=What-if 1]`);
  });

  it("keeps a sandbox the request sets itself", async () => {
    const tm1 = scripted();
    await tm1
      .session()
      .withSandbox("What-if 1")
      .execute(CUBE.withQuery(CUBE.query.option("!sandbox", "Mine")));
    expect(tm1.requests("GET Cubes('Sales')?$select=Name&!sandbox=Mine")).toHaveLength(1);
  });

  it("adds the change set, keeping the sandbox", async () => {
    const tm1 = scripted().on("GET Cubes('Sales')?$select=Name&!sandbox=Mine&!ChangeSet=7", () => ScriptedTm1.json(200, "{}"));
    const view = tm1.session().withSandbox("Mine").withChangeSet("7");
    await view.execute(CUBE);
    expect(tm1.requests("GET Cubes('Sales')?$select=Name&!sandbox=Mine&!ChangeSet=7")).toHaveLength(1);
    expect(view.changeSet()).toBe("7");
    expect(view.withoutChangeSet().changeSet()).toBeUndefined();
    expect(view.withoutChangeSet().sandbox()).toBe("Mine");
  });

  it("closing a view closes the shared session", async () => {
    const tm1 = scripted();
    const base = tm1.session();
    const whatIf = base.withSandbox("x");
    await base.connect();
    await whatIf.close();
    expect(base.isClosed()).toBe(true);
    expect(tm1.requests(CLOSE)).toHaveLength(1);
  });

  it("sends the session context with the login only", async () => {
    const tm1 = scripted();
    await tm1.session((b) => b.sessionContext("planning-app")).execute(CUBE);
    expect(tm1.requests(LOGIN)[0]!.header("TM1-SessionContext")).toBe("planning-app");
    expect(tm1.requests("GET Cubes('Sales')?$select=Name")[0]!.header("TM1-SessionContext")).toBeUndefined();
  });

  it("refuses blank sandboxes and overlong contexts", () => {
    expect(() => scripted().session().withSandbox(" ")).toThrow(RangeError);
    expect(() => scripted().session().withChangeSet("")).toThrow(RangeError);
    expect(() => Tm1Session.builder().sessionContext("x".repeat(251))).toThrow(RangeError);
    expect(() => scripted().session().withAsync(0)).toThrow(RangeError);
  });
});

/** The Java client's `Tm1SessionBatchTest`: requests queued, sent as one JSON `$batch`, each with
 * its own result. */
describe("Tm1Session batches", () => {
  const BATCH = "POST $batch";

  it("sends queued requests together and hands each its result", async () => {
    const tm1 = new ScriptedTm1().on(BATCH, () =>
      ScriptedTm1.json(
        200,
        `{"responses":[
         {"id":"1","status":200,"body":{"Name":"Sales"}},
         {"id":"2","status":404,"body":{"error":{"code":"278","message":"'Nope' can not be found"}}},
         {"id":"3","status":200,"body":{"value":[{"Name":"a"},{"Name":"b"}]}},
         {"id":"4","status":204}
        ]}`,
      ),
    );
    const batch = tm1.session().withSandbox("s").batch();
    const queued = batch.session;
    const sales = queued.execute(Tm1Request.get<{ Name: string }>(ODataPath.of("Cubes").key("Sales"), ODataQuery.none()));
    const nope = queued.execute(Tm1Request.get(ODataPath.of("Cubes").key("Nope"), ODataQuery.none()));
    const listed = queued.stream(Tm1Request.list<{ Name: string }>(ODataPath.of("Cubes"), ODataQuery.none())).toArray();
    const deleted = queued.execute(Tm1Request.delete(ODataPath.of("Cubes").key("Old")));
    expect(batch.size()).toBe(4);
    await settle();
    expect(tm1.requests(BATCH), "nothing sent before run").toHaveLength(0);

    await batch.run();
    expect((await sales).Name).toBe("Sales");
    await expect(nope).rejects.toBeInstanceOf(Tm1NotFoundException);
    expect(await deleted).toBeUndefined();
    expect((await listed).map((n) => n.Name)).toEqual(["a", "b"]);

    expect(tm1.requests(BATCH), "one $batch").toHaveLength(1);
    const sent = tm1.requests(BATCH)[0]!.json.requests;
    expect(sent.map((r: { id: string; method: string; url: string }) => `${r.id} ${r.method} ${r.url}`)).toEqual([
      "1 GET Cubes('Sales')?!sandbox=s",
      "2 GET Cubes('Nope')?!sandbox=s",
      "3 GET Cubes?!sandbox=s",
      "4 DELETE Cubes('Old')?!sandbox=s",
    ]);
    expect(tm1.requests(BATCH)[0]!.key, "the $batch itself carries no sandbox").toBe(BATCH);
  });

  it("sends a write's body with its content type", async () => {
    const tm1 = new ScriptedTm1().on(BATCH, () => ScriptedTm1.json(200, '{"responses":[{"id":"1","status":201,"body":{"Name":"d"}}]}'));
    const batch = tm1.session().batch();
    const created = batch.session.execute(Tm1Request.post(ODataPath.of("Dimensions"), { Name: "d" }).ifMatch("*"));
    await batch.run();
    await created;
    expect(tm1.requests(BATCH)[0]!.json.requests[0]).toEqual({
      id: "1",
      method: "POST",
      url: "Dimensions",
      headers: { accept: "application/json", "If-Match": "*", "content-type": "application/json" },
      body: { Name: "d" },
    });
  });

  it("refuses calls after it ran", async () => {
    const tm1 = new ScriptedTm1().on(BATCH, () => ScriptedTm1.json(200, '{"responses":[]}'));
    const batch = tm1.session().batch();
    await batch.run();
    await expect(batch.session.execute(Tm1Request.delete(ODataPath.of("Cubes").key("x")))).rejects.toThrow(/already run/);
    await expect(batch.run()).rejects.toThrow(/already run/);
  });

  it("fails a request TM1's answer has no response for", async () => {
    const tm1 = new ScriptedTm1().on(BATCH, () => ScriptedTm1.json(200, '{"responses":[]}'));
    const batch = tm1.session().batch();
    const lost = batch.session.execute(Tm1Request.delete(ODataPath.of("Cubes").key("x")));
    await batch.run();
    const e = await failure(lost);
    expect(e).toBeInstanceOf(Tm1ProtocolException);
    expect((e as Error).message).toContain("no answer for request 1");
  });

  it("refuses a call whose body can't be written and still runs the rest", async () => {
    const tm1 = new ScriptedTm1().on(BATCH, () => ScriptedTm1.json(200, '{"responses":[{"id":"1","status":204}]}'));
    const batch = tm1.session().batch();
    const deleted = batch.session.execute(Tm1Request.delete(ODataPath.of("Cubes").key("Old")));
    const body = {
      get Name(): string {
        throw new Error("not readable");
      },
    };
    const unwritable = batch.session.execute(Tm1Request.post(ODataPath.of("Cubes"), body, Json));

    // Before the batch runs: the call fails where it was made
    const e = await Promise.race([failure(unwritable), settle().then(() => "still waiting")]);
    expect(e).toBeInstanceOf(TypeError);
    expect(batch.size(), "never queued").toBe(1);
    await batch.run();
    expect(await deleted).toBeUndefined();
    expect(tm1.requests(BATCH)).toHaveLength(1);
  });

  it("sends a body as it was when the call was queued", async () => {
    const tm1 = new ScriptedTm1().on(BATCH, () => ScriptedTm1.json(200, '{"responses":[{"id":"1","status":204}]}'));
    const batch = tm1.session().batch();
    const body = { Name: "before" };
    const created = batch.session.execute(Tm1Request.post(ODataPath.of("Dimensions"), body));
    body.Name = "after";
    await batch.run();
    await created;
    expect(tm1.requests(BATCH)[0]!.json.requests[0].body).toEqual({ Name: "before" });
  });

  it("fails every call when TM1 answers the batch with no body", async () => {
    const tm1 = new ScriptedTm1().on(BATCH, () => ScriptedTm1.status(200));
    const batch = tm1.session().batch();
    const first = batch.session.execute(Tm1Request.delete(ODataPath.of("Cubes").key("a")));
    const second = batch.session.execute(Tm1Request.delete(ODataPath.of("Cubes").key("b")));

    await batch.run();
    expect(await Promise.race([failure(first), settle().then(() => "still waiting")])).toBeInstanceOf(Tm1ProtocolException);
    expect(await Promise.race([failure(second), settle().then(() => "still waiting")])).toBeInstanceOf(Tm1ProtocolException);
  });

  it("follows a next link in an answer", async () => {
    const tm1 = new ScriptedTm1()
      .on(BATCH, () => ScriptedTm1.json(200, '{"responses":[{"id":"1","status":200,"body":{"value":[{"Name":"a"}],"@odata.nextLink":"Cubes?$skiptoken=2"}}]}'))
      .on("GET Cubes?$skiptoken=2", () => ScriptedTm1.json(200, '{"value":[{"Name":"b"}]}'));
    const batch = tm1.session().batch();
    const names = batch.session
      .stream(Tm1Request.list<{ Name: string }>(ODataPath.of("Cubes"), ODataQuery.none()))
      .map((cube) => cube.Name)
      .toArray();

    await batch.run();
    expect(await names).toEqual(["a", "b"]);
    expect(tm1.requests(BATCH), "the pages after it aren't part of the batch").toHaveLength(1);
  });

  // A next link in a batch's answer is followed outside the batch, as in "follows a next link with a
  // get without the body"
  it("follows a next link in a batch with a get without the body", async () => {
    const next = "GET Cubes('Sales')/tm1.CheckFeeders?$skiptoken=2";
    const tm1 = new ScriptedTm1()
      .on(BATCH, () =>
        ScriptedTm1.json(
          200,
          '{"responses":[{"id":"1","status":200,"body":{"value":[{"Name":"a"}],"@odata.nextLink":"Cubes(\'Sales\')/tm1.CheckFeeders?$skiptoken=2"}}]}',
        ),
      )
      .on(next, slowerThanTheSessionsTimeout('{"value":[{"Name":"b"}]}'));
    const batch = tm1.session((b) => b.timeouts(Tm1Timeouts.builder().request(100).build())).batch();
    const names = batch.session
      .stream(checkFeeders())
      .map((d) => d.Name)
      .toArray();

    await batch.run();
    expect(await names).toEqual(["a", "b"]);
    expect(
      tm1
        .requests()
        .map((r) => r.key)
        .filter((k) => k !== ScriptedTm1.LOGIN),
    ).toEqual([BATCH, next]);
    expectNextPage(tm1.requests(next)[0]!);
  });

  it("splits a big queue", async () => {
    const tm1 = new ScriptedTm1().on(BATCH, () => ScriptedTm1.json(200, '{"responses":[]}'));
    const batch = tm1.session().batch();
    for (let i = 0; i < 5; i++) batch.session.execute(Tm1Request.delete(ODataPath.of("Cubes").key("c" + i))).catch(() => undefined);
    await batch.run(2);
    expect(tm1.requests(BATCH)).toHaveLength(3);
    expect(tm1.requests(BATCH).map((b) => b.json.requests.map((r: { id: string }) => r.id))).toEqual([["1", "2"], ["3", "4"], ["5"]]);
  });

  it("sends 500 requests to a $batch unless told otherwise, and needs room for one", async () => {
    expect(Tm1SessionBatch.DEFAULT_PER_REQUEST).toBe(500);
    const tm1 = new ScriptedTm1().on(BATCH, () => ScriptedTm1.json(200, '{"responses":[]}'));
    const batch = tm1.session().batch();
    for (let i = 0; i < 501; i++) batch.session.execute(Tm1Request.delete(ODataPath.of("Cubes").key("c" + i))).catch(() => undefined);
    expect(() => batch.run(0)).toThrow("A batch needs room for at least one request: 0");
    await batch.run();
    expect(tm1.requests(BATCH).map((b) => b.json.requests.length)).toEqual([500, 1]);
  });

  it("fails every request of a $batch TM1 refused", async () => {
    const tm1 = new ScriptedTm1().on(BATCH, () => ScriptedTm1.json(400, '{"error":{"code":"278","message":"The content type specified is not supported."}}'));
    const batch = tm1.session().batch();
    const a = batch.session.execute(Tm1Request.delete(ODataPath.of("Cubes").key("a")));
    const b = batch.session.execute(Tm1Request.delete(ODataPath.of("Cubes").key("b")));
    await batch.run();
    await expect(a).rejects.toBeInstanceOf(Tm1BadRequestException);
    await expect(b).rejects.toBeInstanceOf(Tm1BadRequestException);
  });

  it("refuses raw bytes", async () => {
    const batch = new ScriptedTm1().session().batch();
    await expect(batch.session.execute(Tm1Request.put(ODataPath.of("Contents").key("Blobs"), new Uint8Array([1])))).rejects.toThrow(/Raw bytes/);
  });

  it("fails every call on outer server error or transport failure", async () => {
    const serverErr = new ScriptedTm1().on(BATCH, () => ScriptedTm1.json(503, '{"error":{"code":"1","message":"busy"}}'));
    const batch = serverErr.session().batch();
    const first = batch.session.execute(Tm1Request.delete(ODataPath.of("Cubes").key("a")));
    const second = batch.session.execute(Tm1Request.delete(ODataPath.of("Cubes").key("b")));
    await batch.run();
    expect(await failure(first)).toBeInstanceOf(Tm1ServerException);
    expect(await failure(second)).toBeInstanceOf(Tm1ServerException);

    const broken = new ScriptedTm1().on(BATCH, () => {
      throw systemError("ECONNRESET", "connection reset");
    });
    const transportBatch = broken.session().batch();
    const t1 = transportBatch.session.execute(Tm1Request.delete(ODataPath.of("Cubes").key("a")));
    const t2 = transportBatch.session.execute(Tm1Request.delete(ODataPath.of("Cubes").key("b")));
    await transportBatch.run();
    expect(await failure(t1)).toBeInstanceOf(Tm1TransportException);
    expect(await failure(t2)).toBeInstanceOf(Tm1TransportException);
  });

  it("delivers earlier chunks when a later chunk fails", async () => {
    const tm1 = new ScriptedTm1().onEach(
      BATCH,
      () => ScriptedTm1.json(200, '{"responses":[{"id":"1","status":204},{"id":"2","status":204}]}'),
      () => ScriptedTm1.json(503, '{"error":{"code":"1","message":"busy"}}'),
    );
    const batch = tm1.session().batch();
    const calls = Array.from({ length: 4 }, (_, i) => batch.session.execute(Tm1Request.delete(ODataPath.of("Cubes").key(`c${i}`))));
    await batch.run(2);
    expect(await calls[0]).toBeUndefined();
    expect(await calls[1]).toBeUndefined();
    expect(await failure(calls[2]!)).toBeInstanceOf(Tm1ServerException);
    expect(await failure(calls[3]!)).toBeInstanceOf(Tm1ServerException);
  });

  it("fails an entry whose id is missing from the batch response", async () => {
    const tm1 = new ScriptedTm1().on(BATCH, () => ScriptedTm1.json(200, '{"responses":[{"id":"1","status":204}]}'));
    const batch = tm1.session().batch();
    const first = batch.session.execute(Tm1Request.delete(ODataPath.of("Cubes").key("a")));
    const missing = batch.session.execute(Tm1Request.delete(ODataPath.of("Cubes").key("b")));
    await batch.run();
    expect(await first).toBeUndefined();
    expect(await failure(missing)).toBeInstanceOf(Tm1ProtocolException);
  });

  it("refuses raw byte requests in a batch", async () => {
    const tm1 = new ScriptedTm1().on(BATCH, () => ScriptedTm1.json(200, '{"responses":[{"id":"1","status":204}]}'));
    const batch = tm1.session().batch();
    const deleted = batch.session.execute(Tm1Request.delete(ODataPath.of("Cubes").key("Old")));
    await expect(batch.session.execute(Tm1Request.bytes(ODataPath.of("Contents").key("Blobs").nav("Content")))).rejects.toThrow(/Raw bytes/);
    await expect(batch.session.execute(Tm1Request.put(ODataPath.of("Contents").key("Blobs").nav("Content"), new Uint8Array([1])))).rejects.toThrow(/Raw bytes/);
    expect(batch.size()).toBe(1);
    await batch.run();
    expect(await deleted).toBeUndefined();
  });

  it("cancels unsettled entries when the batch run is cancelled", async () => {
    let seen = 0;
    const chunk2 = new Pending();
    const tm1 = new ScriptedTm1().on(BATCH, (req) => {
      seen++;
      if (seen === 1) return ScriptedTm1.json(200, '{"responses":[{"id":"1","status":204}]}');
      return chunk2.reply(req);
    });
    const batch = tm1.session().batch();
    const first = batch.session.execute(Tm1Request.delete(ODataPath.of("Cubes").key("c1")));
    const second = batch.session.execute(Tm1Request.delete(ODataPath.of("Cubes").key("c2")));
    const third = batch.session.execute(Tm1Request.delete(ODataPath.of("Cubes").key("c3")));
    const cancel = new AbortController();
    const running = batch.run(1, { signal: cancel.signal });
    await eventually(() => seen === 2, "for chunk 2 to start");
    cancel.abort();
    expect(await failure(running)).toBe(cancel.signal.reason);
    expect(await first).toBeUndefined();
    expect(await failure(second)).toBe(cancel.signal.reason);
    expect(await failure(third)).toBe(cancel.signal.reason);
    expect(seen).toBe(2);
  });
});

/** The Java client's `Tm1SessionAsyncTest`: `Prefer: respond-async`, polling the monitor, and
 * deleting it on cancel. */
describe("Tm1Session async", () => {
  const RUN = "POST Processes('p')/tm1.ExecuteWithReturn";
  const MONITOR = "GET _async('a1')";
  const REQUEST = Tm1Request.post(ODataPath.of("Processes").key("p").action("tm1.ExecuteWithReturn"), null, Json) as Tm1Request<{
    ProcessExecuteStatusCode: string;
  }>;
  const accepted = () => ScriptedTm1.bytes(202, new Uint8Array(), "text/plain", { location: "../_async('a1')" });
  const done = (statusLine: string, body: string) =>
    ScriptedTm1.bytes(
      200,
      new TextEncoder().encode(`HTTP/1.1 ${statusLine}\r\nContent-Type: application/json\r\nOData-Version: 4.0\r\n\r\n${body}`),
      "application/http",
    );

  it("polls the monitor until the result is there", async () => {
    const tm1 = new ScriptedTm1().on(RUN, accepted).onEach(
      MONITOR,
      () => ScriptedTm1.status(202),
      () => ScriptedTm1.status(202),
      () => done("201 Created", '{"ProcessExecuteStatusCode":"CompletedSuccessfully"}'),
    );
    const result = await tm1.session().withAsync(10).execute(REQUEST);
    expect(result.ProcessExecuteStatusCode).toBe("CompletedSuccessfully");
    expect(tm1.requests(RUN)).toHaveLength(1);
    expect(tm1.requests(RUN)[0]!.header("Prefer")).toBe("respond-async");
    expect(tm1.requests(MONITOR)).toHaveLength(3);
    expect(tm1.requests("DELETE _async('a1')"), "not deleted once done").toHaveLength(0);
  });

  it("raises the error the work ended with", async () => {
    const tm1 = new ScriptedTm1()
      .on(RUN, accepted)
      .on(MONITOR, () => done("500 Internal Server Error", '{"error":{"code":"174","message":"TM1UserException: Cancel"}}'));
    const e = await failure(tm1.session().withAsync(10).execute(REQUEST));
    expect(e).toBeInstanceOf(Tm1ServerException);
    expect((e as Error).message).toContain("Cancel");
    expect(tm1.requests("DELETE _async('a1')"), "a failure isn't a cancel").toHaveLength(0);
  });

  it("reads an answer TM1 gave at once", async () => {
    const tm1 = new ScriptedTm1().on(RUN, () => ScriptedTm1.json(201, '{"ProcessExecuteStatusCode":"Aborted"}'));
    const result = await tm1.session().withAsync(10).execute(REQUEST);
    expect(result.ProcessExecuteStatusCode).toBe("Aborted");
    expect(tm1.requests(RUN), "sent once").toHaveLength(1);
  });

  it("reads a result bigger than the codec's buffer limit", async () => {
    // The Java client's codecs refused to buffer more than 256 KB; nothing here has such a limit
    const big = "x".repeat(300_000);
    const tm1 = new ScriptedTm1().on(RUN, accepted).on(MONITOR, () => done("200 OK", `{"Text":"${big}"}`));
    const result = await tm1
      .session()
      .withAsync(10)
      .execute(REQUEST as Tm1Request<unknown>);
    expect((result as { Text: string }).Text).toHaveLength(300_000);
  });

  it("reads a big collection TM1 gave at once", async () => {
    const big = "x".repeat(300_000);
    const tm1 = new ScriptedTm1().on("GET Cubes", () => ScriptedTm1.json(200, `{"value":[{"Name":"${big}"}]}`));
    const cubes = await tm1
      .session()
      .withAsync(10)
      .stream(Tm1Request.list<{ Name: string }>(ODataPath.of("Cubes"), ODataQuery.none()))
      .toArray();
    expect(cubes).toHaveLength(1);
    expect(cubes[0]!.Name).toHaveLength(300_000);
  });

  it("follows a next link in a result", async () => {
    const tm1 = new ScriptedTm1()
      .on("GET Cubes", () => ScriptedTm1.json(200, '{"value":[{"Name":"a"}],"@odata.nextLink":"Cubes?$skiptoken=2"}'))
      .on("GET Cubes?$skiptoken=2", () => ScriptedTm1.json(200, '{"value":[{"Name":"b"}]}'));
    const names = await tm1
      .session()
      .withAsync(10)
      .stream(Tm1Request.list<{ Name: string }>(ODataPath.of("Cubes"), ODataQuery.none()))
      .map((cube) => cube.Name)
      .toArray();
    expect(names).toEqual(["a", "b"]);
    expect(tm1.requests("GET Cubes")[0]!.header("Prefer")).toBe("respond-async");
    expect(tm1.requests("GET Cubes?$skiptoken=2")[0]!.header("Prefer"), "the pages after it are ordinary requests").toBeUndefined();
  });

  it("reads a big error body", async () => {
    const big = "x".repeat(300_000);
    const tm1 = new ScriptedTm1().on(RUN, () => ScriptedTm1.json(500, `{"error":{"code":"174","message":"${big}"}}`));
    const e = await failure(tm1.session().execute(REQUEST));
    expect(e).toBeInstanceOf(Tm1ServerException);
    expect((e as Tm1ServerException).error!.message).toHaveLength(300_000);
  });

  it("reads a big result and a big error body with Node's fetch", async () => {
    // A real server, so the bodies come through fetchTransport, the default, in several chunks
    const big = "x".repeat(300_000);
    const server = createServer((request, response) => {
      request.resume();
      const path = request.url ?? "";
      if (path.includes("ActiveSession?"))
        response.writeHead(200, { "Content-Type": "application/json", "Set-Cookie": "TM1SessionId=c1; Path=/api/; HttpOnly" }).end('{"ID":1}');
      else if (path.includes("tm1.ExecuteWithReturn")) response.writeHead(202, { Location: "../_async('a1')" }).end();
      else if (path.includes("_async"))
        response.writeHead(200, { "Content-Type": "application/http" }).end(`HTTP/1.1 200 OK\r\nContent-Type: application/json\r\n\r\n{"Text":"${big}"}`);
      else if (path.includes("Broken")) response.writeHead(500, { "Content-Type": "application/json" }).end(`{"error":{"code":"174","message":"${big}"}}`);
      else response.writeHead(204).end();
    });
    await new Promise<void>((resolve) => server.listen(0, "127.0.0.1", resolve));
    try {
      const root = `http://127.0.0.1:${(server.address() as AddressInfo).port}/api/v1/`;
      const session = Tm1Session.builder().baseUrl(root).basicAuth("admin", "").build();
      const result = await session.withAsync(10).execute(REQUEST as Tm1Request<unknown>);
      expect((result as { Text: string }).Text).toHaveLength(300_000);
      const e = await failure(session.execute(Tm1Request.get(ODataPath.of("Broken"), ODataQuery.none())));
      expect(e).toBeInstanceOf(Tm1ServerException);
      expect((e as Tm1ServerException).error!.message).toHaveLength(300_000);
      await session.close();
    } finally {
      await new Promise((resolve) => server.close(resolve));
    }
  });

  it("deletes the monitor when cancelled", async () => {
    const tm1 = new ScriptedTm1()
      .on(RUN, accepted)
      .on(MONITOR, () => ScriptedTm1.status(202))
      .on("DELETE _async('a1')", () => ScriptedTm1.status(204));
    const cancel = new AbortController();
    const running = tm1.session().withAsync(10).execute(REQUEST, { signal: cancel.signal });
    await eventually(() => tm1.requests(MONITOR).length >= 2, "for the polls");
    cancel.abort();
    await expect(running).rejects.toBeDefined();
    await eventually(() => tm1.requests("DELETE _async('a1')").length === 1, "for the delete");
    await new Promise((r) => setTimeout(r, 50));
    expect(tm1.requests("DELETE _async('a1')")).toHaveLength(1);
    expect(tm1.requests("DELETE _async('a1')")[0]!.cookie, "within the session").toBe("c1");
  });

  it("unwraps an application/http message", async () => {
    const result = await asyncResult(new TextEncoder().encode("HTTP/1.1 201 Created\r\nContent-Length: 2\r\n\r\n{}"));
    expect(result.status).toBe(201);
    expect(new TextDecoder().decode(result.body)).toBe("{}");
    await expect(asyncResult(new TextEncoder().encode("garbage"))).rejects.toBeInstanceOf(Tm1ProtocolException);
  });

  it("decompresses a gzipped inner body", async () => {
    const head = new TextEncoder().encode("HTTP/1.1 200 OK\r\nContent-Encoding: gzip\r\nContent-Type: application/json\r\n\r\n");
    const zipped = gzipSync('{"Name":"tm1"}');
    const message = new Uint8Array(head.length + zipped.length);
    message.set(head);
    message.set(zipped, head.length);
    expect(new TextDecoder().decode((await asyncResult(message)).body)).toBe('{"Name":"tm1"}');
  });

  const doneV12 = (asyncResultHeader: string, body?: string) =>
    body === undefined
      ? { status: 200, headers: { asyncresult: asyncResultHeader }, body: new Uint8Array() }
      : ScriptedTm1.bytes(200, new TextEncoder().encode(body), "application/json; charset=utf-8", { asyncresult: asyncResultHeader });

  it("reads TM1 12 Asyncresult header and deletes monitor", async () => {
    const tm1 = new ScriptedTm1()
      .on(RUN, accepted)
      .onEach(
        MONITOR,
        () => ScriptedTm1.status(202),
        () => doneV12(" 201 ", '{"ProcessExecuteStatusCode":"CompletedSuccessfully"}'),
      )
      .on("DELETE _async('a1')", () => ScriptedTm1.status(204));
    const result = await tm1.session().withAsync(10).execute(REQUEST);
    expect(result.ProcessExecuteStatusCode).toBe("CompletedSuccessfully");
    expect(tm1.requests(MONITOR)).toHaveLength(2);
    expect(tm1.requests("DELETE _async('a1')")).toHaveLength(1);
  });

  it("reads TM1 12 async no content result", async () => {
    const runNoContent = Tm1Request.post(ODataPath.of("Processes").key("p").action("tm1.Execute"), null);
    const tm1 = new ScriptedTm1()
      .on("POST Processes('p')/tm1.Execute", accepted)
      .on(MONITOR, () => doneV12("204"))
      .on("DELETE _async('a1')", () => ScriptedTm1.status(204));
    expect(await tm1.session().withAsync(10).execute(runNoContent)).toBeUndefined();
    expect(tm1.requests("DELETE _async('a1')")).toHaveLength(1);
  });

  it("raises TM1 12 async error from Asyncresult header", async () => {
    const tm1 = new ScriptedTm1()
      .on(RUN, accepted)
      .on(MONITOR, () => doneV12("400", '{"error":{"code":"501","message":"Bad MDX"}}'))
      .on("DELETE _async('a1')", () => ScriptedTm1.status(204));
    const e = await failure(tm1.session().withAsync(10).execute(REQUEST));
    expect(e).toBeInstanceOf(Tm1BadRequestException);
    const bad = e as Tm1BadRequestException;
    expect(bad.error?.code).toBe("501");
    expect(bad.error?.message).toBe("Bad MDX");
    expect(tm1.requests("DELETE _async('a1')")).toHaveLength(1);
  });

  it("ignores cleanup failure after reading TM1 12 async result", async () => {
    const tm1 = new ScriptedTm1()
      .on(RUN, accepted)
      .on(MONITOR, () => doneV12("201", '{"ProcessExecuteStatusCode":"CompletedSuccessfully"}'))
      .onEach(
        "DELETE _async('a1')",
        () => ScriptedTm1.status(500),
        () => {
          throw Object.assign(new Error("connection reset"), { code: "ECONNRESET" });
        },
      );
    const session = tm1.session().withAsync(10);
    expect((await session.execute(REQUEST)).ProcessExecuteStatusCode).toBe("CompletedSuccessfully");
    expect((await session.execute(REQUEST)).ProcessExecuteStatusCode).toBe("CompletedSuccessfully");
    expect(tm1.requests("DELETE _async('a1')")).toHaveLength(2);
  });

  it("rejects invalid Asyncresult header", async () => {
    for (const bad of ["", "   ", "not-a-status", "+200", "-200", "99", "600", "0200", "99999999999999999999"]) {
      const tm1 = new ScriptedTm1().on(RUN, accepted).on(MONITOR, () => doneV12(bad, "{}"));
      const e = await failure(tm1.session().withAsync(10).execute(REQUEST));
      expect(e, `bad Asyncresult '${bad}'`).toBeInstanceOf(Tm1ProtocolException);
      expect(tm1.requests("DELETE _async('a1')")).toHaveLength(0);
    }
  });

  it("sends Prefer wait and handles immediate or deferred completion", async () => {
    const acceptedWithApplied = (applied: string) =>
      ScriptedTm1.bytes(202, new Uint8Array(), "text/plain", { location: "../_async('a1')", "preference-applied": applied });
    const tm1 = new ScriptedTm1()
      .onEach(
        RUN,
        () => ScriptedTm1.json(201, '{"ProcessExecuteStatusCode":"CompletedSuccessfully"}'),
        () => ScriptedTm1.json(201, '{"ProcessExecuteStatusCode":"CompletedSuccessfully"}'),
        () => acceptedWithApplied("respond-async, wait=2"),
        () => acceptedWithApplied("respond-async"),
      )
      .onEach(
        MONITOR,
        () => doneV12("201", '{"ProcessExecuteStatusCode":"CompletedSuccessfully"}'),
        () => done("201 Created", '{"ProcessExecuteStatusCode":"CompletedSuccessfully"}'),
      )
      .on("DELETE _async('a1')", () => ScriptedTm1.status(204));

    const base = tm1.session();
    expect(() => base.withAsync(0, 1000)).toThrow(RangeError);
    expect(() => base.withAsync(10, -1000)).toThrow(RangeError);
    expect(() => base.withAsync(10, 500)).toThrow(RangeError);
    expect(() => base.withAsync(10, 1500)).toThrow(RangeError);
    expect(() => base.withAsync(10, Number.NaN)).toThrow(RangeError);
    expect(() => base.withAsync(10, Number.POSITIVE_INFINITY)).toThrow(RangeError);
    expect(() => base.withAsync(10, 1e24)).toThrow(RangeError);

    const zeroWait = base.withAsync(10, -0);
    expect(Object.is(zeroWait.asyncWait(), 0)).toBe(true);
    expect(zeroWait.withSandbox("sb").asyncWait()).toBe(0);
    expect(zeroWait.withSandbox("sb").withoutSandbox().asyncWait()).toBe(0);
    expect(zeroWait.withChangeSet("cs1").asyncWait()).toBe(0);
    expect(zeroWait.withChangeSet("cs1").withoutChangeSet().asyncWait()).toBe(0);
    expect(zeroWait.batch().session.asyncWait()).toBeUndefined();
    expect(zeroWait.withAsync(10).asyncWait()).toBeUndefined();
    expect(zeroWait.withoutAsync().asyncWait()).toBeUndefined();

    const waited = Tm1Client.of(base).withAsync(10, 2000).session;
    expect(waited.asyncWait()).toBe(2000);

    // wait=0 on the wire
    expect((await zeroWait.execute(REQUEST)).ProcessExecuteStatusCode).toBe("CompletedSuccessfully");
    // Immediate completion within wait: zero polls
    expect((await waited.execute(REQUEST)).ProcessExecuteStatusCode).toBe("CompletedSuccessfully");
    // Deferred completion on TM1 12 (Preference-Applied includes wait=2)
    expect((await waited.execute(REQUEST)).ProcessExecuteStatusCode).toBe("CompletedSuccessfully");
    // Graceful degradation on TM1 11 (Preference-Applied omits wait=)
    expect((await waited.execute(REQUEST)).ProcessExecuteStatusCode).toBe("CompletedSuccessfully");

    expect(tm1.requests(RUN).map((r) => r.header("Prefer"))).toEqual([
      "respond-async, wait=0",
      "respond-async, wait=2",
      "respond-async, wait=2",
      "respond-async, wait=2",
    ]);
    expect(tm1.requests(MONITOR)).toHaveLength(2);
    expect(tm1.requests("DELETE _async('a1')")).toHaveLength(1);
  });

  it("streams TM1 12 async collection with wait and follows next link", async () => {
    const tm1 = new ScriptedTm1()
      .on("GET Cubes", () =>
        ScriptedTm1.bytes(202, new Uint8Array(), "text/plain", { location: "_async('a1')", "preference-applied": "respond-async, wait=2" }),
      )
      .on(MONITOR, () => doneV12("200", '{"value":[{"Name":"a"}],"@odata.nextLink":"Cubes?$skiptoken=2"}'))
      .on("DELETE _async('a1')", () => ScriptedTm1.status(204))
      .on("GET Cubes?$skiptoken=2", () => ScriptedTm1.json(200, '{"value":[{"Name":"b"}]}'));

    const names = await tm1
      .session()
      .withAsync(10, 2000)
      .stream(Tm1Request.list<{ Name: string }>(ODataPath.of("Cubes"), ODataQuery.none()))
      .map((cube) => cube.Name)
      .toArray();

    expect(names).toEqual(["a", "b"]);
    expect(tm1.requests("GET Cubes")[0]!.header("Prefer")).toBe("respond-async, wait=2");
    expect(tm1.requests("GET Cubes?$skiptoken=2")[0]!.header("Prefer")).toBeUndefined();
    expect(tm1.requests("DELETE _async('a1')")).toHaveLength(1);
  });

  it("merges Prefer header and respects application/http Content-Type", async () => {
    const message = new TextEncoder().encode(
      'HTTP/1.1 201 Created\r\nContent-Type: application/json\r\n\r\n{"ProcessExecuteStatusCode":"CompletedSuccessfully"}',
    );
    const tm1 = new ScriptedTm1()
      .on(RUN, accepted)
      .on(MONITOR, () => ScriptedTm1.bytes(200, message, "application/http; msgtype=response", { asyncresult: "201" }));

    const withExisting = REQUEST.withHeader("prefer", "odata.maxpagesize=50, wait=9");
    const result = await tm1.session().withAsync(10, 2000).execute(withExisting);
    expect(result.ProcessExecuteStatusCode).toBe("CompletedSuccessfully");
    expect(tm1.requests(RUN)[0]!.header("Prefer")).toBe("odata.maxpagesize=50, respond-async, wait=2");
    expect(tm1.requests("DELETE _async('a1')"), "application/http monitor is not deleted").toHaveLength(0);
  });
});

/** The Java client's `Tm1SessionCapabilitiesTest`: the version and `$metadata`, through the session. */
describe("Tm1Session capabilities", () => {
  const VERSION = "GET Server?$select=ProductVersion";
  const METADATA = "GET $metadata";
  const scripted = (): ScriptedTm1 =>
    new ScriptedTm1()
      .on(VERSION, () => ScriptedTm1.json(200, '{"ProductVersion":"11.8.03500.6"}'))
      .on(METADATA, () => ScriptedTm1.xml(SNAPSHOT))
      .on("GET Cubes('Sales')/tm1.DimensionsStorageOrder()", () => ScriptedTm1.json(200, "{}"));

  it("reads the version once inside the session", async () => {
    const tm1 = scripted();
    const session = tm1.session();
    expect((await session.version()).equals(Tm1Version.parse("11.8.03500.6"))).toBe(true);
    await session.version();
    expect(tm1.requests(VERSION)).toHaveLength(1);
    expect(tm1.requests(VERSION)[0]!.cookie, "never an anonymous read").toBeDefined();
  });

  it("knows what its server does beyond its metadata", async () => {
    const tm1 = scripted();
    expect((await tm1.session().capabilities()).facts).toEqual(Tm1SupportFacts.ALL);
  });

  it("fetches $metadata once per server version for every session with the same settings", async () => {
    const tm1 = scripted();
    const settings = tm1.builder().basicAuth("admin", "apple");
    const first = settings.build();
    const second = settings.build();
    const c = await first.capabilities();
    expect(c.schemaVersion).toBe("11.8.35");
    expect(c.productVersion!.equals(Tm1Version.parse("11.8.03500.6"))).toBe(true);
    expect(await second.capabilities()).toBe(c);
    expect(tm1.requests(METADATA)).toHaveLength(1);
    expect(tm1.requests(METADATA)[0]!.header("Accept")).toBe("application/xml");
  });

  it("sends a request whose requirement the server meets", async () => {
    const order = Tm1Request.get(ODataPath.of("Cubes").key("Sales").function("tm1.DimensionsStorageOrder", {}), ODataQuery.none()).requires(
      Tm1Capability.boundOperation("tm1.Cube", "tm1.DimensionsStorageOrder").since("11.4.0"),
    );
    const tm1 = scripted();
    await tm1.session().execute(order);
    expect(tm1.requests("GET Cubes('Sales')/tm1.DimensionsStorageOrder()")).toHaveLength(1);
  });

  it("refuses a request the server can't serve without sending it", async () => {
    const bananas = Tm1Request.list(ODataPath.of("Bananas"), ODataQuery.none()).requires(Tm1Capability.entitySet("Bananas").since("99.0"));
    const tm1 = scripted();
    const e = await failure(tm1.session().stream(bananas).toArray());
    expect(e).toBeInstanceOf(Tm1UnsupportedOperationException);
    const u = e as Tm1UnsupportedOperationException;
    expect(u.missing).toBe("entity set Bananas");
    expect(u.message).toContain("added in schema 99.0");
    expect(u.message).toContain("reports schema 11.8.35");
    expect(tm1.requests("GET Bananas")).toHaveLength(0);
  });

  it("refuses a request the server can't serve in a batch and still sends the rest", async () => {
    const tm1 = scripted().on("POST $batch", () => ScriptedTm1.json(200, '{"responses":[{"id":"2","status":200,"body":{}}]}'));
    const batch = tm1.session().batch();
    const bananas = batch.session
      .stream(Tm1Request.list(ODataPath.of("Bananas"), ODataQuery.none()).requires(Tm1Capability.entitySet("Bananas").since("99.0")))
      .toArray();
    const server = batch.session.execute(Tm1Request.get(ODataPath.of("Server"), ODataQuery.none(), Json));

    await batch.run();
    expect(await Promise.race([failure(bananas), settle().then(() => "still waiting")])).toBeInstanceOf(Tm1UnsupportedOperationException);
    expect(await server).toEqual({});
    const sent = tm1.requests("POST $batch");
    expect(sent).toHaveLength(1);
    expect(sent[0]!.text).toContain("Server");
    expect(sent[0]!.text).not.toContain("Bananas");
  });

  const CHECK_FEEDERS = "POST Cubes('Sales')/tm1.CheckFeeders";
  /** A server whose CheckFeeders has no Selection, as before schema 11.8.32. */
  const withoutSelection = (tm1: ScriptedTm1): ScriptedTm1 => {
    const metadata = SNAPSHOT.replace(/(<Action Name="CheckFeeders"[\s\S]*?)<Parameter Name="Selection"[\s\S]*?<\/Parameter>/, "$1");
    expect(metadata).not.toBe(SNAPSHOT);
    return tm1.on(METADATA, () => ScriptedTm1.xml(metadata));
  };
  const checkFeeders = (selection: unknown): Tm1Request<unknown> =>
    Tm1Request.postList(ODataPath.of("Cubes").key("Sales").action("tm1.CheckFeeders"), {
      "Tuple@odata.bind": ["Dimensions('Region')/Hierarchies('Region')/Elements('Total')"],
      Selection: selection,
    })
      .requires(Tm1Operations.CubeCheckFeeders)
      .withParameterDefault("Selection", "Unfed");

  it("knows the parameters a caller passes for each kind of operation", () => {
    const c = Tm1Capabilities.parse(SNAPSHOT);
    const checkFeeders = Tm1Operations.CubeCheckFeeders.capability();
    expect(c.supportsParameter(checkFeeders, "Selection")).toBe(true);
    expect(c.supportsParameter(checkFeeders, "Cube"), "the binding parameter isn't one a caller passes").toBe(false);
    // The import Update and the actions Cellset/Update and Cube/Update share a name: only the
    // import's own parameters count
    expect(c.supportsParameter(Tm1Capability.unboundOperation("Update"), "Cells")).toBe(true);
    expect(c.supportsParameter(Tm1Capability.unboundOperation("Update"), "BeginOrdinal")).toBe(false);
  });

  it("checks feeders with Unfed on a server without Selection and refuses the rest", async () => {
    const tm1 = withoutSelection(scripted()).on(CHECK_FEEDERS, () => ScriptedTm1.json(200, '{"value":[]}'));
    const cubes = new CubeService(tm1.session());
    await cubes.checkFeeders("Sales", { Region: "Total" }, CheckFeedersSelection.Unfed).toArray();
    const sent = tm1.requests(CHECK_FEEDERS)[0]!.text;
    expect(sent).toContain("Tuple@odata.bind");
    expect(sent).not.toContain("Selection");
    expect(await failure(cubes.checkFeeders("Sales", { Region: "Total" }, CheckFeedersSelection.Both).toArray())).toBeInstanceOf(
      Tm1UnsupportedOperationException,
    );
    expect(tm1.requests(CHECK_FEEDERS)).toHaveLength(1);
  });

  it("refuses a bound parameter the server doesn't define whatever the body is built as", async () => {
    // A server whose CheckFeeders has no Tuple either: a binding is refused, default or not, and the
    // body is checked as written, here a class instance rather than a plain object
    const metadata = SNAPSHOT.replace(/(<Action Name="CheckFeeders"[\s\S]*?)<Parameter Name="Tuple"[\s\S]*?<\/Parameter>/, "$1");
    expect(metadata).not.toBe(SNAPSHOT);
    const tm1 = scripted().on(METADATA, () => ScriptedTm1.xml(metadata));
    class TupleOnly {
      readonly "Tuple@odata.bind" = ["Dimensions('Region')/Hierarchies('Region')/Elements('Total')"];
    }
    const request = Tm1Request.postList(ODataPath.of("Cubes").key("Sales").action("tm1.CheckFeeders"), new TupleOnly())
      .requires(Tm1Operations.CubeCheckFeeders)
      .withParameterDefault("Tuple", "x");
    const e = await failure(tm1.session().stream(request).toArray());
    expect(e).toBeInstanceOf(Tm1UnsupportedOperationException);
    expect((e as Tm1UnsupportedOperationException).missing).toBe("parameter Tuple of Cube.CheckFeeders");
    expect(tm1.requests(CHECK_FEEDERS)).toHaveLength(0);
  });

  it("checks the body as it was queued in a batch", async () => {
    const tm1 = withoutSelection(scripted()).on("POST $batch", () => ScriptedTm1.json(200, '{"responses":[]}'));
    const body: Record<string, unknown> = { "Tuple@odata.bind": ["Dimensions('Region')/Hierarchies('Region')/Elements('Total')"], Selection: "Both" };
    const batch = tm1.session().batch();
    const both = batch.session
      .stream(Tm1Request.postList(ODataPath.of("Cubes").key("Sales").action("tm1.CheckFeeders"), body).requires(Tm1Operations.CubeCheckFeeders))
      .toArray();
    // A change after queueing isn't sent, so it isn't what's checked either
    delete body["Selection"];
    await batch.run();
    expect(await Promise.race([failure(both), settle().then(() => "still waiting")])).toBeInstanceOf(Tm1UnsupportedOperationException);
  });

  it("checks no parameters once a requirement replaces the operation", async () => {
    const tm1 = withoutSelection(scripted()).on(CHECK_FEEDERS, () => ScriptedTm1.json(400, '{"error":{"code":"278","message":"Invalid parameter"}}'));
    const request = checkFeeders("Both").requires(Tm1Capability.boundOperation("tm1.Cube", "tm1.CheckFeeders"));
    expect(request.operation()).toBeUndefined();
    expect(await failure(tm1.session().stream(request).toArray())).toBeInstanceOf(Tm1BadRequestException);
  });

  it("checks function parameters in direct calls and batches", async () => {
    const startPath = ODataPath.functionImport("TailTransactionLog", new Map([["StartTime", new ODataLiterals.Raw("2026-01-02T03:04:05Z")]]));
    const withStart = "GET " + startPath.toString();
    const unsupported = Tm1Request.get(startPath, ODataQuery.none(), Json).requires(Tm1Operations.TailTransactionLog);
    const bare = Tm1Request.get(ODataPath.functionImport("TailTransactionLog"), ODataQuery.none(), Json).requires(Tm1Operations.TailTransactionLog);

    const tm1 = scripted()
      .on("POST $batch", () => ScriptedTm1.json(200, '{"responses":[{"id":"1","status":200,"body":{}},{"id":"2","status":200,"body":{}}]}'))
      .on(withStart, () => ScriptedTm1.json(200, "{}"));
    const e = await failure(tm1.session().execute(unsupported));
    expect(e).toBeInstanceOf(Tm1UnsupportedOperationException);
    expect((e as Tm1UnsupportedOperationException).missing).toBe("parameter StartTime of operation TailTransactionLog");
    expect(tm1.requests(withStart)).toHaveLength(0);

    const batch = tm1.session().batch();
    const refused = batch.session.execute(unsupported);
    const sent = batch.session.execute(bare);
    await batch.run();
    expect(await Promise.race([failure(refused), settle().then(() => "still waiting")])).toBeInstanceOf(Tm1UnsupportedOperationException);
    expect(await sent).toEqual({});
    const batches = tm1.requests("POST $batch");
    expect(batches).toHaveLength(1);
    expect(batches[0]!.text).toContain("TailTransactionLog()");
    expect(batches[0]!.text).not.toContain("StartTime");

    const unchecked = tm1.session((b) => b.checkCapabilities(false));
    expect(await unchecked.execute(unsupported)).toEqual({});
    expect(tm1.requests(withStart)).toHaveLength(1);
  });

  it("checks function parameters with quoted values and trailing segments", async () => {
    const trailingPath = ODataPath.functionImport(
      "TailTransactionLog",
      new Map<string, unknown>([
        ["Label", new ODataLiterals.Raw("'a,b=c''d'")],
        ["StartTime", new ODataLiterals.Raw("2026-01-02T03:04:05Z")],
      ]),
    ).nav("Entries");
    const quotedPath = ODataPath.functionImport("TailTransactionLog", new Map([["Label", new ODataLiterals.Raw("'StartTime=1'")]])).nav("Entries");
    const quotedOnlyKey = "GET " + quotedPath.toString();
    const tm1 = scripted().on(quotedOnlyKey, () => ScriptedTm1.json(200, "{}"));
    const withTrailing = Tm1Request.get(trailingPath, ODataQuery.none(), Json).requires(Tm1Operations.TailTransactionLog);
    const e = await failure(tm1.session().execute(withTrailing));
    expect(e).toBeInstanceOf(Tm1UnsupportedOperationException);
    expect((e as Tm1UnsupportedOperationException).missing).toBe("parameter StartTime of operation TailTransactionLog");

    const quotedOnly = Tm1Request.get(quotedPath, ODataQuery.none(), Json).requires(Tm1Operations.TailTransactionLog);
    expect(await tm1.session().execute(quotedOnly)).toEqual({});
    expect(tm1.requests(quotedOnlyKey)).toHaveLength(1);
  });

  it("sends every parameter the server defines", async () => {
    const tm1 = scripted().on(CHECK_FEEDERS, () => ScriptedTm1.json(200, '{"value":[]}'));
    await tm1.session().stream(checkFeeders("Both")).toArray();
    expect(tm1.requests(CHECK_FEEDERS)[0]!.text).toContain('"Selection":"Both"');
  });

  it("refuses a parameter the server doesn't define without sending it", async () => {
    const tm1 = withoutSelection(scripted());
    const e = await failure(tm1.session().stream(checkFeeders("Both")).toArray());
    expect(e).toBeInstanceOf(Tm1UnsupportedOperationException);
    expect((e as Tm1UnsupportedOperationException).missing).toBe("parameter Selection of Cube.CheckFeeders");
    expect((e as Tm1UnsupportedOperationException).message).toContain("reports schema 11.8.35");
    expect(tm1.requests(CHECK_FEEDERS)).toHaveLength(0);
  });

  it("leaves out a parameter the server doesn't define when its value is what leaving it out means", async () => {
    const tm1 = withoutSelection(scripted()).on(CHECK_FEEDERS, () => ScriptedTm1.json(200, '{"value":[]}'));
    await tm1.session().stream(checkFeeders("Unfed")).toArray();
    const sent = tm1.requests(CHECK_FEEDERS)[0]!.text;
    expect(sent).toContain("Tuple@odata.bind");
    expect(sent).not.toContain("Selection");
  });

  it("compares a default as JSON whatever its type or key order", async () => {
    const tm1 = withoutSelection(scripted()).on(CHECK_FEEDERS, () => ScriptedTm1.json(200, '{"value":[]}'));
    await tm1.session().stream(checkFeeders(5).withParameterDefault("Selection", 5)).toArray();
    await tm1
      .session()
      .stream(checkFeeders({ B: 2, A: 1 }).withParameterDefault("Selection", { A: 1, B: 2 }))
      .toArray();
    const sent = tm1.requests(CHECK_FEEDERS);
    expect(sent).toHaveLength(2);
    for (const s of sent) {
      expect(s.text).toContain("Tuple@odata.bind");
      expect(s.text).not.toContain("Selection");
    }
  });

  it("leaves out a parameter in a batch too", async () => {
    const tm1 = withoutSelection(scripted()).on("POST $batch", () =>
      ScriptedTm1.json(200, '{"responses":[{"id":"1","status":200,"body":{"value":[]}},{"id":"2","status":200,"body":{"value":[]}}]}'),
    );
    const batch = tm1.session().batch();
    const unfed = batch.session.stream(checkFeeders("Unfed")).toArray();
    const both = batch.session.stream(checkFeeders("Both")).toArray();
    await batch.run();
    expect(await unfed).toEqual([]);
    expect(await Promise.race([failure(both), settle().then(() => "still waiting")])).toBeInstanceOf(Tm1UnsupportedOperationException);
    const sent = tm1.requests("POST $batch");
    expect(sent).toHaveLength(1);
    expect(sent[0]!.text).toContain("tm1.CheckFeeders");
    expect(sent[0]!.text).not.toContain("Selection");
  });

  it("fails the calls that need the capabilities when they can't be read, and sends the rest", async () => {
    const tm1 = scripted()
      .on(METADATA, () => ScriptedTm1.json(503, '{"error":{"code":"1","message":"busy"}}'))
      .on("POST $batch", () => ScriptedTm1.json(200, '{"responses":[{"id":"2","status":200,"body":{}}]}'));
    const batch = tm1.session().batch();
    const bananas = batch.session.execute(
      Tm1Request.get(ODataPath.of("Bananas"), ODataQuery.none(), Json).requires(Tm1Capability.entitySet("Bananas").since("99.0")),
    );
    const server = batch.session.execute(Tm1Request.get(ODataPath.of("Server"), ODataQuery.none(), Json));

    await batch.run();
    expect(await Promise.race([failure(bananas), settle().then(() => "still waiting")])).toBeInstanceOf(Tm1ServerException);
    expect(await server).toEqual({});
    expect(tm1.requests("POST $batch")[0]!.text).not.toContain("Bananas");
  });

  it("doesn't check in a batch what a session told not to check needs", async () => {
    const tm1 = scripted().on("POST $batch", () => ScriptedTm1.json(200, '{"responses":[{"id":"1","status":200,"body":{}}]}'));
    const batch = tm1.session((b) => b.checkCapabilities(false)).batch();
    const bananas = batch.session.execute(
      Tm1Request.get(ODataPath.of("Bananas"), ODataQuery.none(), Json).requires(Tm1Capability.entitySet("Bananas").since("99.0")),
    );
    await batch.run();
    expect(await bananas).toEqual({});
    expect(tm1.requests(METADATA)).toHaveLength(0);
  });

  it("doesn't check what a session told not to check needs", async () => {
    const bananas = Tm1Request.get(ODataPath.of("Bananas"), ODataQuery.none()).requires(Tm1Capability.entitySet("Bananas").since("99.0"));
    const tm1 = scripted().on("GET Bananas", () => ScriptedTm1.json(200, "{}"));
    await tm1.session((b) => b.checkCapabilities(false)).execute(bananas);
    expect(tm1.requests(METADATA)).toHaveLength(0);
  });

  it("reads the version again after logging in again", async () => {
    const tm1 = scripted().onEach(
      "GET Server",
      () => ScriptedTm1.status(401, "TM1SessionId=fresh; Path=/api/"),
      () => ScriptedTm1.json(200, "{}"),
    );
    const session = tm1.session();
    await session.version();
    await session.execute(Tm1Request.get(ODataPath.of("Server"), ODataQuery.none()));
    await session.version();
    expect(tm1.requests(VERSION)).toHaveLength(2);
  });

  it("reports $metadata that isn't CSDL", async () => {
    const tm1 = scripted().on(METADATA, () => ScriptedTm1.xml("<html>Not metadata</html>"));
    await expect(tm1.session().capabilities()).rejects.toBeInstanceOf(Tm1ProtocolException);
  });

  it("reports $metadata it can't model", async () => {
    // A bound operation with no binding parameter, which the model refuses
    const tm1 = scripted().on(METADATA, () =>
      ScriptedTm1.xml(
        '<edmx:Edmx Version="4.0" xmlns:edmx="http://docs.oasis-open.org/odata/ns/edmx"><edmx:DataServices>' +
          '<Schema Namespace="ibm.tm1.api.v1" xmlns="http://docs.oasis-open.org/odata/ns/edm"><Action Name="Reserve" IsBound="true"/></Schema>' +
          "</edmx:DataServices></edmx:Edmx>",
      ),
    );
    const e = await failure(tm1.session().capabilities());
    expect(e).toBeInstanceOf(Tm1ProtocolException);
    expect((e as Tm1ProtocolException).url).toBe(ROOT + "$metadata");
  });

  it("doesn't keep a failed read", async () => {
    const tm1 = scripted().onEach(
      VERSION,
      () => ScriptedTm1.json(503, '{"error":{"code":"1","message":"busy"}}'),
      () => ScriptedTm1.json(200, '{"ProductVersion":"11.8.03500.6"}'),
    );
    const session = tm1.session();
    await expect(session.version()).rejects.toBeInstanceOf(Tm1ServerException);
    expect((await session.version()).toString()).toBe("11.8.03500.6");
  });
});

/** The Java client's `ODataCollectionDecoderTest`, as far as it applies: TypeScript reads each page
 * whole, so what's left is what a page holds, and what isn't a collection. */
describe("Tm1Session reading collections", () => {
  const ELEMENTS = Tm1Request.list<{ Name: string; Type: string }>(ODataPath.of("Elements"), ODataQuery.none());
  const BODY = `{"@odata.context":"$metadata#Elements","@odata.count":3,"value":[
{"@odata.etag":"W/\\"1\\"","Name":"Q1","Type":"Numeric"},
{"Name":"Q'2 {x}","Type":"Numeric","Extra":{"nested":[1,[2,{"a":null}]]}},
{"Name":"Total","Type":"Consolidated"}],"@odata.nextLink":"Elements?$skiptoken=3"}`;
  const read = (body: string, status = 200): Promise<unknown[]> =>
    new ScriptedTm1()
      .on("GET Elements", () => ScriptedTm1.json(status, body))
      .session()
      .stream(Tm1Request.list(ODataPath.of("Elements"), ODataQuery.none()))
      .toArray();

  it("follows next links as given", async () => {
    const tm1 = new ScriptedTm1()
      .on("GET Elements", () => ScriptedTm1.json(200, BODY))
      .on("GET Elements?$skiptoken=3", () => ScriptedTm1.json(200, `{"value":[{"Name":"p2"}],"@odata.nextLink":"Elements?$skiptoken=4&x='a b'"}`))
      .on("GET Elements?$skiptoken=4&x='a b'", () => ScriptedTm1.json(200, '{"value":[{"Name":"p3"}]}'));
    const all = await tm1.session().stream(ELEMENTS).toArray();
    expect(all.map((e) => e.Name)).toEqual(["Q1", "Q'2 {x}", "Total", "p2", "p3"]);
    expect(all[0]!.Type).toBe("Numeric");
    expect(
      tm1
        .requests()
        .filter((r) => r.key.startsWith("GET Elements?"))
        .map((r) => r.key),
    ).toEqual(["GET Elements?$skiptoken=3", "GET Elements?$skiptoken=4&x='a b'"]);
  });

  it("asks for buffers only as items are taken", async () => {
    // Java's decoder reads a page buffer by buffer; here a page is read whole, so what's read no
    // faster than the items are taken is the pages
    const tm1 = new ScriptedTm1()
      .on("GET Elements", () => ScriptedTm1.json(200, BODY))
      .on("GET Elements?$skiptoken=3", () => ScriptedTm1.json(200, '{"value":[{"Name":"p2"}]}'));
    const session = tm1.session();

    expect((await session.stream(ELEMENTS).first())!.Name).toBe("Q1");
    let taken = 0;
    for await (const element of session.stream(ELEMENTS)) {
      expect(element.Name).toBeDefined();
      if (++taken === 3) break;
    }
    await settle();
    expect(tm1.requests("GET Elements"), "one request for each time it was iterated").toHaveLength(2);
    expect(tm1.requests("GET Elements?$skiptoken=3"), "no more than the items taken need").toHaveLength(0);
  });

  /** A real server whose `Elements` sends the start of a collection and then nothing more, and which
   * records when the connection carrying it has gone. */
  async function stalling(use: (root: string, state: { asked: number; released: number }) => Promise<void>): Promise<void> {
    const state = { asked: 0, released: 0 };
    const server = createServer((request, response) => {
      request.resume();
      const path = request.url ?? "";
      if (path.includes("ActiveSession?"))
        response.writeHead(200, { "Content-Type": "application/json", "Set-Cookie": "TM1SessionId=c1; Path=/api/; HttpOnly" }).end('{"ID":1}');
      else if (path.includes("Elements")) {
        state.asked++;
        response.on("close", () => {
          if (!response.writableEnded) state.released++;
        });
        response.writeHead(200, { "Content-Type": "application/json" });
        response.write(BODY.slice(0, BODY.indexOf("Total")));
      } else response.writeHead(204).end();
    });
    await new Promise<void>((resolve) => server.listen(0, "127.0.0.1", resolve));
    try {
      await use(`http://127.0.0.1:${(server.address() as AddressInfo).port}/api/v1/`, state);
    } finally {
      server.closeAllConnections();
      await new Promise((resolve) => server.close(resolve));
    }
  }

  it("releases buffers it hasn't read when cancelled", async () => {
    // What's held here isn't Java's pooled buffers but the response and its connection, which
    // Node's fetch gives up when aborted
    await stalling(async (root, state) => {
      const session = Tm1Session.builder().baseUrl(root).basicAuth("admin", "").build();
      const cancel = new AbortController();
      const reading = session.stream(ELEMENTS, { signal: cancel.signal }).toArray();
      await eventually(() => state.asked === 1, "for the request");
      await settle();
      cancel.abort();
      await expect(reading).rejects.toBeDefined();
      await eventually(() => state.released === 1, "for the response to be released");
      await session.close();
    });
  });

  it("releases a response it hasn't read when the request fails", async () => {
    await stalling(async (root, state) => {
      const session = Tm1Session.builder().baseUrl(root).basicAuth("admin", "").build();
      const e = await failure(session.stream(ELEMENTS.withTimeout(200)).toArray());
      expect(e).toBeInstanceOf(Tm1TransportException);
      expect((e as Tm1TransportException).phase).toBe("Response");
      await eventually(() => state.released === 1, "for the response to be released");
      await session.close();
    });
  });

  /** A real server whose `Elements` sends `parts` one after the other, each in a chunk of its own,
   * as the network may split a body: Node's fetch puts them together. A next link reads as empty. */
  async function splitting(use: (read: (...parts: Uint8Array[]) => Promise<unknown[]>) => Promise<void>): Promise<void> {
    let parts: Uint8Array[] = [];
    const server = createServer((request, response) => {
      request.resume();
      const path = request.url ?? "";
      if (path.includes("ActiveSession?"))
        response.writeHead(200, { "Content-Type": "application/json", "Set-Cookie": "TM1SessionId=c1; Path=/api/; HttpOnly" }).end('{"ID":1}');
      else if (path.includes("skiptoken")) response.writeHead(200, { "Content-Type": "application/json" }).end('{"value":[]}');
      else if (path.includes("Elements")) {
        response.writeHead(200, { "Content-Type": "application/json" });
        const send = async (): Promise<void> => {
          for (const part of parts) {
            response.write(part);
            await new Promise((resolve) => setImmediate(resolve));
          }
          response.end();
        };
        void send();
      } else response.writeHead(204).end();
    });
    await new Promise<void>((resolve) => server.listen(0, "127.0.0.1", resolve));
    const session = Tm1Session.builder()
      .baseUrl(`http://127.0.0.1:${(server.address() as AddressInfo).port}/api/v1/`)
      .basicAuth("admin", "")
      .build();
    try {
      await use((...p) => {
        parts = p;
        return session.stream(ELEMENTS).toArray();
      });
    } finally {
      await session.close();
      server.closeAllConnections();
      await new Promise((resolve) => server.close(resolve));
    }
  }

  /** `bytes` cut in two at `at`. */
  const cut = (bytes: Uint8Array, at: number): Uint8Array[] => [bytes.subarray(0, at), bytes.subarray(at)];

  it("gives the same result however the bytes are split", async () => {
    const bytes = new TextEncoder().encode(BODY);
    const expected = (JSON.parse(BODY) as { value: unknown[] }).value;
    await splitting(async (read) => {
      for (let at = 1; at < bytes.length; at++) expect(await read(...cut(bytes, at)), `split at ${at}`).toEqual(expected);
      const random = seeded(7);
      for (let i = 0; i < 200; i++) {
        const parts: Uint8Array[] = [];
        for (let from = 0; from < bytes.length;) {
          const to = Math.min(bytes.length, from + 1 + random(40));
          parts.push(bytes.subarray(from, to));
          from = to;
        }
        expect(await read(...parts)).toEqual(expected);
      }
    });
  });

  it("handles multibyte characters split across buffers", async () => {
    const bytes = new TextEncoder().encode('{"value":[{"Name":"Région 日本 😀","Type":"String"}]}');
    await splitting(async (read) => {
      for (let at = 1; at < bytes.length; at++) expect(await read(...cut(bytes, at)), `split at ${at}`).toEqual([{ Name: "Région 日本 😀", Type: "String" }]);
    });
  });

  it("reads bytes that aren't UTF-8 as the replacement character, however they are split", async () => {
    // As TM1's transaction log gives a password's hash, with "é" (two bytes) beside it. Java's test
    // goes on to its Utf8Repair, which mends a character cut between buffers; Node's fetch reads the
    // body whole before it's decoded, so there's none here
    const utf8 = new TextEncoder();
    const bytes = Uint8Array.from([...utf8.encode('{"value":[{"Name":"é'), 0xe0, 0xec, 0x72, 0xff, 0xff, ...utf8.encode('","Type":"é"}]}')]);
    const replacement = String.fromCharCode(0xfffd);
    await splitting(async (read) => {
      for (let at = 1; at < bytes.length; at++) {
        expect(await read(...cut(bytes, at)), `split at ${at}`).toEqual([{ Name: "é" + replacement.repeat(2) + "r" + replacement.repeat(2), Type: "é" }]);
      }
    });
  });

  it("decodes collections of primitives", async () => {
    // Nulls dropped, as Java's items(); its decode(), which shows them, is the decoder's own
    expect(await read('{"value":["a",null,"b"]}')).toEqual(["a", "b"]);
  });

  it("decodes an empty collection", async () => {
    expect(await read('{"@odata.context":"x","value":[]}')).toEqual([]);
  });

  it("fails on an error instead of a collection", async () => {
    const e = await failure(read('{"error":{"code":"278","message":"Boom"}}'));
    expect(e).toBeInstanceOf(Tm1ProtocolException);
    expect((e as Error).message).toContain("Boom");
    expect((e as Tm1ProtocolException).error!.code).toBe("278");
  });

  it("fails when the response is cut short after some items", async () => {
    await expect(read(BODY.slice(0, BODY.indexOf("Total")))).rejects.toBeInstanceOf(Tm1ProtocolException);
  });

  it("fails on malformed or unexpected bodies", async () => {
    await expect(read('{"value":[{"Name":}]}')).rejects.toBeInstanceOf(Tm1ProtocolException);
    await expect(read("[1,2]")).rejects.toBeInstanceOf(Tm1ProtocolException);
    await expect(read("")).rejects.toThrow(/empty/);
    await expect(read('{"value":[]} {}')).rejects.toBeInstanceOf(Tm1ProtocolException);
    await expect(read('{"Name":"x"}')).rejects.toBeInstanceOf(Tm1ProtocolException);
  });
});

/** The Java client's `Tm1TimeoutsTest`. */
describe("Tm1Timeouts", () => {
  it("fills in defaults", () => {
    expect(Tm1Timeouts.DEFAULTS.equals(new Tm1Timeouts(10_000, 30_000, 600_000, 5_000, 30_000))).toBe(true);
    expect(Tm1Timeouts.defaults()).toBe(Tm1Timeouts.DEFAULTS);
    const longRequests = Tm1Timeouts.builder().request(3_600_000).build();
    expect(longRequests.request).toBe(3_600_000);
    expect(longRequests.login).toBe(30_000);
    expect(longRequests.toBuilder().close(1_000).build().close).toBe(1_000);
    expect(longRequests.equals(Tm1Timeouts.DEFAULTS)).toBe(false);
  });

  it("refuses timeouts that aren't positive", () => {
    expect(() => Tm1Timeouts.builder().login(0).build()).toThrow(RangeError);
    expect(() => Tm1Timeouts.builder().connect(-1_000).build()).toThrow("connect timeout must be positive");
    expect(() => Tm1Timeouts.builder().refusedLogin(-1).build()).toThrow(RangeError);
    Tm1Timeouts.builder().refusedLogin(0).build();
  });

  /** The request timeout in the tests against a slow server: ten times the pause between pieces. */
  const REQUEST = 1_000;
  const PAUSE = 100;
  const SERVER = Tm1Request.get(ODataPath.of("Server"), ODataQuery.none().select("Name"));

  /** Runs `test` with a session that has a short request timeout, against a real server that logs in
   * and answers anything else with a 200 whose body `body` writes. Ending the test ends the body. */
  async function slowTm1(
    body: (write: (text: string) => void, done: AbortSignal) => Promise<void>,
    test: (session: Tm1Session) => Promise<void>,
    timeouts: Tm1Timeouts = Tm1Timeouts.builder().request(REQUEST).build(),
  ): Promise<void> {
    const done = new AbortController();
    const server = createServer((request, response) => {
      request.resume();
      if (request.url!.includes("tm1.Close")) {
        response.writeHead(204).end();
        return;
      }
      if (request.url!.includes("ActiveSession?")) {
        response.writeHead(200, { "Content-Type": "application/json", "Set-Cookie": "TM1SessionId=s1; Path=/api/; HttpOnly" }).end('{"ID":1}');
        return;
      }
      response.writeHead(200, { "Content-Type": "application/json" });
      response.flushHeaders();
      body((text) => response.write(text), done.signal).then(
        () => response.end(),
        () => response.destroy(),
      );
    });
    await new Promise<void>((resolve) => server.listen(0, "127.0.0.1", resolve));
    try {
      const root = `http://127.0.0.1:${(server.address() as AddressInfo).port}/api/v1/`;
      await test(Tm1Session.builder().baseUrl(root).basicAuth("admin", "apple").timeouts(timeouts).build());
    } finally {
      done.abort();
      server.closeAllConnections();
      await new Promise((resolve) => server.close(resolve));
    }
  }

  const pause = (ms: number, signal: AbortSignal): Promise<void> =>
    new Promise((resolve, reject) => {
      const timer = setTimeout(resolve, ms);
      signal.addEventListener("abort", () => {
        clearTimeout(timer);
        reject(new Error("the test is over"));
      });
    });

  it("keeps reading a body that arrives slowly but steadily", async () => {
    // Twice the request timeout in all, never pausing for more than a tenth of it
    const body = async (write: (text: string) => void, done: AbortSignal): Promise<void> => {
      write('{"Name":"tm1"');
      for (let i = 0; i < 20; i++) {
        await pause(PAUSE, done);
        write(" ");
      }
      write("}");
    };
    await slowTm1(body, async (session) => {
      const started = Date.now();
      expect(await session.execute(SERVER)).toEqual({ Name: "tm1" });
      expect(Date.now() - started, "the body took longer than the timeout").toBeGreaterThan(REQUEST);
    });
  });

  it("fails a body that stalls for longer than the request timeout", async () => {
    const body = async (write: (text: string) => void, done: AbortSignal): Promise<void> => {
      write('{"Name":');
      await pause(60_000, done);
    };
    await slowTm1(body, async (session) => {
      const e = await failure(session.execute(SERVER));
      expect(e).toBeInstanceOf(Tm1TransportException);
      expect((e as Tm1TransportException).phase).toBe("Response");
    });
  });

  it("gives the login its own timeout", async () => {
    const tm1 = new ScriptedTm1().on(LOGIN, () => new Pending().promise);
    const e = (await failure(tm1.session((b) => b.timeouts(Tm1Timeouts.builder().login(20).build())).connect())) as Tm1Exception;
    expect(e).toBeInstanceOf(Tm1TransportException);
    expect(e.url).toBe(ROOT + "ActiveSession?$select=ID");
  });

  it("applies per-request timeout override", async () => {
    const stalled = async (_write: (text: string) => void, done: AbortSignal): Promise<void> => {
      await pause(60_000, done);
    };
    const delayed = async (write: (text: string) => void, done: AbortSignal): Promise<void> => {
      await pause(600, done);
      write('{"Name":"tm1"}');
    };
    await slowTm1(
      stalled,
      async (longDefault) => {
        const started = Date.now();
        const e = await failure(longDefault.execute(SERVER.withTimeout(250)));
        expect(e).toBeInstanceOf(Tm1TransportException);
        expect((e as Tm1TransportException).phase).toBe("Response");
        expect(Date.now() - started).toBeLessThan(4_000);
        await longDefault.close();
      },
      Tm1Timeouts.builder().request(10_000).build(),
    );
    await slowTm1(
      delayed,
      async (shortDefault) => {
        expect(await shortDefault.execute(SERVER.withTimeout(5_000))).toEqual({ Name: "tm1" });
        await shortDefault.close();
      },
      Tm1Timeouts.builder().request(250).build(),
    );
  });

  it("enforces the close timeout when close stalls", async () => {
    const server = createServer((request, response) => {
      request.resume();
      if (request.url!.includes("tm1.Close")) {
        return; // stall forever until server closes
      }
      response.writeHead(200, { "Content-Type": "application/json", "Set-Cookie": "TM1SessionId=s1; Path=/api/; HttpOnly" }).end('{"ID":1}');
    });
    await new Promise<void>((resolve) => server.listen(0, "127.0.0.1", resolve));
    try {
      const root = `http://127.0.0.1:${(server.address() as AddressInfo).port}/api/v1/`;
      const session = Tm1Session.builder().baseUrl(root).basicAuth("admin", "apple").timeouts(Tm1Timeouts.builder().request(10_000).close(300).build()).build();
      await session.connect();
      const started = Date.now();
      const e = await failure(session.close());
      expect(e).toBeInstanceOf(Tm1TransportException);
      expect((e as Tm1TransportException).phase).toBe("Response");
      expect((e as Tm1TransportException).isRetryable()).toBe(true);
      expect(Date.now() - started).toBeLessThan(4_000);
    } finally {
      server.closeAllConnections();
      await new Promise((resolve) => server.close(resolve));
    }
  });

  it("reports mid-response EOF as a transport failure", async () => {
    const sockets = new Set<Socket>();
    const server = createTcpServer((socket) => {
      sockets.add(socket);
      socket.on("close", () => sockets.delete(socket));
      let head = "";
      socket.on("data", (chunk) => {
        head += chunk.toString("latin1");
        if (!head.includes("\r\n\r\n")) return;
        if (head.includes("/ActiveSession")) {
          const body = '{"ID":1}';
          socket.end(
            `HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nSet-Cookie: TM1SessionId=s1; Path=/api/; HttpOnly\r\nConnection: close\r\nContent-Length: ${body.length}\r\n\r\n${body}`,
          );
        } else {
          socket.end('HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: 100\r\n\r\n{"Name":"t');
        }
      });
    });
    await new Promise<void>((resolve) => server.listen(0, "127.0.0.1", resolve));
    try {
      const root = `http://127.0.0.1:${(server.address() as AddressInfo).port}/api/v1/`;
      const session = Tm1Session.builder().baseUrl(root).basicAuth("admin", "apple").build();
      const e = await failure(session.execute(SERVER));
      expect(e).toBeInstanceOf(Tm1TransportException);
      expect((e as Tm1TransportException).phase).toBe("Response");
    } finally {
      for (const s of sockets) s.destroy();
      await new Promise((resolve) => server.close(resolve));
    }
  });
});
