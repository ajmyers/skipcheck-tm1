// SPDX-License-Identifier: Apache-2.0

package io.skipcheck.tm1.client.service.security;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;

import io.skipcheck.tm1.client.conformance.Conformance;
import io.skipcheck.tm1.client.conformance.ConformanceTm1;
import io.skipcheck.tm1.client.error.Tm1NotFoundException;
import io.skipcheck.tm1.client.error.Tm1UnsupportedOperationException;
import io.skipcheck.tm1.client.model.DatabaseReplica;
import io.skipcheck.tm1.client.model.Job;
import io.skipcheck.tm1.client.model.JobState;
import io.skipcheck.tm1.client.model.ReplicaRole;
import io.skipcheck.tm1.client.model.Session;
import io.skipcheck.tm1.client.odata.Filter;
import io.skipcheck.tm1.client.odata.ODataQuery;

/**
 * JobService against a fake TM1. Every call is recorded to
 * {@code spec/conformance/calls/JobServiceTest.json}, which the Python, .NET and
 * TypeScript clients replay.
 */
class JobServiceTest {

	@RegisterExtension
	static final Conformance conformance = new Conformance("12.6.0", "12.6.7");

	private ConformanceTm1 tm1() {
		return conformance.tm1();
	}

	@Test
	void listsJobs() {
		tm1()
			.json("{\"value\":[{\"ID\":\"j1\",\"Description\":\"POST /api/v1/Processes('Load')/tm1.ExecuteWithReturn\","
					+ "\"State\":\"Running\",\"ElapsedTime\":\"PT3S\",\"WaitTime\":\"PT0S\"},"
					+ "{\"ID\":\"j2\",\"Description\":\"GET /api/v1/Cubes\",\"State\":\"Waiting\","
					+ "\"ElapsedTime\":\"PT10S\",\"WaitTime\":\"PT2S\"}]}");
		List<Job> jobs = conformance.call("jobs", "list", ODataQuery.none());
		assertThat(jobs).extracting(Job::id).containsExactly("j1", "j2");
		assertThat(jobs.get(0).state()).isEqualTo(JobState.RUNNING);
		assertThat(jobs.get(0).elapsedTime()).isEqualTo(Duration.ofSeconds(3));
		assertThat(jobs.get(1).state()).isEqualTo(JobState.WAITING);
		assertThat(jobs.get(1).waitTime()).isEqualTo(Duration.ofSeconds(2));
		assertThat(tm1().last().key()).isEqualTo("GET Jobs");

		tm1().json("{\"value\":[{\"ID\":\"j1\"}]}");
		conformance.call("jobs", "list",
				ODataQuery.none()
					.select("ID")
					.filter(Filter.raw("State eq 'Running'"))
					.orderByDescending("ElapsedTime")
					.top(1));
		assertThat(tm1().last().target()).startsWith("Jobs?$select=ID&$filter=");
	}

	@Test
	void getsAJob() {
		tm1().json("{\"ID\":\"j1\",\"Description\":\"Load\",\"State\":\"Running\",\"ElapsedTime\":\"PT1S\"}");
		Job job = conformance.call("jobs", "get", "j1", ODataQuery.none().select("ID", "Description", "State"));
		assertThat(job.id()).isEqualTo("j1");
		assertThat(tm1().last().key()).isEqualTo("GET Jobs('j1')?$select=ID,Description,State");

		tm1().error(404, "278", "'missing' can not be found in collection of type 'Job'.");
		assertThat(conformance.fail("jobs", "get", "missing", ODataQuery.none()))
			.isInstanceOf(Tm1NotFoundException.class);
	}

