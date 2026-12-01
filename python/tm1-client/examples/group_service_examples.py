# SPDX-License-Identifier: Apache-2.0

"""Examples for GroupService, quoted in the guide."""

from __future__ import annotations

from skipcheck_tm1 import ODataPath, ODataQuery, Tm1Client
from skipcheck_tm1.model import Group, GroupCreate, User


def members(tm1: Tm1Client) -> list[str | None]:
    # @start region = members
    return [user.name for user in tm1.groups.users("Planners", ODataQuery.none().select(User.NAME))]
    # @end


def create(tm1: Tm1Client) -> Group:
    # @start region = create
    # A group with two existing users, bound by their paths
    users = ODataPath.of("Users")
    return tm1.groups.create(GroupCreate.builder().name("Planners").bind_users(users.key("alice"), users.key("bob")).build())
    # @end
