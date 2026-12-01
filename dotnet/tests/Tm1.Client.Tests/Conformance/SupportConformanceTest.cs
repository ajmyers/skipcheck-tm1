// SPDX-License-Identifier: Apache-2.0

using System;
using System.Collections.Generic;
using System.IO;
using System.Linq;
using System.Text.Json;
using Skipcheck.Tm1.Client.Version;

namespace Skipcheck.Tm1.Client.Tests.Conformance;

/// <summary>Every case of spec/conformance/support.json, as the Java client's
/// <c>SupportConformanceTest</c>: what a server's support status is for a feature, from the case's
/// own facts, and its <c>$metadata</c> where the case has a schema, and what each
/// <see cref="Tm1SupportMode"/> does with a call to it.</summary>
public class SupportConformanceTest
{
    private static readonly JsonElement File_ = JsonDocument.Parse(File.ReadAllText(Path.Combine(Repo.Conformance, "support.json"))).RootElement;

    /// <summary>Each case, by its ID.</summary>
    public static TheoryData<string> Cases()
    {
        Assert.Equal(1, File_.GetProperty("specVersion").GetInt32());
        var data = new TheoryData<string>();
        foreach (var c in File_.GetProperty("cases").EnumerateArray())
        {
            data.Add(c.GetProperty("id").GetString()!);
        }
        return data;
    }

    [Theory]
    [MemberData(nameof(Cases))]
    public void AnswersEveryCase(string id)
    {
        var c = File_.GetProperty("cases").EnumerateArray().Single(e => e.GetProperty("id").GetString() == id);
        var feature = c.GetProperty("feature").GetString()!;
        var facts = c.GetProperty("facts").EnumerateArray().Select(Fact).ToList();
        var expect = c.GetProperty("expect");
        if (expect.TryGetProperty("error", out var error))
        {
            Assert.Equal("argument", error.GetString());
            Assert.ThrowsAny<ArgumentException>(() => Answer(c, feature, facts));
            return;
        }
        var support = Answer(c, feature, facts);
        Assert.Equal(feature, support.Feature);
        Assert.Equal(expect.GetProperty("status").GetString(), support.Status.ToString().ToLowerInvariant());
        Assert.Equal(expect.GetProperty("certified").GetBoolean(), support.Certified);
        var index = expect.GetProperty("fact");
        Assert.Equal(index.ValueKind == JsonValueKind.Null ? null : facts[index.GetInt32()], support.Fact);
        bool? setting = (c.TryGetProperty("condition", out var condition) ? condition.GetString() : "unreadable") switch
        {
            "on" => true,
            "off" => false,
            "unreadable" => null,
            var other => throw new ArgumentException($"Not a condition: {other}"),
        };
        var outcomes = expect.GetProperty("outcomes");
        Assert.Equal(Enum.GetValues<Tm1SupportMode>().Length, outcomes.EnumerateObject().Count());
        foreach (var mode in Enum.GetValues<Tm1SupportMode>())
        {
            Assert.Equal(outcomes.GetProperty(mode.ToString().ToLowerInvariant()).GetString(), mode.Outcome(support, setting).ToString().ToLowerInvariant());
        }
    }

    private static Tm1Support Answer(JsonElement c, string feature, List<Tm1SupportFact> facts)
    {
        var version = Version(c.GetProperty("productVersion"));
        if (c.TryGetProperty("schema", out var schema) && schema.ValueKind == JsonValueKind.String)
        {
            return Tm1Capabilities.Parse(File.ReadAllText(Repo.SnapshotFor(schema.GetString()!)), version, facts).Status(feature);
        }
        return Tm1Support.Of(feature, version, facts);
    }

    private static Tm1SupportFact Fact(JsonElement f) =>
        new(
            f.GetProperty("feature").GetString()!,
            Enum.Parse<Tm1SupportStatus>(f.GetProperty("status").GetString()!, ignoreCase: true),
            Version(f.GetProperty("from")),
            Version(f.GetProperty("before")),
            f.GetProperty("observed").EnumerateArray().Select(v => Tm1Version.Parse(v.GetString()!)),
            f.GetProperty("reason").GetString()!,
            Text(f, "replacement"),
            Text(f, "condition")
        );

    private static Tm1Version? Version(JsonElement e) => e.ValueKind == JsonValueKind.String ? Tm1Version.Parse(e.GetString()!) : null;

    private static string? Text(JsonElement f, string name) => f.TryGetProperty(name, out var e) && e.ValueKind == JsonValueKind.String ? e.GetString() : null;
}
