// SPDX-License-Identifier: Apache-2.0

using System.Collections.Generic;
using System.Linq;
using System.Threading.Tasks;
using Skipcheck.Tm1.Client;
using Skipcheck.Tm1.Client.Model;
using Skipcheck.Tm1.Client.OData;

namespace Examples;

/// <summary>Examples for <c>JobService</c>, shown in the guide.</summary>
public static class JobServiceExamples
{
    public static IAsyncEnumerable<string> Busy(Tm1Client tm1)
    {
        // @start region = busy
        // Active jobs running on TM1 12
        return tm1
            .Jobs.ListAsync(ODataQuery.None().Select(Job.Fields.Id, Job.Fields.Description, Job.Fields.State, Job.Fields.ElapsedTime))
            .Select(job => $"{job.Id}: {job.Description} ({job.State})");
        // @end
    }

    public static Task Cancel(Tm1Client tm1, string jobId)
    {
        // @start region = cancel
        // Cancel an active job by its ID
        return tm1.Jobs.CancelAsync(jobId);
        // @end
    }
}
