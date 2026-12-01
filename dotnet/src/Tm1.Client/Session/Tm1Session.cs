// SPDX-License-Identifier: Apache-2.0

using System;
using System.Collections.Generic;
using System.Linq;
using System.Net.Http;
using System.Runtime.CompilerServices;
using System.Text;
using System.Text.Json;
using System.Threading;
using System.Threading.Tasks;
using Skipcheck.Tm1.Client.Auth;
using Skipcheck.Tm1.Client.Errors;
using Skipcheck.Tm1.Client.Json;
using Skipcheck.Tm1.Client.OData;
using Skipcheck.Tm1.Client.Version;

namespace Skipcheck.Tm1.Client.Session;

/// <summary>A session with one TM1 server, and views of it, as the Java client's <c>Tm1Session</c>.
/// A view shares the login and connections, and changes how requests are sent:
/// <see cref="WithSandbox"/> (TM1's <c>!sandbox</c>), <see cref="WithChangeSet"/>
/// (<c>!ChangeSet</c>), <see cref="WithAsync(TimeSpan)"/> (OData's <c>Prefer: respond-async</c>, polled
/// until done; cancelling deletes the monitor, which stops the work on TM1) and <see cref="Batch"/>
/// (JSON <c>$batch</c>). Views are derived rather than set, so one caller's sandbox can't leak into
/// another's requests.</summary>
public sealed class Tm1Session : IAsyncDisposable
{
    private readonly Connection _connection;
    private readonly string? _sandbox;
    private readonly string? _changeSet;
    private readonly TimeSpan? _async;
    private readonly TimeSpan? _asyncWait;
    private readonly BatchQueue? _batch;

    internal Tm1Session(Connection connection, string? sandbox, string? changeSet, TimeSpan? async, BatchQueue? batch, TimeSpan? asyncWait = null)
    {
        _connection = connection;
        _sandbox = sandbox;
        _changeSet = changeSet;
        _async = async;
        _asyncWait = asyncWait;
        _batch = batch;
    }

    /// <summary>The settings one by one, as the Java client's <c>Tm1Session.builder()</c>.</summary>
    public static Tm1SessionBuilder Builder() => new();

    /// <summary>How this view holds calls to what the server's version does, and who hears the
    /// warnings: every view derived from it keeps them.</summary>
    internal SupportPolicy Support { get; init; } = SupportPolicy.Default;

    /// <summary>A view of this session that holds calls to what the server's version does as
    /// <paramref name="mode"/> says, rather than as the builder's
    /// <see cref="Tm1SessionBuilder.SupportMode"/>. Like <see cref="WithSandbox"/>, the view shares
    /// this session's login and connections.</summary>
    public Tm1Session WithSupportMode(Tm1SupportMode mode) =>
        new(_connection, _sandbox, _changeSet, _async, _batch, _asyncWait) { Support = Support with { Mode = mode } };

    /// <summary>A view of this session whose support warnings go to <paramref name="listener"/>,
    /// instead of the builder's <see cref="Tm1SessionBuilder.OnWarning"/>. Like
    /// <see cref="WithSandbox"/>, the view shares this session's login and connections.</summary>
    public Tm1Session WithOnWarning(Action<Tm1SupportWarning> listener)
    {
        ArgumentNullException.ThrowIfNull(listener);
        return new(_connection, _sandbox, _changeSet, _async, _batch, _asyncWait) { Support = Support with { Listener = listener } };
    }

    /// <summary>How this view holds calls to what the server's version does.</summary>
    public Tm1SupportMode SupportMode() => Support.Mode;

    /// <summary>Checks calls to features as this view's mode says, before sending: the warnings,
    /// which its listener has heard, or the refusal.</summary>
    internal Task<IReadOnlyList<Tm1SupportWarning>> CheckSupportAsync(IReadOnlyList<string> features, CancellationToken ct = default) =>
        _connection.CheckSupportAsync(features, Support, ct);

    /// <summary>The encoding of the request headers TM1 reads as UTF-8: a user name in
    /// <c>TM1-Impersonate</c> and a label in <c>TM1-SessionContext</c>. TM1 (11.8) decodes them as
    /// UTF-8 and nothing else: a name sent as ISO 8859-1 bytes, percent-encoded or as an RFC 2047
    /// encoded word isn't found. .NET refuses a header value outside ASCII unless the handler is
    /// told how to write it, so this is the <see cref="SocketsHttpHandler.RequestHeaderEncodingSelector"/>
    /// of the client's own handler, and what a handler of yours needs
    /// (<see cref="Tm1SessionBuilder.HttpHandler"/>).</summary>
    /// <returns>UTF-8 for those two headers; null, .NET's default, for any other.</returns>
    public static Encoding? Utf8Headers(string headerName, HttpRequestMessage request) =>
        string.Equals(headerName, Connection.Impersonate, StringComparison.OrdinalIgnoreCase)
        || string.Equals(headerName, Connection.SessionContextHeader, StringComparison.OrdinalIgnoreCase)
            ? Encoding.UTF8
            : null;

    /// <summary>The REST API's root, such as <c>http://tm1:8010/api/v1/</c>.</summary>
    public string ServiceRoot() => _connection.Root;

    /// <summary>The sandbox this view's requests run in, or null for base data.</summary>
    public string? Sandbox() => _sandbox;

    /// <summary>The ID of the change set this view's writes are recorded in, or null.</summary>
    public string? ChangeSet() => _changeSet;

    /// <summary>How often this view polls an async request's monitor, or null.</summary>
    public TimeSpan? Async() => _async;

    /// <summary>How long this view asks TM1 to wait before returning 202 (<c>Prefer: wait=&lt;N&gt;</c>), or null.</summary>
    public TimeSpan? AsyncWait() => _asyncWait;

    /// <summary>Whether <see cref="CloseAsync"/> has been called.</summary>
    public bool IsClosed() => _connection.IsClosed;

    internal Connection Connection => _connection;

    /// <summary>Whether a request is running on the session, through any view of it.</summary>
    internal bool IsBusy => _connection.IsBusy;

    // Views

