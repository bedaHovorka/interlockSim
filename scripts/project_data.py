#!/usr/bin/env python3
"""Collects the numbers of planned work from GitHub. It only reads.

  project_data.py order 1803 1804          pull requests, dates and days of a list of issues
  project_data.py order --parent 1876      the same for an issue and its sub-issues
  project_data.py check-pr 1884 1876       links, draft state, labels and milestone of a pull request
  project_data.py run-hours --runs 6:10 --cycles 300 --seconds-per-cycle 2.1:3 --source runs=plan
  project_data.py run-hours --runs 1 --sim-seconds 5400 --rate 0.217 --source rate=#1448
  project_data.py run-hours --windows 12:05-12:36 23:40-00:10 --source windows=#1809
  project_data.py status --parent 1876     one line per issue: state, open boxes, pull requests, CI

A number has its source beside it, or the mark "unchecked". Exit code 0: done. 1: check-pr found a
gap. 2: GitHub did not answer in full, so there is no result. 64: wrong arguments.
"""

import argparse
import json
import math
import re
import subprocess
import sys
from datetime import UTC, datetime
from pathlib import Path

OWNER, NAME = "bedaHovorka", "interlockSim"
REPOSITORY = f"{OWNER}/{NAME}"
TRUNKS = ("develop", "main")
ESTIMATES = Path(__file__).resolve().parent.parent / "docs" / "ESTIMATE_ACTUALS.md"
UNCHECKED = " (unchecked)"

# What a query asks for each item, and the lists that can have more than one page.
BRIEF = "number title state createdAt mergedAt"
FIELDS = {
    "issue": "number title state body labels(first:100){nodes{name}} milestone{title}",
    "pullRequest": BRIEF + " isDraft baseRefName headRefName labels(first:100){nodes{name}} milestone{title}"
    " commits(last:1){nodes{commit{statusCheckRollup{state contexts(first:1){totalCount}}}}}",
}
LISTS = {
    "issue": {
        "closedByPullRequestsReferences": ("includeClosedPrs:true", "number repository{nameWithOwner}"),
        "timelineItems": (
            "itemTypes:[CROSS_REFERENCED_EVENT]",
            "... on CrossReferencedEvent{source{... on PullRequest{" + BRIEF + " repository{nameWithOwner}}}}",
        ),
        "subIssues": ("", "number subIssuesSummary{total}"),
    },
    "pullRequest": {"closingIssuesReferences": ("", "number repository{nameWithOwner}")},
}


class NoAnswer(Exception):
    """GitHub did not give the full data, so no number may be printed."""


def ask(query, what, **variables):
    """The one place that talks to GitHub. It sends no query that changes something."""
    if re.search(r"\bmutation\b", query):
        raise NoAnswer("this script only reads, it sends no mutation")
    command = ["gh", "api", "graphql", "-f", f"query={query}"]
    for name, value in variables.items():
        command += ["-F" if isinstance(value, int) else "-f", f"{name}={value}"]
    try:
        done = subprocess.run(command, check=False, capture_output=True, encoding="utf-8", timeout=60)
    except (OSError, subprocess.TimeoutExpired) as error:
        raise NoAnswer(f"gh did not run: {error}") from error
    if done.returncode != 0:
        raise NoAnswer(f"{what}: {done.stderr.strip() or 'gh failed without a text'}")
    try:
        answer = json.loads(done.stdout)
        if answer.get("errors"):
            raise NoAnswer(f"{what}: {answer['errors']}")
        return answer["data"]["repository"]
    except (ValueError, KeyError, TypeError, AttributeError) as error:
        raise NoAnswer(f"{what}: the answer of gh is not readable") from error


def list_query(name, arguments, nodes, after=""):
    arguments = " ".join(part for part in ("first:100", after, arguments) if part)
    return f"{name}({arguments}){{nodes{{{nodes}}} pageInfo{{hasNextPage endCursor}}}}"


