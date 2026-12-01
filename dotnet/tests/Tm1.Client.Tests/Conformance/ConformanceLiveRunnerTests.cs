// SPDX-License-Identifier: Apache-2.0

using System.IO;
using System.Linq;
using System.Net;
using System.Text.Json;
using System.Text.Json.Nodes;
using System.Text.RegularExpressions;
using System.Threading.Tasks;

namespace Skipcheck.Tm1.Client.Tests.Conformance;

/// <summary>The live conformance runner, offline: the cubes scenario against a fake TM1 that
/// answers as TM1 would, writing traffic without the session's own requests.</summary>
public class ConformanceLiveRunnerTests
{
    private static FakeTm1 Fake(System.Collections.Generic.IReadOnlyDictionary<string, string> names) =>
        new()
        {
            Respond = r =>
            {
                var get = Regex.Match(r.Target, @"^Cubes\('([^']*)'\)(\?.*)?$");
                if (r.Method == "POST" && r.Target is "Dimensions" or "Cubes")
                {
                    return FakeTm1.Json(
                        new System.Collections.Generic.Dictionary<string, object?> { ["Name"] = r.Json.GetProperty("Name").GetString() },
                        HttpStatusCode.Created
                    );
                }
                if (r.Method == "GET" && get.Success)
                {
                    return get.Groups[1].Value == names["missing"]
                        ? FakeTm1.Json(new { error = new { code = "278", message = "no" } }, HttpStatusCode.NotFound)
                        : new System.Collections.Generic.Dictionary<string, object?> { ["Name"] = get.Groups[1].Value };
                }
                if (r.Method == "GET" && r.Target.EndsWith("/Dimensions?$select=Name", System.StringComparison.Ordinal))
                {
                    return FakeTm1.Collection(new { Name = "Sandboxes" }, new { Name = names["region"] }, new { Name = names["month"] });
                }
                return r.Target.EndsWith("tm1.CheckRules", System.StringComparison.Ordinal) ? FakeTm1.Collection() : null;
            },
        };

    [Fact]
    public async Task RunsTheCubesScenarioAndRecordsItsTraffic()
    {
        ConformanceLive.TrafficDirectory = Directory.CreateTempSubdirectory("conformance-").FullName;
        var scenario = ConformanceLive.Load("cubes");
        var names = ConformanceLive.NamesFor(scenario);
        var fake = Fake(names);
        var traffic = new ConformanceLive.Traffic(fake, FakeTm1.Base);
        var client = fake.Client(b => b.HttpHandler(traffic));
        Assert.Empty(await ConformanceLive.Run(client, traffic, scenario, names));
        var lines = File.ReadAllLines(traffic.Write("cubes", names)).Select(l => JsonNode.Parse(l)!).ToList();
        Assert.Equal(names["cube"], lines[0]["names"]!["cube"]!.GetValue<string>());
        Assert.Equal(scenario["steps"]!.AsArray().Count + scenario["finally"]!.AsArray().Count, lines.Count - 1);
        Assert.Equal("Dimensions", lines[1]["request"]!["target"]!.GetValue<string>());
    }

