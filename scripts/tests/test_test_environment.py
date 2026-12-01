# SPDX-License-Identifier: Apache-2.0

"""The environment variables the Java Test tasks track (#515). The test JVM inherits the environment
Gradle had when it configured the task, and the configuration cache stores it, so a variable a test
reads from the host has to be read while the build is configured, in tm1.java-conventions'
Test block: otherwise a run with a different value reuses the cache and the test sees the old one.
These tests hold that list to the names the Java sources use, less those in
build-logic/test-environment-excluded.txt with a reason."""

from __future__ import annotations

import re
from pathlib import Path

from conftest import REPO

CONVENTIONS = REPO / "build-logic/src/main/kotlin/tm1.java-conventions.gradle.kts"
EXCLUDED = REPO / "build-logic/test-environment-excluded.txt"
SOURCES = ["java/tm1-client/src", "java/tm1-testcontainers/src", "java/tools/tm1-probe/src"]
NAME = re.compile(r'"((?:TM1|PAW|COGNOS|KEYCLOAK|DOCKER|TESTCONTAINERS)_[A-Z0-9_]*)"')


def tracked(conventions: str) -> set[str]:
    """The names in the conventions' Test block, a name ending in _ standing for a prefix."""
    start = conventions.index("tasks.withType<Test>().configureEach {")
    end = conventions.index("\n}\n", start)
    return set(NAME.findall(conventions[start:end]))


def used(roots: list[Path]) -> dict[str, set[str]]:
    """Every name in the Java sources under roots, with the files that have it."""
    names: dict[str, set[str]] = {}
    for root in roots:
        for file in sorted(root.rglob("*.java")):
            for name in NAME.findall(file.read_text(encoding="utf-8")):
                names.setdefault(name, set()).add(file.relative_to(REPO).as_posix())
    return names


def excluded(text: str) -> dict[str, str]:
    """NAME: reason lines; # starts a comment."""
    reasons: dict[str, str] = {}
    for line in text.splitlines():
        line = line.split("#", 1)[0].strip()
        if line:
            name, _, reason = line.partition(":")
            reasons[name.strip()] = reason.strip()
    return reasons


def covered(name: str, names: set[str]) -> bool:
    return name in names or any(p.endswith("_") and name.startswith(p) for p in names)


def untracked(sources: dict[str, set[str]], names: set[str], exclusions: dict[str, str]) -> list[str]:
    return sorted(
        f"{name} ({', '.join(sorted(files))})"
        for name, files in sources.items()
        if not covered(name, names) and name not in exclusions
    )


TRACKED = tracked(CONVENTIONS.read_text(encoding="utf-8"))
USED = used([REPO / s for s in SOURCES])
EXCLUDED_NAMES = excluded(EXCLUDED.read_text(encoding="utf-8"))


def test_reads_the_tracked_names() -> None:
    # A parse that found nothing would pass everything
    assert {"TM1_HOME_DIR", "TM1_ENGINE_BUNDLE_DIR", "TM1_PASSWORD", "DOCKER_HOST", "TESTCONTAINERS_"} <= TRACKED
    assert "TM1_HOME_DIR" in USED


def test_every_name_the_java_sources_use_is_tracked_or_excluded() -> None:
    assert untracked(USED, TRACKED, EXCLUDED_NAMES) == [], (
        "Track these in tm1.java-conventions.gradle.kts's Test block, or list them in "
        "build-logic/test-environment-excluded.txt with why"
    )


def test_every_exclusion_has_a_reason_and_is_still_needed() -> None:
    assert [n for n, reason in EXCLUDED_NAMES.items() if not reason] == []
    assert [n for n in EXCLUDED_NAMES if n not in USED] == []
    assert [n for n in EXCLUDED_NAMES if covered(n, TRACKED)] == []


def test_finds_a_name_neither_tracked_nor_excluded(tmp_path: Path) -> None:
    conventions = 'tasks.withType<Test>().configureEach {\n\tfor (name in listOf("TM1_HOME_DIR", "TESTCONTAINERS_")) {}\n}\n'
    names = tracked(conventions)
    sources = {"TM1_HOME_DIR": {"A.java"}, "TESTCONTAINERS_RYUK_DISABLED": {"A.java"},
               "TM1_SEED": {"B.java"}, "TM1_CAPTURE_PAYLOADS": {"C.java"}}
    assert untracked(sources, names, excluded("TM1_SEED: set on a container\n")) == [
        "TM1_CAPTURE_PAYLOADS (C.java)"
    ]
