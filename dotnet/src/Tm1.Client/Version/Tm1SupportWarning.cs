// SPDX-License-Identifier: Apache-2.0

using System;
using System.Text;
using Skipcheck.Tm1.Client.Errors;

namespace Skipcheck.Tm1.Client.Version;

/// <summary>A call the connected TM1 version may not do what the caller expects with, sent anyway
/// because <see cref="Tm1SupportMode"/> says so, as the Java client's <c>Tm1SupportWarning</c>: a read
/// that answers with nothing, a write that's dropped, or a refusal the facts only extrapolate to this
/// version.</summary>
public sealed record Tm1SupportWarning
{
    /// <summary>A warning.</summary>
    /// <param name="feature">The feature, such as <c>EntitySet Threads</c>.</param>
    /// <param name="status">What the server does with it.</param>
    /// <param name="productVersion">The server's product version, or null if not known.</param>
    /// <param name="reason">What TM1 does, in words.</param>
    /// <param name="replacement">The feature to use instead, or null.</param>
    /// <param name="condition">For <see cref="Tm1SupportStatus.Conditional"/>: the server setting it
    /// depends on, as a path in <c>ActiveConfiguration</c>; otherwise null.</param>
    /// <param name="certified">Whether the status was seen on this very version, rather than
    /// extrapolated from others.</param>
    public Tm1SupportWarning(
        string feature,
        Tm1SupportStatus status,
        Tm1Version? productVersion,
        string reason,
        string? replacement,
        string? condition,
        bool certified
    )
    {
        ArgumentNullException.ThrowIfNull(feature);
        ArgumentNullException.ThrowIfNull(reason);
        Feature = feature;
        Status = status;
        ProductVersion = productVersion;
        Reason = reason;
        Replacement = replacement;
        Condition = condition;
        Certified = certified;
    }

    /// <summary>The feature, such as <c>EntitySet Threads</c>.</summary>
    public string Feature { get; }

    /// <summary>What the server does with it.</summary>
    public Tm1SupportStatus Status { get; }

    /// <summary>The server's product version, or null if not known.</summary>
    public Tm1Version? ProductVersion { get; }

    /// <summary>What TM1 does, in words.</summary>
    public string Reason { get; }

    /// <summary>The feature to use instead, or null.</summary>
    public string? Replacement { get; }

    /// <summary>For <see cref="Tm1SupportStatus.Conditional"/>: the server setting it depends on, as a
    /// path in <c>ActiveConfiguration</c>; otherwise null.</summary>
    public string? Condition { get; }

    /// <summary>Whether the status was seen on this very version, rather than extrapolated from
    /// others.</summary>
    public bool Certified { get; }

    /// <summary>The warning for a support answer, with the fact's reason, replacement and
    /// condition.</summary>
    public static Tm1SupportWarning Of(Tm1Support support, Tm1Version? productVersion)
    {
        ArgumentNullException.ThrowIfNull(support);
        var fact = support.Fact;
        return new Tm1SupportWarning(
            support.Feature,
            support.Status,
            productVersion,
            fact?.Reason ?? "The server's $metadata doesn't declare it.",
            fact?.Replacement,
            fact?.Condition,
            support.Certified
        );
    }

    /// <summary>The warning in words, such as <c>EntitySet Threads answers with nothing on TM1 12.6.7:
    /// TM1 12 lists running work as jobs. Use EntitySet Jobs instead.</c></summary>
    public string Message()
    {
        var does = Status switch
        {
            Tm1SupportStatus.Supported => "is supported",
            Tm1SupportStatus.Unsupported => "is refused",
            Tm1SupportStatus.Inert => "answers with nothing",
            Tm1SupportStatus.Ignored => "is accepted and dropped",
            Tm1SupportStatus.Rejected => "fails the request",
            Tm1SupportStatus.Conditional => "depends on the setting ActiveConfiguration/" + Condition,
            _ => "depends on its arguments",
        };
        var message = new StringBuilder(Feature).Append(' ').Append(does).Append(" on TM1 ").Append(ProductVersion?.ToString() ?? "(version unknown)");
        if (!Certified)
        {
            message.Append(" (seen on other versions, not this one)");
        }
        message.Append(": ").Append(Reason);
        if (Replacement is not null)
        {
            message.Append(" Use ").Append(Replacement).Append(" instead.");
        }
        return message.ToString();
    }

    /// <summary>The refusal of a call to the feature, before sending it: its <c>Missing</c> is the
    /// feature.</summary>
    public Tm1UnsupportedOperationException Refusal() => new(Message(), Feature);
}
