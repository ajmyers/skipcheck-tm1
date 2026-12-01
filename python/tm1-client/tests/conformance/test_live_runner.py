# SPDX-License-Identifier: Apache-2.0

"""The live conformance runner, offline: the cubes scenario against a fake TM1 that answers as TM1
would, in both flavors, writing traffic that scripts/compare-live-traffic.py finds equal."""

from __future__ import annotations

import asyncio
import base64
import importlib.util
import json
import re
from functools import cache
from pathlib import Path
from types import ModuleType
from typing import Any

import httpx2
import pytest

from skipcheck_tm1 import Tm1Client, Tm1Session, Tm1Version, auth
from skipcheck_tm1.aio import AsyncTm1Client, AsyncTm1Session

from ..conftest import BASE, SNAPSHOT_DIR, FakeTm1
from . import scenarios as live


@cache
def _compare() -> ModuleType:
    spec = importlib.util.spec_from_file_location("compare", live.REPO / "scripts" / "compare-live-traffic.py")
    assert spec and spec.loader
    compare = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(compare)
    return compare


def _tm1(names: dict[str, str]) -> FakeTm1:
    fake = FakeTm1()

    def respond(request: httpx2.Request) -> Any:
        target = request.url.raw_path.decode().removeprefix("/api/v1/")
        body = json.loads(request.content) if request.content else {}
        if request.method == "POST" and target in ("Dimensions", "Cubes"):
            return httpx2.Response(201, json={"Name": body["Name"]})
        if request.method == "GET" and (m := re.fullmatch(r"Cubes\('([^']*)'\)(\?.*)?", target)):
            return httpx2.Response(404, json={"error": {"code": "278", "message": "no"}}) if m[1] == names["missing"] else {"Name": m[1]}
        if request.method == "GET" and target.endswith("/Dimensions?$select=Name"):
            return {"value": [{"Name": "Sandboxes"}, {"Name": names["region"]}, {"Name": names["month"]}]}
        if target.endswith("tm1.CheckRules"):
            return {"value": []}
        return None

    fake.respond = respond
    return fake


@pytest.fixture
def traffic_dir(tmp_path: Path, monkeypatch: pytest.MonkeyPatch) -> Path:
    monkeypatch.setattr(live, "TRAFFIC", tmp_path)
    return tmp_path


def test_runs_the_cubes_scenario_and_records_its_traffic(traffic_dir: Path) -> None:
    # In both flavors, and the traffic they record compares equal
    scenario = json.loads((live.SCENARIOS / "cubes.json").read_text(encoding="utf-8"))

    names = live.names_for(scenario)
    fake = _tm1(names)
    traffic = live.Traffic(BASE)
    http = httpx2.Client(transport=httpx2.MockTransport(fake.handler), event_hooks={"response": [traffic.record]})
    assert live.run(Tm1Client(Tm1Session(BASE, auth.basic("admin", "apple"), client=http)), traffic, scenario, names) == []
    traffic.write("cubes", "python-sync", names)

    names2 = live.names_for(scenario)
    fake2 = _tm1(names2)
    traffic2 = live.Traffic(BASE)

    async def go() -> list[str]:
        http = httpx2.AsyncClient(transport=httpx2.MockTransport(fake2.handler), event_hooks={"response": [traffic2.arecord]})
        return await live.arun(AsyncTm1Client(AsyncTm1Session(BASE, auth.basic("admin", "apple"), client=http)), traffic2, scenario, names2)

    assert asyncio.run(go()) == []
    traffic2.write("cubes", "python-async", names2)

    lines = (traffic_dir / "python-sync" / "cubes.jsonl").read_text().splitlines()
    assert json.loads(lines[0])["names"] == names
    steps = [json.loads(line)["step"] for line in lines[1:]]
    assert steps[0] == "steps[0]" and steps[-1] == "finally[2]"
    assert len(steps) == len(scenario["steps"]) + len(scenario["finally"]), "the session's own requests are left out"

    assert _compare().main(["x", "--require=python-sync,python-async", str(traffic_dir)]) == 0


