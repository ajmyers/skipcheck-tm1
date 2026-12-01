// SPDX-License-Identifier: Apache-2.0

package examples;

import java.util.stream.Stream;

import io.skipcheck.tm1.client.Tm1Client;
import io.skipcheck.tm1.client.model.Group;
import io.skipcheck.tm1.client.model.GroupCreate;
import io.skipcheck.tm1.client.model.User;
import io.skipcheck.tm1.client.odata.ODataPath;
import io.skipcheck.tm1.client.odata.ODataQuery;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

/**
 * Examples for {@link io.skipcheck.tm1.client.service.security.GroupService}, quoted in
 * its Javadoc.
 */
final class GroupServiceExamples {

	Flux<String> members(Tm1Client tm1) {
		// @start region = members
		return tm1.groups().users("Planners", ODataQuery.none().select(User.NAME)).map(User::name);
		// @end
	}

	Mono<Group> create(Tm1Client tm1) {
		// @start region = create
		// A group with two existing users, bound by their paths
		ODataPath users = ODataPath.of("Users");
		return tm1.groups()
			.create(GroupCreate.builder().name("Planners").bindUsers(users.key("alice"), users.key("bob")).build());
		// @end
	}

	Mono<Void> addUser(Tm1Client tm1) {
		// @start region = add-user
		// alice added to an existing group, keeping her others: setGroups replaces her
		// groups, so it gets the ones she's in plus this one
		return tm1.users()
			.groups("alice", ODataQuery.none().select(Group.NAME))
			.map(Group::name)
			.collectList()
			.flatMap(groups -> tm1.users()
				.setGroups("alice", Stream.concat(groups.stream(), Stream.of("Planners")).toList()));
		// @end
	}

	private GroupServiceExamples() {
	}

}