def load(kind, number):
    """An issue or a pull request with all pages of its lists. A list becomes a plain Python list."""

    def query(fields, variable=""):
        return (
            f"query($number:Int!{variable}){{repository(owner:\"{OWNER}\",name:\"{NAME}\")"
            f"{{{kind}(number:$number){{{fields}}}}}}}"
        )

    lists = LISTS[kind]
    first = " ".join(list_query(name, *spec) for name, spec in lists.items())
    item = ask(query(f"{FIELDS[kind]} {first}"), f"#{number}", number=number)[kind]
    if item is None:
        raise NoAnswer(f"#{number} is not found as {kind}")
    for name, spec in lists.items():
        page = item[name]
        nodes = page["nodes"]
        while page["pageInfo"]["hasNextPage"]:
            text = query(list_query(name, *spec, after="after:$after"), ",$after:String!")
            page = ask(text, f"#{number}", number=number, after=page["pageInfo"]["endCursor"])[kind][name]
            nodes += page["nodes"]
        item[name] = nodes
    # A link can go to another repository (kDisco), where the same number is another issue.
    links = item["closedByPullRequestsReferences" if kind == "issue" else "closingIssuesReferences"]
    item["links"] = {ref["number"] for ref in links if repo_name(ref) == REPOSITORY}
    item["foreign"] = sorted(
        f"{repo_name(ref) or '(deleted)'}#{ref['number']}" for ref in links
        if repo_name(ref) != REPOSITORY
    )
    item["labels"] = [label["name"] for label in item["labels"]["nodes"]]
    return item


def stack_neighbours(pull):
    """The pull requests directly under and above this one in a stack, and the count on each branch.

    A branch with more than one pull request on it is a collecting branch (`goal-9B`), not a stack row.
    """
    nodes = "(first:2 states:[OPEN,MERGED] %s){totalCount nodes{number title}}"
    fields, names, variables = "", {"head": pull["headRefName"]}, "$head:String!"
    if pull["baseRefName"] not in TRUNKS:
        names["base"] = pull["baseRefName"]
        variables += ",$base:String!"
        fields = "under:pullRequests" + nodes % "headRefName:$base"
        fields += " beside:pullRequests" + nodes % "baseRefName:$base"
    fields += " above:pullRequests" + nodes % "baseRefName:$head"
    query = f"query({variables}){{repository(owner:\"{OWNER}\",name:\"{NAME}\"){{{fields}}}}}"
    return ask(query, f"stack of #{pull['number']}", **names)


def numbers_text(numbers):
    return ", ".join(f"#{number}" for number in sorted(numbers)) or "none"


def closes_text(pull):
    return ", ".join([numbers_text(pull["links"]), *pull["foreign"]])


def repo_name(node):
    """The repository of a link or a timeline source, or None when GitHub no longer has it."""
    return (node.get("repository") or {}).get("nameWithOwner")


def one_decimal(value):
    return "under 0.1" if 0 < value < 0.05 else f"{value:.1f}"


def cell(text):
    return str(text).replace("|", "\\|")


def row(*cells):
    return "| " + " | ".join(cells) + " |"


def time_of(text):
    return datetime.fromisoformat(text)


def short(text):
    return f"{time_of(text):%Y-%m-%d %H:%M}Z"


def load_issues(args):
    """The issues that the caller names, and notes about a parent."""
    if args.parent is None:
        return {number: load("issue", number) for number in dict.fromkeys(args.issues)}, []
    parent = load("issue", args.parent)
    issues = {args.parent: parent}
    notes = []
    for sub in parent["subIssues"]:
        issues[sub["number"]] = load("issue", sub["number"])
        if sub["subIssuesSummary"]["total"]:
            notes.append(
                f"#{sub['number']} has {sub['subIssuesSummary']['total']} sub-issues of its own. "
                "They are not in the list."
            )
    return issues, notes


def named_in_brackets(title, issues):
    """True for `Docs (#1764, #1765)` when one of the issues is in the brackets."""
    groups = re.findall(r"\(([^()]*)\)", title)
    return any(int(number) in issues for group in groups for number in re.findall(r"#(\d+)", group))


