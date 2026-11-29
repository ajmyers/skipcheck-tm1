// SPDX-License-Identifier: Apache-2.0

import { Job, ODataQuery, type Tm1Client } from "@skipcheck/tm1-client";

// Examples for JobService, quoted in its documentation.

export async function busy(tm1: Tm1Client): Promise<string[]> {
  // @start region = busy
  // Active jobs running on TM1 12
  const query = ODataQuery.none().select(Job.Fields.ID, Job.Fields.Description, Job.Fields.State, Job.Fields.ElapsedTime);
  const jobs = await tm1.jobs.list(query).toArray();
  return jobs.map((job) => `${job.ID}: ${job.Description} (${job.State})`);
  // @end
}

export async function cancel(tm1: Tm1Client, jobId: string): Promise<void> {
  // @start region = cancel
  // Cancel an active job by its ID
  await tm1.jobs.cancel(jobId);
  // @end
}
