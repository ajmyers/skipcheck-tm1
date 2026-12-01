// SPDX-License-Identifier: Apache-2.0

using System;
using System.Linq;
using System.Threading.Tasks;
using Skipcheck.Tm1.Client.Model;

namespace Skipcheck.Tm1.Client.Tests.Live;

// Not a port of a Java test class: live tests only the .NET client has. Every other *LiveTests file
// here is a port of the Java class it's named after (LiveTestParityTests).

/// <summary>The client against a real TM1: the server's <c>$metadata</c> against the spec, and cubes.</summary>
public class DotNetOnlyLiveTests
{
    [Tm1Fact]
    public async Task TheServerHasWhatTheSpecSays()
    {
        await using var tm1 = Live.Client();
        var caps = await tm1.Session.CapabilitiesAsync();
        // The spec is generated from the committed snapshots, so a server has what it says when it has
        // exactly what its own schema's snapshot defines (#508): not the spec's endpoints list, which is
        // the generating snapshots' endpoints together, some only TM1 12 has
        var own = ServerAssumptions.OwnSnapshot(caps);
        if (own is null)
        {
            return; // no snapshot is committed for its schema (xUnit 2 can't skip a test once it runs)
        }
        var expected = Version.Tm1Capabilities.Parse(own).Endpoints;
        Assert.Empty(expected.Except(caps.Endpoints).Order(StringComparer.Ordinal));
        Assert.Empty(caps.Endpoints.Except(expected).Order(StringComparer.Ordinal));
    }

    [Tm1Fact]
    public async Task ListsTheModelCubes()
    {
        await using var tm1 = Live.Client();
        var cubes = await tm1.Cubes.ModelCubesAsync(OData.ODataQuery.None().Select(Cube.Fields.Name)).ToListAsync();
        Assert.DoesNotContain(cubes, c => c.Name!.StartsWith('}'));
    }
}