class Pulls:
    """The pull requests around a list of issues, sorted by how sure it is that they belong to it."""

    def __init__(self, issues):
        self.counted, self.shared, self.unlinked, self.dropped = {}, {}, {}, {}
        self.in_title, self.mentioned = {}, set()
        linked = set().union(*(issue["links"] for issue in issues.values()))
        for number in sorted(linked):
            pull = load("pullRequest", number)
            pull["others"] = pull["links"] - set(issues)
            if pull["state"] == "CLOSED":
                self.dropped[number] = pull
            elif pull["others"]:
                self.shared[number] = pull
            else:
                self.counted[number] = pull
        for issue in issues.values():
            for event in issue["timelineItems"]:
                self.add_mention(event.get("source") or {}, issues, linked)

    def missing_neighbours(self):
        """Neighbours in a stack that no group holds: a sign that the list of issues is not complete.

        Also returns the collecting branches, where the neighbours say nothing about the list.
        """
        known = {*self.counted, *self.shared, *self.unlinked, *self.dropped}
        found, collecting = {}, {}
        for pull in self.counted.values():
            stack = stack_neighbours(pull)
            rows = [(stack["above"], stack["above"]["totalCount"], pull["headRefName"])]
            if "under" in stack:
                rows.append((stack["under"], stack["beside"]["totalCount"], pull["baseRefName"]))
            for part, count, branch in rows:
                new = {node["number"]: node["title"] for node in part["nodes"] if node["number"] not in known}
                if count > 1 and (new or count > len(part["nodes"])):
                    collecting[branch] = count
                elif count <= 1:
                    found.update(new)
        return dict(sorted(found.items())), collecting

    def add_mention(self, source, issues, linked):
        number = source.get("number")
        if not number or number in linked or repo_name(source) != REPOSITORY:
            return
        if source["state"] != "CLOSED" and named_in_brackets(source["title"], issues):
            self.unlinked[number] = source
        elif {int(found) for found in re.findall(r"#(\d+)", source["title"])} & set(issues):
            self.in_title[number] = source
        else:
            self.mentioned.add(number)


def span(pulls):
    """First opened, last merge and days of some pull requests, each as (value, source)."""
    if not pulls:
        return ("open", "no pull request"), ("open", "no pull request"), "open"
    first = min(pulls.values(), key=lambda pull: pull["createdAt"])
    opened = (short(first["createdAt"]), f"#{first['number']}")
    waiting = [number for number, pull in pulls.items() if not pull["mergedAt"]]
    if waiting:
        end, merge = datetime.now(UTC), ("open", f"not merged: {numbers_text(waiting)}")
    else:
        last = max(pulls.values(), key=lambda pull: pull["mergedAt"])
        end, merge = time_of(last["mergedAt"]), (short(last["mergedAt"]), f"#{last['number']}")
    days = one_decimal((end - time_of(first["createdAt"])).total_seconds() / 86400)
    return opened, merge, days + (" to now" if waiting else "")


def pull_rows(pulls):
    def one(group, number, pull, note):
        merged = short(pull["mergedAt"]) if pull["mergedAt"] else "no"
        return row(f"#{number}", group, short(pull["createdAt"]), merged, note, cell(pull["title"]))

    lines = [row("PR", "Group", "Opened", "Merged", "Closes", "Title"), "|---|---|---|---|---|---|"]
    for number, pull in sorted(pulls.counted.items()):
        lines.append(one("counted", number, pull, closes_text(pull)))
    for number, pull in sorted(pulls.unlinked.items()):
        lines.append(one("not linked" + UNCHECKED, number, pull, "no link to a given issue"))
    for number, pull in sorted(pulls.shared.items()):
        others = sorted(pull["others"])
        more = f" and {len(others) - 10} more" if len(others) > 10 else ""
        lines.append(one("shared, not counted", number, pull, f"also {numbers_text(others[:10])}{more}"))
    for number, pull in sorted(pulls.dropped.items()):
        lines.append(one("closed without a merge, not counted", number, pull, closes_text(pull)))
    return lines


