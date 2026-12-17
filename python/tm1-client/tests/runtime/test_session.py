# SPDX-License-Identifier: Apache-2.0

"""The session, ported from the Java client's Tm1SessionTest, Tm1SessionReloginTest,
Tm1SessionImpersonationTest, Tm1SessionViewsTest, Tm1SessionBatchTest and
Tm1SessionCapabilitiesTest: the same behaviour, in both flavors."""

from __future__ import annotations

import asyncio
import base64
import contextlib
import gzip
import http.server
import json
import logging
import random
import re
import socket
import ssl
import threading
import time
from collections.abc import Callable, Iterator
from datetime import timedelta
from typing import Any

import httpx2
import pytest

from skipcheck_tm1 import (
    Bind,
    ODataPath,
    ODataQuery,
    Tm1ApiError,
    Tm1AuthenticationError,
    Tm1BadRequestError,
    Tm1Capabilities,
    Tm1Capability,
    Tm1Dialect,
    Tm1ErrorKind,
    Tm1ForbiddenError,
    Tm1NotFoundError,
    Tm1ProtocolError,
    Tm1Request,
    Tm1ServerError,
    Tm1SessionClosedError,
    Tm1Timeouts,
    Tm1TransportError,
    Tm1UnsupportedOperationError,
    Tm1Version,
    auth,
)
from skipcheck_tm1._generated.model import CheckFeedersSelection, Cube
from skipcheck_tm1._generated.operations import Tm1Operations
from skipcheck_tm1._generated.support import Tm1SupportFacts
from skipcheck_tm1._protocol import Call, async_result, has_wait_applied
from skipcheck_tm1.aio import AsyncTm1Client
from skipcheck_tm1.aio import cognos as aio_cognos
from skipcheck_tm1.client import Tm1Client

from ..conftest import BASE, SNAPSHOT, target
from .conftest import SERVER, Clock, Runtime, each, json_response, text_response

LOGIN = "GET ActiveSession?$select=ID"
CLOSE = "POST ActiveSession/tm1.Close"


def cookie(request: httpx2.Request) -> str | None:
    value = request.headers.get("cookie")
    return None if value is None else value.split("=", 1)[1]


def requests_to(rt: Runtime, line: str) -> list[httpx2.Request]:
    return [r for r in rt.fake.requests if target(r) == line]


def server(rt: Runtime, answer: object = None) -> None:
    """Answers ``GET Server?$select=Name`` (and anything else) as Java's tests do."""
    rt.fake.respond = (lambda r: {"Name": "tm1"}) if answer is None else answer  # type: ignore[assignment]


# Tm1SessionTest


def outcome(rt: Runtime, call: Any, seconds: float = 5.0) -> BaseException | None:
    """What a call fails with, or None if it succeeds; fails the test if it's still running after
    ``seconds`` (Java's ``verify(Duration)``), so a call that hangs can't hang the tests."""
    if rt.flavor == "sync":
        ended: list[BaseException | None] = []

        def go() -> None:
            try:
                call()
                ended.append(None)
            except BaseException as e:  # noqa: BLE001
                ended.append(e)

        thread = threading.Thread(target=go, daemon=True)
        thread.start()
        thread.join(seconds)
        assert ended, f"still running after {seconds} s"
        return ended[0]

    async def bounded() -> BaseException | None:
        task = asyncio.ensure_future(call())
        done, _ = await asyncio.wait({task}, timeout=seconds)
        if not done:
            task.cancel()
            pytest.fail(f"still running after {seconds} s")
        return task.exception()

    return rt.run(bounded())


def test_gives_up_on_an_authenticator_that_never_answers(rt: Runtime) -> None:
    if rt.flavor == "sync":
        pytest.skip("the sync session can't give up on a call that blocks without a thread of its own, which the library never starts")

    class Never:
        def authorization(self) -> Any:
            return asyncio.Event().wait()

        def describe(self) -> str:
            return "Never"

    session = rt.session(rt.builder().authenticator(Never()).timeouts(Tm1Timeouts.builder().login(0.1).build()))
    error = outcome(rt, lambda: session.execute(SERVER))
    assert isinstance(error, Tm1TransportError), error
    assert error.phase is Tm1TransportError.Phase.CONNECT and error.is_retryable(), "nothing was sent to TM1"
    assert "Never" in str(error) and "0.1" in str(error)
    assert outcome(rt, lambda: session.close()) is None
    assert rt.fake.login_requests == []


def test_gives_up_on_a_cognos_that_never_answers(rt: Runtime) -> None:
    # In both flavors, the authenticators that ask Cognos are bounded by their HTTP client's timeouts
    def silent(request: httpx2.Request) -> httpx2.Response:
        raise httpx2.ReadTimeout("timed out", request=request)

    client = httpx2.Client if rt.flavor == "sync" else httpx2.AsyncClient
    logon = auth.cognos_logon if rt.flavor == "sync" else aio_cognos.cognos_logon
    authenticator = logon("http://cognos:9300", "LDAP", "alice", "secret", http_client=lambda: client(transport=httpx2.MockTransport(silent)))
    session = rt.session(rt.builder().authenticator(authenticator))
    error = outcome(rt, lambda: session.execute(SERVER))
    assert isinstance(error, Tm1ProtocolError) and "Cognos" in str(error), error
    assert outcome(rt, lambda: session.close()) is None
    assert rt.fake.login_requests == []


def test_passes_an_authenticators_own_timeout_through_unchanged(rt: Runtime) -> None:
    # Only the session's own timeout becomes a transport error: what the authenticator raises is the caller's to read
    def no_passport() -> str:
        raise TimeoutError("Cognos took too long")

    session = rt.session(rt.builder().authenticator(auth.cam_passport(no_passport)))
    error = rt.raises(TimeoutError, lambda: session.connect())
    assert str(error) == "Cognos took too long"


def test_logs_in_once_for_concurrent_first_requests_and_sends_only_the_cookie_afterwards(rt: Runtime) -> None:
    def login(request: httpx2.Request) -> httpx2.Response:
        time.sleep(0.05)  # widen the window for the threads
        return json_response(200, {"ID": 7}, "TM1SessionId=abc; Path=/api/; HttpOnly")

    rt.fake.on_login = login
    server(rt)
    session = rt.session()
    rt.gather(*(lambda: session.execute(SERVER) for _ in range(3)))
    assert len(rt.fake.login_requests) == 1
    assert rt.fake.login_requests[0].headers["authorization"] == "Basic YWRtaW46YXBwbGU="
    sent = requests_to(rt, "GET Server?$select=Name")
    assert len(sent) == 3
    for r in sent:
        assert cookie(r) == "abc"
        assert "authorization" not in r.headers, "no credentials after login"
        assert r.headers["odata-version"] == "4.0" and r.headers["odata-maxversion"] == "4.0"
    assert rt.run(session.session_id()) == 7


def test_finds_the_session_cookie_by_name_among_others(rt: Runtime) -> None:
    rt.fake.on_login = lambda r: json_response(200, {"ID": 3}, "other=1; Path=/", "TM1SessionId=right; Path=/api/; HttpOnly", "more=2")
    server(rt)
    rt.run(rt.session().execute(SERVER))
    assert cookie(requests_to(rt, "GET Server?$select=Name")[0]) == "right"


def test_reports_refused_credentials_and_can_try_again_on_the_next_request(rt: Runtime) -> None:
    rt.fake.on_login = each(
        json_response(401, None, "TM1SessionId=anon; Path=/api/"),
        json_response(200, {"ID": 2}, "TM1SessionId=ok; Path=/api/"),
    )
    server(rt)
    session = rt.session(rt.builder().timeouts(Tm1Timeouts.builder().refused_login(0).build()))
    error = rt.raises(Tm1AuthenticationError, lambda: session.execute(SERVER))
    assert error.kind is Tm1ErrorKind.CREDENTIAL_REJECTED
    assert requests_to(rt, "GET Server?$select=Name") == [], "nothing sent without a session"
    rt.run(session.execute(SERVER))
    assert len(rt.fake.login_requests) == 2


def test_maps_error_responses_through_the_classifier(rt: Runtime) -> None:
    rt.fake.respond = lambda r: json_response(404, {"error": {"code": "278", "message": "'Nope' can not be found in collection of type 'Cube'."}})
    error = rt.raises(Tm1NotFoundError, lambda: rt.session().execute(Tm1Request.get(ODataPath.of("Cubes").key("Nope"), ODataQuery.none(), dict)))
    assert error.status == 404 and error.error.code == "278"
    assert error.url == BASE + "Cubes('Nope')"


def test_uses_the_sessions_own_classifier(rt: Runtime) -> None:
    from skipcheck_tm1 import Tm1ConflictError, Tm1ErrorClassifier
    from skipcheck_tm1.errors import Rule

    rt.fake.respond = lambda r: json_response(400, {"error": {"code": "1", "message": "Cube is frozen"}})
    classifier = Tm1ErrorClassifier.defaults().with_rule(Rule.of_message("frozen", Tm1ErrorKind.LOCKED))
    session = rt.session(rt.builder().error_classifier(classifier))
    error = rt.raises(Tm1ConflictError, lambda: session.execute(SERVER))
    assert error.kind is Tm1ErrorKind.LOCKED


def test_reads_a_plain_text_error_body_as_the_message(rt: Runtime) -> None:
    rt.fake.respond = lambda r: text_response(400, "Error: Bad Request\r\nSomething TM1 says in plain text.\r\n")
    error = rt.raises(Tm1ApiError, lambda: rt.session().execute(SERVER))
    assert error.error.message == "Something TM1 says in plain text."


def test_reads_text_and_no_content_and_sends_json_bodies(rt: Runtime) -> None:
    rt.fake.respond = lambda r: "11.8.03500.6" if r.method == "GET" else None
    session = rt.session()
    text = rt.run(session.execute(Tm1Request.text(ODataPath.of("Configuration").nav("ProductVersion").value())))
    assert text == "11.8.03500.6"
    assert rt.run(session.execute(Tm1Request.post(ODataPath.of("Cubes").key("Sales").action("tm1.Lock"), None))) is None
    get, lock = rt.fake.requests
    assert get.headers["accept"] == "text/plain, application/json"
    assert lock.headers["content-type"] == "application/json" and lock.content == b"{}"


def test_reads_bytes_that_arent_utf8_as_the_replacement_character(rt: Runtime) -> None:
    # As TM1's transaction log gives a password's hash, with "é" (two bytes) beside it
    hash = b"\xe0\xecr\xff\xff"
    body = '{"value":[{"Name":"é'.encode() + hash + '","Type":"é"}]}'.encode()
    rt.fake.respond = lambda r: httpx2.Response(200, content=body, headers={"Content-Type": "application/json"})
    replaced = "é" + chr(0xFFFD) * 2 + "r" + chr(0xFFFD) * 2
    listed = rt.run(rt.session().collect(Tm1Request.list(ODataPath.of("Elements"), ODataQuery.none(), dict)))
    assert listed == [{"Name": replaced, "Type": "é"}]
    assert rt.run(rt.session().execute(Tm1Request.get(ODataPath.of("Elements"), ODataQuery.none(), dict)))["value"][0]["Name"] == replaced


def test_streams_collections_across_next_links(rt: Runtime) -> None:
    pages = {
        "GET Dimensions?$select=Name": {
            "@odata.context": "$metadata#Dimensions(Name)",
            "value": [{"Name": "a"}, {"Name": "b"}],
            "@odata.nextLink": "Dimensions?$skiptoken=2",
        },
        "GET Dimensions?$skiptoken=2": {"value": [{"Name": "c"}]},
    }
    rt.fake.respond = lambda r: pages[target(r)]
    request = Tm1Request.list(ODataPath.of("Dimensions"), ODataQuery.none().select("Name"), dict)
    session = rt.session()
    assert [d["Name"] for d in rt.run(session.collect(request))] == ["a", "b", "c"]
    if rt.flavor == "sync":
        assert [d["Name"] for d in session.stream(request)] == ["a", "b", "c"]
    else:

        async def streamed() -> list[str]:
            return [d["Name"] async for d in session.stream(request)]

        assert rt.run(streamed()) == ["a", "b", "c"]


NEXT_PAGE = "GET Cubes('Sales')/tm1.CheckFeeders?$skiptoken=2"


def check_feeders() -> Tm1Request[Any]:
    """A paged action, with headers a next page keeps (X-Trace) and leaves off, and a timeout of its own."""
    return (
        Tm1Request.post_list(ODataPath.of("Cubes").key("Sales").action("tm1.CheckFeeders"), {}, dict)
        .with_header("X-Trace", "t1")
        .with_header("If-Match", "*")
        .with_header("Content-Type", "application/json")
        .with_timeout(10)
    )


def assert_next_page(nxt: httpx2.Request) -> None:
    assert nxt.content == b""
    assert "content-type" not in nxt.headers
    assert "if-match" not in nxt.headers
    assert nxt.headers["x-trace"] == "t1"
    assert nxt.extensions["timeout"]["read"] == 10, "the request's own timeout"


def test_follows_a_next_link_with_a_get_without_the_body(rt: Runtime) -> None:
    """A next link names a page to read: it's followed with a GET, with no body, whatever the
    request was. Sending the original POST to it would run the action again, or be refused. The
    request's own headers and timeout go with it, but those about a body and the conditions on the
    first request's resource."""
    pages = {
        "POST Cubes('Sales')/tm1.CheckFeeders": {"value": [{"Name": "a"}], "@odata.nextLink": "Cubes('Sales')/tm1.CheckFeeders?$skiptoken=2"},
        NEXT_PAGE: {"value": [{"Name": "b"}]},
    }
    rt.fake.respond = lambda r: pages[target(r)]

    assert [d["Name"] for d in rt.run(rt.session().collect(check_feeders()))] == ["a", "b"]

    assert [target(r) for r in rt.fake.requests] == ["POST Cubes('Sales')/tm1.CheckFeeders", NEXT_PAGE]
    assert_next_page(rt.fake.requests[1])


def test_refuses_to_stream_a_single_response(rt: Runtime) -> None:
    with pytest.raises(ValueError):
        rt.session().stream(SERVER)


def test_refuses_to_execute_a_collection_without_sending_it(rt: Runtime) -> None:
    rt.raises(ValueError, lambda: rt.session().execute(Tm1Request.list(ODataPath.of("Cubes"), ODataQuery.none(), dict)))
    assert rt.fake.requests == [] and rt.fake.login_requests == []


def test_reports_a_body_that_isnt_json_as_the_callers_mistake_not_a_transport_failure(rt: Runtime) -> None:
    bad = Tm1Request.post(ODataPath.of("Cubes"), {"name": object()})
    error = rt.raises((TypeError, ValueError), lambda: rt.session().execute(bad))
    assert not isinstance(error, Tm1TransportError)


def test_passes_other_failures_through_unwrapped(rt: Runtime) -> None:
    def bug(request: httpx2.Request) -> None:
        raise RuntimeError("a bug, not the network")

    rt.fake.respond = bug
    rt.raises(RuntimeError, lambda: rt.session().execute(SERVER))


def test_maps_connect_failures_and_other_transport_failures(rt: Runtime) -> None:
    def fail(request: httpx2.Request) -> None:
        if request.method == "GET":
            raise httpx2.ConnectError("refused", request=request)
        raise httpx2.ReadError("Connection reset", request=request)

    rt.fake.respond = fail
    session = rt.session()
    connect = rt.raises(Tm1TransportError, lambda: session.execute(SERVER))
    assert connect.phase is Tm1TransportError.Phase.CONNECT and not connect.may_have_applied()
    run = Tm1Request.post(ODataPath.of("Processes").key("p").action("tm1.ExecuteWithReturn"), None)
    reset = rt.raises(Tm1TransportError, lambda: session.execute(run))
    assert reset.phase is Tm1TransportError.Phase.RESPONSE and reset.may_have_applied()
    assert not reset.is_retryable(), "a POST that may have run"


def test_rejects_not_modified_as_a_protocol_error(rt: Runtime) -> None:
    rt.fake.respond = lambda r: httpx2.Response(304)
    err = rt.raises(Tm1ProtocolError, lambda: rt.session().execute(SERVER))
    assert not err.is_retryable() and err.may_have_applied()


