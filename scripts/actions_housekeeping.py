#!/usr/bin/env python3
"""Deletes old GitHub Actions workflow runs. Without --delete it only counts them.

  actions_housekeeping.py                               dry run: what would be deleted
  actions_housekeeping.py --delete                      delete, can be run again after a stop
  actions_housekeeping.py --delete --max-deletes 700 --max-minutes 30

A run is deleted when it is completed and too old:
  green (success)          older than 30 days; the newest 1 is kept
  red (every other result) older than 7 days; the newest 3 are kept
"Newest" counts per workflow and branch, and only for a branch or tag that still exists. A run that
is not completed, or has a result that the script does not know, is never deleted. The age counts from
created_at. A workflow_run run (SonarCloud) reports develop as its head_branch, so all these runs of a
workflow share one group. The newest runs are deleted first, so that old runs that cannot be deleted
do not block the others.

Exit code 0: done, also when --max-deletes or --max-minutes stopped it. 1: a delete failed. 2: GitHub
did not answer in full, so nothing was deleted; or the script crashed or was interrupted, maybe after
some deletes (the count line says how many). 64: wrong arguments.
"""

import argparse
import json
import math
import os
import re
import signal
import subprocess
import sys
import time
from collections import Counter
from dataclasses import dataclass
from datetime import UTC, datetime, timedelta


@dataclass(frozen=True)
class Rule:
    name: str
    conclusions: frozenset
    max_age: timedelta
    keep: int


RULES = (
    Rule("green", frozenset({"success"}), timedelta(days=30), 1),
    Rule("red", frozenset({"failure", "timed_out", "startup_failure", "cancelled", "skipped",
                           "action_required", "neutral", "stale"}), timedelta(days=7), 3),
)
# The script's own pacing, not a rule from GitHub: it protects the GITHUB_TOKEN budget that is shared
# repository-wide (1000 requests per hour).
PAUSE_SECONDS = 1.0
MAX_WAITS = 6
MAX_FAILURES_IN_A_ROW = 5
PROGRESS_EVERY = 100
# A list call is rerun from scratch when the call itself fails; a bad answer is never tried again.
LIST_ATTEMPTS = 3
LIST_RETRY_SECONDS = 5.0
REPOSITORY_PATTERN = r"[A-Za-z0-9_.-]+/[A-Za-z0-9_.-]+"


class NoAnswer(Exception):
    """GitHub did not give the full data, so nothing may be deleted."""


class CallFailed(NoAnswer):
    """The `gh` call itself failed, so no answer arrived at all; such a call can be tried again."""


class Stop(Exception):
    """No further delete may be sent now."""

    def __init__(self, reason, failed):
        super().__init__(reason)
        self.failed = failed


@dataclass(frozen=True)
class Run:
    id: int
    workflow: int
    branch: str | None
    status: str
    conclusion: str | None
    created: datetime


@dataclass(frozen=True)
class Response:
    status: int | None
    headers: dict
    text: str


def gh(*arguments, timeout):
    try:
        return subprocess.run(["gh", *arguments], check=False, capture_output=True, encoding="utf-8",
                              errors="replace", timeout=timeout)
    except (OSError, subprocess.TimeoutExpired) as error:
        raise CallFailed(f"gh did not run: {error}") from error


def answer_of(*arguments, what):
    done = gh(*arguments, timeout=900)
    if done.returncode != 0:
        raise CallFailed(f"{what}: {done.stderr.strip() or 'gh failed without a text'}")
    return done.stdout


def list_answer_of(*arguments, what):
    """The answer of one whole list call, tried again when the call itself fails.

    A `CallFailed` is transient, so the whole call is rerun from scratch. An answer that arrived in
    full is a plain `NoAnswer` and is never retried: it is wrong, and repeating it changes nothing.
    """
    for attempt in range(1, LIST_ATTEMPTS + 1):
        try:
            return answer_of(*arguments, what=what)
        except CallFailed as error:
            if attempt == LIST_ATTEMPTS:
                raise
            print(f"{error}; trying again in {LIST_RETRY_SECONDS:.0f} s "
                  f"(attempt {attempt + 1} of {LIST_ATTEMPTS})", file=sys.stderr, flush=True)
            time.sleep(LIST_RETRY_SECONDS)


def pages_of(path, what):
    """All pages of a list. `gh` fails as a whole when one page fails."""
    text = list_answer_of("api", "--paginate", "--slurp", path, what=what)
    try:
        pages = json.loads(text)
    except ValueError as error:
        raise NoAnswer(f"{what}: the answer of gh is not readable") from error
    if not isinstance(pages, list) or not pages:
        raise NoAnswer(f"{what}: the answer of gh has no pages")
    return pages