def test_stops_at_a_step_that_misses_its_expectation_and_still_cleans_up(traffic_dir: Path) -> None:
    scenario = json.loads((live.SCENARIOS / "cubes.json").read_text(encoding="utf-8"))
    names = live.names_for(scenario)
    fake = _tm1(names)
    fake.respond = lambda request: httpx2.Response(500, json={"error": {"code": "1", "message": "down"}})
    traffic = live.Traffic(BASE)
    http = httpx2.Client(transport=httpx2.MockTransport(fake.handler), event_hooks={"response": [traffic.record]})
    failures = live.run(Tm1Client(Tm1Session(BASE, auth.basic("admin", "apple"), client=http)), traffic, scenario, names)
    assert len(failures) == 1 and failures[0].startswith("step 0 dimensions.create")
    assert [e["step"] for e in traffic.exchanges][-3:] == ["finally[0]", "finally[1]", "finally[2]"]


def _settling(seconds: float) -> dict[str, Any]:
    """A scenario whose one step reads the static configuration, which TM1 answers stale first."""
    return {
        "specVersion": 1,
        "name": "settling",
        "names": [],
        "steps": [
            {
                "service": "server",
                "method": "staticConfiguration",
                "params": ["query"],
                "args": [{"$query": {}}],
                "settles": seconds,
                "repeats": "^GET StaticConfiguration",
                "expect": {"fields": {"ServerName": "tm1"}},
            }
        ],
    }


def _stale_first(stale: int) -> tuple[Tm1Client, live.Traffic, list[int]]:
    """A client of a TM1 that answers the static configuration's first ``stale`` reads with the old name."""
    reads = [0]
    fake = FakeTm1()

    def respond(request: httpx2.Request) -> Any:
        reads[0] += 1
        return {"ServerName": "old" if reads[0] <= stale else "tm1"}

    fake.respond = respond
    traffic = live.Traffic(BASE)
    http = httpx2.Client(transport=httpx2.MockTransport(fake.handler), event_hooks={"response": [traffic.record]})
    return Tm1Client(Tm1Session(BASE, auth.basic("admin", "apple"), client=http)), traffic, reads


def test_reads_again_until_a_step_that_settles_meets_its_expectation() -> None:
    scenario = _settling(5)
    client, traffic, reads = _stale_first(2)
    assert live.run(client, traffic, scenario, live.names_for(scenario)) == []
    assert reads[0] == 3


def test_fails_a_step_that_doesnt_settle_in_its_time() -> None:
    scenario = _settling(0.2)
    client, traffic, reads = _stale_first(100)
    failures = live.run(client, traffic, scenario, live.names_for(scenario))
    assert len(failures) == 1 and failures[0].startswith("step 0 server.staticConfiguration")
    assert reads[0] == 1, "none after its time"


def _astale_first(stale: int) -> tuple[AsyncTm1Client, live.Traffic, list[int], httpx2.AsyncClient]:
    """As :func:`_stale_first`, for the asyncio runner."""
    reads = [0]
    fake = FakeTm1()

    def respond(request: httpx2.Request) -> Any:
        reads[0] += 1
        return {"ServerName": "old" if reads[0] <= stale else "tm1"}

    fake.respond = respond
    traffic = live.Traffic(BASE)

    async def record(response: httpx2.Response) -> None:
        traffic.record(response)

    http = httpx2.AsyncClient(transport=httpx2.MockTransport(fake.handler), event_hooks={"response": [record]})
    return AsyncTm1Client(AsyncTm1Session(BASE, auth.basic("admin", "apple"), client=http)), traffic, reads, http


def test_reads_again_until_a_step_that_settles_meets_its_expectation_async() -> None:
    # Python's own: the asyncio runner settles with its own loop
    scenario = _settling(5)
    client, traffic, reads, http = _astale_first(2)

    async def go() -> list[str]:
        try:
            return await live.arun(client, traffic, scenario, live.names_for(scenario))
        finally:
            await http.aclose()

    assert asyncio.run(go()) == []
    assert reads[0] == 3