def test_reads_an_empty_single_response_as_empty(rt: Runtime) -> None:
    rt.fake.respond = lambda r: httpx2.Response(204)
    assert rt.run(rt.session().execute(SERVER)) is None
    cube = Tm1Request.get(ODataPath.of("Cubes").key("Sales"), ODataQuery.none(), Cube)
    assert rt.run(rt.session().execute(cube)) is None
    rt.fake.respond = lambda r: httpx2.Response(200)
    assert rt.run(rt.session().execute(SERVER)) is None
    assert rt.run(rt.session().execute(cube)) is None


def test_maps_tls_handshake_and_connect_timeout_failures_to_connect_phase(rt: Runtime) -> None:
    post = Tm1Request.post(ODataPath.of("Cubes"), {"Name": "Sales"}, dict)

    def tls_fail(request: httpx2.Request) -> None:
        raise httpx2.ConnectError("certificate expired", request=request) from ssl.SSLCertVerificationError(1, "certificate expired")

    rt.fake.respond = tls_fail
    tls = rt.raises(Tm1TransportError, lambda: rt.session().execute(post))
    assert tls.phase is Tm1TransportError.Phase.CONNECT and tls.is_retryable() and not tls.may_have_applied()

    def timeout_fail(request: httpx2.Request) -> None:
        raise httpx2.ConnectTimeout("connection timed out", request=request)

    rt.fake.respond = timeout_fail
    timeout = rt.raises(Tm1TransportError, lambda: rt.session().execute(post))
    assert timeout.phase is Tm1TransportError.Phase.CONNECT and timeout.is_retryable() and not timeout.may_have_applied()


def test_reports_malformed_json_on_single_and_login_as_protocol_errors(rt: Runtime) -> None:
    rt.fake.respond = lambda r: httpx2.Response(200, content=b"{not json", headers={"Content-Type": "application/json"})
    single = rt.raises(Tm1ProtocolError, lambda: rt.session().execute(SERVER))
    assert not single.is_retryable() and single.may_have_applied()

    rt.fake.on_login = lambda r: httpx2.Response(
        200,
        content=b"{not json",
        headers={"Content-Type": "application/json", "Set-Cookie": "TM1SessionId=s1; Path=/api/; HttpOnly"},
    )
    bad_login = rt.raises(Tm1ProtocolError, lambda: rt.session().connect())
    assert not bad_login.is_retryable() and bad_login.may_have_applied()

    rt.fake.on_login = lambda r: httpx2.Response(200, headers={"Set-Cookie": "TM1SessionId=s1; Path=/api/; HttpOnly"})
    empty_login = rt.raises(Tm1ProtocolError, lambda: rt.session().connect())
    assert not empty_login.is_retryable() and empty_login.may_have_applied()


def test_sends_nothing_on_close_if_it_never_logged_in(rt: Runtime) -> None:
    session = rt.session()
    rt.run(session.close())
    assert rt.fake.requests == [] and rt.fake.login_requests == []
    assert session.is_closed
    rt.raises(Tm1SessionClosedError, lambda: session.execute(SERVER))
    assert rt.fake.requests == []


def test_closes_the_session_once_with_a_json_body_and_refuses_requests_afterwards(rt: Runtime) -> None:
    server(rt)
    session = rt.session()
    rt.run(session.execute(SERVER))
    rt.gather(lambda: session.close(), lambda: session.close())
    rt.run(session.close())
    closes = requests_to(rt, CLOSE)
    assert len(closes) == 1
    assert cookie(closes[0]) == "s1"
    assert closes[0].headers["content-type"] == "application/json"
    assert closes[0].headers["connection"] == "close", "not reused after a close"
    rt.raises(Tm1SessionClosedError, lambda: session.execute(SERVER))
    assert len(rt.fake.login_requests) == 1, "a closed session doesn't log in again"


def test_treats_a401_on_close_as_already_closed(rt: Runtime) -> None:
    rt.fake.respond = lambda r: json_response(401) if target(r) == CLOSE else {}
    session = rt.session()
    rt.run(session.connect())
    rt.run(session.close())


class HeldLogin:
    """A login TM1 doesn't answer until it's told to, with the given cookie: Java's ``Sinks.One``
    of the login response."""

    def __init__(self, rt: Runtime, cookie: str, session_id: int) -> None:
        answer = json_response(200, {"ID": session_id}, f"TM1SessionId={cookie}; Path=/api/")
        self.arrived: Any
        self.release: Any
        if rt.flavor == "sync":
            self.arrived, self.release = threading.Event(), threading.Event()

            def held(request: httpx2.Request) -> httpx2.Response:
                self.arrived.set()
                assert self.release.wait(10)
                return answer

            rt.fake.on_login = held
        else:
            self.arrived, self.release = asyncio.Event(), asyncio.Event()

            async def waiting() -> httpx2.Response:
                self.arrived.set()
                await self.release.wait()
                return answer

            # The transport awaits what the fake answers with
            rt.fake.on_login = lambda request: waiting()


def test_waits_for_a_login_in_progress_and_closes_it(rt: Runtime) -> None:
    login = HeldLogin(rt, "late", 5)
    session = rt.session()
    if rt.flavor == "sync":
        first = threading.Thread(target=lambda: session.execute(SERVER), daemon=True)
        first.start()
        assert login.arrived.wait(5)
        closing = threading.Thread(target=session.close, daemon=True)
        closing.start()
        closing.join(0.1)
        assert requests_to(rt, CLOSE) == [], "not before the login has finished"
        login.release.set()
        closing.join(5)
        first.join(5)
        assert not closing.is_alive()
    else:

        async def scenario() -> None:
            first = asyncio.ensure_future(session.execute(SERVER))
            await asyncio.wait_for(login.arrived.wait(), 5)
            closing = asyncio.ensure_future(session.close())
            await asyncio.sleep(0.05)
            assert requests_to(rt, CLOSE) == [], "not before the login has finished"
            login.release.set()
            await asyncio.wait_for(closing, 5)
            await asyncio.gather(first, return_exceptions=True)

        rt.run(scenario())
    closes = requests_to(rt, CLOSE)
    assert len(closes) == 1
    assert cookie(closes[0]) == "late"


def test_finishes_a_login_whose_request_was_cancelled_so_close_can_end_it(rt: Runtime) -> None:
    if rt.flavor == "sync":
        pytest.skip("a blocking call can't be cancelled, so the sync session never abandons a login")
    login = HeldLogin(rt, "orphan", 6)
    session = rt.session()

    async def scenario() -> None:
        first = asyncio.ensure_future(session.execute(SERVER))
        await asyncio.wait_for(login.arrived.wait(), 5)
        first.cancel()
        await asyncio.gather(first, return_exceptions=True)
        login.release.set()
        await asyncio.wait_for(session.close(), 5)

    rt.run(scenario())
    closes = requests_to(rt, CLOSE)
    assert len(closes) == 1
    assert cookie(closes[0]) == "orphan"


def test_observes_login_and_close(rt: Runtime, caplog: pytest.LogCaptureFixture) -> None:
    # Java observes them with Micrometer; this client logs them to ``skipcheck_tm1``, the login with its reason
    caplog.set_level(logging.INFO, logger="skipcheck_tm1")
    session = rt.session()
    rt.run(session.connect())
    rt.run(session.close())
    messages = [r.getMessage() for r in caplog.records if r.name == "skipcheck_tm1"]
    assert [m for m in messages if m.startswith("Logged in")] == [f"Logged in to TM1 at {BASE} as Basic admin (session 1, initial)"]
    assert [m for m in messages if m.startswith("Closed")] == [f"Closed TM1 session 1 at {BASE}"]


# Tm1SessionReloginTest


CREATE = "POST Dimensions"
CREATE_KEY = Tm1Request.post(ODataPath.of("Dimensions"), {"Name": "d"}, dict)


def test_logs_in_again_with_the_cookie_from_the401_and_replays_the_post_once(rt: Runtime) -> None:
    rt.fake.respond = each(json_response(401, None, "TM1SessionId=fresh; Path=/api/; HttpOnly"), json_response(201, {"Name": "d"}))
    rt.fake.on_login = each(
        json_response(200, {"ID": 1}, "TM1SessionId=c1; Path=/api/"),
        lambda r: json_response(200, {"ID": 2}),  # logs in the 401's session: no new cookie
    )
    session = rt.session()
    assert rt.run(session.execute(CREATE_KEY)) == {"Name": "d"}
    logins = rt.fake.login_requests
    assert len(logins) == 2
    assert cookie(logins[1]) == "fresh", "the re-login logs in the session TM1 opened for the 401"
    assert "authorization" in logins[1].headers
    creates = requests_to(rt, CREATE)
    assert [cookie(c) for c in creates] == ["c1", "fresh"]
    assert "authorization" not in creates[1].headers
    assert rt.run(session.session_id()) == 2


def test_observes_the_relogin_with_its_reason(rt: Runtime, caplog: pytest.LogCaptureFixture) -> None:
    # Java observes logins with Micrometer; this client logs them to ``skipcheck_tm1`` with their reason
    caplog.set_level(logging.INFO, logger="skipcheck_tm1")
    rt.fake.respond = each(json_response(401, None, "TM1SessionId=fresh; Path=/api/"), json_response(201, {}))
    session = rt.session()
    rt.run(session.connect())
    rt.run(session.execute(CREATE_KEY))
    logins = [r.getMessage() for r in caplog.records if r.name == "skipcheck_tm1" and r.getMessage().startswith("Logged in")]
    assert len(logins) == 2
    assert logins[0].endswith(", initial)") and logins[1].endswith(", relogin)")


def test_shares_one_relogin_between_requests_that_saw_the_same_expiry(rt: Runtime) -> None:
    session = rt.session()
    if rt.flavor == "sync":
        barrier = threading.Barrier(3)
        relogin_arrived, relogin_release = threading.Event(), threading.Event()
        anon = 0
        anon_lock = threading.Lock()

        def relogin(request: httpx2.Request) -> httpx2.Response:
            relogin_arrived.set()
            assert relogin_release.wait(10)
            return json_response(200, {"ID": 2}, "TM1SessionId=new; Path=/api/")

        def respond(request: httpx2.Request) -> httpx2.Response:
            nonlocal anon
            if cookie(request) == "old":
                barrier.wait(10)
                with anon_lock:
                    anon += 1
                    n = anon
                return json_response(401, None, f"TM1SessionId=anon{n}; Path=/api/")
            return json_response(200, {})

        rt.fake.on_login = each(json_response(200, {"ID": 1}, "TM1SessionId=old; Path=/api/"), relogin)
        rt.fake.respond = respond
        rt.run(session.connect())

        results: list[Any] = [None] * 3
        errors: list[BaseException] = []

        def run_one(slot: int) -> None:
            try:
                results[slot] = session.execute(SERVER)
            except BaseException as e:  # noqa: BLE001
                errors.append(e)

        threads = [threading.Thread(target=run_one, args=(i,), daemon=True) for i in range(3)]
        try:
            for t in threads:
                t.start()
            assert relogin_arrived.wait(5)
            relogin_release.set()
            for t in threads:
                t.join(5)
        except BaseException:
            barrier.abort()
            relogin_release.set()
            for t in threads:
                t.join(5)
            raise
        assert all(not t.is_alive() for t in threads)
        assert not errors, errors
    else:
        arrived = 0
        all_expired = asyncio.Event()
        relogin_arrived, relogin_release = asyncio.Event(), asyncio.Event()

        async def relogin_async() -> httpx2.Response:
            relogin_arrived.set()
            await relogin_release.wait()
            return json_response(200, {"ID": 2}, "TM1SessionId=new; Path=/api/")

        async def respond_async(request: httpx2.Request) -> httpx2.Response:
            nonlocal arrived
            if cookie(request) == "old":
                arrived += 1
                n = arrived
                if arrived == 3:
                    all_expired.set()
                await all_expired.wait()
                return json_response(401, None, f"TM1SessionId=anon{n}; Path=/api/")
            return json_response(200, {})

        rt.fake.on_login = each(json_response(200, {"ID": 1}, "TM1SessionId=old; Path=/api/"), lambda r: relogin_async())
        rt.fake.respond = respond_async
        rt.run(session.connect())

        async def scenario() -> list[Any]:
            tasks = [asyncio.create_task(session.execute(SERVER)) for _ in range(3)]
            try:
                await asyncio.wait_for(relogin_arrived.wait(), 5)
                relogin_release.set()
                return list(await asyncio.wait_for(asyncio.gather(*tasks), 5))
            finally:
                all_expired.set()
                relogin_release.set()
                for task in tasks:
                    if not task.done():
                        task.cancel()
                await asyncio.gather(*tasks, return_exceptions=True)

        results = rt.run(scenario())

    assert results == [{}, {}, {}]
    assert len(rt.fake.login_requests) == 2
    sent = requests_to(rt, "GET Server?$select=Name")
    assert [cookie(r) for r in sent].count("old") == 3
    assert [cookie(r) for r in sent].count("new") == 3


def test_gives_up_if_the_replay_is_refused_too_without_logging_in_again(rt: Runtime) -> None:
    rt.fake.respond = lambda r: json_response(401, None, "TM1SessionId=anon; Path=/api/")
    error = rt.raises(Tm1AuthenticationError, lambda: rt.session().execute(SERVER))
    assert error.kind is Tm1ErrorKind.UNAUTHENTICATED
    assert len(rt.fake.login_requests) == 2
    assert len(rt.fake.requests) == 2


def test_reports_refused_credentials_on_relogin_without_replaying(rt: Runtime) -> None:
    rt.fake.on_login = each(json_response(200, {"ID": 1}, "TM1SessionId=c1; Path=/api/"), json_response(401))
    rt.fake.respond = lambda r: json_response(401, None, "TM1SessionId=anon; Path=/api/")
    error = rt.raises(Tm1AuthenticationError, lambda: rt.session().execute(CREATE_KEY))
    assert error.kind is Tm1ErrorKind.CREDENTIAL_REJECTED
    assert len(requests_to(rt, CREATE)) == 1, "the POST is sent once"


def test_closes_a_session_logged_in_again_rather_than_the_expired_one(rt: Runtime) -> None:
    rt.fake.respond = each(json_response(401, None, "TM1SessionId=fresh; Path=/api/"), json_response(201, {}), None)
    rt.fake.on_login = each(json_response(200, {"ID": 1}, "TM1SessionId=c1; Path=/api/"), json_response(200, {"ID": 2}))
    session = rt.session()
    rt.run(session.execute(CREATE_KEY))
    rt.run(session.close())
    closes = requests_to(rt, CLOSE)
    assert len(closes) == 1 and cookie(closes[0]) == "fresh"


def test_asks_the_authenticator_for_fresh_credentials_on_each_login(rt: Runtime) -> None:
    issued = iter(range(1, 10))
    rt.fake.respond = each(json_response(401, None, "TM1SessionId=fresh; Path=/api/"), json_response(201, {}))
    session = rt.session(rt.builder().authenticator(auth.cam_passport(lambda: f"passport{next(issued)}")))
    rt.run(session.execute(CREATE_KEY))
    assert [r.headers["authorization"] for r in rt.fake.login_requests] == ["CAMPassport passport1", "CAMPassport passport2"]


def test_passes_an_authenticator_failure_through_without_sending_a_login(rt: Runtime) -> None:
    def no_passport() -> str:
        raise RuntimeError("Cognos is down")

    session = rt.session(rt.builder().authenticator(auth.cam_passport(no_passport)))
    error = rt.raises(RuntimeError, lambda: session.connect())
    assert str(error) == "Cognos is down"
    assert rt.fake.login_requests == []