def order(args):
    issues, notes = load_issues(args)
    pulls = Pulls(issues)
    missing, collecting = pulls.missing_neighbours()
    opened, merge, days = span(pulls.counted)
    still_open = [issue for issue in issues.values() if issue["state"] == "OPEN"]
    today = f"{datetime.now(UTC):%Y-%m-%d}"
    lines = [
        row("What", "Value", "Source"), "|---|---|---|",
        row("Issues in the list", str(len(issues)), numbers_text(issues)),
        row("Pull requests, counted", str(len(pulls.counted)) + (UNCHECKED if missing else ""),
            numbers_text(pulls.counted)),
        row("First opened", *opened),
        row("Last merge", *merge),
        row("Days, counted", days + (UNCHECKED if missing else ""), "first opened to last merge"),
    ]
    if pulls.unlinked:
        both = {**pulls.counted, **pulls.unlinked}
        opened, merge, days = span(both)
        lines += [
            row("Pull requests with the not linked ones", str(len(both)) + UNCHECKED,
                f"not linked: {numbers_text(pulls.unlinked)}"),
            row("Days with the not linked ones", days + UNCHECKED,
                f"{opened[0]} ({opened[1]}) to {merge[0]} ({merge[1]})"),
        ]
    lines.append(row(
        "Issues open now", f"{len(still_open)} of {len(issues)}",
        f"state on {today}: " + (", ".join(
            f"#{issue['number']} ({milestone_of(issue) or 'no milestone'})" for issue in still_open
        ) or "none open"),
    ))
    lines += ["", *pull_rows(pulls), ""]
    if missing:
        lines.append("WARNING: the list of issues looks incomplete. These pull requests are in the same stack, but they "
                     "close no issue of the list. Add their issues if they belong to the work, and run again:")
        lines += [f"- #{number} {title}: closes {closes_text(load('pullRequest', number))}"
                  for number, title in missing.items()]
    for branch, count in collecting.items():
        lines.append(f"Not checked: {count} pull requests go into the branch `{branch}`. "
                     "One of them can belong to the work without its issue in the list.")
    if pulls.in_title:
        lines.append("Not counted, but the title names an issue of the list. Look at each: "
                     + numbers_text(pulls.in_title))
    lines.append(f"Only mentioned, not counted: {numbers_text(pulls.mentioned)}")
    return lines + notes, 0


def label_gaps(pull, issue):
    if not issue["labels"]:
        yield f"#{issue['number']} has no labels"
    for label in issue["labels"]:
        if label not in pull["labels"]:
            yield f"the pull request does not have the label `{label}` of #{issue['number']}"


def milestone_of(item):
    return (item["milestone"] or {}).get("title")


def milestone_gaps(pull, issues):
    """A pull request holds one milestone, so with several it must have one of them."""
    wanted = {name for issue in issues if (name := milestone_of(issue))} or {None}
    got = milestone_of(pull)
    if got in wanted:
        return []
    names = " or ".join(
        f"`{name}` of #{issue['number']}" for issue in issues if (name := milestone_of(issue))
    )
    if not names:
        return [f"the pull request has the milestone `{got}`, its issues have none"]
    return [f"the pull request does not have the milestone {names}"]


def check_pr(args):
    pull = load("pullRequest", args.pull)
    numbers = list(dict.fromkeys(args.issues))
    gaps = [f"no link to #{number}" for number in numbers if number not in pull["links"]]
    others = [f"#{number}" for number in sorted(pull["links"] - set(numbers))] + pull["foreign"]
    gaps += [f"it also closes {other}, which is not in the list" for other in others]
    if pull["state"] == "CLOSED":
        gaps.append("the pull request is closed without a merge")
    if pull["state"] == "OPEN" and not pull["isDraft"]:
        gaps.append("the pull request is not a draft")
    issues = [load("issue", number) for number in numbers]
    for issue in issues:
        gaps += label_gaps(pull, issue)
    gaps += milestone_gaps(pull, issues)
    lines = [
        row("What", f"Value (source: #{args.pull})"), "|---|---|",
        row("State", pull_state(pull)),
        row("Base", pull["baseRefName"]),
        row("Closes", closes_text(pull)),
        row("Labels", cell(", ".join(pull["labels"]) or "none")),
        row("Milestone", cell(milestone_of(pull) or "none")),
        "", f"{len(gaps)} gaps", *(f"- {gap}" for gap in gaps),
    ]
    if len({milestone_of(issue) for issue in issues}) > 1:
        lines.append("The issues have different milestones: " + ", ".join(
            f"#{issue['number']} {milestone_of(issue) or 'none'}" for issue in issues))
    return lines, 1 if gaps else 0


def pull_state(pull):
    if pull["state"] == "OPEN" and pull["isDraft"]:
        return "draft"
    return pull["state"].lower()


def checks(pull):
    """The CI result of the head commit. No check at all is not a pass."""
    commits = pull["commits"]["nodes"]
    rollup = commits[0]["commit"]["statusCheckRollup"] if commits else None
    if not rollup or not rollup["contexts"]["totalCount"]:
        return "no checks"
    return f"{rollup['state'].lower()} ({rollup['contexts']['totalCount']} checks)"


