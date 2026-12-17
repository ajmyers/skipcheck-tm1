// SPDX-License-Identifier: Apache-2.0

using System;
using System.Collections.Concurrent;
using System.Collections.Generic;
using System.IO;
using System.IO.Compression;
using System.Linq;
using System.Net;
using System.Net.Http;
using System.Net.Http.Headers;
using System.Text;
using System.Text.Json;
using System.Threading;
using System.Threading.Tasks;
using Skipcheck.Tm1.Client.Auth;
using Skipcheck.Tm1.Client.Errors;
using Skipcheck.Tm1.Client.Version;

namespace Skipcheck.Tm1.Client.Session;

/// <summary>An answer: a status, headers (lower-case names) and a body.</summary>
internal sealed record Reply(int Status, IReadOnlyDictionary<string, string> Headers, byte[] Body)
{
    public string Text => Encoding.UTF8.GetString(Body).TrimStart('﻿');
}

/// <summary>The login, cookie and HTTP connections every view of a session shares, as the Java
/// client's <c>Connection</c>: it logs in lazily with <c>GET ActiveSession</c> and the
/// authenticator's header (and <c>TM1-Impersonate</c>, at login only), then sends only the
/// <c>TM1SessionId</c> cookie; when TM1 answers 401 it logs in again once and resends. A login TM1
/// refused is remembered for <see cref="Tm1Timeouts.RefusedLogin"/>, so requests meanwhile fail at
/// once rather than pile up sessions on TM1.</summary>
internal sealed class Connection
{
    public const string Cookie = "TM1SessionId";
    public const string Impersonate = "TM1-Impersonate";
    public const string SessionContextHeader = "TM1-SessionContext";
    private const string LoginPath = "ActiveSession?$select=ID";
    internal const string Json = "application/json";

    /// <summary>TM1 closes a kept-alive connection after about 90 s idle: retire ours first.</summary>
    public static readonly TimeSpan MaxIdle = TimeSpan.FromSeconds(60);

    private readonly string _closeUrl;
    private readonly string? _authSessionUrl;
    private readonly string _cookieName;
    private readonly bool _checksMetadata;
    private readonly string? _applicationUser;
    private readonly HttpClient _http;
    private readonly bool _ownsHttp;
    private readonly object _gate = new();
    private readonly Func<DateTimeOffset> _clock;
    private readonly CapabilitiesCache _capabilitiesCache;
    private Attempt? _attempt;
    private (Task<Tm1Version> Read, Attempt For)? _version;
    private bool _closed;
    private Task? _closing;

    /// <summary>Requests running now: see <see cref="IsBusy"/>.</summary>
    private int _running;

    /// <summary>Each server setting a conditional feature depends on, read once per session: on, off,
    /// or null if it couldn't be read.</summary>
    private readonly ConcurrentDictionary<string, Lazy<Task<bool?>>> _settings = new();

    public Connection(
        string root,
        Tm1Dialect dialect,
        Tm1Authenticator authenticator,
        string? impersonate,
        string? sessionContext,
        Tm1Timeouts timeouts,
        Tm1ErrorClassifier classifier,
        HttpMessageHandler? handler,
        bool checkCapabilities,
        Func<DateTimeOffset>? clock,
        CapabilitiesCache? capabilitiesCache = null
    )
    {
        _capabilitiesCache = capabilitiesCache ?? new CapabilitiesCache();
        Root = root.EndsWith('/') ? root : root + "/";
        _closeUrl = dialect.CloseUrl(Root);
        _authSessionUrl = dialect.AuthSessionUrl(Root);
        _cookieName = dialect.SessionCookieName();
        _checksMetadata = dialect.ChecksMetadata();
        Authenticator = authenticator;
        _applicationUser = authenticator.ApplicationUser();
        if (_applicationUser is not null)
        {
            CheckApplicationUser(_applicationUser);
            if (impersonate is not null)
            {
                throw new InvalidOperationException(
                    "TM1 12 application authentication doesn't support TM1-Impersonate (TM1 ignores the header): pass the user to Tm1Authenticator.Application(clientId, clientSecret, user) instead"
                );
            }
            if (_authSessionUrl is null)
            {
                throw new InvalidOperationException("TM1 application authentication requires a TM1 12 dialect (Tm1Dialect.V12)");
            }
        }
        ImpersonateUser = impersonate;
        SessionContext = sessionContext;
        Timeouts = timeouts;
        Classifier = classifier;
        CheckCapabilities = checkCapabilities && dialect.ChecksMetadata();
        _clock = clock ?? (() => DateTimeOffset.UtcNow);
        _ownsHttp = handler is null;
        _http = new HttpClient(
            handler
                ?? new SocketsHttpHandler
                {
                    UseCookies = false,
                    AllowAutoRedirect = false,
                    ConnectTimeout = timeouts.Connect,
                    PooledConnectionIdleTimeout = MaxIdle,
                    AutomaticDecompression = DecompressionMethods.All,
                    RequestHeaderEncodingSelector = Tm1Session.Utf8Headers,
                },
            disposeHandler: handler is null
        )
        {
            Timeout = System.Threading.Timeout.InfiniteTimeSpan,
        };
    }

    internal static string CheckApplicationUser(string user)
    {
        if (string.IsNullOrWhiteSpace(user))
        {
            throw new ArgumentException("application user must not be blank");
        }
        foreach (var c in user)
        {
            if (char.IsControl(c))
            {
                throw new ArgumentException("application user must not contain control characters");
            }
        }
        return user;
    }

    public string Root { get; }

    public Tm1Authenticator Authenticator { get; }

    public string? ImpersonateUser { get; }

    public string? SessionContext { get; }

    public Tm1Timeouts Timeouts { get; }