def test_doesnt_log_in_again_once_closed(rt: Runtime) -> None:
    session = rt.session()
    if rt.flavor == "sync":
        arrived, release = threading.Event(), threading.Event()

        def respond(request: httpx2.Request) -> httpx2.Response:
            if target(request) == CLOSE:
                return json_response(204)
            arrived.set()
            assert release.wait(10)
            return json_response(401, None, "TM1SessionId=anon; Path=/api/")

        rt.fake.respond = respond
        rt.run(session.connect())

        caught: list[BaseException] = []

        def run_request() -> None:
            try:
                session.execute(SERVER)
            except BaseException as e:  # noqa: BLE001
                caught.append(e)

        in_flight = threading.Thread(target=run_request, daemon=True)
        try:
            in_flight.start()
            assert arrived.wait(5)
            rt.run(session.close())
        finally:
            release.set()
            in_flight.join(5)
        assert not in_flight.is_alive()
        assert len(caught) == 1 and isinstance(caught[0], Tm1SessionClosedError)
    else:
        arrived_async, release_async = asyncio.Event(), asyncio.Event()

        async def respond_async(request: httpx2.Request) -> httpx2.Response:
            if target(request) == CLOSE:
                return json_response(204)
            arrived_async.set()
            await release_async.wait()
            return json_response(401, None, "TM1SessionId=anon; Path=/api/")

        rt.fake.respond = respond_async
        rt.run(session.connect())

        async def scenario() -> None:
            in_flight = asyncio.create_task(session.execute(SERVER))
            try:
                await asyncio.wait_for(arrived_async.wait(), 5)
                await asyncio.wait_for(session.close(), 5)
                release_async.set()
                with pytest.raises(Tm1SessionClosedError):
                    await asyncio.wait_for(in_flight, 5)
            finally:
                release_async.set()
                if not in_flight.done():
                    in_flight.cancel()
                await asyncio.gather(in_flight, return_exceptions=True)

        rt.run(scenario())

    assert len(rt.fake.login_requests) == 1


# Tm1SessionImpersonationTest


def test_impersonates_at_login_only(rt: Runtime) -> None:
    server(rt)
    session = rt.session(rt.builder().impersonate("alice"))
    rt.run(session.execute(SERVER))
    assert rt.fake.login_requests[0].headers["tm1-impersonate"] == "alice"
    assert "tm1-impersonate" not in rt.fake.requests[0].headers
    assert session.impersonating == "alice"


def test_refuses_names_tm1_would_misread(rt: Runtime) -> None:
    with pytest.raises(ValueError, match="no impersonation"):
        rt.Session.builder().impersonate("")
    with pytest.raises(ValueError):
        rt.Session.builder().impersonate("  ")
    with pytest.raises(ValueError, match="control character"):
        rt.Session.builder().impersonate("a\nb")
    rt.Session.builder().impersonate("carol smith")


def test_sends_a_name_outside_ascii_as_its_utf8_bytes(rt: Runtime) -> None:
    server(rt)
    session = rt.session(rt.builder().impersonate("zoë").session_context("café"))
    rt.run(session.execute(SERVER))

    # The bytes httpx2 puts on the wire, not its reading of them
    login = dict(rt.fake.login_requests[0].headers.raw)
    assert login[b"TM1-Impersonate"] == "zoë".encode()
    assert login[b"TM1-SessionContext"] == "café".encode()


def test_reports_an_unknown_user(rt: Runtime) -> None:
    rt.fake.on_login = lambda r: text_response(400, "Error: Bad Request\r\nThe user specified in the impersonation request does not exist.\r\n")
    error = rt.raises(Tm1BadRequestError, lambda: rt.session(rt.builder().impersonate("nobody")).execute(SERVER))
    assert error.kind is Tm1ErrorKind.UNKNOWN_USER


def test_reports_a_refused_impersonation_whatever_the_wording(rt: Runtime) -> None:
    rt.fake.on_login = lambda r: text_response(403, "Error: Forbidden\r\nSome other version's words.\r\n")
    error = rt.raises(Tm1ForbiddenError, lambda: rt.session(rt.builder().impersonate("Admin")).execute(SERVER))
    assert error.kind is Tm1ErrorKind.IMPERSONATION_REFUSED


def test_names_both_causes_of_a401_when_impersonating(rt: Runtime) -> None:
    rt.fake.on_login = lambda r: json_response(401)
    error = rt.raises(Tm1AuthenticationError, lambda: rt.session(rt.builder().impersonate("bob")).execute(SERVER))
    assert error.kind is Tm1ErrorKind.CREDENTIAL_REJECTED
    assert "bob" in error.error.message and "disabled" in error.error.message


def test_remembers_a_refused_login_and_fails_fast_until_the_back_off_ends(rt: Runtime) -> None:
    rt.fake.on_login = each(json_response(401), json_response(401), json_response(200, {"ID": 9}, "TM1SessionId=ok; Path=/api/"))
    server(rt)
    clock = Clock()
    session = rt.session(rt.builder().timeouts(Tm1Timeouts.builder().refused_login(30).build()).clock(clock))
    rt.raises(Tm1AuthenticationError, lambda: session.execute(SERVER))
    clock.advance(29)
    rt.raises(Tm1AuthenticationError, lambda: session.execute(SERVER))
    assert len(rt.fake.login_requests) == 1, "within the back-off: no new login"
    clock.advance(2)
    rt.raises(Tm1AuthenticationError, lambda: session.execute(SERVER))
    assert len(rt.fake.login_requests) == 2, "after the back-off: tried again"
    clock.advance(31)
    rt.run(session.execute(SERVER))
    assert len(rt.fake.login_requests) == 3


def test_retries_at_once_after_a_failure_that_isnt_a_refusal(rt: Runtime) -> None:
    def reset(request: httpx2.Request) -> httpx2.Response:
        raise httpx2.ReadError("Connection reset", request=request)

    rt.fake.on_login = each(reset, json_response(200, {"ID": 9}, "TM1SessionId=ok; Path=/api/"))
    server(rt)
    session = rt.session()
    rt.raises(Tm1TransportError, lambda: session.execute(SERVER))
    rt.run(session.execute(SERVER))
    assert len(rt.fake.login_requests) == 2


def test_tries_again_at_once_when_the_back_off_is_zero(rt: Runtime) -> None:
    rt.fake.on_login = each(json_response(401), json_response(200, {"ID": 9}, "TM1SessionId=ok; Path=/api/"))
    server(rt)
    session = rt.session(rt.builder().timeouts(Tm1Timeouts.builder().refused_login(0).build()))
    rt.raises(Tm1ApiError, lambda: session.execute(SERVER))
    rt.run(session.execute(SERVER))


# Tm1SessionViewsTest


def test_adds_the_sandbox_to_every_request_of_the_view_and_shares_the_login(rt: Runtime) -> None:
    cube = Tm1Request.get(ODataPath.of("Cubes").key("Sales"), ODataQuery.none().select("Name"), dict)
    base = rt.session()
    what_if = base.with_sandbox("What-if 1")
    rt.run(what_if.execute(cube))
    rt.run(base.execute(cube))
    rt.run(what_if.without_sandbox().execute(cube))
    assert [target(r) for r in rt.fake.requests] == [
        "GET Cubes('Sales')?$select=Name&!sandbox=What-if%201",
        "GET Cubes('Sales')?$select=Name",
        "GET Cubes('Sales')?$select=Name",
    ]
    assert len(rt.fake.login_requests) == 1, "views share one login"
    assert what_if.sandbox == "What-if 1" and base.sandbox is None
    assert repr(what_if) == f"{rt.Session.__name__}[{BASE}, sandbox=What-if 1]"


def test_keeps_a_sandbox_the_request_sets_itself(rt: Runtime) -> None:
    cube = Tm1Request.get(ODataPath.of("Cubes").key("Sales"), ODataQuery.none().select("Name").option("!sandbox", "Mine"), dict)
    rt.run(rt.session().with_sandbox("What-if 1").execute(cube))
    assert target(rt.fake.last) == "GET Cubes('Sales')?$select=Name&!sandbox=Mine"


def test_closing_a_view_closes_the_shared_session(rt: Runtime) -> None:
    base = rt.session()
    rt.run(base.connect())
    rt.run(base.with_sandbox("x").close())
    assert base.is_closed
    assert len(requests_to(rt, CLOSE)) == 1


def test_sends_the_session_context_with_the_login_only(rt: Runtime) -> None:
    server(rt)
    session = rt.session(rt.builder().session_context("planning-app"))
    rt.run(session.execute(SERVER))
    assert rt.fake.login_requests[0].headers["tm1-sessioncontext"] == "planning-app"
    assert "tm1-sessioncontext" not in rt.fake.requests[0].headers


def test_refuses_blank_sandboxes_and_overlong_contexts(rt: Runtime) -> None:
    with pytest.raises(ValueError):
        rt.session().with_sandbox(" ")
    with pytest.raises(ValueError):
        rt.Session.builder().session_context("x" * 251)


# Tm1SessionBatchTest


def test_sends_queued_requests_together_and_hands_each_its_result(rt: Runtime) -> None:
    rt.fake.respond = lambda r: {
        "responses": [
            {"id": "1", "status": 200, "body": {"Name": "Sales"}},
            {"id": "2", "status": 404, "body": {"error": {"code": "278", "message": "'Nope' can not be found"}}},
            {"id": "3", "status": 200, "body": {"value": [{"Name": "a"}, {"Name": "b"}]}},
            {"id": "4", "status": 204},
        ]
    }
    batch = rt.session().batch()
    queued = batch.session
    sales = rt.run(queued.execute(Tm1Request.get(ODataPath.of("Cubes").key("Sales"), ODataQuery.none(), dict)))
    nope = rt.run(queued.execute(Tm1Request.get(ODataPath.of("Cubes").key("Nope"), ODataQuery.none(), dict)))
    listed = rt.run(queued.collect(Tm1Request.list(ODataPath.of("Cubes"), ODataQuery.none(), dict)))
    deleted = rt.run(queued.execute(Tm1Request.delete(ODataPath.of("Cubes").key("Old"))))
    assert batch.size() == 4
    assert rt.fake.requests == [], "nothing sent before run"
    rt.run(batch.run())
    assert sales.result()["Name"] == "Sales"
    with pytest.raises(Tm1NotFoundError):
        nope.result()
    assert deleted.result() is None
    assert [c["Name"] for c in listed.result()] == ["a", "b"]
    assert len(rt.fake.requests) == 1, "one $batch"
    sent = json.loads(rt.fake.requests[0].content)["requests"]
    assert [r["headers"] for r in sent] == [{"accept": "application/json"}] * 4, "each asks for its own media type, in lower case"


def test_refuses_calls_after_it_ran(rt: Runtime) -> None:
    rt.fake.respond = lambda r: {"responses": []}
    batch = rt.session().batch()
    rt.run(batch.run())
    rt.raises(RuntimeError, lambda: batch.session.execute(Tm1Request.delete(ODataPath.of("Cubes").key("x"))))
    rt.raises(RuntimeError, lambda: batch.run())


def test_refuses_a_call_whose_body_cant_be_written_and_still_runs_the_rest(rt: Runtime) -> None:
    rt.fake.respond = lambda r: {"responses": [{"id": "1", "status": 204}]}
    batch = rt.session().batch()
    deleted = rt.run(batch.session.execute(Tm1Request.delete(ODataPath.of("Cubes").key("Old"))))
    unwritable = Tm1Request.post(ODataPath.of("Cubes"), {"name": object()}, dict)
    error = rt.raises((TypeError, ValueError), lambda: batch.session.execute(unwritable))
    assert not isinstance(error, Tm1TransportError)
    # A call made without a Tm1Request, as the generated API's are, is written when it's queued
    rt.raises(ValueError, lambda: batch.session.execute(Call("POST", "Cubes", json_body={"name": object()})))
    assert batch.size() == 1, "never queued"
    rt.run(batch.run())
    assert deleted.result() is None


def test_sends_a_body_as_it_was_when_the_call_was_queued(rt: Runtime) -> None:
    rt.fake.respond = lambda r: {"responses": [{"id": "1", "status": 201, "body": {}}]}
    batch = rt.session().batch()
    body = {"Name": "before"}
    rt.run(batch.session.execute(Tm1Request.post(ODataPath.of("Cubes"), body, dict)))
    body["Name"] = "after"
    rt.run(batch.run())
    assert json.loads(rt.fake.last.content)["requests"][0]["body"] == {"Name": "before"}


def test_fails_every_call_when_tm1_answers_the_batch_with_no_body(rt: Runtime) -> None:
    rt.fake.respond = lambda r: httpx2.Response(200)
    batch = rt.session().batch()
    first = rt.run(batch.session.execute(Tm1Request.delete(ODataPath.of("Cubes").key("a"))))
    second = rt.run(batch.session.execute(Tm1Request.delete(ODataPath.of("Cubes").key("b"))))
    rt.run(batch.run())
    for deferred in (first, second):
        with pytest.raises(Tm1ProtocolError, match="no body"):
            deferred.result()


def test_fails_every_call_when_the_batchs_answer_cant_be_read(rt: Runtime) -> None:
    # Not in the Java tests: there, a response that isn't JSON fails the $batch request, and so every call
    rt.fake.respond = lambda r: text_response(200, "not a batch response")
    batch = rt.session().batch()
    first = rt.run(batch.session.execute(Tm1Request.delete(ODataPath.of("Cubes").key("a"))))
    second = rt.run(batch.session.execute(Tm1Request.delete(ODataPath.of("Cubes").key("b"))))
    rt.run(batch.run())
    for deferred in (first, second):
        with pytest.raises(Tm1ProtocolError):
            deferred.result()


def test_follows_a_next_link_in_an_answer(rt: Runtime) -> None:
    answers(
        rt,
        {
            "POST $batch": {"responses": [{"id": "1", "status": 200, "body": {"value": [{"Name": "a"}], "@odata.nextLink": "Cubes?$skiptoken=2"}}]},
            "GET Cubes?$skiptoken=2": {"value": [{"Name": "b"}]},
        },
    )
    batch = rt.session().with_sandbox("s").batch()
    names = rt.run(batch.session.collect(CUBES))
    rt.run(batch.run())
    assert [cube["Name"] for cube in names.result()] == ["a", "b"]
    assert [target(r) for r in rt.fake.requests] == ["POST $batch", "GET Cubes?$skiptoken=2"], "the link is followed as TM1 gave it"


def test_follows_a_next_link_in_a_batch_with_a_get_without_the_body(rt: Runtime) -> None:
    """A next link in a batch's answer is followed outside the batch, as in
    test_follows_a_next_link_with_a_get_without_the_body."""
    answers(
        rt,
        {
            "POST $batch": {
                "responses": [{"id": "1", "status": 200, "body": {"value": [{"Name": "a"}], "@odata.nextLink": "Cubes('Sales')/tm1.CheckFeeders?$skiptoken=2"}}]
            },
            NEXT_PAGE: {"value": [{"Name": "b"}]},
        },
    )
    batch = rt.session().batch()
    names = rt.run(batch.session.collect(check_feeders()))
    rt.run(batch.run())
    assert [d["Name"] for d in names.result()] == ["a", "b"]
    assert [target(r) for r in rt.fake.requests] == ["POST $batch", NEXT_PAGE]
    assert_next_page(rt.fake.requests[1])


def test_fails_a_call_whose_later_page_fails(rt: Runtime) -> None:
    answers(
        rt,
        {
            "POST $batch": {
                "responses": [
                    {"id": "1", "status": 200, "body": {"value": [{"Name": "a"}], "@odata.nextLink": "Cubes?$skiptoken=2"}},
                    {"id": "2", "status": 204},
                ]
            },
            "GET Cubes?$skiptoken=2": json_response(500, {"error": {"code": "1", "message": "no more"}}),
        },
    )
    batch = rt.session().batch()
    names = rt.run(batch.session.collect(CUBES))
    deleted = rt.run(batch.session.execute(Tm1Request.delete(ODataPath.of("Cubes").key("Old"))))
    rt.run(batch.run())
    with pytest.raises(Tm1ServerError):
        names.result()
    assert deleted.result() is None


def test_splits_a_big_queue(rt: Runtime) -> None:
    rt.fake.respond = lambda r: {"responses": []}
    batch = rt.session().batch()
    for i in range(5):
        rt.run(batch.session.execute(Tm1Request.delete(ODataPath.of("Cubes").key(f"c{i}"))))
    rt.run(batch.run(2))
    assert len(rt.fake.requests) == 3
    rt.raises(ValueError, lambda: rt.session().batch().run(0))