def test_fails_a_step_that_doesnt_settle_in_its_time_async() -> None:
    scenario = _settling(0.2)
    client, traffic, reads, http = _astale_first(100)

    async def go() -> list[str]:
        try:
            return await live.arun(client, traffic, scenario, live.names_for(scenario))
        finally:
            await http.aclose()

    failures = asyncio.run(go())
    assert len(failures) == 1 and failures[0].startswith("step 0 server.staticConfiguration")
    assert reads[0] == 1, "none after its time"


def test_applies_what_the_server_has_and_is() -> None:
    scenario = {"requires": ["Action Cube/Reserve"], "tm1From": "11.8.03000", "tm1Before": "11.8.04000"}
    reserve = {"Action Cube/Reserve"}
    assert live.applies(scenario, reserve, Tm1Version.parse("11.8.03500.6"), "writable")
    assert not live.applies(scenario, set(), Tm1Version.parse("11.8.03500.6"), "writable"), "an endpoint the server lacks"
    assert not live.applies(scenario, reserve, Tm1Version.parse("11.8.02400.7"), "writable"), "too old"
    assert not live.applies(scenario, reserve, Tm1Version.parse("11.8.04000.1"), "writable"), "tm1Before is exclusive"
    assert live.applies({}, set(), Tm1Version.parse("11.8.02400.7"), None), "one with none of them applies everywhere"


def test_applies_what_depends_on_the_install_to_that_install_only() -> None:
    version = Tm1Version.parse("11.8.03500.6")
    assert live.applies({"install": "readOnly"}, set(), version, "readOnly")
    assert not live.applies({"install": "readOnly"}, set(), version, "writable")
    assert live.applies({"install": "writable"}, set(), version, "writable")
    assert not live.applies({"install": "writable"}, set(), version, "readOnly")
    assert not live.applies({"install": "readOnly"}, set(), version, None), "a server the suite didn't start"
    assert not live.applies({"install": "writable"}, set(), version, None), "a server the suite didn't start"


def test_skips_the_steps_that_dont_apply_and_sends_nothing_for_them(traffic_dir: Path) -> None:
    # cubes.json without its dimension steps, two creates and two finally deletes: they send
    # nothing, the rest run; in both flavors
    scenario = json.loads((live.SCENARIOS / "cubes.json").read_text(encoding="utf-8"))

    def applies(step: dict[str, Any]) -> bool:
        return step.get("service") != "dimensions"

    names = live.names_for(scenario)
    fake = _tm1(names)
    traffic = live.Traffic(BASE)
    http = httpx2.Client(transport=httpx2.MockTransport(fake.handler), event_hooks={"response": [traffic.record]})
    live.run(Tm1Client(Tm1Session(BASE, auth.basic("admin", "apple"), client=http)), traffic, scenario, names, applies)

    names2 = live.names_for(scenario)
    fake2 = _tm1(names2)
    traffic2 = live.Traffic(BASE)

    async def go() -> list[str]:
        http = httpx2.AsyncClient(transport=httpx2.MockTransport(fake2.handler), event_hooks={"response": [traffic2.arecord]})
        return await live.arun(AsyncTm1Client(AsyncTm1Session(BASE, auth.basic("admin", "apple"), client=http)), traffic2, scenario, names2, applies)

    asyncio.run(go())
    for recorded in (traffic, traffic2):
        steps = [e["step"] for e in recorded.exchanges]
        assert not {"steps[0]", "steps[1]", "finally[1]", "finally[2]"} & set(steps), steps
        assert {"steps[2]", "finally[0]"} <= set(steps), steps