    /// <summary>A view of this session whose requests run in sandbox <paramref name="name"/>: each
    /// gets TM1's <c>!sandbox</c> query option, unless the request sets its own. The view shares
    /// this session's login, cookie and connections, so it costs nothing; closing either closes
    /// both. TM1 evaluates <c>NON EMPTY</c> and filters in the request's sandbox, so every request
    /// of an operation needs it, cellset reads and deletes included; a service given this view gets
    /// that for free.</summary>
    /// <exception cref="ArgumentException"><paramref name="name"/> is blank.</exception>
    public Tm1Session WithSandbox(string name)
    {
        if (string.IsNullOrWhiteSpace(name))
        {
            throw new ArgumentException("sandbox name is blank");
        }
        return new(_connection, name, _changeSet, _async, _batch, _asyncWait) { Support = Support };
    }

    /// <summary>A view of this session whose requests run outside any sandbox, in base data; this
    /// session if it has no sandbox.</summary>
    public Tm1Session WithoutSandbox() => _sandbox is null ? this : new(_connection, null, _changeSet, _async, _batch, _asyncWait) { Support = Support };

    /// <summary>A view of this session whose writes are recorded in change set
    /// <paramref name="id"/> (from <c>BeginChangeSet</c>): each request gets TM1's
    /// <c>!ChangeSet</c> query option, unless it sets its own, so <c>UndoChangeSet</c> can revert
    /// them together. Like <see cref="WithSandbox"/>, the view shares this session's login and
    /// connections; it keeps the sandbox, if any.</summary>
    /// <exception cref="ArgumentException"><paramref name="id"/> is blank.</exception>
    public Tm1Session WithChangeSet(string id)
    {
        if (string.IsNullOrWhiteSpace(id))
        {
            throw new ArgumentException("change set ID is blank");
        }
        return new(_connection, _sandbox, id, _async, _batch, _asyncWait) { Support = Support };
    }

    /// <summary>A view of this session whose writes go into no change set; this session if it has
    /// none.</summary>
    public Tm1Session WithoutChangeSet() => _changeSet is null ? this : new(_connection, _sandbox, null, _async, _batch, _asyncWait) { Support = Support };

    /// <summary>A view of this session whose requests TM1 runs asynchronously (OData's <c>Prefer:
    /// respond-async</c>): each returns at once with a monitor, which the client polls every
    /// <paramref name="every"/> until the result is there, so a long process or chore never holds a
    /// request open for its whole run. Methods return what they always do. Cancelling before the
    /// result deletes the monitor, which stops the work on TM1: a process run ends as
    /// <c>TM1UserException: Cancel</c>. On TM1 12, completed monitors return the body directly with
    /// an <c>Asyncresult</c> header and are deleted on a best-effort basis once read. Raw byte
    /// requests (document content) aren't sent async.</summary>
    /// <exception cref="ArgumentException"><paramref name="every"/> isn't positive.</exception>
    public Tm1Session WithAsync(TimeSpan every)
    {
        if (every <= TimeSpan.Zero)
        {
            throw new ArgumentException("The poll interval must be positive: " + every);
        }
        return new(_connection, _sandbox, _changeSet, every, _batch) { Support = Support };
    }

    /// <summary>A view of this session whose requests TM1 runs asynchronously with OData's
    /// <c>Prefer: respond-async, wait=&lt;N&gt;</c>. If the work finishes within <paramref name="wait"/>,
    /// TM1 answers with the final result directly without polling; otherwise it answers 202 with a
    /// monitor polled every <paramref name="every"/>. TM1 11 ignores <c>wait</c> and answers 202 at
    /// once, which degrades silently.</summary>
    /// <exception cref="ArgumentException"><paramref name="every"/> isn't positive, or <paramref name="wait"/> isn't non-negative whole seconds.</exception>
    public Tm1Session WithAsync(TimeSpan every, TimeSpan wait)
    {
        if (every <= TimeSpan.Zero)
        {
            throw new ArgumentException("The poll interval must be positive: " + every);
        }
        if (wait < TimeSpan.Zero)
        {
            throw new ArgumentException("The async wait duration must not be negative: " + wait);
        }
        if (wait.Ticks % TimeSpan.TicksPerSecond != 0)
        {
            throw new ArgumentException("The async wait duration must be whole seconds: " + wait);
        }
        return new(_connection, _sandbox, _changeSet, every, _batch, wait) { Support = Support };
    }

    /// <summary>A view of this session whose requests run synchronously, as usual; this session if
    /// it isn't async.</summary>
    public Tm1Session WithoutAsync() =>
        _async is null && _asyncWait is null ? this : new(_connection, _sandbox, _changeSet, null, _batch) { Support = Support };

    /// <summary>Starts a JSON <c>$batch</c>: its <see cref="Tm1SessionBatch.Session"/> is a view of
    /// this one whose requests are queued, and <c>RunAsync</c> sends them.</summary>
    public Tm1SessionBatch Batch()
    {
        // The $batch itself carries no sandbox: each request in it does
        var queue = new BatchQueue(new Tm1Session(_connection, null, null, null, null) { Support = Support });
        return new Tm1SessionBatch(queue, new Tm1Session(_connection, _sandbox, _changeSet, null, queue) { Support = Support });
    }

    // Lifecycle

    /// <summary>Logs in now, rather than on the first request.</summary>
    public async Task<Tm1Session> ConnectAsync(CancellationToken cancellationToken = default)
    {
        await _connection.LoginAsync(cancellationToken).ConfigureAwait(false);
        return this;
    }

    /// <summary>The session's ID on TM1 (<c>ActiveSession</c>), logging in if needed.</summary>
    public Task<long> SessionIdAsync(CancellationToken cancellationToken = default) => _connection.LoginAsync(cancellationToken);

    /// <summary>Ends the session on the server, for every view.</summary>
    public Task CloseAsync(CancellationToken cancellationToken = default) => _connection.CloseAsync().WaitAsync(cancellationToken);

    /// <summary>Closes the session: <see cref="CloseAsync"/>.</summary>
    public ValueTask DisposeAsync() => new(CloseAsync());

    /// <summary>The server's product version, such as <c>11.8.03500.6</c>, read from
    /// <c>Server.ProductVersion</c> once per login. Logs in first if needed.</summary>
    public Task<Tm1Version> VersionAsync(CancellationToken cancellationToken = default) => _connection.VersionAsync(cancellationToken);

    /// <summary>What the server supports, from its own <c>$metadata</c>. Fetched once per server
    /// version and shared by every session built from the same settings, a pool's included. A
    /// request that declares <see cref="Tm1Request{T}.Requires(Version.Tm1Capability)"/> is checked against it before it's
    /// sent.</summary>
    public Task<Tm1Capabilities> CapabilitiesAsync(CancellationToken cancellationToken = default) => _connection.CapabilitiesAsync(cancellationToken);

