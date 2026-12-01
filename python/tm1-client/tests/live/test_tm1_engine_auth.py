# SPDX-License-Identifier: Apache-2.0

"""Logging on to a TM1 v12 engine through its application (service-to-service) and through OAuth 2.0
bearer tokens from Keycloak, including real error classification and refusal caching. A port of the
Java client's Tm1EngineAuthTm1Test. Runs against both the sync and asyncio clients."""

from __future__ import annotations

import json
import urllib.error
import urllib.parse
import urllib.request
from collections.abc import Iterator
from typing import Any

import pytest

from skipcheck_tm1 import Tm1AuthenticationError, Tm1Dialect, Tm1ErrorKind, Tm1ForbiddenError, auth

from .conftest import LiveRuntime

testcontainers = pytest.importorskip("skipcheck_tm1_testcontainers", reason="tm1-testcontainers starts Keycloak and the TM1 v12 engine")

pytestmark = [pytest.mark.requires_tm1_engine]


class Stack:
    """Keycloak and a TM1 v12 engine taking OAuth 2.0 tokens from it, alongside application logins."""

    def __init__(self) -> None:
        source = testcontainers.Tm1EngineSource.discover()
        if source is None:
            pytest.skip(testcontainers.RequiresTm1Engine.NO_SOURCE_MESSAGE)
        self.keycloak = testcontainers.KeycloakContainer()
        self.engine = testcontainers.Tm1EngineContainer(source).with_user("analyst", "Analysts").with_login("analyst", "analystpw").with_oauth2(self.keycloak)
        self._admin_login: Any = None

    def stop(self) -> None:
        try:
            self.engine.stop()
        finally:
            self.keycloak.stop()

    @property
    def database(self) -> Any:
        return self.engine.database(testcontainers.Tm1EngineContainer.DEFAULT_DATABASE)

    @property
    def admin_login(self) -> Any:
        if self._admin_login is None:
            self._admin_login = self.database.login()
        return self._admin_login

    def client(self, live: LiveRuntime, authenticator: Any) -> Any:
        db = self.database
        return live.Client.builder().base_url(db.rest_url).dialect(Tm1Dialect.v12(db.instance, db.name)).authenticator(authenticator).build()

    def master_realm_token(self) -> str:
        """A real JWT signed by Keycloak's master realm, not the realm TM1 trusts."""
        data = urllib.parse.urlencode({"grant_type": "password", "client_id": "admin-cli", "username": "admin", "password": "admin"}).encode()
        req = urllib.request.Request(
            f"{self.keycloak.url}/realms/master/protocol/openid-connect/token",
            data=data,
            headers={"Content-Type": "application/x-www-form-urlencoded"},
            method="POST",
        )
        with urllib.request.urlopen(req, timeout=30) as resp:
            assert resp.status == 200
            return str(json.loads(resp.read().decode())["access_token"])


@pytest.fixture(scope="module")
def stack() -> Iterator[Stack]:
    made = Stack()
    try:
        made.engine.start()
        yield made
    finally:
        made.stop()


def test_logs_on_through_application_credentials(live: LiveRuntime, stack: Stack) -> None:
    login = stack.database.login("analyst")
    analyst = stack.client(live, auth.application(login.client_id, login.client_secret, login.user))
    try:
        user = live.run(analyst.users.active_user(expand="Groups"))
        assert (user.name or "").lower() == "analyst"
        assert "Analysts" in [g.name for g in (user.groups or [])]
    finally:
        live.close(analyst)


def test_refuses_wrong_application_secret_and_unknown_user(live: LiveRuntime, stack: Stack) -> None:
    login = stack.database.login("analyst")
    wrong_secret = stack.client(live, auth.application(login.client_id, "wrong-secret", login.user))
    try:
        with pytest.raises(Tm1AuthenticationError) as exc:
            live.run(wrong_secret.users.active_user())
        assert exc.value.kind is Tm1ErrorKind.CREDENTIAL_REJECTED
        assert exc.value.error is not None and exc.value.error.code == "invalid_client"
        with pytest.raises(Tm1AuthenticationError):
            live.run(wrong_secret.users.active_user())
    finally:
        live.close_quietly(wrong_secret)

    # The gateway creates a session for the unknown user; the database refuses it (403)
    unknown_user = stack.client(live, auth.application(login.client_id, login.client_secret, "nobody_here"))
    try:
        with pytest.raises(Tm1ForbiddenError) as forbidden:
            live.run(unknown_user.users.active_user())
        assert forbidden.value.kind is Tm1ErrorKind.FORBIDDEN
    finally:
        live.close_quietly(unknown_user)


