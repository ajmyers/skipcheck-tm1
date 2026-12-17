# SPDX-License-Identifier: Apache-2.0

"""Versions and capabilities, as the Java client's ``io.skipcheck.tm1.client.version``:
:class:`Tm1Version`, :class:`Tm1Capability` (something a request needs the server to have),
:class:`Tm1Capabilities` (what a server's own ``$metadata`` has) and :class:`Tm1Dialect`
(how an address becomes a service root)."""

from __future__ import annotations

import enum
import functools
import re
import xml.etree.ElementTree as ET
from collections.abc import Iterable
from dataclasses import dataclass, field, replace
from typing import Any
from urllib.parse import urlsplit

from .errors import Tm1ProtocolError, Tm1UnsupportedOperationError
from .odata import ODataPath

__all__ = [
    "Tm1Capabilities",
    "Tm1Capability",
    "Tm1Departure",
    "Tm1Dialect",
    "Tm1SupportFact",
    "Tm1SupportMode",
    "Tm1SupportOutcome",
    "Tm1SupportStatus",
    "Tm1SupportWarning",
    "Tm1Version",
]

_FORMAT = re.compile(r"\d+(\.\d+)*\Z")


@functools.total_ordering
class Tm1Version:
    """A TM1 version, such as ``11.8.03500.6`` or schema ``11.8.35``: compared part by part,
    missing parts as 0 (``11.8`` == ``11.8.0``)."""

    __slots__ = ("_text", "_parts")

    def __init__(self, text: str, parts: tuple[int, ...]):
        self._text = text
        self._parts = parts

    @staticmethod
    def parse(text: str) -> Tm1Version:
        """Parses a version such as ``11.8.03500.6``. Surrounding whitespace is ignored; a
        ValueError if the text isn't dot-separated numbers."""
        trimmed = text.strip()
        if not _FORMAT.match(trimmed):
            raise ValueError(f"Not a TM1 version: {text!r} (expected numbers separated by dots, like 11.8.03500.6)")
        parts = []
        for part in trimmed.split("."):
            value = int(part)
            if value > 2**31 - 1:
                raise ValueError(f"Not a TM1 version: {text!r} (part {part!r} is too large)")
            parts.append(value)
        return Tm1Version(trimmed, tuple(parts))

    def _key(self) -> tuple[int, ...]:
        parts = list(self._parts)
        while parts and parts[-1] == 0:
            parts.pop()
        return tuple(parts)

    def is_at_least(self, other: Tm1Version | str) -> bool:
        """True if this version is the same as or newer than ``other``."""
        return self >= _version(other)

    def is_before(self, other: Tm1Version | str) -> bool:
        """True if this version is older than ``other``."""
        return self < _version(other)

    def __eq__(self, other: object) -> bool:
        return isinstance(other, Tm1Version) and self._key() == other._key()

    def __lt__(self, other: Tm1Version) -> bool:
        a, b = self._parts, other._parts
        n = max(len(a), len(b))
        return a + (0,) * (n - len(a)) < b + (0,) * (n - len(b))

    def __hash__(self) -> int:
        return hash(self._key())

    def __str__(self) -> str:
        return self._text

    def __repr__(self) -> str:
        return f"Tm1Version({self._text!r})"


def _version(v: Tm1Version | str) -> Tm1Version:
    return v if isinstance(v, Tm1Version) else Tm1Version.parse(v)


def _simple(qualified: str) -> str:
    return qualified[qualified.rfind(".") + 1 :]


class Tm1SupportStatus(enum.Enum):
    """What a TM1 version does with a feature that its ``$metadata`` can't say, as the Java
    client's ``Tm1SupportStatus``: one of :class:`Tm1SupportFact`'s statuses, or ``SUPPORTED`` for
    a feature no fact covers."""

    SUPPORTED = "SUPPORTED"
    """No fact covers it: as far as this client knows, the version does what the ``$metadata``
    says. Only :class:`Tm1Support` has it; a fact never does."""
    UNSUPPORTED = "UNSUPPORTED"
    """The version refuses it: the request fails."""
    INERT = "INERT"
    """The version answers, but with nothing: a read gives no rows, whatever there is."""
    IGNORED = "IGNORED"
    """The version accepts the write, and leaves the property as it was."""
    REJECTED = "REJECTED"
    """The version refuses the write: the whole request fails."""
    CONDITIONAL = "CONDITIONAL"
    """It depends on a server setting (``condition``): with it set, the feature is supported;
    without it, it's inert."""
    PARTIAL = "PARTIAL"
    """It depends on the arguments: some work, some fail (``reason``)."""


@dataclass(frozen=True)
class Tm1SupportFact:
    """What a range of TM1 versions does with a feature, beyond what their ``$metadata`` says: a
    declared endpoint that answers with nothing, a write a version drops or refuses; the Java
    client's ``Tm1SupportFact``. The generated ``Tm1SupportFacts.ALL`` holds every fact, from
    ``spec/tm1-api.json``'s ``support`` section, which is checked against real servers; every
    client has the same facts."""

    feature: str
    """A coverage-gate endpoint ID such as ``EntitySet Threads``, or a write, by verb, type and
    property path, such as ``Patch User/Enabled``."""
    status: Tm1SupportStatus
    """What the versions do with it."""
    from_: Tm1Version | None
    """The first version it holds for, or None for every earlier one (Java's ``from``)."""
    before: Tm1Version | None
    """The version it no longer holds from, or None for every later one."""
    observed: tuple[Tm1Version, ...]
    """The versions it was seen on: the range extrapolates from them."""
    reason: str
    """What TM1 does, in words."""
    replacement: str | None = None
    """The feature to use instead, or None."""
    condition: str | None = None
    """For ``CONDITIONAL``: the server setting it depends on, as a path in
    ``ActiveConfiguration``, such as ``Administration/LegacyTransactionLog``; otherwise None."""

    def __post_init__(self) -> None:
        if not isinstance(self.feature, str):
            raise TypeError("feature is required")
        if not isinstance(self.reason, str):
            raise TypeError("reason is required")
        if self.status is Tm1SupportStatus.SUPPORTED:
            raise ValueError(f"{self.feature}: a fact's status isn't SUPPORTED; a supported feature has no fact")
        object.__setattr__(self, "observed", tuple(self.observed))

    def applies_to(self, version: Tm1Version | str) -> bool:
        """Whether the fact holds for a version: it's in ``[from_, before)``."""
        v = _version(version)
        return (self.from_ is None or v.is_at_least(self.from_)) and (self.before is None or v.is_before(self.before))

    def observed_on(self, version: Tm1Version | str) -> bool:
        """Whether the fact was seen on this very version, compared as versions are (so
        ``11.8.3500.6`` is ``11.8.03500.6``), rather than extrapolated to it."""
        return _version(version) in self.observed