    // Sending

    /// <summary>Sends a request and reads its answer. Collections are read with <see cref="StreamAsync"/>.
    /// In a batch, the task completes once the batch has run.</summary>
    public async Task<T> ExecuteAsync<T>(Tm1Request<T> request, CancellationToken cancellationToken = default)
    {
        ArgumentNullException.ThrowIfNull(request);
        if (request.Response == Tm1Response.Collection)
        {
            throw new ArgumentException("Collection requests are streamed: use StreamAsync() for " + request);
        }
        if (_batch is not null)
        {
            // The queue checks what the request requires when the batch runs: queueing sends nothing.
            // Null only when TM1 answers a JSON null, which is then what T has to allow
            return (T)(await _batch.Add(this, request, r => Read(request, r)).ConfigureAwait(false))!;
        }
        request = await PrepareAsync(request, cancellationToken).ConfigureAwait(false);
        await CheckRequestAsync(request, cancellationToken).ConfigureAwait(false);
        var reply = await SendAsync(request, Target(request.RelativeUri()), _async, _asyncWait, cancellationToken).ConfigureAwait(false);
        return Read(request, reply);
    }

    /// <summary>The items of a collection, fetching pages as they're needed (Java's <c>stream</c>).
    /// In a batch, the items come once the batch has run. If TM1 pages (<c>@odata.nextLink</c>), the
    /// pages after the first are fetched with ordinary GET requests, with no body, on this session,
    /// also through an async view or a batch: they aren't part of the async result or the batch.</summary>
    public async IAsyncEnumerable<T> StreamAsync<T>(Tm1Request<T> request, [EnumeratorCancellation] CancellationToken cancellationToken = default)
    {
        ArgumentNullException.ThrowIfNull(request);
        if (request.Response != Tm1Response.Collection)
        {
            throw new ArgumentException("Only collection requests are streamed: use ExecuteAsync() for " + request);
        }
        // Running until the stream ends or is disposed, between its pages too. In a batch, only once
        // the batch has run: a call that is still queued has sent nothing
        IDisposable? running = null;
        try
        {
            Page<T> page;
            if (_batch is not null)
            {
                // Checked by the queue when the batch runs, as in ExecuteAsync
                page = (Page<T>)(await _batch.Add(this, request, r => ReadPage(request, r)).ConfigureAwait(false))!; // ReadPage never returns null
                running = _connection.Running();
            }
            else
            {
                running = _connection.Running();
                request = await PrepareAsync(request, cancellationToken).ConfigureAwait(false);
                await CheckRequestAsync(request, cancellationToken).ConfigureAwait(false);
                page = ReadPage(request, await SendAsync(request, Target(request.RelativeUri()), _async, _asyncWait, cancellationToken).ConfigureAwait(false));
            }
            while (true)
            {
                foreach (var item in page.Items)
                {
                    yield return item;
                }
                if (page.NextLink is null)
                {
                    yield break;
                }
                // The link carries the query and TM1's options already. It's followed with an ordinary
                // request, whatever the view: the rest of the collection isn't part of the async result or
                // the batch. A GET with no body, whatever the first request was (#414): the link names a
                // page to read, and an action's POST sent to it would run the action again
                request = NextPage(request);
                page = ReadPage(request, await SendAsync(request, _connection.Url(page.NextLink), null, null, cancellationToken).ConfigureAwait(false));
            }
        }
        finally
        {
            running?.Dispose();
        }
    }

    /// <summary>The headers of a request that a collection's next page leaves off: those about a body,
    /// which the page's GET doesn't have, and the conditions on the first request's resource (RFC 9110
    /// §13.1), which aren't about the page. Every client leaves off the same ones.</summary>
    private static readonly HashSet<string> NotOnANextPage = new(StringComparer.OrdinalIgnoreCase)
    {
        "Content-Type",
        "Content-Length",
        "If-Match",
        "If-None-Match",
        "If-Modified-Since",
        "If-Unmodified-Since",
        "If-Range",
    };

    /// <summary>What follows a page's next link: a GET with no body, with the request's timeout and its
    /// headers but those in <see cref="NotOnANextPage"/>.</summary>
    private static Tm1Request<T> NextPage<T>(Tm1Request<T> request) =>
        Tm1Request.List<T>(request.Path) with
        {
            Headers = request.Headers.Where(h => !NotOnANextPage.Contains(h.Key)).ToDictionary(h => h.Key, h => h.Value),
            Timeout = request.Timeout,
        };

    /// <summary>Fails with <see cref="Tm1UnsupportedOperationException"/> if the server doesn't define
    /// <paramref name="requirement"/>, reading its <c>$metadata</c> if that hasn't been read yet; null if
    /// there's nothing to check, otherwise the server's capabilities.</summary>
    internal async Task<Tm1Capabilities?> CheckAsync(Tm1Capability? requirement, CancellationToken ct)
    {
        if (requirement is null || !_connection.CheckCapabilities)
        {
            return null;
        }
        var capabilities = await _connection.CapabilitiesAsync(ct).ConfigureAwait(false);
        var refused = capabilities.Check(requirement, _connection.Root);
        if (refused is not null)
        {
            throw refused;
        }
        return capabilities;
    }

    /// <summary>Checks the request's features before it's sent, as this view's mode says (#506): the
    /// refusal, or warnings its listener hears. Once per call: a collection's next pages aren't
    /// checked.</summary>
    private Task CheckRequestAsync<T>(Tm1Request<T> request, CancellationToken ct) =>
        _connection.CheckRequestAsync(
            request.Method,
            request.Path.ToString(),
            request.Operation,
            () => request.Body is null or byte[] ? null : request.Encode().Content,
            Support,
            ct
        );

