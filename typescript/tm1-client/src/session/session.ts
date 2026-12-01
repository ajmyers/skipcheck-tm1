// SPDX-License-Identifier: Apache-2.0

import { Tm1Authenticator } from "../auth/index.js";
import { ODataError, Tm1ErrorClassifier, Tm1ProtocolException } from "../errors/index.js";
import { parseJson, readAs, writeJson } from "../json.js";
import { Json } from "../model.js";
import { ODataEncoding, ODataPath, ODataQuery } from "../odata/index.js";
import type { Tm1Operation } from "../operation.js";
import { Tm1Request } from "../request.js";
import { Tm1Stream } from "../stream.js";
import { delay } from "../util.js";
import {
  Tm1Dialect,
  type Tm1Capabilities,
  type Tm1Capability,
  type Tm1SupportMode,
  Tm1SupportModes,
  type Tm1SupportWarning,
  type Tm1Version,
} from "../version/index.js";
import { asyncReply, CapabilitiesCache, Connection, DEFAULT_SUPPORT, JSON_ACCEPT, mergePrefer, type Reply, type SupportPolicy, textOf } from "./connection.js";
import { Tm1Timeouts } from "./timeouts.js";
import { fetchTransport, type Tm1Transport } from "./transport.js";

/** What every call takes last: a signal that cancels it (Java's cancelling a subscription). */
export interface Tm1CallOptions {
  /** Aborting it cancels the call: the request is abandoned, and the promise rejects with the
   * signal's reason. */
  readonly signal?: AbortSignal;
}

const utf8 = new TextEncoder();

interface Page<T> {
  items: T[];
  nextLink: string | undefined;
}

/** A session with one TM1 server, and views of it, as the Java client's `Tm1Session`. A view
 * shares the login and connections, and changes how requests are sent: {@link withSandbox} (TM1's
 * `!sandbox`), {@link withChangeSet} (`!ChangeSet`), {@link withAsync} (OData's `Prefer:
 * respond-async`, polled until done; cancelling deletes the monitor, which stops the work on TM1)
 * and {@link batch} (JSON `$batch`). Views are derived rather than set, so one caller's sandbox
 * can't leak into another's requests. */
export class Tm1Session implements AsyncDisposable {
  /** @internal */
  constructor(
    /** @internal */ readonly connection: Connection,
    private readonly sandboxName: string | undefined,
    private readonly changeSetId: string | undefined,
    private readonly asyncEvery: number | undefined,
    private readonly queue: BatchQueue | undefined,
    private readonly asyncWaitMs: number | undefined = undefined,
    private readonly support: SupportPolicy = DEFAULT_SUPPORT,
  ) {}

  /** The settings one by one, as the Java client's `Tm1Session.builder()`. */
  static builder(): Tm1SessionBuilder {
    return new Tm1SessionBuilder();
  }

  /** The REST API's root, such as `http://tm1:8010/api/v1/`. */
  serviceRoot(): string {
    return this.connection.root;
  }

  /** The sandbox this view's requests run in, if any: its name, or undefined for base data. */
  sandbox(): string | undefined {
    return this.sandboxName;
  }

  /** The change set this view's writes are recorded in, if any: its ID, or undefined. */
  changeSet(): string | undefined {
    return this.changeSetId;
  }

  /** How often this view polls an async request's monitor, in milliseconds, or undefined. */
  async(): number | undefined {
    return this.asyncEvery;
  }

  /** How long this view asks TM1 to wait before returning 202 (`Prefer: wait=<N>`), in
   * milliseconds (whole seconds), or undefined. */
  asyncWait(): number | undefined {
    return this.asyncWaitMs;
  }

  /** Whether {@link close} has been called. */
  isClosed(): boolean {
    return this.connection.isClosed;
  }

  /** @internal Whether a request is running on the session, through any view of it. */
  isBusy(): boolean {
    return this.connection.isBusy;
  }

  // Views

  /** A view of this session whose requests run in sandbox `name`: each gets TM1's `!sandbox` query
   * option, unless the request sets its own. The view shares this session's login, cookie and
   * connections, so it costs nothing; closing either closes both. Derived rather than set on the
   * session, so one caller's sandbox can't leak into another caller's requests. TM1 evaluates `NON
   * EMPTY` and filters in the request's sandbox, so every request of an operation needs it,
   * cellset reads and deletes included; a service given this view gets that for free. @throws
   * RangeError if `name` is blank */
  withSandbox(name: string): Tm1Session {
    if (typeof name !== "string" || !name.trim()) throw new RangeError("sandbox name is blank");
    return new Tm1Session(this.connection, name, this.changeSetId, this.asyncEvery, this.queue, this.asyncWaitMs, this.support);
  }

  /** A view of this session whose requests run outside any sandbox, in base data: this session if
   * it has no sandbox. */
  withoutSandbox(): Tm1Session {
    return this.sandboxName === undefined
      ? this
      : new Tm1Session(this.connection, undefined, this.changeSetId, this.asyncEvery, this.queue, this.asyncWaitMs, this.support);
  }

  /** A view of this session whose writes are recorded in change set `id` (from `BeginChangeSet`):
   * each request gets TM1's `!ChangeSet` query option, unless it sets its own, so `UndoChangeSet`
   * can revert them together. Like {@link withSandbox}, the view shares this session's login and
   * connections; it keeps the sandbox, if any. @throws RangeError if `id` is blank */
  withChangeSet(id: string): Tm1Session {
    if (typeof id !== "string" || !id.trim()) throw new RangeError("change set ID is blank");
    return new Tm1Session(this.connection, this.sandboxName, id, this.asyncEvery, this.queue, this.asyncWaitMs, this.support);
  }

