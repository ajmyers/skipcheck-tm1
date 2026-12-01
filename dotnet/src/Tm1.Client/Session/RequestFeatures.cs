// SPDX-License-Identifier: Apache-2.0

using System;
using System.Collections.Generic;
using System.Linq;
using System.Text.Json;
using System.Text.RegularExpressions;
using Skipcheck.Tm1.Client.Version;

namespace Skipcheck.Tm1.Client.Session;

/// <summary>The features a request uses, derived from the request itself (#506), as the Java client's
/// <c>RequestFeatures</c>: its operation, the endpoint its first path segment names (as each kind it
/// could be: a guess of the wrong kind matches no fact), and for a write to a set, an entity or a
/// singleton, the property paths its body sets. Derived without I/O; a write's type comes from
/// <c>$metadata</c> later.</summary>
internal sealed partial record RequestFeatures(IReadOnlyList<string> Endpoints, string? Verb, string? Target, bool Keyed, IReadOnlyList<string> Properties)
{
    public static RequestFeatures Of(string method, string path, Tm1Operation? operation, Func<JsonElement?> body)
    {
        method = method.ToUpperInvariant();
        var endpoints = new List<string>();
        if (operation is not null)
        {
            endpoints.Add(Endpoint(operation));
        }
        var end = SegmentEnd(path);
        var first = First().Match(path[..end]);
        if (!first.Success)
        {
            return new(endpoints, null, null, false, []);
        }
        var name = first.Groups[1].Value;
        var parens = first.Groups[2].Success;
        var alone = end == path.Length || path[end] == '?';
        // A read of the set, an entity, or one of TM1's options on them (!delta, $count): not a
        // navigation or a bound operation under them, which a read fact says nothing of
        var option = !alone && path[end] == '/' && end + 1 < path.Length && path[end + 1] is '!' or '$';
        if (method == "GET" && (alone || option))
        {
            endpoints.Add("EntitySet " + name);
            endpoints.Add("Singleton " + name);
        }
        if (parens && method == "GET")
        {
            endpoints.Add("FunctionImport " + name);
        }
        if (method == "POST" && alone && !parens)
        {
            endpoints.Add("ActionImport " + name);
        }
        var verb =
            !alone ? null
            : method == "PATCH" ? "Patch"
            : method == "POST" && !parens ? "Create"
            : null;
        var properties = new List<string>();
        // Only now, for a write that could matter, is the body written
        if (verb is not null && body() is { ValueKind: JsonValueKind.Object } json)
        {
            Walk(json, "", properties);
        }
        return verb is null || properties.Count == 0 ? new(endpoints, null, null, false, []) : new(endpoints, verb, name, parens, properties);
    }

    /// <summary>Whether any of these could be one of the facts' features, whatever the write's type: if
    /// not, nothing need be read to check the request.</summary>
    public bool CouldMatch(IEnumerable<Tm1SupportFact> facts)
    {
        var all = facts.ToList();
        return all.Any(f => Endpoints.Contains(f.Feature)) || WriteCouldMatch(all);
    }

    /// <summary>Whether a property the write sets could be one of the facts' write features, whatever
    /// its type: only then is <c>$metadata</c> read, for the type.</summary>
    public bool WriteCouldMatch(IEnumerable<Tm1SupportFact> facts)
    {
        if (Verb is null)
        {
            return false;
        }
        foreach (var fact in facts)
        {
            var slash = fact.Feature.IndexOf('/', StringComparison.Ordinal);
            if (fact.Feature.StartsWith(Verb + " ", StringComparison.Ordinal) && slash > 0 && Properties.Contains(fact.Feature[(slash + 1)..]))
            {
                return true;
            }
        }
        return false;
    }

    /// <summary>The features, the write's with its target's type; the endpoints alone without
    /// <c>$metadata</c>, or for a target it doesn't type.</summary>
    public IReadOnlyList<string> Features(Tm1Capabilities? capabilities)
    {
        if (Verb is null || Target is null || capabilities?.TargetType(Target, Verb, Keyed) is not { } type)
        {
            return Endpoints;
        }
        return [.. Endpoints, .. Properties.Select(p => $"{Verb} {type}/{p}")];
    }

    private static string Endpoint(Tm1Operation operation)
    {
        if (operation.BindingType is { } binding && binding.StartsWith("Collection(", System.StringComparison.Ordinal) && binding.EndsWith(')'))
        {
            var kind = operation.Kind == Tm1Operation.OperationKind.Action ? "Action" : "Function";
            return $"{kind} Collection({Simple(binding[11..^1])})/{Simple(operation.Name)}";
        }
        return operation.Endpoint();
    }

    private static void Walk(JsonElement obj, string prefix, List<string> output)
    {
        foreach (var property in obj.EnumerateObject())
        {
            if (property.Name.Contains('@') || property.Name.Contains('/'))
            {
                continue;
            }
            output.Add(prefix + property.Name);
            if (property.Value.ValueKind == JsonValueKind.Object)
            {
                Walk(property.Value, prefix + property.Name + "/", output);
            }
        }
    }

    private static int SegmentEnd(string path)
    {
        var depth = 0;
        var quoted = false;
        for (var i = 0; i < path.Length; i++)
        {
            var c = path[i];
            if (c == '\'')
            {
                quoted = !quoted;
            }
            else if (!quoted && c == '(')
            {
                depth++;
            }
            else if (!quoted && c == ')')
            {
                depth--;
            }
            else if (!quoted && depth == 0 && c is '/' or '?')
            {
                return i;
            }
        }
        return path.Length;
    }

    private static string Simple(string qualified) => qualified[(qualified.LastIndexOf('.') + 1)..];

    [GeneratedRegex("^([A-Za-z_][A-Za-z0-9_]*)(\\()?")]
    private static partial Regex First();
}