    /// <summary>The request as it can be sent to this server, as Java's <c>Connection.prepare</c>: what
    /// it needs is checked first, and so are the parameters an action's body or a function's path sends,
    /// for a request that names its operation. An action parameter the server lacks fails the call, unless
    /// its default is what the body sends, in which case it's left out of the body.</summary>
    private async Task<Tm1Request<T>> PrepareAsync<T>(Tm1Request<T> request, CancellationToken ct)
    {
        var capabilities = await CheckAsync(request.Requirement, ct).ConfigureAwait(false);
        if (capabilities is null || request.Operation is not { } operation)
        {
            return request;
        }
        // Most servers define every parameter: then there's nothing to check, and the body needn't be read
        if (operation.Parameters.All(parameter => capabilities.SupportsParameter(request.Requirement!, parameter.Name)))
        {
            return request;
        }
        if (operation.Kind == Tm1Operation.OperationKind.Function)
        {
            CheckFunctionParameters(capabilities, request.Requirement!, operation, request.Path.ToString(), _connection.Root);
            return request;
        }
        if (operation.Kind != Tm1Operation.OperationKind.Action || request.Body is null or byte[])
        {
            return request;
        }
        // The body as it's written when sent, whatever it was built as (a dictionary, a model, an
        // anonymous object), failing the same way
        if (request.Encode().Content is not { } written || System.Text.Json.Nodes.JsonNode.Parse(written) is not System.Text.Json.Nodes.JsonObject sent)
        {
            return request;
        }
        var before = sent.Count;
        CheckParameters(capabilities, request.Requirement!, operation, request.ParameterDefaults, sent, _connection.Root);
        return sent.Count == before ? request : request.WithBody(sent);
    }

    internal static void CheckFunctionParameters(Tm1Capabilities capabilities, Tm1Capability needed, Tm1Operation operation, string path, string server)
    {
        var sentParams = FunctionParameters(path, operation);
        foreach (var parameter in operation.Parameters)
        {
            if (sentParams.Contains(parameter.Name) && !capabilities.SupportsParameter(needed, parameter.Name))
            {
                throw capabilities.CheckParameter(needed, parameter.Name, server)!;
            }
        }
    }

    private static HashSet<string> FunctionParameters(string path, Tm1Operation operation)
    {
        var query = path.IndexOf('?');
        var bare = query < 0 ? path : path[..query];
        var segments = bare.Split('/');
        for (var s = segments.Length - 1; s >= 0; s--)
        {
            var segment = segments[s];
            var open = segment.IndexOf('(');
            if (open <= 0 || !segment.EndsWith(')'))
            {
                continue;
            }
            var call = segment[..open];
            if (!string.Equals(call, operation.Name, StringComparison.Ordinal) && !string.Equals(call, operation.Import, StringComparison.Ordinal))
            {
                continue;
            }
            var inner = segment[(open + 1)..^1];
            if (inner.Length == 0)
            {
                return [];
            }
            var names = new HashSet<string>(StringComparer.Ordinal);
            var quoted = false;
            var start = 0;
            for (var i = 0; i <= inner.Length; i++)
            {
                var ch = i < inner.Length ? inner[i] : ',';
                if (ch == '\'')
                {
                    quoted = !quoted;
                }
                else if (ch == ',' && !quoted)
                {
                    var eq = inner.IndexOf('=', start);
                    if (eq > start && eq < i)
                    {
                        names.Add(inner[start..eq].Trim());
                    }
                    start = i + 1;
                }
            }
            return names;
        }
        return [];
    }

    /// <summary>Checks each of the operation's parameters the body sends against the server's
    /// definition, leaving out of <paramref name="body"/> one the server lacks whose default is
    /// what the body sends, and failing on any other the server lacks.</summary>
    internal static void CheckParameters(
        Tm1Capabilities capabilities,
        Tm1Capability needed,
        Tm1Operation operation,
        IReadOnlyDictionary<string, object> defaults,
        System.Text.Json.Nodes.JsonObject body,
        string server
    )
    {
        foreach (var parameter in operation.Parameters)
        {
            var name = parameter.Name;
            if ((!body.ContainsKey(name) && !body.ContainsKey(name + "@odata.bind")) || capabilities.SupportsParameter(needed, name))
            {
                continue;
            }
            if (
                body.ContainsKey(name + "@odata.bind")
                || !defaults.TryGetValue(name, out var leftOut)
                || !System.Text.Json.Nodes.JsonNode.DeepEquals(JsonSerializer.SerializeToNode(leftOut, leftOut.GetType(), Tm1Json.Options), body[name])
            )
            {
                throw capabilities.CheckParameter(needed, name, server)!; // not null: the server lacks it
            }
            body.Remove(name);
        }
    }

    /// <summary>The URL of a path and query, with the view's <c>!sandbox</c> and <c>!ChangeSet</c>
    /// unless the request sets its own.</summary>
    internal string Target(string relative) => _connection.Url(Contextual(relative));

    internal string Contextual(string relative)
    {
        var options = new List<string>();
        if (_sandbox is not null && !relative.Contains("!sandbox=", StringComparison.Ordinal))
        {
            options.Add("!sandbox=" + ODataEncoding.QueryValue(_sandbox));
        }
        if (_changeSet is not null && !relative.Contains("!ChangeSet=", StringComparison.Ordinal))
        {
            options.Add("!ChangeSet=" + ODataEncoding.QueryValue(_changeSet));
        }
        return options.Count == 0 ? relative : relative + (relative.Contains('?') ? "&" : "?") + string.Join("&", options);
    }

    /// <summary>Sends <paramref name="request"/> to <paramref name="url"/>: asynchronously, polling
    /// every <paramref name="async"/>, if that's given.</summary>
    private async Task<Reply> SendAsync<T>(Tm1Request<T> request, string url, TimeSpan? async, TimeSpan? wait, CancellationToken ct)
    {
        var (content, contentType) = request.Encode();
        Reply reply;
        // Raw bytes (document content) aren't sent async
        if (async is { } every && request.Response != Tm1Response.Bytes && request.Body is not byte[])
        {
            reply = await SendRespondAsync(request.Method, url, content, contentType, request.Headers, request.Accept, request.Timeout, every, wait, ct)
                .ConfigureAwait(false);
        }
        else
        {
            reply = await _connection
                .SendAsync(request.Method, url, content, contentType, request.Headers, request.Accept, request.Timeout, ct)
                .ConfigureAwait(false);
        }
        return _connection.Check(request.Method, url, reply);
    }

