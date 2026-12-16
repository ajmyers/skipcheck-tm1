# SPDX-License-Identifier: Apache-2.0

"""The session: one logged-in connection to a TM1 server, and views of it.

Like the Java client's ``Tm1Session``. It logs in lazily with ``GET ActiveSession`` and the
authenticator's header, then sends only the ``TM1SessionId`` cookie; when TM1 answers 401
(the session expired or was closed) it logs in again once and resends. ``close()`` ends the
session on the server (``ActiveSession/tm1.Close``).

A *view* shares the login and connections, and changes how requests are sent:

* :meth:`AsyncTm1Session.with_sandbox`: in a sandbox (``!sandbox``);
* :meth:`AsyncTm1Session.with_change_set`: recorded in a change set (``!ChangeSet``), so
  ``UndoChangeSet`` can revert them;
* :meth:`AsyncTm1Session.with_async`: as OData async requests (``Prefer: respond-async``),
  polled until done, so a long process never holds a request open;
* :meth:`AsyncTm1Session.batch`: queued, and sent together as JSON ``$batch``.

Views are derived rather than set, so one caller's sandbox can't leak into another's requests.

This module is the source of truth for both flavors: the sync ``Tm1Session`` is generated
from it (``tm1_pygen.unasync``).
"""

from __future__ import annotations

import contextlib
import inspect
import json
import logging
import os
import ssl
import threading
import time
from collections.abc import AsyncIterator, Callable, Iterator
from dataclasses import replace
from datetime import timedelta
from typing import TYPE_CHECKING, Any

import httpx2

from .. import _protocol as p
from .._compat import AsyncIO as runtime
from .._compat import Expired
from .._features import RequestFeatures, operation_endpoint
from .._generated.support import Tm1SupportFacts
from .._views import CAPABILITIES, Queue, as_call, async_wait_seconds, capability_of, poll_interval, settle
from ..auth import Authenticator, basic
from ..base import to_odata
from ..errors import (
    ODataError,
    Tm1ApiError,
    Tm1ErrorClassifier,
    Tm1ErrorKind,
    Tm1ProtocolError,
    Tm1SessionClosedError,
    Tm1TransportError,
    api_error,
)
from ..identity import check_impersonated
from ..odata import ODataPath, ODataQuery
from ..operation import Tm1Operation
from ..request import Tm1Request
from ..timeouts import Tm1Timeouts
from ..version import (
    Tm1Capabilities,
    Tm1Dialect,
    Tm1Support,
    Tm1SupportMode,
    Tm1SupportOutcome,
    Tm1SupportStatus,
    Tm1SupportWarning,
    Tm1Version,
)

if TYPE_CHECKING:
    # For the checker only: a builder's methods return the builder they're called on
    from typing import Self

__all__ = ["AsyncTm1Session", "AsyncTm1SessionBatch", "AsyncTm1SessionBuilder"]

log = logging.getLogger("skipcheck_tm1")


_IDEMPOTENT = ("GET", "PUT", "DELETE", "HEAD")


def _check_session_context(session_context: str | None) -> str | None:
    if session_context is not None and len(session_context) > 250:
        raise ValueError(f"TM1 keeps at most 250 characters of session context, got {len(session_context)}")
    return session_context


def _ssl_context(verify: bool | str | ssl.SSLContext) -> bool | ssl.SSLContext:
    """What httpx2 is given for ``verify``: a CA bundle's path (a file, or a directory as
    OpenSSL's ``capath``) as a context that trusts only it, which httpx2 deprecates taking as a
    string; anything else as it is."""
    if not isinstance(verify, str):
        return verify
    return ssl.create_default_context(capath=verify) if os.path.isdir(verify) else ssl.create_default_context(cafile=verify)


def _refusal(error: BaseException) -> bool:
    """A login TM1 refused (wrong credentials, an unknown or disabled user, impersonation not
    allowed), as opposed to one that failed for another reason, such as TM1 being unreachable."""
    return isinstance(error, Tm1ApiError) and error.status in (400, 401, 403)


def _transport(error: BaseException, method: str, url: str, *, idempotent: bool | None = None) -> Tm1TransportError:
    """A failure to send or to get a whole answer, by phase: before sending (couldn't connect,
    TLS, no connection free) or after (a timeout, a dropped connection)."""
    phase = (
        Tm1TransportError.Phase.CONNECT
        if isinstance(error, (httpx2.ConnectError, httpx2.ConnectTimeout, httpx2.PoolTimeout, httpx2.UnsupportedProtocol))
        else Tm1TransportError.Phase.RESPONSE
    )
    retryable = method.upper() in _IDEMPOTENT if idempotent is None else idempotent
    return Tm1TransportError(phase, retryable, method, url, error)


def _resolve_application_user(authenticator: Authenticator) -> str | None:
    app_user: Any = getattr(authenticator, "application_user", None)
    resolved = app_user() if callable(app_user) else app_user
    if resolved is None:
        return None
    if not isinstance(resolved, str):
        if inspect.iscoroutine(resolved):
            resolved.close()
        raise TypeError("application_user must return a string or None")
    if not resolved.strip():
        raise ValueError("application user must not be blank")
    if any(ord(c) < 0x20 or 0x7F <= ord(c) <= 0x9F for c in resolved):
        raise ValueError("application user must not contain control characters")
    return resolved


def _is_on(value: Any) -> bool:
    """Whether a setting's value means on: not unset, null, false, 0 or empty."""
    if value is None or isinstance(value, bool):
        return bool(value)
    if isinstance(value, (int, float)):
        return value != 0
    return not isinstance(value, str) or value != ""


