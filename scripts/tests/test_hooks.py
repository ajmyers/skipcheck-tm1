# SPDX-License-Identifier: Apache-2.0

"""The git hooks (.githooks/), run in repositories made for the test. They need bash and git, as
the hooks do; the builds and formatters the hooks call are stood in for by small scripts."""

from __future__ import annotations

import shutil
import stat
import subprocess
from pathlib import Path

import pytest
from conftest import REPO, clean_environment, git

HOOKS = REPO / ".githooks"
ZERO = "0" * 40
LINE = "# SPDX-License-Identifier: Apache-2.0"

pytestmark = pytest.mark.skipif(
    shutil.which("bash") is None, reason="the hooks are bash scripts"
)


def script(path: Path, body: str) -> None:
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_text("#!/bin/sh\n" + body, encoding="utf-8")
    path.chmod(path.stat().st_mode | stat.S_IXUSR)


def hook(
    name: str, repository: Path, *arguments: str, stdin: str = "", **environment: str
) -> subprocess.CompletedProcess[str]:
    return subprocess.run(
        ["bash", str(repository / ".githooks" / name), *arguments],
        cwd=repository,
        env=clean_environment(**environment),
        input=stdin,
        capture_output=True,
        text=True,
        check=False,
    )


@pytest.fixture
def project(repository: Path) -> Path:
    """A repository with this one's hooks and license script, and one commit."""
    shutil.copytree(HOOKS, repository / ".githooks")
    (repository / "scripts").mkdir()
    shutil.copy(REPO / "scripts" / "license-headers.py", repository / "scripts")
    (repository / "README.md").write_text("A project\n", encoding="utf-8")
    git(repository, "add", "README.md")
    git(repository, "commit", "-q", "-m", "Start")
    return repository


# commit-msg


def test_commit_msg_refuses_a_message_that_breaks_the_rules(project: Path) -> None:
    message = project / "message"
    message.write_text("add a thing\n", encoding="utf-8")
    refused = hook("commit-msg", project, str(message))
    assert (
        refused.returncode == 1 and "doesn't follow the conventions" in refused.stderr
    )
    message.write_text(
        "Add a thing\n\nSo that there is one.\n\nRefs: #1\n", encoding="utf-8"
    )
    assert hook("commit-msg", project, str(message)).returncode == 0


# pre-commit


def staged(repository: Path, name: str) -> str:
    return git(repository, "show", f":{name}")


def test_pre_commit_adds_the_license_line_to_what_is_staged(project: Path) -> None:
    (project / "tool.sh").write_text("#!/bin/sh\nexit 0\n", encoding="utf-8")
    git(project, "add", "tool.sh")
    result = hook("pre-commit", project)
    assert result.returncode == 0, result.stderr
    assert staged(project, "tool.sh") == f"#!/bin/sh\n{LINE}\n\nexit 0"
    # What was staged before it changed anything can be had back
    assert (
        git(project, "show", "refs/format-hook/backup:tool.sh") == "#!/bin/sh\nexit 0"
    )


def test_pre_commit_leaves_a_file_with_unstaged_changes_too(project: Path) -> None:
    file = project / "tool.sh"
    file.write_text("#!/bin/sh\nexit 0\n", encoding="utf-8")
    git(project, "add", "tool.sh")
    file.write_text("#!/bin/sh\nexit 1\n", encoding="utf-8")
    result = hook("pre-commit", project)
    assert result.returncode == 0 and "leaving tool.sh as staged" in result.stderr
    assert staged(project, "tool.sh") == "#!/bin/sh\nexit 0"
    assert file.read_text(encoding="utf-8") == "#!/bin/sh\nexit 1\n"


@pytest.mark.parametrize("variable", ["SKIP_FORMAT_HOOK", "CI", "GITHUB_ACTIONS"])
def test_pre_commit_does_nothing_when_told_to_skip_or_in_ci(
    project: Path, variable: str
) -> None:
    (project / "tool.sh").write_text("#!/bin/sh\nexit 0\n", encoding="utf-8")
    git(project, "add", "tool.sh")
    assert hook("pre-commit", project, **{variable: "1"}).returncode == 0
    assert staged(project, "tool.sh") == "#!/bin/sh\nexit 0"


def test_pre_commit_refuses_when_a_formatter_cant_run(
    project: Path, tmp_path: Path
) -> None:
    # A dotnet that fails, first on the path: CSharpier can't be found or restored
    script(tmp_path / "bin" / "dotnet", "exit 1\n")
    (project / "dotnet").mkdir()
    (project / "dotnet" / "A.cs").write_text(
        "// SPDX-License-Identifier: Apache-2.0\n\nclass A { }\n", encoding="utf-8"
    )
    git(project, "add", "dotnet/A.cs")
    environment = clean_environment()
    result = hook(
        "pre-commit", project, PATH=f"{tmp_path / 'bin'}:{environment['PATH']}"
    )
    assert result.returncode == 1
    assert (
        "CSharpier isn't installed" in result.stderr
        and "commit refused: .NET" in result.stderr
    )


def test_pre_commit_leaves_a_merge_alone(project: Path) -> None:
    (project / "tool.sh").write_text("#!/bin/sh\nexit 0\n", encoding="utf-8")
    git(project, "add", "tool.sh")
    (project / ".git" / "MERGE_HEAD").write_text(
        git(project, "rev-parse", "HEAD") + "\n", encoding="utf-8"
    )
    assert hook("pre-commit", project).returncode == 0
    assert staged(project, "tool.sh") == "#!/bin/sh\nexit 0"


# pre-push: the build is ./gradlew build -x test, here a script that fails in a commit that has a file named BROKEN