  /** A view of this session whose writes go into no change set: this session if it has none. */
  withoutChangeSet(): Tm1Session {
    return this.changeSetId === undefined
      ? this
      : new Tm1Session(this.connection, this.sandboxName, undefined, this.asyncEvery, this.queue, this.asyncWaitMs, this.support);
  }

  /** A view of this session whose requests TM1 runs asynchronously (OData's `Prefer: respond-async`,
   * and `wait=<N>` when `wait` is given). On TM1 12, completed monitors return the body directly
   * with an `Asyncresult` status header and are deleted on a best-effort basis once read; TM1 11
   * ignores `wait` and answers 202 at once, which degrades silently.
   * @param every how often to poll, in milliseconds
   * @param wait optional non-negative whole-second wait duration in milliseconds (`0`, `1000`, `2000`, ...) */
  withAsync(every: number, wait?: number): Tm1Session {
    if (!(every > 0)) throw new RangeError("The poll interval must be positive: " + every);
    if (wait !== undefined && (!Number.isSafeInteger(wait) || wait < 0 || wait % 1000 !== 0)) {
      throw new RangeError("The async wait duration must be non-negative whole seconds (in milliseconds): " + wait);
    }
    const normalizedWait = wait === 0 ? 0 : wait;
    return new Tm1Session(this.connection, this.sandboxName, this.changeSetId, every, this.queue, normalizedWait, this.support);
  }

  /** A view of this session whose requests run synchronously, as usual: this session if it isn't
   * async. */
  withoutAsync(): Tm1Session {
    return this.asyncEvery === undefined && this.asyncWaitMs === undefined
      ? this
      : new Tm1Session(this.connection, this.sandboxName, this.changeSetId, undefined, this.queue, undefined, this.support);
  }

  /** A view of this session that holds calls to what the server's version does as `mode` says,
   * rather than as the builder's {@link Tm1SessionBuilder.supportMode}. Like {@link withSandbox},
   * the view shares this session's login and connections.
   * @throws RangeError if `mode` isn't a {@link Tm1SupportMode} */
  withSupportMode(mode: Tm1SupportMode): Tm1Session {
    if (!Tm1SupportModes.ALL.includes(mode)) throw new RangeError(`Not a support mode: ${String(mode)}`);
    return new Tm1Session(this.connection, this.sandboxName, this.changeSetId, this.asyncEvery, this.queue, this.asyncWaitMs, {
      ...this.support,
      mode,
    });
  }

  /** A view of this session whose support warnings go to `listener`, instead of the builder's
   * {@link Tm1SessionBuilder.onWarning}. Like {@link withSandbox}, the view shares this session's
   * login and connections.
   * @throws TypeError if `listener` isn't a function */
  withOnWarning(listener: (warning: Tm1SupportWarning) => void): Tm1Session {
    if (typeof listener !== "function") throw new TypeError("listener is a function");
    return new Tm1Session(this.connection, this.sandboxName, this.changeSetId, this.asyncEvery, this.queue, this.asyncWaitMs, {
      ...this.support,
      listener,
    });
  }

  /** How this view holds calls to what the server's version does. */
  supportMode(): Tm1SupportMode {
    return this.support.mode;
  }

  /** @internal Checks calls to features as this view's mode says, before sending: the warnings,
   * which its listener has heard, or the refusal. */
  checkSupport(features: readonly string[], options?: Tm1CallOptions): Promise<Tm1SupportWarning[]> {
    return this.connection.checkSupport(features, this.support, options?.signal);
  }

  /** Starts a JSON `$batch`: its {@link Tm1SessionBatch.session} is a view of this one whose
   * requests are queued, and `run()` sends them. */
  batch(): Tm1SessionBatch {
    // The $batch itself carries no sandbox: each request in it does
    const queue = new BatchQueue(new Tm1Session(this.connection, undefined, undefined, undefined, undefined, undefined, this.support));
    return new Tm1SessionBatch(queue, new Tm1Session(this.connection, this.sandboxName, this.changeSetId, undefined, queue, undefined, this.support));
  }

  // Lifecycle

  /** Logs in now, rather than on the first request. */
  async connect(options?: Tm1CallOptions): Promise<Tm1Session> {
    await this.connection.loginId(options?.signal);
    return this;
  }

  /** The session's ID on TM1 (`ActiveSession`), logging in if needed. Returns a `bigint` when the
   * server assigns a 64-bit ID outside `Number.MAX_SAFE_INTEGER` (TM1 v12). */
  sessionId(options?: Tm1CallOptions): Promise<number | bigint> {
    return this.connection.loginId(options?.signal);
  }

  /** Ends the session on the server, for every view. */
  close(): Promise<void> {
    return this.connection.close();
  }

  /** Ends the session on the server, for `await using`: the same as {@link close}. */
  [Symbol.asyncDispose](): Promise<void> {
    return this.close();
  }

  /** The server's product version, such as `11.8.03500.6`, read from `Server.ProductVersion` once
   * per login. Logs in first if needed. */
  version(options?: Tm1CallOptions): Promise<Tm1Version> {
    return this.connection.versionOf(options?.signal);
  }

  /** What the server supports, from its own `$metadata`. Fetched once per server version and shared
   * by every session built from the same settings, a pool's included. A request that declares
   * {@link Tm1Request.requires} is checked against it before it's sent. */
  capabilities(options?: Tm1CallOptions): Promise<Tm1Capabilities> {
    return this.connection.capabilities(options?.signal);
  }

  // Sending