def boxes(body):
    text = re.sub(r"^```.*?^```", "", body or "", flags=re.MULTILINE | re.DOTALL)
    # The scope of an issue can stand in a quote block ("> - [ ] item"). Its boxes count too.
    found = re.findall(r"^[\s>]*[-*] \[([ xX])\]", text, re.MULTILINE)
    return f"{found.count(' ')} of {len(found)} not ticked" if found else "no boxes"


def estimate_rows(path, issues):
    """The rows whose first cell names one of the issues, with the header of the table."""
    try:
        lines = path.read_text(encoding="utf-8").splitlines()
    except OSError as error:
        return [f"No estimate table: {error}"]
    table = [line for line in lines if line.startswith("|")]
    found = [
        line for line in table
        if {int(number) for number in re.findall(r"#(\d+)", line.split("|")[1])} & set(issues)
    ]
    return [*table[:2], *found] if found else [f"No row of {path.name} names these issues."]


def status(args):
    issues, notes = load_issues(args)
    pulls = Pulls(issues)
    groups = ((pulls.counted, ""), (pulls.shared, " (shared)"), (pulls.dropped, ""))
    lines = [row("Issue", "State", "Boxes", "Pull requests and CI"), "|---|---|---|---|"]
    for number, issue in issues.items():
        parts = [
            f"#{pull['number']}{mark} {pull_state(pull)}, {checks(pull)}"
            for group, mark in groups for pull in group.values() if number in pull["links"]
        ]
        parts += [
            f"#{pull['number']} {pull['state'].lower()}, not linked{UNCHECKED}"
            for pull in pulls.unlinked.values() if named_in_brackets(pull["title"], {number})
        ]
        parts += [
            f"#{pull['number']} {pull['state'].lower()}, title names this issue{UNCHECKED}"
            for pull in pulls.in_title.values()
            if number in {int(found) for found in re.findall(r"#(\d+)", pull["title"])}
        ]
        lines.append(row(f"#{number} {cell(issue['title'])}", issue["state"].lower(), boxes(issue["body"]),
                         "; ".join(parts) or "none"))
    now = f"{datetime.now(UTC):%Y-%m-%d %H:%M}Z"
    return [*lines, "", f"Source: GitHub, {now}.", *notes, "", *estimate_rows(args.estimates, issues)], 0


def windows_hours(args):
    if any((args.runs, args.cycles, args.seconds_per_cycle, args.sim_seconds, args.rate)):
        args.fail("--windows stands alone, with --source windows=...")
    if set(dict(args.source)) - {"windows"}:
        args.fail("--source names a value that is not given")
    names = [name for name, _ in args.source]
    if len(names) != len(set(names)):
        args.fail("--source names a value twice")
    where = dict(args.source).get("windows")
    lines = [row("What", "Value", "Source"), "|---|---|---|"]
    lines += [row(text, f"{minutes} min", cell(where or "unchecked")) for text, minutes in args.windows]
    total = sum(minutes for _, minutes in args.windows)
    value = one_decimal(total / 60) + ("" if where else UNCHECKED)
    return [*lines, row("Run hours", value, f"sum of {total} min")], 0


def hours(args):
    if args.windows:
        return windows_hours(args)
    if not args.runs:
        args.fail("give --runs or --windows")
    values = {"runs": args.runs}
    if args.cycles and args.seconds_per_cycle and not (args.sim_seconds or args.rate):
        values |= {"cycles": args.cycles, "seconds-per-cycle": args.seconds_per_cycle}
        low, high = (args.runs[i] * args.cycles[i] * args.seconds_per_cycle[i] / 3600 for i in (0, 1))
        formula = "runs x cycles x seconds-per-cycle / 3600"
    elif args.sim_seconds and args.rate and not (args.cycles or args.seconds_per_cycle):
        values |= {"sim-seconds": args.sim_seconds, "rate": args.rate}
        # A low rate (simulated seconds per real second) makes a long run.
        low, high = (args.runs[i] * args.sim_seconds[i] / args.rate[1 - i] / 3600 for i in (0, 1))
        formula = "runs x sim-seconds / rate / 3600"
    else:
        args.fail("give --cycles with --seconds-per-cycle, or --sim-seconds with --rate")
    names = [name for name, _ in args.source]
    if len(names) != len(set(names)):
        args.fail("--source names a value twice")
    sources = dict(args.source)
    unknown = set(sources) - set(values)
    if unknown:
        args.fail(f"--source names a value that is not given: {', '.join(sorted(unknown))}")
    missing = [name for name in values if name not in sources]
    result = " to ".join(dict.fromkeys((one_decimal(low), one_decimal(high))))
    lines = [row("What", "Value", "Source"), "|---|---|---|"]
    for name, (a, b) in values.items():
        lines.append(row(name, f"{a:g}" if a == b else f"{a:g} to {b:g}", cell(sources.get(name, "unchecked"))))
    lines.append(row("Run hours", result + (UNCHECKED if missing else ""), formula))
    return lines + [f"{name}: no source" for name in missing], 0