    public Tm1ErrorClassifier Classifier { get; }

    public bool CheckCapabilities { get; }

    public bool IsClosed
    {
        get
        {
            lock (_gate)
            {
                return _closed;
            }
        }
    }

    /// <summary>Whether a request is running: sent, or waiting for the login, and not yet answered,
    /// failed or cancelled. An async request counts until its result is read, and a collection
    /// until its stream ends or is disposed.</summary>
    public bool IsBusy => Volatile.Read(ref _running) > 0;

    /// <summary>Counts a request as running until the result is disposed.</summary>
    public IDisposable Running() => new RunningRequest(this);

    private sealed class RunningRequest : IDisposable
    {
        private Connection? _connection;

        public RunningRequest(Connection connection)
        {
            _connection = connection;
            Interlocked.Increment(ref connection._running);
        }

        public void Dispose()
        {
            if (Interlocked.Exchange(ref _connection, null) is { } connection)
            {
                Interlocked.Decrement(ref connection._running);
            }
        }
    }

    /// <summary>The logged-in session's ID, if it's logged in.</summary>
    public long? SessionId
    {
        get
        {
            var login = _attempt?.Login;
            return login is { IsCompletedSuccessfully: true } ? login.Result.Id : null;
        }
    }

    public string Url(string relative) => new Uri(new Uri(Root), relative).ToString();

    public async Task<long> LoginAsync(CancellationToken ct) => (await Current().Login.WaitAsync(ct).ConfigureAwait(false)).Id;

    /// <summary>One login, shared by every request that needs it while it runs. A failed login is
    /// forgotten, so the next request tries again, unless TM1 refused it (400, 401, 403): then it's
    /// kept for <see cref="Tm1Timeouts.RefusedLogin"/>, so requests meanwhile fail at once rather
    /// than pile up sessions on TM1.</summary>
    private sealed class Attempt
    {
        private readonly Connection _connection;
        private readonly string? _seedCookie;

        public Attempt(Connection connection, string? seedCookie)
        {
            _connection = connection;
            _seedCookie = seedCookie;
        }

        /// <summary>Starts the login, once the attempt is the connection's current one (so a quick
        /// failure finds it there).</summary>
        public Attempt Start()
        {
            Login = Task.Run(async () =>
            {
                try
                {
                    return await _connection.SendLoginAsync(_seedCookie).ConfigureAwait(false);
                }
                catch (Exception e)
                {
                    _connection.Failed(this, e);
                    throw;
                }
            });
            return this;
        }

        public Task<(string Cookie, long Id)> Login { get; private set; } = null!; // set by Start, which every attempt is made with

        public DateTimeOffset? RefusedAt { get; set; }
    }

    private bool RefusedRecently(Attempt a) => a.RefusedAt is { } at && _clock() - at < Timeouts.RefusedLogin;

    private Attempt Current()
    {
        lock (_gate)
        {
            if (_closed)
            {
                throw new Tm1SessionClosedException(Root);
            }
            if (_attempt is null || (_attempt.RefusedAt is not null && !RefusedRecently(_attempt)))
            {
                _attempt = new Attempt(this, null);
                _attempt.Start();
            }
            return _attempt;
        }
    }

    /// <summary>A new login after <paramref name="expired"/>'s session was refused with 401,
    /// unless another request already started one. It sends the cookie TM1 set with the 401, so
    /// TM1 logs in the session it opened for it rather than opening another.</summary>
    private Attempt Relogin(Attempt expired, string? seedCookie)
    {
        lock (_gate)
        {
            if (_closed)
            {
                throw new Tm1SessionClosedException(Root);
            }
            if (_attempt is not null && RefusedRecently(_attempt))
            {
                return _attempt;
            }
            if (_attempt == expired || _attempt is null || _attempt.RefusedAt is not null)
            {
                _attempt = new Attempt(this, seedCookie);
                _attempt.Start();
            }
            return _attempt;
        }
    }

    private void Failed(Attempt failed, Exception error)
    {
        lock (_gate)
        {
            if (_attempt != failed)
            {
                return;
            }
            if (error is Tm1ApiException { Status: 400 or 401 or 403 } && Timeouts.RefusedLogin > TimeSpan.Zero)
            {
                failed.RefusedAt = _clock();
            }
            else
            {
                _attempt = null;
            }
        }
    }

