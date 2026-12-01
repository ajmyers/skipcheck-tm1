// SPDX-License-Identifier: Apache-2.0

import { Group, type GroupCreate, User } from "../../generated/index.js";
import { ODataPath, type ODataQuery } from "../../odata/index.js";
import { Tm1Request } from "../../request.js";
import type { Tm1CallOptions } from "../../session/session.js";
import type { Tm1Stream } from "../../stream.js";
import { required } from "../../util.js";
import { Tm1Service, type Tm1Endpoints } from "../service.js";

const GROUPS = ODataPath.of("Groups");

/** Security groups: `/Groups` and their users. A user joins an existing group from the user's side:
 * `UserService.setGroups` replaces all of the user's groups, so it takes the groups they're in plus the
 * new one.
 *
 * List a group's members:
 * ```ts
 * const members = (await tm1.groups.users("Finance", ODataQuery.none().select(User.Fields.Name)).toArray()).map((u) => u.Name);
 * ```
 * Create a group with its users:
 * ```ts
 * const users = ODataPath.of("Users");
 * await tm1.groups.create(GroupCreate.builder().name("Planners").bindUsers(users.key("alice"), users.key("bob")).build());
 * ```
 * Add a user to an existing group, keeping their other groups:
 * ```ts
 * const groups = (await tm1.users.groups("alice").toArray()).map((g) => g.Name!);
 * await tm1.users.setGroups("alice", [...groups, "Planners"]);
 * ```
 */
export class GroupService extends Tm1Service {
  /** The endpoints each method implements, by method name, as coverage-gate IDs: the Java client's
   * `@Tm1Endpoint`. */
  static readonly endpoints = {
    list: ["EntitySet Groups"],
    get: ["EntitySet Groups"],
    create: ["EntitySet Groups"],
    delete: ["EntitySet Groups"],
    users: ["Navigation Group/Users"],
  } as const satisfies Tm1Endpoints<GroupService>;

  /** `GET Groups`, streamed. */
  list(query?: ODataQuery | null, options?: Tm1CallOptions): Tm1Stream<Group> {
    return this.session.stream(Tm1Request.list(GROUPS, query, Group), options);
  }

  /** `GET Groups('name')`: the group, or a `Tm1NotFoundException` if there's none. */
  get(name: string, query?: ODataQuery | null, options?: Tm1CallOptions): Promise<Group> {
    return this.session.execute(Tm1Request.get(groupPath(name), query, Group), options);
  }

  /** `POST Groups`: creates a group, with the users the create binds (`GroupCreate.builder().bindUsers(…)`)
   * or nests (new users, created with it). It needs a name; returns the group as created. Afterwards, a
   * user joins it from the user's side, with the groups they're in plus this one (`UserService.setGroups`
   * replaces them all): a group PATCH would replace the group's users. */
  create(group: GroupCreate, options?: Tm1CallOptions): Promise<Group> {
    return this.session.execute(Tm1Request.post(GROUPS, required(group, "group"), Group), options);
  }

  /** `DELETE Groups('name')`: deletes the group; its users stay, without it. */
  delete(name: string, options?: Tm1CallOptions): Promise<void> {
    return this.session.execute(Tm1Request.delete(groupPath(name)), options);
  }

  /** `GET Groups('name')/Users`, streamed. */
  users(name: string, query?: ODataQuery | null, options?: Tm1CallOptions): Tm1Stream<User> {
    return this.session.stream(Tm1Request.list(groupPath(name).nav("Users"), query, User), options);
  }
}

function groupPath(name: string): ODataPath {
  return GROUPS.key(required(name, "name"));
}
