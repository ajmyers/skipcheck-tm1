#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0

"""Inspect a claude-code-action execution transcript after a failed step.

Exits 0 (emitting a GitHub Actions notice and optional step summary) when the
failure was caused by a Claude subscription usage limit or API rate/billing
limit so advisory PR reviews skip gracefully instead of failing red.

Exits 1 for all other failures (missing/unreadable transcript, auth/config
errors, crashes) so real workflow problems still surface.
"""

from __future__ import annotations

import json
import os
import re
import sys
from pathlib import Path
from typing import Any

USAGE_LIMIT_PATTERNS: tuple[tuple[str, re.Pattern[str]], ...] = (
    (
        "subscription usage limit",
        re.compile(
            r"\byou(?:'ve| have)\s+(?:hit|reached)\s+your\b.*?\blimit\b", re.IGNORECASE
        ),
    ),
    (
        "usage limit",
        re.compile(
            r"\b(?:usage|session|weekly|daily|5-hour|spend|spending|token|request)\s+limit\b"
            r".*?\b(?:reached|exceeded|hit)\b"
            r"|\b(?:reached|exceeded|hit)\b.*?"
            r"\b(?:usage|session|weekly|daily|5-hour|spend|spending|token|request)\s+limit\b",
            re.IGNORECASE,
        ),
    ),
    (
        "API rate limit",
        re.compile(
            r"\brate[_\s-]?limit(?:_error|\s+exceeded|\s+reached)?\b", re.IGNORECASE
        ),
    ),
    (
        "HTTP 429 rate limit",
        re.compile(
            r"\btoo many requests\b|\b(?:http|status(?:\s+code)?|error)\s*429\b",
            re.IGNORECASE,
        ),
    ),
    (
        "billing or quota limit",
        re.compile(
            r"\bcredit balance is too low\b|\bout of extra usage\b|\bquota\s+exceeded\b|\bexceeded\b.*?\bquota\b",
            re.IGNORECASE,
        ),
    ),
    ("API overloaded", re.compile(r"\boverloaded_error\b", re.IGNORECASE)),
)

LIMIT_ERROR_CODES = frozenset(
    {"rate_limit", "rate_limit_error", "billing_error", "overloaded_error"}
)
REJECTED_RATE_LIMIT_STATUSES = frozenset(
    {"rejected", "exceeded", "blocked", "rate_limited"}
)


def _extract_text(value: Any) -> list[str]:
    if isinstance(value, str):
        return [value]
    if isinstance(value, list):
        texts: list[str] = []
        for item in value:
            if isinstance(item, str):
                texts.append(item)
            elif isinstance(item, dict) and isinstance(item.get("text"), str):
                texts.append(item["text"])
        return texts
    return []


def _match_text(text: str) -> str | None:
    for label, pattern in USAGE_LIMIT_PATTERNS:
        if pattern.search(text):
            return label
    return None


def detect_usage_limit(messages: list[Any]) -> str | None:
    """Return a short reason string if the transcript shows a usage/rate limit."""
    has_result_message = any(
        isinstance(m, dict) and m.get("type") == "result" for m in messages
    )

    last_assistant_index = -1
    for idx, msg in enumerate(messages):
        if isinstance(msg, dict) and msg.get("type") == "assistant":
            last_assistant_index = idx

    for idx, msg in enumerate(messages):
        if not isinstance(msg, dict):
            continue

        msg_type = msg.get("type")

        if msg_type == "rate_limit_event":
            info = (
                msg.get("rate_limit_info")
                if isinstance(msg.get("rate_limit_info"), dict)
                else msg
            )
            status = str(info.get("status", "")).lower()
            if status in REJECTED_RATE_LIMIT_STATUSES:
                limit_type = info.get("rateLimitType") or info.get("rate_limit_type")
                return (
                    f"rate limit rejected ({limit_type})"
                    if limit_type
                    else "rate limit rejected"
                )

        error_code = msg.get("error")
        if isinstance(error_code, str):
            if error_code.lower() in LIMIT_ERROR_CODES:
                return f"Claude error '{error_code}'"
            matched = _match_text(error_code)
            if matched:
                return matched

        candidate_texts: list[str] = []

        if msg_type == "result":
            candidate_texts.extend(_extract_text(msg.get("errors")))
            if msg.get("is_error"):
                candidate_texts.extend(_extract_text(msg.get("result")))

        if msg_type == "assistant" and (
            error_code or (not has_result_message and idx == last_assistant_index)
        ):
            inner = msg.get("message")
            if isinstance(inner, dict):
                candidate_texts.extend(_extract_text(inner.get("content")))

        for text in candidate_texts:
            matched = _match_text(text)
            if matched:
                return matched

    return None


def main(argv: list[str]) -> int:
    if len(argv) != 2 or not argv[1].strip():
        print(
            "::error title=Claude Code Review failed::No execution transcript path was provided; cannot verify whether failure was a usage limit.",
            file=sys.stderr,
        )
        return 1

    path = Path(argv[1])
    if not path.is_file():
        print(
            f"::error title=Claude Code Review failed::Execution transcript not found at {path}; failing rather than masking a setup or auth error.",
            file=sys.stderr,
        )
        return 1

    try:
        data = json.loads(path.read_text(encoding="utf-8"))
    except (OSError, json.JSONDecodeError) as exc:
        print(
            f"::error title=Claude Code Review failed::Could not read execution transcript {path}: {exc}",
            file=sys.stderr,
        )
        return 1

    if not isinstance(data, list):
        print(
            f"::error title=Claude Code Review failed::Unexpected execution transcript format in {path}.",
            file=sys.stderr,
        )
        return 1

    reason = detect_usage_limit(data)
    if reason:
        message = f"Claude usage or rate limit reached ({reason}); skipping advisory PR review."
        print(f"::notice title=Claude Code Review skipped::{message}")
        summary_path = os.environ.get("GITHUB_STEP_SUMMARY")
        if summary_path:
            try:
                with open(summary_path, "a", encoding="utf-8") as fh:
                    fh.write(f"### Claude Code Review Skipped\n\n{message}\n")
            except OSError:
                pass
        return 0

    print(
        f"::error title=Claude Code Review failed::Claude Code Review failed without a usage or rate limit indicator in {path}.",
        file=sys.stderr,
    )
    return 1


if __name__ == "__main__":
    raise SystemExit(main(sys.argv))
