// SPDX-License-Identifier: Apache-2.0

using System.Collections.Generic;
using System.Linq;
using System.Threading.Tasks;
using Skipcheck.Tm1.Client;
using Skipcheck.Tm1.Client.Model;
using Skipcheck.Tm1.Client.OData;

namespace Examples;

/// <summary>Examples for <c>GroupService</c>, shown in the guide.</summary>
public static class GroupServiceExamples
{
    public static IAsyncEnumerable<string> Members(Tm1Client tm1)
    {
        // @start region = members
        return tm1.Groups.UsersAsync("Planners", ODataQuery.None().Select(User.Fields.Name)).Select(user => user.Name!);
        // @end
    }

    public static async Task<Group> Create(Tm1Client tm1)
    {
        // @start region = create
        // A group with two existing users, bound by their paths
        var users = ODataPath.Of("Users");
        return await tm1.Groups.CreateAsync(GroupCreate.Builder().Name("Planners").BindUsers(users.Key("alice"), users.Key("bob")).Build());
        // @end
    }

    public static async Task AddUser(Tm1Client tm1)
    {
        // @start region = add-user
        // alice added to an existing group, keeping her others: SetGroupsAsync replaces her
        // groups, so it gets the ones she's in plus this one
        var groups = await tm1.Users.GroupsAsync("alice", ODataQuery.None().Select(Group.Fields.Name)).Select(group => group.Name!).ToListAsync();
        await tm1.Users.SetGroupsAsync("alice", [.. groups, "Planners"]);
        // @end
    }
}
