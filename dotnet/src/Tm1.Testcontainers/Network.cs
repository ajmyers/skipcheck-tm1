// SPDX-License-Identifier: Apache-2.0

using System;
using System.Threading;
using System.Threading.Tasks;
using DotNet.Testcontainers.Builders;
using DotNet.Testcontainers.Networks;

namespace Skipcheck.Tm1.Testcontainers;

/// <summary>A Docker network for containers that work together, as Testcontainers for Java's
/// <c>Network</c>: made without Docker (so wiring can be set up and checked anywhere), created when
/// the first container on it starts, and removed after the run (or by <see cref="DisposeAsync"/>).</summary>
public sealed class Network : IAsyncDisposable
{
    private readonly Func<string> name;
    private readonly Func<INetwork> build;
    private readonly Lock creating = new();
    private Lazy<INetwork> resource;
    private Task? created;

    // A test's: what creating and removing it do, in place of asking Docker
    private readonly Func<Task>? create;
    private readonly Func<ValueTask>? remove;

    private Network(Func<string> name, Func<INetwork> build, bool reusable = false, Func<Task>? create = null, Func<ValueTask>? remove = null)
    {
        this.name = name;
        this.build = build;
        resource = new Lazy<INetwork>(build, LazyThreadSafetyMode.ExecutionAndPublication);
        IsReusable = reusable;
        this.create = create;
        this.remove = remove;
    }

    /// <summary>For a test: a network that <paramref name="create"/> creates and <paramref name="remove"/> removes, and
    /// never Docker.</summary>
    internal static Network Fake(Func<Task> create, Func<ValueTask> remove)
    {
        var name = "tm1-testcontainers-fake-" + Guid.NewGuid().ToString("N")[..12];
        return new Network(() => name, () => throw new InvalidOperationException("A fake network isn't in Docker"), create: create, remove: remove);
    }

    /// <summary>A new network, with a unique name.</summary>
    public static Network NewNetwork()
    {
        var name = "tm1-testcontainers-" + Guid.NewGuid().ToString("N")[..12];
        return new Network(() => name, () => new NetworkBuilder().WithName(name).Build());
    }

    /// <summary>A Testcontainers for .NET network, to share with containers made elsewhere.</summary>
    public static Network Of(INetwork network)
    {
        ArgumentNullException.ThrowIfNull(network);
        var name = network.Name;
        return new Network(() => name, () => network);
    }

    /// <summary>A reused environment's network, which keeps its Docker network for the next run; its name is read when it's
    /// first needed, as the environment's identity is.</summary>
    internal static Network Reusable(INetwork network) => new(() => network.Name, () => network, reusable: true);

    /// <summary>Its Docker name.</summary>
    public string Name => name();

    /// <summary>Whether it's kept for later runs: a reused environment's network.</summary>
    internal bool IsReusable { get; }

    /// <summary>The Testcontainers for .NET network.</summary>
    public INetwork Resource => resource.Value;

    /// <summary>Removes it, if it was created. A container that starts on it later creates it again.</summary>
    public async ValueTask DisposeAsync()
    {
        if (remove is not null)
        {
            await remove().ConfigureAwait(false);
            return;
        }
        INetwork made;
        lock (creating)
        {
            if (created is null)
            {
                return;
            }
            made = resource.Value;
            // Made anew for the next start, as Java's network is
            created = null;
            resource = new Lazy<INetwork>(build, LazyThreadSafetyMode.ExecutionAndPublication);
        }
        await made.DisposeAsync().ConfigureAwait(false);
    }

    /// <inheritdoc/>
    public override string ToString() => "Network[" + Name + "]";

    /// <summary>Creates it in Docker, once.</summary>
    internal Task CreateAsync(CancellationToken cancellationToken)
    {
        lock (creating)
        {
            created ??= create is not null ? create() : Resource.CreateAsync(CancellationToken.None);
            return created.WaitAsync(cancellationToken);
        }
    }
}