    private async Task<(string, long)> SendLoginAsync(string? seedCookie)
    {
        if (_applicationUser is not null)
        {
            return await SendApplicationLoginAsync().ConfigureAwait(false);
        }
        var url = Root + LoginPath;
        var authorization = await AuthorizationAsync("GET", url).ConfigureAwait(false);
        using var request = new HttpRequestMessage(HttpMethod.Get, url);
        Headers(request, Json);
        request.Headers.TryAddWithoutValidation("Authorization", authorization);
        if (ImpersonateUser is not null)
        {
            // At login only: TM1 decides the identity then and ignores the header later. The handler
            // writes this header and the next as UTF-8 (Tm1Session.Utf8Headers), as TM1 reads them
            request.Headers.TryAddWithoutValidation(Impersonate, ImpersonateUser);
        }
        if (SessionContext is not null)
        {
            request.Headers.TryAddWithoutValidation(SessionContextHeader, SessionContext);
        }
        if (seedCookie is not null)
        {
            // Log in the session TM1 opened for a 401, rather than opening another
            request.Headers.TryAddWithoutValidation("Cookie", $"{_cookieName}={seedCookie}");
        }
        var reply = await SendRawAsync(request, Timeouts.Login, url, true, CancellationToken.None).ConfigureAwait(false);
        if (reply.Status == 401)
        {
            // TM1 answers a disabled impersonated user exactly like wrong credentials
            var why = ImpersonateUser is null
                ? ODataError.Parse(reply.Body)
                : new ODataError("", $"The credentials were refused, or the user being impersonated ({ImpersonateUser}) is disabled");
            throw Tm1ApiException.Of(401, Tm1ErrorKind.CredentialRejected, why, "GET", url);
        }
        if (reply.Status >= 400)
        {
            var error = Tm1ApiException.FromBody(reply.Status, reply.Body, "GET", url, Classifier);
            // A login that impersonates and gets a 400 or 403 was refused for the impersonation
            if (ImpersonateUser is not null && reply.Status == 400 && error.Kind != Tm1ErrorKind.UnknownUser)
            {
                throw Tm1ApiException.Of(400, Tm1ErrorKind.UnknownUser, error.Error, "GET", url);
            }
            if (ImpersonateUser is not null && reply.Status == 403 && error.Kind != Tm1ErrorKind.ImpersonationRefused)
            {
                throw Tm1ApiException.Of(403, Tm1ErrorKind.ImpersonationRefused, error.Error, "GET", url);
            }
            throw error;
        }
        if (reply.Status >= 300)
        {
            throw UnexpectedStatus(reply.Status, reply.Headers.GetValueOrDefault("location"), "GET", url);
        }
        var cookie = SessionCookie(reply, _cookieName)
            ?? seedCookie
            ?? throw new Tm1ProtocolException($"TM1 accepted the login but set no {_cookieName} cookie", null, "GET", url, null);
        return (cookie, ParseSessionId(reply.Body, url));
    }

    private async Task<(string, long)> SendApplicationLoginAsync()
    {
        var authUrl = _authSessionUrl!;
        var authorization = await AuthorizationAsync("POST", authUrl).ConfigureAwait(false);
        using var authRequest = new HttpRequestMessage(HttpMethod.Post, authUrl);
        Headers(authRequest, Json);
        authRequest.Headers.TryAddWithoutValidation("Authorization", authorization);
        authRequest.Content = new ByteArrayContent(JsonSerializer.SerializeToUtf8Bytes(new Dictionary<string, string> { ["User"] = _applicationUser! }));
        authRequest.Content.Headers.ContentType = MediaTypeHeaderValue.Parse(Json);
        var authReply = await SendRawAsync(authRequest, Timeouts.Login, authUrl, true, CancellationToken.None).ConfigureAwait(false);
        if (authReply.Status == 401)
        {
            throw Tm1ApiException.Of(401, Tm1ErrorKind.CredentialRejected, ODataError.Parse(authReply.Body), "POST", authUrl);
        }
        if (authReply.Status >= 400)
        {
            throw Tm1ApiException.FromBody(authReply.Status, authReply.Body, "POST", authUrl, Classifier);
        }
        if (authReply.Status >= 300)
        {
            throw UnexpectedStatus(authReply.Status, authReply.Headers.GetValueOrDefault("location"), "POST", authUrl);
        }
        var cookie = SessionCookie(authReply, _cookieName)
            ?? throw new Tm1ProtocolException($"TM1 accepted the application login but set no {_cookieName} cookie", null, "POST", authUrl, null);

        var activeUrl = Root + LoginPath;
        using var activeRequest = new HttpRequestMessage(HttpMethod.Get, activeUrl);
        Headers(activeRequest, Json);
        activeRequest.Headers.TryAddWithoutValidation("Cookie", $"{_cookieName}={cookie}");
        if (SessionContext is not null)
        {
            activeRequest.Headers.TryAddWithoutValidation(SessionContextHeader, SessionContext);
        }
        var activeReply = await SendRawAsync(activeRequest, Timeouts.Login, activeUrl, true, CancellationToken.None).ConfigureAwait(false);
        if (activeReply.Status == 401)
        {
            throw Tm1ApiException.Of(401, Tm1ErrorKind.CredentialRejected, ODataError.Parse(activeReply.Body), "GET", activeUrl);
        }
        if (activeReply.Status >= 400)
        {
            throw Tm1ApiException.FromBody(activeReply.Status, activeReply.Body, "GET", activeUrl, Classifier);
        }
        if (activeReply.Status >= 300)
        {
            throw UnexpectedStatus(activeReply.Status, activeReply.Headers.GetValueOrDefault("location"), "GET", activeUrl);
        }
        var effective = SessionCookie(activeReply, _cookieName) ?? cookie;
        return (effective, ParseSessionId(activeReply.Body, activeUrl));
    }

    private static long ParseSessionId(byte[] body, string url)
    {
        try
        {
            using var doc = JsonDocument.Parse(body);
            if (doc.RootElement.ValueKind != JsonValueKind.Object || !doc.RootElement.TryGetProperty("ID", out var id) || !TryLong(id, out var sessionId))
            {
                throw new Tm1ProtocolException("TM1 accepted the login but didn't return the session ID", null, "GET", url, null);
            }
            return sessionId;
        }
        catch (JsonException e)
        {
            throw new Tm1ProtocolException("TM1 accepted the login but its response isn't JSON", null, "GET", url, e);
        }
    }