def _with_breakpoint_type(node: dict[str, Any]) -> dict[str, Any]:
    """Adds ``@odata.type`` for breakpoint subtype fields when the expectation omits it."""
    if "@odata.type" in node:
        return node
    if "LineNumber" in node:
        return {"@odata.type": "#ibm.tm1.api.v1.ProcessDebugContextLineBreakpoint", **node}
    if "VariableName" in node:
        return {"@odata.type": "#ibm.tm1.api.v1.ProcessDebugContextDataBreakpoint", **node}
    if "ObjectName" in node:
        return {"@odata.type": "#ibm.tm1.api.v1.ProcessDebugContextLockBreakpoint", **node}
    return node


def _expected(step: dict[str, Any], expect: dict[str, Any]) -> httpx2.Response:
    """What a step expects, as TM1's answer to its one request."""
    if "error" in expect:
        error = expect["error"]
        status = error.get("status") or {"NOT_FOUND": 404, "CONFLICT": 409, "PRECONDITION_FAILED": 412}.get(error.get("kind"), 400)
        message = "can not be found" if error.get("kind") == "NOT_FOUND" else "refused"
        code = "248" if error.get("kind") == "INVALID_UNIQUE_NAME" else "278"
        return httpx2.Response(status, json={"error": {"code": code, "message": message}})
    if "$bytes" in expect.get("fields", {}):
        content = base64.b64decode(expect["fields"]["$bytes"])
        return httpx2.Response(200, content=content, headers={"Content-Type": "application/octet-stream"})
    if "fields" in expect:
        return httpx2.Response(200, json=_with_breakpoint_type(expect["fields"]))
    if "count" in expect or "items" in expect:
        value: list[dict[str, Any]] = [{} for _ in range(expect.get("count", 0))]
        for field, values in expect.get("items", {}).items():
            for i, v in enumerate(values):
                if i == len(value):
                    value.append({})
                value[i][field] = v
        value = [_with_breakpoint_type(item) for item in value]
        return httpx2.Response(200, json={"value": value})
    if step.get("method") == "completeMultipartUpload":
        return httpx2.Response(200, json={"value": "completed"})
    if step.get("method") == "reorderDimensions":
        return httpx2.Response(200, json={"value": 0.0})
    return httpx2.Response(204)


def _sends(step: dict[str, Any]) -> bool:
    """Whether a step sends a request: all but those refused before one (an argument error)."""
    error = step["expect"].get("error")
    return error is None or error.get("category") == "api"


def _saving(step: dict[str, Any], expect: dict[str, Any]) -> dict[str, Any]:
    """The expectation with the fields the step saves, as ``saved_<name>`` (or a valid enum for
    ``Level``), if it lacks them."""
    if "save" not in step:
        return expect
    fields = dict(expect.get("fields", {}))
    for name, field in step["save"].items():
        fields.setdefault(field, "Info" if field == "Level" else "saved_" + name)
    return {**expect, "fields": fields}


def _is_debug_finish(step: dict[str, Any]) -> bool:
    return step.get("service") == "processDebugging" and step.get("method") == "finish"


def _expected_requests(scenario: dict[str, Any]) -> int:
    return sum(2 if _is_debug_finish(s) else 1 for s in scenario["steps"] if _sends(s)) + sum(
        2 if _is_debug_finish(s) else 1 for s in scenario.get("finally", [])
    )


def _answering_as_expected(scenario: dict[str, Any], names: dict[str, str], *, schema: str | None = None, product_version: str | None = None) -> FakeTm1:
    """Answers each step's requests with what the step expects (two for processDebugging.finish:
    empty breakpoints then Status: Complete), and a finally step's with 204."""
    answers: list[httpx2.Response] = []
    effective = dict(names)
    for step in scenario["steps"]:
        if _sends(step):
            if _is_debug_finish(step):
                answers.append(httpx2.Response(200, json={"value": []}))
            saved = _saving(step, live.substitute(step["expect"], effective))
            answers.append(_expected(step, saved))
            for name, field in step.get("save", {}).items():
                val = saved["fields"][field]
                effective[name] = ("true" if val else "false") if isinstance(val, bool) else str(val)
    for step in scenario.get("finally", []):
        if _is_debug_finish(step):
            answers.append(httpx2.Response(200, json={"value": []}))
            answers.append(httpx2.Response(200, json={"Status": "Complete"}))
        else:
            answers.append(httpx2.Response(204))
    fake = FakeTm1(metadata=(SNAPSHOT_DIR / f"tm1-schema-{schema}.xml").read_bytes() if schema else None)
    if product_version is not None:
        fake.product_version = product_version
    fake.respond = lambda request: answers.pop(0) if answers else httpx2.Response(599, text="unscripted")
    return fake