def load_runs(repository):
    pages = pages_of(f"repos/{repository}/actions/runs?per_page=100", "runs")
    try:
        total = pages[0]["total_count"]
        parsed = [Run(int(item["id"]), item["workflow_id"], item["head_branch"], item["status"],
                      item["conclusion"], datetime.fromisoformat(item["created_at"]))
                  for page in pages for item in page["workflow_runs"]]
    except (KeyError, TypeError, ValueError) as error:
        raise NoAnswer(f"runs: unexpected answer ({type(error).__name__}: {error})") from error
    # A new run moves the others to later pages, so one run can come twice.
    runs = {run.id: run for run in parsed}
    if len(runs) < total:
        raise NoAnswer(f"runs: the list is partial, {len(runs)} of {total}; a run may have been "
                       "deleted while reading, run the script again")
    return list(runs.values())


def load_names(repository, kind):
    pages = pages_of(f"repos/{repository}/{kind}?per_page=100", kind)
    try:
        return {item["name"] for page in pages for item in page}
    except (KeyError, TypeError) as error:
        raise NoAnswer(f"{kind}: unexpected answer") from error


def load(repository):
    """The runs first: a branch that is made after that has no old run in the list."""
    runs = load_runs(repository)
    branches = load_names(repository, "branches")
    if not branches:
        raise NoAnswer("branches: GitHub named no branch")
    return runs, branches | load_names(repository, "tags")


def select(runs, refs, now):
    """For each rule: all runs of its colour, and those of them to delete."""
    selected = {}
    for rule in RULES:
        matching = sorted(
            (run for run in runs if run.status == "completed" and run.conclusion in rule.conclusions),
            key=lambda run: (run.created, run.id), reverse=True,
        )
        newer = Counter()
        delete = []
        for run in matching:
            pair = (run.workflow, run.branch)
            kept_as_newest = run.branch in refs and newer[pair] < rule.keep
            newer[pair] += 1
            if not kept_as_newest and now - run.created > rule.max_age:
                delete.append(run)
        selected[rule.name] = (matching, delete)
    return selected


def summary(runs, selected):
    lines = [f"{'':6}{'total':>8}{'delete':>8}{'stay':>8}"]
    for name, (matching, delete) in selected.items():
        lines.append(f"{name:6}{len(matching):8}{len(delete):8}{len(matching) - len(delete):8}")
    other = len(runs) - sum(len(matching) for matching, _ in selected.values())
    lines.append(f"not completed or unknown result, never deleted: {other}")
    return "\n".join(lines)


def parse_response(done):
    """The answer of `gh api --include`: status line, headers, an empty line, the body.

    GitHub ends the header lines and the empty line with a carriage return and a newline; the split
    accepts a plain newline too.
    """
    parts = re.split(r"\r?\n\r?\n", done.stdout, maxsplit=1)
    head = parts[0]
    body = parts[1] if len(parts) > 1 else ""
    first, *lines = head.split("\n")
    match = re.match(r"HTTP/\S+ (\d{3})", first)
    headers = {name.lower(): value.strip() for name, separator, value in
               (line.partition(":") for line in lines) if separator}
    text = f"{body.strip()} {done.stderr.strip()}".strip()
    return Response(int(match[1]) if match else None, headers, text)


def delete_once(repository, run_id):
    try:
        done = gh("api", "--include", "--method", "DELETE", f"repos/{repository}/actions/runs/{run_id}",
                  timeout=60)
    except NoAnswer as error:
        return Response(None, {}, str(error))
    return parse_response(done)


def header_number(response, name):
    """The number in a header, or None when the header is missing or unreadable."""
    try:
        value = float(response.headers[name])
    except (KeyError, ValueError):
        return None
    return value if math.isfinite(value) and value >= 0 else None


def rate_limit_wait(response, attempt):
    """Seconds to wait when the answer is a rate limit, else None."""
    if response.status not in (403, 429):
        return None
    retry_after = header_number(response, "retry-after")
    if retry_after is not None:
        return retry_after
    used_up = response.headers.get("x-ratelimit-remaining") == "0"
    reset = header_number(response, "x-ratelimit-reset")
    if used_up and reset is not None:
        return max(reset - time.time(), 0) + 1
    if used_up or response.status == 429 or "rate limit" in response.text.lower():
        return 60.0 * 2**attempt
    return None


def delete_run(repository, run_id, deadline):
    """The answer to the delete, after the waits that GitHub asks for."""
    for attempt in range(MAX_WAITS + 1):
        response = delete_once(repository, run_id)
        wait = rate_limit_wait(response, attempt)
        if wait is None:
            return response
        if attempt == MAX_WAITS:
            raise Stop(f"still rate limited after {MAX_WAITS} waits", failed=True)
        if time.monotonic() + wait >= deadline:
            raise Stop(f"rate limit: the wait of {wait:.0f} s ends after --max-minutes", failed=False)
        print(f"rate limit: waiting {wait:.0f} s", flush=True)
        time.sleep(wait)


