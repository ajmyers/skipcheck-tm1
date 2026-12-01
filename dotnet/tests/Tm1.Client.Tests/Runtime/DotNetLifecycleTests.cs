// SPDX-License-Identifier: Apache-2.0

using System;
using System.Collections.Generic;
using System.Net.Http;
using System.Text.Json;
using System.Threading;
using System.Threading.Tasks;
using Skipcheck.Tm1.Client.Errors;
using Skipcheck.Tm1.Client.OData;
using Skipcheck.Tm1.Client.Session;

namespace Skipcheck.Tm1.Client.Tests.Runtime;

/// <summary>.NET-specific lifecycle tests: <c>IAsyncDisposable</c> (<c>await using</c>) idempotency
/// and caller-owned <see cref="HttpMessageHandler"/> preservation across <see cref="Tm1Session"/>,
/// <see cref="Tm1Client"/>, and <see cref="Tm1SessionPool"/>.</summary>
public class DotNetLifecycleTests
{
    private static readonly Tm1Request<JsonElement> Server = Tm1Request.Get<JsonElement>(ODataPath.Of("Server"), ODataQuery.None().Select("Name"));

    private sealed class TrackingHandler : DelegatingHandler
    {
        private readonly ScriptedTm1 _scripted;

        public TrackingHandler()
            : this(new ScriptedTm1().On("GET Server?$select=Name", _ => ScriptedTm1.Json(200, "{\"Name\":\"tm1\"}"))) { }

        private TrackingHandler(ScriptedTm1 scripted)
            : base(scripted) => _scripted = scripted;

        public bool Disposed { get; private set; }

        public IReadOnlyList<ScriptedTm1.Request> Requests(string key) => _scripted.Requests(key);

        public IReadOnlyList<ScriptedTm1.Request> AllRequests() => _scripted.Requests();

        protected override Task<HttpResponseMessage> SendAsync(HttpRequestMessage request, CancellationToken cancellationToken)
        {
            ObjectDisposedException.ThrowIf(Disposed, this);
            return base.SendAsync(request, cancellationToken);
        }

        protected override void Dispose(bool disposing)
        {
            Disposed = true;
            base.Dispose(disposing);
        }
    }

    [Fact]
    public async Task SessionDisposeAsyncIsIdempotentAndPreservesCallerOwnedHandler()
    {
        using var handler = new TrackingHandler();
        var session = Tm1Session.Builder().BaseUrl(ScriptedTm1.Root).BasicAuth("admin", "apple").HttpHandler(handler).Build();

        await using (session)
        {
            Assert.Equal("tm1", (await session.ExecuteAsync(Server)).GetProperty("Name").GetString());
        }
        // Second dispose is a no-op
        await session.DisposeAsync();
        await session.CloseAsync();

        Assert.True(session.IsClosed());
        Assert.Single(handler.Requests(ScriptedTm1.Close));
        Assert.False(handler.Disposed);

        // Caller-owned handler remains usable by a subsequent session
        await using var second = Tm1Session.Builder().BaseUrl(ScriptedTm1.Root).BasicAuth("admin", "apple").HttpHandler(handler).Build();
        Assert.Equal("tm1", (await second.ExecuteAsync(Server)).GetProperty("Name").GetString());
        Assert.False(handler.Disposed);
    }

    [Fact]
    public async Task SessionDisposeAsyncSendsNothingWhenNeverLoggedIn()
    {
        using var handler = new TrackingHandler();
        await using (var session = Tm1Session.Builder().BaseUrl(ScriptedTm1.Root).BasicAuth("admin", "apple").HttpHandler(handler).Build())
        {
            Assert.False(session.IsClosed());
        }
        Assert.Empty(handler.AllRequests());
        Assert.False(handler.Disposed);
    }

    [Fact]
    public async Task ClientDisposeAsyncClosesSessionOnceAndPreservesCallerOwnedHandler()
    {
        using var handler = new TrackingHandler();
        var client = Tm1Client.Builder().BaseUrl(ScriptedTm1.Root).BasicAuth("admin", "apple").HttpHandler(handler).Build();

        await using (client)
        {
            Assert.Equal("tm1", (await client.Session.ExecuteAsync(Server)).GetProperty("Name").GetString());
        }
        await client.DisposeAsync();

        Assert.True(client.Session.IsClosed());
        Assert.Single(handler.Requests(ScriptedTm1.Close));
        Assert.False(handler.Disposed);
        await Assert.ThrowsAsync<Tm1SessionClosedException>(() => client.Session.ExecuteAsync(Server));
    }

    [Fact]
    public async Task PoolDisposeAsyncClosesEveryPooledSessionOnceAndPreservesCallerOwnedHandler()
    {
        using var handler = new TrackingHandler();
        var pool = Tm1SessionPool.Builder(Tm1Session.Builder().BaseUrl(ScriptedTm1.Root).BasicAuth("admin", "apple").HttpHandler(handler)).Build();

        Tm1Session alice;
        Tm1Session bob;
        await using (pool)
        {
            alice = pool.Session(Tm1Identity.Impersonating("alice"));
            bob = pool.Session(Tm1Identity.Impersonating("bob"));
            await alice.ExecuteAsync(Server);
            await bob.ExecuteAsync(Server);
        }
        await pool.DisposeAsync();
        await pool.CloseAsync();

        Assert.True(alice.IsClosed());
        Assert.True(bob.IsClosed());
        Assert.Equal(2, handler.Requests(ScriptedTm1.Close).Count);
        Assert.False(handler.Disposed);
        Assert.Throws<Tm1SessionClosedException>(() => pool.Session(Tm1Identity.Impersonating("carol")));
    }

    [Fact]
    public async Task SessionWithInternallyOwnedHandlerDisposesCleanlyWithoutErrors()
    {
        await using var session = Tm1Session.Builder().BaseUrl("http://127.0.0.1:1/api/v1/").BasicAuth("admin", "apple").Build();
        // Dispose without logging in exercises closing the internally owned SocketsHttpHandler
        await session.DisposeAsync();
        await session.DisposeAsync();
        Assert.True(session.IsClosed());
    }
}