_NAME = r"[A-Za-z_][A-Za-z0-9_.]*"
_ENDPOINT = re.compile(rf"(EntitySet|Singleton|ActionImport|FunctionImport) ({_NAME})|(Action|Function|Navigation) ({_NAME}|Collection\({_NAME}\))/({_NAME})")
"""An endpoint ID: its kind, then a name, or a type and a name."""
_WRITE = re.compile(rf"(Create|Patch) {_NAME}(/{_NAME})+")
"""A write: its verb, a type, and a property path."""


def _require_feature(feature: str) -> str:
    if not isinstance(feature, str):
        raise TypeError("feature is required")
    if not _ENDPOINT.fullmatch(feature) and not _WRITE.fullmatch(feature):
        raise ValueError(
            f"Not a feature: '{feature}' (expected an endpoint ID such as 'EntitySet Threads' or 'Action Cube/Unload', or a write such as 'Patch User/Enabled')"
        )
    return feature


def _feature_capability(feature: str) -> Tm1Capability | None:
    """What a feature that's an endpoint needs the server's ``$metadata`` to define, qualified with
    TM1's ``tm1`` alias where it's a type's; None for a write, which only the facts say anything about."""
    match = _ENDPOINT.fullmatch(_require_feature(feature))
    if match is None:
        return None
    if match.group(1) is not None:
        name = match.group(2)
        if match.group(1) == "EntitySet":
            return Tm1Capability.entity_set(name)
        if match.group(1) == "Singleton":
            return Tm1Capability.singleton(name)
        return Tm1Capability.unbound_operation(name)
    # An operation bound to a collection is found on its element type
    type_name = "tm1." + re.sub(r"^Collection\((.*)\)$", r"\1", match.group(4))
    if match.group(3) == "Navigation":
        return Tm1Capability.property(type_name, match.group(5))
    return Tm1Capability.bound_operation(type_name, "tm1." + match.group(5))


@dataclass(frozen=True)
class Tm1Support:
    """What a TM1 server does with one feature: the answer to :meth:`Tm1Capabilities.status`, as
    the Java client's ``Tm1Support``. A feature is a coverage-gate endpoint ID, such as
    ``EntitySet Threads`` or ``Action Cube/Unload``, or a write, by verb, type and property path,
    such as ``Patch User/Enabled``."""

    feature: str
    """The feature."""
    status: Tm1SupportStatus
    """What the server does with it: ``SUPPORTED`` if nothing says otherwise."""
    fact: Tm1SupportFact | None
    """The fact the status comes from, or None if it comes from the server's ``$metadata`` or no
    fact covers the feature."""
    certified: bool
    """Whether the status was seen on this very version: the server's own ``$metadata`` says so,
    or the fact was observed on it. A status extrapolated from other versions isn't, nor is
    ``SUPPORTED`` for want of a fact."""

    def __post_init__(self) -> None:
        _require_feature(self.feature)
        if not isinstance(self.status, Tm1SupportStatus):
            raise TypeError("status is required")
        if self.fact is not None and (self.status is Tm1SupportStatus.SUPPORTED or self.fact.feature != self.feature):
            raise ValueError(f"A {self.status.value} answer for {self.feature} can't come from the fact for {self.fact.feature} ({self.fact.status.value})")

    @staticmethod
    def of(feature: str, product_version: Tm1Version | str | None, facts: Iterable[Tm1SupportFact]) -> Tm1Support:
        """What the facts say a version does with a feature, without its ``$metadata``: the status of
        the fact whose range holds the version, or ``SUPPORTED`` if none does. Certified if the fact
        was observed on that very version. With no version, no fact applies. ValueError for a
        feature that isn't an endpoint ID or a write, or for two facts for it that hold the version."""
        _require_feature(feature)
        facts = tuple(facts)
        if product_version is None:
            return Tm1Support(feature, Tm1SupportStatus.SUPPORTED, None, False)
        version = _version(product_version)
        applying = [f for f in facts if f.feature == feature and f.applies_to(version)]
        if len(applying) > 1:
            raise ValueError(f"Two facts for {feature} hold version {version}: {applying}")
        if not applying:
            return Tm1Support(feature, Tm1SupportStatus.SUPPORTED, None, False)
        fact = applying[0]
        return Tm1Support(feature, fact.status, fact, fact.observed_on(version))


class Tm1SupportOutcome(enum.Enum):
    """What a client does with a call to a feature, by its :class:`Tm1Support` and the
    :class:`Tm1SupportMode`, as the Java client's ``Tm1SupportOutcome``."""

    SEND = "SEND"
    """Sends the call, saying nothing."""
    WARN = "WARN"
    """Sends the call, and warns the caller with a :class:`Tm1SupportWarning`."""
    REFUSE = "REFUSE"
    """Refuses the call before sending it, with a :class:`~skipcheck_tm1.errors.Tm1UnsupportedOperationError`."""