class _AsyncConnection:
    """The login, cookie and HTTP connections every view of a session shares, as the Java
    client's ``Connection``.

    * One login at a time, shared: concurrent first requests wait for it.
    * A 401 on a request means the session expired or was killed: it logs in again, once for
      every request that saw the same expiry, sending the cookie TM1 set with the 401 (TM1
      opened a session along with it, so that one is logged in rather than another opened),
      and the request is replayed once, POSTs included (TM1 refuses a request on a dead session
      before running it). A 401 on the replay is final.
    * A login TM1 refused (400, 401, 403) is remembered for ``timeouts.refused_login``, so
      requests meanwhile fail at once with the same error: each login attempt leaves a session
      behind on TM1, and retrying a refusal at once would pile them up. Any other failure is
      forgotten, so the next request tries again.
    * After :meth:`close`, it sends nothing more.
    """

    def __init__(
        self,
        base_url: str,
        dialect: Tm1Dialect,
        authenticator: Authenticator,
        session_context: str | None,
        impersonate: str | None,
        timeouts: Tm1Timeouts,
        classifier: Tm1ErrorClassifier,
        http: httpx2.AsyncClient,
        owns_http: bool,
        check_capabilities: bool,
        clock: Callable[[], float],
    ):
        self.base_url = base_url if base_url.endswith("/") else base_url + "/"
        self.close_url = dialect.close_url(self.base_url)
        self.auth_session_url = dialect.auth_session_url(self.base_url)
        self.cookie_name = dialect.session_cookie_name
        self.checks_metadata = dialect.checks_metadata
        self.authenticator = authenticator
        self.application_user: str | None = _resolve_application_user(authenticator)
        self.session_context = session_context
        self.impersonate = impersonate
        if self.application_user is not None:
            if self.impersonate is not None:
                raise ValueError(
                    "TM1 12 application authentication doesn't support TM1-Impersonate (TM1 ignores the header): "
                    "pass the user to auth.application(client_id, client_secret, user) instead"
                )
            if self.auth_session_url is None:
                raise ValueError("TM1 application authentication requires a TM1 12 dialect (Tm1Dialect.v12)")
        self.timeouts = timeouts
        self.classifier = classifier
        self.http = http
        self.owns_http = owns_http
        self.check_capabilities = check_capabilities and dialect.checks_metadata
        self.clock = clock
        self.cookie: str | None = None
        self.session_id: int | None = None
        self.generation = 0
        self.refused: tuple[BaseException, float] | None = None
        self.closed = False
        self.lock = runtime.Lock()
        self.version: Tm1Version | None = None
        self.version_for = -1
        self.running = 0
        """Requests running now: see :meth:`busy`."""
        self._counting = threading.Lock()
        self._logged_ignored_async_wait = False
        self._logged_features: set[str] = set()
        """The features whose warning was logged: once per feature per session."""
        self._logged_uncertified = False
        self._settings: dict[str, bool | None] = {}
        """Each server setting a conditional feature depends on, read once per session: on, off,
        or None if it couldn't be read."""
        self._settings_lock = runtime.Lock()

    def note_ignored_async_wait(self, wait: int, applied: str | None) -> None:
        """Logs once per connection when TM1 answers 202 without applying ``wait=``."""
        with self._counting:
            if self._logged_ignored_async_wait:
                return
            self._logged_ignored_async_wait = True
        log.debug(
            "TM1 at %s did not apply Prefer wait=%ss (Preference-Applied: %s); continuing with async polling",
            self.base_url,
            wait,
            applied if applied else "<absent>",
        )

    @contextlib.contextmanager
    def busy(self) -> Iterator[None]:
        """Counts a request as running until the block ends: answered in full, failed or cancelled.
        The pool reads the count, so as not to close a session under a request. The lock is for
        the sync flavor, whose requests run on the caller's threads."""
        with self._counting:
            self.running += 1
        try:
            yield
        finally:
            with self._counting:
                self.running -= 1

    def url(self, relative: str) -> str:
        return str(httpx2.URL(self.base_url).join(relative))

    def check(self, method: str, url: str, reply: p.Reply) -> p.Reply:
        """The reply, or the error for a refusal, classified by this session's classifier."""
        return p.check(method, url, reply, self.classifier)

    def _timeout(self, seconds: float | None) -> httpx2.Timeout:
        return httpx2.Timeout(self.timeouts.request if seconds is None else seconds, connect=self.timeouts.connect)

    def _require_open(self) -> None:
        if self.closed:
            raise Tm1SessionClosedError(self.base_url)

    def _refused_recently(self) -> bool:
        refused = self.refused
        return refused is not None and self.clock() - refused[1] < self.timeouts.refused_login

    async def logged_in(self, expired: str | None = None, seed: str | None = None) -> str:
        """The session's cookie, logging in first if there's none (or only ``expired``)."""
        self._require_open()
        cookie = self.cookie
        if cookie is not None and cookie != expired:
            return cookie
        if self._refused_recently():
            assert self.refused is not None
            raise self.refused[0]
        # Shielded: a caller giving up doesn't abandon a login TM1 may already have made, so
        # close() can still end it
        return await runtime.shield(self._login_locked(expired, seed))

    async def _login_locked(self, expired: str | None, seed: str | None) -> str:
        async with self.lock:
            self._require_open()
            if self.cookie is not None and self.cookie != expired:
                return self.cookie
            if self._refused_recently():
                assert self.refused is not None
                raise self.refused[0]
            self.refused = None
            reason = "initial" if expired is None else "relogin"
            try:
                cookie, session_id = await self._login(seed)
            except Exception as e:
                if _refusal(e) and self.timeouts.refused_login > 0:
                    self.refused = (e, self.clock())
                    log.warning(
                        "TM1 at %s refused the login as %s%s; not trying again for %ss",
                        self.base_url,
                        self.authenticator.describe(),
                        "" if self.impersonate is None else " impersonating a user",
                        self.timeouts.refused_login,
                    )
                raise
            self.cookie, self.session_id = cookie, session_id
            self.generation += 1
            log.info("Logged in to TM1 at %s as %s (session %s, %s)", self.base_url, self.authenticator.describe(), session_id, reason)
            return cookie

    async def _login(self, seed: str | None) -> tuple[str, int]:
        if self.application_user is not None:
            return await self._login_application()
        url = self.base_url + p.LOGIN
        authorization = await self._credentials("GET", url)
        extra = {"Authorization": authorization}
        if self.impersonate is not None:
            # At login only: TM1 decides the identity then and ignores the header afterwards
            extra[p.IMPERSONATE] = self.impersonate
        if seed is not None:
            # Log in the session TM1 opened for a 401, rather than opening another
            extra["Cookie"] = f"{self.cookie_name}={seed}"
        try:
            # As UTF-8, which is how TM1 reads the user to impersonate and the session's label
            headers = httpx2.Headers(p.headers(self.session_context, p.JSON, extra), encoding=p.HEADER_ENCODING)
            response = await self.http.get(url, headers=headers, timeout=self._timeout(self.timeouts.login))
        except httpx2.HTTPError as e:
            raise _transport(e, "GET", url) from e
        self.http.cookies.clear()
        status = response.status_code
        if status == 401:
            # TM1 answers a disabled impersonated user exactly like wrong credentials
            why = (
                ODataError.parse(response.content)
                if self.impersonate is None
                else ODataError("", f"The credentials were refused, or the user being impersonated ({self.impersonate}) is disabled")
            )
            raise Tm1ApiError.of_kind(401, Tm1ErrorKind.CREDENTIAL_REJECTED, why, "GET", url)
        if status >= 400:
            raise self._impersonation_error(api_error("GET", url, status, response.content, self.classifier), url)
        if status >= 300:
            raise p.unexpected_status(status, response.headers.get("location"), "GET", url)
        cookie = p.session_cookie(response.headers.get_list("set-cookie"), self.cookie_name) or seed
        if cookie is None:
            raise Tm1ProtocolError(f"TM1 accepted the login but set no {self.cookie_name} cookie", None, "GET", url)
        return cookie, self._parse_session_id(response, url)

    async def _login_application(self) -> tuple[str, int]:
        assert self.auth_session_url is not None and self.application_user is not None
        auth_url = self.auth_session_url
        authorization = await self._credentials("POST", auth_url)
        body = json.dumps({"User": self.application_user}).encode("utf-8")
        try:
            headers = p.headers(None, p.JSON, {"Authorization": authorization, "Content-Type": "application/json"})
            response = await self.http.post(auth_url, content=body, headers=headers, timeout=self._timeout(self.timeouts.login))
        except httpx2.HTTPError as e:
            raise _transport(e, "POST", auth_url, idempotent=True) from e
        self.http.cookies.clear()
        if response.status_code == 401:
            raise Tm1ApiError.of_kind(401, Tm1ErrorKind.CREDENTIAL_REJECTED, ODataError.parse(response.content), "POST", auth_url)
        if response.status_code >= 400:
            raise api_error("POST", auth_url, response.status_code, response.content, self.classifier)
        if response.status_code >= 300:
            raise p.unexpected_status(response.status_code, response.headers.get("location"), "POST", auth_url)
        cookie = p.session_cookie(response.headers.get_list("set-cookie"), self.cookie_name)
        if cookie is None:
            raise Tm1ProtocolError(f"TM1 accepted the application login but set no {self.cookie_name} cookie", None, "POST", auth_url)

        active_url = self.base_url + p.LOGIN
        try:
            active_headers = httpx2.Headers(p.headers(self.session_context, p.JSON, {"Cookie": f"{self.cookie_name}={cookie}"}), encoding=p.HEADER_ENCODING)
            active = await self.http.get(active_url, headers=active_headers, timeout=self._timeout(self.timeouts.login))
        except httpx2.HTTPError as e:
            raise _transport(e, "GET", active_url) from e
        self.http.cookies.clear()
        if active.status_code == 401:
            raise Tm1ApiError.of_kind(401, Tm1ErrorKind.CREDENTIAL_REJECTED, ODataError.parse(active.content), "GET", active_url)
        if active.status_code >= 400:
            raise api_error("GET", active_url, active.status_code, active.content, self.classifier)
        if active.status_code >= 300:
            raise p.unexpected_status(active.status_code, active.headers.get("location"), "GET", active_url)
        effective = p.session_cookie(active.headers.get_list("set-cookie"), self.cookie_name) or cookie
        return effective, self._parse_session_id(active, active_url)

    async def _credentials(self, method: str, url: str) -> str:
        # The authenticator's own failures (say, a passport it couldn't get) reach the caller unchanged.
        # It gets the login's timeout too: it may ask another server (Cognos, for a passport), and one
        # that never answers would otherwise hold every request, and close(), for ever.
        try:
            authorization = await runtime.within(self.timeouts.login, self.authenticator.authorization)
        except Expired:
            waited = TimeoutError(f"The authenticator {self.authenticator.describe()} supplied no credentials within {self.timeouts.login} s")
            # Nothing has been sent to TM1, so it's safe to try again
            raise Tm1TransportError(Tm1TransportError.Phase.CONNECT, True, method, url, waited) from None
        if not authorization:
            raise RuntimeError(f"The authenticator {self.authenticator.describe()} supplied no credentials")
        return str(authorization)

    @staticmethod
    def _parse_session_id(response: httpx2.Response, url: str) -> int:
        try:
            doc = response.json()
        except ValueError as e:
            raise Tm1ProtocolError("TM1 accepted the login but its response isn't JSON", None, "GET", url) from e
        session_id = doc.get("ID") if isinstance(doc, dict) else None
        if isinstance(session_id, str) and session_id.isdigit():
            session_id = int(session_id)
        if not isinstance(session_id, int) or isinstance(session_id, bool):
            raise Tm1ProtocolError("TM1 accepted the login but didn't return the session ID", None, "GET", url)
        return session_id

    def _impersonation_error(self, error: Tm1ApiError, url: str) -> Tm1ApiError:
        """A login that impersonates and gets a 400 or 403 was refused for the impersonation:
        the user doesn't exist (400), or may not be impersonated (403), however TM1 words it."""
        if self.impersonate is None:
            return error
        if error.status == 400 and error.kind is not Tm1ErrorKind.UNKNOWN_USER:
            return Tm1ApiError.of_kind(400, Tm1ErrorKind.UNKNOWN_USER, error.error, "GET", url)
        if error.status == 403 and error.kind is not Tm1ErrorKind.IMPERSONATION_REFUSED:
            return Tm1ApiError.of_kind(403, Tm1ErrorKind.IMPERSONATION_REFUSED, error.error, "GET", url)
        return error

    async def _send_once(
        self,
        method: str,
        url: str,
        content: bytes | None,
        headers: dict[str, str],
        accept: str,
        timeout: float | None,
        cookie: str,
    ) -> httpx2.Response:
        try:
            response = await self.http.request(
                method,
                url,
                content=content,
                headers=p.headers(None, accept, {**headers, "Cookie": f"{self.cookie_name}={cookie}"}),
                timeout=self._timeout(timeout),
            )
        except httpx2.HTTPError as e:
            raise _transport(e, method, url) from e
        # The session cookie is this session's to send, not the HTTP client's jar
        self.http.cookies.clear()
        return response

    async def send(
        self,
        method: str,
        url: str,
        content: bytes | None,
        headers: dict[str, str],
        accept: str,
        timeout: float | None = None,
    ) -> p.Reply:
        """Sends a request on the logged-in session, logging in again and replaying it once on a 401.
        It counts as running from here, the wait for a login included, until its answer is read."""
        with self.busy():
            cookie = await self.logged_in()
            response = await self._send_once(method, url, content, headers, accept, timeout, cookie)
            if response.status_code == 401:
                seed = p.session_cookie(response.headers.get_list("set-cookie"), self.cookie_name)
                log.info("TM1 session at %s expired or was closed on the server; logging in again", self.base_url)
                cookie = await self.logged_in(expired=cookie, seed=seed)
                response = await self._send_once(method, url, content, headers, accept, timeout, cookie)
                if response.status_code == 401:
                    raise Tm1ApiError.of_kind(401, Tm1ErrorKind.UNAUTHENTICATED, None, method, url)
            return p.Reply(response.status_code, {k.lower(): v for k, v in response.headers.items()}, response.content)

    async def _raw_product_version(self) -> str:
        url = self.base_url + "Server?$select=ProductVersion"
        doc = self.check("GET", url, await self.send("GET", url, None, {}, p.JSON)).json()
        text = doc.get("ProductVersion") if isinstance(doc, dict) else None
        if not isinstance(text, str):
            raise Tm1ProtocolError("TM1 didn't report its ProductVersion", None, "GET", url)
        return text

    async def product_version(self) -> Tm1Version:
        """The server's version, read from ``Server`` inside the session (an anonymous read
        would open a session of its own), once per login: a server that restarted, perhaps
        upgraded, makes the session log in again."""
        if self.version is not None and self.version_for == self.generation:
            return self.version
        self.version = Tm1Version.parse(await self._raw_product_version())
        self.version_for = self.generation
        return self.version

    async def capabilities(self) -> Tm1Capabilities:
        """What the server's ``$metadata`` defines: read once per server and version, for
        every session in the process (a server that's upgraded reports a new version). A
        failed read isn't kept."""
        if self.checks_metadata:
            version: Tm1Version | None = await self.product_version()
            version_key = str(version)
            facts = Tm1SupportFacts.ALL
        else:
            version_key = await self._raw_product_version()
            try:
                version = Tm1Version.parse(version_key)
            except ValueError:
                version = None
            facts = ()
        key = (self.base_url, version_key)
        cached = CAPABILITIES.get(key)
        if cached is None:
            url = self.base_url + p.METADATA
            reply = self.check("GET", url, await self.send("GET", url, None, {}, "application/xml"))
            cached = Tm1Capabilities.parse(reply.content, version, facts)
            CAPABILITIES[key] = cached
        return cached

    async def check_support(self, features: list[str], mode: Tm1SupportMode, listener: Callable[[Tm1SupportWarning], None] | None) -> list[Tm1SupportWarning]:
        """Checks calls to features against what the server's version does with them, as ``mode``
        says, as the Java client's ``Connection.checkSupport``: raises the
        :class:`~skipcheck_tm1.errors.Tm1UnsupportedOperationError` of the first feature it
        refuses, or gives the warnings for the call, which the listener has heard, each once, and
        the log, once per feature per session. A conditional feature's setting is read the first
        time it's needed. A session that doesn't check capabilities doesn't read ``$metadata`` for
        this either: the facts alone answer. A request's own features are checked by
        :meth:`check_request`, against the facts alone."""
        if not features or not self.checks_metadata:
            return []
        # A session that doesn't check $metadata doesn't read it for this either: the facts alone answer
        capabilities = await self.capabilities() if self.check_capabilities else None
        version = capabilities.product_version if capabilities is not None else await self.product_version()
        self._note_uncertified(version)
        checked: list[tuple[Tm1Support, Tm1SupportOutcome]] = []
        for feature in features:
            support = capabilities.status(feature) if capabilities is not None else Tm1Support.of(feature, version, Tm1SupportFacts.ALL)
            condition = None if support.fact is None else support.fact.condition
            setting = None
            if support.status is Tm1SupportStatus.CONDITIONAL and condition is not None and mode is not Tm1SupportMode.OFF:
                setting = await self.setting(condition)
            checked.append((support, mode.outcome(support, setting)))
        return self._decided(checked, version, listener)

    async def check_request(self, call: p.Call, mode: Tm1SupportMode, listener: Callable[[Tm1SupportWarning], None] | None) -> None:
        """Checks a request's features before it's sent, as ``mode`` says, as the Java client's
        ``Connection.checkRequest``: raises the refusal, or warns. The features are derived from
        the request (``RequestFeatures``) and checked against the support facts only, never
        ``$metadata``, whose checks ``_prepare`` has made. Nothing is read unless a derived feature
        could be a fact's; then the version, and ``$metadata`` for a write's type (unless the
        session doesn't check capabilities: then a write isn't checked). ``OFF`` checks nothing, and
        neither is a link TM1 sent, such as a collection's next page."""
        if mode is Tm1SupportMode.OFF or not call.contextual or not self.checks_metadata:
            return
        # From the operation itself when the call has one, as the other clients derive it: a
        # collection-bound one as Action Collection(T)/Op
        operation = operation_endpoint(call.checked_operation) if call.checked_operation is not None else call.operation
        body = call.json_body if call.method.upper() in ("PATCH", "POST") and not call.raw else None
        derived = RequestFeatures.of(call.method, call.path, operation, body)
        if not derived.could_match(Tm1SupportFacts.ALL):
            return
        try:
            capabilities = await self.capabilities() if self.check_capabilities and derived.write_could_match(Tm1SupportFacts.ALL) else None
            version = await self.product_version()
        except Exception:  # noqa: BLE001
            # What the check needs couldn't be read (a transient error, a reply without a version):
            # the request goes out unchecked, as it did before the check, and fails on its own if the
            # server is really gone
            log.debug("Couldn't read what checking %s %s needs, so it's sent unchecked", call.method, call.path, exc_info=True)
            return
        self._note_uncertified(version)
        checked: list[tuple[Tm1Support, Tm1SupportOutcome]] = []
        for feature in dict.fromkeys(derived.features(capabilities)):
            try:
                support = Tm1Support.of(feature, version, Tm1SupportFacts.ALL)
            except ValueError:
                # Not a feature, such as a property name outside the grammar: nothing to check
                continue
            condition = None if support.fact is None else support.fact.condition
            setting = await self.setting(condition) if support.status is Tm1SupportStatus.CONDITIONAL and condition is not None else None
            checked.append((support, mode.outcome(support, setting)))
        self._decided(checked, version, listener)

    def _decided(
        self,
        checked: list[tuple[Tm1Support, Tm1SupportOutcome]],
        version: Tm1Version | None,
        listener: Callable[[Tm1SupportWarning], None] | None,
    ) -> list[Tm1SupportWarning]:
        """The refusal of the first refused feature, raised, or the warnings, which are heard."""
        for support, outcome in checked:
            if outcome is Tm1SupportOutcome.REFUSE:
                raise Tm1SupportWarning.of(support, version).refusal()
        warnings = [Tm1SupportWarning.of(support, version) for support, outcome in checked if outcome is Tm1SupportOutcome.WARN]
        for warning in warnings:
            self._warn(warning, listener)
        return warnings

    def _warn(self, warning: Tm1SupportWarning, listener: Callable[[Tm1SupportWarning], None] | None) -> None:
        with self._counting:
            first = warning.feature not in self._logged_features
            self._logged_features.add(warning.feature)
        if first:
            log.warning("%s", warning.message())
        if listener is not None:
            try:
                listener(warning)
            except Exception:
                # The caller's listener can't fail the call: the warning is about the call
                log.warning("The support warning listener failed on %s", warning.feature, exc_info=True)

    def _note_uncertified(self, version: Tm1Version | None) -> None:
        """Logs once if the server's version is newer than every one a fact was seen on."""
        if version is None or self._logged_uncertified:
            return
        observed = [v for fact in Tm1SupportFacts.ALL for v in fact.observed]
        if not observed:
            return
        newest = max(observed)
        with self._counting:
            if self._logged_uncertified or not newest.is_before(version):
                return
            self._logged_uncertified = True
        log.warning(
            "No support fact was seen on TM1 %s at %s: the newest seen is %s. Refusals the facts extrapolate to it are only warnings.",
            version,
            self.base_url,
            newest,
        )

    async def setting(self, path: str) -> bool | None:
        """Whether a server setting is on, read from ``ActiveConfiguration`` once per session, with
        concurrent callers sharing the read: None if it couldn't be read, which isn't tried again.
        A setting is off when it's unset (TM1 answers 204), null, false, 0 or empty, and on
        otherwise: TM1 12's ``Administration/LegacyTransactionLog`` is a duration, such as ``PT1H``."""
        if path in self._settings:
            return self._settings[path]
        async with self._settings_lock:
            if path in self._settings:
                return self._settings[path]
            url = self.base_url + "ActiveConfiguration/" + path
            on: bool | None
            try:
                doc = self.check("GET", url, await self.send("GET", url, None, {}, p.JSON)).json()
                on = _is_on(doc["value"] if isinstance(doc, dict) and "value" in doc else doc)
            except Exception as e:
                log.warning("Couldn't read TM1's setting ActiveConfiguration/%s at %s: %s", path, self.base_url, e)
                on = None
            self._settings[path] = on
            return on

    async def close(self) -> None:
        """Waits for a login in progress, then sends ``tm1.Close``; nothing if no login ever
        succeeded. Afterwards the connection refuses requests. A 401 means the session was
        already gone, which is what close wants."""
        if self.closed:
            return
        self.closed = True
        try:
            async with self.lock:
                cookie, self.cookie = self.cookie, None
            if cookie is None:
                return
            url = self.close_url
            headers = p.headers(
                None,
                p.JSON,
                {
                    "Cookie": f"{self.cookie_name}={cookie}",
                    "Content-Type": "application/json",
                    # TM1 sometimes drops the connection that carried a close: don't reuse it
                    "Connection": "close",
                },
            )
            try:
                response = await self.http.post(url, content=b"{}", headers=headers, timeout=self._timeout(self.timeouts.close))
            except httpx2.HTTPError as e:
                log.warning("Couldn't close TM1 session %s at %s: %s", self.session_id, self.base_url, e)
                raise _transport(e, "POST", url, idempotent=True) from e
            if response.status_code >= 400 and response.status_code != 401:
                raise api_error("POST", url, response.status_code, response.content, self.classifier)
            if 300 <= response.status_code < 400:
                raise p.unexpected_status(response.status_code, response.headers.get("location"), "POST", url)
            log.info("Closed TM1 session %s at %s", self.session_id, self.base_url)
        finally:
            if self.owns_http:
                await self.http.aclose()