    /// <summary>Answers as TM1 would for the cellsets, views and sandboxes scenarios: a cellset of
    /// 3 × 2 cells (and the slicer), each worth its ordinal until an update writes it, names that
    /// exist but <c>missing</c>.</summary>
    private static FakeTm1 DataFake(System.Collections.Generic.IReadOnlyDictionary<string, string> names)
    {
        // The cells' values, by ordinal, as the scenario's updates write them
        var values = new System.Collections.Generic.Dictionary<long, JsonElement>();
        var unloaded = new System.Collections.Generic.HashSet<string>(System.StringComparer.Ordinal);
        var deleted = new System.Collections.Generic.HashSet<string>(System.StringComparer.Ordinal);
        var mdxViews = new System.Collections.Generic.Dictionary<string, string>(System.StringComparer.Ordinal);
        // By the update's ordinal, or its tuple's elements (a region, then a month)
        static long Ordinal(JsonElement update)
        {
            if (update.TryGetProperty("Ordinal", out var ordinal))
            {
                return ordinal.GetInt64();
            }
            var elements = update
                .GetProperty("Tuple@odata.bind")
                .EnumerateArray()
                .Select(path => Regex.Match(path.GetString()!, @"Elements\('([^']*)'\)$").Groups[1].Value)
                .ToArray();
            return System.Array.IndexOf(new[] { "North", "South" }, elements[0]) * 3L + System.Array.IndexOf(new[] { "Jan", "Feb", "Mar" }, elements[1]);
        }
        return new()
        {
            Respond = r =>
            {
                object[] Cells(long begin, long end) =>
                    Enumerable
                        .Range((int)begin, (int)(end - begin + 1))
                        .Select(object (n) => new { Ordinal = n, Value = values.TryGetValue(n, out var value) ? (object)value : n })
                        .ToArray();
                var (method, target) = (r.Method, r.Target);
                if (
                    target.Contains("('" + names["missing"] + "')", System.StringComparison.Ordinal)
                    || (method == "POST" && target.StartsWith("ExecuteRelationalDrillthrough", System.StringComparison.Ordinal))
                )
                {
                    return FakeTm1.Json(new { error = new { code = "278", message = "no" } }, HttpStatusCode.NotFound);
                }
                Match m;
                if (method == "POST" && (m = Regex.Match(target, @"^(?:Dimensions|Cubes|Sandboxes|Cubes\('[^']*'\)/((?:Private)?Views))$")).Success)
                {
                    var createdName = r.Json.GetProperty("Name").GetString()!;
                    if (r.Json.TryGetProperty("MDX", out var createdMdx) && m.Groups[1].Success)
                    {
                        mdxViews[m.Groups[1].Value + ":" + createdName] = createdMdx.GetString()!;
                    }
                    return FakeTm1.Json(new { Name = createdName }, HttpStatusCode.Created);
                }
                if (method == "POST" && (m = Regex.Match(target, @"^Sandboxes\('([^']*)'\)/tm1\.Unload$")).Success)
                {
                    unloaded.Add(m.Groups[1].Value);
                    return null;
                }
                if (method == "POST" && (m = Regex.Match(target, @"^Sandboxes\('([^']*)'\)/tm1\.Load$")).Success)
                {
                    unloaded.Remove(m.Groups[1].Value);
                    return null;
                }
                if (
                    method == "PATCH"
                    && (m = Regex.Match(target, @"^Cubes\('[^']*'\)/((?:Private)?Views)\('([^']*)'\)$")).Success
                    && r.Json.TryGetProperty("MDX", out var patchedMdx)
                )
                {
                    mdxViews[m.Groups[1].Value + ":" + m.Groups[2].Value] = patchedMdx.GetString()!;
                    return null;
                }
                if (method == "DELETE" && (m = Regex.Match(target, @"^Cubes\('[^']*'\)/((?:Private)?Views)\('([^']*)'\)$")).Success)
                {
                    deleted.Add("view:" + m.Groups[1].Value + ":" + m.Groups[2].Value);
                    return null;
                }
                if (method == "DELETE" && (m = Regex.Match(target, @"^Sandboxes\('([^']*)'\)$")).Success)
                {
                    deleted.Add("sandbox:" + m.Groups[1].Value);
                    return null;
                }
                if (method == "POST" && target.Split('?')[0] == "ExecuteMDX")
                {
                    if (r.Json.GetProperty("MDX").GetString()!.Contains("SELEKT", System.StringComparison.Ordinal))
                    {
                        return FakeTm1.Json(new { error = new { code = "501", message = "syntax" } }, HttpStatusCode.BadRequest);
                    }
                    var topMatch = Regex.Match(target, @"\$top%3D(\d+)");
                    var top = topMatch.Success ? long.Parse(topMatch.Groups[1].Value, System.Globalization.CultureInfo.InvariantCulture) : 0;
                    return new
                    {
                        ID = "cs1",
                        Axes = new[] { new { Ordinal = 0, Cardinality = 3 }, new { Ordinal = 1, Cardinality = 2 }, new { Ordinal = 2, Cardinality = 1 } },
                        Cells = Cells(0, top - 1),
                    };
                }
                if (method == "POST" && Regex.IsMatch(target, @"^(Cellsets\('cs1'\)|Cubes\('[^']*'\))/tm1\.UpdateCells$"))
                {
                    foreach (var update in r.Json.GetProperty("Updates").EnumerateArray())
                    {
                        values[Ordinal(update)] = update.GetProperty("Value").Clone();
                    }
                    return null;
                }
                if (method == "POST" && target.EndsWith("/tm1.Execute?$select=ID", System.StringComparison.Ordinal))
                {
                    return new { ID = "cs2" };
                }
                if (method == "GET" && (m = Regex.Match(target, @"^Cellsets\('cs1'\)/tm1\.GetPartition\(Begin=(\d+),End=(\d+)\)")).Success)
                {
                    return FakeTm1.Collection(
                        Cells(
                            long.Parse(m.Groups[1].Value, System.Globalization.CultureInfo.InvariantCulture),
                            long.Parse(m.Groups[2].Value, System.Globalization.CultureInfo.InvariantCulture)
                        )
                    );
                }
                if (method == "GET" && (m = Regex.Match(target, @"^Cubes\('([^']*)'\)/[A-Za-z]+\('[^']*'\)/Cube")).Success)
                {
                    return new { Name = m.Groups[1].Value };
                }
                if (method == "GET" && (m = Regex.Match(target, @"^Cubes\('[^']*'\)/((?:Private)?Views)\('([^']*)'\)")).Success)
                {
                    var viewKey = m.Groups[1].Value + ":" + m.Groups[2].Value;
                    var viewName = m.Groups[2].Value;
                    if (deleted.Contains("view:" + viewKey))
                    {
                        return FakeTm1.Json(new { error = new { code = "278", message = "no" } }, HttpStatusCode.NotFound);
                    }
                    if (target.Contains("NativeView", System.StringComparison.Ordinal))
                    {
                        return new System.Collections.Generic.Dictionary<string, object?>
                        {
                            ["@odata.type"] = "#ibm.tm1.api.v1.NativeView",
                            ["SuppressEmptyRows"] = true,
                            ["Name"] = viewName,
                        };
                    }
                    if (mdxViews.TryGetValue(viewKey, out var viewMdx))
                    {
                        return new System.Collections.Generic.Dictionary<string, object?>
                        {
                            ["@odata.type"] = "#ibm.tm1.api.v1.MDXView",
                            ["Name"] = viewName,
                            ["MDX"] = viewMdx,
                        };
                    }
                    return new System.Collections.Generic.Dictionary<string, object?> { ["Name"] = viewName };
                }
                if (method == "GET" && Regex.IsMatch(target, @"^Cubes\('[^']*'\)/PrivateViews\?"))
                {
                    return FakeTm1.Collection(new { Name = names["native"] });
                }
                if (method == "GET" && (m = Regex.Match(target, @"^Sandboxes\('([^']*)'\)")).Success)
                {
                    var sandboxName = m.Groups[1].Value;
                    if (deleted.Contains("sandbox:" + sandboxName))
                    {
                        return FakeTm1.Json(new { error = new { code = "278", message = "no" } }, HttpStatusCode.NotFound);
                    }
                    return new { Name = sandboxName, IsLoaded = !unloaded.Contains(sandboxName) };
                }
                return null;
            },
        };
    }

