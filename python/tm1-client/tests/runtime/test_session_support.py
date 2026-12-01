# SPDX-License-Identifier: Apache-2.0

"""The Java client's session/Tm1SessionSupportTest: checking calls to features through the session,
by its support mode, against the fake TM1 serving TM1 12.6.7 and the generated facts."""

from __future__ import annotations

import logging
from typing import Any

import pytest

from skipcheck_tm1 import Tm1SupportMode, Tm1SupportStatus, Tm1SupportWarning, Tm1Version
from skipcheck_tm1.errors import Tm1UnsupportedOperationError

from ..conftest import snapshot
from .conftest import Runtime, json_response

SETTING = "/api/v1/ActiveConfiguration/Administration/LegacyTransactionLog"
THREADS = "EntitySet Threads"
LOG_ENTRIES = "EntitySet TransactionLogEntries"


@pytest.fixture
def v12(rt: Runtime) -> Runtime:
    rt.fake.product_version = "12.6.7"
    rt.fake.metadata = snapshot("12.6.0").read_bytes()
    return rt


def _setting_reads(rt: Runtime) -> int:
    return sum(1 for r in rt.fake.requests if r.url.raw_path.decode() == SETTING)


def _answer_setting(rt: Runtime, answer: Any) -> None:
    rt.fake.respond = lambda request: answer if request.url.raw_path.decode() == SETTING else {}


def test_warns_the_listener_of_each_call_about_what_is_lost(v12: Runtime) -> None:
    heard: list[Tm1SupportWarning] = []
    session = v12.session(v12.builder().on_warning(heard.append))
    assert session.support_mode is Tm1SupportMode.WARN
    (warning,) = v12.run(session._check_support([THREADS, "EntitySet Cubes"]))
    assert (warning.feature, warning.status, warning.product_version, warning.replacement, warning.condition, warning.certified) == (
        THREADS,
        Tm1SupportStatus.INERT,
        Tm1Version.parse("12.6.7"),
        "EntitySet Jobs",
        None,
        True,
    )
    assert len(v12.run(session._check_support([THREADS]))) == 1
    assert [w.feature for w in heard] == [THREADS, THREADS]


def test_refuses_what_the_version_rejects_without_warning(v12: Runtime) -> None:
    heard: list[Tm1SupportWarning] = []
    session = v12.session(v12.builder().on_warning(heard.append))
    error = v12.raises(Tm1UnsupportedOperationError, lambda: session._check_support([THREADS, "Patch User/Enabled"]))
    assert error.missing == "Patch User/Enabled"
    assert heard == [], "a refused call isn't warned about"


def test_each_view_holds_calls_as_its_mode_says(v12: Runtime) -> None:
    session = v12.session(v12.builder().support_mode(Tm1SupportMode.STRICT))
    v12.raises(Tm1UnsupportedOperationError, lambda: session._check_support([THREADS]))
    heard: list[Tm1SupportWarning] = []
    off = session.with_support_mode(Tm1SupportMode.OFF).with_on_warning(heard.append)
    assert off.support_mode is Tm1SupportMode.OFF
    assert off.with_sandbox("Mine").support_mode is Tm1SupportMode.OFF, "other views keep it"
    assert v12.run(off._check_support([THREADS, "Patch User/Enabled"])) == []
    assert heard == []
    # $metadata isn't out of date: what it lacks is refused in every mode
    error = v12.raises(Tm1UnsupportedOperationError, lambda: off._check_support(["EntitySet Bananas"]))
    assert error.missing == "EntitySet Bananas"


def test_reads_a_conditional_setting_once_per_session(v12: Runtime) -> None:
    _answer_setting(v12, None)
    session = v12.session()
    first, second = v12.gather(lambda: session._check_support([LOG_ENTRIES]), lambda: session.with_sandbox("Mine")._check_support([LOG_ENTRIES]))
    (warning,) = first
    assert warning.status is Tm1SupportStatus.CONDITIONAL
    assert warning.condition == "Administration/LegacyTransactionLog"
    assert len(second) == 1
    # Off, it answers with nothing
    v12.raises(Tm1UnsupportedOperationError, lambda: session.with_support_mode(Tm1SupportMode.STRICT)._check_support([LOG_ENTRIES]))
    assert _setting_reads(v12) == 1


def test_sends_a_conditional_feature_whose_setting_is_on(v12: Runtime) -> None:
    _answer_setting(v12, {"value": "PT1H"})
    session = v12.session(v12.builder().support_mode(Tm1SupportMode.STRICT))
    assert v12.run(session._check_support([LOG_ENTRIES])) == []


def test_only_warns_of_a_setting_it_cant_read(v12: Runtime) -> None:
    _answer_setting(v12, json_response(403, {"error": {"code": "", "message": "No"}}))
    session = v12.session(v12.builder().support_mode(Tm1SupportMode.STRICT))
    assert len(v12.run(session._check_support([LOG_ENTRIES]))) == 1
    assert len(v12.run(session._check_support([LOG_ENTRIES]))) == 1
    assert _setting_reads(v12) == 1, "not tried again"


def test_a_listener_that_throws_doesnt_fail_the_call(v12: Runtime) -> None:
    def broken(warning: Tm1SupportWarning) -> None:
        raise RuntimeError("listener bug")

    session = v12.session(v12.builder().on_warning(broken))
    assert len(v12.run(session._check_support([THREADS]))) == 1


def test_checks_nothing_without_features(v12: Runtime) -> None:
    assert v12.run(v12.session()._check_support([])) == []
    assert v12.fake.metadata_reads == 0


def test_a_view_needs_a_mode_and_a_listener(v12: Runtime) -> None:
    session = v12.session()
    with pytest.raises(TypeError):
        session.with_support_mode("WARN")
    with pytest.raises(TypeError):
        session.with_on_warning(None)


def test_logs_each_feature_once_per_session_and_a_version_past_every_observed_one(v12: Runtime, caplog: pytest.LogCaptureFixture) -> None:
    # Python's own: Java logs the same, but its tests have no log capture; .NET and TypeScript log nothing
    caplog.set_level(logging.WARNING, logger="skipcheck_tm1")
    v12.fake.product_version = "13.0"
    session = v12.session()
    for _ in range(2):
        (warning,) = v12.run(session._check_support([THREADS]))
        assert not warning.certified
    messages = [r.getMessage() for r in caplog.records if r.name == "skipcheck_tm1"]
    assert [m for m in messages if m.startswith(THREADS)] == [warning.message()]
    assert len([m for m in messages if m.startswith("No support fact was seen on TM1 13.0")]) == 1


def test_answers_from_the_facts_alone_without_checking_capabilities(v12: Runtime) -> None:
    session = v12.session(v12.builder().check_capabilities(False))
    (warning,) = v12.run(session._check_support([THREADS]))
    assert warning.status is Tm1SupportStatus.INERT
    assert v12.fake.metadata_reads == 0
