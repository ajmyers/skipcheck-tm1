// SPDX-License-Identifier: Apache-2.0

package examples;

import io.skipcheck.tm1.client.Tm1Client;
import io.skipcheck.tm1.client.model.Job;
import io.skipcheck.tm1.client.odata.ODataQuery;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

/**
 * Examples for {@link io.skipcheck.tm1.client.service.security.JobService}, quoted in its
 * Javadoc.
 */
final class JobServiceExamples {

	Flux<String> busy(Tm1Client tm1) {
		// @start region = busy
		// Active jobs running on TM1 12
		return tm1.jobs()
			.list(ODataQuery.none().select(Job.ID, Job.DESCRIPTION, Job.STATE, Job.ELAPSED_TIME))
			.map(job -> job.id() + ": " + job.description() + " (" + job.state() + ")");
		// @end
	}

	Mono<Void> cancel(Tm1Client tm1, String jobId) {
		// @start region = cancel
		// Cancel an active job by its ID
		return tm1.jobs().cancel(jobId);
		// @end
	}

	private JobServiceExamples() {
	}

}