    [Fact]
    public void TreatsANullAsMissingAtAnyDepth()
    {
        var expected = JsonNode.Parse("""{"A":{"B":1,"C":[1.0,{"D":null}]}}""");
        Assert.True(ConformanceLive.Same(expected, JsonNode.Parse("""{"A":{"B":1.0,"C":[1,{}],"E":null}}""")));
        Assert.False(ConformanceLive.Same(expected, JsonNode.Parse("""{"A":{"B":1,"C":[1,{"D":2}]}}""")));
        Assert.False(ConformanceLive.Same(expected, JsonNode.Parse("""{"A":{"C":[1,{}]}}""")));
        Assert.False(ConformanceLive.Same(expected, JsonNode.Parse("""{"A":{"B":1,"C":[1]}}""")));
        Assert.False(ConformanceLive.Same(JsonNode.Parse("true"), JsonNode.Parse("1")));
    }

    [Theory]
    [InlineData("cellsets")]
    [InlineData("views")]
    [InlineData("sandboxes")]
    public async Task RunsTheDataScenarios(string name)
    {
        ConformanceLive.TrafficDirectory = Directory.CreateTempSubdirectory("conformance-").FullName;
        var scenario = ConformanceLive.Load(name);
        var names = ConformanceLive.NamesFor(scenario);
        var fake = DataFake(names);
        var traffic = new ConformanceLive.Traffic(fake, FakeTm1.Base);
        var failures = await ConformanceLive.Run(fake.Client(b => b.HttpHandler(traffic)), traffic, scenario, names);
        Assert.True(failures.Count == 0, string.Join("; ", failures));
        Assert.Equal(
            scenario["steps"]!.AsArray().Count + scenario["finally"]!.AsArray().Count,
            traffic.Exchanges.Select(e => e["step"]!.GetValue<string>()).Distinct().Count()
        );
    }