def test_fails_every_call_on_outer_server_error_or_transport_failure(rt: Runtime) -> None:
    rt.fake.respond = lambda r: json_response(503, {"error": {"code": "1", "message": "busy"}})
    batch = rt.session().batch()
    first = rt.run(batch.session.execute(Tm1Request.delete(ODataPath.of("Cubes").key("a"))))
    second = rt.run(batch.session.execute(Tm1Request.delete(ODataPath.of("Cubes").key("b"))))
    rt.run(batch.run())
    for deferred in (first, second):
        with pytest.raises(Tm1ServerError):
            deferred.result()

    def broken(request: httpx2.Request) -> None:
        raise httpx2.ReadError("connection reset", request=request)

    rt.fake.respond = broken
    transport_batch = rt.session().batch()
    t1 = rt.run(transport_batch.session.execute(Tm1Request.delete(ODataPath.of("Cubes").key("a"))))
    t2 = rt.run(transport_batch.session.execute(Tm1Request.delete(ODataPath.of("Cubes").key("b"))))
    rt.run(transport_batch.run())
    for deferred in (t1, t2):
        with pytest.raises(Tm1TransportError):
            deferred.result()


def test_delivers_earlier_chunks_when_a_later_chunk_fails(rt: Runtime) -> None:
    rt.fake.respond = each(
        {"responses": [{"id": "1", "status": 204}, {"id": "2", "status": 204}]},
        json_response(503, {"error": {"code": "1", "message": "busy"}}),
    )
    batch = rt.session().batch()
    calls = [rt.run(batch.session.execute(Tm1Request.delete(ODataPath.of("Cubes").key(f"c{i}")))) for i in range(4)]
    rt.run(batch.run(2))
    assert calls[0].result() is None
    assert calls[1].result() is None
    for deferred in calls[2:]:
        with pytest.raises(Tm1ServerError):
            deferred.result()


def test_fails_an_entry_whose_id_is_missing_from_the_batch_response(rt: Runtime) -> None:
    rt.fake.respond = lambda r: {"responses": [{"id": "1", "status": 204}]}
    batch = rt.session().batch()
    first = rt.run(batch.session.execute(Tm1Request.delete(ODataPath.of("Cubes").key("a"))))
    missing = rt.run(batch.session.execute(Tm1Request.delete(ODataPath.of("Cubes").key("b"))))
    rt.run(batch.run())
    assert first.result() is None
    with pytest.raises(Tm1ProtocolError):
        missing.result()


def test_refuses_raw_byte_requests_in_a_batch(rt: Runtime) -> None:
    rt.fake.respond = lambda r: {"responses": [{"id": "1", "status": 204}]}
    batch = rt.session().batch()
    deleted = rt.run(batch.session.execute(Tm1Request.delete(ODataPath.of("Cubes").key("Old"))))
    rt.raises(ValueError, lambda: batch.session.execute(Tm1Request.bytes(ODataPath.of("Contents").key("Blobs").nav("Content"))))
    rt.raises(ValueError, lambda: batch.session.execute(Tm1Request.put(ODataPath.of("Contents").key("Blobs").nav("Content"), b"abc")))
    assert batch.size() == 1
    rt.run(batch.run())
    assert deleted.result() is None


def test_cancels_unsettled_entries_when_the_batch_run_is_cancelled(rt: Runtime) -> None:
    if rt.flavor == "sync":
        pytest.skip("sync batch.run() has no cancellation token")
    chunk2_started = asyncio.Event()
    never = asyncio.Event()
    calls_seen = 0

    def respond(request: httpx2.Request) -> Any:
        nonlocal calls_seen
        calls_seen += 1
        if calls_seen == 1:
            return json_response(200, {"responses": [{"id": "1", "status": 204}]})

        async def hang() -> httpx2.Response:
            chunk2_started.set()
            await never.wait()
            return json_response(200, {"responses": []})

        return hang()

    rt.fake.respond = respond

    async def run() -> None:
        batch = rt.session().batch()
        first = await batch.session.execute(Tm1Request.delete(ODataPath.of("Cubes").key("c1")))
        second = await batch.session.execute(Tm1Request.delete(ODataPath.of("Cubes").key("c2")))
        third = await batch.session.execute(Tm1Request.delete(ODataPath.of("Cubes").key("c3")))
        task = asyncio.create_task(batch.run(1))
        await asyncio.wait_for(chunk2_started.wait(), timeout=5)
        task.cancel()
        with pytest.raises(asyncio.CancelledError):
            await task
        assert first.result() is None
        with pytest.raises(asyncio.CancelledError):
            second.result()
        with pytest.raises(asyncio.CancelledError):
            third.result()
        assert calls_seen == 2

    rt.run(run())

    # Cancelling while following a paged entry's nextLink also fails sibling paged entries
    # in the same chunk instead of leaking an internal Page object.
    next_started = asyncio.Event()
    never2 = asyncio.Event()

    def paged_respond(request: httpx2.Request) -> Any:
        if target(request) == "POST $batch":
            return json_response(
                200,
                {
                    "responses": [
                        {"id": "1", "status": 200, "body": {"value": [{"Name": "a"}], "@odata.nextLink": "Cubes?$skiptoken=2"}},
                        {"id": "2", "status": 200, "body": {"value": [{"Name": "x"}], "@odata.nextLink": "Dimensions?$skiptoken=2"}},
                    ]
                },
            )

        async def hang_next() -> httpx2.Response:
            next_started.set()
            await never2.wait()
            return json_response(200, {"value": []})

        return hang_next()

    rt.fake.respond = paged_respond

    async def run_paged() -> None:
        batch = rt.session().batch()
        cubes = await batch.session.collect(CUBES)
        dims = await batch.session.collect(Tm1Request.list(ODataPath.of("Dimensions"), ODataQuery.none(), dict))
        task = asyncio.create_task(batch.run())
        await asyncio.wait_for(next_started.wait(), timeout=5)
        task.cancel()
        with pytest.raises(asyncio.CancelledError):
            await task
        with pytest.raises(asyncio.CancelledError):
            cubes.result()
        with pytest.raises(asyncio.CancelledError):
            dims.result()

    rt.run(run_paged())


# Tm1SessionCapabilitiesTest


VERSION = "GET Server?$select=ProductVersion"


def test_reads_the_version_once_inside_the_session(rt: Runtime) -> None:
    seen: list[httpx2.Request] = []
    handler = rt.fake.handler

    def spy(request: httpx2.Request) -> httpx2.Response:
        if target(request) == VERSION:
            seen.append(request)
        return handler(request)

    rt.fake.handler = spy  # type: ignore[method-assign]
    session = rt.session()
    assert rt.run(session.version()) == Tm1Version.parse("11.8.03500.6")
    rt.run(session.version())
    assert len(seen) == 1
    assert cookie(seen[0]) is not None, "never an anonymous read"


def test_fetches_metadata_once_per_server_version_for_every_session_with_the_same_settings(rt: Runtime) -> None:
    seen: list[httpx2.Request] = []
    handler = rt.fake.handler

    def spy(request: httpx2.Request) -> httpx2.Response:
        if target(request) == "GET $metadata":
            seen.append(request)
        return handler(request)

    rt.fake.handler = spy  # type: ignore[method-assign]
    settings = rt.builder()
    first, second = rt.session(settings), rt.session(settings)
    caps = rt.run(first.capabilities())
    assert caps.schema_version == "11.8.35"
    assert caps.product_version == Tm1Version.parse("11.8.03500.6")
    rt.run(second.capabilities())
    assert rt.fake.metadata_reads == 1
    assert [r.headers["accept"] for r in seen] == ["application/xml"]


def test_knows_what_its_server_does_beyond_its_metadata(rt: Runtime) -> None:
    assert rt.run(rt.session().capabilities()).facts == Tm1SupportFacts.ALL


def test_sends_a_request_whose_requirement_the_server_meets(rt: Runtime) -> None:
    order = Tm1Request.get(ODataPath.of("Cubes").key("Sales").function("tm1.DimensionsStorageOrder", {}), ODataQuery.none(), dict).requires(
        Tm1Capability.bound_operation("tm1.Cube", "tm1.DimensionsStorageOrder").since("11.4.0")
    )
    rt.run(rt.session().execute(order))
    assert target(rt.fake.last) == "GET Cubes('Sales')/tm1.DimensionsStorageOrder()"


def test_refuses_a_request_the_server_cant_serve_without_sending_it(rt: Runtime) -> None:
    bananas = Tm1Request.list(ODataPath.of("Bananas"), ODataQuery.none(), dict).requires(Tm1Capability.entity_set("Bananas").since("99.0"))
    error = rt.raises(Tm1UnsupportedOperationError, lambda: rt.session().collect(bananas))
    assert error.missing == "entity set Bananas"
    assert "added in schema 99.0" in str(error) and "reports schema 11.8.35" in str(error)
    assert rt.fake.requests == []


def test_refuses_a_request_the_server_cant_serve_in_a_batch_and_still_sends_the_rest(rt: Runtime) -> None:
    rt.fake.respond = lambda r: {"responses": [{"id": "1", "status": 200, "body": {}}]}
    batch = rt.session().batch()
    bananas = rt.run(
        batch.session.collect(Tm1Request.list(ODataPath.of("Bananas"), ODataQuery.none(), dict).requires(Tm1Capability.entity_set("Bananas").since("99.0")))
    )
    server = rt.run(batch.session.execute(Tm1Request.get(ODataPath.of("Server"), ODataQuery.none(), dict)))
    assert rt.fake.metadata_reads == 0 and rt.fake.login_requests == [], "queueing sends nothing: the check waits for the run"
    rt.run(batch.run())
    with pytest.raises(Tm1UnsupportedOperationError):
        bananas.result()
    assert server.result() == {}
    (sent,) = requests_to(rt, "POST $batch")
    assert "Server" in sent.content.decode() and "Bananas" not in sent.content.decode()


CHECK_FEEDERS = "POST Cubes('Sales')/tm1.CheckFeeders"


def _without_selection(rt: Runtime) -> None:
    """A server whose CheckFeeders has no Selection, as before schema 11.8.32."""
    metadata = re.sub(
        r'(<Action Name="CheckFeeders".*?)<Parameter Name="Selection".*?</Parameter>', r"\1", SNAPSHOT.read_text(encoding="utf-8"), count=1, flags=re.S
    )
    assert metadata != SNAPSHOT.read_text(encoding="utf-8")
    rt.fake.metadata = metadata.encode("utf-8")


def _check_feeders(selection: Any) -> Tm1Request[Any]:
    return (
        Tm1Request.post_list(
            ODataPath.of("Cubes").key("Sales").action("tm1.CheckFeeders"),
            {"Tuple@odata.bind": ["Dimensions('Region')/Hierarchies('Region')/Elements('Total')"], "Selection": selection},
            dict,
        )
        .requires(Tm1Operations.CUBE_CHECK_FEEDERS)
        .with_parameter_default("Selection", "Unfed")
    )


def test_sends_every_parameter_the_server_defines(rt: Runtime) -> None:
    rt.fake.respond = lambda r: {"value": []}
    rt.run(rt.session().collect(_check_feeders("Both")))
    (sent,) = requests_to(rt, CHECK_FEEDERS)
    assert '"Selection":"Both"' in sent.content.decode()


def test_refuses_a_parameter_the_server_doesnt_define_without_sending_it(rt: Runtime) -> None:
    _without_selection(rt)
    error = rt.raises(Tm1UnsupportedOperationError, lambda: rt.session().collect(_check_feeders("Both")))
    assert error.missing == "parameter Selection of Cube.CheckFeeders"
    assert "reports schema 11.8.35" in str(error)
    assert requests_to(rt, CHECK_FEEDERS) == []


def test_leaves_out_a_parameter_the_server_doesnt_define_when_its_value_is_what_leaving_it_out_means(rt: Runtime) -> None:
    _without_selection(rt)
    rt.fake.respond = lambda r: {"value": []}
    rt.run(rt.session().collect(_check_feeders("Unfed")))
    (sent,) = requests_to(rt, CHECK_FEEDERS)
    assert "Tuple@odata.bind" in sent.content.decode() and "Selection" not in sent.content.decode()


def test_compares_a_default_as_json_whatever_its_type_or_key_order(rt: Runtime) -> None:
    _without_selection(rt)
    rt.fake.respond = lambda r: {"value": []}
    rt.run(rt.session().collect(_check_feeders(5).with_parameter_default("Selection", 5)))
    rt.run(rt.session().collect(_check_feeders({"B": 2, "A": 1}).with_parameter_default("Selection", {"A": 1, "B": 2})))
    sent = requests_to(rt, CHECK_FEEDERS)
    assert len(sent) == 2
    assert all("Tuple@odata.bind" in s.content.decode() and "Selection" not in s.content.decode() for s in sent)


def test_leaves_out_a_parameter_in_a_batch_too(rt: Runtime) -> None:
    _without_selection(rt)
    rt.fake.respond = lambda r: {"responses": [{"id": "1", "status": 200, "body": {"value": []}}]}
    batch = rt.session().batch()
    unfed = rt.run(batch.session.collect(_check_feeders("Unfed")))
    both = rt.run(batch.session.collect(_check_feeders("Both")))
    rt.run(batch.run())
    assert unfed.result() == []
    with pytest.raises(Tm1UnsupportedOperationError):
        both.result()
    (sent,) = requests_to(rt, "POST $batch")
    assert "tm1.CheckFeeders" in sent.content.decode() and "Selection" not in sent.content.decode()


def test_knows_the_parameters_a_caller_passes_for_each_kind_of_operation() -> None:
    c = Tm1Capabilities.parse(SNAPSHOT.read_bytes())
    check_feeders = Tm1Operations.CUBE_CHECK_FEEDERS.capability()
    assert c.supports_parameter(check_feeders, "Selection")
    assert not c.supports_parameter(check_feeders, "Cube"), "the binding parameter isn't one a caller passes"
    # The import Update and the actions Cellset/Update and Cube/Update share a name: only the
    # import's own parameters count
    assert c.supports_parameter(Tm1Capability.unbound_operation("Update"), "Cells")
    assert not c.supports_parameter(Tm1Capability.unbound_operation("Update"), "BeginOrdinal")


def test_checks_feeders_with_unfed_on_a_server_without_selection_and_refuses_the_rest(rt: Runtime) -> None:
    _without_selection(rt)
    rt.fake.respond = lambda r: {"value": []}
    cubes = rt.Client(rt.session()).cubes
    rt.run(cubes.check_feeders("Sales", {"Region": "Total"}, CheckFeedersSelection.UNFED))
    (sent,) = requests_to(rt, CHECK_FEEDERS)
    assert "Tuple@odata.bind" in sent.content.decode() and "Selection" not in sent.content.decode()
    rt.raises(Tm1UnsupportedOperationError, lambda: cubes.check_feeders("Sales", {"Region": "Total"}, CheckFeedersSelection.BOTH))
    assert len(requests_to(rt, CHECK_FEEDERS)) == 1


def test_refuses_a_bound_parameter_the_server_doesnt_define_whatever_the_body_is_built_as(rt: Runtime) -> None:
    # A server whose CheckFeeders has no Tuple either: a binding is refused, default or not, and the
    # body is checked as written, here a Bind rather than a key with @odata.bind
    metadata = re.sub(
        r'(<Action Name="CheckFeeders".*?)<Parameter Name="Tuple".*?</Parameter>', r"\1", SNAPSHOT.read_text(encoding="utf-8"), count=1, flags=re.S
    )
    assert metadata != SNAPSHOT.read_text(encoding="utf-8")
    rt.fake.metadata = metadata.encode("utf-8")
    request = (
        Tm1Request.post_list(
            ODataPath.of("Cubes").key("Sales").action("tm1.CheckFeeders"),
            {"Tuple": [Bind(ODataPath.of("Dimensions").key("Region").nav("Hierarchies").key("Region").nav("Elements").key("Total"))]},
            dict,
        )
        .requires(Tm1Operations.CUBE_CHECK_FEEDERS)
        .with_parameter_default("Tuple", "x")
    )
    error = rt.raises(Tm1UnsupportedOperationError, lambda: rt.session().collect(request))
    assert error.missing == "parameter Tuple of Cube.CheckFeeders"
    assert requests_to(rt, CHECK_FEEDERS) == []