  /** Sends a request and reads its answer. Collections are read with {@link stream}. In a batch, the
   * promise settles once the batch has run. */
  async execute<T>(request: Tm1Request<T>, options?: Tm1CallOptions): Promise<T> {
    if (!(request instanceof Tm1Request)) throw new TypeError("execute() takes a Tm1Request");
    if (request.response === "Collection") throw new TypeError("Collection requests are streamed: use stream() for " + request.toString());
    // A batched request joins the batch as it is, as Java's: TM1 answers for it in the batch. What it
    // requires is checked when the batch runs.
    if (this.queue) return (await this.queue.add(this, request, (r) => this.read(request, r))) as T;
    const ready = await this.prepare(request, options);
    await this.checkRequest(ready, options?.signal);
    const reply = await this.send(ready, this.target(ready.relativeUri()), options?.signal);
    return this.read(ready, reply);
  }

  /** The items of a collection, fetching pages as they're needed (Java's `stream`). In a batch, the
   * request joins the batch at once, and its items are there once the batch has run.
   *
   * A next link is followed with ordinary GET requests, with no body, on the same session, in every view: the pages
   * after the first aren't part of an async request or of a batch. (TM1 11.8 doesn't page, so that
   * is untested against a server.) */
  stream<T>(request: Tm1Request<T>, options?: Tm1CallOptions): Tm1Stream<T> {
    if (!(request instanceof Tm1Request)) throw new TypeError("stream() takes a Tm1Request");
    if (request.response !== "Collection") throw new TypeError("Only collection requests are streamed: use execute() for " + request.toString());
    const signal = options?.signal;
    const self = this;
    if (this.queue) {
      const page = this.queue.add(this, request, (r) => readPage(request, r)) as Promise<Page<T>>;
      return Tm1Stream.from(async function* () {
        yield* self.items(request, await page, signal);
      });
    }
    return Tm1Stream.from(async function* () {
      const ready = await self.prepare(request, options);
      await self.checkRequest(ready, signal);
      const reply = await self.send(ready, self.target(ready.relativeUri()), signal);
      yield* self.items(ready, readPage(ready, reply), signal);
    });
  }

  /** The items of one page, then those of the pages after it, if it has a next link. The pages after
   * it are fetched with ordinary requests, as Java's: the rest of the collection isn't part of the
   * async result or the batch the first page came in. */
  private async *items<T>(request: Tm1Request<T>, first: Page<T>, signal: AbortSignal | undefined): AsyncGenerator<T> {
    // The link carries the query and TM1's options already. A GET with no body, whatever the first
    // request was (#414): the link names a page to read, and an action's POST sent to it would run
    // the action again. The request's timeout goes with it, and its headers but NOT_ON_A_NEXT_PAGE
    let later = Tm1Request.list<T>(request.path, ODataQuery.none(), request.type);
    for (const [name, value] of Object.entries(request.headers)) {
      if (!NOT_ON_A_NEXT_PAGE.has(name.toLowerCase())) later = later.withHeader(name, value);
    }
    if (request.timeout !== undefined) later = later.withTimeout(request.timeout);
    // A stream is a request still running until it is finished or stopped, however long the caller
    // takes over a page: a pool keeps its session open meanwhile
    const release = this.connection.hold();
    try {
      for (let page = first; ;) {
        yield* page.items;
        if (page.nextLink === undefined) return;
        // Next links are opaque: resolved against the service root, never changed
        page = readPage(later, await this.send(later, this.connection.url(page.nextLink), signal, true));
      }
    } finally {
      release();
    }
  }

  /** Checks the request's features before it's sent, as this view's mode says (#506): the refusal,
   * or warnings its listener hears. Once per call: a collection's next pages aren't checked. */
  private checkRequest<T>(request: Tm1Request<T>, signal: AbortSignal | undefined): Promise<void> {
    const body = (): unknown =>
      request.body === undefined || request.body === null || request.body instanceof Uint8Array ? undefined : writtenJson(request.body);
    return this.connection.checkRequest(request.method, request.path.toString(), request.operation(), body, this.support, signal);
  }

  /** @internal How this view holds its calls' features, for the batch it queues them in. */
  supportPolicy(): SupportPolicy {
    return this.support;
  }

  /** @internal Fails if the server doesn't define what a request requires, unless the session was
   * told not to check; the server's capabilities if it checked. */
  async check(requirement: Tm1Capability | undefined, options: Tm1CallOptions | undefined): Promise<Tm1Capabilities | undefined> {
    if (!requirement || !this.connection.checkCapabilities) return undefined;
    const capabilities = await this.connection.capabilities(options?.signal);
    const refused = capabilities.check(requirement, this.connection.root);
    if (refused) throw refused;
    return capabilities;
  }

  /** The request as it can be sent to this server, as Java's `Connection.prepare`: what it needs is
   * checked first, and so are the parameters an action's body or a function's path sends, for a
   * request that names its operation. An action parameter the server lacks fails the call, unless
   * its default is what the body sends, in which case it's left out of the body. */
  private async prepare<T>(request: Tm1Request<T>, options: Tm1CallOptions | undefined): Promise<Tm1Request<T>> {
    const capabilities = await this.check(request.requirement(), options);
    const operation = request.operation();
    if (!capabilities || !operation) return request;
    // Most servers define every parameter: then there's nothing to check, and the body needn't be read
    const needed = request.requirement()!;
    if (operation.parameters.every((parameter) => capabilities.supportsParameter(needed, parameter.name))) return request;
    if (operation.kind === "Function") {
      checkFunctionParameters(capabilities, request.requirement()!, operation, request.path.toString(), this.connection.root);
      return request;
    }
    if (operation.kind !== "Action" || request.body === undefined || request.body === null || request.body instanceof Uint8Array) return request;
    // The body as it's written, whatever it was built as: a plain object, a model, a class instance
    const text = writeJson(request.body) as string | undefined;
    if (text === undefined) return request;
    const written: unknown = parseJson(text);
    if (!isPlainObject(written)) return request;
    const sent = checkParameters(capabilities, request.requirement()!, operation, request.parameterDefaults(), written, this.connection.root);
    return sent === written ? request : request.withBody(sent);
  }