ONE_REQUEST_V11 = [
    "subsets",
    "members",
    "edges",
    "member-sets",
    "content",
    "encryption",
    "encryption-validated",
    "git",
    "users",
    "sessions",
    "attributes",
    "annotations",
    "processes",
    "chores",
    "round-trips",
    "settings",
    "writes",
    "writes-debug",
    "cubes-operations",
    "cellsets-navigations",
    "logs",
    "sandboxes-operations",
]

ONE_REQUEST_V12 = [
    "content-multipart",
    "content-v12",
    "jobs",
    "round-trips-v12",
    "settings-v12",
    "v12-operations",
    "writes-v12",
]


def _run_one_request_scenario(traffic_dir: Path, name: str, *, schema: str | None = None, product_version: str | None = None) -> None:
    # In both flavors
    scenario = json.loads((live.SCENARIOS / f"{name}.json").read_text(encoding="utf-8"))
    expected = _expected_requests(scenario)

    names = live.names_for(scenario)
    traffic = live.Traffic(BASE)
    fake = _answering_as_expected(scenario, names, schema=schema, product_version=product_version)
    http = httpx2.Client(transport=httpx2.MockTransport(fake.handler), event_hooks={"response": [traffic.record]})
    assert live.run(Tm1Client(Tm1Session(BASE, auth.basic("admin", "apple"), client=http)), traffic, scenario, names) == []
    assert len(traffic.exchanges) == expected
    assert all(e["status"] != 599 for e in traffic.exchanges)
    traffic.write(name, "python-sync", names)

    names2 = live.names_for(scenario)
    traffic2 = live.Traffic(BASE)
    fake2 = _answering_as_expected(scenario, names2, schema=schema, product_version=product_version)

    async def go() -> list[str]:
        http = httpx2.AsyncClient(transport=httpx2.MockTransport(fake2.handler), event_hooks={"response": [traffic2.arecord]})
        return await live.arun(AsyncTm1Client(AsyncTm1Session(BASE, auth.basic("admin", "apple"), client=http)), traffic2, scenario, names2)

    assert asyncio.run(go()) == []
    assert len(traffic2.exchanges) == expected
    assert all(e["status"] != 599 for e in traffic2.exchanges)
    traffic2.write(name, "python-async", names2)

    assert _compare().main(["x", "--require=python-sync,python-async", str(traffic_dir)]) == 0


@pytest.mark.parametrize("name", ONE_REQUEST_V11)
def test_runs_a_scenario_sending_one_request_per_step(traffic_dir: Path, name: str) -> None:
    _run_one_request_scenario(traffic_dir, name)


@pytest.mark.parametrize("name", ONE_REQUEST_V12)
def test_runs_v12_scenario_sending_one_request_per_step(traffic_dir: Path, name: str) -> None:
    _run_one_request_scenario(traffic_dir, name, schema="12.6.0", product_version="12.6.7")


def test_covers_every_live_scenario_offline() -> None:
    covered = sorted(
        ["cubes", "dimensions", "hierarchies", "elements", "levels", "server", "cellsets", "views", "sandboxes", *ONE_REQUEST_V11, *ONE_REQUEST_V12]
    )
    actual = sorted(p.stem for p in live.scenarios())
    assert covered == actual


