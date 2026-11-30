// SPDX-License-Identifier: Apache-2.0

using System;
using System.Collections.Generic;
using System.Linq;
using System.Text.RegularExpressions;

namespace Skipcheck.Tm1.Client.Version;

/// <summary>What a TM1 server does with one feature: the answer to
/// <see cref="Tm1Capabilities.Status"/>, as the Java client's <c>Tm1Support</c>. A feature is a
/// coverage-gate endpoint ID, such as <c>EntitySet Threads</c> or <c>Action Cube/Unload</c>, or a
/// write, by verb, type and property path, such as <c>Patch User/Enabled</c>.</summary>
public sealed partial record Tm1Support
{
    private const string Name = "[A-Za-z_][A-Za-z0-9_.]*";

    /// <summary>An answer.</summary>
    /// <param name="feature">The feature.</param>
    /// <param name="status">What the server does with it: <see cref="Tm1SupportStatus.Supported"/> if
    /// nothing says otherwise.</param>
    /// <param name="fact">The fact the status comes from, or null if it comes from the server's
    /// <c>$metadata</c> or no fact covers the feature.</param>
    /// <param name="certified">Whether the status was seen on this very version: the server's own
    /// <c>$metadata</c> says so, or the fact was observed on it. A status extrapolated from other
    /// versions isn't, nor is <see cref="Tm1SupportStatus.Supported"/> for want of a fact.</param>
    /// <exception cref="ArgumentException">The feature isn't an endpoint ID or a write, or a fact is
    /// given for <see cref="Tm1SupportStatus.Supported"/>, or one for another feature.</exception>
    public Tm1Support(string feature, Tm1SupportStatus status, Tm1SupportFact? fact, bool certified)
    {
        RequireFeature(feature);
        if (fact is not null && (status == Tm1SupportStatus.Supported || fact.Feature != feature))
        {
            throw new ArgumentException($"A {status} answer for {feature} can't come from the fact for {fact.Feature} ({fact.Status})", nameof(fact));
        }
        Feature = feature;
        Status = status;
        Fact = fact;
        Certified = certified;
    }

    /// <summary>The feature.</summary>
    public string Feature { get; }

    /// <summary>What the server does with it.</summary>
    public Tm1SupportStatus Status { get; }

    /// <summary>The fact the status comes from, or null.</summary>
    public Tm1SupportFact? Fact { get; }

    /// <summary>Whether the status was seen on this very version.</summary>
    public bool Certified { get; }

    /// <summary>What the facts say a version does with a feature, without its <c>$metadata</c>: the
    /// status of the fact whose range holds the version, or <see cref="Tm1SupportStatus.Supported"/> if
    /// none does. Certified if the fact was observed on that very version. With no version, no fact
    /// applies.</summary>
    /// <exception cref="ArgumentException">The feature isn't an endpoint ID or a write, or two facts for
    /// it hold the version.</exception>
    public static Tm1Support Of(string feature, Tm1Version? productVersion, IEnumerable<Tm1SupportFact> facts)
    {
        RequireFeature(feature);
        ArgumentNullException.ThrowIfNull(facts);
        if (productVersion is null)
        {
            return new Tm1Support(feature, Tm1SupportStatus.Supported, null, false);
        }
        var applying = facts.Where(f => f.Feature == feature && f.AppliesTo(productVersion)).ToList();
        if (applying.Count > 1)
        {
            throw new ArgumentException($"Two facts for {feature} hold version {productVersion}", nameof(facts));
        }
        if (applying.Count == 0)
        {
            return new Tm1Support(feature, Tm1SupportStatus.Supported, null, false);
        }
        var fact = applying[0];
        return new Tm1Support(feature, fact.Status, fact, fact.ObservedOn(productVersion));
    }

    /// <summary>What a feature that's an endpoint needs the server's <c>$metadata</c> to define,
    /// qualified with TM1's <c>tm1</c> alias where it's a type's; null for a write, which only the facts
    /// say anything about.</summary>
    internal static Tm1Capability? CapabilityOf(string feature)
    {
        var m = Endpoint().Match(RequireFeature(feature));
        if (!m.Success)
        {
            return null;
        }
        if (m.Groups[1].Success)
        {
            var name = m.Groups[2].Value;
            return m.Groups[1].Value switch
            {
                "EntitySet" => Tm1Capability.EntitySet(name),
                "Singleton" => Tm1Capability.Singleton(name),
                _ => Tm1Capability.UnboundOperation(name),
            };
        }
        // An operation bound to a collection is found on its element type
        var type = "tm1." + Regex.Replace(m.Groups[4].Value, @"^Collection\((.*)\)$", "$1");
        return m.Groups[3].Value == "Navigation"
            ? Tm1Capability.Property(type, m.Groups[5].Value)
            : Tm1Capability.BoundOperation(type, "tm1." + m.Groups[5].Value);
    }

    private static string RequireFeature(string feature)
    {
        ArgumentNullException.ThrowIfNull(feature);
        if (!Endpoint().IsMatch(feature) && !Write().IsMatch(feature))
        {
            throw new ArgumentException(
                $"Not a feature: '{feature}' (expected an endpoint ID such as 'EntitySet Threads' or 'Action Cube/Unload', or a write such as 'Patch User/Enabled')",
                nameof(feature)
            );
        }
        return feature;
    }

    // An endpoint ID: its kind, then a name, or a type and a name
    [GeneratedRegex(
        "^(?:(EntitySet|Singleton|ActionImport|FunctionImport) ("
            + Name
            + ")|(Action|Function|Navigation) ("
            + Name
            + "|Collection\\("
            + Name
            + "\\))/("
            + Name
            + "))$"
    )]
    private static partial Regex Endpoint();

    // A write: its verb, a type, and a property path
    [GeneratedRegex("^(?:Create|Patch) " + Name + "(?:/" + Name + ")+$")]
    private static partial Regex Write();
}