    /// <summary>The authenticator's header. Its own failures (say, a passport it couldn't get) reach
    /// the caller unchanged. It gets the login's timeout too: it may ask another server (Cognos, for
    /// a passport), and one that never answers would otherwise hold every request, and the close,
    /// for ever. Then it's told to stop, and the login fails in the connect phase: nothing has been
    /// sent to TM1, so it's safe to retry.</summary>
    private async Task<string> AuthorizationAsync(string method, string url)
    {
        using var deadline = new CancellationTokenSource();
        var asked = Authenticator.AuthorizationAsync(deadline.Token).AsTask();
        var first = await Task.WhenAny(asked, Task.Delay(Timeouts.Login, deadline.Token)).ConfigureAwait(false);
        await deadline.CancelAsync().ConfigureAwait(false);
        if (first != asked)
        {
            // Whatever it ends with later has nowhere to go
            _ = asked.ContinueWith(t => _ = t.Exception, CancellationToken.None, TaskContinuationOptions.OnlyOnFaulted, TaskScheduler.Default);
            throw new Tm1TransportException(
                Tm1TransportException.Phase.Connect,
                true,
                method,
                url,
                new TimeoutException($"The authenticator {Authenticator.Describe()} supplied no credentials within {Timeouts.Login}")
            );
        }
        return await asked.ConfigureAwait(false)
            ?? throw new InvalidOperationException($"The authenticator {Authenticator.Describe()} supplied no credentials");
    }

    private static bool TryLong(JsonElement e, out long value)
    {
        value = 0;
        return e.ValueKind == JsonValueKind.Number ? e.TryGetInt64(out value) : e.ValueKind == JsonValueKind.String && long.TryParse(e.GetString(), out value);
    }

    /// <summary>Sends a request with the session cookie, logging in again once on 401; a second 401
    /// is a <see cref="Tm1AuthenticationException"/> of kind <see cref="Tm1ErrorKind.Unauthenticated"/>.</summary>
    public async Task<Reply> SendAsync(
        string method,
        string url,
        byte[]? content,
        string? contentType,
        IReadOnlyDictionary<string, string> headers,
        string accept,
        TimeSpan? timeout,
        CancellationToken ct
    )
    {
        using var running = Running();
        var used = Current();
        var session = await used.Login.WaitAsync(ct).ConfigureAwait(false);
        for (int attempt = 1; ; attempt++)
        {
            using var request = new HttpRequestMessage(new HttpMethod(method), url);
            Headers(request, accept);
            foreach (var (name, value) in headers)
            {
                if (!name.Equals("Content-Type", StringComparison.OrdinalIgnoreCase))
                {
                    request.Headers.TryAddWithoutValidation(name, value);
                }
            }
            request.Headers.TryAddWithoutValidation("Cookie", $"{_cookieName}={session.Cookie}");
            if (content is not null)
            {
                request.Content = new ByteArrayContent(content);
                request.Content.Headers.ContentType = MediaTypeHeaderValue.Parse(contentType ?? "application/json");
            }
            var reply = await SendRawAsync(request, timeout ?? Timeouts.Request, url, Tm1Request.IsIdempotent(method), ct).ConfigureAwait(false);
            if (reply.Status == 401)
            {
                if (attempt > 1)
                {
                    throw Tm1ApiException.Of(401, Tm1ErrorKind.Unauthenticated, null, method, url);
                }
                used = Relogin(used, SessionCookie(reply, _cookieName));
                session = await used.Login.WaitAsync(ct).ConfigureAwait(false);
                continue;
            }
            return reply;
        }
    }

    /// <summary>Sends a request and reads the whole response. The timeout is an idle timeout, as Java's
    /// (Netty's response timeout): it counts from sending until the headers arrive, then restarts at
    /// each read that brings data, so a large body that keeps arriving isn't cut off.</summary>
    private async Task<Reply> SendRawAsync(HttpRequestMessage request, TimeSpan timeout, string url, bool idempotent, CancellationToken ct)
    {
        using var idle = CancellationTokenSource.CreateLinkedTokenSource(ct);
        idle.CancelAfter(timeout);
        var method = request.Method.Method;
        try
        {
            using var response = await _http.SendAsync(request, HttpCompletionOption.ResponseHeadersRead, idle.Token).ConfigureAwait(false);
            var body = await ReadBodyAsync(response.Content, idle, timeout).ConfigureAwait(false);
            var headers = new Dictionary<string, string>(StringComparer.OrdinalIgnoreCase);
            foreach (var h in response.Headers.Concat(response.Content.Headers))
            {
                headers[h.Key.ToLowerInvariant()] = string.Join(h.Key.Equals("Set-Cookie", StringComparison.OrdinalIgnoreCase) ? "\n" : ", ", h.Value);
            }
            return new Reply((int)response.StatusCode, headers, body);
        }
        catch (OperationCanceledException e) when (!ct.IsCancellationRequested)
        {
            var connectTimeout = ConnectTimeoutCause(e);
            var connect = connectTimeout is not null;
            throw new Tm1TransportException(
                connect ? Tm1TransportException.Phase.Connect : Tm1TransportException.Phase.Response,
                idempotent,
                method,
                url,
                connect ? connectTimeout : new TimeoutException($"nothing received for {timeout}", e)
            );
        }
        catch (Exception e) when (e is HttpRequestException or IOException)
        {
            throw Transport(e, method, url, idempotent);
        }
    }

    private static TimeoutException? ConnectTimeoutCause(Exception error)
    {
        for (var current = error.InnerException; current is not null; current = current.InnerException)
        {
            if (current is TimeoutException t && t.Message.Contains("ConnectTimeout", StringComparison.Ordinal))
            {
                return t;
            }
        }
        return null;
    }

    /// <summary>The body, read piece by piece, restarting <paramref name="idle"/>'s timeout after each
    /// piece. Each wait also ends on <paramref name="idle"/> itself, for a handler's content that
    /// ignores cancellation (one that buffers the whole body first, say).</summary>
    private static async Task<byte[]> ReadBodyAsync(HttpContent content, CancellationTokenSource idle, TimeSpan timeout)
    {
        idle.CancelAfter(timeout);
        var stream = await content.ReadAsStreamAsync(idle.Token).WaitAsync(idle.Token).ConfigureAwait(false);
        await using (stream.ConfigureAwait(false))
        {
            using var body = new MemoryStream();
            var buffer = new byte[81920];
            int read;
            while ((read = await stream.ReadAsync(buffer, idle.Token).AsTask().WaitAsync(idle.Token).ConfigureAwait(false)) > 0)
            {
                idle.CancelAfter(timeout);
                body.Write(buffer, 0, read);
            }
            return body.ToArray();
        }
    }