class Tm1SupportMode(enum.Enum):
    """How strictly a client holds calls to what the connected TM1 version does, as the Java
    client's ``Tm1SupportMode``: a feature the server would refuse anyway is refused before
    sending, and one it would accept and then drop or answer with nothing is sent with a warning.

    What the server's own ``$metadata`` lacks (``UNSUPPORTED`` with no fact) is refused in every
    mode: the modes govern the support facts, which can be out of date, not ``$metadata``, which
    can't. ``PARTIAL`` depends on the call's arguments, so it's never held in any mode."""

    WARN = "WARN"
    """The default. A refusal the facts certify for this version is refused; one they only
    extrapolate to it is sent with a warning, as is a read that answers with nothing (``INERT``)
    and a write that's dropped (``IGNORED``)."""
    STRICT = "STRICT"
    """For tests and CI: every warning of ``WARN`` is a refusal instead, except a ``CONDITIONAL``
    feature whose setting couldn't be read, which is only ever a warning."""
    OFF = "OFF"
    """The escape hatch for facts that are out of date: every call is sent, and the facts aren't
    checked."""

    def outcome(self, support: Tm1Support, setting: bool | None) -> Tm1SupportOutcome:
        """What this mode does with a call to a feature. ``setting`` is, for a ``CONDITIONAL``
        feature, whether the setting it depends on is on, or None if it couldn't be read; it's
        ignored otherwise."""
        status = support.status
        # From $metadata, not the facts: the server doesn't declare it, whatever the mode
        if status is Tm1SupportStatus.UNSUPPORTED and support.fact is None:
            return Tm1SupportOutcome.REFUSE
        if self is Tm1SupportMode.OFF:
            return Tm1SupportOutcome.SEND
        if status in (Tm1SupportStatus.SUPPORTED, Tm1SupportStatus.PARTIAL):
            warned = Tm1SupportOutcome.SEND
        elif status in (Tm1SupportStatus.INERT, Tm1SupportStatus.IGNORED):
            warned = Tm1SupportOutcome.WARN
        elif status in (Tm1SupportStatus.UNSUPPORTED, Tm1SupportStatus.REJECTED):
            warned = Tm1SupportOutcome.REFUSE if support.certified else Tm1SupportOutcome.WARN
        else:
            # CONDITIONAL: on, it works; off, it answers with nothing, as INERT
            warned = Tm1SupportOutcome.SEND if setting is True else Tm1SupportOutcome.WARN
        unread = status is Tm1SupportStatus.CONDITIONAL and setting is None
        if self is Tm1SupportMode.STRICT and warned is Tm1SupportOutcome.WARN and not unread:
            return Tm1SupportOutcome.REFUSE
        return warned


_DOES = {
    Tm1SupportStatus.SUPPORTED: "is supported",
    Tm1SupportStatus.UNSUPPORTED: "is refused",
    Tm1SupportStatus.INERT: "answers with nothing",
    Tm1SupportStatus.IGNORED: "is accepted and dropped",
    Tm1SupportStatus.REJECTED: "fails the request",
    Tm1SupportStatus.PARTIAL: "depends on its arguments",
}


@dataclass(frozen=True)
class Tm1SupportWarning:
    """A call the connected TM1 version may not do what the caller expects with, sent anyway
    because :class:`Tm1SupportMode` says so, as the Java client's ``Tm1SupportWarning``: a read
    that answers with nothing, a write that's dropped, or a refusal the facts only extrapolate to
    this version."""

    feature: str
    """The feature, such as ``EntitySet Threads``."""
    status: Tm1SupportStatus
    """What the server does with it."""
    product_version: Tm1Version | None
    """The server's product version, or None if not known."""
    reason: str
    """What TM1 does, in words."""
    replacement: str | None = None
    """The feature to use instead, or None."""
    condition: str | None = None
    """For ``CONDITIONAL``: the server setting it depends on, as a path in ``ActiveConfiguration``;
    otherwise None."""
    certified: bool = False
    """Whether the status was seen on this very version, rather than extrapolated from others."""

    def __post_init__(self) -> None:
        if not isinstance(self.feature, str) or not isinstance(self.reason, str):
            raise TypeError("feature and reason are required")
        if not isinstance(self.status, Tm1SupportStatus):
            raise TypeError("status is required")

    @staticmethod
    def of(support: Tm1Support, product_version: Tm1Version | None) -> Tm1SupportWarning:
        """The warning for a support answer, with the fact's reason, replacement and condition."""
        fact = support.fact
        return Tm1SupportWarning(
            support.feature,
            support.status,
            product_version,
            fact.reason if fact is not None else "The server's $metadata doesn't declare it.",
            None if fact is None else fact.replacement,
            None if fact is None else fact.condition,
            support.certified,
        )

    def message(self) -> str:
        """The warning in words, such as ``EntitySet Threads answers with nothing on TM1 12.6.7: TM1
        12 lists running work as jobs. Use EntitySet Jobs instead.``"""
        if self.status is Tm1SupportStatus.CONDITIONAL:
            does = f"depends on the setting ActiveConfiguration/{self.condition}"
        else:
            does = _DOES[self.status]
        version = "(version unknown)" if self.product_version is None else str(self.product_version)
        message = f"{self.feature} {does} on TM1 {version}"
        if not self.certified:
            message += " (seen on other versions, not this one)"
        message += f": {self.reason}"
        if self.replacement is not None:
            message += f" Use {self.replacement} instead."
        return message

    def refusal(self) -> Tm1UnsupportedOperationError:
        """The refusal of a call to the feature, before sending it: ``missing`` is the feature."""
        return Tm1UnsupportedOperationError(self.message(), self.feature)


