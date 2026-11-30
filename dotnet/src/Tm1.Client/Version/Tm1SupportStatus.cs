// SPDX-License-Identifier: Apache-2.0

namespace Skipcheck.Tm1.Client.Version;

/// <summary>What a TM1 version does with a feature that its <c>$metadata</c> can't say, as the Java
/// client's <c>Tm1SupportStatus</c>. A feature no fact covers is supported, as far as this client
/// knows.</summary>
public enum Tm1SupportStatus
{
    /// <summary>The version refuses it: the request fails.</summary>
    Unsupported,

    /// <summary>The version answers, but with nothing: a read gives no rows, whatever there
    /// is.</summary>
    Inert,

    /// <summary>The version accepts the write, and leaves the property as it was.</summary>
    Ignored,

    /// <summary>The version refuses the write: the whole request fails.</summary>
    Rejected,

    /// <summary>It depends on a server setting (<see cref="Tm1SupportFact.Condition"/>): with it
    /// set, the feature is supported; without it, it's inert.</summary>
    Conditional,

    /// <summary>It depends on the arguments: some work, some fail
    /// (<see cref="Tm1SupportFact.Reason"/>).</summary>
    Partial,
}