  /** @internal The URL of a path and query, with the view's `!sandbox` and `!ChangeSet` unless the
   * request sets its own. */
  target(relative: string): string {
    return this.connection.url(this.contextual(relative));
  }

  /** @internal */
  contextual(relative: string): string {
    const options: string[] = [];
    if (this.sandboxName !== undefined && !relative.includes("!sandbox=")) options.push("!sandbox=" + ODataEncoding.queryValue(this.sandboxName));
    if (this.changeSetId !== undefined && !relative.includes("!ChangeSet=")) options.push("!ChangeSet=" + ODataEncoding.queryValue(this.changeSetId));
    return options.length === 0 ? relative : relative + (relative.includes("?") ? "&" : "?") + options.join("&");
  }

  /** Sends a request and checks its answer's status: async in an async view, unless `ordinary`. */
  private async send<T>(request: Tm1Request<T>, url: string, signal: AbortSignal | undefined, ordinary = false): Promise<Reply> {
    const [content, contentType] = encode(request);
    let reply: Reply;
    // Raw bytes (document content) aren't sent async
    if (!ordinary && this.asyncEvery !== undefined && request.response !== "Bytes" && !(request.body instanceof Uint8Array)) {
      // Running until its result is read, the waits between polls included
      const every = this.asyncEvery;
      const wait = this.asyncWaitMs;
      reply = await this.connection.busy(() =>
        this.sendRespondAsync(request.method, url, content, contentType, request.headers, request.accept(), request.timeout, every, wait, signal),
      );
    } else {
      reply = await this.connection.send(request.method, url, content, contentType, request.headers, request.accept(), request.timeout, signal);
    }
    return this.connection.check(request.method, url, reply);
  }

  private async sendRespondAsync(
    method: string,
    url: string,
    content: Uint8Array | undefined,
    contentType: string | undefined,
    headers: Readonly<Record<string, string>>,
    accept: string,
    timeout: number | undefined,
    every: number,
    wait: number | undefined,
    signal: AbortSignal | undefined,
  ): Promise<Reply> {
    const reply = await this.connection.send(method, url, content, contentType, mergePrefer(headers, wait), accept, timeout, signal);
    if (reply.status !== 202) return reply; // TM1 answered at once
    const location = reply.headers["location"];
    if (!location) throw new Tm1ProtocolException("TM1 accepted an async request without a Location", undefined, method, url);
    // The Location is relative to the request's URL: ../_async('id')
    const monitor = new URL(location, url).toString();
    let finished = false;
    try {
      // The first poll at once, then one every `every` until the result is there
      for (let first = true; ; first = false) {
        if (!first) await delay(every, signal);
        const polled = this.connection.check("GET", monitor, await this.connection.send("GET", monitor, undefined, undefined, {}, "*/*", undefined, signal));
        if (polled.status !== 202) {
          finished = true;
          const { result, shouldDeleteMonitor } = await asyncReply(polled);
          if (shouldDeleteMonitor) {
            try {
              await this.connection.send("DELETE", monitor, undefined, undefined, {}, JSON_ACCEPT, undefined, undefined);
            } catch {
              // Best-effort cleanup of completed TM1 12 monitor
            }
          }
          return result;
        }
      }
    } catch (e) {
      // Cancelled before the result: deleting the monitor is what stops the work on TM1
      if (!finished && signal?.aborted) {
        try {
          await this.connection.send("DELETE", monitor, undefined, undefined, {}, JSON_ACCEPT, undefined, undefined);
        } catch {
          // The work may already be gone; the caller gets the cancellation either way
        }
      }
      throw e;
    }
  }

  /** @internal */
  read<T>(request: Tm1Request<T>, reply: Reply): T {
    switch (request.response) {
      case "None":
        return undefined as T;
      case "Bytes":
        return reply.body as T;
      case "Text":
        return textOf(reply.body) as T;
      default:
        if (reply.status === 204 || reply.body.length === 0) return undefined as T;
        return readAs(request.type, parse(request, reply));
    }
  }

  /** The session, its service root and its view (sandbox, change set, async), for logs. No
   * credentials. */
  toString(): string {
    return `Tm1Session[${this.connection.root}${this.sandboxName === undefined ? "" : ", sandbox=" + this.sandboxName}${this.changeSetId === undefined ? "" : ", changeSet=" + this.changeSetId}]`;
  }
}

function parse(request: Tm1Request<unknown>, reply: Reply): unknown {
  try {
    return parseJson(textOf(reply.body));
  } catch (e) {
    throw new Tm1ProtocolException(
      `TM1 answered ${reply.status} to ${request.toString()} with something this client can't read: ${(e as Error).message}`,
      undefined,
      undefined,
      undefined,
      e,
    );
  }
}

function encode(request: Tm1Request<unknown>): [Uint8Array | undefined, string | undefined] {
  if (request.body === undefined) return [undefined, undefined];
  if (request.body instanceof Uint8Array) {
    const ct = Object.entries(request.headers).find(([k]) => k.toLowerCase() === "content-type")?.[1];
    return [request.body, ct ?? "application/octet-stream"];
  }
  return [utf8.encode(writeJson(request.body)), "application/json"];
}

/** A collection's page, as Java's `ODataCollectionDecoder`: its items (nulls dropped) and its next
 * link. An error, or anything but a collection, is a {@link Tm1ProtocolException}. */
/** The headers of a request that a collection's next page leaves off, in lower case: those about a
 * body, which the page's GET doesn't have, and the conditions on the first request's resource (RFC
 * 9110 §13.1), which aren't about the page. Every client leaves off the same ones. */
