// SPDX-License-Identifier: Apache-2.0

using System;
using Skipcheck.Tm1.Client.Version;

namespace Skipcheck.Tm1.Client.Session;

/// <summary>How a view of a session holds calls to what its server's version does: the mode, and who
/// hears the warnings.</summary>
internal sealed record SupportPolicy(Tm1SupportMode Mode, Action<Tm1SupportWarning>? Listener)
{
    /// <summary><see cref="Tm1SupportMode.Warn"/>, heard by no one.</summary>
    public static readonly SupportPolicy Default = new(Tm1SupportMode.Warn, null);
}
