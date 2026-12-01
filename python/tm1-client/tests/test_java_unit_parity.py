# SPDX-License-Identifier: Apache-2.0

"""The runtime's unit tests are the Java client's, test for test, read from the Java sources
(java/tm1-client/src/test/java). It's what keeps a fix made in one client from being left out of
another: a behaviour change starts with a Java test, and this fails until that test is here too.

* Every unit test of a Java test class has a test of the same name somewhere in tests/ outside
  tests/live, in snake case after ``test_`` (``followsANextLinkInAResult`` is
  ``test_follows_a_next_link_in_a_result``);
* or coverage/unit-excluded.txt says why not: ``ClassName#methodName: reason``, or ``ClassName:
  reason`` for a whole class. A line naming a class or a test Java doesn't have, or a test this
  client has after all, fails too, so the list can't rot.

Two kinds of Java test are someone else's to check, and aren't read here: the live tests
(``*Tm1Test``, ``*BehaviorTest``: tests/test_java_live_parity.py), and the individual service test
methods recorded in ``spec/conformance/calls/*.json`` (every client replays those recordings).
Unrecorded test methods inside a ``new Conformance(`` class ARE read here.

Unlike the live gate, a test may be in any file: the unit tests here are grouped by what they test,
not by Java's classes. This reads sources and the conformance recordings only.
"""

from __future__ import annotations

import json
from collections import Counter
from collections.abc import Iterable
from pathlib import Path

from .test_java_live_parity import exclusions, java_tests, named, python_tests_in

ROOT = Path(__file__).resolve().parents[3]
JAVA = ROOT / "java" / "tm1-client" / "src" / "test" / "java"
CALLS = ROOT / "spec" / "conformance" / "calls"
TESTS = Path(__file__).resolve().parent
EXCLUDED = Path(__file__).resolve().parents[1] / "coverage" / "unit-excluded.txt"

_LIVE = ("Tm1Test", "BehaviorTest")


def recorded_conformance_tests() -> set[tuple[str, str]]:
    """Every ``(ClassName, methodName)`` recorded in ``spec/conformance/calls/*.json``."""
    out: set[tuple[str, str]] = set()
    for path in sorted(CALLS.glob("*.json")):
        data = json.loads(path.read_text(encoding="utf-8"))
        for case in data.get("cases", []):
            parts = case["id"].split("#")
            if len(parts) >= 2:
                out.add((parts[0], parts[1]))
    assert out, f"no recorded conformance calls found in {CALLS}"
    return out


def java_unit_tests() -> dict[str, list[str]]:
    """Each Java unit test class (neither live nor fully recorded), with its unrecorded test methods."""
    recorded = recorded_conformance_tests()
    out: dict[str, list[str]] = {}
    for path in sorted(JAVA.rglob("*Test.java")):
        if path.stem.endswith(_LIVE):
            continue
        source = path.read_text(encoding="utf-8")
        assert path.stem not in out, f"two Java classes named {path.stem}"
        tests = [method for method in java_tests(source) if (path.stem, method) not in recorded]
        if tests:
            out[path.stem] = tests
    return out


def unit_tests_here() -> Counter[str]:
    """Every runnable test function (and ``Test*`` method) of tests/, outside tests/live, counted."""
    out: Counter[str] = Counter()
    for path in TESTS.rglob("test_*.py"):
        if "live" not in path.relative_to(TESTS).parts:
            out.update(python_tests_in(path.read_text(encoding="utf-8")))
    return out


def problems(java: dict[str, list[str]], here: Iterable[str], excluded: dict[tuple[str, str | None], str]) -> list[str]:
    """What keeps the unit tests from being Java's: ``here`` is every unit test of this client,
    a name as many times as there are tests of it (a Counter, or the names one by one)."""
    have = Counter(here)
    # Keyed by normalized Python test name so acronym casing differences (readsUrl vs readsURL) share one bucket
    wanting: dict[str, list[str]] = {}
    for java_class, methods in java.items():
        for method in methods:
            if (java_class, None) not in excluded and (java_class, method) not in excluded:
                wanting.setdefault(named(method), []).append(f"{java_class}#{method}")

    def spare(method: str) -> bool:
        target = named(method)
        return have[target] > len(wanting.get(target, []))

    out = []
    for (java_class, method), _reason in excluded.items():
        said = java_class if method is None else f"{java_class}#{method}"
        if java_class not in java:
            out.append(f"{EXCLUDED.name} excludes {said}, but Java has no unit test class {java_class}")
        elif method is None and java[java_class] and all(spare(each) for each in java[java_class]):
            out.append(f"{EXCLUDED.name} excludes {said}, but every test of {java_class} is here: take the line off")
        elif method is not None and method not in java[java_class]:
            out.append(f"{EXCLUDED.name} excludes {said}, but {java_class} has no test {method}")
        elif method is not None and (java_class, None) in excluded:
            out.append(f"{EXCLUDED.name} excludes {said} and the whole of {java_class}")
        elif method is not None and spare(method):
            out.append(f"{EXCLUDED.name} excludes {said}, but {named(method)} is here: take the line off")
    for target, owners in wanting.items():
        count = have[target]
        if count >= len(owners):
            continue
        if len(owners) == 1:
            out.append(f"{owners[0]} has no {target} here: port the test (and what it tests), or say why not in {EXCLUDED.name}")
        else:
            out.append(
                f"{', '.join(owners)} each map to {target}, so {len(owners)} tests named {target} belong here, "
                f"and {count} {'is' if count == 1 else 'are'} here: port the missing ones (and what they test), or say why not in {EXCLUDED.name}"
            )
    return out