const NOT_ON_A_NEXT_PAGE: ReadonlySet<string> = new Set([
  "content-type",
  "content-length",
  "if-match",
  "if-none-match",
  "if-modified-since",
  "if-unmodified-since",
  "if-range",
]);

function readPage<T>(request: Tm1Request<T>, reply: Reply): Page<T> {
  if (reply.body.length === 0) throw new Tm1ProtocolException(`TM1 sent an empty response where a collection was expected for ${request.toString()}`);
  const doc = parse(request, reply);
  if (typeof doc !== "object" || doc === null || Array.isArray(doc))
    throw new Tm1ProtocolException(`TM1 sent something other than a collection for ${request.toString()}`);
  const d = doc as Record<string, unknown>;
  const items = d["value"];
  if (!Array.isArray(items)) {
    const error = "error" in d ? ODataError.from(d) : undefined;
    if (error) throw new Tm1ProtocolException(`TM1 sent an error instead of a collection for ${request.toString()}: ${error.message}`, error);
    throw new Tm1ProtocolException(`TM1 sent an object without a value collection for ${request.toString()}`);
  }
  const next = d["@odata.nextLink"];
  return {
    items: items.filter((i) => i !== null && i !== undefined).map((i) => readAs(request.type, i)),
    nextLink: typeof next === "string" ? next : undefined,
  };
}

/** A JSON `$batch`, as the Java client's `Tm1SessionBatch`: requests through {@link session} are
 * queued, and `run()` sends them together. TM1 (11.8) runs them in order (a later one sees an
 * earlier one's writes) and carries on past failed ones: each request's promise gets its own result
 * or error.
 *
 * A request's body is written as JSON when the call is made, so a body that can't be written fails
 * that call at once (a `TypeError`) and it never joins the batch, and a body changed afterwards is
 * sent as it was. If TM1 answers a `$batch` with no body, every call in it fails with a
 * {@link Tm1ProtocolException}.
 *
 * A request that {@link Tm1Request.requires | requires} something the server doesn't define is
 * checked when the batch runs: its call fails with a `Tm1UnsupportedOperationException` and it
 * isn't sent, and the others still are. */
export class Tm1SessionBatch {
  /** How many requests {@link run} sends in each `$batch`. */
  static readonly DEFAULT_PER_REQUEST = 500;

  /** @internal */
  constructor(
    private readonly queue: BatchQueue,
    /** The view whose requests join this batch. */
    readonly session: Tm1Session,
  ) {}

  /** How many requests have joined. */
  size(): number {
    return this.queue.count();
  }

  /** Sends the queued requests, at most `perRequest` to each `$batch`, one `$batch` after another. A
   * batch runs once; a call made through it afterwards fails.
   * @returns settles when every request has its result; rejects only if it ran already
   * @throws RangeError if `perRequest` isn't positive */
  run(perRequest: number = Tm1SessionBatch.DEFAULT_PER_REQUEST, options?: Tm1CallOptions): Promise<void> {
    if (!Number.isInteger(perRequest) || perRequest < 1) throw new RangeError("A batch needs room for at least one request: " + perRequest);
    return this.queue.run(perRequest, options?.signal);
  }
}

interface Entry {
  id: string;
  method: string;
  url: string;
  accept: string;
  headers: Readonly<Record<string, string>>;
  /** The body as JSON, written when the call was queued; undefined for none. */
  body: unknown;
  /** What the server must define for the request, checked when the batch runs. */
  requirement: Tm1Capability | undefined;
  /** The operation whose parameters are checked when the batch runs, and their defaults. */
  operation: Tm1Operation | undefined;
  parameterDefaults: Readonly<Record<string, unknown>>;
  /** The request's path, relative to the service root, for its features. */
  path: string;
  /** How the view that queued it holds its features. */
  support: SupportPolicy;
  read: (reply: Reply) => unknown;
  resolve: (value: unknown) => void;
  reject: (error: unknown) => void;
}

/** @internal */
export class BatchQueue {
  private readonly entries: Entry[] = [];
  private ran = false;

  /** A queue whose `$batch` requests `sender` sends. */
  constructor(private readonly sender: Tm1Session) {}

  /** How many requests are queued. */
  count(): number {
    return this.entries.length;
  }

  /** Queues a request, and returns its result, there once the batch has run. A request whose body
   * can't be written as JSON is refused here, and never joins the batch. */
  add<T>(view: Tm1Session, request: Tm1Request<T>, read: (reply: Reply) => unknown): Promise<unknown> {
    if (request.response === "Bytes" || request.body instanceof Uint8Array) throw new TypeError("Raw bytes can't go in a JSON batch: " + request.toString());
    if (this.ran)
      throw new Error(
        "The batch has already run, so this call can't join it: a call whose request depends on another's result can't be batched. " + request.toString(),
      );
    // Written now, so a body that can't be written fails its own call, where it was made, rather
    // than the run and every other call with it. The body is what it was when the call was queued.
    const written = request.body === undefined ? undefined : writeJson(request.body);
    const body: unknown = written === undefined ? undefined : parseJson(written);
    let resolve!: (v: unknown) => void;
    let reject!: (e: unknown) => void;
    const result = new Promise<unknown>((res, rej) => {
      resolve = res;
      reject = rej;
    });
    // Each caller awaits its own result; one nobody awaits isn't an unhandled rejection
    result.catch(() => undefined);
    this.entries.push({
      id: String(this.entries.length + 1),
      method: request.method,
      url: view.contextual(request.relativeUri()),
      accept: request.accept(),
      headers: request.headers,
      body,
      requirement: request.requirement(),
      operation: request.operation(),
      parameterDefaults: request.parameterDefaults(),
      path: request.path.toString(),
      support: view.supportPolicy(),
      read,
      resolve,
      reject,
    });
    return result;
  }

