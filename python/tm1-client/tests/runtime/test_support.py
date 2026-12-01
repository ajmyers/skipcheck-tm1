# SPDX-License-Identifier: Apache-2.0

"""The Java client's version/Tm1SupportFactTest, version/Tm1SupportTest, version/Tm1SupportModeTest
and version/Tm1SupportWarningTest."""

from __future__ import annotations

import json
from pathlib import Path

import pytest

from skipcheck_tm1 import Tm1Support, Tm1SupportFact, Tm1SupportMode, Tm1SupportOutcome, Tm1SupportStatus, Tm1SupportWarning, Tm1Version
from skipcheck_tm1.errors import Tm1UnsupportedOperationError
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


class TestTm1SupportFact:
    def test_compares_by_value(self) -> None:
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


# Tm1SupportModeTest

_V12 = Tm1Version.parse("12.6.7")
_V13 = Tm1Version.parse("13.0")
_SEND, _WARN, _REFUSE = Tm1SupportOutcome.SEND, Tm1SupportOutcome.WARN, Tm1SupportOutcome.REFUSE


def _mode_fact(feature: str, status: Tm1SupportStatus) -> Tm1SupportFact:
    return Tm1SupportFact(feature, status, Tm1Version.parse("12.0"), None, (_V12,), "Because.")


def _outcomes(support: Tm1Support, setting: bool | None) -> list[Tm1SupportOutcome]:
    return [Tm1SupportMode.WARN.outcome(support, setting), Tm1SupportMode.STRICT.outcome(support, setting), Tm1SupportMode.OFF.outcome(support, setting)]


def _fact_outcomes(fact: Tm1SupportFact, version: Tm1Version, setting: bool | None) -> list[Tm1SupportOutcome]:
    return _outcomes(Tm1Support.of(fact.feature, version, [fact]), setting)


def test_warns_about_what_is_lost_and_refuses_what_would_fail() -> None:
    assert _fact_outcomes(_mode_fact("EntitySet Threads", Tm1SupportStatus.INERT), _V12, None) == [_WARN, _REFUSE, _SEND]
    assert _fact_outcomes(_mode_fact("Patch Cube/Rules", Tm1SupportStatus.IGNORED), _V12, None) == [_WARN, _REFUSE, _SEND]
    assert _fact_outcomes(_mode_fact("Patch User/Enabled", Tm1SupportStatus.REJECTED), _V12, None) == [_REFUSE, _REFUSE, _SEND]
    assert _fact_outcomes(_mode_fact("Action Cube/Unload", Tm1SupportStatus.UNSUPPORTED), _V12, None) == [_REFUSE, _REFUSE, _SEND]


def test_only_warns_of_a_refusal_not_seen_on_the_version() -> None:
    assert _fact_outcomes(_mode_fact("Patch User/Enabled", Tm1SupportStatus.REJECTED), _V13, None) == [_WARN, _REFUSE, _SEND]


def test_refuses_what_the_metadata_lacks_in_every_mode() -> None:
    missing = Tm1Support("EntitySet Jobs", Tm1SupportStatus.UNSUPPORTED, None, True)
    assert all(mode.outcome(missing, None) is _REFUSE for mode in Tm1SupportMode)


def test_sends_what_is_supported_or_partial_in_every_mode() -> None:
    assert set(_outcomes(Tm1Support.of("EntitySet Cubes", _V12, []), None)) == {_SEND}
    assert set(_fact_outcomes(_mode_fact("ActionImport ExecuteMDXStatement", Tm1SupportStatus.PARTIAL), _V12, None)) == {_SEND}


def test_holds_a_conditional_feature_by_its_setting() -> None:
    conditional = Tm1SupportFact(
        "EntitySet TransactionLogEntries",
        Tm1SupportStatus.CONDITIONAL,
        Tm1Version.parse("12.0"),
        None,
        (_V12,),
        "Needs the setting.",
        None,
        "Administration/LegacyTransactionLog",
    )
    support = Tm1Support.of(conditional.feature, _V12, [conditional])
    assert set(_outcomes(support, True)) == {_SEND}
    assert _outcomes(support, False) == [_WARN, _REFUSE, _SEND]
    # A setting that can't be read is never a refusal
    assert _outcomes(support, None) == [_WARN, _WARN, _SEND]


# Tm1SupportWarningTest

_THREADS_FACT = Tm1SupportFact(
    "EntitySet Threads", Tm1SupportStatus.INERT, Tm1Version.parse("12.0"), None, (_V12,), "TM1 12 lists running work as jobs.", "EntitySet Jobs"
)


def test_carries_the_facts_reason_replacement_and_certification() -> None:
    warning = Tm1SupportWarning.of(Tm1Support.of("EntitySet Threads", _V12, [_THREADS_FACT]), _V12)
    assert warning == Tm1SupportWarning("EntitySet Threads", Tm1SupportStatus.INERT, _V12, "TM1 12 lists running work as jobs.", "EntitySet Jobs", None, True)
    assert warning.message() == "EntitySet Threads answers with nothing on TM1 12.6.7: TM1 12 lists running work as jobs. Use EntitySet Jobs instead."


def test_says_when_it_wasnt_seen_on_the_version() -> None:
    warning = Tm1SupportWarning.of(Tm1Support.of("EntitySet Threads", _V13, [_THREADS_FACT]), _V13)
    assert not warning.certified
    assert warning.message() == (
        "EntitySet Threads answers with nothing on TM1 13.0 (seen on other versions, not this one): TM1 12 lists running work as jobs. Use EntitySet Jobs instead."
    )


def test_refuses_with_the_feature_as_what_is_missing() -> None:
    enabled = Tm1SupportFact("Patch User/Enabled", Tm1SupportStatus.REJECTED, Tm1Version.parse("12.0"), None, (_V12,), "TM1 12 refuses it as deprecated.")
    refusal = Tm1SupportWarning.of(Tm1Support.of("Patch User/Enabled", _V12, [enabled]), _V12).refusal()
    assert isinstance(refusal, Tm1UnsupportedOperationError)
    assert refusal.missing == "Patch User/Enabled"
    assert str(refusal) == "Patch User/Enabled fails the request on TM1 12.6.7: TM1 12 refuses it as deprecated."


def test_names_the_setting_a_conditional_feature_depends_on() -> None:
    log = Tm1SupportFact(
        "EntitySet TransactionLogEntries",
        Tm1SupportStatus.CONDITIONAL,
        Tm1Version.parse("12.0"),
        None,
        (_V12,),
        "Needs the setting.",
        None,
        "Administration/LegacyTransactionLog",
    )
    warning = Tm1SupportWarning.of(Tm1Support.of(log.feature, _V12, [log]), _V12)
    assert warning.condition == "Administration/LegacyTransactionLog"
    assert warning.message() == (
        "EntitySet TransactionLogEntries depends on the setting ActiveConfiguration/Administration/LegacyTransactionLog on TM1 12.6.7: Needs the setting."
    )