    private async Task<Reply> SendRespondAsync(
        string method,
        string url,
        byte[]? content,
        string? contentType,
        IReadOnlyDictionary<string, string> headers,
        string accept,
        TimeSpan? timeout,
        TimeSpan every,
        TimeSpan? wait,
        CancellationToken ct
    )
    {
        // Running until the result is read, between the polls too
        using var running = _connection.Running();
        var withPrefer = Connection.MergePrefer(headers, wait);
        var reply = await _connection.SendAsync(method, url, content, contentType, withPrefer, accept, timeout, ct).ConfigureAwait(false);
        if (reply.Status != 202)
        {
            return reply; // TM1 answered at once
        }
        if (!reply.Headers.TryGetValue("location", out var location))
        {
            throw new Tm1ProtocolException("TM1 accepted an async request without a Location", null, method, url, null);
        }
        // The Location is relative to the request's URL: ../_async('id')
        var monitor = new Uri(new Uri(url), location).ToString();
        var finished = false;
        try
        {
            while (true)
            {
                await Task.Delay(every, ct).ConfigureAwait(false);
                var polled = _connection.Check(
                    "GET",
                    monitor,
                    await _connection.SendAsync("GET", monitor, null, null, new Dictionary<string, string>(), "*/*", null, ct).ConfigureAwait(false)
                );
                if (polled.Status != 202)
                {
                    finished = true;
                    var (result, shouldDelete) = Connection.AsyncReply(polled);
                    if (shouldDelete)
                    {
                        try
                        {
                            await _connection
                                .SendAsync("DELETE", monitor, null, null, new Dictionary<string, string>(), Connection.Json, null, CancellationToken.None)
                                .ConfigureAwait(false);
                        }
                        catch (Exception)
                        {
                            // Best-effort cleanup of completed TM1 12 monitor
                        }
                    }
                    return result;
                }
            }
        }
        finally
        {
            if (!finished)
            {
                // Deleting the monitor is what stops the work on TM1
                try
                {
                    await _connection
                        .SendAsync("DELETE", monitor, null, null, new Dictionary<string, string>(), Connection.Json, null, CancellationToken.None)
                        .ConfigureAwait(false);
                }
                catch (Exception)
                {
                    // The work may already be gone
                }
            }
        }
    }

    internal static T Read<T>(Tm1Request<T> request, Reply reply)
    {
        object? value = request.Response switch
        {
            Tm1Response.None => NoContent.Value,
            Tm1Response.Bytes => reply.Body,
            Tm1Response.Text => reply.Text,
            _ => ReadJson<T>(reply),
        };
        return (T)value!; // null only when TM1 answers a JSON null, which is then what T has to allow
    }

    private static T? ReadJson<T>(Reply reply)
    {
        if (reply.Status == 204 || reply.Body.Length == 0)
        {
            return default;
        }
        try
        {
            using var doc = JsonDocument.Parse(Utf8Repair.Whole(reply.Body));
            return typeof(T) == typeof(JsonElement) ? (T)(object)doc.RootElement.Clone() : Tm1Json.Read<T>(doc.RootElement);
        }
        catch (JsonException e)
        {
            throw new Tm1ProtocolException($"TM1 answered {reply.Status} with something this client can't read: {e.Message}", e);
        }
    }

    /// <summary>A page of a collection, read whole. A response that isn't one fails as Java's
    /// <c>ODataCollectionDecoder</c> does, saying what was wrong: empty, cut short, malformed, more after
    /// the collection, or an error TM1 reported in place of the collection (with that error).</summary>
    internal static Page<T> ReadPage<T>(Tm1Request<T> request, Reply reply)
    {
        var body = Utf8Repair.Whole(reply.Body);
        if (body.AsSpan().Trim(" \t\r\n"u8).IsEmpty)
        {
            throw new Tm1ProtocolException($"{request}: The response was empty");
        }
        JsonDocument parsed;
        try
        {
            parsed = JsonDocument.Parse(body);
        }
        catch (JsonException e)
        {
            throw new Tm1ProtocolException($"{request}: {WhatIsWrongWith(body)}", e);
        }
        try
        {
            using var doc = parsed;
            if (doc.RootElement.ValueKind != JsonValueKind.Object)
            {
                throw new Tm1ProtocolException($"{request}: Expected a JSON object with a 'value' array, got {doc.RootElement.ValueKind}");
            }
            if (doc.RootElement.TryGetProperty("error", out _))
            {
                var error = ODataError.From(doc.RootElement);
                throw new Tm1ProtocolException(
                    $"{request}: TM1 reported an error in the response" + (error is null ? "" : ": " + error.Message),
                    error,
                    null,
                    null,
                    null
                );
            }
            if (!doc.RootElement.TryGetProperty("value", out var items) || items.ValueKind != JsonValueKind.Array)
            {
                throw new Tm1ProtocolException($"{request}: expected a collection");
            }
            var list = items.EnumerateArray().Select(i => typeof(T) == typeof(JsonElement) ? (T)(object)i.Clone() : Tm1Json.Read<T>(i)!).ToList(); // a null item only where T allows one
            var next = doc.RootElement.TryGetProperty(ODataJson.NextLink, out var n) ? n.GetString() : null;
            return new Page<T>(list, next);
        }
        catch (JsonException e)
        {
            throw new Tm1ProtocolException($"{request}: {e.Message}", e);
        }
    }

    /// <summary>Why a body that isn't JSON isn't: it ended before its value did (a dropped
    /// connection), it has more after its value, or it's malformed.</summary>
    private static string WhatIsWrongWith(byte[] body)
    {
        var reader = new Utf8JsonReader(body, isFinalBlock: false, state: default);
        try
        {
            while (reader.Read())
            {
                if (reader.CurrentDepth == 0 && reader.TokenType is not (JsonTokenType.StartObject or JsonTokenType.StartArray))
                {
                    return "Unexpected content after the collection";
                }
            }
            return "The response ended before the collection was complete";
        }
        catch (JsonException e)
        {
            return "TM1 sent malformed JSON: " + e.Message;
        }
    }

    /// <inheritdoc/>
    public override string ToString() =>
        $"Tm1Session[{_connection.Root}{(_sandbox is null ? "" : ", sandbox=" + _sandbox)}{(_changeSet is null ? "" : ", changeSet=" + _changeSet)}]";

    internal sealed record Page<T>(IReadOnlyList<T> Items, string? NextLink);
}

/// <summary>A JSON <c>$batch</c>, as the Java client's <c>Tm1SessionBatch</c>: requests through
/// <see cref="Session"/> are queued, and <c>RunAsync</c> sends them together. TM1 (11.8)
/// runs them in order (a later one sees an earlier one's writes) and carries on past failed ones:
/// each request's task gets its own result or error. A request's body is written as JSON when the
/// call is made, not at the run: one that can't be written fails its own call at once and never
/// joins the batch, and a change to the body object afterwards isn't sent. If TM1 answers a
/// <c>$batch</c> with no body, every call in it fails with <see cref="Tm1ProtocolException"/>.
///
/// <para>A request that requires (<see cref="Tm1Request{T}.Requires(Version.Tm1Capability)"/>) something the server
/// doesn't define is checked when the batch runs: its call fails with
/// <see cref="Tm1UnsupportedOperationException"/> and it isn't sent, and the others still are.</para></summary>
public sealed class Tm1SessionBatch
{
    /// <summary>The most requests <see cref="RunAsync(CancellationToken)"/> sends in one
    /// <c>$batch</c>.</summary>
    public const int DefaultPerRequest = 500;

