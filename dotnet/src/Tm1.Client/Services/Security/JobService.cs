// SPDX-License-Identifier: Apache-2.0

using System.Collections.Generic;
using System.Threading;
using System.Threading.Tasks;
using Skipcheck.Tm1.Client.Model;
using Skipcheck.Tm1.Client.OData;
using Skipcheck.Tm1.Client.Session;
using Skipcheck.Tm1.Client.Version;
using ServerSession = Skipcheck.Tm1.Client.Model.Session;

namespace Skipcheck.Tm1.Client.Services;

/// <summary>Active jobs on TM1 12 (<c>/Jobs</c>): what each database replica is running right now,
/// which jobs are blocking it, its session and replica, and cancelling a job. Needs schema 12.2.0
/// (<see cref="WaitingOnAsync"/> needs 12.3.0); on TM1 11, every method fails with
/// <c>Tm1UnsupportedOperationException</c> before sending a request (use <see cref="ThreadService"/>
/// on TM1 11).</summary>
public sealed class JobService : Tm1Service
{
    private static readonly ODataPath Jobs = ODataPath.Of("Jobs");
    private static readonly Tm1Capability JobsSet = Tm1Capability.EntitySet("Jobs").Since("12.2.0");
    private static readonly Tm1Capability WaitingOnCapability = Tm1Capability.Property("tm1.Job", "WaitingOn").Since("12.3.0");
    private static readonly Tm1Capability SessionCapability = Tm1Capability.Property("tm1.Job", "Session").Since("12.2.0");
    private static readonly Tm1Capability ReplicaCapability = Tm1Capability.Property("tm1.Job", "Replica").Since("12.2.0");

    /// <summary>A service that sends its requests through <paramref name="session"/>.</summary>
    public JobService(Tm1Session session)
        : base(session) { }

    /// <summary><c>GET Jobs</c>, streamed. Needs schema 12.2.0.</summary>
    [Tm1Endpoint("EntitySet Jobs")]
    public IAsyncEnumerable<Job> ListAsync(ODataQuery? query = null, CancellationToken cancellationToken = default) =>
        Session.StreamAsync(Tm1Request.List<Job>(Jobs, query).Requires(JobsSet), cancellationToken);

    /// <summary><c>GET Jobs('id')</c>, or a <c>Tm1NotFoundException</c> if it's gone. Needs schema 12.2.0.</summary>
    [Tm1Endpoint("EntitySet Jobs")]
    public Task<Job> GetAsync(string id, ODataQuery? query = null, CancellationToken cancellationToken = default) =>
        Session.ExecuteAsync(Tm1Request.Get<Job>(JobPath(id), query).Requires(JobsSet), cancellationToken);

    /// <summary><c>GET Jobs('id')/WaitingOn</c>, streamed: the jobs blocking this job. Needs schema 12.3.0.</summary>
    [Tm1Endpoint("Navigation Job/WaitingOn")]
    public IAsyncEnumerable<Job> WaitingOnAsync(string id, ODataQuery? query = null, CancellationToken cancellationToken = default) =>
        Session.StreamAsync(Tm1Request.List<Job>(JobPath(id).Nav("WaitingOn"), query).Requires(WaitingOnCapability), cancellationToken);

    /// <summary><c>GET Jobs('id')/Session</c>: the session this job is servicing. Needs schema 12.2.0.</summary>
    [Tm1Endpoint("Navigation Job/Session")]
    public Task<ServerSession> SessionAsync(string id, ODataQuery? query = null, CancellationToken cancellationToken = default) =>
        Session.ExecuteAsync(Tm1Request.Get<ServerSession>(JobPath(id).Nav("Session"), query).Requires(SessionCapability), cancellationToken);

    /// <summary><c>GET Jobs('id')/Replica</c>: the database replica this job is running on. Needs schema 12.2.0.</summary>
    [Tm1Endpoint("Navigation Job/Replica")]
    public Task<DatabaseReplica> ReplicaAsync(string id, ODataQuery? query = null, CancellationToken cancellationToken = default) =>
        Session.ExecuteAsync(Tm1Request.Get<DatabaseReplica>(JobPath(id).Nav("Replica"), query).Requires(ReplicaCapability), cancellationToken);

    /// <summary><c>tm1.Cancel</c>: asks the job to stop what it's doing. Needs schema 12.2.0.</summary>
    [Tm1Endpoint("Action Job/Cancel")]
    public Task CancelAsync(string id, CancellationToken cancellationToken = default)
    {
        var operation = Tm1Operations.JobCancel;
        return Session.ExecuteAsync(
            Tm1Request.Post(JobPath(id).Action(operation.Name), new Dictionary<string, object?>()).Requires(operation.Capability()),
            cancellationToken
        );
    }

    private static ODataPath JobPath(string id) => Jobs.Key(Require(id, nameof(id)));
}
