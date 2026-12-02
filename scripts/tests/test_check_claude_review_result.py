# SPDX-License-Identifier: Apache-2.0

"""The review workflow's check of why a Claude review failed: out of usage passes, anything else fails."""

from __future__ import annotations

import json
import subprocess
import sys
from pathlib import Path

SCRIPT = (
    Path(__file__).resolve().parents[2]
    / ".github"
    / "scripts"
    / "check_claude_review_result.py"
)


def run(*arguments: str) -> subprocess.CompletedProcess[str]:
    return subprocess.run(
        [sys.executable, str(SCRIPT), *arguments],
        capture_output=True,
        text=True,
        check=False,
    )


def transcript(tmp_path: Path, messages: list[dict[str, object]]) -> str:
    path = tmp_path / "execution.json"
    path.write_text(json.dumps(messages), encoding="utf-8")
    return str(path)


def test_a_review_stopped_by_a_usage_limit_passes(tmp_path: Path) -> None:
    messages: list[dict[str, object]] = [
        {
            "type": "result",
            "is_error": True,
            "result": "You've hit your usage limit. It resets at 5pm.",
        }
    ]
    result = run(transcript(tmp_path, messages))
    assert result.returncode == 0, result.stderr


def test_a_review_that_failed_for_another_reason_fails(tmp_path: Path) -> None:
    messages: list[dict[str, object]] = [
        {"type": "result", "is_error": True, "result": "Invalid OAuth token."}
    ]
    assert run(transcript(tmp_path, messages)).returncode == 1


def test_a_missing_transcript_fails_rather_than_hiding_a_broken_setup(
    tmp_path: Path,
) -> None:
    assert run(str(tmp_path / "nothing.json")).returncode == 1
    assert run().returncode == 1
