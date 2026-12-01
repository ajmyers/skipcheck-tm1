# SPDX-License-Identifier: Apache-2.0

"""The features a request uses, derived from the request itself (#506), as the Java client's
``RequestFeatures``: its operation, the endpoint its first path segment names, and the properties
a write sets. Derived without I/O; a write's type comes from ``$metadata`` later."""

from __future__ import annotations

import re
from collections.abc import Iterable
from dataclasses import dataclass
from typing import TYPE_CHECKING, Any

if TYPE_CHECKING:
    from .version import Tm1Capabilities, Tm1SupportFact

_FIRST = re.compile(r"([A-Za-z_][A-Za-z0-9_]*)(\()?")


@dataclass(frozen=True)
class RequestFeatures:
    """A request's features: the endpoint IDs (the operation's, and the first segment's as each
    kind it could be: a guess of the wrong kind matches no fact), and for a write to a set, an
    entity or a singleton, its verb, target and the property paths its body sets."""

    endpoints: tuple[str, ...]
    verb: str | None = None
    target: str | None = None
    keyed: bool = False
    properties: tuple[str, ...] = ()

    @staticmethod
    def of(method: str, path: str, operation: str | None, body: Any) -> RequestFeatures:
        """The features of a request with this method, path (relative to the service root),
        operation endpoint ID and JSON body."""
        method = method.upper()
        endpoints: list[str] = [] if operation is None else [operation]
        end = _segment_end(path)
        first = _FIRST.match(path[:end])
        if first is None:
            return RequestFeatures(tuple(endpoints))
        name = first.group(1)
        parens = first.group(2) is not None
        alone = end == len(path) or path[end] == "?"
        # A read of the set, an entity, or one of TM1's options on them (!delta, $count): not a
        # navigation or a bound operation under them, which a read fact says nothing of
        option = not alone and path[end] == "/" and path[end + 1 : end + 2] in ("!", "$")
        if method == "GET" and (alone or option):
            endpoints += [f"EntitySet {name}", f"Singleton {name}"]
        if parens and method == "GET":
            endpoints.append(f"FunctionImport {name}")
        if method == "POST" and alone and not parens:
            endpoints.append(f"ActionImport {name}")
        verb = None if not alone else "Patch" if method == "PATCH" else "Create" if method == "POST" and not parens else None
        properties: list[str] = []
        if verb is not None and isinstance(body, dict):
            _walk(body, "", properties)
        if verb is None or not properties:
            return RequestFeatures(tuple(endpoints))
        return RequestFeatures(tuple(endpoints), verb, name, parens, tuple(properties))

    def could_match(self, facts: Iterable[Tm1SupportFact]) -> bool:
        """Whether any of these could be one of the facts' features, whatever the write's type: if
        not, nothing need be read to check the request."""
        facts = tuple(facts)
        return any(fact.feature in self.endpoints for fact in facts) or self.write_could_match(facts)

    def write_could_match(self, facts: Iterable[Tm1SupportFact]) -> bool:
        """Whether a property the write sets could be one of the facts' write features, whatever its
        type: only then is ``$metadata`` read, for the type."""
        if self.verb is None:
            return False
        for fact in facts:
            _, slash, rest = fact.feature.partition("/")
            if fact.feature.startswith(self.verb + " ") and slash and rest in self.properties:
                return True
        return False

    def features(self, capabilities: Tm1Capabilities | None) -> list[str]:
        """The features, the write's with its target's type: ``Create`` into an entity set, ``Patch``
        of one entity or a singleton. Without ``$metadata``, or for a target it doesn't type, the
        endpoints alone."""
        if self.verb is None or self.target is None or capabilities is None:
            return list(self.endpoints)
        type_name = capabilities._target_type(self.target, self.verb, self.keyed)
        if type_name is None:
            return list(self.endpoints)
        return [*self.endpoints, *(f"{self.verb} {type_name}/{p}" for p in self.properties)]


def operation_endpoint(operation: Any) -> str:
    """An operation's endpoint ID; one bound to a collection as ``Action Collection(T)/Op``."""
    binding = operation.binding_type
    if binding is not None and binding.startswith("Collection(") and binding.endswith(")"):
        kind = "Action" if operation.kind.name == "ACTION" else "Function"
        return f"{kind} Collection({_simple(binding[11:-1])})/{_simple(operation.name)}"
    return str(operation.endpoint())


def _walk(obj: dict[str, Any], prefix: str, out: list[str]) -> None:
    """Every property path an object sets, recursing into objects; not arrays, nor annotations."""
    for name, value in obj.items():
        if not isinstance(name, str) or "@" in name or "/" in name:
            continue
        out.append(prefix + name)
        if isinstance(value, dict):
            _walk(value, prefix + name + "/", out)


def _segment_end(path: str) -> int:
    """Where the first segment ends: at a slash or query outside parentheses and quotes."""
    depth = 0
    quoted = False
    for i, c in enumerate(path):
        if c == "'":
            quoted = not quoted
        elif not quoted and c == "(":
            depth += 1
        elif not quoted and c == ")":
            depth -= 1
        elif not quoted and depth == 0 and c in "/?":
            return i
    return len(path)


def _simple(qualified: str) -> str:
    return qualified.rpartition(".")[2]
