// SPDX-License-Identifier: Apache-2.0

using System;
using System.Collections.Concurrent;
using System.Collections.Generic;
using System.Linq;
using System.Net;
using System.Net.Http;
using System.Text.Json;
using System.Text.RegularExpressions;
using System.Threading;
using System.Threading.Tasks;
using Skipcheck.Tm1.Client.Errors;
using Skipcheck.Tm1.Client.OData;

namespace Skipcheck.Tm1.Client.Tests.Live;

/// <summary>The Java client's <c>Tm1SessionAsyncTm1Test</c>: a process run asynchronously, and stopped by cancelling.</summary>
public class Tm1SessionAsyncLiveTests
{
    private static readonly TimeSpan Wait = TimeSpan.FromSeconds(60);

    [Tm1Fact]
    public async Task RunsAProcessAndReadsACollectionThroughTheMonitor()
    {
        await using var tm1 = Live.Client();
        var async = tm1.WithAsync(TimeSpan.FromMilliseconds(200));
        var process = "tm1-client-" + Guid.NewGuid().ToString("N")[..8];
        await tm1.Session.ExecuteAsync(CreateProcess(process, "x = 1;\n"));
        try
        {
            var result = await async.Session.ExecuteAsync(Execute(process)).WaitAsync(Wait);
            Assert.Equal("CompletedSuccessfully", result.GetProperty("ProcessExecuteStatusCode").GetString());
            Assert.NotEmpty(
                await async.Session.StreamAsync(Tm1Request.List<JsonElement>(ODataPath.Of("Cubes"), ODataQuery.None().Select("Name"))).ToListAsync()
            );
        }
        finally
        {
            await tm1.Session.ExecuteAsync(Tm1Request.Delete(ODataPath.Of("Processes").Key(process)));
        }
    }

    [Tm1Fact]
    public async Task WaitsBeforeGoingAsyncWhenRequested()
    {
        await using var tm1 = Live.Client();
        var fast = "tm1-client-" + Guid.NewGuid().ToString("N")[..8];
        var slow = "tm1-client-" + Guid.NewGuid().ToString("N")[..8];
        try
        {
            await tm1.Session.ExecuteAsync(CreateProcess(fast, "x = 1;\n"));
            await tm1.Session.ExecuteAsync(CreateProcess(slow, "Sleep(2000);\n"));
            var longWait = tm1.WithAsync(TimeSpan.FromMilliseconds(200), TimeSpan.FromSeconds(10));
            var fastResult = await longWait.Session.ExecuteAsync(Execute(fast)).WaitAsync(Wait);
            Assert.Equal("CompletedSuccessfully", fastResult.GetProperty("ProcessExecuteStatusCode").GetString());

            var shortWait = tm1.WithAsync(TimeSpan.FromMilliseconds(200), TimeSpan.FromSeconds(1));
            var slowResult = await shortWait.Session.ExecuteAsync(Execute(slow)).WaitAsync(Wait);
            Assert.Equal("CompletedSuccessfully", slowResult.GetProperty("ProcessExecuteStatusCode").GetString());
        }
        finally
        {
            await LiveModel.Quietly(() => tm1.Session.ExecuteAsync(Tm1Request.Delete(ODataPath.Of("Processes").Key(fast))));
            await LiveModel.Quietly(() => tm1.Session.ExecuteAsync(Tm1Request.Delete(ODataPath.Of("Processes").Key(slow))));
        }
    }

    [Tm1Fact]
    public async Task StopsTheWorkOnTm1WhenCancelled()
    {
        await using var tm1 = Live.Client();
        var async = tm1.WithAsync(TimeSpan.FromMilliseconds(200));
        var process = "tm1-client-" + Guid.NewGuid().ToString("N")[..8];
        await tm1.Session.ExecuteAsync(CreateProcess(process, "i = 0;\nWhile(i < 300000000);\n  i = i + 1;\nEnd;\n"));
        try
        {
            using var cancel = new CancellationTokenSource();
            var run = async.Session.ExecuteAsync(Execute(process), cancel.Token);
            Assert.True(await WaitFor(tm1, process, true), "the process runs");
            cancel.Cancel();
            await Assert.ThrowsAnyAsync<OperationCanceledException>(() => run);
            Assert.True(await WaitFor(tm1, process, false), "cancelling deleted the monitor, which stopped it");
        }
        finally
        {
            await WaitFor(tm1, process, false);
            await tm1.Session.ExecuteAsync(Tm1Request.Delete(ODataPath.Of("Processes").Key(process)));
        }
    }

    private static readonly Regex AsyncMonitor = new(@"_async\([^/?#]*\)", RegexOptions.Compiled);