def low_high(text):
    parts = [float(part) for part in text.split(":")]
    if len(parts) > 2 or not all(math.isfinite(part) and part > 0 for part in parts) or parts[0] > parts[-1]:
        raise ValueError(text)
    return parts[0], parts[-1]


def window(text):
    """`23:40-00:10` as its text and its minutes. An end before the start is on the next day."""
    match = re.fullmatch(r"([01]\d|2[0-3]):([0-5]\d)-([01]\d|2[0-3]):([0-5]\d)", text)
    if not match:
        raise ValueError(text)
    start_h, start_m, end_h, end_m = map(int, match.groups())
    minutes = (end_h * 60 + end_m - start_h * 60 - start_m) % (24 * 60)
    if not minutes:
        raise ValueError(text)
    return text, minutes


def source(text):
    name, separator, value = text.partition("=")
    if not separator or not value.strip():
        raise ValueError(text)
    return name, value


class Parser(argparse.ArgumentParser):
    def error(self, message):
        self.print_usage(sys.stderr)
        print(f"{self.prog}: {message}", file=sys.stderr)
        sys.exit(64)


def arguments():
    parser = Parser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    routines = parser.add_subparsers(dest="routine", required=True)
    for name, run in (("order", order), ("status", status)):
        routine = routines.add_parser(name)
        what = routine.add_mutually_exclusive_group(required=True)
        what.add_argument("issues", type=int, nargs="*", default=[], help="issue numbers without #")
        what.add_argument("--parent", type=int, help="an issue; it stands for itself and its sub-issues")
        routine.set_defaults(run=run)
        if name == "status":
            routine.add_argument("--estimates", type=Path, default=ESTIMATES, help="the table to search")
    routine = routines.add_parser("check-pr")
    routine.add_argument("pull", type=int, help="number of the pull request")
    routine.add_argument("issues", type=int, nargs="+", help="every issue that it must close")
    routine.set_defaults(run=check_pr)
    routine = routines.add_parser("run-hours", description="Each value is one number or LOW:HIGH.")
    routine.add_argument("--runs", type=low_high)
    routine.add_argument("--windows", type=window, nargs="+", help="recorded times of runs (finished or failed), HH:MM-HH:MM; each one is added, also when two overlap")
    routine.add_argument("--cycles", type=low_high, help="cycles of one run")
    routine.add_argument("--seconds-per-cycle", type=low_high, help="measured")
    routine.add_argument("--sim-seconds", type=low_high, help="simulated seconds of one run")
    routine.add_argument("--rate", type=low_high, help="measured simulated seconds per real second")
    routine.add_argument("--source", type=source, action="append", default=[], metavar="VALUE=WHERE")
    routine.set_defaults(run=hours, fail=routine.error)
    return parser.parse_args()


def main():
    args = arguments()
    try:
        lines, code = args.run(args)
    except NoAnswer as error:
        print(f"No result: {error}", file=sys.stderr)
        return 2
    except Exception as error:  # noqa: BLE001 - a crash must not end with 1: that code means "check-pr found a gap".
        print(f"No result, the script failed: {type(error).__name__}: {error}", file=sys.stderr)
        return 2
    # Output to a pipe or a file on Windows is not UTF-8 by default, and titles hold any character.
    sys.stdout.reconfigure(encoding="utf-8", errors="backslashreplace")
    print("\n".join(lines))
    return code


if __name__ == "__main__":
    sys.exit(main())
