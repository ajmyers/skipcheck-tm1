# SPDX-License-Identifier: Apache-2.0

"""The Java client's version/Tm1SupportFactTest."""

from __future__ import annotations

import json
from pathlib import Path

import pytest

from skipcheck_tm1 import Tm1SupportFact, Tm1SupportStatus, Tm1Version
from skipcheck_tm1.model import Tm1SupportFacts

SPEC = Path(__file__).resolve().parents[4] / "spec" / "tm1-api.json"


def _fact(from_: str | None, before: str | None) -> Tm1SupportFact:
    return Tm1SupportFact(
        "EntitySet Threads",
        Tm1SupportStatus.INERT,
        None if from_ is None else Tm1Version.parse(from_),
        None if before is None else Tm1Version.parse(before),
        (Tm1Version.parse("12.6.7"),),
        "r",
    )


def test_applies_from_its_first_version_up_to_not_including_its_last() -> None:
    fact = _fact("12.0", "12.7")
    assert not fact.applies_to(Tm1Version.parse("11.8.03500.6"))
    assert fact.applies_to(Tm1Version.parse("12"))
    assert fact.applies_to(Tm1Version.parse("12.6.7"))
    assert not fact.applies_to(Tm1Version.parse("12.7.0"))
    assert not fact.applies_to("12.10")


def test_refuses_a_fact_without_its_feature_or_reason() -> None:
    observed = (Tm1Version.parse("12.6.7"),)
    with pytest.raises(TypeError):
        Tm1SupportFact(None, Tm1SupportStatus.INERT, None, None, observed, "r")  # type: ignore[arg-type]
    with pytest.raises(TypeError):
        Tm1SupportFact("EntitySet Threads", Tm1SupportStatus.INERT, None, None, observed, None)  # type: ignore[arg-type]


def test_compares_by_value() -> None:
    assert _fact("12.0", None) == _fact("12.0", None)
    assert hash(_fact("12.0", None)) == hash(_fact("12.0", None))
    assert _fact("12.0", None) != _fact("12.1", None)


def test_an_open_end_reaches_every_version_that_way() -> None:
    assert _fact(None, "12.0").applies_to(Tm1Version.parse("11.8.02900.8"))
    assert _fact("12.0", None).applies_to(Tm1Version.parse("99"))


def test_the_generated_facts_are_the_specs() -> None:
    support = json.loads(SPEC.read_text(encoding="utf-8"))["support"]
    expected = [
        "|".join(
            [
                f["feature"],
                f["status"].upper(),
                f["from"] or "-",
                f["before"] or "-",
                ",".join(f["observed"]),
                f["reason"],
                f["replacement"] or "-",
                f["condition"] or "-",
            ]
        )
        for f in support
    ]
    generated = [
        "|".join(
            [
                f.feature,
                f.status.value,
                "-" if f.from_ is None else str(f.from_),
                "-" if f.before is None else str(f.before),
                ",".join(str(v) for v in f.observed),
                f.reason,
                f.replacement or "-",
                f.condition or "-",
            ]
        )
        for f in Tm1SupportFacts.ALL
    ]
    assert expected
    assert generated == expected