class AsyncTm1Session:
    """A session with the TM1 REST API at ``base_url`` (``https://host:port/api/v1/``)::

    async with AsyncTm1Session("https://tm1:8010/api/v1", auth.basic("admin", "apple")) as session:
        client = AsyncTm1Client(session)
    """

    def __init__(
        self,
        base_url: str | None = None,
        authenticator: Authenticator | None = None,
        *,
        address: str | None = None,
        dialect: Tm1Dialect = Tm1Dialect.V11,
        user: str | None = None,
        password: str | None = None,
        impersonate: str | None = None,
        session_context: str | None = None,
        sandbox: str | None = None,
        timeouts: Tm1Timeouts | None = None,
        error_classifier: Tm1ErrorClassifier | None = None,
        check_capabilities: bool = True,
        verify: bool | str | ssl.SSLContext = True,
        client: httpx2.AsyncClient | None = None,
        clock: Callable[[], float] | None = None,
        support_mode: Tm1SupportMode = Tm1SupportMode.WARN,
        on_warning: Callable[[Tm1SupportWarning], None] | None = None,
    ):
        """The server is ``base_url`` (the service root), or ``address`` read by ``dialect``
        (``http://tm1:8010`` → ``http://tm1:8010/api/v1/``). The login is ``authenticator``,
        or ``user`` and ``password`` for TM1's own security. See :meth:`builder` for the same
        settings one by one, as in the Java client."""
        if (base_url is None) == (address is None):
            raise ValueError("Give the server as exactly one of base_url and address")
        if base_url is None:
            assert address is not None
            base_url = dialect.service_root(address)
        if authenticator is None:
            if user is None:
                raise ValueError("Give an authenticator, or a user (and password) for basic authentication")
            authenticator = basic(user, password)
        _check_session_context(session_context)
        checked_impersonate = None if impersonate is None else check_impersonated(impersonate)
        normalized_root = base_url if base_url.endswith("/") else base_url + "/"
        dialect.close_url(normalized_root)
        auth_session_url = dialect.auth_session_url(normalized_root)
        app_user = _resolve_application_user(authenticator)
        if app_user is not None:
            if checked_impersonate is not None:
                raise ValueError(
                    "TM1 12 application authentication doesn't support TM1-Impersonate (TM1 ignores the header): "
                    "pass the user to auth.application(client_id, client_secret, user) instead"
                )
            if auth_session_url is None:
                raise ValueError("TM1 application authentication requires a TM1 12 dialect (Tm1Dialect.v12)")
        timeouts = timeouts or Tm1Timeouts.DEFAULTS
        http = client or runtime.HttpClient(verify=_ssl_context(verify), timeout=httpx2.Timeout(timeouts.request, connect=timeouts.connect))
        self._connection = _AsyncConnection(
            normalized_root,
            dialect,
            authenticator,
            session_context,
            checked_impersonate,
            timeouts,
            error_classifier or Tm1ErrorClassifier.defaults(),
            http,
            client is None,
            check_capabilities,
            clock or time.monotonic,
        )
        self._context = p.Context(sandbox=sandbox)
        self._async_every: float | None = None
        self._async_wait: int | None = None
        self._queue: Queue | None = None
        if not isinstance(support_mode, Tm1SupportMode):
            raise TypeError("support_mode is a Tm1SupportMode")
        self._support_mode = support_mode
        self._on_warning = on_warning

    def _view(self, context: p.Context, async_every: float | None, async_wait: int | None, queue: Queue | None) -> AsyncTm1Session:
        view = object.__new__(type(self))
        view._connection = self._connection
        view._context = context
        view._async_every = async_every
        view._async_wait = async_wait
        view._queue = queue
        view._support_mode = self._support_mode
        view._on_warning = self._on_warning
        return view

    def with_support_mode(self, mode: Tm1SupportMode) -> AsyncTm1Session:
        """A view of this session that holds calls to what the server's version does as ``mode``
        says, rather than as the builder's :meth:`AsyncTm1SessionBuilder.support_mode`. Like
        :meth:`with_sandbox`, the view shares this session's login and connections."""
        if not isinstance(mode, Tm1SupportMode):
            raise TypeError("mode is a Tm1SupportMode")
        view = self._view(self._context, self._async_every, self._async_wait, self._queue)
        view._support_mode = mode
        return view

    def with_on_warning(self, listener: Callable[[Tm1SupportWarning], None]) -> AsyncTm1Session:
        """A view of this session whose support warnings go to ``listener``, instead of the
        builder's :meth:`AsyncTm1SessionBuilder.on_warning`. Like :meth:`with_sandbox`, the view
        shares this session's login and connections."""
        if not callable(listener):
            raise TypeError("listener is a callable")
        view = self._view(self._context, self._async_every, self._async_wait, self._queue)
        view._on_warning = listener
        return view

    @property
    def support_mode(self) -> Tm1SupportMode:
        """How this view holds calls to what the server's version does."""
        return self._support_mode

    async def _check_support(self, features: list[str]) -> list[Tm1SupportWarning]:
        """Checks calls to features as this view's mode says, before sending: the warnings, which
        its listener has heard, or the refusal."""
        return await self._connection.check_support(features, self._support_mode, self._on_warning)

    def with_sandbox(self, name: str) -> AsyncTm1Session:
        """A view of this session whose requests run in sandbox ``name``: each gets TM1's
        ``!sandbox`` query option, unless the request sets its own. The view shares this session's
        login, cookie and connections, so it costs nothing; closing either closes both. Derived
        rather than set on the session, so one caller's sandbox can't leak into another caller's
        requests. TM1 evaluates ``NON EMPTY`` and filters in the request's sandbox, so every request
        of an operation needs it, cellset reads and deletes included; a service given this view gets
        that for free. A ValueError if ``name`` is blank."""
        if not name or not name.strip():
            raise ValueError("sandbox name is blank")
        return self._view(p.Context(name, self._context.change_set), self._async_every, self._async_wait, self._queue)

    def without_sandbox(self) -> AsyncTm1Session:
        """A view of this session whose requests run outside any sandbox, in base data."""
        return self._view(p.Context(None, self._context.change_set), self._async_every, self._async_wait, self._queue)

    def with_change_set(self, change_set: str) -> AsyncTm1Session:
        """A view of this session whose writes are recorded in change set ``change_set`` (its ID,
        from ``BeginChangeSet``): each request gets TM1's ``!ChangeSet`` query option, unless it
        sets its own, so ``UndoChangeSet`` can revert them together. Like :meth:`with_sandbox`, the
        view shares this session's login and connections; it keeps the sandbox, if any. A ValueError
        if the ID is blank."""
        if not change_set or not change_set.strip():
            raise ValueError("change set ID is blank")
        return self._view(p.Context(self._context.sandbox, change_set), self._async_every, self._async_wait, self._queue)

    def without_change_set(self) -> AsyncTm1Session:
        """A view of this session whose writes go into no change set."""
        return self._view(p.Context(self._context.sandbox, None), self._async_every, self._async_wait, self._queue)

    def with_async(self, every: float | timedelta = 1.0, wait: int | float | timedelta | None = None) -> AsyncTm1Session:
        """A view of this session whose requests TM1 runs asynchronously (OData's ``Prefer:
        respond-async``, and ``wait=<N>`` when ``wait`` is given): if the work doesn't finish
        within ``wait``, TM1 answers 202 with a monitor, which the client polls every ``every``
        seconds until the result is there, so a long process or chore never holds a request open
        for its whole run. Methods return what they always do. Cancelling the call before the
        result deletes the monitor, which stops the work on TM1: a process run ends as
        ``TM1UserException: Cancel``. On TM1 12, completed monitors return the body directly with
        an ``Asyncresult`` status header and are deleted on a best-effort basis once read; TM1 11
        ignores ``wait`` and answers 202 at once, which degrades silently. Raw byte requests
        (document content) aren't sent async. A ValueError if ``every`` isn't positive or ``wait``
        isn't non-negative whole seconds."""
        return self._view(self._context, poll_interval(every), async_wait_seconds(wait), self._queue)

    def without_async(self) -> AsyncTm1Session:
        """A view of this session whose requests run synchronously, as usual."""
        return self._view(self._context, None, None, self._queue)

    def batch(self) -> AsyncTm1SessionBatch:
        """Starts a JSON ``$batch``: its :attr:`~AsyncTm1SessionBatch.session` is a view of this
        one (same sandbox and change set) whose requests are queued, and
        :meth:`~AsyncTm1SessionBatch.run` sends them together."""
        queue = Queue()
        return AsyncTm1SessionBatch(queue, self._view(self._context, None, None, None), self._view(self._context, None, None, queue))

    @property
    def async_every(self) -> float | None:
        """How often this view polls an async request's monitor (Java's ``async()``), or None."""
        return self._async_every

    @property
    def async_wait(self) -> int | None:
        """Whole seconds this view asks TM1 to wait before returning 202 (``Prefer: wait=<N>``), or None."""
        return self._async_wait

    @staticmethod
    def builder() -> AsyncTm1SessionBuilder:
        """The settings one by one, as the Java client's ``Tm1Session.builder()``."""
        return AsyncTm1SessionBuilder()

    @property
    def sandbox(self) -> str | None:
        """The sandbox this view's requests run in, or None for base data."""
        return self._context.sandbox

    @property
    def change_set(self) -> str | None:
        """The ID of the change set this view's writes are recorded in, or None."""
        return self._context.change_set

    @property
    def base_url(self) -> str:
        """The service root, such as ``http://localhost:8010/api/v1/``, always ending in ``/``."""
        return self._connection.base_url

    @property
    def logged_in(self) -> bool:
        """Whether it holds a login now (it logs in on the first request)."""
        return self._connection.cookie is not None

    @property
    def is_closed(self) -> bool:
        """Whether :meth:`close` was called: it sends nothing more."""
        return self._connection.closed

    @property
    def impersonating(self) -> str | None:
        """The user this session impersonates, if any."""
        return self._connection.impersonate

    @property
    def timeouts(self) -> Tm1Timeouts:
        """The session's timeouts, by kind of work."""
        return self._connection.timeouts

    @property
    def error_classifier(self) -> Tm1ErrorClassifier:
        """How the session classifies error responses."""
        return self._connection.classifier

    async def __aenter__(self) -> AsyncTm1Session:
        return self

    async def __aexit__(self, *exc: object) -> None:
        await self.close()

    async def connect(self) -> AsyncTm1Session:
        """Logs in now, rather than on the first request, and returns this session."""
        await self._connection.logged_in()
        return self

    async def login(self) -> None:
        """Logs in now (see :meth:`connect`)."""
        await self._connection.logged_in()

    async def session_id(self) -> int:
        """The TM1 session's ID (``ActiveSession``'s), logging in first if needed."""
        await self._connection.logged_in()
        assert self._connection.session_id is not None
        return self._connection.session_id

    async def close(self) -> None:
        """Ends the TM1 session (``ActiveSession/tm1.Close``), for every view: waits for a
        login in progress, and sends nothing if none ever succeeded. Afterwards the session
        refuses requests with ``Tm1SessionClosedError``."""
        await self._connection.close()

    def _is_busy(self) -> bool:
        """Whether a request is running on the session, through any view of it: sent, or waiting
        for the login, and not yet answered in full, failed or cancelled. An async request counts
        until its result is read, and a collection until its last item is taken or its iterator
        is closed. For the pool."""
        return self._connection.running > 0

    def __repr__(self) -> str:
        sandbox = "" if self._context.sandbox is None else f", sandbox={self._context.sandbox}"
        change_set = "" if self._context.change_set is None else f", changeSet={self._context.change_set}"
        return f"{type(self).__name__}[{self._connection.base_url}{sandbox}{change_set}]"

    async def version(self) -> Tm1Version:
        """The server's product version, such as ``11.8.03500.6``."""
        return await self._connection.product_version()

    async def capabilities(self) -> Tm1Capabilities:
        """What the server's own ``$metadata`` defines, and its versions."""
        return await self._connection.capabilities()

    @property
    def service_root(self) -> str:
        """The service root, such as ``http://localhost:8010/api/v1/``, always ending in ``/``:
        Java's name for :attr:`base_url`."""
        return self._connection.base_url

    async def _prepare(self, call: p.Call) -> p.Call:
        """The call as it can be sent to this server: what it needs is checked first, and so are
        the parameters an action's body or a function's path sends, for a call that names its
        operation. An action parameter the server lacks fails the call, unless its default is
        what the body sends, in which case it's left out of the body. As Java's
        ``Connection.prepare``."""
        needed = capability_of(call)
        if needed is None or not self._connection.check_capabilities:
            return call
        capabilities = await self._connection.capabilities()
        refused = capabilities.check(needed, self._connection.base_url)
        if refused is not None:
            raise refused
        operation = call.checked_operation
        if operation is None:
            return call
        # Most servers define every parameter: then there's nothing to check, and the body needn't be read
        if all(capabilities.supports_parameter(needed, parameter.name) for parameter in operation.parameters):
            return call
        if operation.kind is Tm1Operation.Kind.FUNCTION:
            sent_params = _function_parameters(call.path, operation)
            for parameter in operation.parameters:
                if parameter.name in sent_params and not capabilities.supports_parameter(needed, parameter.name):
                    missing = capabilities.check_parameter(needed, parameter.name, self._connection.base_url)
                    assert missing is not None
                    raise missing
            return call
        body = call.json_body
        if operation.kind is not Tm1Operation.Kind.ACTION or not isinstance(body, dict):
            return call
        sent = dict(body)
        for parameter in operation.parameters:
            name = parameter.name
            if (name not in sent and f"{name}@odata.bind" not in sent) or capabilities.supports_parameter(needed, name):
                continue
            # Compared as written JSON, as the other clients compare them
            if (
                f"{name}@odata.bind" in sent
                or name not in call.parameter_defaults
                or json.dumps(to_odata(call.parameter_defaults[name]), sort_keys=True) != json.dumps(sent[name], sort_keys=True)
            ):
                missing = capabilities.check_parameter(needed, name, self._connection.base_url)
                assert missing is not None
                raise missing
            del sent[name]
        return call if len(sent) == len(body) else replace(call, json_body=sent)

    async def execute(self, request: Tm1Request[Any] | p.Call) -> Any:
        """Sends a request and reads its answer; in a batch, queues it and returns a ``Deferred``.
        A collection is read with :meth:`stream` or :meth:`collect`."""
        if isinstance(request, Tm1Request) and request.response is Tm1Request.Response.COLLECTION:
            raise ValueError(f"Collection requests are streamed: use stream() or collect() for {request}")
        call = as_call(request)
        if self._queue is not None:
            # What the call requires is checked when the batch runs: the check may read the
            # server's $metadata, and queueing sends nothing
            return self._queue.add(call, self._context, support=(self._support_mode, self._on_warning))
        # Running for the whole of it, so an async request counts while it's polled
        with self._connection.busy():
            call = await self._prepare(call)
            await self._connection.check_request(call, self._support_mode, self._on_warning)
            url = self._connection.url(p.target(call, self._context))
            content, headers = call.body()
            if self._async_every is not None and not call.raw:
                reply = await self._send_async(call.method, url, content, headers, call.accept, call.timeout)
            else:
                reply = await self._connection.send(call.method, url, content, headers, call.accept, call.timeout)
            return call.read(self._connection.check(call.method, url, reply))

    def stream(self, request: Tm1Request[Any] | p.Call) -> AsyncIterator[Any]:
        """The items of a collection, fetching pages as they're needed (Java's ``stream``). A page
        is asked for only once the items before it have been taken, and each response is read whole
        and closed before its items are given, so a stream that is stopped early, or fails, leaves
        no response open."""
        if isinstance(request, Tm1Request) and request.response is not Tm1Request.Response.COLLECTION:
            raise ValueError(f"Only collection requests are streamed: use execute() for {request}")
        return self.iterate(as_call(request))

    async def collect(self, request: Tm1Request[Any] | p.Call) -> Any:
        """Every item of a collection, as a list, following TM1's next links. In a batch, a
        ``Deferred`` of that list: the first page comes in the batch's answer, and the pages after
        it, if TM1 sent a next link, are fetched with ordinary requests on the same session when
        the batch runs. TM1 (11.8) doesn't page, so that is untested against a server."""
        call = as_call(request)
        if self._queue is not None:
            return self._queue.add(call, self._context, paged=True, support=(self._support_mode, self._on_warning))
        return [item async for item in self.iterate(call)]

    async def iterate(self, call: p.Call) -> AsyncIterator[Any]:
        """The items of a collection, page by page, following TM1's next links: what :meth:`stream`
        iterates, for a call rather than a request. On an async view, the first page may come as
        an async result, and each page after it is asked for with an ordinary request, as the other
        clients do: a next link names a page TM1 has ready, not more work to wait for. Can't join a
        batch."""
        if self._queue is not None:
            raise RuntimeError("A collection can't be iterated in a batch: use collect(), whose result is every item once the batch has run")
        # Running until the last item is taken or the iterator is closed, not only while a page is
        # fetched: a pool mustn't close the session between two pages
        with self._connection.busy():
            page = await self.execute(call)
            pages = self.without_async()
            while True:
                for item in page.items:
                    yield item
                if page.next_link is None:
                    return
                page = await pages.execute(call.next_page(page.next_link))

    async def _delete_monitor(self, monitor: str, *, check_status: bool = False) -> None:
        try:
            reply = await self._connection.send("DELETE", monitor, None, {}, p.JSON)
            if check_status:
                self._connection.check("DELETE", monitor, reply)
        except Exception as e:  # noqa: BLE001
            log.debug("Couldn't delete the async monitor %s: %s", monitor, e)

    async def _send_async(
        self,
        method: str,
        url: str,
        content: bytes | None,
        headers: dict[str, str],
        accept: str,
        timeout: float | None = None,
    ) -> p.Reply:
        assert self._async_every is not None
        connection = self._connection
        reply = await connection.send(method, url, content, p.merge_prefer(headers, self._async_wait), accept, timeout)
        if reply.status != 202:
            return reply
        if self._async_wait is not None:
            applied = reply.headers.get("preference-applied")
            if not p.has_wait_applied(applied):
                connection.note_ignored_async_wait(self._async_wait, applied)
        location = reply.headers.get("location")
        if not location:
            raise Tm1ProtocolError(f"TM1 accepted {method} {url} async without a Location")
        monitor = str(httpx2.URL(url).join(location))
        finished = False
        try:
            while True:
                await runtime.sleep(self._async_every)
                polled = connection.check("GET", monitor, await connection.send("GET", monitor, None, {}, "*/*"))
                if polled.status != 202:
                    finished = True
                    result, should_delete = p.async_reply(polled)
                    if should_delete:
                        await runtime.shield(self._delete_monitor(monitor, check_status=True))
                    return result
        finally:
            if not finished:
                # Deleting the monitor is what stops the work on TM1 (also when the task is cancelled)
                await runtime.shield(self._delete_monitor(monitor))

    async def request(
        self,
        method: str,
        path: ODataPath | str,
        *,
        query: ODataQuery | None = None,
        json_body: Any = None,
        content: bytes | None = None,
        headers: dict[str, str] | None = None,
        accept: str = p.JSON,
    ) -> p.Reply:
        """Sends one request the services have no method for, and returns the raw reply: its status,
        headers and content. ``path`` is relative to the service root; ``json_body`` is written as
        JSON, ``content`` sent as it is."""
        return await self.execute(p.Call(method, str(path), query, json_body, content, headers or {}, accept, read=lambda r: r))

    async def get_json(self, path: ODataPath | str, query: ODataQuery | None = None) -> Any:
        """``GET`` of ``path``, with its answer as parsed JSON."""
        return (await self.request("GET", path, query=query)).json()