    private sealed class MonitorSpyHandler(HttpMessageHandler inner, ConcurrentQueue<string> polledMonitors, ConcurrentQueue<string> deletedMonitors)
        : DelegatingHandler(inner)
    {
        protected override Task<HttpResponseMessage> SendAsync(HttpRequestMessage request, CancellationToken cancellationToken)
        {
            var url = request.RequestUri?.AbsoluteUri;
            if (url is not null && url.Contains("_async(", StringComparison.Ordinal))
            {
                if (request.Method == HttpMethod.Get)
                {
                    polledMonitors.Enqueue(url);
                }
                else if (request.Method == HttpMethod.Delete)
                {
                    deletedMonitors.Enqueue(url);
                }
            }
            return base.SendAsync(request, cancellationToken);
        }
    }

    [Tm1Fact]
    public async Task UnwrapsErrorsAndDeletesCompletedV12Monitors()
    {
        var polledMonitors = new ConcurrentQueue<string>();
        var deletedMonitors = new ConcurrentQueue<string>();
        var inner = new SocketsHttpHandler
        {
            UseCookies = false,
            AllowAutoRedirect = false,
            AutomaticDecompression = DecompressionMethods.All,
        };
        if (string.Equals(Environment.GetEnvironmentVariable("TM1_VERIFY"), "false", StringComparison.OrdinalIgnoreCase))
        {
            inner.SslOptions.RemoteCertificateValidationCallback = (_, _, _, _) => true;
        }
        using var spyHandler = new MonitorSpyHandler(inner, polledMonitors, deletedMonitors);
        await using var spying = Live.Builder(handler: spyHandler).Build();
        var asyncSpy = spying.WithAsync(TimeSpan.FromMilliseconds(200));

        var badMdx = Tm1Request.Post<JsonElement>(
            ODataPath.Of("ExecuteMDX"),
            new Dictionary<string, object?> { ["MDX"] = "SELECT {INVALID_SYNTAX} ON 0 FROM [zz_no_such_cube]" }
        );
        var error = await Assert.ThrowsAsync<Tm1BadRequestException>(() => asyncSpy.Session.ExecuteAsync(badMdx).WaitAsync(Wait));
        Assert.NotNull(error.Error);
        Assert.NotEmpty(polledMonitors);

        var cubes = await asyncSpy.Cubes.ListAsync(ODataQuery.None().Select("Name")).ToListAsync();
        Assert.NotEmpty(cubes);

        if (await ServerAssumptions.IsV12Async(spying))
        {
            var deletedList = deletedMonitors.ToArray();
            Assert.NotEmpty(deletedList);
            foreach (var deleted in deletedList)
            {
                var match = AsyncMonitor.Match(deleted);
                Assert.True(match.Success, $"deleted monitor URL: {deleted}");
                await Assert.ThrowsAsync<Tm1NotFoundException>(() =>
                    spying.Session.ExecuteAsync(Tm1Request.Get<JsonElement>(ODataPath.Link(match.Value))).WaitAsync(Wait)
                );
            }
        }
    }

    internal static Tm1Request<NoContent> CreateProcess(string name, string prolog) =>
        Tm1Request.Post(ODataPath.Of("Processes"), new Dictionary<string, object?> { ["Name"] = name, ["PrologProcedure"] = prolog });

    internal static Tm1Request<JsonElement> Execute(string process) =>
        Tm1Request.Post<JsonElement>(ODataPath.Of("Processes").Key(process).Action("tm1.ExecuteWithReturn"), null);

    /// <summary>Waits up to 30 s for a thread (v11) or job (v12) running <paramref name="process"/> to be there, or gone.</summary>
    private static async Task<bool> WaitFor(Tm1Client tm1, string process, bool running)
    {
        var v12 = await ServerAssumptions.IsV12Async(tm1);
        for (int i = 0; i < 150; i++)
        {
            var found = v12
                ? await tm1
                    .Session.StreamAsync(Tm1Request.List<JsonElement>(ODataPath.Of("Jobs")))
                    .AnyAsync(j =>
                        j.TryGetProperty("Description", out var d)
                        && d.ValueKind == JsonValueKind.String
                        && d.GetString()!.Contains($"Processes('{process}')", StringComparison.Ordinal)
                    )
                : await tm1
                    .Session.StreamAsync(Tm1Request.List<JsonElement>(ODataPath.Of("Threads")))
                    .AnyAsync(t =>
                        t.TryGetProperty("Function", out var f)
                        && f.ValueKind == JsonValueKind.String
                        && f.GetString()!.Contains($"Processes('{process}')", StringComparison.Ordinal)
                    );
            if (found == running)
            {
                return true;
            }
            await Task.Delay(200);
        }
        return false;
    }
}