    [Fact]
    public async Task StopsAtAStepThatMissesItsExpectationAndStillCleansUp()
    {
        var scenario = ConformanceLive.Load("cubes");
        var names = ConformanceLive.NamesFor(scenario);
        var fake = new FakeTm1 { Respond = _ => FakeTm1.Json(new { error = new { code = "1", message = "down" } }, HttpStatusCode.InternalServerError) };
        var traffic = new ConformanceLive.Traffic(fake, FakeTm1.Base);
        var failures = await ConformanceLive.Run(fake.Client(b => b.HttpHandler(traffic)), traffic, scenario, names);
        Assert.StartsWith("step 0 dimensions.create", Assert.Single(failures));
        Assert.Equal(["finally[0]", "finally[1]", "finally[2]"], traffic.Exchanges.TakeLast(3).Select(e => e["step"]!.GetValue<string>()));
    }

    /// <summary>A scenario whose one step reads the static configuration, which TM1 answers stale first.</summary>
    private static JsonObject Settling(double seconds) =>
        JsonNode
            .Parse(
                "{\"specVersion\":1,\"name\":\"settling\",\"names\":[],\"steps\":[{\"service\":\"server\",\"method\":\"staticConfiguration\","
                    + "\"params\":[\"query\"],\"args\":[{\"$query\":{}}],\"settles\":"
                    + seconds.ToString(System.Globalization.CultureInfo.InvariantCulture)
                    + ",\"repeats\":\"^GET StaticConfiguration\",\"expect\":{\"fields\":{\"ServerName\":\"tm1\"}}}]}"
            )!
            .AsObject();

    /// <summary>A TM1 that answers the static configuration's first <paramref name="stale"/> reads with the old name.</summary>
    private static FakeTm1 StaleFirst(int stale, int[] reads) =>
        new()
        {
            Respond = _ =>
            {
                reads[0]++;
                return new System.Collections.Generic.Dictionary<string, object?> { ["ServerName"] = reads[0] <= stale ? "old" : "tm1" };
            },
        };

    [Fact]
    public async Task ReadsAgainUntilAStepThatSettlesMeetsItsExpectation()
    {
        var scenario = Settling(5);
        var reads = new int[1];
        var fake = StaleFirst(2, reads);
        var traffic = new ConformanceLive.Traffic(fake, FakeTm1.Base);
        Assert.Empty(await ConformanceLive.Run(fake.Client(b => b.HttpHandler(traffic)), traffic, scenario, ConformanceLive.NamesFor(scenario)));
        Assert.Equal(3, reads[0]);
    }

    [Fact]
    public async Task FailsAStepThatDoesntSettleInItsTime()
    {
        var scenario = Settling(0.2);
        var reads = new int[1];
        var fake = StaleFirst(100, reads);
        var traffic = new ConformanceLive.Traffic(fake, FakeTm1.Base);
        var failures = await ConformanceLive.Run(fake.Client(b => b.HttpHandler(traffic)), traffic, scenario, ConformanceLive.NamesFor(scenario));
        Assert.StartsWith("step 0 server.staticConfiguration", Assert.Single(failures));
        Assert.Equal(1, reads[0]); // none after its time
    }

    [Fact]
    public void AppliesWhatTheServerHasAndIs()
    {
        var scenario = JsonNode.Parse("{\"requires\":[\"Action Cube/Reserve\"],\"tm1From\":\"11.8.03000\",\"tm1Before\":\"11.8.04000\"}")!;
        var reserve = new System.Collections.Generic.HashSet<string> { "Action Cube/Reserve" };
        Assert.True(ConformanceLive.Applies(scenario, reserve, Version.Tm1Version.Parse("11.8.03500.6"), "writable"));
        Assert.False(ConformanceLive.Applies(scenario, new System.Collections.Generic.HashSet<string>(), Version.Tm1Version.Parse("11.8.03500.6"), "writable")); // an endpoint the server lacks
        Assert.False(ConformanceLive.Applies(scenario, reserve, Version.Tm1Version.Parse("11.8.02400.7"), "writable")); // too old
        Assert.False(ConformanceLive.Applies(scenario, reserve, Version.Tm1Version.Parse("11.8.04000.1"), "writable")); // tm1Before is exclusive
        Assert.True(
            ConformanceLive.Applies(JsonNode.Parse("{}")!, new System.Collections.Generic.HashSet<string>(), Version.Tm1Version.Parse("11.8.02400.7"), null)
        ); // one with none of them applies everywhere
    }

