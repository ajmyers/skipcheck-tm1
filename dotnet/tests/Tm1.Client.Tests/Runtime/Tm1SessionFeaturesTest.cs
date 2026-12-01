// SPDX-License-Identifier: Apache-2.0

using System;
using System.Collections.Concurrent;
using System.Collections.Generic;
using System.IO;
using System.Linq;
using System.Net.Http;
using System.Text.Json;
using System.Threading.Tasks;
using Skipcheck.Tm1.Client.Errors;
using Skipcheck.Tm1.Client.OData;
using Skipcheck.Tm1.Client.Session;
using Skipcheck.Tm1.Client.Version;

namespace Skipcheck.Tm1.Client.Tests.Runtime;

/// <summary>The Java client's <c>Tm1SessionFeaturesTest</c>: each request's features, derived from the
/// request and checked before it's sent (#506), against a scripted TM1 12.6.7 and the generated
/// facts.</summary>
public class Tm1SessionFeaturesTest
{
    private const string VersionKey = "GET Server?$select=ProductVersion";

    private readonly ScriptedTm1 _tm1 = new ScriptedTm1()
        .On(VersionKey, _ => ScriptedTm1.Json(200, "{\"ProductVersion\":\"12.6.7\"}"))
        .On("GET $metadata", _ => Xml(File.ReadAllText(Repo.SnapshotFor("12.6.0"))))
        .On("GET ActiveConfiguration/Administration/LegacyTransactionLog", _ => ScriptedTm1.Status(204))
        .On("GET Threads", _ => ScriptedTm1.Json(200, "{\"value\":[]}"))
        .On("GET Cubes", _ => ScriptedTm1.Json(200, "{\"value\":[]}"))
        .On("PATCH Users('alice')", _ => ScriptedTm1.Status(204))
        .On("PATCH StaticConfiguration", _ => ScriptedTm1.Status(204))
        .On("POST Cubes('Sales')/tm1.Unload", _ => ScriptedTm1.Status(204));

    private readonly ConcurrentQueue<Tm1SupportWarning> _heard = new();

    private static Tm1Request<NoContent> PatchUser() =>
        Tm1Request.Patch(ODataPath.Of("Users").Key("alice"), new Dictionary<string, object?> { ["Enabled"] = false });

    [Fact]
    public async Task SendsAReadThatAnswersWithNothingAndWarns()
    {
        var session = _tm1.Session(b => b.OnWarning(_heard.Enqueue));
        Assert.Empty(await session.StreamAsync(Tm1Request.List<JsonElement>(ODataPath.Of("Threads"))).ToListAsync());
        Assert.Single(_tm1.Requests("GET Threads"));
        var warning = Assert.Single(_heard);
        Assert.Equal(("EntitySet Threads", Tm1SupportStatus.Inert), (warning.Feature, warning.Status));
    }

    [Fact]
    public async Task RefusesAWriteTheVersionRejectsWithoutSendingIt()
    {
        var refusal = await Assert.ThrowsAsync<Tm1UnsupportedOperationException>(() => _tm1.Session().ExecuteAsync(PatchUser()));
        Assert.Equal("Patch User/Enabled", refusal.Missing);
        Assert.Empty(_tm1.Requests("PATCH Users('alice')"));
    }

    [Fact]
    public async Task WarnsAboutANestedSettingTheVersionDrops()
    {
        var session = _tm1.Session(b => b.OnWarning(_heard.Enqueue));
        var patch = new Dictionary<string, object?> { ["Administration"] = new Dictionary<string, object?> { ["StartupChores"] = "Nightly" } };
        await session.ExecuteAsync(Tm1Request.Patch(ODataPath.Of("StaticConfiguration"), patch));
        Assert.Single(_tm1.Requests("PATCH StaticConfiguration"));
        Assert.Equal(["Patch ServerSettings/Administration/StartupChores"], _heard.Select(w => w.Feature));
    }