    private readonly BatchQueue _queue;

    internal Tm1SessionBatch(BatchQueue queue, Tm1Session session)
    {
        _queue = queue;
        Session = session;
    }

    /// <summary>The view whose requests join this batch.</summary>
    public Tm1Session Session { get; }

    /// <summary>How many requests have joined.</summary>
    public int Size() => _queue.Count;

    /// <summary>Sends the queued requests, at most <see cref="DefaultPerRequest"/> to each
    /// <c>$batch</c>; completes when every call has its result.</summary>
    public Task RunAsync(CancellationToken cancellationToken = default) => RunAsync(DefaultPerRequest, cancellationToken);

    /// <summary>Sends the queued requests, at most <paramref name="perRequest"/> to each <c>$batch</c>.</summary>
    public Task RunAsync(int perRequest, CancellationToken cancellationToken = default) => _queue.RunAsync(perRequest, cancellationToken);
}

internal sealed class BatchQueue
{
    private readonly Tm1Session _sender;
    private readonly List<Entry> _entries = new();
    private bool _ran;

    public BatchQueue(Tm1Session sender) => _sender = sender;

    public int Count
    {
        get
        {
            lock (_entries)
            {
                return _entries.Count;
            }
        }
    }

    public Task<object?> Add<T>(Tm1Session view, Tm1Request<T> request, Func<Reply, object?> read)
    {
        if (request.Response == Tm1Response.Bytes || request.Body is byte[])
        {
            throw new ArgumentException("Raw bytes can't go in a JSON batch: " + request);
        }
        // Written now, so a body that can't be written fails its own call, where it was made, rather
        // than the run and every other call with it (Encode throws an ArgumentException)
        JsonElement? body = null;
        if (request.Encode().Content is { } written)
        {
            using var doc = JsonDocument.Parse(written);
            body = doc.RootElement.Clone();
        }
        var entry = new Entry(request.Method, view.Contextual(request.RelativeUri()), request.Headers, body, request.Accept, request.Requirement, read)
        {
            Operation = request.Operation,
            Defaults = request.ParameterDefaults,
            Path = request.Path.ToString(),
            Support = view.Support,
        };
        lock (_entries)
        {
            if (_ran)
            {
                throw new InvalidOperationException(
                    "The batch has already run, so this call can't join it: a call whose request depends on another's result can't be batched. " + request
                );
            }
            _entries.Add(entry);
        }
        return entry.Result.Task;
    }

    public async Task RunAsync(int perRequest, CancellationToken ct)
    {
        List<Entry> all;
        lock (_entries)
        {
            if (_ran)
            {
                throw new InvalidOperationException("The batch has already run");
            }
            _ran = true;
            all = _entries.ToList();
        }
        var connection = _sender.Connection;
        // Checked now and not when the call was queued: the check may need the server's $metadata, and
        // queueing sends nothing. A request the server can't serve (or whose requirement can't be
        // checked) fails its own call and isn't sent, as outside a batch; the rest are.
        var sendable = new List<Entry>();
        foreach (var e in all)
        {
            try
            {
                var capabilities = await _sender.CheckAsync(e.Requirement, ct).ConfigureAwait(false);
                var ready = capabilities is null ? e : Prepared(e, capabilities, _sender.ServiceRoot());
                // Then its features, as outside a batch: a refusal fails this call alone
                await connection
                    .CheckRequestAsync(
                        ready.Method,
                        ready.Path,
                        ready.Operation,
                        () => ready.Body is { } b ? JsonSerializer.SerializeToUtf8Bytes(b) : null,
                        ready.Support,
                        ct
                    )
                    .ConfigureAwait(false);
                sendable.Add(ready);
            }
            catch (OperationCanceledException) when (ct.IsCancellationRequested)
            {
                foreach (var pending in all)
                {
                    pending.Result.TrySetCanceled(ct);
                }
                throw;
            }
            catch (Exception error)
            {
                e.Result.TrySetException(error);
            }
        }
        all = sendable;
        for (int start = 0; start < all.Count; start += perRequest)
        {
            var chunk = all.Skip(start).Take(perRequest).ToList();
            var requests = chunk
                .Select(
                    (e, i) =>
                    {
                        var item = new Dictionary<string, object?>
                        {
                            ["id"] = (i + 1).ToString(System.Globalization.CultureInfo.InvariantCulture),
                            ["method"] = e.Method,
                            ["url"] = e.Url,
                        };
                        // TM1 (11.8) gives a request of a batch the batch's own Accept unless it has one, and
                        // refuses plain text ($count, $value) under the batch's application/json. It reads a
                        // header's name as written, and only knows this one in lower case.
                        var headers = new Dictionary<string, string> { ["accept"] = e.Accept };
                        foreach (var header in e.Headers)
                        {
                            headers[header.Key] = header.Value;
                        }
                        if (e.Body is { } body)
                        {
                            headers["content-type"] = "application/json";
                            item["body"] = body;
                        }
                        item["headers"] = headers;
                        return item;
                    }
                )
                .ToList();
            try
            {
                ct.ThrowIfCancellationRequested();
                var reply = await _sender
                    .ExecuteAsync(Tm1Request.Post<JsonElement>(ODataPath.Batch(), new Dictionary<string, object?> { ["requests"] = requests }), ct)
                    .ConfigureAwait(false);
                if (reply.ValueKind != JsonValueKind.Object)
                {
                    // No body is no answers: every call of this request fails, below, rather than wait for ever
                    throw new Tm1ProtocolException(
                        reply.ValueKind == JsonValueKind.Undefined
                            ? "TM1 answered the batch with no body"
                            : "TM1 answered the batch with something that isn't an object",
                        null,
                        "POST",
                        connection.Url(ODataPath.Batch().ToString()),
                        null
                    );
                }
                var byId = reply.TryGetProperty("responses", out var responses)
                    ? responses.EnumerateArray().ToDictionary(r => r.GetProperty("id").ToString())
                    : new Dictionary<string, JsonElement>();
                for (int i = 0; i < chunk.Count; i++)
                {
                    var e = chunk[i];
                    var url = connection.Url(e.Url);
                    if (!byId.TryGetValue((i + 1).ToString(System.Globalization.CultureInfo.InvariantCulture), out var item))
                    {
                        e.Result.TrySetException(new Tm1ProtocolException($"TM1's batch response has no answer for {e.Method} {url}"));
                        continue;
                    }
                    var status = item.TryGetProperty("status", out var s) ? s.GetInt32() : 0;
                    var body =
                        item.TryGetProperty("body", out var b) && b.ValueKind != JsonValueKind.Null
                            ? (
                                b.ValueKind == JsonValueKind.String
                                    ? System.Text.Encoding.UTF8.GetBytes(b.GetString()!)
                                    : JsonSerializer.SerializeToUtf8Bytes(b)
                            )
                            : [];
                    try
                    {
                        e.Result.TrySetResult(e.Read(connection.Check(e.Method, url, new Reply(status, new Dictionary<string, string>(), body))));
                    }
                    catch (Exception error)
                    {
                        e.Result.TrySetException(error);
                    }
                }
            }
            catch (OperationCanceledException) when (ct.IsCancellationRequested)
            {
                for (int j = start; j < all.Count; j++)
                {
                    all[j].Result.TrySetCanceled(ct);
                }
                throw;
            }
            catch (Exception error)
            {
                foreach (var e in chunk)
                {
                    e.Result.TrySetException(error);
                }
            }
        }
    }