class AsyncTm1SessionBatch:
    """A JSON ``$batch``: calls through :attr:`client` (or :attr:`session`) are queued, return
    :class:`~skipcheck_tm1._protocol.Deferred` results, and :meth:`run` sends them together; as a
    context manager it runs on leaving the block::

        async with tm1.batch() as batch:
            a = await batch.client.cubes.get("A")
        print(a.result().name)

    TM1 (11.8) runs a batch's requests in order (a later one sees an earlier one's writes), and
    carries on past failed ones: each result holds its own value or error. A collection's result
    is every item: if TM1 answers with a next link, :meth:`run` fetches the pages after the first
    with ordinary requests, outside the batch. Multipart batches,
    ``atomicityGroup`` and ``dependsOn`` are refused, so none are used; 1000 requests in one
    batch work, and :meth:`run` splits a bigger queue.

    A body that can't be written as JSON fails its call with a ``ValueError`` when the call is
    made, and the call never joins the batch; the others still run. The body is written then, so a
    change made to the object afterwards isn't sent. If TM1 answers a ``$batch`` with no body, or
    with something that isn't a batch response, every call of that request fails with
    :class:`~skipcheck_tm1.errors.Tm1ProtocolError`.

    A request that requires something the server doesn't define (``Tm1Request.requires``, or an
    operation of the generated API) is checked when the batch runs, not when the call is made, so
    that making a call sends nothing: its call fails with
    :class:`~skipcheck_tm1.errors.Tm1UnsupportedOperationError` and it isn't sent, and the others
    still are. If the server's capabilities can't be read at all, each call that needs them fails
    with that error.
    """

    DEFAULT_PER_REQUEST = 500

    def __init__(self, queue: Queue, sender: AsyncTm1Session, session: AsyncTm1Session):
        self._queue = queue
        self._sender = sender
        self._session = session

    @property
    def session(self) -> AsyncTm1Session:
        """The view whose requests join this batch."""
        return self._session

    @property
    def client(self) -> Any:
        """A client over :attr:`session`, whose calls join this batch."""
        from .client import AsyncTm1Client

        return AsyncTm1Client(self._session)

    def size(self) -> int:
        """How many requests are queued."""
        return len(self._queue.entries)

    def __len__(self) -> int:
        return self.size()

    async def __aenter__(self) -> AsyncTm1SessionBatch:
        return self

    async def __aexit__(self, exc_type: object, *exc: object) -> None:
        if exc_type is None and not self._queue.ran:
            await self.run()

    async def run(self, per_request: int = DEFAULT_PER_REQUEST) -> None:
        """Sends the queued requests, at most ``per_request`` to each ``$batch``; each
        request's result (or error) is in its ``Deferred``. Runs once."""
        if per_request < 1:
            raise ValueError(f"A batch needs room for at least one request: {per_request}")
        taken = self._queue.take()
        pending_paged = {id(deferred) for deferred in self._queue.paged}
        try:
            sendable = []
            for call, context, deferred in taken:
                ready = await self._supported(call, deferred)
                if ready is not None:
                    sendable.append((ready, context, deferred))
                else:
                    pending_paged.discard(id(deferred))
            for start in range(0, len(sendable), per_request):
                chunk = sendable[start : start + per_request]
                body = p.batch_body([(call, context) for call, context, _ in chunk])
                try:
                    reply = await self._sender.execute(p.Call("POST", "$batch", json_body=body, read=lambda r: r, contextual=False))
                    settle(chunk, reply, self._sender._connection.url, self._sender._connection.classifier)
                except Exception as e:  # noqa: BLE001
                    # Every call is told, whatever went wrong: none is left without a result. That includes
                    # a response with no body, or one that isn't a batch response.
                    for _, _, deferred in chunk:
                        deferred._fail(e)
                        pending_paged.discard(id(deferred))
                for call, _, deferred in chunk:
                    if id(deferred) in pending_paged:
                        await self._rest(call, deferred)
                        pending_paged.discard(id(deferred))
        except BaseException as e:
            for _, _, deferred in taken:
                if not deferred.done or id(deferred) in pending_paged:
                    deferred._fail(e)
            raise

    async def _rest(self, call: p.Call, deferred: p.Deferred[Any]) -> None:
        """Makes a collection's result its every item. Its first page came in the batch; a next
        link is followed with ordinary requests, as ``stream()`` does: the rest of the collection
        isn't part of the batch. A page that fails fails the call."""
        if deferred._error is not None:
            return
        page = deferred._value
        items = list(page.items)
        try:
            while page.next_link is not None:
                page = await self._sender.execute(call.next_page(page.next_link))
                items.extend(page.items)
        except Exception as e:  # noqa: BLE001
            deferred._fail(e)
            return
        except BaseException as e:
            deferred._fail(e)
            raise
        deferred._value = items

    async def _supported(self, call: p.Call, deferred: p.Deferred[Any]) -> p.Call | None:
        """The call as it can be sent, if the server defines what it requires. If it doesn't (or
        that can't be found out), the call fails and isn't sent, as outside a batch."""
        try:
            ready = await self._sender._prepare(call)
            # Then its features, as outside a batch: a refusal fails this call alone
            # With the mode and listener of the view that queued it, as Java's batch entries carry theirs
            mode, listener = self._queue.support.get(id(deferred), (self._session._support_mode, self._session._on_warning))
            await self._sender._connection.check_request(ready, mode, listener)
            return ready
        except Exception as e:  # noqa: BLE001
            deferred._fail(e)
            return None


