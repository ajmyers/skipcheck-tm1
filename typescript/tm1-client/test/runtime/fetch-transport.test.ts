// SPDX-License-Identifier: Apache-2.0

import { describe, expect, it } from "vitest";
import { fetchTransport, ODataPath, ODataQuery, Tm1Request, Tm1Session, Tm1TransportException, type Tm1HttpRequest } from "../../src/index.js";

const SERVER = Tm1Request.get<{ Name: string }>(ODataPath.of("Server"), ODataQuery.none().select("Name"));

async function failure(promise: Promise<unknown>): Promise<unknown> {
  return promise.then(
    (v) => expect.fail("expected a failure, got " + JSON.stringify(v)),
    (e: unknown) => e,
  );
}

describe("fetchTransport", () => {
  it("uses omit credentials in Node by default and forwards Connection close", async () => {
    const seen: { url: string; init: RequestInit }[] = [];
    const transport = fetchTransport({
      init: { cache: "no-store" },
      fetch: (async (url, init) => {
        seen.push({ url: String(url), init: init ?? {} });
        const headers = new Headers({ "Content-Type": "application/json" });
        headers.append("Set-Cookie", "other=1; Path=/");
        headers.append("Set-Cookie", "TM1SessionId=tok1; Path=/api/; HttpOnly");
        return new Response('{"ID":1}', { status: 200, headers });
      }) as typeof globalThis.fetch,
    });

    expect(transport.keepsCookies).toBe(false);
    const req: Tm1HttpRequest = {
      method: "POST",
      url: "http://tm1.test/api/v1/ActiveSession/tm1.Close",
      headers: { Accept: "application/json", Cookie: "TM1SessionId=tok1" },
      body: new TextEncoder().encode("{}"),
      signal: new AbortController().signal,
      closeConnection: true,
    };
    const reply = await transport.send(req);

    expect(seen).toHaveLength(1);
    expect(seen[0]!.init.credentials).toBe("omit");
    expect(seen[0]!.init.redirect).toBe("manual");
    expect((seen[0]!.init as Record<string, unknown>)["cache"]).toBe("no-store");
    const sentHeaders = seen[0]!.init.headers as Headers;
    expect(sentHeaders.get("connection")).toBe("close");
    expect(sentHeaders.get("cookie")).toBe("TM1SessionId=tok1");
    expect(reply.headers["set-cookie"]).toBe("other=1; Path=/\nTM1SessionId=tok1; Path=/api/; HttpOnly");
    expect(new TextDecoder().decode(reply.body)).toBe('{"ID":1}');
  });

  it("omits Connection close unless requested and handles responses without getSetCookie", async () => {
    let sentHeaders: Headers | undefined;
    const transport = fetchTransport({
      fetch: (async (_url, init) => {
        sentHeaders = init?.headers as Headers;
        const body = new TextEncoder().encode('{"Name":"tm1"}');
        const fakeResponse = {
          status: 200,
          headers: {
            forEach(cb: (value: string, name: string) => void) {
              cb("application/json", "Content-Type");
              cb("TM1SessionId=fallback; Path=/api/", "Set-Cookie");
            },
          },
          body: null,
          async arrayBuffer() {
            return body.buffer;
          },
        };
        return fakeResponse as unknown as Response;
      }) as typeof globalThis.fetch,
    });

    let receivedCalls = 0;
    const reply = await transport.send({
      method: "GET",
      url: "http://tm1.test/api/v1/Server?$select=Name",
      headers: { Accept: "application/json" },
      body: undefined,
      signal: new AbortController().signal,
      received: () => {
        receivedCalls++;
      },
    });
    expect(sentHeaders?.get("connection")).toBeNull();
    expect(reply.headers["set-cookie"]).toBe("TM1SessionId=fallback; Path=/api/");
    expect(new TextDecoder().decode(reply.body)).toBe('{"Name":"tm1"}');
    expect(receivedCalls).toBe(1);
  });

  it("uses include credentials and leaves cookies to the browser when browserCookies is true", async () => {
    const calls: { url: string; init: RequestInit }[] = [];
    const transport = fetchTransport({
      browserCookies: true,
      fetch: (async (url, init) => {
        const target = String(url);
        calls.push({ url: target, init: init ?? {} });
        if (target.includes("ActiveSession?")) {
          // Browsers hide Set-Cookie from fetch responses; login must still succeed.
          return new Response('{"ID":7}', { status: 200, headers: { "Content-Type": "application/json" } });
        }
        if (target.includes("tm1.Close")) {
          return new Response(null, { status: 204 });
        }
        return new Response('{"Name":"browser-tm1"}', { status: 200, headers: { "Content-Type": "application/json" } });
      }) as typeof globalThis.fetch,
    });

    expect(transport.keepsCookies).toBe(true);
    const session = Tm1Session.builder().baseUrl("http://tm1.test/api/v1/").basicAuth("admin", "apple").transport(transport).build();
    expect(await session.execute(SERVER)).toEqual({ Name: "browser-tm1" });
    await session.close();

    expect(calls).toHaveLength(3);
    for (const call of calls) {
      expect(call.init.credentials).toBe("include");
      expect((call.init.headers as Headers).get("cookie")).toBeNull();
    }
  });

  it("calls received for headers and every body chunk and propagates mid-body aborts", async () => {
    const chunks = [new TextEncoder().encode('{"Name":'), new TextEncoder().encode('"chunked"'), new TextEncoder().encode("}")];
    const transport = fetchTransport({
      fetch: (async () => {
        const stream = new ReadableStream<Uint8Array>({
          start(controller) {
            for (const c of chunks) controller.enqueue(c);
            controller.close();
          },
        });
        return new Response(stream, { status: 200, headers: { "Content-Type": "application/json" } });
      }) as typeof globalThis.fetch,
    });

    let received = 0;
    const reply = await transport.send({
      method: "GET",
      url: "http://tm1.test/api/v1/Server?$select=Name",
      headers: {},
      body: undefined,
      signal: new AbortController().signal,
      received: () => {
        received++;
      },
    });
    expect(new TextDecoder().decode(reply.body)).toBe('{"Name":"chunked"}');
    expect(received).toBe(1 + chunks.length);

    // Mid-body abort while waiting for the second chunk
    let secondPullStarted!: () => void;
    const atSecondPull = new Promise<void>((resolve) => {
      secondPullStarted = resolve;
    });
    const abortingTransport = fetchTransport({
      fetch: (async (_url, init) => {
        const signal = init?.signal;
        let sentFirst = false;
        const stream = new ReadableStream<Uint8Array>({
          pull(controller) {
            if (!sentFirst) {
              sentFirst = true;
              controller.enqueue(new TextEncoder().encode('{"Name":'));
              return;
            }
            secondPullStarted();
            if (signal?.aborted) {
              return Promise.reject(new DOMException("aborted", "AbortError"));
            }
            return new Promise<void>((_resolve, reject) => {
              signal?.addEventListener("abort", () => reject(new DOMException("aborted", "AbortError")), { once: true });
            });
          },
        });
        return new Response(stream, { status: 200 });
      }) as typeof globalThis.fetch,
    });
    const controller = new AbortController();
    const pending = abortingTransport.send({
      method: "GET",
      url: "http://tm1.test/api/v1/Server?$select=Name",
      headers: {},
      body: undefined,
      signal: controller.signal,
    });
    await atSecondPull;
    controller.abort();
    const err = await failure(pending);
    expect((err as { name?: string }).name).toBe("AbortError");
  });

  it("classifies browser fetch TypeErrors as transport errors without swallowing unrelated TypeErrors", async () => {
    for (const message of ["Failed to fetch", "NetworkError when attempting to fetch resource.", "Load failed"]) {
      const transport = fetchTransport({
        fetch: (async () => {
          throw new TypeError(message);
        }) as typeof globalThis.fetch,
      });
      const session = Tm1Session.builder().baseUrl("http://tm1.test/api/v1/").basicAuth("admin", "apple").transport(transport).build();
      const err = await failure(session.execute(SERVER));
      expect(err, message).toBeInstanceOf(Tm1TransportException);
    }

    const withCause = fetchTransport({
      fetch: (async () => {
        throw new TypeError("Failed to fetch", { cause: Object.assign(new Error("refused"), { code: "ECONNREFUSED" }) });
      }) as typeof globalThis.fetch,
    });
    const connectErr = await failure(
      Tm1Session.builder().baseUrl("http://tm1.test/api/v1/").basicAuth("admin", "apple").transport(withCause).build().execute(SERVER),
    );
    expect(connectErr).toBeInstanceOf(Tm1TransportException);
    expect((connectErr as Tm1TransportException).phase).toBe("Connect");
    expect((connectErr as Tm1TransportException).isRetryable()).toBe(true);
    expect((connectErr as Tm1TransportException).mayHaveApplied()).toBe(false);

    const unrelated = fetchTransport({
      fetch: (async () => {
        throw new TypeError("Cannot read properties of undefined (reading 'x')");
      }) as typeof globalThis.fetch,
    });
    const bug = await failure(Tm1Session.builder().baseUrl("http://tm1.test/api/v1/").basicAuth("admin", "apple").transport(unrelated).build().execute(SERVER));
    expect(bug).toBeInstanceOf(TypeError);
    expect(bug).not.toBeInstanceOf(Tm1TransportException);
  });
});