def test_checks_the_body_as_it_was_queued_in_a_batch(rt: Runtime) -> None:
    _without_selection(rt)
    rt.fake.respond = lambda r: {"responses": []}
    body = {"Tuple@odata.bind": ["Dimensions('Region')/Hierarchies('Region')/Elements('Total')"], "Selection": "Both"}
    batch = rt.session().batch()
    both = rt.run(
        batch.session.collect(
            Tm1Request.post_list(ODataPath.of("Cubes").key("Sales").action("tm1.CheckFeeders"), body, dict).requires(Tm1Operations.CUBE_CHECK_FEEDERS)
        )
    )
    # A change after queueing isn't sent, so it isn't what's checked either
    del body["Selection"]
    rt.run(batch.run())
    with pytest.raises(Tm1UnsupportedOperationError):
        both.result()


def test_sends_the_body_a_request_is_given_with_its_operation_kept() -> None:
    # Python's own: the session's check replaces a call's body directly, so with_body is held here
    request = _check_feeders("Both").with_body({"Selection": "Unfed"})
    assert request.body == {"Selection": "Unfed"}
    assert request.operation is Tm1Operations.CUBE_CHECK_FEEDERS and request.parameter_defaults == {"Selection": "Unfed"}


def test_checks_no_parameters_once_a_requirement_replaces_the_operation(rt: Runtime) -> None:
    _without_selection(rt)
    rt.fake.respond = lambda r: json_response(400, {"error": {"code": "278", "message": "Invalid parameter"}})
    request = _check_feeders("Both").requires(Tm1Capability.bound_operation("tm1.Cube", "tm1.CheckFeeders"))
    assert request.operation is None
    rt.raises(Tm1BadRequestError, lambda: rt.session().collect(request))


def test_checks_function_parameters_in_direct_calls_and_batches(rt: Runtime) -> None:
    from skipcheck_tm1.odata import ODataLiterals

    start_path = ODataPath.function_import("TailTransactionLog", {"StartTime": ODataLiterals.Raw("2026-01-02T03:04:05Z")})
    with_start = f"GET {start_path}"
    unsupported = Tm1Request.get(start_path, ODataQuery.none(), dict).requires(Tm1Operations.TAIL_TRANSACTION_LOG)
    bare = Tm1Request.get(ODataPath.function_import("TailTransactionLog"), ODataQuery.none(), dict).requires(Tm1Operations.TAIL_TRANSACTION_LOG)

    error = rt.raises(Tm1UnsupportedOperationError, lambda: rt.session().execute(unsupported))
    assert error.missing == "parameter StartTime of operation TailTransactionLog"
    assert requests_to(rt, with_start) == []

    rt.fake.respond = lambda r: {"responses": [{"id": "1", "status": 200, "body": {}}, {"id": "2", "status": 200, "body": {}}]}
    batch = rt.session().batch()
    refused = rt.run(batch.session.execute(unsupported))
    sent = rt.run(batch.session.execute(bare))
    rt.run(batch.run())
    with pytest.raises(Tm1UnsupportedOperationError):
        refused.result()
    assert sent.result() == {}
    batches = requests_to(rt, "POST $batch")
    assert len(batches) == 1
    assert "TailTransactionLog()" in batches[0].content.decode()
    assert "StartTime" not in batches[0].content.decode()

    rt.fake.respond = lambda r: {}
    unchecked = rt.session(rt.builder().check_capabilities(False))
    assert rt.run(unchecked.execute(unsupported)) == {}
    assert len(requests_to(rt, with_start)) == 1


def test_checks_function_parameters_with_quoted_values_and_trailing_segments(rt: Runtime) -> None:
    from skipcheck_tm1.odata import ODataLiterals

    trailing_path = ODataPath.function_import(
        "TailTransactionLog", {"Label": ODataLiterals.Raw("'a,b=c''d'"), "StartTime": ODataLiterals.Raw("2026-01-02T03:04:05Z")}
    ).nav("Entries")
    with_trailing = Tm1Request.get(trailing_path, ODataQuery.none(), dict).requires(Tm1Operations.TAIL_TRANSACTION_LOG)
    error = rt.raises(Tm1UnsupportedOperationError, lambda: rt.session().execute(with_trailing))
    assert error.missing == "parameter StartTime of operation TailTransactionLog"

    quoted_path = ODataPath.function_import("TailTransactionLog", {"Label": ODataLiterals.Raw("'StartTime=1'")}).nav("Entries")
    quoted_only_key = f"GET {quoted_path}"
    rt.fake.respond = lambda r: {}
    quoted_only = Tm1Request.get(quoted_path, ODataQuery.none(), dict).requires(Tm1Operations.TAIL_TRANSACTION_LOG)
    assert rt.run(rt.session().execute(quoted_only)) == {}
    assert len(requests_to(rt, quoted_only_key)) == 1


def test_fails_only_the_calls_that_need_them_in_a_batch_when_the_capabilities_cant_be_read(rt: Runtime) -> None:
    rt.fake.metadata = b"<html>Not metadata</html>"
    rt.fake.respond = lambda r: {"responses": [{"id": "1", "status": 200, "body": {}}]}
    batch = rt.session().batch()
    bananas = rt.run(
        batch.session.collect(Tm1Request.list(ODataPath.of("Bananas"), ODataQuery.none(), dict).requires(Tm1Capability.entity_set("Bananas").since("99.0")))
    )
    server = rt.run(batch.session.execute(Tm1Request.get(ODataPath.of("Server"), ODataQuery.none(), dict)))
    rt.run(batch.run())
    with pytest.raises(Tm1ProtocolError):
        bananas.result()
    assert server.result() == {}


def test_reads_the_version_again_after_logging_in_again(rt: Runtime) -> None:
    reads: list[str] = []
    handler = rt.fake.handler

    def spy(request: httpx2.Request) -> httpx2.Response:
        if target(request) == VERSION:
            reads.append(cookie(request) or "")
        return handler(request)

    rt.fake.handler = spy  # type: ignore[method-assign]
    rt.fake.respond = each(json_response(401, None, "TM1SessionId=fresh; Path=/api/"), {})
    session = rt.session()
    rt.run(session.version())
    rt.run(session.execute(Tm1Request.get(ODataPath.of("Server"), ODataQuery.none(), dict)))
    rt.run(session.version())
    assert len(reads) == 2


def test_reports_metadata_that_isnt_csdl(rt: Runtime) -> None:
    rt.fake.metadata = b"<html>Not metadata</html>"
    rt.raises(Tm1ProtocolError, lambda: rt.session().capabilities())


@pytest.mark.parametrize(
    "metadata",
    [b"", b"not XML at all", b"\x00\x00\x00", b"<html>Not metadata</html>", b'<?xml version="1.0" encoding="bogus-8"?><edmx/>'],
    ids=["empty", "text", "bytes", "another document", "an encoding nobody knows"],
)
def test_reports_metadata_it_cant_read_as_a_protocol_error_not_a_raw_one(rt: Runtime, metadata: bytes) -> None:
    rt.fake.metadata = metadata
    session = rt.session()
    rt.raises(Tm1ProtocolError, lambda: session.capabilities())
    bananas = Tm1Request.list(ODataPath.of("Bananas"), ODataQuery.none(), dict).requires(Tm1Capability.entity_set("Bananas").since("99.0"))
    rt.raises(Tm1ProtocolError, lambda: session.collect(bananas))
    assert rt.fake.requests == []


def test_reports_whatever_stops_metadata_being_read_as_a_protocol_error(monkeypatch: pytest.MonkeyPatch) -> None:
    from skipcheck_tm1 import Tm1Capabilities, version

    def refuse(name: str) -> str:
        raise ValueError(f"can't model {name}")

    monkeypatch.setattr(version, "_simple", refuse)
    with pytest.raises(Tm1ProtocolError, match="can't model"):
        Tm1Capabilities.parse(SNAPSHOT.read_bytes())


def test_refuses_doctypes_so_entities_cant_be_expanded(rt: Runtime) -> None:
    rt.fake.metadata = b"""<?xml version="1.0"?>
        <!DOCTYPE edmx:Edmx [<!ENTITY x SYSTEM "file:///etc/passwd">]>
        <edmx:Edmx Version="4.0" xmlns:edmx="http://docs.oasis-open.org/odata/ns/edmx">&x;</edmx:Edmx>"""
    error = rt.raises(Tm1ProtocolError, lambda: rt.session().capabilities())
    assert "DOCTYPE" in str(error)
    # One that only defines an entity of its own, which a parser would expand, is refused as well
    rt.fake.metadata = b"""<!DOCTYPE edmx:Edmx [<!ENTITY x "expanded">]>
        <edmx:Edmx Version="4.0" xmlns:edmx="http://docs.oasis-open.org/odata/ns/edmx">
          <edmx:DataServices><Schema Namespace="&x;" xmlns="http://docs.oasis-open.org/odata/ns/edm"/></edmx:DataServices>
        </edmx:Edmx>"""
    error = rt.raises(Tm1ProtocolError, lambda: rt.session().capabilities())
    assert "DOCTYPE" in str(error)


def test_reports_an_operation_it_cant_model_as_a_parse_error(rt: Runtime) -> None:
    rt.fake.metadata = b"""
        <edmx:Edmx Version="4.0" xmlns:edmx="http://docs.oasis-open.org/odata/ns/edmx">
          <edmx:DataServices>
            <Schema Namespace="ibm.tm1.api.v1" xmlns="http://docs.oasis-open.org/odata/ns/edm">
              <Action Name="Reserve" IsBound="true"/>
              <EntityContainer Name="API"><EntitySet Name="Cubes" EntityType="ibm.tm1.api.v1.Cube"/></EntityContainer>
            </Schema>
          </edmx:DataServices>
        </edmx:Edmx>"""
    error = rt.raises(Tm1ProtocolError, lambda: rt.session().capabilities())
    assert "Reserve" in str(error)


def test_doesnt_keep_a_failed_read(rt: Runtime) -> None:
    versions = each(json_response(503, {"error": {"code": "1", "message": "busy"}}), None)
    handler = rt.fake.handler

    def flaky(request: httpx2.Request) -> httpx2.Response:
        if target(request) == VERSION:
            answer = versions(request)
            if answer is not None:
                return answer
        return handler(request)

    rt.fake.handler = flaky  # type: ignore[method-assign]
    session = rt.session()
    rt.raises(Tm1ApiError, lambda: session.version())
    assert rt.run(session.version()) == Tm1Version.parse("11.8.03500.6")


# Tm1SessionAsyncTest


RUN = "POST Processes('p')/tm1.ExecuteWithReturn"
MONITOR = "GET _async('a1')"
REQUEST = Tm1Request.post(ODataPath.of("Processes").key("p").action("tm1.ExecuteWithReturn"), None, dict)
CUBES = Tm1Request.list(ODataPath.of("Cubes"), ODataQuery.none(), dict)


def accepted() -> httpx2.Response:
    return httpx2.Response(202, headers={"Location": "../_async('a1')"})


def done(status_line: str, body: str) -> httpx2.Response:
    """A finished monitor's answer: the result as an ``application/http`` message."""
    message = f"HTTP/1.1 {status_line}\r\nContent-Type: application/json\r\nOData-Version: 4.0\r\n\r\n{body}"
    return httpx2.Response(200, content=message.encode(), headers={"Content-Type": "application/http"})


def answers(rt: Runtime, routes: dict[str, Any]) -> None:
    """Answers each request by its ``METHOD path`` (Java's ``FakeTm1.on``)."""

    def respond(request: httpx2.Request) -> Any:
        answer = routes[target(request)]
        return answer(request) if callable(answer) else answer

    rt.fake.respond = respond


def streamed(rt: Runtime, session: Any, request: Any) -> list[Any]:
    """What ``stream`` gives, to its end."""
    if rt.flavor == "sync":
        return list(session.stream(request))

    async def items() -> list[Any]:
        return [item async for item in session.stream(request)]

    return rt.run(items())


def test_reads_a_result_bigger_than_the_codecs_buffer_limit(rt: Runtime) -> None:
    # The Java client's codecs refused to buffer more than 256 KB. Nothing limits a body here: this pins that
    big = "x" * 300_000
    answers(rt, {RUN: accepted(), MONITOR: done("200 OK", json.dumps({"Text": big}))})
    result = rt.run(rt.session().with_async(0.01).execute(REQUEST))
    assert len(result["Text"]) == 300_000


def test_reads_a_big_collection_tm1_gave_at_once(rt: Runtime) -> None:
    big = "x" * 300_000
    answers(rt, {"GET Cubes": {"value": [{"Name": big}]}})
    cubes = streamed(rt, rt.session().with_async(0.01), CUBES)
    assert [len(cube["Name"]) for cube in cubes] == [300_000]


def test_follows_a_next_link_in_a_result(rt: Runtime) -> None:
    answers(
        rt,
        {
            "GET Cubes": {"value": [{"Name": "a"}], "@odata.nextLink": "Cubes?$skiptoken=2"},
            "GET Cubes?$skiptoken=2": {"value": [{"Name": "b"}]},
        },
    )
    session = rt.session().with_async(0.01)
    assert [cube["Name"] for cube in streamed(rt, session, CUBES)] == ["a", "b"]
    assert [cube["Name"] for cube in rt.run(session.collect(CUBES))] == ["a", "b"]
    assert [r.headers.get("Prefer") for r in requests_to(rt, "GET Cubes")] == ["respond-async", "respond-async"]
    # The pages after it are ordinary requests
    assert [r.headers.get("Prefer") for r in requests_to(rt, "GET Cubes?$skiptoken=2")] == [None, None]


def test_follows_a_next_link_in_a_result_it_polled_for(rt: Runtime) -> None:
    # Not in the Java tests, where one decoder reads a result whether TM1 gave it at once or through the monitor
    answers(
        rt,
        {
            "GET Cubes": httpx2.Response(202, headers={"Location": "_async('a1')"}),
            MONITOR: done("200 OK", json.dumps({"value": [{"Name": "a"}], "@odata.nextLink": "Cubes?$skiptoken=2"})),
            "GET Cubes?$skiptoken=2": {"value": [{"Name": "b"}]},
        },
    )
    assert [cube["Name"] for cube in rt.run(rt.session().with_async(0.01).collect(CUBES))] == ["a", "b"]


def test_polls_the_monitor_until_the_result_is_there(rt: Runtime) -> None:
    answers(
        rt,
        {
            RUN: accepted(),
            MONITOR: each(httpx2.Response(202), httpx2.Response(202), done("201 Created", json.dumps({"ProcessExecuteStatusCode": "CompletedSuccessfully"}))),
            "DELETE _async('a1')": None,
        },
    )
    result = rt.run(rt.session().with_async(0.01).execute(REQUEST))
    assert result["ProcessExecuteStatusCode"] == "CompletedSuccessfully"
    assert [r.headers.get("Prefer") for r in requests_to(rt, RUN)] == ["respond-async"]
    assert len(requests_to(rt, MONITOR)) == 3
    assert requests_to(rt, "DELETE _async('a1')") == [], "not deleted once done"


def test_raises_the_error_the_work_ended_with(rt: Runtime) -> None:
    answers(rt, {RUN: accepted(), MONITOR: done("500 Internal Server Error", json.dumps({"error": {"code": "174", "message": "TM1UserException: Cancel"}}))})
    error = rt.raises(Tm1ServerError, lambda: rt.session().with_async(0.01).execute(REQUEST))
    assert "Cancel" in str(error)


def test_reads_an_answer_tm1_gave_at_once(rt: Runtime) -> None:
    answers(rt, {RUN: json_response(201, {"ProcessExecuteStatusCode": "Aborted"})})
    assert rt.run(rt.session().with_async(0.01).execute(REQUEST))["ProcessExecuteStatusCode"] == "Aborted"
    assert len(requests_to(rt, RUN)) == 1, "sent once"


