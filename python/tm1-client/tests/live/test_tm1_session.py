# SPDX-License-Identifier: Apache-2.0

"""Tm1Session against a real TM1: logging in, requests, and leaving no session behind. A port of
the Java client's Tm1SessionTm1Test; they need an administrator's credentials, as the Java tests
do. Runs against both the sync and asyncio clients."""

from __future__ import annotations

import asyncio
import concurrent.futures
import threading
import uuid
from typing import Any

import pytest

from skipcheck_tm1 import ODataPath, ODataQuery, Tm1ApiError, Tm1Error, Tm1NotFoundError, Tm1Request, Tm1SessionClosedError

from .conftest import CONFIGURED, REASON, LiveRuntime, started_version
from .raw_tm1 import RawTm1

pytestmark = pytest.mark.skipif(not CONFIGURED, reason=REASON)

SERVER = Tm1Request.get(ODataPath.of("Server"), ODataQuery.none().select("Name", "ProductVersion"), dict)


@pytest.fixture
def context() -> str:
    """A label for this test's sessions, so the leak checks count only them."""
    return RawTm1.unique_context()


def test_reads_the_server_and_closes_its_session_leaving_none_behind(live: LiveRuntime, raw: RawTm1, admin: str, context: str) -> None:
    s = live.session(session_context=context)
    try:
        tm1 = live.run(s.execute(SERVER))
        version = started_version()
        if version is None:
            assert tm1["ProductVersion"]
        else:
            assert tm1["ProductVersion"] == str(version)
        id = live.run(s.session_id())
        assert raw.session_count(admin, context) == 1

        live.close(s)
        assert raw.await_gone(admin, id)
        assert raw.await_session_count(admin, context, 0) == 0
    finally:
        live.close_quietly(s)


def test_shares_one_login_between_concurrent_first_requests(live: LiveRuntime, raw: RawTm1, admin: str, context: str) -> None:
    s = live.session(session_context=context)
    try:
        if live.flavor == "sync":
            with concurrent.futures.ThreadPoolExecutor(max_workers=8) as pool:
                results = list(pool.map(lambda _: s.execute(SERVER), range(8)))
        else:

            async def gather() -> list[Any]:
                return list(await asyncio.gather(*(s.execute(SERVER) for _ in range(8))))

            results = live.run(gather())
        sessions = raw.session_count(admin, context)
    finally:
        live.close(s)

    assert len(results) == 8
    assert sessions == 1
    assert raw.await_session_count(admin, context, 0) == 0


def test_leaves_no_session_when_close_races_the_first_request(live: LiveRuntime, raw: RawTm1, admin: str, context: str) -> None:
    s = live.session(session_context=context)
    if live.flavor == "sync":
        read_errors: list[BaseException] = []
        close_errors: list[BaseException] = []

        def read_sync() -> None:
            try:
                s.execute(SERVER)
            except (Tm1Error, Tm1SessionClosedError, RuntimeError):  # whichever lost the race
                pass
            except BaseException as e:  # noqa: BLE001
                read_errors.append(e)

        def close_sync() -> None:
            try:
                s.close()
            except BaseException as e:  # noqa: BLE001
                close_errors.append(e)

        t1 = threading.Thread(target=read_sync, daemon=True)
        t2 = threading.Thread(target=close_sync, daemon=True)
        t1.start()
        t2.start()
        t1.join(timeout=30)
        t2.join(timeout=30)
        assert not t1.is_alive() and not t2.is_alive()
        if close_errors:
            raise close_errors[0]
        if read_errors:
            raise read_errors[0]
    else:

        async def race() -> None:
            async def read_async() -> None:
                try:
                    await s.execute(SERVER)
                except (Tm1Error, Tm1SessionClosedError, RuntimeError):  # whichever lost the race
                    pass

            await asyncio.gather(read_async(), s.close())

        live.run(race())
    assert raw.await_session_count(admin, context, 0) == 0