def test_builds_a_write_from_what_a_step_kept() -> None:
    # The patch carries what the read held (Rules) with the change; a finally step setting back a
    # read no step kept sends nothing
    scenario = json.loads(
        '{"names":["cube"],"steps":[{"service":"cubes","method":"get","params":["name","query"],"args":["${cube}",{"$query":{}}],"keep":"cube","expect":{"fields":{"Name":"${cube}","Rules":"SKIPCHECK;"}}},{"service":"cubes","method":"update","params":["name","patch"],"args":["${cube}",{"$fromRead":"CubePatch","read":"cube","json":{"DrillthroughRules":"x"}}],"expect":{"none":true}}],"finally":[{"service":"cubes","method":"update","params":["name","patch"],"args":["${cube}",{"$fromRead":"CubePatch","read":"never","json":{}}]}]}'
    )
    names = live.names_for(scenario)
    traffic = live.Traffic(BASE)
    fake = _answering_as_expected(scenario, names)
    http = httpx2.Client(transport=httpx2.MockTransport(fake.handler), event_hooks={"response": [traffic.record]})
    assert live.run(Tm1Client(Tm1Session(BASE, auth.basic("admin", "apple"), client=http)), traffic, scenario, names) == []
    assert len(traffic.exchanges) == 2
    assert traffic.exchanges[1]["request"]["json"] == {"Rules": "SKIPCHECK;", "DrillthroughRules": "x"}


def test_resolves_overloaded_trace_methods_by_argument_type() -> None:
    scenario = json.loads(
        '{"names":["cube"],"steps":[{"service":"cubes","method":"traceCellCalculation","params":["name","tuple","query"],"args":["${cube}",{"$map":{"Region":"North","Month":"Jan"}},{"$query":{}}],"expect":{"fields":{"Type":"Rule"}}},{"service":"cubes","method":"traceCellCalculation","params":["name","tuple","query"],"args":["${cube}",[{"$path":"Dimensions(\'Product\')/Hierarchies(\'By%20Category\')/Elements(\'Bikes\')"},{"$path":"Dimensions(\'Measure\')/Hierarchies(\'Measure\')/Elements(\'Amount\')"}],{"$query":{}}],"expect":{"fields":{"Type":"Rule"}}}]}'
    )
    names = live.names_for(scenario)
    traffic = live.Traffic(BASE)
    fake = _answering_as_expected(scenario, names)
    http = httpx2.Client(transport=httpx2.MockTransport(fake.handler), event_hooks={"response": [traffic.record]})
    assert live.run(Tm1Client(Tm1Session(BASE, auth.basic("admin", "apple"), client=http)), traffic, scenario, names) == []
    assert len(traffic.exchanges) == 2
    assert traffic.exchanges[0]["request"]["json"]["Tuple@odata.bind"][0] == "Dimensions('Region')/Hierarchies('Region')/Elements('North')"
    assert traffic.exchanges[1]["request"]["json"]["Tuple@odata.bind"][0] == "Dimensions('Product')/Hierarchies('By%20Category')/Elements('Bikes')"


def test_saves_a_field_of_a_result_for_the_steps_after_it() -> None:
    scenario = json.loads((live.SCENARIOS / "annotations.json").read_text(encoding="utf-8"))
    names = live.names_for(scenario)
    traffic = live.Traffic(BASE)
    fake = _answering_as_expected(scenario, names)
    http = httpx2.Client(transport=httpx2.MockTransport(fake.handler), event_hooks={"response": [traffic.record]})
    assert live.run(Tm1Client(Tm1Session(BASE, auth.basic("admin", "apple"), client=http)), traffic, scenario, names) == []
    assert names["note"] == "saved_note" and names["built"] == "saved_built"
    sent = [f"{e['request']['method']} {e['request']['target']}" for e in traffic.exchanges]
    assert "PATCH Annotations('saved_built')" in sent and "DELETE Annotations('saved_note')" in sent

    why = live.save({"save": {"note": "ID"}}, {"result": {"Text": "no ID"}}, names)
    assert why is not None and why.startswith("no ID to save as note")


