// SPDX-License-Identifier: Apache-2.0

using System;

namespace Skipcheck.Tm1.Client.Version;

/// <summary>How strictly a client holds calls to what the connected TM1 version does, as the Java
/// client's <c>Tm1SupportMode</c>: a feature the server would refuse anyway is refused before
/// sending, and one it would accept and then drop or answer with nothing is sent with a warning.
/// What the server's own <c>$metadata</c> lacks (<see cref="Tm1SupportStatus.Unsupported"/> with no
/// fact) is refused in every mode: the modes govern the support facts, which can be out of date, not
/// <c>$metadata</c>, which can't. <see cref="Tm1SupportStatus.Partial"/> depends on the call's
/// arguments, so it's never held in any mode. <see cref="Tm1SupportModes.Outcome"/> decides.</summary>
public enum Tm1SupportMode
{
    /// <summary>The default. A refusal the facts certify for this version is refused; one they only
    /// extrapolate to it is sent with a warning, as is a read that answers with nothing
    /// (<see cref="Tm1SupportStatus.Inert"/>) and a write that's dropped
    /// (<see cref="Tm1SupportStatus.Ignored"/>).</summary>
    Warn,

    /// <summary>For tests and CI: every warning of <see cref="Warn"/> is a refusal instead, except a
    /// <see cref="Tm1SupportStatus.Conditional"/> feature whose setting couldn't be read, which is only
    /// ever a warning.</summary>
    Strict,

    /// <summary>The escape hatch for facts that are out of date: every call is sent, and the facts
    /// aren't checked.</summary>
    Off,
}

/// <summary>What each <see cref="Tm1SupportMode"/> does with a call: the Java enum's method.</summary>
public static class Tm1SupportModes
{
    /// <summary>What this mode does with a call to a feature.</summary>
    /// <param name="mode">The mode.</param>
    /// <param name="support">What the server does with the feature.</param>
    /// <param name="setting">For a <see cref="Tm1SupportStatus.Conditional"/> feature, whether the
    /// setting it depends on is on, or null if it couldn't be read; ignored otherwise.</param>
    public static Tm1SupportOutcome Outcome(this Tm1SupportMode mode, Tm1Support support, bool? setting)
    {
        ArgumentNullException.ThrowIfNull(support);
        var status = support.Status;
        // From $metadata, not the facts: the server doesn't declare it, whatever the mode
        if (status == Tm1SupportStatus.Unsupported && support.Fact is null)
        {
            return Tm1SupportOutcome.Refuse;
        }
        if (mode == Tm1SupportMode.Off)
        {
            return Tm1SupportOutcome.Send;
        }
        var warned = status switch
        {
            Tm1SupportStatus.Supported or Tm1SupportStatus.Partial => Tm1SupportOutcome.Send,
            Tm1SupportStatus.Inert or Tm1SupportStatus.Ignored => Tm1SupportOutcome.Warn,
            Tm1SupportStatus.Unsupported or Tm1SupportStatus.Rejected => support.Certified ? Tm1SupportOutcome.Refuse : Tm1SupportOutcome.Warn,
            // On, it works; off, it answers with nothing, as Inert
            _ => setting == true ? Tm1SupportOutcome.Send : Tm1SupportOutcome.Warn,
        };
        var unread = status == Tm1SupportStatus.Conditional && setting is null;
        return mode == Tm1SupportMode.Strict && warned == Tm1SupportOutcome.Warn && !unread ? Tm1SupportOutcome.Refuse : warned;
    }
}
