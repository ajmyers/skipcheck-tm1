# SPDX-License-Identifier: Apache-2.0

"""Tm1Batch against TM1: many calls in one $batch, each with its own result. A port of the Java
client's Tm1BatchTm1Test. Runs against both the sync and asyncio clients."""

from __future__ import annotations

import contextlib
import uuid

import pytest

from skipcheck_tm1 import ODataPath, ODataQuery, Tm1Client, Tm1Error, Tm1NotFoundError, Tm1Request
from skipcheck_tm1.model import Cube, DimensionCreate, ElementCreate, HierarchyCreate, ProcessCreate, ProcessExecuteStatusCode

from .conftest import CONFIGURED, REASON, LiveRuntime
from .support import assume_v11, is_v12

pytestmark = pytest.mark.skipif(not CONFIGURED, reason=REASON)


def test_runs_reads_writes_and_failures_together(live: LiveRuntime, tm1: Tm1Client) -> None:
    dimension = "batch" + uuid.uuid4().hex[:8]
    process = "tm1-client-" + uuid.uuid4().hex[:8]
    v12 = is_v12(tm1)
    c = live.client()
    try:
        live.run(c.dimensions.create(DimensionCreate.builder().name(dimension).hierarchies([HierarchyCreate.builder().name(dimension).build()]).build()))
        live.run(c.processes.create(ProcessCreate.builder().name(process).prolog_procedure("x = 1;\n").build()))
        batch = c.batch()
        queued = batch.client
        cube = live.run(queued.cubes.get("}ClientGroups", ODataQuery.none().select(Cube.NAME)))
        missing = live.run(queued.cubes.get("not-a-cube"))
        north = live.run(queued.elements.create(dimension, dimension, ElementCreate.builder().name("North").build()))
        twice = live.run(queued.elements.create(dimension, dimension, ElementCreate.builder().name("North").build()))
        listed = live.run(queued.elements.list(dimension, dimension))
        run = live.run(queued.processes.execute_with_return(process))
        elements = ODataPath.of("Dimensions").key(dimension).nav("Hierarchies").key(dimension).nav("Elements")
        count = live.run(queued.session.execute(Tm1Request.text(elements.count())))
        assert batch.size() == 7

        live.run(batch.run())

        assert cube.result().name == "}ClientGroups"
        with pytest.raises(Tm1NotFoundError):
            missing.result()
        if v12:
            # TM1 v12 executes $batch requests concurrently rather than sequentially
            outcomes: list[object] = []
            for call in (north, twice):
                try:
                    outcomes.append(call.result().name)
                except Tm1Error as e:
                    outcomes.append(e)
            assert "North" in outcomes and any(isinstance(o, Tm1Error) for o in outcomes)
            assert listed.result() is not None
            assert run.result().process_execute_status_code is ProcessExecuteStatusCode.COMPLETED_SUCCESSFULLY
            assert count.result() in ("0", "1"), "plain text, which TM1 refuses under the batch's own Accept"
            assert [e.name for e in live.run(c.elements.list(dimension, dimension))] == ["North"]
        else:
            assert north.result().name == "North"
            with pytest.raises(Tm1Error):  # TM1 carries on past it, in order
                twice.result()
            assert [e.name for e in listed.result()] == ["North"], "sees the element made before it"
            assert run.result().process_execute_status_code is ProcessExecuteStatusCode.COMPLETED_SUCCESSFULLY
            assert count.result() == "1", "plain text, which TM1 refuses under the batch's own Accept"
    finally:
        with contextlib.suppress(Tm1Error):
            live.run(c.processes.delete(process))
        with contextlib.suppress(Tm1Error):
            live.run(c.dimensions.delete(dimension))
        live.close(c)


def test_runs_requests_in_order(live: LiveRuntime, tm1: Tm1Client) -> None:
    assume_v11(tm1, "TM1 v12 $batch reads don't see writes from earlier requests in the same batch")
    dimension = "batch" + uuid.uuid4().hex[:8]
    c = live.client()
    try:
        live.run(c.dimensions.create(DimensionCreate.builder().name(dimension).hierarchies([HierarchyCreate.builder().name(dimension).build()]).build()))
        batch = c.batch()
        queued = batch.client
        before = []
        after = []
        # Ten times over, so that requests run side by side would show
        for i in range(10):
            before.append(live.run(queued.elements.get(dimension, dimension, f"e{i}")))
            live.run(queued.elements.create(dimension, dimension, ElementCreate.builder().name(f"e{i}").build()))
            after.append(live.run(queued.elements.get(dimension, dimension, f"e{i}")))

        live.run(batch.run())

        for i in range(10):
            with pytest.raises(Tm1NotFoundError):  # runs before the element is made
                before[i].result()
            assert after[i].result().name == f"e{i}", "sees the element an earlier request made"
    finally:
        with contextlib.suppress(Tm1Error):
            live.run(c.dimensions.delete(dimension))
        live.close(c)


def test_takes_a_thousand_requests(live: LiveRuntime) -> None:
    c = live.client()
    try:
        batch = c.batch()
        reads = [live.run(batch.client.cubes.get("}ClientGroups", ODataQuery.none().select(Cube.NAME))) for _ in range(1000)]
        live.run(batch.run(1000))
        assert len([r.result() for r in reads]) == 1000
    finally:
        live.close(c)