def _data_tm1(names: dict[str, str]) -> FakeTm1:
    """Answers as TM1 would for the cellsets, views and sandboxes scenarios: a cellset of 3 × 2
    cells (and the slicer), each worth its ordinal until an update writes it, names that exist but
    ``missing``."""
    fake = FakeTm1()
    missing = names["missing"]
    # The cells' values, by ordinal, as the scenario's updates write them
    values: dict[int, Any] = {}
    unloaded: set[str] = set()
    deleted: set[str] = set()
    mdx_views: dict[str, str] = {}

    def cells(begin: int, end: int) -> list[dict[str, Any]]:
        return [{"Ordinal": n, "Value": values.get(n, n)} for n in range(begin, end + 1)]

    def ordinal(update: dict[str, Any]) -> int:
        # By the update's ordinal, or its tuple's elements (a region, then a month)
        if "Ordinal" in update:
            return int(update["Ordinal"])
        region, month = (re.search(r"Elements\('([^']*)'\)$", path)[1] for path in update["Tuple@odata.bind"])
        return ["North", "South"].index(region) * 3 + ["Jan", "Feb", "Mar"].index(month)

    def respond(request: httpx2.Request) -> Any:
        target = request.url.raw_path.decode().removeprefix("/api/v1/")
        method = request.method
        body = json.loads(request.content) if request.content else {}
        if f"('{missing}')" in target or (method == "POST" and target.startswith("ExecuteRelationalDrillthrough")):
            return httpx2.Response(404, json={"error": {"code": "278", "message": "no"}})
        if method == "POST" and (m := re.fullmatch(r"Dimensions|Cubes|Sandboxes|Cubes\('[^']*'\)/((?:Private)?Views)", target)):
            if "MDX" in body and m[1]:
                mdx_views[f"{m[1]}:{body['Name']}"] = body["MDX"]
            return httpx2.Response(201, json={"Name": body["Name"]})
        if method == "POST" and (m := re.fullmatch(r"Sandboxes\('([^']*)'\)/tm1\.Unload", target)):
            unloaded.add(m[1])
            return httpx2.Response(204)
        if method == "POST" and (m := re.fullmatch(r"Sandboxes\('([^']*)'\)/tm1\.Load", target)):
            unloaded.discard(m[1])
            return httpx2.Response(204)
        if method == "PATCH" and (m := re.fullmatch(r"Cubes\('[^']*'\)/((?:Private)?Views)\('([^']*)'\)", target)) and "MDX" in body:
            mdx_views[f"{m[1]}:{m[2]}"] = body["MDX"]
            return httpx2.Response(204)
        if method == "DELETE" and (m := re.fullmatch(r"Cubes\('[^']*'\)/((?:Private)?Views)\('([^']*)'\)", target)):
            deleted.add(f"view:{m[1]}:{m[2]}")
            return httpx2.Response(204)
        if method == "DELETE" and (m := re.fullmatch(r"Sandboxes\('([^']*)'\)", target)):
            deleted.add(f"sandbox:{m[1]}")
            return httpx2.Response(204)
        if method == "POST" and target.split("?")[0] == "ExecuteMDX":
            if "SELEKT" in body["MDX"]:
                return httpx2.Response(400, json={"error": {"code": "501", "message": "syntax"}})
            top = int(m[1]) if (m := re.search(r"\$top%3D(\d+)", target)) else 0
            axes = [{"Ordinal": 0, "Cardinality": 3}, {"Ordinal": 1, "Cardinality": 2}, {"Ordinal": 2, "Cardinality": 1}]
            return {"ID": "cs1", "Axes": axes, "Cells": cells(0, top - 1)}
        if method == "POST" and re.fullmatch(r"(Cellsets\('cs1'\)|Cubes\('[^']*'\))/tm1\.UpdateCells", target):
            for update in body["Updates"]:
                values[ordinal(update)] = update["Value"]
            return httpx2.Response(204)
        if method == "POST" and target.endswith("/tm1.Execute?$select=ID"):
            return {"ID": "cs2"}
        if method == "GET" and (m := re.match(r"Cellsets\('cs1'\)/tm1\.GetPartition\(Begin=(\d+),End=(\d+)\)", target)):
            return {"value": cells(int(m[1]), int(m[2]))}
        if method == "GET" and (m := re.match(r"Cubes\('([^']*)'\)/[A-Za-z]+\('[^']*'\)/Cube", target)):
            return {"Name": m[1]}
        if method == "GET" and (m := re.match(r"Cubes\('[^']*'\)/((?:Private)?Views)\('([^']*)'\)", target)):
            view_key = f"{m[1]}:{m[2]}"
            if f"view:{view_key}" in deleted:
                return httpx2.Response(404, json={"error": {"code": "278", "message": "no"}})
            if "NativeView" in target:
                return {"@odata.type": "#ibm.tm1.api.v1.NativeView", "SuppressEmptyRows": True, "Name": m[2]}
            if view_key in mdx_views:
                return {"@odata.type": "#ibm.tm1.api.v1.MDXView", "Name": m[2], "MDX": mdx_views[view_key]}
            return {"Name": m[2]}
        if method == "GET" and re.match(r"Cubes\('[^']*'\)/PrivateViews\?", target):
            return {"value": [{"Name": names["native"]}]}
        if method == "GET" and (m := re.match(r"Sandboxes\('([^']*)'\)", target)):
            if f"sandbox:{m[1]}" in deleted:
                return httpx2.Response(404, json={"error": {"code": "278", "message": "no"}})
            return {"Name": m[1], "IsLoaded": m[1] not in unloaded}
        return None

    fake.respond = respond
    return fake


