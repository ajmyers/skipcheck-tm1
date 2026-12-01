# SPDX-License-Identifier: Apache-2.0

"""Logging on to a TM1 in CAM security through Cognos's LDAP namespace: with the password
(``CAMNamespace``), and with a passport the client gets from Cognos. A port of the Java client's
CamLdapAuthenticationTm1Test. Cognos takes a couple of minutes to start, so the containers are
shared by the module. Runs against both the sync and asyncio clients."""

from __future__ import annotations

from collections.abc import Callable, Iterator
from typing import Any

import pytest

from skipcheck_tm1 import Tm1AuthenticationError, Tm1Client, auth
from skipcheck_tm1.aio import cognos as aio_cognos
from skipcheck_tm1.auth import CognosPassports

from .conftest import CONFIGURED, REASON, LiveRuntime

testcontainers = pytest.importorskip("skipcheck_tm1_testcontainers", reason="tm1-testcontainers starts Cognos and the TM1 in CAM security")

# Skipped without Docker, a TM1 source or a Cognos source (Java's @RequiresCognos); never run
# against the TM1 at TM1_URL, which isn't in this Cognos's CAM security
pytestmark = [pytest.mark.skipif(not CONFIGURED, reason=REASON), pytest.mark.requires_cognos]

VIEWER = 'CAMID("LDAP:u:uid=viewer,ou=people")'


class Stack:
    """Cognos with two LDAP users, a TM1 in CAM security against it, and the administrator's
    client."""

    def __init__(self) -> None:
        source = testcontainers.CognosSource.discover()
        tm1_source = testcontainers.Tm1Source.discover()
        if source is None or tm1_source is None:
            pytest.skip(testcontainers.RequiresCognos.NO_SOURCE_MESSAGE)
        self.cognos = testcontainers.CognosContainer(source).with_user("admin", "adminpw", "Admins").with_user("viewer", "viewerpw", "Readers")
        self.tm1 = testcontainers.Tm1ServerContainer(tm1_source).with_cam_security(self.cognos, "admin")
        self.admin: Tm1Client | None = None

    def start(self) -> Stack:
        self.tm1.start()
        self.admin = Tm1Client.builder().base_url(self.tm1.rest_url).authenticator(auth.cam_namespace("admin", "adminpw", "LDAP")).build()
        return self

    def stop(self) -> None:
        try:
            if self.admin is not None:
                self.admin.close()
        finally:
            self.tm1.stop()
            self.cognos.stop()

    def client(self, live: LiveRuntime, authenticator: Any) -> Any:
        return live.Client.builder().base_url(self.tm1.rest_url).authenticator(authenticator).build()


@pytest.fixture(scope="module")
def stack() -> Iterator[Stack]:
    made = Stack()
    try:
        yield made.start()
    finally:
        made.stop()


def counting(passports: Callable[[], Any], asked: list[int]) -> Callable[[], Any]:
    def passport() -> Any:
        asked[0] += 1
        return passports()

    return passport


def test_logs_on_with_the_password(live: LiveRuntime, stack: Stack) -> None:
    viewer = stack.client(live, auth.cam_namespace("viewer", "viewerpw", "LDAP"))
    try:
        assert live.run(viewer.users.active_user()).name == VIEWER
    finally:
        live.close(viewer)


def test_logs_on_with_a_passport_from_cognos_and_a_fresh_one_after_tm1_drops_the_session(live: LiveRuntime, stack: Stack) -> None:
    asked = [0]
    passports_cls = CognosPassports if live.flavor == "sync" else aio_cognos.CognosPassports
    passports = passports_cls.password(stack.cognos.url, "LDAP", "viewer", "viewerpw")
    viewer = stack.client(live, auth.cam_passport(counting(passports, asked)))
    try:
        assert live.run(viewer.users.active_user()).name == VIEWER
        first = live.run(viewer.session.session_id())
        assert stack.admin is not None
        stack.admin.sessions.close(first)

        assert live.run(viewer.users.active_user()).name == VIEWER, "logged on again"
        assert live.run(viewer.session.session_id()) != first
        assert asked[0] == 2, "a fresh passport for the new login"
    finally:
        live.close(viewer)


def test_refuses_a_wrong_password_once_without_retrying(live: LiveRuntime, stack: Stack) -> None:
    asked = [0]
    passports_cls = CognosPassports if live.flavor == "sync" else aio_cognos.CognosPassports
    wrong = stack.client(live, auth.cam_passport(counting(passports_cls.password(stack.cognos.url, "LDAP", "viewer", "wrong"), asked)))
    try:
        with pytest.raises(Tm1AuthenticationError):
            live.run(wrong.users.active_user())
        with pytest.raises(Tm1AuthenticationError):
            live.run(wrong.users.active_user())
        assert asked[0] == 1, "Cognos asked once: a refusal isn't retried at once"
    finally:
        live.close_quietly(wrong)
    wrong_namespace = stack.client(live, auth.cam_namespace("viewer", "wrong", "LDAP"))
    try:
        with pytest.raises(Tm1AuthenticationError):
            live.run(wrong_namespace.users.active_user())
    finally:
        live.close_quietly(wrong_namespace)