    [Fact]
    public void AppliesWhatDependsOnTheInstallToThatInstallOnly()
    {
        var none = new System.Collections.Generic.HashSet<string>();
        var version = Version.Tm1Version.Parse("11.8.03500.6");
        var readOnly = JsonNode.Parse("{\"install\":\"readOnly\"}")!;
        var writable = JsonNode.Parse("{\"install\":\"writable\"}")!;
        Assert.True(ConformanceLive.Applies(readOnly, none, version, "readOnly"));
        Assert.False(ConformanceLive.Applies(readOnly, none, version, "writable"));
        Assert.True(ConformanceLive.Applies(writable, none, version, "writable"));
        Assert.False(ConformanceLive.Applies(writable, none, version, "readOnly"));
        Assert.False(ConformanceLive.Applies(readOnly, none, version, null)); // a server the suite didn't start
        Assert.False(ConformanceLive.Applies(writable, none, version, null)); // a server the suite didn't start
    }

    [Fact]
    public async Task SkipsTheStepsThatDontApplyAndSendsNothingForThem()
    {
        // cubes.json without its dimension steps, two creates and two finally deletes: they send
        // nothing, the rest run
        var scenario = ConformanceLive.Load("cubes");
        var names = ConformanceLive.NamesFor(scenario);
        var fake = new FakeTm1 { Respond = _ => FakeTm1.Json(new { }) };
        var traffic = new ConformanceLive.Traffic(fake, FakeTm1.Base);
        await ConformanceLive.Run(fake.Client(b => b.HttpHandler(traffic)), traffic, scenario, names, step =>
            step["service"]?.GetValue<string>() != "dimensions"
        );
        var steps = traffic.Exchanges.Select(e => e["step"]!.GetValue<string>()).ToList();
        foreach (var absent in new[] { "steps[0]", "steps[1]", "finally[1]", "finally[2]" })
        {
            Assert.DoesNotContain(absent, steps);
        }
        Assert.Contains("steps[2]", steps);
        Assert.Contains("finally[0]", steps);
    }

    private static void AddBreakpointType(JsonObject node)
    {
        if (node.ContainsKey("@odata.type"))
        {
            return;
        }
        if (node.ContainsKey("LineNumber"))
        {
            node["@odata.type"] = "#ibm.tm1.api.v1.ProcessDebugContextLineBreakpoint";
        }
        else if (node.ContainsKey("VariableName"))
        {
            node["@odata.type"] = "#ibm.tm1.api.v1.ProcessDebugContextDataBreakpoint";
        }
        else if (node.ContainsKey("ObjectName"))
        {
            node["@odata.type"] = "#ibm.tm1.api.v1.ProcessDebugContextLockBreakpoint";
        }
    }

