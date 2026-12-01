// SPDX-License-Identifier: Apache-2.0

using System;
using System.Threading;
using System.Threading.Tasks;
using DotNet.Testcontainers.Builders;
using DotNet.Testcontainers.Networks;

namespace Skipcheck.Tm1.Testcontainers;

/// <summary>A Docker network for containers that work together, as Testcontainers for Java's
/// <c>Network</c>: made without Docker (so wiring can be set up and checked anywhere), created when
/// the first container on it starts, and removed after the run (or by <see cref="DisposeAsync"/>, if this library made it).</summary>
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

    // Whether this library made it, and so removes it: not a network of the caller's, nor a reused environment's
    private readonly bool owned;

    private Network(Func<string> name, Func<INetwork> build, bool owned, bool reusable = false, Func<Task>? create = null, Func<ValueTask>? remove = null)
    {
        this.name = name;
        this.build = build;
        this.owned = owned;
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
        return new Network(
            () => name,
            () => throw new InvalidOperationException("A fake network isn't in Docker"),
            owned: true,
            create: create,
            remove: remove
        );
    }

    /// <summary>A new network, with a unique name.</summary>
    public static Network NewNetwork()
    {
        var name = "tm1-testcontainers-" + Guid.NewGuid().ToString("N")[..12];
        return new Network(() => name, () => new NetworkBuilder().WithName(name).Build(), owned: true);
    }

    /// <summary>A Testcontainers for .NET network, to share with containers made elsewhere.</summary>
    public static Network Of(INetwork network)
    {
        ArgumentNullException.ThrowIfNull(network);
        var name = network.Name;
        return new Network(() => name, () => network, owned: false);
    }

    /// <summary>A reused environment's network, which keeps its Docker network for the next run; its name is read when it's
    /// first needed, as the environment's identity is.</summary>
    internal static Network Reusable(INetwork network) => new(() => network.Name, () => network, owned: false, reusable: true);

    /// <summary>Its Docker name.</summary>
    public string Name => name();

    /// <summary>Whether it's kept for later runs: a reused environment's network.</summary>
    internal bool IsReusable { get; }

    /// <summary>The Testcontainers for .NET network.</summary>
    public INetwork Resource => resource.Value;

    /// <summary>Removes it, if this library made it (with <see cref="NewNetwork"/>) and it was created; a container that
    /// starts on it later creates it again. A network of yours (<see cref="Of"/>), or a reused environment's, is
    /// yours, and stays. If Docker refuses (a container is still on it), it stays created, and what it's created with
    /// is kept for the next start.</summary>
    public async ValueTask DisposeAsync()
    {
        if (!owned)
        {
            return;
        }
        INetwork? made;
        lock (creating)
        {
            if (created is null)
            {
                return;
            }
            made = remove is null ? resource.Value : null;
        }
        if (made is not null)
        {
            await made.DisposeAsync().ConfigureAwait(false);
        }
        else
        {
            await remove!().ConfigureAwait(false);
        }
        lock (creating)
        {
            // Made anew for the next start, as Java's network is
            created = null;
            resource = new Lazy<INetwork>(build, LazyThreadSafetyMode.ExecutionAndPublication);
        }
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
