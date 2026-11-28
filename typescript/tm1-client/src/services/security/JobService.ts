// SPDX-License-Identifier: Apache-2.0

import { DatabaseReplica, Job, Session, Tm1Operations } from "../../generated/index.js";
import { ODataPath, type ODataQuery } from "../../odata/index.js";
import { Tm1Request } from "../../request.js";
import type { Tm1CallOptions, Tm1Session } from "../../session/session.js";
import type { Tm1Stream } from "../../stream.js";
import { required } from "../../util.js";
import { Tm1Capability } from "../../version/index.js";
import type { Tm1Endpoints } from "../service.js";

const JOBS = ODataPath.of("Jobs");

const JOBS_SET = Tm1Capability.entitySet("Jobs").since("12.2.0");
const WAITING_ON = Tm1Capability.property("tm1.Job", "WaitingOn").since("12.3.0");
const JOB_SESSION = Tm1Capability.property("tm1.Job", "Session").since("12.2.0");
const JOB_REPLICA = Tm1Capability.property("tm1.Job", "Replica").since("12.2.0");

/** Active jobs on TM1 12 (`/Jobs`): what each database replica is running right now, which jobs are
 * blocking it, its session and replica, and cancelling a job. Needs schema 12.2.0 (`waitingOn`
 * needs 12.3.0); on TM1 11, every method fails with `Tm1UnsupportedOperationException` before
 * sending a request (use `ThreadService` on TM1 11).
 *
 * See what the server is busy with:
 * ```ts
 * const query = ODataQuery.none().select(Job.Fields.ID, Job.Fields.Description, Job.Fields.State, Job.Fields.ElapsedTime);
 * const busy = await tm1.jobs.list(query).toArray();
 * ```
 * Cancel a running job:
 * ```ts
 * const job = await tm1.jobs.list().filter((j) => j.Description?.includes("Load") ?? false).first();
 * if (job) await tm1.jobs.cancel(job.ID!);
 * ```
 *
 * Unlike the other services, it isn't a `Tm1Service`: Java's `session(id, query)` method would clash
 * with that class's `session` property, so it keeps its session to itself.
 */
export class JobService {
  /** The endpoints each method implements, by method name, as coverage-gate IDs: the Java client's
   * `@Tm1Endpoint`. */
  static readonly endpoints = {
    list: ["EntitySet Jobs"],
    get: ["EntitySet Jobs"],
    waitingOn: ["Navigation Job/WaitingOn"],
    session: ["Navigation Job/Session"],
    replica: ["Navigation Job/Replica"],
    cancel: ["Action Job/Cancel"],
  } as const satisfies Tm1Endpoints<JobService>;

  readonly #session: Tm1Session;

  /** A service sending its requests through `session`. */
  constructor(session: Tm1Session) {
    if (!session) throw new TypeError("session is required");
    this.#session = session;
  }

  /** `GET Jobs`, streamed. Needs schema 12.2.0. */
  list(query?: ODataQuery | null, options?: Tm1CallOptions): Tm1Stream<Job> {
    return this.#session.stream(Tm1Request.list(JOBS, query, Job).requires(JOBS_SET), options);
  }

  /** `GET Jobs('id')`: the job, or a `Tm1NotFoundException` if it's gone. Needs schema 12.2.0. */
  get(id: string, query?: ODataQuery | null, options?: Tm1CallOptions): Promise<Job> {
    return this.#session.execute(Tm1Request.get(jobPath(id), query, Job).requires(JOBS_SET), options);
  }

  /** `GET Jobs('id')/WaitingOn`, streamed: the jobs blocking this job. Needs schema 12.3.0. */
  waitingOn(id: string, query?: ODataQuery | null, options?: Tm1CallOptions): Tm1Stream<Job> {
    return this.#session.stream(Tm1Request.list(jobPath(id).nav("WaitingOn"), query, Job).requires(WAITING_ON), options);
  }

  /** `GET Jobs('id')/Session`: the session this job is servicing. Needs schema 12.2.0. */
  session(id: string, query?: ODataQuery | null, options?: Tm1CallOptions): Promise<Session> {
    return this.#session.execute(Tm1Request.get(jobPath(id).nav("Session"), query, Session).requires(JOB_SESSION), options);
  }

  /** `GET Jobs('id')/Replica`: the database replica this job is running on. Needs schema 12.2.0. */
  replica(id: string, query?: ODataQuery | null, options?: Tm1CallOptions): Promise<DatabaseReplica> {
    return this.#session.execute(Tm1Request.get(jobPath(id).nav("Replica"), query, DatabaseReplica).requires(JOB_REPLICA), options);
  }

  /** `tm1.Cancel`: asks the job to stop what it's doing. Needs schema 12.2.0. */
  cancel(id: string, options?: Tm1CallOptions): Promise<void> {
    const operation = Tm1Operations.JobCancel;
    return this.#session.execute(Tm1Request.post(jobPath(id).action(operation.name), {}).requires(operation.capability()), options);
  }
}

function jobPath(id: string): ODataPath {
  return JOBS.key(required(id, "id"));
}