  /** Sends the queued requests, at most `perRequest` to each `$batch`. */
  async run(perRequest: number, signal: AbortSignal | undefined): Promise<void> {
    if (this.ran) throw new Error("The batch has already run");
    this.ran = true;
    const connection = this.sender.connection;
    // Checked now and not when the call was queued: it may need the server's $metadata, and
    // queueing sends nothing. A request the server can't serve (or whose requirement can't be
    // checked, if the capabilities can't be read) fails its own call and isn't sent, as outside a
    // batch; the rest are.
    const all: Entry[] = [];
    for (const e of this.entries) {
      try {
        const capabilities = await this.sender.check(e.requirement, { signal });
        // As outside a batch: a function's path parameters are checked, and an action's body may
        // lose a parameter the server lacks whose value is what leaving it out means
        if (capabilities && e.operation?.kind === "Function") {
          checkFunctionParameters(capabilities, e.requirement!, e.operation, e.url, this.sender.connection.root);
        } else if (capabilities && e.operation?.kind === "Action" && isPlainObject(e.body)) {
          e.body = checkParameters(capabilities, e.requirement!, e.operation, e.parameterDefaults, e.body, this.sender.connection.root);
        }
        // Then its features, as outside a batch: a refusal fails this call alone
        await connection.checkRequest(e.method, e.path, e.operation, () => e.body, e.support, signal);
        all.push(e);
      } catch (error) {
        if (signal?.aborted) {
          for (const pending of this.entries) pending.reject(error);
          throw error;
        }
        e.reject(error);
      }
    }
    for (let start = 0; start < all.length; start += perRequest) {
      if (signal?.aborted) {
        const reason = signal.reason ?? new DOMException("The operation was aborted.", "AbortError");
        for (let j = start; j < all.length; j++) all[j]!.reject(reason);
        throw reason;
      }
      const chunk = all.slice(start, start + perRequest);
      const requests = chunk.map((e) => {
        // TM1 (11.8) gives a request of a batch the batch's own Accept unless it has one, and
        // refuses plain text ($count, $value) under the batch's application/json. It reads a
        // header's name as written, and only knows this one in lower case.
        const headers: Record<string, string> = { accept: e.accept, ...e.headers };
        const item: Record<string, unknown> = { id: e.id, method: e.method, url: e.url, headers };
        if (e.body !== undefined) {
          headers["content-type"] = "application/json";
          item["body"] = e.body;
        }
        return item;
      });
      try {
        const reply = (await this.sender.execute(Tm1Request.post(ODataPath.batch(), { requests }, Json), { signal })) as Record<string, unknown> | undefined;
        const byId = new Map<string, Record<string, unknown>>();
        if (reply && Array.isArray(reply["responses"])) for (const r of reply["responses"] as Record<string, unknown>[]) byId.set(String(r["id"]), r);
        for (const e of chunk) {
          const url = connection.url(e.url);
          const item = byId.get(e.id);
          if (!item) {
            e.reject(new Tm1ProtocolException(`TM1's batch response has no answer for request ${e.id}`, undefined, e.method, e.url));
            continue;
          }
          const status = typeof item["status"] === "number" ? item["status"] : 0;
          const b = item["body"];
          const body = b === undefined || b === null ? new Uint8Array() : utf8.encode(typeof b === "string" ? b : writeJson(b));
          try {
            e.resolve(e.read(connection.check(e.method, url, { status, headers: {}, body })));
          } catch (error) {
            e.reject(error);
          }
        }
      } catch (error) {
        if (signal?.aborted) {
          for (let j = start; j < all.length; j++) all[j]!.reject(error);
          throw error;
        }
        for (const e of chunk) e.reject(error);
      }
    }
  }
}

/** A session's settings one by one, as the Java client's `Tm1Session.Builder`. */
export class Tm1SessionBuilder {
  private root: string | undefined;
  private addressValue: string | undefined;
  private dialectValue: Tm1Dialect = Tm1Dialect.V11;
  private authenticatorValue: Tm1Authenticator | undefined;
  private impersonated: string | undefined;
  private context: string | undefined;
  private capabilitiesCache = new CapabilitiesCache();
  private timeoutsValue: Tm1Timeouts = Tm1Timeouts.DEFAULTS;
  private classifier: Tm1ErrorClassifier = Tm1ErrorClassifier.defaults();
  private transportValue: Tm1Transport | undefined;
  private check = true;
  private clockValue: (() => number) | undefined;
  private support: SupportPolicy = DEFAULT_SUPPORT;

  /** The service root, such as `http://localhost:8010/api/v1/`: an absolute URL with no query or
   * fragment. A missing trailing `/` is added.
   * @throws RangeError if `baseUrl` isn't absolute or has a query or fragment */
  baseUrl(baseUrl: string): this {
    if (typeof baseUrl !== "string") throw new TypeError("baseUrl is required");
    let url: URL | undefined;
    try {
      url = new URL(baseUrl);
    } catch {
      url = undefined;
    }
    if (!url || !/^[a-z][a-z0-9+.-]*:\/\//i.test(baseUrl) || url.search || url.hash || baseUrl.includes("?") || baseUrl.includes("#")) {
      throw new RangeError("baseUrl must be an absolute URL with no query or fragment: " + baseUrl);
    }
    this.addressValue = undefined;
    this.root = baseUrl.endsWith("/") ? baseUrl : baseUrl + "/";
    return this;
  }

