# SPDX-License-Identifier: Apache-2.0

"""LogService against a real TM1: a port of the Java client's LogServiceTm1Test."""

from __future__ import annotations

import asyncio
import threading
import time
from datetime import UTC, datetime, timedelta
from typing import Any

import pytest

from skipcheck_tm1 import ODataQuery, Tm1Client
from skipcheck_tm1._generated.operations import Tm1Operations
from skipcheck_tm1.model import ProcessCreate, UserCreate

from .conftest import CONFIGURED, REASON, async_client, client
from .support import assume_supports_parameter, assume_v11, is_v12

pytestmark = pytest.mark.skipif(not CONFIGURED, reason=REASON)


def test_reads_the_message_log(tm1: Tm1Client) -> None:
    assume_v11(tm1, "TM1 v12 does not populate MessageLogEntries")
    first = tm1.logs.message_log_entries(ODataQuery.none().top(20))
    assert first
    assert any(e.time_stamp is None for e in first), "an entry without a time reads as None rather than failing"
    again = tm1.logs.message_log_entries(ODataQuery.none().top(1))[0]
    assert again.message == first[0].message
    assert again.id != first[0].id, "an ID numbers the entry within its response"
    newest = tm1.logs.message_log(True, ODataQuery.none().top(3))
    assert len(newest) == 3
    assert newest[0].time_stamp >= newest[2].time_stamp


def test_follows_the_message_log_without_repeating(tm1: Tm1Client) -> None:
    assume_v11(tm1, "TM1 v12 does not populate MessageLogEntries")

    def logins() -> None:
        for _ in range(2):
            time.sleep(1.5)
            with client() as c:
                c.cubes.list()

    threading.Thread(target=logins, daemon=True).start()
    seen: list[Any] = []
    tail = tm1.logs.tail_message_log(0.3)
    deadline = time.monotonic() + 6
    for entry in tail:
        seen.append(entry)
        if time.monotonic() > deadline or sum("Login Success" in (e.message or "") for e in seen) >= 2:
            break
    tail.close()
    assert sum("Login Success" in (e.message or "") for e in seen) >= 2
    distinct = {f"{e.time_stamp} {e.thread_id} {e.session_id} {e.message}" for e in seen}
    assert len(distinct) == len(seen), "no entry twice, though each poll returns them all again"


def test_reads_the_transaction_and_audit_logs(tm1: Tm1Client) -> None:
    assume_v11(tm1, "TM1 v12 leaves TransactionLogEntries empty unless LegacyTransactionLog is set")
    assert tm1.logs.transaction_log_entries(ODataQuery.none().top(5))
    assert all(e.status_message is None for e in tm1.logs.transaction_log(True, True, ODataQuery.none().top(5)))
    assert tm1.logs.audit_log_entries(ODataQuery.none().expand("AuditDetails").top(5)) == [], "the audit log is off on the test server"


def test_tails_the_transaction_log_from_a_start_time(tm1: Tm1Client) -> None:
    assume_supports_parameter(tm1, Tm1Operations.TAIL_TRANSACTION_LOG, "StartTime")
    start = datetime.now(UTC) - timedelta(minutes=1)

    async def watch() -> None:
        async with async_client() as aclient:
            tail = aclient.logs.tail_transaction_log(0.3, start)
            try:
                await asyncio.wait_for(anext(tail), timeout=1.0)
            except (TimeoutError, StopAsyncIteration):
                pass
            finally:
                await tail.aclose()

    asyncio.run(watch())


def test_reads_a_passwords_hash_that_isnt_utf8_as_replacement_characters(tm1: Tm1Client, name: str) -> None:
    assume_v11(tm1, "TM1 v12 does not store native password hashes in TransactionLogEntries")
    tm1.users.create(UserCreate.builder().name(name).password("pw").build())
    try:
        newest = tm1.logs.transaction_log(True, True, ODataQuery.none().top(50))
        # The password's hash, which TM1 sends as bytes that aren't UTF-8
        [entry] = [e for e in newest if e.cube == "}ClientProperties" and "PASSWORD" in e.tuple and name in e.tuple]
        assert chr(0xFFFD) in str(entry.new_value)
    finally:
        tm1.users.delete(name)


def test_reads_a_process_error_log(tm1: Tm1Client, name: str) -> None:
    # Through the generated API, so this doesn't depend on ProcessService
    tm1.api.processes.create(ProcessCreate.builder().name(name).prolog_procedure("ProcessError;\n").build())
    try:
        result = tm1.api.processes[name].execute_with_return(query=ODataQuery.none().expand("ErrorLogFile"))
        filename = result.error_log_file.filename
        assert any(f.filename == filename for f in tm1.logs.error_log_files())
        assert tm1.logs.error_log_file(filename).filename == filename
        content = tm1.logs.error_log_content(filename)
        if is_v12(tm1):
            assert content.startswith("{"), "JSONL without BOM"
        else:
            assert content.startswith("Error:"), "without the byte order mark"
        assert "ProcessError" in content
    finally:
        tm1.api.processes[name].delete()