    /// <summary>What a step expects, as TM1's answer to its one request.</summary>
    private static System.Net.Http.HttpResponseMessage Expected(JsonNode step, JsonObject expect)
    {
        static System.Net.Http.HttpResponseMessage Reply(HttpStatusCode status, JsonNode body) =>
            new(status) { Content = new System.Net.Http.StringContent(body.ToJsonString(), System.Text.Encoding.UTF8, "application/json") };
        if (expect["error"] is JsonObject error)
        {
            var kind = error["kind"]?.GetValue<string>();
            var status = error["status"]?.GetValue<int>()
                ?? kind switch
                {
                    "NOT_FOUND" => 404,
                    "CONFLICT" => 409,
                    "PRECONDITION_FAILED" => 412,
                    _ => 400,
                };
            var message = kind == "NOT_FOUND" ? "can not be found" : "refused";
            return Reply(
                (HttpStatusCode)status,
                new JsonObject
                {
                    ["error"] = new JsonObject { ["code"] = kind == "INVALID_UNIQUE_NAME" ? "248" : "278", ["message"] = message },
                }
            );
        }
        if (expect["fields"] is JsonObject { } bytes && bytes["$bytes"] is JsonValue content)
        {
            var answer = new System.Net.Http.HttpResponseMessage(HttpStatusCode.OK)
            {
                Content = new System.Net.Http.ByteArrayContent(System.Convert.FromBase64String(content.GetValue<string>())),
            };
            answer.Content.Headers.ContentType = new System.Net.Http.Headers.MediaTypeHeaderValue("application/octet-stream");
            return answer;
        }
        if (expect["fields"] is JsonObject fields)
        {
            var body = fields.DeepClone().AsObject();
            AddBreakpointType(body);
            return Reply(HttpStatusCode.OK, body);
        }
        if (expect.ContainsKey("count") || expect.ContainsKey("items"))
        {
            var value = new JsonArray();
            for (var i = 0; i < (expect["count"]?.GetValue<int>() ?? 0); i++)
            {
                value.Add(new JsonObject());
            }
            foreach (var (field, values) in expect["items"]?.AsObject() ?? [])
            {
                var list = values!.AsArray();
                for (var i = 0; i < list.Count; i++)
                {
                    if (i == value.Count)
                    {
                        value.Add(new JsonObject());
                    }
                    value[i]![field] = list[i]?.DeepClone();
                }
            }
            foreach (var item in value)
            {
                AddBreakpointType(item!.AsObject());
            }
            return Reply(HttpStatusCode.OK, new JsonObject { ["value"] = value });
        }
        if (step["method"]?.GetValue<string>() == "completeMultipartUpload")
        {
            return Reply(HttpStatusCode.OK, new JsonObject { ["value"] = "completed" });
        }
        if (step["method"]?.GetValue<string>() == "reorderDimensions")
        {
            return Reply(HttpStatusCode.OK, new JsonObject { ["value"] = 0.0 });
        }
        return new System.Net.Http.HttpResponseMessage(HttpStatusCode.NoContent);
    }

    /// <summary>Whether a step sends a request: all but those refused before one (an argument error).</summary>
    private static bool Sends(JsonNode? step) => step!["expect"]?["error"] is not JsonObject error || error["category"]?.GetValue<string>() == "api";

    /// <summary>The expectation with the fields the step saves, as <c>saved_&lt;name&gt;</c> (or a valid enum for <c>Level</c>), if it lacks them.</summary>
    private static JsonObject Saving(JsonNode step, JsonObject expect)
    {
        if (step["save"] is not JsonObject save)
        {
            return expect;
        }
        var fields = expect["fields"] as JsonObject ?? [];
        expect["fields"] = fields;
        foreach (var (name, field) in save)
        {
            var key = field!.GetValue<string>();
            fields.TryAdd(key, key == "Level" ? "Info" : "saved_" + name);
        }
        return expect;
    }

    private static bool IsDebugFinish(JsonNode? step) =>
        step?["service"]?.GetValue<string>() == "processDebugging" && step?["method"]?.GetValue<string>() == "finish";

    private static int ExpectedRequests(JsonObject scenario) =>
        scenario["steps"]!.AsArray().Where(Sends).Sum(s => IsDebugFinish(s) ? 2 : 1)
        + (scenario["finally"]?.AsArray() ?? []).Sum(s => IsDebugFinish(s) ? 2 : 1);

    private static System.Net.Http.HttpResponseMessage JsonReply(string json) =>
        new(HttpStatusCode.OK) { Content = new System.Net.Http.StringContent(json, System.Text.Encoding.UTF8, "application/json") };

    /// <summary>Answers each step's requests with what the step expects (two for
    /// <c>processDebugging.finish</c>: empty breakpoints then <c>Status: Complete</c>), and a
    /// finally step's with 204.</summary>
    private static FakeTm1 AnsweringAsExpected(
        JsonObject scenario,
        System.Collections.Generic.IReadOnlyDictionary<string, string> names,
        string? schema = null,
        string? productVersion = null
    )
    {
        var answers = new System.Collections.Generic.Queue<System.Net.Http.HttpResponseMessage>();
        var effective = new System.Collections.Generic.Dictionary<string, string>(names);
        foreach (var s in scenario["steps"]!.AsArray().Where(Sends))
        {
            if (IsDebugFinish(s))
            {
                answers.Enqueue(JsonReply("{\"value\":[]}"));
            }
            var saved = Saving(s!, ConformanceLive.Substitute(s!["expect"], effective)!.AsObject());
            answers.Enqueue(Expected(s!, saved));
            if (s!["save"] is JsonObject save)
            {
                foreach (var (name, field) in save)
                {
                    effective[name] = saved["fields"]![field!.GetValue<string>()]!.ToString();
                }
            }
        }
        foreach (var s in scenario["finally"]?.AsArray() ?? [])
        {
            if (IsDebugFinish(s))
            {
                answers.Enqueue(JsonReply("{\"value\":[]}"));
                answers.Enqueue(JsonReply("{\"Status\":\"Complete\"}"));
            }
            else
            {
                answers.Enqueue(new System.Net.Http.HttpResponseMessage(HttpStatusCode.NoContent));
            }
        }
        var fake = new FakeTm1 { Respond = _ => answers.Count > 0 ? answers.Dequeue() : new System.Net.Http.HttpResponseMessage((HttpStatusCode)599) };
        if (schema is not null)
        {
            fake.Metadata = File.ReadAllBytes(Repo.SnapshotFor(schema));
        }
        if (productVersion is not null)
        {
            fake.ProductVersion = productVersion;
        }
        return fake;
    }