    /// <summary>A failure to get a response, as Java's <c>Transport.map</c>: before sending (refused,
    /// unknown host, unreachable, TLS handshake) is the connect phase; anything later, the response phase.</summary>
    internal static Tm1TransportException Transport(Exception failure, string method, string url, bool idempotent)
    {
        var connect =
            failure is HttpRequestException
            {
                HttpRequestError: HttpRequestError.ConnectionError or HttpRequestError.NameResolutionError or HttpRequestError.SecureConnectionError,
            };
        for (var t = failure; t is not null && !connect; t = t.InnerException)
        {
            connect =
                t
                    is System.Net.Sockets.SocketException
                        {
                            SocketErrorCode: System.Net.Sockets.SocketError.ConnectionRefused
                                or System.Net.Sockets.SocketError.HostNotFound
                                or System.Net.Sockets.SocketError.HostUnreachable
                                or System.Net.Sockets.SocketError.NetworkUnreachable,
                        }
                        or System.Security.Authentication.AuthenticationException;
        }
        return new Tm1TransportException(
            connect ? Tm1TransportException.Phase.Connect : Tm1TransportException.Phase.Response,
            idempotent,
            method,
            url,
            failure
        );
    }

    private static void Headers(HttpRequestMessage request, string accept)
    {
        request.Headers.TryAddWithoutValidation("OData-Version", "4.0");
        request.Headers.TryAddWithoutValidation("OData-MaxVersion", "4.0");
        request.Headers.TryAddWithoutValidation("Accept", accept);
    }

    /// <summary>The session cookie (<c>TM1SessionId</c> by default) a response sets, unless it expires it (<c>Max-Age=0</c>).</summary>
    internal static string? SessionCookie(Reply reply, string cookieName = Cookie)
    {
        if (!reply.Headers.TryGetValue("set-cookie", out var all))
        {
            return null;
        }
        foreach (var header in all.Split('\n'))
        {
            var parts = header.Split(';').Select(p => p.Trim()).ToArray();
            var eq = parts[0].IndexOf('=');
            if (eq < 0 || parts[0][..eq].Trim() != cookieName)
            {
                continue;
            }
            if (parts.Skip(1).Any(p => p.Replace(" ", "", StringComparison.Ordinal).Equals("max-age=0", StringComparison.OrdinalIgnoreCase)))
            {
                continue;
            }
            return parts[0][(eq + 1)..].Trim().Trim('"');
        }
        return null;
    }

    /// <summary>The server's version, read once per login (TM1 may have been upgraded between them).</summary>
    public Task<Tm1Version> VersionAsync(CancellationToken ct)
    {
        Task<Tm1Version> read;
        lock (_gate)
        {
            var now = Current();
            if (_version is not { } v || v.For != now || v.Read.IsFaulted || v.Read.IsCanceled)
            {
                _version = (ReadVersionAsync(), now);
            }
            read = _version.Value.Read;
        }
        return read.WaitAsync(ct);
    }

    private async Task<string> ReadRawVersionAsync()
    {
        await Task.Yield();
        var url = Root + "Server?$select=ProductVersion";
        var reply = Check(
            "GET",
            url,
            await SendAsync("GET", url, null, null, new Dictionary<string, string>(), Json, null, CancellationToken.None).ConfigureAwait(false)
        );
        try
        {
            using var doc = JsonDocument.Parse(reply.Body);
            var text =
                doc.RootElement.ValueKind == JsonValueKind.Object
                && doc.RootElement.TryGetProperty("ProductVersion", out var v)
                && v.ValueKind == JsonValueKind.String
                    ? v.GetString()
                    : null;
            return text ?? throw new Tm1ProtocolException("TM1 didn't report its ProductVersion", null, "GET", url, null);
        }
        catch (JsonException e)
        {
            throw new Tm1ProtocolException("TM1 didn't report its ProductVersion", null, "GET", url, e);
        }
    }

    private async Task<Tm1Version> ReadVersionAsync() => Tm1Version.Parse(await ReadRawVersionAsync().ConfigureAwait(false));

    /// <summary>What the server's <c>$metadata</c> defines, read once per server and version for
    /// every session built from the same settings.</summary>
    public async Task<Tm1Capabilities> CapabilitiesAsync(CancellationToken ct)
    {
        Tm1Version? version;
        string versionKey;
        IReadOnlyList<Tm1SupportFact> facts;
        if (_checksMetadata)
        {
            version = await VersionAsync(ct).ConfigureAwait(false);
            versionKey = version.ToString();
            facts = Model.Tm1SupportFacts.All;
        }
        else
        {
            versionKey = await ReadRawVersionAsync().WaitAsync(ct).ConfigureAwait(false);
            try
            {
                version = Tm1Version.Parse(versionKey);
            }
            catch (ArgumentException)
            {
                version = null;
            }
            facts = [];
        }
        return await _capabilitiesCache
            .Get(Root, versionKey, async () =>
            {
                var url = Root + "$metadata";
                var reply = Check(
                    "GET",
                    url,
                    await SendAsync("GET", url, null, null, new Dictionary<string, string>(), "application/xml", null, CancellationToken.None)
                        .ConfigureAwait(false)
                );
                try
                {
                    return Tm1Capabilities.Parse(Encoding.UTF8.GetString(reply.Body), version, facts);
                }
                catch (Tm1ProtocolException e)
                {
                    throw new Tm1ProtocolException("TM1 sent $metadata that isn't valid CSDL", null, "GET", url, e);
                }
            })
            .WaitAsync(ct)
            .ConfigureAwait(false);
    }

