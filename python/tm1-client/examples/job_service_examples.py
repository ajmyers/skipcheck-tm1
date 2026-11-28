# SPDX-License-Identifier: Apache-2.0

"""Examples for JobService, quoted in the guide."""

from __future__ import annotations

from skipcheck_tm1 import ODataQuery, Tm1Client
from skipcheck_tm1.model import Job


def busy(tm1: Tm1Client) -> list[str]:
    # @start region = busy
    # Active jobs running on TM1 12
    query = ODataQuery.none().select(Job.ID, Job.DESCRIPTION, Job.STATE, Job.ELAPSED_TIME)
    return [f"{job.id}: {job.description} ({job.state})" for job in tm1.jobs.list(query)]
    # @end


def cancel(tm1: Tm1Client, job_id: str) -> None:
    # @start region = cancel
    # Cancel an active job by its ID
    tm1.jobs.cancel(job_id)
    # @end
