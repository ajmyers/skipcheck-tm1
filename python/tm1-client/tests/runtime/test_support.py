# SPDX-License-Identifier: Apache-2.0

"""The Java client's version/Tm1SupportFactTest and version/Tm1SupportTest."""

from __future__ import annotations

import json
from pathlib import Path

import pytest

from skipcheck_tm1 import Tm1Support, Tm1SupportFact, Tm1SupportStatus, Tm1Version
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


def test_refuses_the_supported_status() -> None:
    with pytest.raises(ValueError):
        Tm1SupportFact("EntitySet Threads", Tm1SupportStatus.SUPPORTED, None, None, (), "r")


def test_is_observed_on_the_versions_it_lists_compared_as_versions() -> None:
    fact = Tm1SupportFact("Patch Link/URL", Tm1SupportStatus.REJECTED, None, Tm1Version.parse("12.0"), (Tm1Version.parse("11.8.03500.6"),), "r")
    assert fact.observed_on(Tm1Version.parse("11.8.3500.6"))
    assert fact.observed_on("11.8.03500.6.0")
    assert not fact.observed_on("11.8.02900.8")


def test_compares_by_value() -> None:
    assert Tm1Support.of("EntitySet Threads", "12.6.7", [_THREADS]) == Tm1Support("EntitySet Threads", Tm1SupportStatus.INERT, _THREADS, True)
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


# Tm1SupportTest: what it answers for each version is in spec/conformance/support.json
# (conformance/test_support.py)

_THREADS = Tm1SupportFact("EntitySet Threads", Tm1SupportStatus.INERT, Tm1Version.parse("12.0"), None, (Tm1Version.parse("12.6.7"),), "r", "EntitySet Jobs")


def test_refuses_a_fact_for_another_feature_or_a_supported_answer_with_a_fact() -> None:
    with pytest.raises(ValueError):
        Tm1Support("EntitySet Jobs", Tm1SupportStatus.INERT, _THREADS, True)
    with pytest.raises(ValueError):
        Tm1Support("EntitySet Threads", Tm1SupportStatus.SUPPORTED, _THREADS, False)


@pytest.mark.parametrize(
    "not_one", ["", "Threads", "EntitySet", "EntitySet Threads extra", "Action Unload", "Patch User", "Delete User/Name", "entityset Threads"]
)
def test_refuses_what_isnt_a_feature(not_one: str) -> None:
    with pytest.raises(ValueError):
        Tm1Support.of(not_one, "12.6.7", [])


def test_the_generated_facts_are_all_features() -> None:
    for fact in Tm1SupportFacts.ALL:
        assert Tm1Support.of(fact.feature, None, Tm1SupportFacts.ALL).status is Tm1SupportStatus.SUPPORTED, fact.feature