def test_every_java_unit_test_is_here_or_excluded_with_a_reason() -> None:
    java = java_unit_tests()
    assert len(java) > 20 and sum(len(methods) for methods in java.values()) > 150, "the Java unit tests weren't found"
    found = problems(java, unit_tests_here(), exclusions(EXCLUDED.read_text(encoding="utf-8")))
    assert not found, "\n".join(found)


# The gate itself


def test_leaves_out_the_live_tests_and_recorded_conformance_methods() -> None:
    java = java_unit_tests()
    assert [c for c in java if c.endswith(_LIVE)] == []
    assert "CubeServiceTest" not in java, "every test in CubeServiceTest records conformance calls"
    assert "ChangeSetServiceTest" in java, "unrecorded tests in a Conformance class are gated"
    assert "worksWithinAChangeSetAndEndsIt" in java["ChangeSetServiceTest"]
    assert "beginsEndsAndUndoes" not in java["ChangeSetServiceTest"], "recorded conformance test"
    assert "Tm1SessionTest" in java


def _check(here: Iterable[str], excluded: str = "") -> list[str]:
    java = {"Tm1SessionBatchTest": ["splitsABigQueue", "refusesCallsAfterItRan"], "MetadataSnapshotTest": ["readsTheSnapshot"]}
    return problems(java, here, exclusions(excluded))


COMPLETE = {"test_splits_a_big_queue", "test_refuses_calls_after_it_ran", "test_reads_the_snapshot"}


def test_passes_when_every_test_is_here_whatever_its_file() -> None:
    assert _check(COMPLETE) == []
    assert _check({*COMPLETE, "test_only_python_has_this"}) == []


def test_fails_on_a_java_test_that_isnt_here() -> None:
    (missing,) = _check(COMPLETE - {"test_splits_a_big_queue"})
    assert "Tm1SessionBatchTest#splitsABigQueue has no test_splits_a_big_queue here" in missing


def test_counts_duplicate_test_names_across_java_classes() -> None:
    java = {"Tm1RequestTest": ["isImmutable"], "ODataQueryTest": ["isImmutable"]}
    (missing,) = problems(java, ["test_is_immutable"], {})
    assert "2 tests named test_is_immutable belong here, and 1 is here" in missing
    assert problems(java, ["test_is_immutable", "test_is_immutable"], {}) == []


def test_takes_an_exclusion_with_a_reason_for_a_test_or_a_class() -> None:
    here = {"test_refuses_calls_after_it_ran"}
    excluded = "Tm1SessionBatchTest#splitsABigQueue: this client sends a batch whole\nMetadataSnapshotTest: tests Java's snapshot\n"
    assert _check(here, excluded) == []


def test_fails_on_an_exclusion_java_doesnt_have_or_this_client_does() -> None:
    (stale,) = _check(COMPLETE, "GoneTest: was removed\n")
    assert "Java has no unit test class GoneTest" in stale
    (stale,) = _check(COMPLETE, "Tm1SessionBatchTest#renamedSince: no counterpart\n")
    assert "Tm1SessionBatchTest has no test renamedSince" in stale
    (stale,) = _check(COMPLETE, "Tm1SessionBatchTest#splitsABigQueue: no counterpart\n")
    assert "test_splits_a_big_queue is here" in stale
    (stale,) = _check(COMPLETE, "MetadataSnapshotTest: tests Java's snapshot\n")
    assert "every test of MetadataSnapshotTest is here" in stale
    (both,) = _check(COMPLETE - {"test_reads_the_snapshot"}, "MetadataSnapshotTest: tests Java's snapshot\nMetadataSnapshotTest#readsTheSnapshot: and again\n")
    assert "and the whole of MetadataSnapshotTest" in both