def test_logs_on_with_a_bearer_token(live: LiveRuntime, stack: Stack) -> None:
    oauth2 = stack.database.oauth2_login("analyst")
    supplied = stack.client(live, auth.bearer(oauth2.token))
    try:
        user = live.run(supplied.users.active_user(expand="Groups"))
        assert (user.name or "").lower() == "analyst"
        assert "Analysts" in [g.name for g in (user.groups or [])]
    finally:
        live.close(supplied)

    fixed = stack.client(live, auth.bearer(oauth2.token()))
    try:
        assert (live.run(fixed.users.active_user()).name or "").lower() == "analyst"
    finally:
        live.close(fixed)


def test_refuses_invalid_and_wrong_realm_bearer_tokens_once_without_retrying(live: LiveRuntime, stack: Stack) -> None:
    asked = [0]

    def wrong_realm_token() -> str:
        asked[0] += 1
        return stack.master_realm_token()

    wrong_realm = stack.client(live, auth.bearer(wrong_realm_token))
    try:
        with pytest.raises(Tm1AuthenticationError) as exc:
            live.run(wrong_realm.users.active_user())
        assert exc.value.kind is Tm1ErrorKind.CREDENTIAL_REJECTED
        with pytest.raises(Tm1AuthenticationError):
            live.run(wrong_realm.users.active_user())
        assert asked[0] == 1, "supplier asked once: a refusal isn't retried at once"
    finally:
        live.close_quietly(wrong_realm)

    malformed = stack.client(live, auth.bearer("not.a.token"))
    try:
        with pytest.raises(Tm1AuthenticationError) as bad:
            live.run(malformed.users.active_user())
        assert bad.value.kind is Tm1ErrorKind.CREDENTIAL_REJECTED
    finally:
        live.close_quietly(malformed)


def kill_session(stack: Stack, session_id: int) -> int:
    """Kills ``session_id`` at the TM1 v12 instance level as the database's admin."""
    db = stack.database
    url = f"{db.engine.url}{db.instance}/api/v1/Sessions({session_id})/tm1s.Close"
    req = urllib.request.Request(
        url,
        data=b"{}",
        headers={"Cookie": stack.admin_login.cookie(), "Content-Type": "application/json"},
        method="POST",
    )
    try:
        with urllib.request.urlopen(req, timeout=30) as resp:
            return int(resp.status)
    except urllib.error.HTTPError as e:
        return int(e.code)


def test_relogs_in_with_application_credentials_after_session_is_killed(live: LiveRuntime, stack: Stack) -> None:
    login = stack.database.login("analyst")
    analyst = stack.client(live, auth.application(login.client_id, login.client_secret, login.user))
    try:
        first = live.run(analyst.session.session_id())
        assert kill_session(stack, first) == 204

        user = live.run(analyst.users.active_user())
        assert (user.name or "").lower() == "analyst"
        assert live.run(analyst.session.session_id()) != first
    finally:
        live.close(analyst)


def test_relogs_in_with_a_fresh_bearer_token_after_session_is_killed(live: LiveRuntime, stack: Stack) -> None:
    oauth2 = stack.database.oauth2_login("analyst")
    issued = [0]

    def fresh_token() -> str:
        issued[0] += 1
        return str(oauth2.token())

    analyst = stack.client(live, auth.bearer(fresh_token))
    try:
        first = live.run(analyst.session.session_id())
        assert issued[0] == 1
        assert kill_session(stack, first) == 204

        user = live.run(analyst.users.active_user())
        assert (user.name or "").lower() == "analyst"
        assert issued[0] == 2, "a fresh bearer token is requested on relogin"
        assert live.run(analyst.session.session_id()) != first
    finally:
        live.close(analyst)