def test_deletes_the_monitor_when_cancelled(rt: Runtime) -> None:
    if rt.flavor == "sync":
        # A blocking call can't be cancelled: giving up is an exception while it waits, as Ctrl-C raises
        def poll(request: httpx2.Request) -> httpx2.Response:
            if len(requests_to(rt, MONITOR)) > 2:
                raise KeyboardInterrupt
            return httpx2.Response(202)

        answers(rt, {RUN: accepted(), MONITOR: poll, "DELETE _async('a1')": httpx2.Response(204)})
        with pytest.raises(KeyboardInterrupt):
            rt.session().with_async(0.01).execute(REQUEST)
    else:
        answers(rt, {RUN: accepted(), MONITOR: httpx2.Response(202), "DELETE _async('a1')": httpx2.Response(204)})

        async def cancelled() -> None:
            running = asyncio.ensure_future(rt.session().with_async(0.01).execute(REQUEST))
            await asyncio.sleep(0.2)
            running.cancel()
            await asyncio.gather(running, return_exceptions=True)

        rt.run(cancelled())
    assert requests_to(rt, MONITOR) != []
    assert len(requests_to(rt, "DELETE _async('a1')")) == 1


def test_unwraps_an_application_http_message() -> None:
    result = async_result(b"HTTP/1.1 201 Created\r\nContent-Length: 2\r\n\r\n{}")
    assert result.status == 201
    assert result.content == b"{}"


def test_decompresses_a_gzipped_inner_body() -> None:
    head = b"HTTP/1.1 200 OK\r\nContent-Encoding: gzip\r\nContent-Type: application/json\r\n\r\n"
    assert async_result(head + gzip.compress(b'{"Name":"tm1"}')).content == b'{"Name":"tm1"}'


def test_reads_tm112_async_result_header_and_deletes_monitor(rt: Runtime) -> None:
    answers(
        rt,
        {
            RUN: accepted(),
            MONITOR: each(
                httpx2.Response(202),
                httpx2.Response(
                    200,
                    content=b'{"ProcessExecuteStatusCode":"CompletedSuccessfully"}',
                    headers={"Content-Type": "application/json; charset=utf-8", "Asyncresult": " 201 "},
                ),
            ),
            "DELETE _async('a1')": httpx2.Response(204),
        },
    )
    result = rt.run(rt.session().with_async(0.01).execute(REQUEST))
    assert result["ProcessExecuteStatusCode"] == "CompletedSuccessfully"
    assert len(requests_to(rt, MONITOR)) == 2
    assert len(requests_to(rt, "DELETE _async('a1')")) == 1


def test_reads_tm112_async_no_content_result(rt: Runtime) -> None:
    run_no_content = Tm1Request.post(ODataPath.of("Processes").key("p").action("tm1.Execute"), None)
    answers(
        rt,
        {
            "POST Processes('p')/tm1.Execute": accepted(),
            MONITOR: httpx2.Response(200, headers={"Asyncresult": "204"}),
            "DELETE _async('a1')": httpx2.Response(204),
        },
    )
    assert rt.run(rt.session().with_async(0.01).execute(run_no_content)) is None
    assert len(requests_to(rt, "DELETE _async('a1')")) == 1


def test_raises_tm112_async_error_from_asyncresult_header(rt: Runtime) -> None:
    answers(
        rt,
        {
            RUN: accepted(),
            MONITOR: httpx2.Response(
                200,
                content=b'{"error":{"code":"501","message":"Bad MDX"}}',
                headers={"Content-Type": "application/json; charset=utf-8", "Asyncresult": "400"},
            ),
            "DELETE _async('a1')": httpx2.Response(204),
        },
    )
    error = rt.raises(Tm1BadRequestError, lambda: rt.session().with_async(0.01).execute(REQUEST))
    assert error.error is not None
    assert (error.error.code, error.error.message) == ("501", "Bad MDX")
    assert len(requests_to(rt, "DELETE _async('a1')")) == 1


def test_ignores_cleanup_failure_after_reading_tm112_async_result(rt: Runtime, caplog: pytest.LogCaptureFixture) -> None:
    caplog.set_level(logging.DEBUG, logger="skipcheck_tm1")

    def reset(request: httpx2.Request) -> httpx2.Response:
        raise httpx2.ReadError("connection reset", request=request)

    answers(
        rt,
        {
            RUN: accepted(),
            MONITOR: httpx2.Response(
                200,
                content=b'{"ProcessExecuteStatusCode":"CompletedSuccessfully"}',
                headers={"Content-Type": "application/json", "Asyncresult": "201"},
            ),
            "DELETE _async('a1')": each(httpx2.Response(500), reset),
        },
    )
    session = rt.session().with_async(0.01)
    assert rt.run(session.execute(REQUEST))["ProcessExecuteStatusCode"] == "CompletedSuccessfully"
    assert rt.run(session.execute(REQUEST))["ProcessExecuteStatusCode"] == "CompletedSuccessfully"
    assert len(requests_to(rt, "DELETE _async('a1')")) == 2
    cleanup_logs = [r.getMessage() for r in caplog.records if r.name == "skipcheck_tm1" and "Couldn't delete the async monitor" in r.getMessage()]
    assert len(cleanup_logs) == 2


def test_rejects_invalid_asyncresult_header(rt: Runtime) -> None:
    for bad in ("", "   ", "not-a-status", "+200", "-200", "99", "600", "0200", "99999999999999999999"):
        rt.fake.requests.clear()
        answers(
            rt,
            {
                RUN: accepted(),
                MONITOR: httpx2.Response(200, content=b"{}", headers={"Content-Type": "application/json", "Asyncresult": bad}),
            },
        )
        rt.raises(Tm1ProtocolError, lambda: rt.session().with_async(0.01).execute(REQUEST))
        assert requests_to(rt, "DELETE _async('a1')") == [], f"bad Asyncresult {bad!r}"


def test_sends_prefer_wait_and_handles_immediate_or_deferred_completion(rt: Runtime, caplog: pytest.LogCaptureFixture) -> None:
    caplog.set_level(logging.DEBUG, logger="skipcheck_tm1")
    answers(
        rt,
        {
            RUN: each(
                json_response(201, {"ProcessExecuteStatusCode": "CompletedSuccessfully"}),
                json_response(201, {"ProcessExecuteStatusCode": "CompletedSuccessfully"}),
                httpx2.Response(202, headers={"Location": "../_async('a1')", "Preference-Applied": "respond-async, wait=2"}),
                httpx2.Response(202, headers={"Location": "../_async('a1')", "Preference-Applied": "respond-async"}),
                httpx2.Response(202, headers={"Location": "../_async('a1')", "Preference-Applied": "respond-async"}),
            ),
            MONITOR: each(
                httpx2.Response(
                    200,
                    content=b'{"ProcessExecuteStatusCode":"CompletedSuccessfully"}',
                    headers={"Content-Type": "application/json", "Asyncresult": "201"},
                ),
                done("201 Created", json.dumps({"ProcessExecuteStatusCode": "CompletedSuccessfully"})),
                done("201 Created", json.dumps({"ProcessExecuteStatusCode": "CompletedSuccessfully"})),
            ),
            "DELETE _async('a1')": httpx2.Response(204),
        },
    )
    base = rt.session()
    with pytest.raises(ValueError):
        base.with_async(0, 1)
    for bad in (-1, 0.5, 1.5, float("inf"), float("nan"), timedelta(milliseconds=500), True):
        with pytest.raises(ValueError):
            base.with_async(0.01, bad)

    zero_wait = base.with_async(0.01, 0)
    assert zero_wait.async_wait == 0
    assert zero_wait.with_sandbox("sb").async_wait == 0
    assert zero_wait.with_sandbox("sb").without_sandbox().async_wait == 0
    assert zero_wait.with_change_set("cs1").async_wait == 0
    assert zero_wait.with_change_set("cs1").without_change_set().async_wait == 0
    assert zero_wait.batch().session.async_wait is None
    assert zero_wait.with_async(0.01).async_wait is None
    assert zero_wait.without_async().async_wait is None

    client_cls: Any = Tm1Client if rt.flavor == "sync" else AsyncTm1Client
    waited = client_cls(base).with_async(0.01, timedelta(seconds=2)).session
    assert waited.async_wait == 2

    # wait=0 on the wire, plus per-request timeout forwarded on async requests
    assert rt.run(zero_wait.execute(REQUEST.with_timeout(45)))["ProcessExecuteStatusCode"] == "CompletedSuccessfully"
    # Immediate completion within wait: zero polls
    assert rt.run(waited.execute(REQUEST))["ProcessExecuteStatusCode"] == "CompletedSuccessfully"
    # Deferred completion on TM1 12 (Preference-Applied includes wait=2)
    assert rt.run(waited.execute(REQUEST))["ProcessExecuteStatusCode"] == "CompletedSuccessfully"
    # Graceful degradation on TM1 11 (Preference-Applied omits wait=): logged once per connection
    assert rt.run(waited.execute(REQUEST))["ProcessExecuteStatusCode"] == "CompletedSuccessfully"
    assert rt.run(waited.execute(REQUEST))["ProcessExecuteStatusCode"] == "CompletedSuccessfully"

    assert [r.headers.get("Prefer") for r in requests_to(rt, RUN)] == [
        "respond-async, wait=0",
        "respond-async, wait=2",
        "respond-async, wait=2",
        "respond-async, wait=2",
        "respond-async, wait=2",
    ]
    assert requests_to(rt, RUN)[0].extensions.get("timeout", {}).get("read") == 45.0
    assert len(requests_to(rt, MONITOR)) == 3
    assert len(requests_to(rt, "DELETE _async('a1')")) == 1
    ignored_logs = [r.getMessage() for r in caplog.records if r.name == "skipcheck_tm1" and "did not apply Prefer wait=" in r.getMessage()]
    assert len(ignored_logs) == 1

    # Preference-Applied parsing edge cases
    assert has_wait_applied("respond-async, wait=2")
    assert has_wait_applied("respond-async, wait = 5; foo=bar")
    assert not has_wait_applied("respond-async, wait=")
    assert not has_wait_applied('respond-async, foo="a, wait=1"')
    assert not has_wait_applied(None)


def test_streams_tm112_async_collection_with_wait_and_follows_next_link(rt: Runtime) -> None:
    answers(
        rt,
        {
            "GET Cubes": httpx2.Response(202, headers={"Location": "_async('a1')", "Preference-Applied": "respond-async, wait=2"}),
            MONITOR: httpx2.Response(
                200,
                content=json.dumps({"value": [{"Name": "a"}], "@odata.nextLink": "Cubes?$skiptoken=2"}).encode(),
                headers={"Content-Type": "application/json", "Asyncresult": "200"},
            ),
            "DELETE _async('a1')": httpx2.Response(204),
            "GET Cubes?$skiptoken=2": {"value": [{"Name": "b"}]},
        },
    )
    cubes = streamed(rt, rt.session().with_async(0.01, 2), CUBES)
    assert [cube["Name"] for cube in cubes] == ["a", "b"]
    assert [r.headers.get("Prefer") for r in requests_to(rt, "GET Cubes")] == ["respond-async, wait=2"]
    assert [r.headers.get("Prefer") for r in requests_to(rt, "GET Cubes?$skiptoken=2")] == [None]
    assert len(requests_to(rt, "DELETE _async('a1')")) == 1


def test_merges_prefer_header_and_respects_application_http_content_type(rt: Runtime) -> None:
    message = b'HTTP/1.1 201 Created\r\nContent-Type: application/json\r\n\r\n{"ProcessExecuteStatusCode":"CompletedSuccessfully"}'
    answers(
        rt,
        {
            RUN: accepted(),
            MONITOR: httpx2.Response(
                200,
                content=message,
                headers={"Content-Type": "application/http; msgtype=response", "Asyncresult": "201"},
            ),
        },
    )
    with_existing = REQUEST.with_header("prefer", "odata.maxpagesize=50, wait=9")
    result = rt.run(rt.session().with_async(0.01, 2).execute(with_existing))
    assert result["ProcessExecuteStatusCode"] == "CompletedSuccessfully"
    assert requests_to(rt, RUN)[0].headers.get_list("prefer") == ["odata.maxpagesize=50, respond-async, wait=2"]
    assert requests_to(rt, "DELETE _async('a1')") == [], "application/http monitor is not deleted"


def test_reads_a_big_error_body(rt: Runtime) -> None:
    big = "x" * 300_000
    answers(rt, {RUN: json_response(500, {"error": {"code": "174", "message": big}})})
    error = rt.raises(Tm1ServerError, lambda: rt.session().execute(REQUEST))
    assert len(error.error.message) == 300_000


# ODataCollectionDecoderTest, for what this client holds while a collection is read: an HTTP response


class Body(httpx2.SyncByteStream, httpx2.AsyncByteStream):
    """A response body, as from the network, that records whether the client closed it."""

    def __init__(self, content: bytes, opened: list[Body]) -> None:
        self.content = content
        self.closed = False
        opened.append(self)

    def __iter__(self) -> Any:
        yield self.content

    async def __aiter__(self) -> Any:
        yield self.content

    def close(self) -> None:
        self.closed = True

    async def aclose(self) -> None:
        self.closed = True


ELEMENTS = Tm1Request.list(ODataPath.of("Elements"), ODataQuery.none(), dict)


def from_the_network(rt: Runtime, routes: dict[str, Any]) -> list[Body]:
    """Answers each request with a body the client has to close, and returns those it was given."""
    opened: list[Body] = []

    def respond(request: httpx2.Request) -> httpx2.Response:
        status, content = routes[target(request)]
        return httpx2.Response(status, stream=Body(content, opened), headers={"Content-Type": "application/json"})

    rt.fake.respond = respond
    return opened


def first_then_stop(rt: Runtime, session: Any, request: Any) -> Any:
    """The first item of a stream, which is then closed: Java's ``thenCancel``."""
    if rt.flavor == "sync":
        items = session.stream(request)
        first = next(items)
        items.close()
        return first

    async def take() -> Any:
        items = session.stream(request)
        first = await items.__anext__()
        await items.aclose()
        return first

    return rt.run(take())


TWO_PAGES = {
    "GET Elements": (200, json.dumps({"value": [{"Name": "Q1"}, {"Name": "Q2"}], "@odata.nextLink": "Elements?$skiptoken=2"}).encode()),
    "GET Elements?$skiptoken=2": (200, json.dumps({"value": [{"Name": "Q3"}]}).encode()),
}


def test_releases_buffers_it_hasnt_read_when_cancelled(rt: Runtime) -> None:
    # Java held pooled buffers it hadn't read; what this client could hold is a response left open
    opened = from_the_network(rt, TWO_PAGES)
    assert first_then_stop(rt, rt.session(), ELEMENTS) == {"Name": "Q1"}
    assert len(opened) == 1 and all(body.closed for body in opened), "closed, whether or not its items were all taken"


def test_asks_for_pages_only_as_items_are_taken(rt: Runtime) -> None:
    from_the_network(rt, TWO_PAGES)
    session = rt.session()
    first_then_stop(rt, session, ELEMENTS)
    assert [target(r) for r in rt.fake.requests] == ["GET Elements"], "no more than the first item needs"
    assert [e["Name"] for e in streamed(rt, session, ELEMENTS)] == ["Q1", "Q2", "Q3"]


@pytest.mark.parametrize(
    "status,content,error", [(200, b'{"value":[{"Name":"Q1"},', Tm1ProtocolError), (500, b'{"error":{"code":"1","message":"no"}}', Tm1ServerError)]
)
def test_releases_the_response_when_a_stream_fails(rt: Runtime, status: int, content: bytes, error: type[Exception]) -> None:
    opened = from_the_network(rt, {"GET Elements": (status, content)})
    rt.raises(error, lambda: rt.session().collect(ELEMENTS))
    assert len(opened) == 1 and all(body.closed for body in opened)


# ODataCollectionDecoderTest, for what a page holds: this client reads each page whole, however its
# bytes arrive, and then gives its items

BODY = (
    b'{"@odata.context":"$metadata#Elements","@odata.count":3,"value":[\n'
    b'{"@odata.etag":"W/\\"1\\"","Name":"Q1","Type":"Numeric"},\n'
    b'{"Name":"Q\'2 {x}","Type":"Numeric","Extra":{"nested":[1,[2,{"a":null}]]}},\n'
    b'{"Name":"Total","Type":"Consolidated"}],"@odata.nextLink":"Elements?$skiptoken=3"}'
)
EXPECTED = [("Q1", "Numeric"), ("Q'2 {x}", "Numeric"), ("Total", "Consolidated")]


class Chunks(httpx2.SyncByteStream, httpx2.AsyncByteStream):
    """A response body that arrives in the given pieces, as from the network."""

    def __init__(self, chunks: list[bytes]) -> None:
        self.chunks = chunks

    def __iter__(self) -> Any:
        yield from self.chunks

    async def __aiter__(self) -> Any:
        for chunk in self.chunks:
            yield chunk


