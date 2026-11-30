// SPDX-License-Identifier: Apache-2.0

using System;
using System.Linq;
using System.Text;
using System.Text.Json;

namespace Skipcheck.Tm1.Codegen;

/// <summary>Emits Support.g.cs: <c>Tm1SupportFacts</c>, every fact of the spec's <c>support</c>
/// section, as the Java client's generated <c>Tm1SupportFacts</c>.</summary>
public sealed class SupportEmitter
{
    private static readonly string[] Statuses = ["Unsupported", "Inert", "Ignored", "Rejected", "Conditional", "Partial"];

    private readonly Spec _spec;

    public SupportEmitter(Spec spec) => _spec = spec;

    /// <summary>A C# string literal: backslashes, quotes and control characters (a newline in a
    /// reason) escaped, as JavaPoet's <c>$S</c>, Python's <c>repr</c> and <c>JSON.stringify</c> do.</summary>
    public static string Literal(string? s)
    {
        if (s is null)
        {
            return "null";
        }
        var o = new StringBuilder("\"");
        foreach (var c in s)
        {
            if (c == '\\' || c == '"')
            {
                o.Append('\\').Append(c);
            }
            else if (c == '\n')
            {
                o.Append("\\n");
            }
            else if (c == '\r')
            {
                o.Append("\\r");
            }
            else if (c == '\t')
            {
                o.Append("\\t");
            }
            else if (char.IsControl(c) || c == (char)0x2028 || c == (char)0x2029)
            {
                o.Append('\\').Append('u').Append(((int)c).ToString("x4"));
            }
            else
            {
                o.Append(c);
            }
        }
        return o.Append('"').ToString();
    }

    private static string Version(string? s) => s is null ? "null" : $"Tm1Version.Parse({Literal(s)})";

    public string Emit()
    {
        var o = new StringBuilder(ModelEmitter.Header);
        o.Append(
            """
            using System.Collections.Generic;
            using Skipcheck.Tm1.Client.Version;

            namespace Skipcheck.Tm1.Client.Model;

            /// <summary>What each TM1 version does with a feature beyond what its <c>$metadata</c> says:
            /// endpoints a version declares but answers with nothing, writes it drops or refuses. Each fact
            /// is checked against real servers (#494). Generated from <c>spec/tm1-api.json</c>'s
            /// <c>support</c> section.</summary>
            public static class Tm1SupportFacts
            {
                /// <summary>Every fact, by feature, then range.</summary>
                public static readonly IReadOnlyList<Tm1SupportFact> All =
                [

            """
        );
        foreach (var f in _spec.Support)
        {
            var raw = Spec.Str(f, "status") ?? "";
            var status = Statuses.FirstOrDefault(s => string.Equals(s, raw, StringComparison.OrdinalIgnoreCase))
                ?? throw new InvalidOperationException($"{Spec.Str(f, "feature")}: unknown support status {raw}");
            var observed = string.Join(", ", Spec.Array(f, "observed").Select(v => Version(v.GetString())));
            o.Append(
                $"        new({Literal(Spec.Str(f, "feature"))}, Tm1SupportStatus.{status}, {Version(Spec.Str(f, "from"))}, {Version(Spec.Str(f, "before"))}, [{observed}], {Literal(Spec.Str(f, "reason"))}, {Literal(Spec.Str(f, "replacement"))}, {Literal(Spec.Str(f, "condition"))}),\n"
            );
        }
        o.Append("    ];\n}\n");
        return o.ToString();
    }
}