    private static readonly string[] OneRequestV11 =
    [
        "subsets",
        "members",
        "edges",
        "member-sets",
        "content",
        "encryption",
        "encryption-validated",
        "git",
        "users",
        "sessions",
        "attributes",
        "annotations",
        "processes",
        "chores",
        "round-trips",
        "settings",
        "writes",
        "writes-debug",
        "cubes-operations",
        "cellsets-navigations",
        "logs",
        "sandboxes-operations",
    ];

    private static readonly string[] OneRequestV12 =
    [
        "content-multipart",
        "content-v12",
        "jobs",
        "round-trips-v12",
        "settings-v12",
        "v12-operations",
        "writes-v12",
    ];

    public static System.Collections.Generic.IEnumerable<object[]> OneRequestV11Data() => OneRequestV11.Select(name => new object[] { name });

    public static System.Collections.Generic.IEnumerable<object[]> OneRequestV12Data() => OneRequestV12.Select(name => new object[] { name });

    [Theory]
    [MemberData(nameof(OneRequestV11Data))]
    public async Task RunsAScenarioSendingOneRequestPerStep(string name)
    {
        var scenario = ConformanceLive.Load(name);
        var names = ConformanceLive.NamesFor(scenario);
        var fake = AnsweringAsExpected(scenario, names);
        var traffic = new ConformanceLive.Traffic(fake, FakeTm1.Base);
        Assert.Empty(await ConformanceLive.Run(fake.Client(b => b.HttpHandler(traffic)), traffic, scenario, names));
        Assert.Equal(ExpectedRequests(scenario), traffic.Exchanges.Count);
        Assert.DoesNotContain(traffic.Exchanges, e => e["status"]!.GetValue<int>() == 599);
    }

    [Theory]
    [MemberData(nameof(OneRequestV12Data))]
    public async Task RunsV12ScenarioSendingOneRequestPerStep(string name)
    {
        var scenario = ConformanceLive.Load(name);
        var names = ConformanceLive.NamesFor(scenario);
        var fake = AnsweringAsExpected(scenario, names, "12.6.0", "12.6.7");
        var traffic = new ConformanceLive.Traffic(fake, FakeTm1.Base);
        Assert.Empty(await ConformanceLive.Run(fake.Client(b => b.HttpHandler(traffic)), traffic, scenario, names));
        Assert.Equal(ExpectedRequests(scenario), traffic.Exchanges.Count);
        Assert.DoesNotContain(traffic.Exchanges, e => e["status"]!.GetValue<int>() == 599);
    }

    [Fact]
    public void CoversEveryLiveScenarioOffline()
    {
        var covered = new[] { "cubes", "dimensions", "hierarchies", "elements", "levels", "server", "cellsets", "views", "sandboxes" }
            .Concat(OneRequestV11)
            .Concat(OneRequestV12)
            .Order()
            .ToArray();
        var actual = ConformanceLive.Names().Order().ToArray();
        Assert.Equal(actual, covered);
    }

