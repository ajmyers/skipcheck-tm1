// SPDX-License-Identifier: Apache-2.0

package io.skipcheck.tm1.client.service.security;

import java.util.Map;
import java.util.Objects;

import io.skipcheck.tm1.client.Tm1Operation;
import io.skipcheck.tm1.client.Tm1Request;
import io.skipcheck.tm1.client.model.DatabaseReplica;
import io.skipcheck.tm1.client.model.Job;
import io.skipcheck.tm1.client.model.Session;
import io.skipcheck.tm1.client.model.Tm1Operations;
import io.skipcheck.tm1.client.odata.ODataPath;
import io.skipcheck.tm1.client.odata.ODataQuery;
import io.skipcheck.tm1.client.service.Tm1Endpoint;
import io.skipcheck.tm1.client.session.Tm1Session;
import io.skipcheck.tm1.client.version.Tm1Capability;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

/**
 * Active jobs on TM1 12 ({@code /Jobs}): what each database replica is running right now,
 * which jobs are blocking it, its session and replica, and cancelling a job. Needs schema
 * 12.2.0 ({@link #waitingOn} needs 12.3.0); on TM1 11, every method fails with
 * {@code Tm1UnsupportedOperationException} before sending a request (use
 * {@link ThreadService} on TM1 11).
 *
 * <p>
 * See what the server is busy with:
 * {@snippet class = examples.JobServiceExamples region = busy}
 *
 * <p>
 * Cancel a running job:
 * {@snippet class = examples.JobServiceExamples region = cancel}
 */
public final class JobService {

	private static final ODataPath JOBS = ODataPath.of("Jobs");

	private static final Tm1Capability JOBS_SET = Tm1Capability.entitySet("Jobs").since("12.2.0");

	private static final Tm1Capability WAITING_ON = Tm1Capability.property("tm1.Job", "WaitingOn").since("12.3.0");

	private static final Tm1Capability JOB_SESSION = Tm1Capability.property("tm1.Job", "Session").since("12.2.0");

	private static final Tm1Capability JOB_REPLICA = Tm1Capability.property("tm1.Job", "Replica").since("12.2.0");

	private final Tm1Session session;

	/**
	 * A service sending its requests through {@code session}.
	 * @param session the session
	 */
	public JobService(Tm1Session session) {
		this.session = Objects.requireNonNull(session, "session");
	}

	/**
	 * {@code GET Jobs}, streamed. Needs schema 12.2.0.
	 * @param query what to select, filter and order
	 * @return the active jobs
	 */
	@Tm1Endpoint("EntitySet Jobs")
	public Flux<Job> list(ODataQuery query) {
		return session.stream(Tm1Request.list(JOBS, query, Job.class).requires(JOBS_SET));
	}

	/**
	 * {@code GET Jobs('id')}. Needs schema 12.2.0.
	 * @param id the job's ID
	 * @param query what to select and expand
	 * @return the job, or a {@code Tm1NotFoundException} if it's gone
	 */
	@Tm1Endpoint("EntitySet Jobs")
	public Mono<Job> get(String id, ODataQuery query) {
		return session.execute(Tm1Request.get(job(id), query, Job.class).requires(JOBS_SET));
	}

	/**
	 * {@code GET Jobs('id')/WaitingOn}, streamed: the jobs blocking this job. Needs
	 * schema 12.3.0.
	 * @param id the job's ID
	 * @param query what to select and filter
	 * @return the blocking jobs
	 */
	@Tm1Endpoint("Navigation Job/WaitingOn")
	public Flux<Job> waitingOn(String id, ODataQuery query) {
		return session.stream(Tm1Request.list(job(id).nav("WaitingOn"), query, Job.class).requires(WAITING_ON));
	}

	/**
	 * {@code GET Jobs('id')/Session}: the session this job is servicing. Needs schema
	 * 12.2.0.
	 * @param id the job's ID
	 * @param query what to select
	 * @return the job's session
	 */
	@Tm1Endpoint("Navigation Job/Session")
	public Mono<Session> session(String id, ODataQuery query) {
		return session.execute(Tm1Request.get(job(id).nav("Session"), query, Session.class).requires(JOB_SESSION));
	}

	/**
	 * {@code GET Jobs('id')/Replica}: the database replica this job is running on. Needs
	 * schema 12.2.0.
	 * @param id the job's ID
	 * @param query what to select
	 * @return the job's database replica
	 */
	@Tm1Endpoint("Navigation Job/Replica")
	public Mono<DatabaseReplica> replica(String id, ODataQuery query) {
		return session
			.execute(Tm1Request.get(job(id).nav("Replica"), query, DatabaseReplica.class).requires(JOB_REPLICA));
	}

	/**
	 * {@code tm1.Cancel}: asks the job to stop what it's doing. Needs schema 12.2.0.
	 * @param id the job's ID
	 * @return completes when the request is accepted
	 */
	@Tm1Endpoint("Action Job/Cancel")
	public Mono<Void> cancel(String id) {
		Tm1Operation operation = Tm1Operations.JOB_CANCEL;
		return session.execute(Tm1Request.post(job(id).action(operation.name()), Map.of(), Void.class)
			.requires(operation.capability()));
	}

	private static ODataPath job(String id) {
		return JOBS.key(Objects.requireNonNull(id, "id"));
	}

}
