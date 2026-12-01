// SPDX-License-Identifier: Apache-2.0

namespace Skipcheck.Tm1.Client.Version;

/// <summary>What a client does with a call to a feature, by its <see cref="Tm1Support"/> and the
/// <see cref="Tm1SupportMode"/>, as the Java client's <c>Tm1SupportOutcome</c>.</summary>
public enum Tm1SupportOutcome
{
    /// <summary>Sends the call, saying nothing.</summary>
    Send,

    /// <summary>Sends the call, and warns the caller with a <see cref="Tm1SupportWarning"/>.</summary>
    Warn,

    /// <summary>Refuses the call before sending it, with a
    /// <see cref="Errors.Tm1UnsupportedOperationException"/>.</summary>
    Refuse,
}