    [Fact]
    public async Task BuildsAWriteFromWhatAStepKept()
    {
        // The patch carries what the read held (Rules) with the change; a finally step setting back a
        // read no step kept sends nothing
        var scenario = JsonNode
            .Parse(
                "{\"names\":[\"cube\"],\"steps\":[{\"service\":\"cubes\",\"method\":\"get\",\"params\":[\"name\",\"query\"],\"args\":[\"${cube}\",{\"$query\":{}}],\"keep\":\"cube\",\"expect\":{\"fields\":{\"Name\":\"${cube}\",\"Rules\":\"SKIPCHECK;\"}}},{\"service\":\"cubes\",\"method\":\"update\",\"params\":[\"name\",\"patch\"],\"args\":[\"${cube}\",{\"$fromRead\":\"CubePatch\",\"read\":\"cube\",\"json\":{\"DrillthroughRules\":\"x\"}}],\"expect\":{\"none\":true}}],\"finally\":[{\"service\":\"cubes\",\"method\":\"update\",\"params\":[\"name\",\"patch\"],\"args\":[\"${cube}\",{\"$fromRead\":\"CubePatch\",\"read\":\"never\",\"json\":{}}]}]}"
            )!
            .AsObject();
        var names = ConformanceLive.NamesFor(scenario);
        var fake = AnsweringAsExpected(scenario, names);
        var traffic = new ConformanceLive.Traffic(fake, FakeTm1.Base);
        Assert.Empty(await ConformanceLive.Run(fake.Client(b => b.HttpHandler(traffic)), traffic, scenario, names));
        Assert.Equal(2, traffic.Exchanges.Count);
        Assert.True(JsonNode.DeepEquals(JsonNode.Parse("""{"Rules":"SKIPCHECK;","DrillthroughRules":"x"}"""), traffic.Exchanges[1]["request"]!["json"]));
    }

    [Fact]
    public async Task ResolvesOverloadedTraceMethodsByArgumentType()
    {
        var scenario = JsonNode
            .Parse(
                "{\"names\":[\"cube\"],\"steps\":[{\"service\":\"cubes\",\"method\":\"traceCellCalculation\",\"params\":[\"name\",\"tuple\",\"query\"],\"args\":[\"${cube}\",{\"$map\":{\"Region\":\"North\",\"Month\":\"Jan\"}},{\"$query\":{}}],\"expect\":{\"fields\":{\"Type\":\"Rule\"}}},{\"service\":\"cubes\",\"method\":\"traceCellCalculation\",\"params\":[\"name\",\"tuple\",\"query\"],\"args\":[\"${cube}\",[{\"$path\":\"Dimensions('Product')/Hierarchies('By%20Category')/Elements('Bikes')\"},{\"$path\":\"Dimensions('Measure')/Hierarchies('Measure')/Elements('Amount')\"}],{\"$query\":{}}],\"expect\":{\"fields\":{\"Type\":\"Rule\"}}}]}"
            )!
            .AsObject();
        var names = ConformanceLive.NamesFor(scenario);
        var fake = AnsweringAsExpected(scenario, names);
        var traffic = new ConformanceLive.Traffic(fake, FakeTm1.Base);
        Assert.Empty(await ConformanceLive.Run(fake.Client(b => b.HttpHandler(traffic)), traffic, scenario, names));
        Assert.Equal(2, traffic.Exchanges.Count);
        Assert.Equal(
            "Dimensions('Region')/Hierarchies('Region')/Elements('North')",
            traffic.Exchanges[0]["request"]!["json"]!["Tuple@odata.bind"]![0]!.GetValue<string>()
        );
        Assert.Equal(
            "Dimensions('Product')/Hierarchies('By%20Category')/Elements('Bikes')",
            traffic.Exchanges[1]["request"]!["json"]!["Tuple@odata.bind"]![0]!.GetValue<string>()
        );
    }

    [Fact]
    public async Task SavesAFieldOfAResultForTheStepsAfterIt()
    {
        var scenario = ConformanceLive.Load("annotations");
        var names = ConformanceLive.NamesFor(scenario);
        var fake = AnsweringAsExpected(scenario, names);
        var traffic = new ConformanceLive.Traffic(fake, FakeTm1.Base);
        Assert.Empty(await ConformanceLive.Run(fake.Client(b => b.HttpHandler(traffic)), traffic, scenario, names));
        Assert.Equal(("saved_note", "saved_built"), (names["note"], names["built"]));
        var sent = traffic.Exchanges.Select(e => e["request"]!["method"]!.GetValue<string>() + " " + e["request"]!["target"]!.GetValue<string>()).ToList();
        Assert.Contains("PATCH Annotations('saved_built')", sent);
        Assert.Contains("DELETE Annotations('saved_note')", sent);

        var step = new JsonObject { ["save"] = new JsonObject { ["note"] = "ID" } };
        var outcome = new JsonObject { ["result"] = new JsonObject { ["Text"] = "no ID" } };
        Assert.StartsWith("no ID to save as note", ConformanceLive.Save(step, outcome, names));
    }
}
