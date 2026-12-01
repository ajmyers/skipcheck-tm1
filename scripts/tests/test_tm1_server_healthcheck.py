# SPDX-License-Identifier: Apache-2.0

"""docker/tm1-server's health check, against a stand-in for TM1's REST API that, as TM1 does, opens a
session for every request that doesn't bring one back in its TM1SessionId cookie (even for $metadata,
which needs no login, and for a 401). The check runs every 10 s for the life of a container, so it
has to keep one session rather than open one each time (#447). The real curl runs, through a shim on
PATH that sends it to the stand-in's port rather than 8010 (still at localhost, over http, as with
the default UseSSL=F), and keeps its cookie jar in the test's folder rather than /tmp."""

from __future__ import annotations

import os
import shlex
import shutil
import subprocess
import threading
from collections.abc import Iterator
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path

import pytest
from conftest import REPO

CHECK = REPO / "docker" / "tm1-server" / "docker" / "healthcheck.sh"
JAR = "/tmp/tm1-healthcheck-cookies"

pytestmark = pytest.mark.skipif(
    shutil.which("curl") is None or shutil.which("sh") is None or Path("/tmp/tm1-role").exists(),
    reason="needs curl and sh, and no /tmp/tm1-role (a tm1-server container's own)",
)


class FakeTm1:
    """Answers $metadata with a status, opening a session for every request without a known one."""

    def __init__(self) -> None:
        self.sessions: set[str] = set()
        self.opened = 0
        self.status = 200
        self.secure = False
        fake = self

        class Handler(BaseHTTPRequestHandler):
            def do_GET(self) -> None:  # noqa: N802 (http.server's name)
                sent = None
                for part in (self.headers.get("Cookie") or "").split(";"):
                    name, _, value = part.strip().partition("=")
                    if name == "TM1SessionId":
                        sent = value
                self.send_response(fake.status if self.path == "/api/v1/$metadata" else 404)
                if sent not in fake.sessions:
                    fake.opened += 1
                    session = f"session{fake.opened}"
                    fake.sessions.add(session)
                    secure = "; Secure" if fake.secure else ""
                    self.send_header("Set-Cookie", f"TM1SessionId={session}; Path=/api/; HttpOnly{secure}")
                self.send_header("Content-Length", "0")
                self.end_headers()

            def log_message(self, *args: object) -> None:
                pass

        self.server = ThreadingHTTPServer(("127.0.0.1", 0), Handler)
        self.port = self.server.server_address[1]

    def forget(self) -> None:
        """As a restarted TM1 does: the sessions it handed out are gone."""
        self.sessions.clear()


@pytest.fixture
def tm1() -> Iterator[FakeTm1]:
    fake = FakeTm1()
    thread = threading.Thread(target=fake.server.serve_forever, daemon=True)
    thread.start()
    yield fake
    fake.server.shutdown()
    fake.server.server_close()


def check(tm1: FakeTm1, tmp_path: Path, jar: Path | None = None, env: dict[str, str] | None = None) -> int:
    """Runs the health check, with curl sent to the fake and its jar moved into tmp_path."""
    jar = jar or tmp_path / "cookies"
    shim = tmp_path / "bin"
    shim.mkdir(exist_ok=True)
    curl = shim / "curl"
    curl.write_text(
        "#!/bin/sh\n"
        "for a; do\n"
        '  shift\n'
        '  case "$a" in\n'
        f'    {JAR}) a="$SHIM_JAR" ;;\n'
        '    *://localhost:8010/*) a="http://localhost:$SHIM_PORT/${a#*://localhost:8010/}" ;;\n'
        "  esac\n"
        '  set -- "$@" "$a"\n'
        "done\n"
        f'exec {shlex.quote(str(shutil.which("curl")))} "$@"\n'
    )
    curl.chmod(0o755)
    env = {**os.environ, **(env or {}), "PATH": f"{shim}{os.pathsep}{os.environ['PATH']}", "SHIM_PORT": str(tm1.port), "SHIM_JAR": str(jar)}
    return subprocess.run(["sh", str(CHECK)], env=env, timeout=60).returncode


def test_keeps_one_session_however_often_it_runs(tm1: FakeTm1, tmp_path: Path) -> None:
    for _ in range(5):
        assert check(tm1, tmp_path) == 0
    assert len(tm1.sessions) == 1, "a session for every run"
    assert (tmp_path / "cookies").exists(), "the shim didn't move the jar: the script's path changed?"


def test_opens_one_new_session_when_tm1_has_forgotten_its_own(tm1: FakeTm1, tmp_path: Path) -> None:
    assert check(tm1, tmp_path) == 0
    tm1.forget()  # a restarted TM1, with the jar left from before
    for _ in range(3):
        assert check(tm1, tmp_path) == 0
    assert len(tm1.sessions) == 1


def test_healthy_when_the_jar_cant_be_written(tm1: FakeTm1, tmp_path: Path) -> None:
    jar = tmp_path / "missing" / "cookies"
    for _ in range(3):
        assert check(tm1, tmp_path, jar) == 0
    assert not jar.exists()
    assert tm1.opened == 3, "a session per run, as before"


def test_unhealthy_unless_tm1_answers_200(tm1: FakeTm1, tmp_path: Path) -> None:
    tm1.status = 401
    assert check(tm1, tmp_path) == 1
    tm1.status = 503
    assert check(tm1, tmp_path) == 1

def test_returns_a_secure_cookie_over_http_to_localhost(tm1: FakeTm1, tmp_path: Path) -> None:
    # Were TM1 to mark its cookie Secure with UseSSL=F, curl must still send it back: it counts
    # localhost as secure
    tm1.secure = True
    for _ in range(3):
        assert check(tm1, tmp_path) == 0
    assert tm1.opened == 1


def test_goes_around_a_proxy_in_the_environment(tm1: FakeTm1, tmp_path: Path) -> None:
    dead = "http://127.0.0.1:9"
    proxies = {name: dead for name in ("http_proxy", "HTTP_PROXY", "https_proxy", "HTTPS_PROXY", "all_proxy", "ALL_PROXY")}
    proxies.update(no_proxy="", NO_PROXY="")
    assert check(tm1, tmp_path, env=proxies) == 0
    assert tm1.opened == 1