def in_pieces(*chunks: bytes, status: int = 200) -> httpx2.Response:
    return httpx2.Response(status, stream=Chunks(list(chunks)), headers={"Content-Type": "application/json"})


def read(rt: Runtime, session: Any, response: httpx2.Response, request: Any = ELEMENTS) -> list[Any]:
    """Every item of a collection TM1 answers with ``response`` (and an empty page after it, if it links one)."""
    rt.fake.respond = lambda r: response if target(r) == "GET Elements" else {"value": []}
    return rt.run(session.collect(request))


def names_and_types(items: list[Any]) -> list[tuple[str, str]]:
    return [(item["Name"], item["Type"]) for item in items]


def test_decodes_items_and_control_information(rt: Runtime) -> None:
    session = rt.session()
    items = read(rt, session, in_pieces(BODY[:7], BODY[7:]))
    assert names_and_types(items) == EXPECTED
    assert items[0]["@odata.etag"] == 'W/"1"', "an item's own control information is kept"
    assert [target(r) for r in rt.fake.requests] == ["GET Elements", "GET Elements?$skiptoken=3"], "the collection's next link is followed"


def test_gives_the_same_result_however_the_bytes_are_split(rt: Runtime) -> None:
    session = rt.session()
    for split in range(1, len(BODY)):
        assert names_and_types(read(rt, session, in_pieces(BODY[:split], BODY[split:]))) == EXPECTED, f"split at {split}"
    rng = random.Random(7)
    for _ in range(200):
        cuts = sorted(rng.sample(range(1, len(BODY)), rng.randint(1, 20)))
        pieces = [BODY[a:b] for a, b in zip([0, *cuts], [*cuts, len(BODY)], strict=True)]
        assert names_and_types(read(rt, session, in_pieces(*pieces))) == EXPECTED


def test_handles_multibyte_characters_split_across_buffers(rt: Runtime) -> None:
    body = '{"value":[{"Name":"Région 日本 😀","Type":"String"}]}'.encode()
    session = rt.session()
    for split in range(1, len(body)):
        assert read(rt, session, in_pieces(body[:split], body[split:]))[0]["Name"] == "Région 日本 😀"


def test_reads_bytes_that_arent_utf8_as_the_replacement_character_however_they_are_split(rt: Runtime) -> None:
    # As TM1's transaction log gives a password's hash, with "é" (two bytes) beside it
    body = '{"value":[{"Name":"é'.encode() + bytes([0xE0, 0xEC]) + b"r" + bytes([0xFF, 0xFF]) + '","Type":"é"}]}'.encode()
    session = rt.session()
    for split in range(1, len(body)):
        assert names_and_types(read(rt, session, in_pieces(body[:split], body[split:]))) == [("é\ufffd\ufffdr\ufffd\ufffd", "é")], f"split at {split}"


def test_decodes_collections_of_primitives(rt: Runtime) -> None:
    strings = Tm1Request.list(ODataPath.of("Elements"), ODataQuery.none(), str)
    assert read(rt, rt.session(), in_pieces(b'{"value":["a",null,"b"]}'), strings) == ["a", "b"]


def test_decodes_an_empty_collection(rt: Runtime) -> None:
    assert read(rt, rt.session(), in_pieces(b'{"@odata.context":"x","value":[]}')) == []


def test_fails_on_an_error_instead_of_a_collection(rt: Runtime) -> None:
    rt.fake.respond = lambda r: in_pieces(b'{"error":{"code":"278","message":"Boom"}}')
    error = rt.raises(Tm1ProtocolError, lambda: rt.session().collect(ELEMENTS))
    assert "Boom" in str(error)
    assert error.error is not None and error.error.code == "278"


def test_fails_when_the_response_is_cut_short_after_some_items(rt: Runtime) -> None:
    # Java gives the two items it read before failing; this client reads a page whole first, so gives none
    rt.fake.respond = lambda r: in_pieces(BODY[: BODY.index(b"Total")])
    error = rt.raises(Tm1ProtocolError, lambda: rt.session().collect(ELEMENTS))
    assert "ended before the collection was complete" in str(error)


def test_fails_on_malformed_or_unexpected_bodies(rt: Runtime) -> None:
    session = rt.session()

    def failure(content: bytes) -> Tm1ProtocolError:
        rt.fake.respond = lambda r: in_pieces(content)
        return rt.raises(Tm1ProtocolError, lambda: session.collect(ELEMENTS))

    assert "malformed JSON" in str(failure(b'{"value":[{"Name":}]}'))
    failure(b"[1,2]")
    assert "empty" in str(failure(b""))
    assert "after the collection" in str(failure(b'{"value":[]} {}'))


def test_follows_next_links_as_given(rt: Runtime) -> None:
    pages = {
        "GET Elements": in_pieces(BODY[:11], BODY[11:]),
        "GET Elements?$skiptoken=3": {"value": [{"Name": "p2"}], "@odata.nextLink": "Elements?$skiptoken=4&x='a b'"},
        "GET Elements?$skiptoken=4&x='a%20b'": {"value": [{"Name": "p3"}]},
    }
    rt.fake.respond = lambda r: pages[target(r)]
    assert [e["Name"] for e in rt.run(rt.session().collect(ELEMENTS))] == ["Q1", "Q'2 {x}", "Total", "p2", "p3"]
    # As TM1 gave them: only the space is percent-encoded, which a URL on the wire needs
    assert [target(r) for r in rt.fake.requests][1:] == ["GET Elements?$skiptoken=3", "GET Elements?$skiptoken=4&x='a%20b'"]


# Tm1TimeoutsTest, against a real server

# The request timeout in the tests against a slow server: ten times the pause between pieces
IDLE = 1.0
PAUSE = 0.1


@contextlib.contextmanager
def slow_tm1(
    rt: Runtime,
    body: Callable[[Callable[[str], None], threading.Event], None],
    timeouts: Tm1Timeouts | None = None,
) -> Iterator[Any]:
    """A session with a short request timeout, against a real server that logs in and answers
    anything else with a 200 whose body ``body`` writes, ended by closing the connection. The event
    is set when the test is over."""
    done = threading.Event()

    class Handler(http.server.BaseHTTPRequestHandler):
        def do_GET(self) -> None:  # noqa: N802
            if self.path.startswith("/api/v1/ActiveSession?"):
                self.send_response(200)
                self.send_header("Content-Type", "application/json")
                self.send_header("Set-Cookie", "TM1SessionId=s1; Path=/api/; HttpOnly")
                self.send_header("Content-Length", "8")
                self.end_headers()
                self.wfile.write(b'{"ID":1}')
                return
            self.send_response(200)
            self.send_header("Content-Type", "application/json")
            self.end_headers()

            def write(text: str) -> None:
                self.wfile.write(text.encode())
                self.wfile.flush()

            with contextlib.suppress(OSError):  # the client gave up
                body(write, done)

        def do_POST(self) -> None:  # noqa: N802
            length = int(self.headers.get("Content-Length", "0"))
            if length:
                self.rfile.read(length)
            self.send_response(204)
            self.send_header("Content-Length", "0")
            self.end_headers()

        def log_message(self, format: str, *args: Any) -> None:  # noqa: A002
            pass

    server = http.server.ThreadingHTTPServer(("127.0.0.1", 0), Handler)
    server.daemon_threads = True
    threading.Thread(target=server.serve_forever, daemon=True).start()
    try:
        root = f"http://127.0.0.1:{server.server_address[1]}/api/v1/"
        effective = timeouts or Tm1Timeouts.builder().request(IDLE).build()
        yield rt.Session.builder().base_url(root).basic_auth("admin", "apple").timeouts(effective).build()
    finally:
        done.set()
        server.shutdown()
        server.server_close()


def test_keeps_reading_a_body_that_arrives_slowly_but_steadily(rt: Runtime) -> None:
    # Twice the request timeout in all, never pausing for more than a tenth of it
    def body(write: Callable[[str], None], done: threading.Event) -> None:
        write('{"Name":"tm1"')
        for _ in range(20):
            done.wait(PAUSE)
            write(" ")
        write("}")

    with slow_tm1(rt, body) as session:
        read: list[Any] = []

        def call() -> Any:
            if rt.flavor == "sync":
                read.append(session.execute(SERVER))
                return None

            async def execute() -> None:
                read.append(await session.execute(SERVER))

            return execute()

        started = time.monotonic()
        assert outcome(rt, call, 20) is None
        assert read == [{"Name": "tm1"}]
        assert time.monotonic() - started > IDLE, "the body took longer than the timeout"


def test_fails_a_body_that_stalls_for_longer_than_the_request_timeout(rt: Runtime) -> None:
    def body(write: Callable[[str], None], done: threading.Event) -> None:
        write('{"Name":')
        done.wait()

    with slow_tm1(rt, body) as session:
        e = outcome(rt, lambda: session.execute(SERVER), 20)
        assert isinstance(e, Tm1TransportError) and e.phase is Tm1TransportError.Phase.RESPONSE


def test_applies_per_request_timeout_override(rt: Runtime) -> None:
    def stalled(write: Callable[[str], None], done: threading.Event) -> None:
        done.wait()

    def delayed(write: Callable[[str], None], done: threading.Event) -> None:
        done.wait(0.6)
        write('{"Name":"tm1"}')

    with slow_tm1(rt, stalled, Tm1Timeouts.builder().request(10).build()) as long_default:
        try:
            started = time.monotonic()
            e = outcome(rt, lambda: long_default.execute(SERVER.with_timeout(0.25)), 10)
            assert isinstance(e, Tm1TransportError) and e.phase is Tm1TransportError.Phase.RESPONSE
            assert time.monotonic() - started < 4
        finally:
            rt.run(long_default.close())

    with slow_tm1(rt, delayed, Tm1Timeouts.builder().request(0.25).build()) as short_default:
        try:
            assert rt.run(short_default.execute(SERVER.with_timeout(5))) == {"Name": "tm1"}
        finally:
            rt.run(short_default.close())


def test_enforces_the_close_timeout_when_close_stalls(rt: Runtime) -> None:
    done = threading.Event()

    class Handler(http.server.BaseHTTPRequestHandler):
        def do_GET(self) -> None:  # noqa: N802
            body = b'{"ID":1}'
            self.send_response(200)
            self.send_header("Content-Type", "application/json")
            self.send_header("Set-Cookie", "TM1SessionId=s1; Path=/api/; HttpOnly")
            self.send_header("Content-Length", str(len(body)))
            self.end_headers()
            self.wfile.write(body)

        def do_POST(self) -> None:  # noqa: N802
            length = int(self.headers.get("Content-Length", "0"))
            if length:
                self.rfile.read(length)
            done.wait()

        def log_message(self, format: str, *args: Any) -> None:  # noqa: A002
            pass

    srv = http.server.ThreadingHTTPServer(("127.0.0.1", 0), Handler)
    srv.daemon_threads = True
    threading.Thread(target=srv.serve_forever, daemon=True).start()
    try:
        root = f"http://127.0.0.1:{srv.server_address[1]}/api/v1/"
        session = rt.Session.builder().base_url(root).basic_auth("admin", "apple").timeouts(Tm1Timeouts.builder().request(10).close(0.3).build()).build()
        rt.run(session.connect())
        started = time.monotonic()
        err = rt.raises(Tm1TransportError, lambda: session.close())
        assert err.phase is Tm1TransportError.Phase.RESPONSE and err.is_retryable()
        assert time.monotonic() - started < 4
    finally:
        done.set()
        srv.shutdown()
        srv.server_close()


def test_reports_mid_response_eof_as_a_transport_failure(rt: Runtime) -> None:
    listener = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
    listener.bind(("127.0.0.1", 0))
    listener.listen(5)
    listener.settimeout(0.2)
    port = listener.getsockname()[1]
    stop = threading.Event()

    def serve() -> None:
        served = 0
        while served < 2 and not stop.is_set():
            try:
                conn, _ = listener.accept()
            except TimeoutError:
                continue
            except OSError:
                break
            with conn:
                head_bytes = bytearray()
                while b"\r\n\r\n" not in head_bytes:
                    chunk = conn.recv(4096)
                    if not chunk:
                        break
                    head_bytes.extend(chunk)
                if not head_bytes:
                    continue
                served += 1
                head = head_bytes.decode("latin-1")
                if "/ActiveSession" in head:
                    body = b'{"ID":1}'
                    conn.sendall(
                        b"HTTP/1.1 200 OK\r\nContent-Type: application/json\r\n"
                        b"Set-Cookie: TM1SessionId=s1; Path=/api/; HttpOnly\r\n"
                        b"Connection: close\r\nContent-Length: " + str(len(body)).encode() + b"\r\n\r\n" + body
                    )
                else:
                    conn.sendall(b'HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: 100\r\n\r\n{"Name":"t')

    thread = threading.Thread(target=serve, daemon=True)
    thread.start()
    try:
        session = rt.Session.builder().base_url(f"http://127.0.0.1:{port}/api/v1/").basic_auth("admin", "apple").build()
        err = rt.raises(Tm1TransportError, lambda: session.execute(SERVER))
        assert err.phase is Tm1TransportError.Phase.RESPONSE
    finally:
        stop.set()
        listener.close()
        thread.join(timeout=5)


# Tm1Dialect, through a session


def test_lets_a_session_be_built_from_an_address(rt: Runtime) -> None:
    session = rt.Session.builder().address("http://tm1:8010").basic_auth("admin", "").build()
    assert session.service_root == "http://tm1:8010/api/v1/"


def test_closes_tm112_sessions_at_the_instance_level(rt: Runtime) -> None:
    seen: list[httpx2.Request] = []
    db_root = "http://tm1.test/tm1/api/v1/Databases('sales')/"
    inst_close = "http://tm1.test/tm1/api/v1/ActiveSession/tm1s.Close"

    def handle(request: httpx2.Request) -> httpx2.Response:
        seen.append(request)
        url = str(request.url)
        if request.method == "GET" and url == db_root + "ActiveSession?$select=ID":
            return json_response(200, {"ID": 9}, "TM1SessionId=s9; Path=/; HttpOnly")
        if request.method == "GET" and url == db_root + "Server?$select=Name":
            return json_response(200, {"Name": "sales"})
        if request.method == "POST" and url == inst_close:
            return httpx2.Response(204, headers={"Set-Cookie": "TM1SessionId=s9; Path=/; Max-Age=0"})
        return httpx2.Response(404)

    http = httpx2.Client(transport=httpx2.MockTransport(handle)) if rt.flavor == "sync" else httpx2.AsyncClient(transport=httpx2.MockTransport(handle))
    session = rt.Session.builder().dialect(Tm1Dialect.v12("sales")).address("http://tm1.test").basic_auth("admin", "apple").http_client(http).build()
    assert session.service_root == db_root
    rt.run(session.execute(SERVER))
    rt.run(session.close())

    closes = [r for r in seen if r.method == "POST" and str(r.url) == inst_close]
    assert len(closes) == 1
    assert cookie(closes[0]) == "s9"
    assert not any(str(r.url) == db_root + "ActiveSession/tm1.Close" for r in seen)