def test_treats_a_null_as_missing_at_any_depth() -> None:
    expected = {"A": {"B": 1, "C": [1.0, {"D": None}]}}
    assert live.same(expected, {"A": {"B": 1.0, "C": [1, {}], "E": None}})
    assert not live.same(expected, {"A": {"B": 1, "C": [1, {"D": 2}]}})
    assert not live.same(expected, {"A": {"C": [1, {}]}})
    assert not live.same(expected, {"A": {"B": 1, "C": [1]}})
    assert not live.same(True, 1)


@pytest.mark.parametrize("name", ["cellsets", "views", "sandboxes"])
def test_runs_the_data_scenarios(traffic_dir: Path, name: str) -> None:
    # In both flavors, and the traffic they record compares equal
    scenario = json.loads((live.SCENARIOS / f"{name}.json").read_text(encoding="utf-8"))

    names = live.names_for(scenario)
    traffic = live.Traffic(BASE)
    http = httpx2.Client(transport=httpx2.MockTransport(_data_tm1(names).handler), event_hooks={"response": [traffic.record]})
    assert live.run(Tm1Client(Tm1Session(BASE, auth.basic("admin", "apple"), client=http)), traffic, scenario, names) == []
    traffic.write(name, "python-sync", names)

    names2 = live.names_for(scenario)
    traffic2 = live.Traffic(BASE)

    async def go() -> list[str]:
        http = httpx2.AsyncClient(transport=httpx2.MockTransport(_data_tm1(names2).handler), event_hooks={"response": [traffic2.arecord]})
        return await live.arun(AsyncTm1Client(AsyncTm1Session(BASE, auth.basic("admin", "apple"), client=http)), traffic2, scenario, names2)

    assert asyncio.run(go()) == []
    traffic2.write(name, "python-async", names2)

    steps = {x["step"] for x in traffic.exchanges}
    assert steps == {f"steps[{i}]" for i in range(len(scenario["steps"]))} | {f"finally[{i}]" for i in range(len(scenario["finally"]))}

    assert _compare().main(["x", "--require=python-sync,python-async", str(traffic_dir)]) == 0