    /// <summary>The entry as it can be sent, as outside a batch: a function's path parameters are
    /// checked, and an action's body may lose a parameter the server lacks whose value is what leaving it
    /// out means.</summary>
    private static Entry Prepared(Entry e, Tm1Capabilities capabilities, string server)
    {
        if (e.Operation is { Kind: Tm1Operation.OperationKind.Function } function)
        {
            Tm1Session.CheckFunctionParameters(capabilities, e.Requirement!, function, e.Url, server);
            return e;
        }
        if (e.Operation is not { Kind: Tm1Operation.OperationKind.Action } operation || e.Body is not { ValueKind: JsonValueKind.Object } json)
        {
            return e;
        }
        var body = System.Text.Json.Nodes.JsonNode.Parse(json.GetRawText())!.AsObject();
        var before = body.Count;
        Tm1Session.CheckParameters(capabilities, e.Requirement!, operation, e.Defaults, body, server);
        return body.Count == before ? e : e with { Body = JsonSerializer.SerializeToElement(body) };
    }

    /// <summary>A queued call. Its body is the JSON it was when queued: a change to the caller's object afterwards isn't sent.</summary>
    private sealed record Entry(
        string Method,
        string Url,
        IReadOnlyDictionary<string, string> Headers,
        JsonElement? Body,
        string Accept,
        Tm1Capability? Requirement,
        Func<Reply, object?> Read
    )
    {
        public TaskCompletionSource<object?> Result { get; init; } = new(TaskCreationOptions.RunContinuationsAsynchronously);

        public Tm1Operation? Operation { get; init; }

        public IReadOnlyDictionary<string, object> Defaults { get; init; } = new Dictionary<string, object>();

        /// <summary>The request's path, relative to the service root, for its features.</summary>
        public string Path { get; init; } = "";

        /// <summary>How the view that queued it holds its features.</summary>
        public SupportPolicy Support { get; init; } = SupportPolicy.Default;
    }
}

/// <summary>A session's settings one by one, as the Java client's <c>Tm1Session.Builder</c>.</summary>
public class Tm1SessionBuilder
{
    private string? _root;
    private string? _address;
    private Tm1Dialect _dialect = Tm1Dialect.V11;
    private Tm1Authenticator? _authenticator;
    private string? _impersonate;
    private string? _sessionContext;
    private CapabilitiesCache _capabilitiesCache = new();
    private Tm1Timeouts _timeouts = Tm1Timeouts.Defaults;
    private Tm1ErrorClassifier _classifier = Tm1ErrorClassifier.Defaults();
    private HttpMessageHandler? _handler;
    private bool _checkCapabilities = true;
    private Func<DateTimeOffset>? _clock;
    private SupportPolicy _support = SupportPolicy.Default;

    /// <summary>The REST API's root, such as <c>http://tm1:8010/api/v1/</c>.</summary>
    public Tm1SessionBuilder BaseUrl(string baseUrl)
    {
        _root = baseUrl ?? throw new ArgumentNullException(nameof(baseUrl));
        _address = null;
        return this;
    }

    /// <summary>The server's address, read by the dialect: <c>http://tm1:8010</c>.</summary>
    public Tm1SessionBuilder Address(string address)
    {
        _address = address ?? throw new ArgumentNullException(nameof(address));
        _root = null;
        return this;
    }

    /// <summary>The kind of deployment, for <see cref="Address"/> and for how the session is closed
    /// (even when <see cref="BaseUrl"/> is given). <see cref="Tm1Dialect.V11"/> unless set.</summary>
    public Tm1SessionBuilder Dialect(Tm1Dialect dialect)
    {
        _dialect = dialect ?? throw new ArgumentNullException(nameof(dialect));
        return this;
    }

    /// <summary>Basic authentication, for TM1 security modes 1 and 2: shorthand for
    /// <c>Authenticator(Tm1Authenticator.Basic(user, password))</c>. A null password counts as
    /// empty.</summary>
    public Tm1SessionBuilder BasicAuth(string user, string? password) => Authenticator(Tm1Authenticator.Basic(user, password));

    /// <summary>How to log in: TM1's own security, CAM, or credentials of your own. Asked for
    /// credentials on every login.</summary>
    public Tm1SessionBuilder Authenticator(Tm1Authenticator authenticator)
    {
        _authenticator = authenticator ?? throw new ArgumentNullException(nameof(authenticator));
        return this;
    }

    /// <summary>Logs in as the service account but acts as <paramref name="user"/> (<c>TM1-Impersonate</c>).
    /// TM1 matches the name ignoring case and spaces. A name with characters outside ASCII goes out
    /// as UTF-8, which is how TM1 (11.8) reads the header; the client's own handler does that. With
    /// a handler of your own (<see cref="HttpHandler"/>), such a name needs a
    /// <see cref="SocketsHttpHandler"/> whose <c>RequestHeaderEncodingSelector</c> is
    /// <see cref="Tm1Session.Utf8Headers"/>: .NET refuses to send the header otherwise, and the login fails.</summary>
    /// <exception cref="ArgumentException"><paramref name="user"/> is blank, which TM1 would take as
    /// no impersonation at all, or has a control character.</exception>
    public Tm1SessionBuilder Impersonate(string user)
    {
        _impersonate = UserNames.CheckImpersonated(user);
        return this;
    }