@dataclass(frozen=True)
class Tm1Departure:
    """A field of the generated model that departs from TM1's ``$metadata``: a property
    ``$metadata`` doesn't declare, one TM1 sends in another type than declared, or a date TM1
    sometimes garbles. The field carries it in its metadata (``Annotated``), so every departure
    can be found, and checked again on a new TM1 version; the Java client's ``@Tm1Departure``.

    Undeclared properties come from probing a running TM1 (``./gradlew probeTm1``); the others
    from ``spec/tm1-overlay.json``. Every client tags the same members."""

    class Kind(enum.Enum):
        """How a member departs from ``$metadata``."""

        UNDECLARED = "undeclared"
        """TM1 sends it, but ``$metadata`` doesn't declare it."""
        TYPE = "type"
        """TM1 sends it in another type than ``$metadata`` declares: it's read as JSON."""
        LENIENT_DATE = "lenient-date"
        """A date-time TM1 sometimes sends something else in: that reads as ``None``."""

    kind: Tm1Departure.Kind
    observed_in: tuple[str, ...] = ()
    """The TM1 schema versions it was seen on, such as ``11.8.35``; empty when it wasn't found
    by a probe."""
    note: str = ""
    """What TM1 does, in words."""


@dataclass(frozen=True)
class Tm1Capability:
    """Something a request needs the server's ``$metadata`` to define: an entity set, a
    singleton, an operation (bound to a type, or imported) or a property of a type."""

    class Kind(enum.Enum):
        """The kinds of element a request can need."""

        ENTITY_SET = "entity-set"
        SINGLETON = "singleton"
        BOUND_OPERATION = "bound-operation"
        UNBOUND_OPERATION = "unbound-operation"
        PROPERTY = "property"
        REFERENCE = "reference"

    kind: Tm1Capability.Kind
    type: str | None
    name: str
    added_in: str | None = None

    def __post_init__(self) -> None:
        if self.kind in (Tm1Capability.Kind.BOUND_OPERATION, Tm1Capability.Kind.PROPERTY) and self.type is None:
            raise ValueError(f"{self.kind.name} needs the type it belongs to")

    @staticmethod
    def entity_set(name: str) -> Tm1Capability:
        """An entity set, by its name, such as ``GitPlans``."""
        return Tm1Capability(Tm1Capability.Kind.ENTITY_SET, None, name)

    @staticmethod
    def singleton(name: str) -> Tm1Capability:
        """A singleton, by its name, such as ``ActiveSession``."""
        return Tm1Capability(Tm1Capability.Kind.SINGLETON, None, name)

    @staticmethod
    def bound_operation(binding_type: str, operation: str) -> Tm1Capability:
        """An action or function bound to a type, or to one of its base types: the qualified type,
        such as ``tm1.Cube``, and the qualified operation name, such as ``tm1.Reserve``."""
        return Tm1Capability(Tm1Capability.Kind.BOUND_OPERATION, binding_type, operation)

    @staticmethod
    def unbound_operation(name: str) -> Tm1Capability:
        """An action or function import, invoked from the service root, by the import's name, such
        as ``ExecuteMDX``."""
        return Tm1Capability(Tm1Capability.Kind.UNBOUND_OPERATION, None, name)

    @staticmethod
    def property(type: str, prop: str) -> Tm1Capability:
        """A structural or navigation property of a type, or of one of its base types: the qualified
        type, such as ``tm1.Cube``, and the property's name, such as ``Rules``."""
        return Tm1Capability(Tm1Capability.Kind.PROPERTY, type, prop)

    @staticmethod
    def reference(namespace: str) -> Tm1Capability:
        """A CSDL schema namespace defined or referenced by ``$metadata``, such as ``ibm.odata.mpu.v1``."""
        return Tm1Capability(Tm1Capability.Kind.REFERENCE, None, namespace)

    def since(self, schema_version: str) -> Tm1Capability:
        """A copy recording the schema version that added it: the version from ``Core.Revisions``,
        such as ``11.8.34``."""
        return replace(self, added_in=schema_version)

    def added_in_version(self) -> str | None:
        """The schema version that added it, or None if not known."""
        return self.added_in

    def describe(self) -> str:
        """How it reads in messages, with aliases and namespaces dropped: ``Cube.Reserve``, ``entity
        set GitPlans``."""
        k = Tm1Capability.Kind
        if self.kind is k.ENTITY_SET:
            return "entity set " + self.name
        if self.kind is k.SINGLETON:
            return "singleton " + self.name
        if self.kind is k.UNBOUND_OPERATION:
            return "operation " + self.name
        if self.kind is k.REFERENCE:
            return "reference " + self.name
        return f"{_simple(self.type or '')}.{_simple(self.name)}"

    def __eq__(self, other: object) -> bool:
        # Equal whatever version it was added in, as in Java (the record compares all four,
        # but tests compare capabilities made with and without since(); keep it strict)
        return isinstance(other, Tm1Capability) and (self.kind, self.type, self.name, self.added_in) == (other.kind, other.type, other.name, other.added_in)

    def __hash__(self) -> int:
        return hash((self.kind, self.type, self.name, self.added_in))


_EDM = "{http://docs.oasis-open.org/odata/ns/edm}"
_EDMX = "{http://docs.oasis-open.org/odata/ns/edmx}"


@dataclass
class _Type:
    name: str
    base: str | None
    members: set[str] = field(default_factory=set)


class _NoDoctype(ET.TreeBuilder):
    """Builds the document's tree, and refuses a DOCTYPE: that rules out external entities and
    entity expansion entirely, and TM1's ``$metadata`` has none."""

    def doctype(self, name: str, pubid: str | None, system: str | None) -> None:
        raise Tm1ProtocolError("TM1 sent $metadata with a DOCTYPE, which this client refuses to read")