def test_logs_in_again_after_its_session_is_killed_and_runs_the_post_once(live: LiveRuntime, raw: RawTm1, admin: str, context: str) -> None:
    """The replay the client relies on, end to end: the session is killed from another session,
    then a POST through the client logs in again and creates the dimension exactly once, and the
    session TM1 opened for the 401 is the one logged in, so nothing is left behind."""
    s = live.session(session_context=context)
    name = "zz_session_" + uuid.uuid4().hex[:8]
    try:
        first = live.run(s.session_id())
        assert raw.kill(admin, first) == 204

        live.run(s.execute(Tm1Request.post(ODataPath.of("Dimensions"), {"Name": name, "Hierarchies": [{"Name": name}]}, None)))

        assert raw.send("GET", f"Dimensions/$count?$filter=Name%20eq%20'{name}'", cookie=admin).text == "1"
        assert live.run(s.session_id()) != first
    finally:
        raw.send("DELETE", f"Dimensions('{name}')", cookie=admin)
        live.close(s)
    assert raw.await_session_count(admin, context, 0) == 0


def test_labels_the_session_with_its_context(live: LiveRuntime) -> None:
    # With a character outside ASCII: TM1 reads the header as UTF-8
    s = live.session(session_context="tm1-client test, café")
    try:
        active = live.run(s.execute(Tm1Request.get(ODataPath.of("ActiveSession"), ODataQuery.none().select("Context"), dict)))
        assert active["Context"] == "tm1-client test, café"
    finally:
        live.close(s)


def test_runs_requests_in_the_views_sandbox(live: LiveRuntime, context: str) -> None:
    """TM1 reads ``!sandbox`` on any request: a sandbox that exists works, one that doesn't fails."""
    sandbox = "zz_session_" + uuid.uuid4().hex[:8]
    s = live.session(session_context=context)
    try:
        live.run(s.execute(Tm1Request.post(ODataPath.of("Sandboxes"), {"Name": sandbox}, None)))
        assert live.run(s.with_sandbox(sandbox).execute(SERVER)) is not None
        with pytest.raises(Tm1ApiError):
            live.run(s.with_sandbox(sandbox + "_missing").execute(SERVER))
    finally:
        try:
            live.run(s.execute(Tm1Request.delete(ODataPath.of("Sandboxes").key(sandbox))))
        except Tm1Error:
            pass
        live.close(s)


def test_streams_a_collection(live: LiveRuntime, context: str) -> None:
    s = live.session(session_context=context)
    try:
        names = [d["Name"] for d in live.stream_list(s.stream(Tm1Request.list(ODataPath.of("Dimensions"), ODataQuery.none().select("Name"), dict)))]
        assert names and all(n.strip() for n in names)
    finally:
        live.close(s)


def test_streams_a_collection_with_max_page_size(live: LiveRuntime, context: str) -> None:
    dim = "zz_paged_" + uuid.uuid4().hex[:8]
    expected = ["e1", "e2", "e3", "e4", "e5"]
    s = live.session(session_context=context)
    try:
        body = {"Name": dim, "Hierarchies": [{"Name": dim, "Elements": [{"Name": e, "Type": "Numeric"} for e in expected]}]}
        live.run(s.execute(Tm1Request.post(ODataPath.of("Dimensions"), body, None)))
        elements = Tm1Request.list(
            ODataPath.of("Dimensions").key(dim).nav("Hierarchies").key(dim).nav("Elements"),
            ODataQuery.none().select("Name"),
            dict,
        )
        paged = [e["Name"] for e in live.stream_list(s.stream(elements.with_header("Prefer", "odata.maxpagesize=2")))]
        assert sorted(paged) == expected
    finally:
        try:
            live.run(s.execute(Tm1Request.delete(ODataPath.of("Dimensions").key(dim))))
        except Tm1Error:
            pass
        live.close(s)


def test_reports_a_missing_object_as_not_found(live: LiveRuntime, context: str) -> None:
    s = live.session(session_context=context)
    try:
        with pytest.raises(Tm1NotFoundError):
            live.run(s.execute(Tm1Request.get(ODataPath.of("Cubes").key("zz_no_such_cube"), ODataQuery.none(), dict)))
    finally:
        live.close(s)
