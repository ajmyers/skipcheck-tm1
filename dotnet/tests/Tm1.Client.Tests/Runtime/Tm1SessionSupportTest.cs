// SPDX-License-Identifier: Apache-2.0

using System;
using System.Collections.Concurrent;
using System.Collections.Generic;
using System.IO;
using System.Linq;
using System.Net.Http;
using System.Threading.Tasks;
using Skipcheck.Tm1.Client.Errors;
using Skipcheck.Tm1.Client.Session;
using Skipcheck.Tm1.Client.Version;

namespace Skipcheck.Tm1.Client.Tests.Runtime;

/// <summary>The Java client's <c>Tm1SessionSupportTest</c>: checking calls to features through the
/// session, by its support mode, against a scripted TM1 12.6.7 and the generated facts.</summary>
public class Tm1SessionSupportTest
{
    private const string Setting = "GET ActiveConfiguration/Administration/LegacyTransactionLog";
    private const string Threads = "EntitySet Threads";
    private const string LogEntries = "EntitySet TransactionLogEntries";

    private readonly ScriptedTm1 _tm1 = new ScriptedTm1()
        .On("GET Server?$select=ProductVersion", _ => ScriptedTm1.Json(200, "{\"ProductVersion\":\"12.6.7\"}"))
        .On("GET $metadata", _ => Xml(File.ReadAllText(Repo.SnapshotFor("12.6.0"))));

    private readonly ConcurrentQueue<Tm1SupportWarning> _heard = new();

    [Fact]
    public async Task WarnsTheListenerOfEachCallAboutWhatIsLost()
    {
        var session = _tm1.Session(b => b.OnWarning(_heard.Enqueue));
        Assert.Equal(Tm1SupportMode.Warn, session.SupportMode());
        var warning = Assert.Single(await session.CheckSupportAsync([Threads, "EntitySet Cubes"]));
        Assert.Equal(new Tm1SupportWarning(Threads, Tm1SupportStatus.Inert, Tm1Version.Parse("12.6.7"), warning.Reason, "EntitySet Jobs", null, true), warning);
        Assert.Single(await session.CheckSupportAsync([Threads]));
        Assert.Equal([Threads, Threads], _heard.Select(w => w.Feature));
    }

    [Fact]
    public async Task RefusesWhatTheVersionRejectsWithoutWarning()
    {
        var session = _tm1.Session(b => b.OnWarning(_heard.Enqueue));
        var refusal = await Assert.ThrowsAsync<Tm1UnsupportedOperationException>(() => session.CheckSupportAsync([Threads, "Patch User/Enabled"]));
        Assert.Equal("Patch User/Enabled", refusal.Missing);
        Assert.Empty(_heard); // a refused call isn't warned about
    }

    [Fact]
    public async Task EachViewHoldsCallsAsItsModeSays()
    {
        var session = _tm1.Session(b => b.SupportMode(Tm1SupportMode.Strict));
        await Assert.ThrowsAsync<Tm1UnsupportedOperationException>(() => session.CheckSupportAsync([Threads]));
        var off = session.WithSupportMode(Tm1SupportMode.Off).WithOnWarning(_heard.Enqueue);
        Assert.Equal(Tm1SupportMode.Off, off.SupportMode());
        Assert.Equal(Tm1SupportMode.Off, off.WithSandbox("Mine").SupportMode()); // other views keep it
        Assert.Empty(await off.CheckSupportAsync([Threads, "Patch User/Enabled"]));
        Assert.Empty(_heard);
        // $metadata isn't out of date: what it lacks is refused in every mode
        var refusal = await Assert.ThrowsAsync<Tm1UnsupportedOperationException>(() => off.CheckSupportAsync(["EntitySet Bananas"]));
        Assert.Equal("EntitySet Bananas", refusal.Missing);
    }

    [Fact]
    public async Task ReadsAConditionalSettingOncePerSession()
    {
        _tm1.On(Setting, _ => ScriptedTm1.Status(204));
        var session = _tm1.Session();
        var both = await Task.WhenAll(session.CheckSupportAsync([LogEntries]), session.WithSandbox("Mine").CheckSupportAsync([LogEntries]));
        var warning = Assert.Single(both[0]);
        Assert.Equal(Tm1SupportStatus.Conditional, warning.Status);
        Assert.Equal("Administration/LegacyTransactionLog", warning.Condition);
        Assert.Single(both[1]);
        // Off, it answers with nothing
        await Assert.ThrowsAsync<Tm1UnsupportedOperationException>(() => session.WithSupportMode(Tm1SupportMode.Strict).CheckSupportAsync([LogEntries]));
        Assert.Single(_tm1.Requests(Setting));
    }

    [Fact]
    public async Task SendsAConditionalFeatureWhoseSettingIsOn()
    {
        _tm1.On(Setting, _ => ScriptedTm1.Json(200, "{\"value\":\"PT1H\"}"));
        Assert.Empty(await _tm1.Session(b => b.SupportMode(Tm1SupportMode.Strict)).CheckSupportAsync([LogEntries]));
    }

    [Fact]
    public async Task OnlyWarnsOfASettingItCantRead()
    {
        _tm1.On(Setting, _ => ScriptedTm1.Json(403, "{\"error\":{\"code\":\"\",\"message\":\"No\"}}"));
        var session = _tm1.Session(b => b.SupportMode(Tm1SupportMode.Strict));
        Assert.Single(await session.CheckSupportAsync([LogEntries]));
        Assert.Single(await session.CheckSupportAsync([LogEntries]));
        Assert.Single(_tm1.Requests(Setting)); // not tried again
    }

    [Fact]
    public async Task AListenerThatThrowsDoesntFailTheCall()
    {
        var session = _tm1.Session(b => b.OnWarning(_ => throw new InvalidOperationException("listener bug")));
        Assert.Single(await session.CheckSupportAsync([Threads]));
    }

    [Fact]
    public async Task ChecksNothingWithoutFeatures()
    {
        Assert.Empty(await _tm1.Session().CheckSupportAsync([]));
        Assert.Empty(_tm1.Requests("GET $metadata"));
    }

    [Fact]
    public async Task AnswersFromTheFactsAloneWithoutCheckingCapabilities()
    {
        var session = _tm1.Session(b => b.CheckCapabilities(false));
        Assert.Equal(Tm1SupportStatus.Inert, Assert.Single(await session.CheckSupportAsync([Threads])).Status);
        Assert.Empty(_tm1.Requests("GET $metadata"));
    }

    private static HttpResponseMessage Xml(string body)
    {
        var response = ScriptedTm1.Text(body);
        response.Content.Headers.ContentType = new System.Net.Http.Headers.MediaTypeHeaderValue("application/xml");
        return response;
    }
}