def commit(repository: Path, name: str, message: str) -> str:
    (repository / name).write_text(message + "\n", encoding="utf-8")
    git(repository, "add", name)
    git(repository, "commit", "-q", "-m", message)
    return git(repository, "rev-parse", "HEAD")


@pytest.fixture
def built(repository: Path) -> Path:
    """A repository whose ./gradlew passes unless the commit has a file named BROKEN. The hook is
    run from this repository's .githooks, not committed there, as a clone's hooks aren't."""
    shutil.copytree(HOOKS, repository / ".githooks")
    (repository / ".git" / "info").mkdir(exist_ok=True)
    (repository / ".git" / "info" / "exclude").write_text(
        ".githooks/\n", encoding="utf-8"
    )
    script(
        repository / "gradlew",
        '[ ! -f BROKEN ] || { echo "BROKEN is here"; exit 1; }\n',
    )
    git(repository, "add", "gradlew")
    git(repository, "commit", "-q", "-m", "Add the build")
    return repository


def push(
    repository: Path, local: str, remote: str = ZERO, **environment: str
) -> subprocess.CompletedProcess[str]:
    return hook(
        "pre-push",
        repository,
        "origin",
        "git@example.invalid:x.git",
        stdin=f"refs/heads/main {local} refs/heads/main {remote}\n",
        **environment,
    )


def test_pre_push_builds_only_the_newest_commit_the_remote_lacks(
    built: Path,
) -> None:
    base = git(built, "rev-parse", "HEAD")
    commit(built, "a", "First")
    tip = commit(built, "b", "Second")
    result = push(built, tip, base)
    assert result.returncode == 0, result.stderr
    assert "building the newest commit of 1 branch(es), without tests" in result.stderr
    assert "Second" in result.stderr and "First" not in result.stderr
    # It built in a worktree of its own, and left none behind
    assert git(built, "worktree", "list").count("\n") == 0
    assert git(built, "status", "--porcelain") == ""


def test_pre_push_refuses_a_push_whose_newest_commit_doesnt_build(built: Path) -> None:
    base = git(built, "rev-parse", "HEAD")
    broken = commit(built, "BROKEN", "Break the build")
    result = push(built, broken, base)
    assert result.returncode == 1
    assert (
        "commit 1 of 1 doesn't build" in result.stderr
        and "Break the build" in result.stderr
    )
    assert "BROKEN is here" in result.stderr and "push refused" in result.stderr
    # A commit before the newest is not built: CI builds and tests the pull request
    git(built, "rm", "-q", "BROKEN")
    git(built, "commit", "-q", "-m", "Mend the build")
    mended = push(built, git(built, "rev-parse", "HEAD"), base)
    assert mended.returncode == 0, mended.stderr
    assert "Break the build" not in mended.stderr


def test_pre_push_builds_without_the_tests(built: Path) -> None:
    script(
        built / "gradlew",
        'case " $* " in *" build -x test "*) exit 0 ;; *) echo "ran: $*"; exit 1 ;; esac\n',
    )
    git(built, "add", "gradlew")
    base = git(built, "rev-parse", "HEAD")
    tip = commit(built, "a", "First")
    result = push(built, tip, base)
    assert result.returncode == 0, result.stderr


def test_pre_push_builds_with_no_tm1_settings(built: Path) -> None:
    # A TM1 source or a running TM1 (TM1_URL, which Java's live tests take now) would turn the
    # TM1 tests on in ./gradlew build, against a real server, once per commit
    script(
        built / "gradlew",
        'if env | grep -q "^TM1_"; then echo "TM1 settings reached the build: $(env | grep "^TM1_" | cut -d= -f1)"; exit 1; fi\n',
    )
    git(built, "add", "gradlew")
    base = git(built, "rev-parse", "HEAD")
    tip = commit(built, "a", "First")
    settings = {
        "TM1_HOME_DIR": "/somewhere",
        "TM1_URL": "http://tm1:8010/api/v1/",
        "TM1_USER": "admin",
        "TM1_PASSWORD": "apple",
        "TM1_NAMESPACE": "LDAP",
        "TM1_VERIFY": "false",
    }
    result = push(built, tip, base, **settings)
    assert result.returncode == 0, result.stderr


def test_pre_push_builds_nothing_for_a_deleted_branch_or_in_ci(built: Path) -> None:
    broken = commit(built, "BROKEN", "Break the build")
    deleted = hook(
        "pre-push",
        built,
        "origin",
        "url",
        stdin=f"(delete) {ZERO} refs/heads/gone {broken}\n",
    )
    assert deleted.returncode == 0 and "building" not in deleted.stderr
    assert push(built, broken, CI="true").returncode == 0


def test_pre_push_checks_the_other_clients_layout_only_when_the_push_touches_them(
    built: Path, tmp_path: Path
) -> None:
    base = git(built, "rev-parse", "HEAD")
    # A ruff that refuses everything, first on the path
    script(
        tmp_path / "bin" / "ruff",
        '[ "$1" = --version ] && exit 0; echo "would reformat"; exit 1\n',
    )
    path = f"{tmp_path / 'bin'}:{clean_environment()['PATH']}"
    untouched = commit(built, "notes.txt", "Add notes")
    assert push(built, untouched, base, PATH=path).returncode == 0
    (built / "python").mkdir()
    touched = commit(built, "python/x.py", "Add Python")
    result = push(built, touched, untouched, PATH=path)
    assert result.returncode == 1
    assert (
        "fails a layout, lint or license line check" in result.stderr
        and "would reformat" in result.stderr
    )
    # A client touched earlier in the push still counts when the newest commit touches nothing
    later = commit(built, "more-notes.txt", "Add more notes")
    assert push(built, later, untouched, PATH=path).returncode == 1
    assert push(built, later, touched, PATH=path).returncode == 0