    /// <summary>Checks calls to features against what the server's version does with them, as the
    /// policy's mode says, as the Java client's <c>Connection.checkSupport</c>: throws the
    /// <see cref="Tm1UnsupportedOperationException"/> of the first feature it refuses, or gives the
    /// warnings for the call, which the listener has heard, each once. Unlike Java's, it logs
    /// nothing: the .NET client never does (see ArchitectureTests), so the listener is the only way to
    /// hear a warning. A conditional feature's setting is read the first time it's needed. A session that
    /// doesn't check capabilities doesn't read <c>$metadata</c> for this either: the facts alone answer. A request's own
    /// features are checked by <see cref="CheckRequestAsync"/>, against the facts alone.</summary>
    internal async Task<IReadOnlyList<Tm1SupportWarning>> CheckSupportAsync(IReadOnlyList<string> features, SupportPolicy policy, CancellationToken ct)
    {
        if (features.Count == 0 || !_checksMetadata)
        {
            return [];
        }
        // A session that doesn't check $metadata doesn't read it for this either: the facts alone answer
        var capabilities = CheckCapabilities ? await CapabilitiesAsync(ct).ConfigureAwait(false) : null;
        var version = capabilities is not null ? capabilities.ProductVersion : await VersionAsync(ct).ConfigureAwait(false);
        var checkedOutcomes = new List<(Tm1Support Support, Tm1SupportOutcome Outcome)>();
        foreach (var feature in features)
        {
            var support = capabilities is not null ? capabilities.Status(feature) : Tm1Support.Of(feature, version, Model.Tm1SupportFacts.All);
            bool? setting = null;
            if (support.Status == Tm1SupportStatus.Conditional && support.Fact?.Condition is { } condition && policy.Mode != Tm1SupportMode.Off)
            {
                setting = await SettingAsync(condition).WaitAsync(ct).ConfigureAwait(false);
            }
            checkedOutcomes.Add((support, policy.Mode.Outcome(support, setting)));
        }
        return Decided(checkedOutcomes, version, policy);
    }

    /// <summary>Checks a request's features before it's sent, as the policy's mode says, as the Java
    /// client's <c>Connection.checkRequest</c>: throws the refusal, or warns. The features are derived
    /// from the request (<see cref="RequestFeatures"/>) and checked against the support facts only, never
    /// <c>$metadata</c>, whose checks the session's prepare step has made. Nothing is read unless a derived
    /// feature could be a fact's; then the version, and <c>$metadata</c> for a write's type (unless the
    /// session doesn't check capabilities: then a write isn't checked). <see cref="Tm1SupportMode.Off"/>
    /// checks nothing.</summary>
    internal async Task CheckRequestAsync(string method, string path, Tm1Operation? operation, Func<byte[]?> body, SupportPolicy policy, CancellationToken ct)
    {
        if (policy.Mode == Tm1SupportMode.Off || !_checksMetadata)
        {
            return;
        }
        // The body is written only for a write whose properties could matter: most requests skip it
        var derived = RequestFeatures.Of(method, path, operation, () => WrittenJson(body()));
        if (!derived.CouldMatch(Model.Tm1SupportFacts.All))
        {
            return;
        }
        Tm1Capabilities? capabilities;
        Tm1Version version;
        try
        {
            capabilities = CheckCapabilities && derived.WriteCouldMatch(Model.Tm1SupportFacts.All) ? await CapabilitiesAsync(ct).ConfigureAwait(false) : null;
            version = await VersionAsync(ct).ConfigureAwait(false);
        }
        catch (Exception) when (!ct.IsCancellationRequested)
        {
            // What the check needs couldn't be read (a transient error, a reply without a version): the
            // request goes out unchecked, as it did before the check, and fails on its own if the server
            // is really gone
            return;
        }
        var checkedOutcomes = new List<(Tm1Support Support, Tm1SupportOutcome Outcome)>();
        foreach (var feature in derived.Features(capabilities).Distinct())
        {
            Tm1Support support;
            try
            {
                support = Tm1Support.Of(feature, version, Model.Tm1SupportFacts.All);
            }
            catch (ArgumentException)
            {
                // Not a feature, such as a property name outside the grammar: nothing to check
                continue;
            }
            bool? setting = null;
            if (support.Status == Tm1SupportStatus.Conditional && support.Fact?.Condition is { } condition)
            {
                setting = await SettingAsync(condition).WaitAsync(ct).ConfigureAwait(false);
            }
            checkedOutcomes.Add((support, policy.Mode.Outcome(support, setting)));
        }
        Decided(checkedOutcomes, version, policy);
    }

    private static JsonElement? WrittenJson(byte[]? body)
    {
        if (body is null)
        {
            return null;
        }
        try
        {
            using var doc = JsonDocument.Parse(body);
            return doc.RootElement.Clone();
        }
        catch (JsonException)
        {
            // Not JSON: there are no properties to check
            return null;
        }
    }

    /// <summary>The refusal of the first refused feature, thrown, or the warnings, which are heard.</summary>
    private static List<Tm1SupportWarning> Decided(
        List<(Tm1Support Support, Tm1SupportOutcome Outcome)> checkedOutcomes,
        Tm1Version? version,
        SupportPolicy policy
    )
    {
        foreach (var (support, outcome) in checkedOutcomes)
        {
            if (outcome == Tm1SupportOutcome.Refuse)
            {
                throw Tm1SupportWarning.Of(support, version).Refusal();
            }
        }
        var warnings = checkedOutcomes.Where(c => c.Outcome == Tm1SupportOutcome.Warn).Select(c => Tm1SupportWarning.Of(c.Support, version)).ToList();
        foreach (var warning in warnings)
        {
            Warn(warning, policy.Listener);
        }
        return warnings;
    }