class Tm1Capabilities:
    """What a server's ``$metadata`` defines, and its versions: what requests check before
    they're sent, as the Java client's ``Tm1Capabilities``."""

    def __init__(
        self,
        schema_version: str | None,
        product_version: Tm1Version | None,
        endpoints: frozenset[str],
        types: dict[str, _Type],
        bound: dict[str, set[str]],
        container: dict[str, set[str]],
        aliases: dict[str, str],
        parameters: dict[tuple[str | None, str], list[set[str]]] | None = None,
        references: frozenset[str] = frozenset(),
        facts: Iterable[Tm1SupportFact] = (),
        container_types: dict[tuple[str, str], str] | None = None,
    ):
        self._container_types = container_types or {}
        """Each entity set's and singleton's type, unqualified, by (kind, name): what a write to it
        sets the properties of (#506)."""
        self._facts = tuple(facts)
        """What TM1 versions do beyond their ``$metadata``, for :meth:`status`."""
        self._parameters = parameters or {}
        """Each operation's parameters, by (qualified binding type, name) or (None, import name),
        one set per overload, without the binding parameter."""
        self._schema_version = schema_version
        self._product_version = product_version
        self.endpoints = endpoints
        self._types = types
        self._bound = bound
        self._container = container
        self._aliases = aliases
        self._references = references

    @staticmethod
    def parse(metadata: bytes, product_version: Tm1Version | None = None, facts: Iterable[Tm1SupportFact] = ()) -> Tm1Capabilities:
        """Reads a ``$metadata`` document; its endpoints are made the way the spec's inventory
        is (``Endpoints`` in the Java client). Whatever stops it being read is a
        :class:`~skipcheck_tm1.errors.Tm1ProtocolError`, never the parser's own error, so a caller
        of a session has one error to catch for a server that answers ``$metadata`` with
        something else. That includes a document with an operation marked bound that has no
        binding parameter, which is refused whole, as the other clients refuse it, and one with a
        DOCTYPE, so that no entity is ever fetched or expanded. ``facts`` are what TM1 versions do
        beyond their ``$metadata``, for :meth:`status`: the session gives ``Tm1SupportFacts.ALL``."""
        try:
            return Tm1Capabilities._parse(metadata, product_version).with_facts(facts)
        except Tm1ProtocolError:
            raise
        except Exception as e:  # noqa: BLE001 (whatever it is, it's a document this client can't read)
            raise Tm1ProtocolError(f"TM1 sent $metadata that isn't valid CSDL: {e}") from e

    @staticmethod
    def _parse(metadata: bytes, product_version: Tm1Version | None) -> Tm1Capabilities:
        try:
            parser = ET.XMLParser(target=_NoDoctype())
            parser.feed(metadata)
            root = parser.close()
        except (ET.ParseError, LookupError, ValueError) as e:
            # Not only ParseError: the parser raises LookupError or ValueError for an encoding it doesn't know or can't read
            raise Tm1ProtocolError(f"TM1's $metadata isn't XML: {e}") from e
        endpoints: set[str] = set()
        types: dict[str, _Type] = {}
        bound: dict[str, set[str]] = {}
        parameters: dict[tuple[str | None, str], list[set[str]]] = {}
        imports: dict[str, str] = {}
        container: dict[str, set[str]] = {"EntitySet": set(), "Singleton": set(), "Import": set()}
        aliases: dict[str, str] = {}
        container_types: dict[tuple[str, str], str] = {}
        version = None
        schemas = list(root.iter(f"{_EDM}Schema"))
        if not schemas:
            raise Tm1ProtocolError("TM1 sent $metadata that isn't valid CSDL")
        for schema in schemas:
            if schema.get("Alias"):
                aliases[schema.get("Alias", "")] = schema.get("Namespace", "")

        def qualify(name: str) -> str:
            prefix, _, rest = name.rpartition(".")
            return f"{aliases.get(prefix, prefix)}.{rest}" if prefix else name

        for schema in schemas:
            ns = schema.get("Namespace", "")
            for annotation in schema.findall(f"{_EDM}Annotation"):
                if annotation.get("Term", "").endswith("SchemaVersion"):
                    text = annotation.get("String") or "".join(annotation.itertext()).strip()
                    version = text or version
            for kind in ("Action", "Function"):
                for op in schema.findall(f"{_EDM}{kind}"):
                    if op.get("IsBound") != "true":
                        # An unbound operation's parameters, by its qualified name, for its import
                        names = {p.get("Name", "") for p in op.findall(f"{_EDM}Parameter")}
                        parameters.setdefault((None, f"{ns}.{op.get('Name')}"), []).append(names)
                        continue
                    params = op.findall(f"{_EDM}Parameter")
                    if not params:
                        # Bound to nothing: not a document this client, or any of the others, reads
                        raise Tm1ProtocolError(f"TM1 sent $metadata that isn't valid CSDL: bound operation {op.get('Name')} has no binding parameter")
                    binding = params[0].get("Type", "")
                    collection = binding.startswith("Collection(")
                    inner = binding.removeprefix("Collection(").removesuffix(")")
                    simple = _simple(inner)
                    endpoints.add(f"{kind} {'Collection(' + simple + ')' if collection else simple}/{op.get('Name')}")
                    bound.setdefault(qualify(inner), set()).add(op.get("Name", ""))
                    if not collection:
                        parameters.setdefault((qualify(inner), op.get("Name", "")), []).append({p.get("Name", "") for p in params[1:]})
            for tag in ("EntityType", "ComplexType"):
                for t in schema.findall(f"{_EDM}{tag}"):
                    q = f"{ns}.{t.get('Name')}"
                    base = t.get("BaseType")
                    info = types.setdefault(q, _Type(q, qualify(base) if base else None))
                    for p in t.findall(f"{_EDM}Property"):
                        info.members.add(p.get("Name", ""))
                    for nav in t.findall(f"{_EDM}NavigationProperty"):
                        info.members.add(nav.get("Name", ""))
                        endpoints.add(f"Navigation {t.get('Name')}/{nav.get('Name')}")
            for c in schema.findall(f"{_EDM}EntityContainer"):
                for tag, kind in (
                    ("EntitySet", "EntitySet"),
                    ("Singleton", "Singleton"),
                    ("ActionImport", "ActionImport"),
                    ("FunctionImport", "FunctionImport"),
                ):
                    for item in c.findall(f"{_EDM}{tag}"):
                        endpoints.add(f"{kind} {item.get('Name')}")
                        container["Import" if "Import" in kind else kind].add(item.get("Name", ""))
                        typed = item.get("EntityType") or item.get("Type")
                        if typed and "Import" not in kind:
                            container_types[(kind, item.get("Name", ""))] = _simple(typed)
                        imported = item.get("Action") or item.get("Function")
                        if imported:
                            imports[item.get("Name", "")] = qualify(imported)
        # An import's parameters, under its own name, once every schema is read
        operation_parameters = {key: value for key, value in parameters.items() if key[0] is not None}
        for name, imported in imports.items():
            operation_parameters[(None, name)] = parameters.get((None, imported), [])
        references: set[str] = {s.get("Namespace", "") for s in schemas if s.get("Namespace")}
        for ref in root.iter(f"{_EDMX}Reference"):
            for inc in ref.findall(f"{_EDMX}Include"):
                if inc.get("Namespace"):
                    references.add(inc.get("Namespace", ""))
        return Tm1Capabilities(
            version,
            product_version,
            frozenset(endpoints),
            types,
            bound,
            container,
            aliases,
            operation_parameters,
            frozenset(references),
            (),
            container_types,
        )

    def with_product_version(self, product_version: Tm1Version | None) -> Tm1Capabilities:
        """A copy with the server's product version, which ``$metadata`` doesn't say, for messages
        and for which facts hold."""
        return Tm1Capabilities(
            self._schema_version,
            product_version,
            self.endpoints,
            self._types,
            self._bound,
            self._container,
            self._aliases,
            self._parameters,
            self._references,
            self._facts,
            self._container_types,
        )

    def with_facts(self, facts: Iterable[Tm1SupportFact]) -> Tm1Capabilities:
        """A copy that knows what TM1 versions do beyond their ``$metadata``, for :meth:`status`."""
        return Tm1Capabilities(
            self._schema_version,
            self._product_version,
            self.endpoints,
            self._types,
            self._bound,
            self._container,
            self._aliases,
            self._parameters,
            self._references,
            facts,
            self._container_types,
        )

    def _target_type(self, target: str, verb: str, keyed: bool) -> str | None:
        """The type a write sets the properties of: ``Create`` into an entity set, ``Patch`` of one
        of its entities (``keyed``) or of a singleton; None for anything else."""
        if (verb == "Create") != keyed and ("EntitySet", target) in self._container_types:
            return self._container_types[("EntitySet", target)]
        if verb == "Patch" and not keyed:
            return self._container_types.get(("Singleton", target))
        return None

    @property
    def facts(self) -> tuple[Tm1SupportFact, ...]:
        """What TM1 versions do beyond their ``$metadata``, as given; possibly empty."""
        return self._facts

    def status(self, feature: str) -> Tm1Support:
        """What the server does with a feature. Its ``$metadata`` comes first: an endpoint it doesn't
        define is ``UNSUPPORTED``, and certified. Otherwise the facts for its product version say, as
        :meth:`Tm1Support.of`: a write is checked against the facts only. Nothing is sent: a
        ``CONDITIONAL`` feature is answered as that, whatever the server's setting. ValueError for a
        feature that isn't an endpoint ID or a write."""
        needed = _feature_capability(feature)
        if needed is not None and not self.supports(needed):
            return Tm1Support(feature, Tm1SupportStatus.UNSUPPORTED, None, True)
        return Tm1Support.of(feature, self._product_version, self._facts)

    @property
    def schema_version(self) -> str | None:
        """The REST API schema version the server reports in ``Core.SchemaVersion``, such as
        ``11.8.35``, or None if it reports none. Not the product version: a different number."""
        return self._schema_version

    @property
    def product_version(self) -> Tm1Version | None:
        """The server's product version, such as ``11.8.03500.6``, or None if not known."""
        return self._product_version

    def _qualify(self, name: str) -> str:
        prefix, _, rest = name.rpartition(".")
        return f"{self._aliases.get(prefix, prefix)}.{rest}" if prefix else name

    def _hierarchy(self, type_name: str) -> list[_Type]:
        out = []
        current = self._types.get(self._qualify(type_name))
        while current is not None:
            out.append(current)
            current = self._types.get(current.base) if current.base else None
        return out

    def supports(self, capability: Tm1Capability | str) -> bool:
        """Whether the server defines it: a capability, or an endpoint ID of the spec."""
        if isinstance(capability, str):
            return capability in self.endpoints
        k = Tm1Capability.Kind
        if capability.kind is k.ENTITY_SET:
            return capability.name in self._container["EntitySet"]
        if capability.kind is k.SINGLETON:
            return capability.name in self._container["Singleton"]
        if capability.kind is k.UNBOUND_OPERATION:
            return capability.name in self._container["Import"]
        if capability.kind is k.REFERENCE:
            return capability.name in self._references
        assert capability.type is not None
        if capability.kind is k.BOUND_OPERATION:
            name = _simple(capability.name)
            return any(name in self._bound.get(t.name, set()) for t in self._hierarchy(capability.type))
        return any(capability.name in t.members for t in self._hierarchy(capability.type))

    def check(self, capability: Tm1Capability, server: str) -> Tm1UnsupportedOperationError | None:
        """None if the server has it; otherwise the error saying what's missing, as Java's."""
        if self.supports(capability):
            return None
        missing = capability.describe()
        message = f"{missing} isn't defined by the TM1 server at {server}"
        added = capability.added_in_version()
        if added:
            message += f": it was added in schema {added}, and "
        else:
            message += " ("
        message += f"the server reports schema {self._schema_version}" if self._schema_version else "the server reports no schema version"
        if self._product_version is not None:
            message += f", product version {self._product_version}"
        if not added:
            message += ")"
        return Tm1UnsupportedOperationError(message, missing)

    def supports_parameter(self, operation: Tm1Capability, parameter: str) -> bool:
        """Whether the server's definition of an operation has ``parameter``. For a bound operation,
        any operation of that name bound to the type or one of its base types counts; for an
        operation import, the operation it imports. ValueError for a capability that isn't an
        operation."""
        k = Tm1Capability.Kind
        if operation.kind is k.BOUND_OPERATION:
            assert operation.type is not None
            name = _simple(operation.name)
            defined = [p for t in self._hierarchy(operation.type) for p in self._parameters.get((t.name, name), [])]
        elif operation.kind is k.UNBOUND_OPERATION:
            defined = self._parameters.get((None, operation.name), [])
        else:
            raise ValueError(f"{operation.describe()} isn't an operation")
        return any(parameter in names for names in defined)

    def check_parameter(self, operation: Tm1Capability, parameter: str, server: str) -> Tm1UnsupportedOperationError | None:
        """None if the server's definition of the operation has the parameter; otherwise the error
        saying what's missing and which schema version the server reports, as Java's."""
        if self.supports_parameter(operation, parameter):
            return None
        missing = f"parameter {parameter} of {operation.describe()}"
        message = f"{missing} isn't defined by the TM1 server at {server} ("
        message += f"the server reports schema {self._schema_version}" if self._schema_version else "the server reports no schema version"
        if self._product_version is not None:
            message += f", product version {self._product_version}"
        return Tm1UnsupportedOperationError(message + ")", missing)

    def __repr__(self) -> str:
        return f"Tm1Capabilities[schema {self._schema_version or 'unknown'}, product {self._product_version or 'unknown'}]"