  /** The server's address, such as `http://tm1:8010`: its scheme, host and HTTP port. The service
   * root comes from the dialect, {@link Tm1Dialect.V11} unless set, which adds `/api/v1/`. Use
   * {@link baseUrl} to give the service root itself.
   * @throws RangeError if the address doesn't fit the dialect */
  address(address: string): this {
    if (typeof address !== "string") throw new TypeError("address is required");
    const resolved = this.dialectValue.serviceRoot(address);
    this.addressValue = address;
    this.root = resolved;
    return this;
  }

  /** The kind of deployment, for {@link address} and for how the session is closed (even when
   * {@link baseUrl} is given): {@link Tm1Dialect.V11} unless set. */
  dialect(dialect: Tm1Dialect): this {
    if (!(dialect instanceof Tm1Dialect)) throw new TypeError("dialect is a Tm1Dialect");
    this.dialectValue = dialect;
    if (this.addressValue !== undefined) {
      this.root = dialect.serviceRoot(this.addressValue);
    }
    return this;
  }

  /** Basic authentication, for TM1 security modes 1 and 2: shorthand for
   * `authenticator(Tm1Authenticator.basic(user, password))`. A null password counts as empty. */
  basicAuth(user: string, password?: string | null): this {
    return this.authenticator(Tm1Authenticator.basic(user, password));
  }

  /** How to log in: TM1's own security, CAM, or credentials of your own. Asked for credentials on
   * every login. */
  authenticator(authenticator: Tm1Authenticator): this {
    if (!(authenticator instanceof Tm1Authenticator)) throw new TypeError("authenticator is a Tm1Authenticator");
    this.authenticatorValue = authenticator;
    return this;
  }

  /** Logs in as the service account but acts as `user` (`TM1-Impersonate`). TM1 matches the name
   * ignoring case and spaces. A name with characters outside ASCII goes out as UTF-8, which is how
   * TM1 (11.8) reads the header: the value is handed to `fetch` as one character for each UTF-8
   * byte, which Node's `fetch` and, by the Fetch standard, a browser's send as those bytes. A custom
   * {@link Tm1Transport} must send each character of a header value as one byte, as `fetch` does.
   * @throws RangeError if `user` is blank, which TM1 would take as no impersonation at all, or has
   * a control character */
  impersonate(user: string): this {
    this.impersonated = checkImpersonated(user);
    return this;
  }

  /** Logs in as the credentials' own user: no impersonation. */
  withoutImpersonation(): this {
    this.impersonated = undefined;
    return this;
  }

  /** A label TM1 shows for the session (`TM1-SessionContext`, sent with the login), such as the
   * application's name: in TM1's thread and session lists and its audit log. At most 250
   * characters, which is all TM1 keeps. It goes out as UTF-8, as TM1 reads it. */
  sessionContext(sessionContext: string): this {
    if (typeof sessionContext !== "string") throw new TypeError("sessionContext is required");
    if (sessionContext.length > 250) throw new RangeError("TM1 keeps at most 250 characters of session context, got " + sessionContext.length);
    this.context = sessionContext;
    return this;
  }

  /** Timeouts by kind of work; {@link Tm1Timeouts.DEFAULTS} unless set. */
  timeouts(timeouts: Tm1Timeouts): this {
    this.timeoutsValue = timeouts;
    return this;
  }

  /** How error responses are classified; {@link Tm1ErrorClassifier.defaults} unless set. */
  errorClassifier(classifier: Tm1ErrorClassifier): this {
    this.classifier = classifier;
    return this;
  }

  /** What sends the requests (Java's `webClient` and `connector`): {@link fetchTransport} by default. */
  transport(transport: Tm1Transport): this {
    if (!transport || typeof transport.send !== "function") throw new TypeError("transport has a send(request) method");
    this.transportValue = transport;
    return this;
  }

  /** Whether requests check the server's `$metadata` for what they need. */
  checkCapabilities(check: boolean): this {
    this.check = check;
    return this;
  }

  /** The clock refused logins are timed by, in milliseconds (for tests). */
  clock(clock: () => number): this {
    this.clockValue = clock;
    return this;
  }

  /** How the session holds calls to what the server's version does: a call the server would refuse
   * anyway is refused before it's sent, and one it would accept and then drop or answer with nothing
   * is sent with a warning. See {@link Tm1SupportMode}; `WARN` unless set. {@link
   * Tm1Session.withSupportMode} changes it for a view.
   * @throws RangeError if `mode` isn't a {@link Tm1SupportMode} */
  supportMode(mode: Tm1SupportMode): this {
    if (!Tm1SupportModes.ALL.includes(mode)) throw new RangeError(`Not a support mode: ${String(mode)}`);
    this.support = { ...this.support, mode };
    return this;
  }

  /** Who hears the session's support warnings: `listener` hears each warning of each call, before
   * it's sent. The client logs nothing, so without a listener a warning goes unheard. A listener that
   * throws doesn't fail the call. {@link Tm1Session.withOnWarning} changes it for a view.
   * @throws TypeError if `listener` isn't a function */
  onWarning(listener: (warning: Tm1SupportWarning) => void): this {
    if (typeof listener !== "function") throw new TypeError("listener is a function");
    this.support = { ...this.support, listener };
    return this;
  }

  /** A copy of these settings, for a pool to build one session per identity. */
  copy(): Tm1SessionBuilder {
    return Object.assign(Object.create(Tm1SessionBuilder.prototype) as Tm1SessionBuilder, this);
  }

  /** @internal The service root, or a placeholder if it isn't set yet, for the pool's messages. */
  baseUrlOrUnset(): string {
    return this.root ?? "(no base URL)";
  }