    private static void Warn(Tm1SupportWarning warning, Action<Tm1SupportWarning>? listener)
    {
        if (listener is null)
        {
            return;
        }
        try
        {
            listener(warning);
        }
        catch (Exception)
        {
            // The caller's listener can't fail the call: the warning is about the call. The client
            // logs nothing (see ArchitectureTests), so there's nowhere else to report it.
        }
    }

    /// <summary>Whether a server setting is on, read from <c>ActiveConfiguration</c> once per session,
    /// with concurrent callers sharing the read: null if it couldn't be read, which isn't tried again.
    /// A setting is off when it's unset (TM1 answers 204), null, false, 0 or empty, and on otherwise:
    /// TM1 12's <c>Administration/LegacyTransactionLog</c> is a duration, such as <c>PT1H</c>.</summary>
    internal Task<bool?> SettingAsync(string path) => _settings.GetOrAdd(path, p => new Lazy<Task<bool?>>(() => ReadSettingAsync(p))).Value;

    private async Task<bool?> ReadSettingAsync(string path)
    {
        await Task.Yield();
        var url = Root + "ActiveConfiguration/" + path;
        try
        {
            var reply = Check(
                "GET",
                url,
                await SendAsync("GET", url, null, null, new Dictionary<string, string>(), Json, null, CancellationToken.None).ConfigureAwait(false)
            );
            if (reply.Status == 204 || reply.Body.Length == 0)
            {
                return false;
            }
            using var doc = JsonDocument.Parse(reply.Body);
            var value = doc.RootElement.ValueKind == JsonValueKind.Object && doc.RootElement.TryGetProperty("value", out var v) ? v : doc.RootElement;
            return IsOn(value);
        }
        catch (Exception)
        {
            // Whatever it was, the setting is unreadable: a check never fails for it (#494)
            return null;
        }
    }

    private static bool IsOn(JsonElement value) =>
        value.ValueKind switch
        {
            JsonValueKind.Null or JsonValueKind.Undefined or JsonValueKind.False => false,
            JsonValueKind.True => true,
            JsonValueKind.Number => value.GetDouble() != 0,
            JsonValueKind.String => value.GetString() is { Length: > 0 },
            _ => true,
        };

    public Reply Check(string method, string url, Reply reply)
    {
        if (reply.Status >= 400)
        {
            throw Tm1ApiException.FromBody(reply.Status, reply.Body, method, url, Classifier);
        }
        if (reply.Status >= 300)
        {
            throw UnexpectedStatus(reply.Status, reply.Headers.GetValueOrDefault("location"), method, url);
        }
        return reply;
    }

    private static Tm1ProtocolException UnexpectedStatus(int status, string? location, string method, string url)
    {
        var message = !string.IsNullOrWhiteSpace(location)
            ? $"TM1 answered with unexpected redirect {status} to {location}"
            : $"TM1 answered with unexpected status {status}";
        return new Tm1ProtocolException(message, null, method, url, null);
    }

    /// <summary>Closes the session on TM1 (waiting for a login under way) and refuses further
    /// requests; closing twice closes once. A session TM1 already dropped (401) is fine.</summary>
    public Task CloseAsync()
    {
        lock (_gate)
        {
            if (_closing is null)
            {
                _closed = true;
                var last = _attempt;
                _attempt = null;
                _closing = SendCloseAsync(last);
            }
            return _closing;
        }
    }

    private async Task SendCloseAsync(Attempt? last)
    {
        await Task.Yield();
        try
        {
            (string Cookie, long Id) session;
            try
            {
                if (last is null)
                {
                    return;
                }
                session = await last.Login.ConfigureAwait(false);
            }
            catch (Exception)
            {
                // Never logged in: nothing to close
                return;
            }
            var url = _closeUrl;
            using var request = new HttpRequestMessage(HttpMethod.Post, url);
            Headers(request, Json);
            request.Headers.TryAddWithoutValidation("Cookie", $"{_cookieName}={session.Cookie}");
            // TM1 sometimes drops the connection that carried a close: don't reuse it
            request.Headers.ConnectionClose = true;
            request.Content = new StringContent("{}", Encoding.UTF8, "application/json");
            var reply = await SendRawAsync(request, Timeouts.Close, url, true, CancellationToken.None).ConfigureAwait(false);
            // 401: the session was already gone (killed, or timed out), which is what close wants
            if (reply.Status >= 400 && reply.Status != 401)
            {
                throw Tm1ApiException.FromBody(reply.Status, reply.Body, "POST", url, Classifier);
            }
            if (reply.Status is >= 300 and < 400)
            {
                throw UnexpectedStatus(reply.Status, reply.Headers.GetValueOrDefault("location"), "POST", url);
            }
        }
        finally
        {
            if (_ownsHttp)
            {
                _http.Dispose();
            }
        }
    }

    /// <summary>The response an async monitor holds once done: TM1 11 sends an
    /// <c>application/http</c> message and drops the monitor once read, while TM1 12 returns the
    /// raw body directly with an <c>Asyncresult</c> status header and keeps the monitor cached
    /// until explicitly deleted (<c>ShouldDeleteMonitor</c> is <c>true</c>).</summary>
    internal static (Reply Result, bool ShouldDeleteMonitor) AsyncReply(Reply polled)
    {
        var isApplicationHttp = false;
        if (polled.Headers.TryGetValue("content-type", out var contentType))
        {
            var semi = contentType.IndexOf(';');
            var mediaType = (semi < 0 ? contentType : contentType[..semi]).Trim();
            isApplicationHttp = mediaType.Equals("application/http", StringComparison.OrdinalIgnoreCase);
        }
        if (!isApplicationHttp && polled.Headers.TryGetValue("asyncresult", out var header))
        {
            var trimmed = header.Trim();
            if (trimmed.Length != 3 || trimmed[0] is < '1' or > '5' || trimmed[1] is < '0' or > '9' || trimmed[2] is < '0' or > '9')
            {
                throw new Tm1ProtocolException("TM1's async monitor sent an invalid Asyncresult status: " + header, null, "GET", "_async", null);
            }
            var code = int.Parse(trimmed, System.Globalization.CultureInfo.InvariantCulture);
            return (new Reply(code, polled.Headers, polled.Body), true);
        }
        return (AsyncResult(polled.Body), false);
    }

