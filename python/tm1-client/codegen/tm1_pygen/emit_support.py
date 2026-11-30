# SPDX-License-Identifier: Apache-2.0

"""Emits ``skipcheck_tm1/_generated/support.py``: ``Tm1SupportFacts``, every fact of the spec's
``support`` section, as the Java client's generated ``Tm1SupportFacts``."""

from __future__ import annotations

from .spec import Spec

_STATUSES = ("UNSUPPORTED", "INERT", "IGNORED", "REJECTED", "CONDITIONAL", "PARTIAL")


def _version(text: str | None) -> str:
    return "None" if text is None else f"_V({text!r})"


def emit(spec: Spec) -> str:
    out = [
        '"""What each TM1 version does with a feature beyond what its ``$metadata`` says, generated from',
        "spec/tm1-api.json by tm1_pygen: don't edit. As the Java client's ``Tm1SupportFacts``.",
        '"""',
        "",
        "from __future__ import annotations",
        "",
        "from ..version import Tm1SupportFact, Tm1SupportStatus, Tm1Version",
        "",
        "_V = Tm1Version.parse",
        "",
        "",
        "class Tm1SupportFacts:",
        '    """Endpoints a version declares but answers with nothing, writes it drops or refuses: each',
        '    fact is checked against real servers (#494)."""',
        "",
        "    ALL: tuple[Tm1SupportFact, ...] = (",
    ]
    for f in spec.doc.get("support", []):
        status = f["status"].upper()
        if status not in _STATUSES:
            raise ValueError(f"{f['feature']}: unknown support status {f['status']}")
        observed = "".join(_version(v) + ", " for v in f["observed"])
        out.append(
            f"        Tm1SupportFact({f['feature']!r}, Tm1SupportStatus.{status}, {_version(f.get('from'))}, "
            f"{_version(f.get('before'))}, ({observed}), {f['reason']!r}, {f.get('replacement')!r}, "
            f"{f.get('condition')!r}),"
        )
    out.append("    )")
    out.append('    """Every fact, by feature, then range."""')
    out.append("")
    return "\n".join(out)