  /** The session. Nothing is sent to TM1 until the first request. @throws Error if the base URL or
   * credentials aren't set, or if application authentication is combined with {@link impersonate} or
   * a non-TM1 12 dialect */
  build(): Tm1Session {
    const root = this.root;
    if (root === undefined) throw new Error("baseUrl is required");
    if (!this.authenticatorValue) throw new Error("credentials are required: call basicAuth or authenticator");
    const appUser = this.authenticatorValue.applicationUser();
    if (appUser !== undefined) {
      checkApplicationUser(appUser);
      if (this.impersonated !== undefined) {
        throw new Error(
          "TM1 12 application authentication doesn't support TM1-Impersonate (TM1 ignores the header): pass the user to Tm1Authenticator.application(clientId, clientSecret, user) instead",
        );
      }
      if (this.dialectValue.authSessionUrl(root) === undefined) {
        throw new Error("TM1 application authentication requires a TM1 12 dialect (Tm1Dialect.v12)");
      }
    }
    const connection = new Connection(
      root,
      this.dialectValue,
      this.authenticatorValue,
      this.impersonated,
      this.context,
      this.timeoutsValue,
      this.classifier,
      this.transportValue ?? fetchTransport(),
      this.check,
      this.clockValue ?? Date.now,
      this.capabilitiesCache,
    );
    return new Tm1Session(connection, undefined, undefined, undefined, undefined, undefined, this.support);
  }
}

/** A body as it's written: whatever it was built as, parsed back from its JSON. */
function writtenJson(body: unknown): unknown {
  const text = writeJson(body) as string | undefined;
  return text === undefined ? undefined : parseJson(text);
}

/** @internal */
export function checkApplicationUser(user: string): string {
  if (typeof user !== "string") throw new TypeError("application user must be a string");
  if (!user.trim()) throw new RangeError("application user must not be blank");
  // eslint-disable-next-line no-control-regex
  if (/[\x00-\x1f\x7f-\x9f]/.test(user)) throw new RangeError("application user must not contain control characters");
  return user;
}

/** @internal */
export function checkImpersonated(user: string): string {
  if (typeof user !== "string") throw new TypeError("user is required");
  if (!user.trim()) throw new RangeError("The user to impersonate is blank, which TM1 would take as no impersonation at all");
  // Any other character is fine: TM1 reads the header as UTF-8, and headerText sends it so
  // eslint-disable-next-line no-control-regex
  if (/[\x00-\x1f\x7f-\x9f]/.test(user)) throw new RangeError("The user to impersonate has a control character in its name, which can't be sent in a header");
  return user;
}

/** JSON as written, with every object's keys sorted, so two values that differ only in key order compare equal. */
function canonicalJson(value: unknown): string {
  const sorted = (v: unknown): unknown =>
    Array.isArray(v)
      ? v.map(sorted)
      : v !== null && typeof v === "object"
        ? Object.fromEntries(
            Object.entries(v as Record<string, unknown>)
              .sort(([a], [b]) => (a < b ? -1 : a > b ? 1 : 0))
              .map(([k, x]) => [k, sorted(x)]),
          )
        : v;
  return writeJson(sorted(parseJson(writeJson(value))));
}

function isPlainObject(value: unknown): value is Record<string, unknown> {
  return (
    typeof value === "object" && value !== null && !Array.isArray(value) && !(value instanceof Uint8Array) && Object.getPrototypeOf(value) === Object.prototype
  );
}

/** @internal Checks each of the operation's parameters `body` sends against the server's
 * definition: one the server lacks whose default is what the body sends is left out, any other the
 * server lacks fails. The body itself if nothing is left out, otherwise a copy without them. */
export function checkParameters(
  capabilities: Tm1Capabilities,
  needed: Tm1Capability,
  operation: Tm1Operation,
  defaults: Readonly<Record<string, unknown>>,
  body: Record<string, unknown>,
  server: string,
): Record<string, unknown> {
  let sent = body;
  for (const parameter of operation.parameters) {
    const name = parameter.name;
    if ((!(name in sent) && !(name + "@odata.bind" in sent)) || capabilities.supportsParameter(needed, name)) continue;
    // Compared as written JSON with its keys in order, as the other clients compare them
    if (name + "@odata.bind" in sent || !(name in defaults) || canonicalJson(defaults[name]) !== canonicalJson(sent[name])) {
      throw capabilities.checkParameter(needed, name, server)!;
    }
    sent = { ...sent };
    delete sent[name];
  }
  return sent;
}

function checkFunctionParameters(capabilities: Tm1Capabilities, needed: Tm1Capability, operation: Tm1Operation, path: string, server: string): void {
  const sentParams = functionParameters(path, operation);
  for (const parameter of operation.parameters) {
    if (sentParams.has(parameter.name) && !capabilities.supportsParameter(needed, parameter.name)) {
      throw capabilities.checkParameter(needed, parameter.name, server)!;
    }
  }
}

/** Parameter names written inside the function call segment matching `operation`. */
function functionParameters(path: string, operation: Tm1Operation): Set<string> {
  const query = path.indexOf("?");
  const bare = query < 0 ? path : path.slice(0, query);
  const segments = bare.split("/");
  for (let s = segments.length - 1; s >= 0; s--) {
    const segment = segments[s]!;
    const open = segment.indexOf("(");
    if (open <= 0 || !segment.endsWith(")")) continue;
    const call = segment.slice(0, open);
    if (call !== operation.name && call !== operation.importName) continue;
    const inner = segment.slice(open + 1, -1);
    if (!inner) return new Set();
    const names = new Set<string>();
    let quoted = false;
    let start = 0;
    for (let i = 0; i <= inner.length; i++) {
      const ch = i < inner.length ? inner[i] : ",";
      if (ch === "'") {
        quoted = !quoted;
      } else if (ch === "," && !quoted) {
        const eq = inner.indexOf("=", start);
        if (eq > start && eq < i) names.add(inner.slice(start, eq).trim());
        start = i + 1;
      }
    }
    return names;
  }
  return new Set();
}