	@Test
	void readsAJobsWaitingOnSessionAndReplica() {
		tm1().json("{\"value\":[{\"ID\":\"j0\",\"Description\":\"Lock holder\",\"State\":\"Running\","
				+ "\"ElapsedTime\":\"PT5S\"}]}");
		List<Job> blockers = conformance.call("jobs", "waitingOn", "j2", ODataQuery.none().select("ID", "Description"));
		assertThat(blockers).extracting(Job::id).containsExactly("j0");
		assertThat(tm1().last().key()).isEqualTo("GET Jobs('j2')/WaitingOn?$select=ID,Description");

		tm1().json("{\"ID\":7,\"Context\":\"Nightly load\"}");
		Session session = conformance.call("jobs", "session", "j1", ODataQuery.none().select("ID", "Context"));
		assertThat(session.id()).isEqualTo(7L);
		assertThat(tm1().last().key()).isEqualTo("GET Jobs('j1')/Session?$select=ID,Context");

		tm1().json("{\"ID\":\"r1\",\"State\":\"Ready\",\"Role\":\"Leader\"}");
		DatabaseReplica replica = conformance.call("jobs", "replica", "j1", ODataQuery.none().select("ID", "Role"));
		assertThat(replica.id()).isEqualTo("r1");
		assertThat(replica.role()).isEqualTo(ReplicaRole.LEADER);
		assertThat(tm1().last().key()).isEqualTo("GET Jobs('j1')/Replica?$select=ID,Role");
	}

	@Test
	void cancelsAJob() {
		tm1().status(204);
		conformance.call("jobs", "cancel", "j1");
		ConformanceTm1.Recorded post = tm1().last();
		assertThat(post.key()).isEqualTo("POST Jobs('j1')/tm1.Cancel");
		assertThat(post.text()).isEqualTo("{}");

		tm1().error(404, "278", "'missing' can not be found in collection of type 'Job'.");
		assertThat(conformance.fail("jobs", "cancel", "missing")).isInstanceOf(Tm1NotFoundException.class);
	}

	@Test
	void failsFastAgainstTm1V11() {
		tm1().schema("11.8.35").productVersion("11.8.03500.6");
		assertThat(conformance.fail("jobs", "list", ODataQuery.none()))
			.isInstanceOf(Tm1UnsupportedOperationException.class)
			.hasMessageContaining("entity set Jobs")
			.hasMessageContaining("12.2.0");
		assertThat(conformance.fail("jobs", "get", "j1", ODataQuery.none()))
			.isInstanceOf(Tm1UnsupportedOperationException.class)
			.hasMessageContaining("entity set Jobs")
			.hasMessageContaining("12.2.0");
		assertThat(conformance.fail("jobs", "waitingOn", "j1", ODataQuery.none()))
			.isInstanceOf(Tm1UnsupportedOperationException.class)
			.hasMessageContaining("Job.WaitingOn")
			.hasMessageContaining("12.3.0");
		assertThat(conformance.fail("jobs", "session", "j1", ODataQuery.none()))
			.isInstanceOf(Tm1UnsupportedOperationException.class)
			.hasMessageContaining("Job.Session")
			.hasMessageContaining("12.2.0");
		assertThat(conformance.fail("jobs", "replica", "j1", ODataQuery.none()))
			.isInstanceOf(Tm1UnsupportedOperationException.class)
			.hasMessageContaining("Job.Replica")
			.hasMessageContaining("12.2.0");
		assertThat(conformance.fail("jobs", "cancel", "j1")).isInstanceOf(Tm1UnsupportedOperationException.class)
			.hasMessageContaining("Job.Cancel")
			.hasMessageContaining("12.2.0");
		assertThat(tm1().requests()).isEmpty();
	}

	@Test
	void refusesAMissingId() {
		assertThat(conformance.fail("jobs", "get", null, ODataQuery.none())).isInstanceOf(NullPointerException.class);
		assertThat(conformance.fail("jobs", "waitingOn", null, ODataQuery.none()))
			.isInstanceOf(NullPointerException.class);
		assertThat(conformance.fail("jobs", "session", null, ODataQuery.none()))
			.isInstanceOf(NullPointerException.class);
		assertThat(conformance.fail("jobs", "replica", null, ODataQuery.none()))
			.isInstanceOf(NullPointerException.class);
		assertThat(conformance.fail("jobs", "cancel", (Object) null)).isInstanceOf(NullPointerException.class);
		assertThat(tm1().requests()).isEmpty();
	}

}