_UNSET: Any = object()
_INSTANCE_SEGMENT = re.compile(r"[A-Za-z0-9._~-]+\Z")
_DATABASE_ROOT_SUFFIX = re.compile(r"/api/v1/Databases\([^/]+\)\Z")
_PERCENT_HEX = re.compile(r"%[0-9a-fA-F]{2}")


class Tm1Dialect:
    """How a server's address becomes its REST API's service root and how a session is closed:
    ``V11`` for TM1 11 (``http://tm1:8010`` → ``http://tm1:8010/api/v1/``), and :meth:`v12`
    for TM1 12 (Planning Analytics Engine)."""

    V11: Tm1Dialect

    def __init__(
        self,
        name: str,
        service_root: Any,
        close_url: Any = None,
        auth_session_url: Any = None,
        *,
        session_cookie_name: str = "TM1SessionId",
        checks_metadata: bool = True,
        _key: tuple[str, ...] | None = None,
        _detail: str | None = None,
    ):
        self._name = name
        self._service_root = service_root
        self._close_url = close_url or _default_close_url
        self._auth_session_url = auth_session_url or _default_auth_session_url
        self._session_cookie_name = session_cookie_name
        self._checks_metadata = checks_metadata
        self._key = _key
        self._detail = _detail

    @classmethod
    def v12(cls, instance_or_database: str, database: str = _UNSET) -> Tm1Dialect:
        """TM1 12 (Planning Analytics Engine) for a database in the default ``tm1`` instance
        (``Tm1Dialect.v12("sales")``) or a named instance (``Tm1Dialect.v12("prod", "sales")``)."""
        if database is _UNSET:
            instance, db = "tm1", instance_or_database
        else:
            instance, db = instance_or_database, database
        if not isinstance(instance, str) or not instance.strip():
            raise ValueError("instance must not be blank")
        if instance in (".", "..") or not _INSTANCE_SEGMENT.match(instance):
            raise ValueError(f"A TM1 12 instance name must be a single URL path segment: {instance}")
        if not isinstance(db, str) or not db.strip():
            raise ValueError("database must not be blank")
        instance_path = f"/{instance}/api/v1"
        database_segment = f"/{ODataPath.of('Databases').key(db)}"
        full_suffix = instance_path + database_segment

        def resolve_root(address: str) -> str:
            parts = _parse_http_url(
                address,
                f"A TM1 12 address is the gateway's scheme, host and HTTP port, such as http://tm1:4444: {address}",
            )
            path = parts.path.rstrip("/")
            normalized_path = _PERCENT_HEX.sub(lambda m: m.group(0).upper(), path)
            if normalized_path.endswith(full_suffix):
                path = path[: len(path) - len(full_suffix)] + full_suffix
            elif _DATABASE_ROOT_SUFFIX.search(path):
                raise ValueError(f"The address already names another TM1 12 database: {address}")
            elif path.endswith(instance_path):
                path += database_segment
            else:
                path += full_suffix
            return f"{parts.scheme}://{parts.netloc}{path}/"

        return cls("TM1 12", resolve_root, _v12_close_url, _v12_auth_session_url, _key=("v12", instance, db), _detail=f"{instance}/{db}")

    @classmethod
    def salty_db(cls, database: str | None = None) -> Tm1Dialect:
        """SalTyDB (default database at ``http(s)://host:port/api/v1/`` or a named database at
        ``http(s)://host:port/<database>/api/v1/``). Uses the ``SalTyDBSessionToken`` session
        cookie and skips pre-flight ``$metadata`` and TM1 support-fact checks."""
        if database is not None:
            if not isinstance(database, str) or not database.strip():
                raise ValueError("database must not be blank")
            if database in (".", "..") or not _INSTANCE_SEGMENT.match(database):
                raise ValueError(f"A SalTyDB database name must be a single URL path segment: {database}")
            database_suffix: str | None = f"/{database}/api/v1"
        else:
            database_suffix = None

        def resolve_root(address: str) -> str:
            parts = _parse_http_url(
                address,
                f"A SalTyDB address is the server's scheme, host and HTTP port, such as http://saltydb:8080: {address}",
            )
            path = parts.path.rstrip("/")
            if database_suffix is None:
                if not path.endswith("/api/v1"):
                    path += "/api/v1"
            elif path.endswith(database_suffix):
                pass
            elif path.endswith("/api/v1"):
                raise ValueError(f"The address already names another SalTyDB API root: {address}")
            else:
                path += database_suffix
            return f"{parts.scheme}://{parts.netloc}{path}/"

        key = ("saltydb",) if database is None else ("saltydb", database)
        return cls(
            "SalTyDB",
            resolve_root,
            session_cookie_name="SalTyDBSessionToken",
            checks_metadata=False,
            _key=key,
            _detail=database,
        )

    @property
    def name(self) -> str:
        """The deployment kind, for logs and messages, such as ``TM1 11`` or ``TM1 12``."""
        return self._name

    def service_root(self, address: str) -> str:
        """The REST API's service root for a server's address, ending in ``/``. ``address`` is where
        the server is, such as ``http://tm1:8010``; a full service root is accepted too. A
        ValueError if it isn't an address."""
        return self._service_root(address)

    def close_url(self, service_root: str) -> str:
        """The full URL a session posts to in order to close itself on TM1. TM1 11 closes at
        ``<service_root>ActiveSession/tm1.Close``; TM1 12 closes at the instance level
        ``/<instance>/api/v1/ActiveSession/tm1s.Close``."""
        return self._close_url(service_root)

    def auth_session_url(self, service_root: str) -> str | None:
        """The URL a session posts to in order to log in with application (service-to-service)
        credentials, or None if this deployment doesn't have one. TM1 12 uses
        ``/<instance>/auth/v1/session``."""
        return self._auth_session_url(service_root)

    @property
    def session_cookie_name(self) -> str:
        """The HTTP cookie name that carries the session token: ``TM1SessionId`` for TM1 11 and
        TM1 12, ``SalTyDBSessionToken`` for SalTyDB."""
        return self._session_cookie_name

    @property
    def checks_metadata(self) -> bool:
        """Whether sessions check requests against the server's ``$metadata`` and TM1 support
        facts before sending. True for TM1 11 and TM1 12; False for SalTyDB."""
        return self._checks_metadata

    def __eq__(self, other: object) -> bool:
        if not isinstance(other, Tm1Dialect):
            return NotImplemented
        if self._key is not None or other._key is not None:
            return self._key == other._key
        return self is other

    def __hash__(self) -> int:
        return hash(self._key) if self._key is not None else object.__hash__(self)

    def __repr__(self) -> str:
        if self._detail is not None:
            return f"Tm1Dialect[{self._name}, {self._detail}]"
        return f"Tm1Dialect[{self._name}]"


