# SPDX-License-Identifier: Apache-2.0

"""Every case of spec/conformance/support.json, as the Java client's SupportConformanceTest: what a
server's support status is for a feature, from the case's own facts, and its $metadata where the
case has a schema, and what each Tm1SupportMode does with a call to it."""

from __future__ import annotations

import json
from typing import Any

import pytest

from skipcheck_tm1 import Tm1Support, Tm1SupportFact, Tm1SupportMode, Tm1SupportStatus, Tm1Version
from skipcheck_tm1.version import Tm1Capabilities

from ..conftest import CONFORMANCE, snapshot

_FILE = json.loads((CONFORMANCE / "support.json").read_text(encoding="utf-8"))
assert _FILE["specVersion"] == 1


def _version(text: str | None) -> Tm1Version | None:
    return None if text is None else Tm1Version.parse(text)


def _fact(f: dict[str, Any]) -> Tm1SupportFact:
    return Tm1SupportFact(
        f["feature"],
        Tm1SupportStatus(f["status"].upper()),
        _version(f["from"]),
        _version(f["before"]),
        tuple(Tm1Version.parse(v) for v in f["observed"]),
        f["reason"],
        f.get("replacement"),
        f.get("condition"),
    )


def _answer(case: dict[str, Any], facts: list[Tm1SupportFact]) -> Tm1Support:
    version = _version(case.get("productVersion"))
    if case.get("schema") is not None:
        return Tm1Capabilities.parse(snapshot(case["schema"]).read_bytes(), version, facts).status(case["feature"])
    return Tm1Support.of(case["feature"], version, facts)


@pytest.mark.parametrize("case", _FILE["cases"], ids=[c["id"] for c in _FILE["cases"]])
def test_answers_every_case(case: dict[str, Any]) -> None:
    facts = [_fact(f) for f in case["facts"]]
    expect = case["expect"]
    if "error" in expect:
        assert expect["error"] == "argument"
        with pytest.raises(ValueError):
            _answer(case, facts)
        return
    support = _answer(case, facts)
    assert support.feature == case["feature"]
    assert support.status.value.lower() == expect["status"]
    assert support.certified is expect["certified"]
    assert support.fact == (None if expect["fact"] is None else facts[expect["fact"]])
    setting = {"on": True, "off": False, "unreadable": None}[case.get("condition", "unreadable")]
    assert len(expect["outcomes"]) == len(Tm1SupportMode)
    for mode in Tm1SupportMode:
        assert mode.outcome(support, setting).value.lower() == expect["outcomes"][mode.value.lower()], mode