    [Fact]
    public async Task RefusesAnOperationTheVersionRefuses()
    {
#pragma warning disable CS0618 // Unload is deprecated in TM1 schema 12.0.0, and refused
        var unload = Tm1Request.Post(ODataPath.Of("Cubes").Key("Sales").Action("tm1.Unload"), null).Requires(Model.Tm1Operations.CubeUnload);
#pragma warning restore CS0618
        var refusal = await Assert.ThrowsAsync<Tm1UnsupportedOperationException>(() => _tm1.Session().ExecuteAsync(unload));
        Assert.Equal("Action Cube/Unload", refusal.Missing);
        Assert.Empty(_tm1.Requests("POST Cubes('Sales')/tm1.Unload"));
    }

    [Fact]
    public async Task SendsEverythingWhenOff()
    {
        var session = _tm1.Session(b => b.SupportMode(Tm1SupportMode.Off).OnWarning(_heard.Enqueue));
        await session.ExecuteAsync(PatchUser());
        Assert.Single(_tm1.Requests("PATCH Users('alice')"));
        Assert.Empty(_heard);
    }

    [Fact]
    public async Task ReadsNothingWhenNoFactCouldMatch()
    {
        await _tm1.Session().StreamAsync(Tm1Request.List<JsonElement>(ODataPath.Of("Cubes"))).ToListAsync();
        Assert.Empty(_tm1.Requests(VersionKey));
        Assert.Empty(_tm1.Requests("GET $metadata"));
    }

    [Fact]
    public async Task SendsARequestUncheckedWhenWhatTheCheckNeedsCantBeRead()
    {
        _tm1.On(VersionKey, _ => ScriptedTm1.Json(503, "{\"error\":{\"code\":\"\",\"message\":\"Busy\"}}"));
        var session = _tm1.Session(b => b.OnWarning(_heard.Enqueue));
        Assert.Empty(await session.StreamAsync(Tm1Request.List<JsonElement>(ODataPath.Of("Threads"))).ToListAsync());
        Assert.Single(_tm1.Requests("GET Threads"));
        Assert.Empty(_heard);
    }

    [Fact]
    public async Task ABatchedCallIsCheckedAsTheViewThatQueuedItSays()
    {
        _tm1.On("POST $batch", _ => ScriptedTm1.Json(200, "{\"responses\":[{\"id\":\"1\",\"status\":204}]}"));
        var batch = _tm1.Session().Batch();
        var sent = batch.Session.WithSupportMode(Tm1SupportMode.Off).ExecuteAsync(PatchUser());
        await batch.RunAsync();
        await sent;
        Assert.Contains("Users", Assert.Single(_tm1.Requests("POST $batch")).Text, StringComparison.Ordinal);
    }

    [Fact]
    public async Task SendsACallUnderAReadFactThatIsntARead()
    {
        _tm1.On("POST Threads('7')/tm1.CancelOperation", _ => ScriptedTm1.Status(204));
        var session = _tm1.Session(b => b.SupportMode(Tm1SupportMode.Strict));
        await session.ExecuteAsync(Tm1Request.Post(ODataPath.Of("Threads").Key("7").Action("tm1.CancelOperation"), null));
        Assert.Single(_tm1.Requests("POST Threads('7')/tm1.CancelOperation"));
    }

    [Fact]
    public async Task FailsOnlyTheRefusedEntryOfABatch()
    {
        _tm1.On("POST $batch", _ =>
            ScriptedTm1.Json(
                200,
                "{\"responses\":[{\"id\":\"1\",\"status\":200,\"body\":{\"value\":[]}},{\"id\":\"2\",\"status\":200,\"body\":{\"value\":[]}}]}"
            )
        );
        var batch = _tm1.Session().Batch();
        var refused = batch.Session.ExecuteAsync(PatchUser());
        var cubes = batch.Session.StreamAsync(Tm1Request.List<JsonElement>(ODataPath.Of("Cubes"))).ToListAsync().AsTask();
        await batch.RunAsync();
        await Assert.ThrowsAsync<Tm1UnsupportedOperationException>(() => refused);
        Assert.Empty(await cubes);
        var sent = Assert.Single(_tm1.Requests("POST $batch")).Text;
        Assert.Contains("Cubes", sent, StringComparison.Ordinal);
        Assert.DoesNotContain("Users", sent, StringComparison.Ordinal);
    }

    private static HttpResponseMessage Xml(string body)
    {
        var response = ScriptedTm1.Text(body);
        response.Content.Headers.ContentType = new System.Net.Http.Headers.MediaTypeHeaderValue("application/xml");
        return response;
    }
}