def _parse_absolute_url(raw: str, message: str) -> Any:
    trimmed = raw.strip()
    if not trimmed or "?" in trimmed or "#" in trimmed or any(ord(c) <= 32 for c in trimmed):
        raise ValueError(message)
    parts = urlsplit(trimmed)
    if not parts.scheme or not parts.hostname:
        raise ValueError(message)
    try:
        _ = parts.port
    except ValueError as e:
        raise ValueError(message) from e
    return parts


def _parse_http_url(raw: str, message: str) -> Any:
    parts = _parse_absolute_url(raw, message)
    if parts.scheme.lower() not in ("http", "https"):
        raise ValueError(message)
    return parts


def _default_close_url(service_root: str) -> str:
    parts = _parse_absolute_url(service_root, f"Not a service root: {service_root}")
    path = parts.path.rstrip("/")
    return f"{parts.scheme}://{parts.netloc}{path}/ActiveSession/tm1.Close"


def _default_auth_session_url(service_root: str) -> str | None:
    if not isinstance(service_root, str):
        raise TypeError("service_root is required")
    _parse_absolute_url(service_root, f"Not a service root: {service_root}")
    return None


def _v12_instance_root(service_root: str) -> tuple[str, str]:
    parts = _parse_http_url(service_root, f"Not a TM1 12 service root: {service_root}")
    path = parts.path.rstrip("/")
    last_slash = path.rfind("/")
    if last_slash <= 0:
        raise ValueError(f"A TM1 12 database service root must include its instance API path: {service_root}")
    instance_root = path[:last_slash]
    last_segment = path[last_slash + 1 :]
    if not instance_root.endswith("/api/v1") or not last_segment.startswith("Databases(") or not last_segment.endswith(")"):
        raise ValueError(f"A TM1 12 database service root must end with /<instance>/api/v1/Databases('<db>')/: {service_root}")
    instance_prefix = instance_root[: -len("/api/v1")]
    prefix_slash = instance_prefix.rfind("/")
    instance_segment = "" if prefix_slash < 0 else instance_prefix[prefix_slash + 1 :]
    if not instance_segment or instance_segment in (".", "..") or not _INSTANCE_SEGMENT.match(instance_segment):
        raise ValueError(f"A TM1 12 database service root must include a valid instance segment before /api/v1: {service_root}")
    return f"{parts.scheme}://{parts.netloc}", instance_root


def _v12_close_url(service_root: str) -> str:
    origin, instance_root = _v12_instance_root(service_root)
    return f"{origin}{instance_root}/ActiveSession/tm1s.Close"


def _v12_auth_session_url(service_root: str) -> str:
    origin, instance_root = _v12_instance_root(service_root)
    prefix = instance_root[: -len("/api/v1")]
    return f"{origin}{prefix}/auth/v1/session"


def _v11(address: str) -> str:
    parts = urlsplit(address.strip())
    if not parts.scheme or not parts.netloc or parts.query or parts.fragment:
        raise ValueError(f"A TM1 11 address is the server's scheme, host and HTTP port, such as http://tm1:8010: {address}")
    path = parts.path.rstrip("/")
    if not path.endswith("/api/v1"):
        path += "/api/v1"
    return f"{parts.scheme}://{parts.netloc}{path}/"


Tm1Dialect.V11 = Tm1Dialect("TM1 11", _v11)