def test_talks_to_salty_db_with_its_cookie_and_without_metadata_checks(rt: Runtime) -> None:
    seen: list[httpx2.Request] = []
    db_root = "http://saltydb.test/Planning/api/v1/"
    minimal_csdl = (
        '<?xml version="1.0" encoding="utf-8"?>'
        '<edmx:Edmx Version="4.01" xmlns:edmx="http://docs.oasis-open.org/odata/ns/edmx">'
        "<edmx:DataServices>"
        '<Schema Namespace="tm1" xmlns="http://docs.oasis-open.org/odata/ns/edm">'
        '<EntityType Name="Cube"><Key><PropertyRef Name="Name"/></Key><Property Name="Name" Type="Edm.String" Nullable="false"/></EntityType>'
        '<EntityContainer Name="API"><EntitySet Name="Cubes" EntityType="tm1.Cube"/></EntityContainer>'
        "</Schema>"
        "</edmx:DataServices>"
        "</edmx:Edmx>"
    )

    def handle(request: httpx2.Request) -> httpx2.Response:
        seen.append(request)
        url = str(request.url)
        if request.method == "GET" and url == db_root + "ActiveSession?$select=ID":
            return json_response(200, {"ID": 1}, "SalTyDBSessionToken=jwt-1; Path=/; HttpOnly")
        if request.method == "POST" and url == db_root + "Cubes('Sales')/tm1.Lock":
            return httpx2.Response(204)
        if request.method == "GET" and url == db_root + "Server?$select=ProductVersion":
            return json_response(200, {"ProductVersion": "0.9.0-beta.24"})
        if request.method == "GET" and url == db_root + "$metadata":
            return httpx2.Response(200, content=minimal_csdl.encode("utf-8"), headers={"Content-Type": "application/xml"})
        if request.method == "POST" and url == db_root + "ActiveSession/tm1.Close":
            return httpx2.Response(204)
        return httpx2.Response(404)

    http = _v12_http(rt, handle)
    session = (
        rt.Session.builder().dialect(Tm1Dialect.salty_db("Planning")).address("http://saltydb.test").basic_auth("Admin", "secret").http_client(http).build()
    )
    assert session.service_root == db_root

    lock = Tm1Request.post(ODataPath.of("Cubes").key("Sales").action("tm1.Lock"), None).requires(
        Tm1Capability.bound_operation("ibm.tm1.api.v1.Cube", "ibm.tm1.api.v1.Lock")
    )
    rt.run(session.execute(lock))
    assert not any(str(r.url) == db_root + "$metadata" for r in seen)
    actions = [r for r in seen if r.method == "POST" and str(r.url) == db_root + "Cubes('Sales')/tm1.Lock"]
    assert len(actions) == 1
    assert actions[0].headers["cookie"] == "SalTyDBSessionToken=jwt-1"

    caps = rt.run(session.capabilities())
    assert caps.product_version is None
    assert caps.facts == ()

    rt.run(session.close())
    closes = [r for r in seen if r.method == "POST" and str(r.url) == db_root + "ActiveSession/tm1.Close"]
    assert len(closes) == 1
    assert closes[0].headers["cookie"] == "SalTyDBSessionToken=jwt-1"


def test_reads_tm112_auth_error_details_on_login401(rt: Runtime) -> None:
    rt.fake.on_login = lambda r: json_response(401, {"error": "invalid_token", "error_details": "Unable to validate authorization header"})
    error = rt.raises(Tm1AuthenticationError, lambda: rt.session().execute(SERVER))
    assert error.kind is Tm1ErrorKind.CREDENTIAL_REJECTED
    assert error.error is not None
    assert (error.error.code, error.error.message) == ("invalid_token", "Unable to validate authorization header")


def test_basic_credentials_on_the_wire(rt: Runtime) -> None:
    server(rt)
    rt.run(rt.session(rt.builder().basic_auth("admin", None)).execute(SERVER))
    value = rt.fake.login_requests[0].headers["authorization"].split(" ", 1)[1]
    assert base64.b64decode(value).decode() == "admin:"


def _v12_http(rt: Runtime, handler: Callable[[httpx2.Request], httpx2.Response]) -> Any:
    http = httpx2.Client(transport=httpx2.MockTransport(handler)) if rt.flavor == "sync" else httpx2.AsyncClient(transport=httpx2.MockTransport(handler))
    rt.clients.append(http)
    return http


def test_logs_in_with_bearer_token_and_refreshes_on_expiry(rt: Runtime) -> None:
    seen: list[httpx2.Request] = []
    db_root = "http://tm1.test/tm1/api/v1/Databases('sales')/"
    issued = iter(range(1, 10))
    login_n = 0
    server_n = 0

    def handle(request: httpx2.Request) -> httpx2.Response:
        nonlocal login_n, server_n
        seen.append(request)
        url = str(request.url)
        if request.method == "GET" and url == db_root + "ActiveSession?$select=ID":
            login_n += 1
            return json_response(200, {"ID": 9 + login_n}, f"TM1SessionId=s{9 + login_n}; Path=/; HttpOnly")
        if request.method == "GET" and url == db_root + "Server?$select=Name":
            server_n += 1
            if server_n == 2:
                return json_response(401, None, "TM1SessionId=s10; Path=/; Max-Age=0")
            return json_response(200, {"Name": "sales"})
        return httpx2.Response(404)

    session = (
        rt.Session.builder()
        .dialect(Tm1Dialect.v12("sales"))
        .address("http://tm1.test")
        .authenticator(auth.bearer(lambda: f"jwt-{next(issued)}"))
        .http_client(_v12_http(rt, handle))
        .build()
    )
    assert rt.run(session.execute(SERVER)) == {"Name": "sales"}
    assert rt.run(session.execute(SERVER)) == {"Name": "sales"}

    logins = [r for r in seen if str(r.url) == db_root + "ActiveSession?$select=ID"]
    assert [r.headers["authorization"] for r in logins] == ["Bearer jwt-1", "Bearer jwt-2"]
    assert cookie(logins[1]) is None, "expired Max-Age=0 cookie is not sent back"
    reads = [r for r in seen if str(r.url) == db_root + "Server?$select=Name"]
    assert len(reads) == 3
    assert cookie(reads[0]) == "s10" and "authorization" not in reads[0].headers
    assert cookie(reads[2]) == "s11"


def test_logs_in_with_application_credentials_and_sets_session_context(rt: Runtime) -> None:
    seen: list[httpx2.Request] = []
    db_root = "http://tm1.test/tm1/api/v1/Databases('sales')/"
    auth_url = "http://tm1.test/tm1/auth/v1/session"
    close_url = "http://tm1.test/tm1/api/v1/ActiveSession/tm1s.Close"

    def handle(request: httpx2.Request) -> httpx2.Response:
        seen.append(request)
        url = str(request.url)
        if request.method == "POST" and url == auth_url:
            return httpx2.Response(201, headers={"Set-Cookie": "TM1SessionId=app1; Path=/; HttpOnly"})
        if request.method == "GET" and url == db_root + "ActiveSession?$select=ID":
            return json_response(200, {"ID": 42})
        if request.method == "GET" and url == db_root + "Server?$select=Name":
            return json_response(200, {"Name": "sales"})
        if request.method == "POST" and url == close_url:
            return httpx2.Response(204, headers={"Set-Cookie": "TM1SessionId=app1; Path=/; Max-Age=0"})
        return httpx2.Response(404)

    session = (
        rt.Session.builder()
        .dialect(Tm1Dialect.v12("sales"))
        .address("http://tm1.test")
        .authenticator(auth.application("my-app", "s3cr3t", "analyst"))
        .session_context("reporting-service")
        .http_client(_v12_http(rt, handle))
        .build()
    )
    assert rt.run(session.execute(SERVER)) == {"Name": "sales"}
    assert rt.run(session.session_id()) == 42
    rt.run(session.close())

    auth_req = [r for r in seen if str(r.url) == auth_url][0]
    assert auth_req.headers["authorization"] == "Basic " + base64.b64encode(b"my-app:s3cr3t").decode()
    assert "tm1-sessioncontext" not in auth_req.headers
    assert json.loads(auth_req.content) == {"User": "analyst"}

    active_req = [r for r in seen if str(r.url) == db_root + "ActiveSession?$select=ID"][0]
    assert cookie(active_req) == "app1"
    assert "authorization" not in active_req.headers
    assert active_req.headers["tm1-sessioncontext"] == "reporting-service"

    closes = [r for r in seen if str(r.url) == close_url]
    assert len(closes) == 1 and cookie(closes[0]) == "app1"


def test_fails_fast_when_application_user_is_forbidden_in_database(rt: Runtime) -> None:
    seen: list[httpx2.Request] = []
    db_root = "http://tm1.test/tm1/api/v1/Databases('sales')/"

    def handle(request: httpx2.Request) -> httpx2.Response:
        seen.append(request)
        url = str(request.url)
        if request.method == "POST" and url == "http://tm1.test/tm1/auth/v1/session":
            return httpx2.Response(201, headers={"Set-Cookie": "TM1SessionId=app2; Path=/; HttpOnly"})
        if request.method == "GET" and url == db_root + "ActiveSession?$select=ID":
            return json_response(403, {"error": {"code": "", "message": "Forbidden"}})
        return httpx2.Response(404)

    session = (
        rt.Session.builder()
        .dialect(Tm1Dialect.v12("sales"))
        .address("http://tm1.test")
        .authenticator(auth.application("my-app", "s3cr3t", "ghost"))
        .http_client(_v12_http(rt, handle))
        .build()
    )
    rt.raises(Tm1ForbiddenError, lambda: session.execute(SERVER))
    assert not any(str(r.url) == db_root + "Server?$select=Name" for r in seen)


def test_reports_refused_application_credentials(rt: Runtime) -> None:
    def handle(request: httpx2.Request) -> httpx2.Response:
        return json_response(401, {"error": "invalid_client", "error_details": "Invalid client credentials"})

    session = (
        rt.Session.builder()
        .dialect(Tm1Dialect.v12("sales"))
        .address("http://tm1.test")
        .authenticator(auth.application("my-app", "wrong", "analyst"))
        .http_client(_v12_http(rt, handle))
        .build()
    )
    error = rt.raises(Tm1AuthenticationError, lambda: session.execute(SERVER))
    assert error.kind is Tm1ErrorKind.CREDENTIAL_REJECTED
    assert error.error is not None
    assert (error.error.code, error.error.message) == ("invalid_client", "Invalid client credentials")


def test_refuses_application_auth_without_tm112_dialect_or_with_impersonate(rt: Runtime) -> None:
    with pytest.raises(ValueError):
        rt.Session.builder().address("http://tm1.test:8010").authenticator(auth.application("my-app", "s3cr3t", "analyst")).build()
    with pytest.raises(ValueError):
        (
            rt.Session.builder()
            .dialect(Tm1Dialect.v12("sales"))
            .address("http://tm1.test")
            .authenticator(auth.application("my-app", "s3cr3t", "analyst"))
            .impersonate("someone-else")
            .build()
        )


def test_relogs_in_with_application_credentials_after_max_age_zero401(rt: Runtime) -> None:
    seen: list[httpx2.Request] = []
    db_root = "http://tm1.test/tm1/api/v1/Databases('sales')/"
    auth_url = "http://tm1.test/tm1/auth/v1/session"
    auth_n = 0
    active_n = 0
    server_n = 0

    def handle(request: httpx2.Request) -> httpx2.Response:
        nonlocal auth_n, active_n, server_n
        seen.append(request)
        url = str(request.url)
        if request.method == "POST" and url == auth_url:
            auth_n += 1
            return httpx2.Response(201, headers={"Set-Cookie": f"TM1SessionId=a{auth_n}; Path=/; HttpOnly"})
        if request.method == "GET" and url == db_root + "ActiveSession?$select=ID":
            active_n += 1
            return json_response(200, {"ID": active_n})
        if request.method == "GET" and url == db_root + "Server?$select=Name":
            server_n += 1
            if server_n == 2:
                return json_response(401, None, "TM1SessionId=a1; Path=/; Max-Age=0")
            return json_response(200, {"Name": "sales"})
        return httpx2.Response(404)

    session = (
        rt.Session.builder()
        .dialect(Tm1Dialect.v12("sales"))
        .address("http://tm1.test")
        .authenticator(auth.application("my-app", "s3cr3t", "analyst"))
        .http_client(_v12_http(rt, handle))
        .build()
    )
    assert rt.run(session.execute(SERVER)) == {"Name": "sales"}
    assert rt.run(session.execute(SERVER)) == {"Name": "sales"}

    auth_reqs = [r for r in seen if str(r.url) == auth_url]
    assert len(auth_reqs) == 2 and cookie(auth_reqs[1]) is None
    active_reqs = [r for r in seen if str(r.url) == db_root + "ActiveSession?$select=ID"]
    assert len(active_reqs) == 2 and cookie(active_reqs[1]) == "a2"
    reads = [r for r in seen if str(r.url) == db_root + "Server?$select=Name"]
    assert cookie(reads[2]) == "a2"
    assert rt.run(session.session_id()) == 2


def test_reports_protocol_error_when_application_login_sets_no_cookie(rt: Runtime) -> None:
    def handle(request: httpx2.Request) -> httpx2.Response:
        return httpx2.Response(201)

    session = (
        rt.Session.builder()
        .dialect(Tm1Dialect.v12("sales"))
        .address("http://tm1.test")
        .authenticator(auth.application("my-app", "s3cr3t", "analyst"))
        .http_client(_v12_http(rt, handle))
        .build()
    )
    rt.raises(Tm1ProtocolError, lambda: session.execute(SERVER))


def test_does_not_follow_redirects(rt: Runtime) -> None:
    redirect_login = True
    redirected_hits = 0

    class Handler(http.server.BaseHTTPRequestHandler):
        protocol_version = "HTTP/1.1"

        def _redirect_to(self, status: int) -> None:
            self.send_response(status)
            self.send_header("Location", f"http://127.0.0.1:{self.server.server_address[1]}/redirected")  # type: ignore[attr-defined]
            self.send_header("Content-Length", "0")
            self.send_header("Connection", "close")
            self.end_headers()

        def do_GET(self) -> None:  # noqa: N802
            nonlocal redirected_hits
            if self.path.startswith("/redirected"):
                redirected_hits += 1
                body = b'{"ID":99,"Name":"redirected"}'
                self.send_response(200)
                self.send_header("Content-Type", "application/json")
                self.send_header("Set-Cookie", "TM1SessionId=redirected; Path=/api/; HttpOnly")
                self.send_header("Content-Length", str(len(body)))
                self.end_headers()
                self.wfile.write(body)
                return
            if self.path.startswith("/api/v1/ActiveSession"):
                if redirect_login:
                    self._redirect_to(302)
                    return
                body = b'{"ID":1}'
                self.send_response(200)
                self.send_header("Content-Type", "application/json")
                self.send_header("Set-Cookie", "TM1SessionId=s1; Path=/api/; HttpOnly")
                self.send_header("Content-Length", str(len(body)))
                self.end_headers()
                self.wfile.write(body)
                return
            if self.path.startswith("/api/v1/Server"):
                self._redirect_to(302)
                return
            self.send_response(404)
            self.send_header("Content-Length", "0")
            self.end_headers()

        def do_POST(self) -> None:  # noqa: N802
            length = int(self.headers.get("Content-Length", "0"))
            if length:
                self.rfile.read(length)
            self.send_response(204)
            self.send_header("Content-Length", "0")
            self.end_headers()

        def do_PUT(self) -> None:  # noqa: N802
            nonlocal redirected_hits
            length = int(self.headers.get("Content-Length", "0"))
            if length:
                self.rfile.read(length)
            if self.path.startswith("/redirected"):
                redirected_hits += 1
                self.send_response(201)
                self.send_header("Set-Cookie", "cam_passport=redirected; Path=/; HttpOnly")
                self.send_header("Content-Length", "0")
                self.end_headers()
                return
            self._redirect_to(307)

        def log_message(self, format: str, *args: Any) -> None:  # noqa: A002
            pass

    srv = http.server.ThreadingHTTPServer(("127.0.0.1", 0), Handler)
    srv.daemon_threads = True
    threading.Thread(target=srv.serve_forever, daemon=True).start()
    try:
        base = f"http://127.0.0.1:{srv.server_address[1]}"
        login_redirect = rt.Session.builder().base_url(base + "/api/v1/").basic_auth("admin", "apple").build()
        try:
            rt.raises(Tm1ProtocolError, lambda: login_redirect.connect())
        finally:
            rt.run(login_redirect.close())

        redirect_login = False
        request_redirect = rt.Session.builder().base_url(base + "/api/v1/").basic_auth("admin", "apple").build()
        try:
            rt.raises(Tm1ProtocolError, lambda: request_redirect.execute(SERVER))
        finally:
            rt.run(request_redirect.close())

        passports = auth.CognosPassports if rt.flavor == "sync" else aio_cognos.CognosPassports
        rt.raises(Tm1ProtocolError, lambda: passports.password(base + "/cognos", "LDAP", "viewer", "viewerpw")())
        assert redirected_hits == 0, "redirect target must never be requested"
    finally:
        srv.shutdown()
        srv.server_close()
