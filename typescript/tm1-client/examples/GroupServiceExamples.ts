// SPDX-License-Identifier: Apache-2.0

import { type Group, GroupCreate, ODataPath, ODataQuery, User, type Tm1Client } from "@skipcheck/tm1-client";

// Examples for GroupService, quoted in its documentation.

export async function members(tm1: Tm1Client): Promise<string[]> {
  // @start region = members
  const users = await tm1.groups.users("Planners", ODataQuery.none().select(User.Fields.Name)).toArray();
  return users.map((user) => user.Name!);
  // @end
}

export async function create(tm1: Tm1Client): Promise<Group> {
  // @start region = create
  // A group with two existing users, bound by their paths
  const users = ODataPath.of("Users");
  return tm1.groups.create(GroupCreate.builder().name("Planners").bindUsers(users.key("alice"), users.key("bob")).build());
  // @end
}