class AsyncTm1SessionBuilder:
    """A session's settings one by one, as the Java client's ``Tm1Session.Builder``; each
    method returns the builder, and :meth:`build` makes the session. The pool copies one per
    identity."""

    def __init__(self, settings: dict[str, Any] | None = None):
        self._settings: dict[str, Any] = dict(settings or {})

    def copy(self) -> Self:
        """A copy of these settings, for the pool to build one session per identity."""
        return type(self)(self._settings)

    def settings(self) -> dict[str, Any]:
        """The settings so far, by name, as a new dict."""
        return dict(self._settings)

    def _set(self, **values: Any) -> Self:
        self._settings.update(values)
        return self

    def base_url(self, base_url: str) -> Self:
        """The REST API's root, such as ``http://tm1:8010/api/v1/``."""
        self._settings.pop("address", None)
        return self._set(base_url=base_url)

    def address(self, address: str) -> Self:
        """The server's address, read by the dialect: ``http://tm1:8010``."""
        self._settings.pop("base_url", None)
        return self._set(address=address)

    def dialect(self, dialect: Tm1Dialect) -> Self:
        """The kind of deployment, for :meth:`address` and for how the session is closed (even
        when :meth:`base_url` is given). :attr:`Tm1Dialect.V11` unless set."""
        return self._set(dialect=dialect)

    def basic_auth(self, user: str, password: str | None) -> Self:
        """Basic authentication, for TM1 security modes 1 and 2: shorthand for
        ``authenticator(auth.basic(user, password))``. A password of None counts as empty."""
        return self._set(authenticator=basic(user, password))

    def authenticator(self, authenticator: Authenticator) -> Self:
        """How to log in: TM1's own security, CAM, or credentials of your own. Asked for credentials
        on every login, and given the login timeout to supply them (see :class:`Tm1Timeouts`)."""
        return self._set(authenticator=authenticator)

    def impersonate(self, user: str) -> Self:
        """Logs in as the service account but acts as ``user`` (``TM1-Impersonate``, sent at
        login only). A name with characters outside ASCII goes out as UTF-8, which is how TM1
        (11.8) reads the header. Refuses a blank name, which TM1 would take as no impersonation
        at all, and one with a control character."""
        return self._set(impersonate=check_impersonated(user))

    def without_impersonation(self) -> Self:
        """Logs in as the credentials' own user: no impersonation."""
        self._settings.pop("impersonate", None)
        return self

    def session_context(self, session_context: str) -> Self:
        """A label for the TM1 session, shown as its ``Context`` in ``Sessions`` and
        ``Threads``, such as the application's name; sent with the login. It's a setting of the
        session, not of a view: TM1 keeps one label per session. At most 250 characters; sent as
        UTF-8, as TM1 reads it."""
        return self._set(session_context=_check_session_context(session_context))

    def timeouts(self, timeouts: Tm1Timeouts) -> Self:
        """Timeouts by kind of work; :attr:`Tm1Timeouts.DEFAULTS` unless set."""
        return self._set(timeouts=timeouts)

    def error_classifier(self, classifier: Tm1ErrorClassifier) -> Self:
        """How error responses are classified; :meth:`Tm1ErrorClassifier.defaults` unless set."""
        return self._set(error_classifier=classifier)

    def http_client(self, client: httpx2.AsyncClient) -> Self:
        """The HTTP client to send through (Java's ``webClient`` and ``connector``)."""
        return self._set(client=client)

    def verify(self, verify: bool | str | ssl.SSLContext) -> Self:
        """How the server's certificate is checked. ``True`` (the default) checks it against the
        operating system's trust store, as the .NET client does, so a company CA installed on
        the machine is trusted; the Java client uses the JVM's trust store instead. That's
        httpx2's default: ``truststore`` on Windows and macOS, OpenSSL's system CA files on
        Linux, and ``SSL_CERT_FILE`` or ``SSL_CERT_DIR`` instead when either is set. A path
        is a CA bundle (a PEM file, or a directory of them) to check it against instead, an
        ``ssl.SSLContext`` is used as it is, and ``False`` doesn't check it."""
        return self._set(verify=verify)

    def check_capabilities(self, check: bool) -> Self:
        """Whether a request is checked against the server's ``$metadata`` before it's sent, and
        refused with a :class:`~skipcheck_tm1.errors.Tm1UnsupportedOperationError` if the server
        doesn't define what it needs. On unless set."""
        return self._set(check_capabilities=check)

    def support_mode(self, mode: Tm1SupportMode) -> Self:
        """How the session holds calls to what the server's version does: a call the server would
        refuse anyway is refused before it's sent, and one it would accept and then drop or answer
        with nothing is sent with a warning. See :class:`~skipcheck_tm1.version.Tm1SupportMode`;
        ``WARN`` unless set. :meth:`AsyncTm1Session.with_support_mode` changes it for a view."""
        return self._set(support_mode=mode)

    def on_warning(self, listener: Callable[[Tm1SupportWarning], None]) -> Self:
        """Who hears the session's support warnings, beyond the log, which gets one line per
        feature per session: ``listener`` hears each warning of each call, before it's sent. A
        listener that raises is logged, and the call goes on.
        :meth:`AsyncTm1Session.with_on_warning` changes it for a view."""
        return self._set(on_warning=listener)

    def clock(self, clock: Callable[[], float]) -> Self:
        """The clock refused logins are timed by, in seconds (Java's ``nanoTime``): tests pass
        one they move."""
        return self._set(clock=clock)

    def base_url_or_unset(self) -> str:
        """The server, for messages: the base URL or address set, or a placeholder."""
        return str(self._settings.get("base_url") or self._settings.get("address") or "(no server set)")

    def build(self) -> AsyncTm1Session:
        """The session. Nothing is sent to TM1 until the first request."""
        return AsyncTm1Session(**self._settings)


def _function_parameters(path: str, operation: Tm1Operation) -> set[str]:
    """Parameter names written inside the function call segment matching ``operation``."""
    bare = path.split("?", 1)[0]
    for segment in reversed(bare.split("/")):
        open_idx = segment.find("(")
        if open_idx <= 0 or not segment.endswith(")"):
            continue
        call = segment[:open_idx]
        if call != operation.name and call != operation.import_name:
            continue
        inner = segment[open_idx + 1 : -1]
        if not inner:
            return set()
        names: set[str] = set()
        quoted = False
        start = 0
        for i in range(len(inner) + 1):
            ch = inner[i] if i < len(inner) else ","
            if ch == "'":
                quoted = not quoted
            elif ch == "," and not quoted:
                eq = inner.find("=", start, i)
                if eq > start:
                    names.add(inner[start:eq].strip())
                start = i + 1
        return names
    return set()
