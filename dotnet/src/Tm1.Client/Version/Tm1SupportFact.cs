// SPDX-License-Identifier: Apache-2.0

using System;
using System.Collections.Generic;
using System.Linq;

namespace Skipcheck.Tm1.Client.Version;

/// <summary>What a range of TM1 versions does with a feature, beyond what their <c>$metadata</c>
/// says: a declared endpoint that answers with nothing, a write a version drops or refuses; as the
/// Java client's <c>Tm1SupportFact</c>. The generated <c>Tm1SupportFacts.All</c> holds every fact,
/// from <c>spec/tm1-api.json</c>'s <c>support</c> section, which is checked against real servers;
/// every client has the same facts.</summary>
public sealed record Tm1SupportFact
{
    /// <summary>A fact.</summary>
    /// <param name="feature">A coverage-gate endpoint ID such as <c>EntitySet Threads</c>, or a
    /// write, by verb, type and property path, such as <c>Patch User/Enabled</c>.</param>
    /// <param name="status">What the versions do with it.</param>
    /// <param name="from">The first version it holds for, or null for every earlier one.</param>
    /// <param name="before">The version it no longer holds from, or null for every later one.</param>
    /// <param name="observed">The versions it was seen on: the range extrapolates from them.</param>
    /// <param name="reason">What TM1 does, in words.</param>
    /// <param name="replacement">The feature to use instead, or null.</param>
    /// <param name="condition">For <see cref="Tm1SupportStatus.Conditional"/>: the server setting it
    /// depends on, as a path in <c>ActiveConfiguration</c>, such as
    /// <c>Administration/LegacyTransactionLog</c>; otherwise null.</param>
    public Tm1SupportFact(
        string feature,
        Tm1SupportStatus status,
        Tm1Version? from,
        Tm1Version? before,
        IEnumerable<Tm1Version> observed,
        string reason,
        string? replacement = null,
        string? condition = null
    )
    {
        ArgumentNullException.ThrowIfNull(feature);
        ArgumentNullException.ThrowIfNull(observed);
        ArgumentNullException.ThrowIfNull(reason);
        if (status == Tm1SupportStatus.Supported)
        {
            throw new ArgumentException(feature + ": a fact's status isn't Supported; a supported feature has no fact", nameof(status));
        }
        Feature = feature;
        Status = status;
        From = from;
        Before = before;
        Observed = observed.ToList().AsReadOnly();
        Reason = reason;
        Replacement = replacement;
        Condition = condition;
    }

    /// <summary>The feature: a coverage-gate endpoint ID, or a write by verb, type and property
    /// path.</summary>
    public string Feature { get; }

    /// <summary>What the versions do with it.</summary>
    public Tm1SupportStatus Status { get; }

    /// <summary>The first version it holds for, or null for every earlier one.</summary>
    public Tm1Version? From { get; }

    /// <summary>The version it no longer holds from, or null for every later one.</summary>
    public Tm1Version? Before { get; }

    /// <summary>The versions it was seen on: the range extrapolates from them.</summary>
    public IReadOnlyList<Tm1Version> Observed { get; }

    /// <summary>What TM1 does, in words.</summary>
    public string Reason { get; }

    /// <summary>The feature to use instead, or null.</summary>
    public string? Replacement { get; }

    /// <summary>For <see cref="Tm1SupportStatus.Conditional"/>: the server setting it depends on;
    /// otherwise null.</summary>
    public string? Condition { get; }

    /// <summary>Whether <paramref name="other"/> is the same fact: every component equal, the
    /// observed versions in order, as the Java record's <c>equals</c>.</summary>
    public bool Equals(Tm1SupportFact? other) =>
        other is not null
        && Feature == other.Feature
        && Status == other.Status
        && Equals(From, other.From)
        && Equals(Before, other.Before)
        && Observed.SequenceEqual(other.Observed)
        && Reason == other.Reason
        && Replacement == other.Replacement
        && Condition == other.Condition;

    /// <inheritdoc/>
    public override int GetHashCode()
    {
        var hash = new HashCode();
        hash.Add(Feature);
        hash.Add(Status);
        hash.Add(From);
        hash.Add(Before);
        foreach (var v in Observed)
        {
            hash.Add(v);
        }
        hash.Add(Reason);
        hash.Add(Replacement);
        hash.Add(Condition);
        return hash.ToHashCode();
    }

    /// <summary>Whether the fact holds for a version: it's in <c>[From, Before)</c>.</summary>
    public bool AppliesTo(Tm1Version version)
    {
        ArgumentNullException.ThrowIfNull(version);
        return (From is null || version.IsAtLeast(From)) && (Before is null || version.IsBefore(Before));
    }

    /// <summary>Whether the fact was seen on this very version, compared as versions are (so
    /// <c>11.8.3500.6</c> is <c>11.8.03500.6</c>), rather than extrapolated to it.</summary>
    public bool ObservedOn(Tm1Version version)
    {
        ArgumentNullException.ThrowIfNull(version);
        return Observed.Contains(version);
    }
}