    internal static Dictionary<string, string> MergePrefer(IReadOnlyDictionary<string, string> headers, TimeSpan? wait)
    {
        var merged = new Dictionary<string, string>();
        var kept = new List<string>();
        foreach (var (name, value) in headers)
        {
            if (name.Equals("Prefer", StringComparison.OrdinalIgnoreCase))
            {
                foreach (var raw in SplitPreferTokens(value))
                {
                    var semi = raw.IndexOf(';');
                    var main = (semi < 0 ? raw : raw[..semi]).Trim();
                    var eq = main.IndexOf('=');
                    var tokenName = (eq < 0 ? main : main[..eq]).Trim();
                    if (
                        tokenName.Length > 0
                        && !tokenName.Equals("respond-async", StringComparison.OrdinalIgnoreCase)
                        && !tokenName.Equals("wait", StringComparison.OrdinalIgnoreCase)
                    )
                    {
                        kept.Add(raw);
                    }
                }
            }
            else
            {
                merged[name] = value;
            }
        }
        kept.Add("respond-async");
        if (wait is { } w)
        {
            kept.Add(FormattableString.Invariant($"wait={w.Ticks / TimeSpan.TicksPerSecond}"));
        }
        merged["Prefer"] = string.Join(", ", kept);
        return merged;
    }

    private static List<string> SplitPreferTokens(string header)
    {
        var tokens = new List<string>();
        var current = new StringBuilder();
        var inQuotes = false;
        var escaped = false;
        foreach (var c in header)
        {
            if (escaped)
            {
                current.Append(c);
                escaped = false;
            }
            else if (c == '\\' && inQuotes)
            {
                current.Append(c);
                escaped = true;
            }
            else if (c == '"')
            {
                current.Append(c);
                inQuotes = !inQuotes;
            }
            else if (c == ',' && !inQuotes)
            {
                var token = current.ToString().Trim();
                if (token.Length > 0)
                {
                    tokens.Add(token);
                }
                current.Clear();
            }
            else
            {
                current.Append(c);
            }
        }
        var last = current.ToString().Trim();
        if (last.Length > 0)
        {
            tokens.Add(last);
        }
        return tokens;
    }

    /// <summary>The response an async monitor holds once done: an <c>application/http</c> message,
    /// whose body TM1 gzips when the request accepted gzip.</summary>
    internal static Reply AsyncResult(byte[] message)
    {
        var text = Encoding.Latin1.GetString(message);
        var end = text.IndexOf("\r\n\r\n", StringComparison.Ordinal);
        var head = end < 0 ? text : text[..end];
        var lines = head.Split("\r\n");
        var status = lines[0].Split(' ', 3);
        if (status.Length < 2 || !status[0].StartsWith("HTTP/", StringComparison.Ordinal) || !int.TryParse(status[1], out var code))
        {
            throw new Tm1ProtocolException("TM1's async result isn't an HTTP message: " + lines[0], null, "GET", "_async", null);
        }
        var headers = new Dictionary<string, string>(StringComparer.OrdinalIgnoreCase);
        foreach (var line in lines.Skip(1))
        {
            var colon = line.IndexOf(':');
            if (colon > 0)
            {
                headers[line[..colon].Trim().ToLowerInvariant()] = line[(colon + 1)..].Trim();
            }
        }
        var body = end < 0 ? [] : message[(end + 4)..];
        if (headers.TryGetValue("content-encoding", out var enc) && enc.Equals("gzip", StringComparison.OrdinalIgnoreCase) && body.Length > 0)
        {
            using var gz = new GZipStream(new MemoryStream(body), CompressionMode.Decompress);
            using var output = new MemoryStream();
            gz.CopyTo(output);
            body = output.ToArray();
        }
        return new Reply(code, headers, body);
    }
}

/// <summary>Capabilities read from <c>$metadata</c>, once per server and version, shared by the
/// sessions built from one set of settings. A failed read isn't kept.</summary>
internal sealed class CapabilitiesCache
{
    private readonly ConcurrentDictionary<string, Lazy<Task<Tm1Capabilities>>> _byServer = new();

    public Task<Tm1Capabilities> Get(string serviceRoot, Tm1Version version, Func<Task<Tm1Capabilities>> fetch) => Get(serviceRoot, version.ToString(), fetch);

    public Task<Tm1Capabilities> Get(string serviceRoot, string versionKey, Func<Task<Tm1Capabilities>> fetch)
    {
        var key = serviceRoot + " " + versionKey;
        var entry = _byServer.GetOrAdd(key, _ => new Lazy<Task<Tm1Capabilities>>(() => Task.Run(fetch)));
        var task = entry.Value;
        task.ContinueWith(
            _ => _byServer.TryRemove(new KeyValuePair<string, Lazy<Task<Tm1Capabilities>>>(key, entry)),
            CancellationToken.None,
            TaskContinuationOptions.OnlyOnFaulted | TaskContinuationOptions.ExecuteSynchronously,
            TaskScheduler.Default
        );
        return task;
    }
}