    /// <summary>Logs in as the credentials' own user: no impersonation.</summary>
    public Tm1SessionBuilder WithoutImpersonation()
    {
        _impersonate = null;
        return this;
    }

    /// <summary>A label TM1 shows for the session (<c>TM1-SessionContext</c>, sent with the login),
    /// such as the application's name: in TM1's thread and session lists and its audit log. Sent as
    /// UTF-8, as TM1 reads it; characters outside ASCII need what <see cref="Impersonate"/> says of
    /// a handler of your own.</summary>
    /// <exception cref="ArgumentException">Longer than 250 characters, which is all TM1 keeps.</exception>
    public Tm1SessionBuilder SessionContext(string sessionContext)
    {
        ArgumentNullException.ThrowIfNull(sessionContext);
        _sessionContext =
            sessionContext.Length > 250
                ? throw new ArgumentException("TM1 keeps at most 250 characters of session context, got " + sessionContext.Length)
                : sessionContext;
        return this;
    }

    /// <summary>Timeouts by kind of work; <see cref="Tm1Timeouts.Defaults"/> unless set.</summary>
    public Tm1SessionBuilder Timeouts(Tm1Timeouts timeouts)
    {
        _timeouts = timeouts ?? throw new ArgumentNullException(nameof(timeouts));
        return this;
    }

    /// <summary>How error responses are classified; <see cref="Tm1ErrorClassifier.Defaults"/>
    /// unless set.</summary>
    public Tm1SessionBuilder ErrorClassifier(Tm1ErrorClassifier classifier)
    {
        _classifier = classifier ?? throw new ArgumentNullException(nameof(classifier));
        return this;
    }

    /// <summary>The HTTP handler to send through (Java's <c>webClient</c> and <c>connector</c>). Keep
    /// a custom pool's idle connections under 90 s: TM1 closes them then. For a user to impersonate or
    /// a session context with characters outside ASCII, the handler that writes to the socket must
    /// be a <see cref="SocketsHttpHandler"/> with <c>RequestHeaderEncodingSelector =
    /// Tm1Session.Utf8Headers</c>. A handler that can't be told the encoding (<c>HttpClientHandler</c>,
    /// the browser's in WebAssembly) can't send them: the login fails with .NET's error, and nothing
    /// reaches TM1.</summary>
    public Tm1SessionBuilder HttpHandler(HttpMessageHandler handler)
    {
        _handler = handler ?? throw new ArgumentNullException(nameof(handler));
        return this;
    }

    /// <summary>Whether requests check the server's <c>$metadata</c> for what they need.</summary>
    public Tm1SessionBuilder CheckCapabilities(bool check)
    {
        _checkCapabilities = check;
        return this;
    }

    /// <summary>The clock refused logins are timed by (for tests).</summary>
    public Tm1SessionBuilder Clock(Func<DateTimeOffset> clock)
    {
        _clock = clock;
        return this;
    }

    /// <summary>How the session holds calls to what the server's version does: a call the server would
    /// refuse anyway is refused before it's sent, and one it would accept and then drop or answer with
    /// nothing is sent with a warning. See <see cref="Tm1SupportMode"/>; <see cref="Tm1SupportMode.Warn"/>
    /// unless set. <see cref="Tm1Session.WithSupportMode"/> changes it for a view.</summary>
    public Tm1SessionBuilder SupportMode(Tm1SupportMode mode)
    {
        _support = _support with { Mode = mode };
        return this;
    }

    /// <summary>Who hears the session's support warnings: <paramref name="listener"/> hears each
    /// warning of each call, before it's sent. The client logs nothing, so without a listener a warning
    /// goes unheard. A listener that throws doesn't fail the call.
    /// <see cref="Tm1Session.WithOnWarning"/> changes it for a view.</summary>
    public Tm1SessionBuilder OnWarning(Action<Tm1SupportWarning> listener)
    {
        ArgumentNullException.ThrowIfNull(listener);
        _support = _support with { Listener = listener };
        return this;
    }

    /// <summary>A copy of these settings, for a pool to build one session per identity.</summary>
    public Tm1SessionBuilder Copy() => (Tm1SessionBuilder)MemberwiseClone();

    /// <summary>The service root, or a placeholder if it isn't set yet, for the pool's messages.</summary>
    internal string BaseUrlOrUnset() => _root ?? (_address is not null ? _dialect.ServiceRoot(_address) : "(no base URL)");

    /// <summary>The session. Nothing is sent to TM1 until the first request.</summary>
    /// <exception cref="InvalidOperationException">The base URL or credentials aren't set, or
    /// application authentication is combined with <see cref="Impersonate"/> or a non-TM1 12
    /// dialect.</exception>
    /// <exception cref="ArgumentException">An application authenticator supplies an invalid user
    /// name.</exception>
    public Tm1Session Build()
    {
        var root = _root
            ?? (_address is not null ? _dialect.ServiceRoot(_address) : throw new InvalidOperationException("Give the server: BaseUrl or Address"));
        var authenticator = _authenticator ?? throw new InvalidOperationException("Give the login: BasicAuth or Authenticator");
        if (authenticator.ApplicationUser() is { } appUser)
        {
            Connection.CheckApplicationUser(appUser);
            if (_impersonate is not null)
            {
                throw new InvalidOperationException(
                    "TM1 12 application authentication doesn't support TM1-Impersonate (TM1 ignores the header): pass the user to Tm1Authenticator.Application(clientId, clientSecret, user) instead"
                );
            }
            if (_dialect.AuthSessionUrl(root) is null)
            {
                throw new InvalidOperationException("TM1 application authentication requires a TM1 12 dialect (Tm1Dialect.V12)");
            }
        }
        return new Tm1Session(
            new Connection(
                root,
                _dialect,
                authenticator,
                _impersonate,
                _sessionContext,
                _timeouts,
                _classifier,
                _handler,
                _checkCapabilities,
                _clock,
                _capabilitiesCache
            ),
            null,
            null,
            null,
            null
        )
        {
            Support = _support,
        };
    }
}
