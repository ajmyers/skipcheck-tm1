# SPDX-License-Identifier: Apache-2.0

"""The async view against TM1: results through the monitor, and cancelling a run. A port of the
Java client's Tm1SessionAsyncTm1Test. Runs against both the sync and asyncio clients."""

from __future__ import annotations

import asyncio
import contextlib
import os
import re
import uuid
from typing import Any

import httpx2
import pytest

from skipcheck_tm1 import ODataPath, ODataQuery, Tm1BadRequestError, Tm1Client, Tm1Error, Tm1NotFoundError, Tm1Request
from skipcheck_tm1.model import ProcessCreate, ProcessExecuteStatusCode

from .conftest import CONFIGURED, REASON, LiveRuntime, _builder, async_client
from .support import TM1_12, is_v12

pytestmark = pytest.mark.skipif(not CONFIGURED, reason=REASON)

_ASYNC_MONITOR = re.compile(r"_async\([^/?#]*\)")


def test_runs_a_process_and_reads_a_collection_through_the_monitor(live: LiveRuntime) -> None:
    process = "tm1-client-" + uuid.uuid4().hex[:8]
    c = live.client()
    try:
        polled = c.with_async(0.2)
        live.run(c.processes.create(ProcessCreate.builder().name(process).prolog_procedure("x = 1;\n").build()))
        assert live.run(polled.processes.execute_with_return(process)).process_execute_status_code is ProcessExecuteStatusCode.COMPLETED_SUCCESSFULLY
        assert live.run(polled.cubes.list(select="Name"))
    finally:
        with contextlib.suppress(Tm1Error):
            live.run(c.processes.delete(process))
        live.close(c)


def test_waits_before_going_async_when_requested(live: LiveRuntime) -> None:
    fast = "tm1-client-" + uuid.uuid4().hex[:8]
    slow = "tm1-client-" + uuid.uuid4().hex[:8]
    c = live.client()
    try:
        live.run(c.processes.create(ProcessCreate.builder().name(fast).prolog_procedure("x = 1;\n").build()))
        live.run(c.processes.create(ProcessCreate.builder().name(slow).prolog_procedure("Sleep(2000);\n").build()))
        long_wait = c.with_async(0.2, wait=10)
        assert live.run(long_wait.processes.execute_with_return(fast)).process_execute_status_code is ProcessExecuteStatusCode.COMPLETED_SUCCESSFULLY
        short_wait = c.with_async(0.2, wait=1)
        assert live.run(short_wait.processes.execute_with_return(slow)).process_execute_status_code is ProcessExecuteStatusCode.COMPLETED_SUCCESSFULLY
    finally:
        for proc in (fast, slow):
            with contextlib.suppress(Exception):
                live.run(c.processes.delete(proc))
        live.close(c)


def test_stops_the_work_on_tm1_when_cancelled() -> None:
    process = "tm1-client-" + uuid.uuid4().hex[:8]
    loop = "i = 0;\nWhile(i < 300000000);\n  i = i + 1;\nEnd;\n"

    async def wait_for(tm1: Any, running: bool, v12: bool) -> bool:
        """Waits up to 30 s for a thread (v11) or job (v12) running the process to be there, or gone."""
        for _ in range(150):
            if v12:
                jobs = [job async for job in tm1.session.stream(Tm1Request.list(ODataPath.of("Jobs"), ODataQuery.none(), dict))]
                found = any(f"Processes('{process}')" in str(j.get("Description") or "") for j in jobs)
            else:
                threads = await tm1.threads.list()
                found = any(t.function and f"Processes('{process}')" in t.function for t in threads)
            if found == running:
                return True
            await asyncio.sleep(0.2)
        return False

    async def go() -> None:
        async with async_client() as tm1:
            version = (await tm1.session.capabilities()).product_version
            v12 = version is not None and version >= TM1_12
            await tm1.processes.create(ProcessCreate.builder().name(process).prolog_procedure(loop).build())
            try:
                # Cancelling the task is this flavor's way to cancel a run
                run = asyncio.ensure_future(tm1.with_async(0.2).processes.execute_with_return(process))
                assert await wait_for(tm1, True, v12), "the process runs"
                run.cancel()
                with contextlib.suppress(asyncio.CancelledError):
                    await run
                assert await wait_for(tm1, False, v12), "cancelling deleted the monitor, which stopped it"
            finally:
                await wait_for(tm1, False, v12)
                await tm1.processes.delete(process)

    asyncio.run(go())


def test_unwraps_errors_and_deletes_completed_v12_monitors(live: LiveRuntime, tm1: Tm1Client) -> None:
    polled_monitors: list[str] = []
    deleted_monitors: list[str] = []
    v12 = is_v12(tm1)
    verify = os.environ.get("TM1_VERIFY", "true").lower() != "false"

    def record(request: httpx2.Request) -> None:
        url = str(request.url)
        if "_async(" in url:
            if request.method == "GET":
                polled_monitors.append(url)
            elif request.method == "DELETE":
                deleted_monitors.append(url)

    async def record_async(request: httpx2.Request) -> None:
        record(request)

    http: Any = (
        httpx2.Client(verify=verify, event_hooks={"request": [record]})
        if live.flavor == "sync"
        else httpx2.AsyncClient(verify=verify, event_hooks={"request": [record_async]})
    )
    try:
        spying = _builder(live.Session.builder()).http_client(http).build()
        try:
            async_spy = live.Client(spying).with_async(0.2)
            bad_mdx = Tm1Request.post(ODataPath.of("ExecuteMDX"), {"MDX": "SELECT {INVALID_SYNTAX} ON 0 FROM [zz_no_such_cube]"}, dict)
            with pytest.raises(Tm1BadRequestError) as exc:
                live.run(async_spy.session.execute(bad_mdx))
            assert exc.value.error is not None
            assert polled_monitors, "bad_mdx went through the 202 async monitor"

            assert live.run(async_spy.cubes.list(select="Name"))

            if v12:
                assert deleted_monitors, "completed v12 monitors are deleted"
                for deleted in deleted_monitors:
                    match = _ASYNC_MONITOR.search(deleted)
                    assert match is not None, f"deleted monitor URL: {deleted}"
                    with pytest.raises(Tm1NotFoundError):
                        live.run(spying.execute(Tm1Request.get(ODataPath.link(match.group(0)), ODataQuery.none(), dict)))
        finally:
            live.close(spying)
    finally:
        live.run(http.close() if live.flavor == "sync" else http.aclose())