def delete_runs(repository, runs, max_deletes, deadline):
    """Deletes the runs, newest first. Returns False when a delete failed.

    The count line is printed however the deletes end.
    """
    counts = Counter()
    failed_in_a_row = 0
    stopped_by_failure = False
    try:
        for run in sorted(runs, key=lambda run: (run.created, run.id), reverse=True):
            done = counts.total()
            if done >= max_deletes:
                raise Stop("--max-deletes is reached", failed=False)
            if done:
                time.sleep(PAUSE_SECONDS)
            if time.monotonic() >= deadline:
                raise Stop("--max-minutes is reached", failed=False)
            response = delete_run(repository, run.id, deadline)
            if response.status in (204, 404):
                counts["deleted" if response.status == 204 else "already gone"] += 1
                failed_in_a_row = 0
            else:
                counts["failed"] += 1
                failed_in_a_row += 1
                print(f"delete of run {run.id} failed: {response.status} {response.text}",
                      file=sys.stderr, flush=True)
                if failed_in_a_row == MAX_FAILURES_IN_A_ROW:
                    raise Stop(f"{MAX_FAILURES_IN_A_ROW} deletes failed in a row", failed=True)
            if counts.total() % PROGRESS_EVERY == 0:
                print(f"progress: {counts.total()} of {len(runs)}, {counts_text(counts)}", flush=True)
    except Stop as stop:
        print(f"stopped: {stop}")
        stopped_by_failure = stop.failed
    finally:
        left = len(runs) - counts["deleted"] - counts["already gone"]
        print(f"{counts_text(counts)}, left for another run {left}", flush=True)
    return not (counts["failed"] or stopped_by_failure)


def counts_text(counts):
    return ", ".join(f"{name} {counts[name]}" for name in ("deleted", "already gone", "failed"))


def is_repository(name):
    """True for OWNER/NAME. `.` and `..` would change the path of a request."""
    return bool(re.fullmatch(REPOSITORY_PATTERN, name)) and not {".", ".."} & set(name.split("/"))


def repository_name(argument):
    name = argument or os.environ.get("GITHUB_REPOSITORY")
    if not name:
        text = answer_of("repo", "view", "--json", "nameWithOwner", "--jq", ".nameWithOwner",
                         what="repository")
        name = text.strip()
    if not is_repository(name):
        raise NoAnswer(f"repository: `{name}` is not OWNER/NAME")
    return name


class Parser(argparse.ArgumentParser):
    def error(self, message):
        self.print_usage(sys.stderr)
        print(f"{self.prog}: {message}", file=sys.stderr)
        sys.exit(64)


def repository_argument(text):
    if not is_repository(text):
        raise argparse.ArgumentTypeError(f"`{text}` is not OWNER/NAME")
    return text


def positive_int(text):
    if not re.fullmatch(r"[0-9]+", text) or int(text) == 0:
        raise argparse.ArgumentTypeError(f"`{text}` is not a whole number above 0")
    return int(text)


def positive_minutes(text):
    try:
        value = float(text)
    except ValueError:
        value = math.nan
    if not (math.isfinite(value) and value > 0):
        raise argparse.ArgumentTypeError(f"`{text}` is not a number above 0")
    return value


def arguments():
    # Without allow_abbrev=False a mistyped or short option such as `--del` would delete.
    parser = Parser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter,
                    allow_abbrev=False)
    parser.add_argument("--repo", type=repository_argument,
                        help="OWNER/NAME; default: GITHUB_REPOSITORY, else the repository of this folder")
    parser.add_argument("--delete", action="store_true", help="delete; without it, only count")
    parser.add_argument("--max-deletes", type=positive_int, default=math.inf,
                        help="stop after so many delete attempts (a failed or already-gone answer "
                             "consumes one too)")
    parser.add_argument("--max-minutes", type=positive_minutes, default=math.inf,
                        help="send no delete after this time, counted from the start")
    return parser.parse_args()


def housekeeping(args):
    deadline = time.monotonic() + args.max_minutes * 60
    repository = repository_name(args.repo)
    print(f"reading {repository}", flush=True)
    runs, refs = load(repository)
    selected = select(runs, refs, datetime.now(UTC))
    print(f"{repository}: {len(runs)} runs, {len(refs)} branch and tag names")
    print(summary(runs, selected), flush=True)
    if not args.delete:
        print("dry run: nothing was deleted. Add --delete to delete.")
        return 0
    to_delete = [run for _, delete in selected.values() for run in delete]
    return 0 if delete_runs(repository, to_delete, args.max_deletes, deadline) else 1


def interrupt(signal_number, frame):
    """SIGTERM ends the script as Ctrl+C does, so that the count line is printed."""
    raise KeyboardInterrupt


def main():
    args = arguments()
    try:
        signal.signal(signal.SIGTERM, interrupt)
        # Output to a pipe on Windows is not UTF-8 by default, and an error text holds any character.
        sys.stdout.reconfigure(encoding="utf-8", errors="backslashreplace")
        return housekeeping(args)
    except NoAnswer as error:
        print(f"No result, nothing was deleted: {error}", file=sys.stderr)
    except KeyboardInterrupt:
        print("Interrupted. Run the script again to go on.", file=sys.stderr)
    except Exception as error:  # noqa: BLE001 - a crash must not end with 1: that code means "a delete failed".
        print(f"The script failed: {type(error).__name__}: {error}", file=sys.stderr)
    return 2


if __name__ == "__main__":
    sys.exit(main())
