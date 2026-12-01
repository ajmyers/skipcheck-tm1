# SPDX-License-Identifier: Apache-2.0

"""The Java client's session/Tm1SessionFeaturesTest: each request's features, derived from the
request and checked before it's sent (#506), against the fake TM1 serving TM1 12.6.7 and the
generated facts."""

from __future__ import annotations

from typing import Any

import pytest

from skipcheck_tm1 import ODataPath, ODataQuery, Tm1Request, Tm1SupportMode, Tm1SupportStatus, Tm1SupportWarning
from skipcheck_tm1.errors import Tm1UnsupportedOperationError
from skipcheck_tm1.model import Tm1Operations

from ..conftest import snapshot
from .conftest import Runtime
from .test_session import requests_to


@pytest.fixture
def v12(rt: Runtime) -> Runtime:
    rt.fake.product_version = "12.6.7"
    rt.fake.metadata = snapshot("12.6.0").read_bytes()
    rt.fake.active_configuration = {"Administration/LegacyTransactionLog": None}
    rt.fake.respond = lambda request: {"value": []} if request.method == "GET" else None
    return rt


def _patch_user(rt: Runtime, session: Any) -> Any:
    return rt.run(session.execute(Tm1Request.patch(ODataPath.of("Users").key("alice"), {"Enabled": False})))


def test_sends_a_read_that_answers_with_nothing_and_warns(v12: Runtime) -> None:
    heard: list[Tm1SupportWarning] = []
    session = v12.session(v12.builder().on_warning(heard.append))
    assert v12.run(session.collect(Tm1Request.list(ODataPath.of("Threads"), ODataQuery.none(), dict))) == []
    assert len(requests_to(v12, "GET Threads")) == 1
    (warning,) = heard
    assert (warning.feature, warning.status) == ("EntitySet Threads", Tm1SupportStatus.INERT)


def test_refuses_a_write_the_version_rejects_without_sending_it(v12: Runtime) -> None:
    session = v12.session()
    error = v12.raises(Tm1UnsupportedOperationError, lambda: _patch_user(v12, session))
    assert error.missing == "Patch User/Enabled"
    assert requests_to(v12, "PATCH Users('alice')") == []


def test_warns_about_a_nested_setting_the_version_drops(v12: Runtime) -> None:
    heard: list[Tm1SupportWarning] = []
    session = v12.session(v12.builder().on_warning(heard.append))
    v12.run(session.execute(Tm1Request.patch(ODataPath.of("StaticConfiguration"), {"Administration": {"StartupChores": "Nightly"}})))
    assert len(requests_to(v12, "PATCH StaticConfiguration")) == 1
    assert [w.feature for w in heard] == ["Patch ServerSettings/Administration/StartupChores"]


def test_refuses_an_operation_the_version_refuses(v12: Runtime) -> None:
    session = v12.session()
    unload = Tm1Request.post(ODataPath.of("Cubes").key("Sales").action("tm1.Unload"), {}).requires(Tm1Operations.CUBE_UNLOAD)
    error = v12.raises(Tm1UnsupportedOperationError, lambda: session.execute(unload))
    assert error.missing == "Action Cube/Unload"
    assert requests_to(v12, "POST Cubes('Sales')/tm1.Unload") == []


def test_sends_everything_when_off(v12: Runtime) -> None:
    heard: list[Tm1SupportWarning] = []
    session = v12.session(v12.builder().support_mode(Tm1SupportMode.OFF).on_warning(heard.append))
    _patch_user(v12, session)
    assert len(requests_to(v12, "PATCH Users('alice')")) == 1
    assert heard == []


def test_reads_nothing_when_no_fact_could_match(v12: Runtime) -> None:
    session = v12.session()
    v12.run(session.collect(Tm1Request.list(ODataPath.of("Cubes"), ODataQuery.none(), dict)))
    assert session._connection.version is None, "the version wasn't read"
    assert v12.fake.metadata_reads == 0


def test_sends_a_request_unchecked_when_what_the_check_needs_cant_be_read(v12: Runtime) -> None:
    v12.fake.product_version = "not a version"
    heard: list[Tm1SupportWarning] = []
    session = v12.session(v12.builder().on_warning(heard.append))
    assert v12.run(session.collect(Tm1Request.list(ODataPath.of("Threads"), ODataQuery.none(), dict))) == []
    assert len(requests_to(v12, "GET Threads")) == 1
    assert heard == []


def test_a_batched_call_is_checked_as_the_view_that_queued_it_says(v12: Runtime) -> None:
    v12.fake.respond = lambda r: {"responses": [{"id": "1", "status": 204}]}
    batch = v12.session().batch()
    sent = v12.run(batch.session.with_support_mode(Tm1SupportMode.OFF).execute(Tm1Request.patch(ODataPath.of("Users").key("alice"), {"Enabled": False})))
    v12.run(batch.run())
    sent.result()
    (request,) = requests_to(v12, "POST $batch")
    assert "Users" in request.content.decode()


def test_sends_a_call_under_a_read_fact_that_isnt_a_read(v12: Runtime) -> None:
    session = v12.session(v12.builder().support_mode(Tm1SupportMode.STRICT))
    v12.run(session.execute(Tm1Request.post(ODataPath.of("Threads").key("7").action("tm1.CancelOperation"), {})))
    assert len(requests_to(v12, "POST Threads('7')/tm1.CancelOperation")) == 1


def test_fails_only_the_refused_entry_of_a_batch(v12: Runtime) -> None:
    v12.fake.respond = lambda r: {"responses": [{"id": "1", "status": 200, "body": {"value": []}}]}
    batch = v12.session().batch()
    refused = v12.run(batch.session.execute(Tm1Request.patch(ODataPath.of("Users").key("alice"), {"Enabled": False})))
    cubes = v12.run(batch.session.collect(Tm1Request.list(ODataPath.of("Cubes"), ODataQuery.none(), dict)))
    v12.run(batch.run())
    with pytest.raises(Tm1UnsupportedOperationError):
        refused.result()
    assert cubes.result() == []
    (sent,) = requests_to(v12, "POST $batch")
    assert "Cubes" in sent.content.decode() and "Users" not in sent.content.decode()
