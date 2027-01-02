#!/usr/bin/env python3
"""The open questions of the inter-os-session-broker, kept until each asker has the answer.

The file is ~/.cache/<topic>/questions.json, beside broker.md. The folder must exist. Only `add` creates
the file. Run one call at a time: there is no lock.

Each call that reads JSON, ready to copy:

python3 scripts/broker_questions.py <topic> add <<'EOF'
{"asker": "<name>", "address": "<address>", "answerer": "<owner or name>", "question": "<text>", "counts_in": "broker"}
EOF
    counts_in is "broker" or "asker window". question holds its choices. Prints q-N. The asker is number 1.

python3 scripts/broker_questions.py <topic> add-asker q-N <<'EOF'
{"asker": "<session name>", "address": "<newest address>"}
EOF
    Prints the number of the asker. A name that the question has already keeps its number, takes the new
    address and waits for the answer again.

python3 scripts/broker_questions.py <topic> answer q-N <<'EOF'
{"answer": "<answer>", "by": "<who answered>"}
EOF
    A new answer replaces the old one, and each asker waits for it again. An answer with "by": "owner" is
    replaced only by another one with "by": "owner".

python3 scripts/broker_questions.py <topic> answer q-N <<'EOF'
{"answer": "<answer>", "by": "<leader>", "leader_decision": true, "role": "<role asked>", "role_reply": "<reply>"}
EOF
    A leader decision. Refused with "by": "owner" and for "asker window". It is not cached. While the owner has not seen it, only
    an answer with "by": "owner" replaces it, and the record keeps it as "overruled". No answer of an
    "asker window" question is cached.

The other calls, each after python3 scripts/broker_questions.py:

  broker_questions.py <topic> close q-N <asker number>   this asker has the answer. When all have it, the
                                                         question goes to broker.md as a CLOSED line
  broker_questions.py <topic> list                       the open questions
  broker_questions.py <topic> answers                    answers younger than 300 s
  broker_questions.py <topic> standup                    clears the answers, then prints the leader
                                                         decisions that the owner has not seen, then the
                                                         other open questions
  broker_questions.py <topic> seen q-N                   the owner was shown this leader decision

The JSON is one line (a newline in a text is \\n) in a quoted heredoc. An unknown field is refused. Each
record of the output is one JSON line. Exit code 0: done. 2: no result, such as a missing or broken file or
an unknown ID. 64: wrong arguments or input, nothing was done.
"""

import argparse
import json
import os
import re
import sys
import tempfile
import time
from datetime import UTC, datetime
from pathlib import Path

FORMAT = "interlockSim broker questions 1"
FILE_NAME = "questions.json"
LEDGER_NAME = "broker.md"
CACHE_SECONDS = 300
MAX_INPUT_BYTES = 100_000
MAX_TEXT = 4000
MAX_QUESTIONS = 200
MAX_ASKERS = 50
ASKER_FIELDS = ("asker", "address")
QUESTION_FIELDS = (*ASKER_FIELDS, "answerer", "question", "counts_in")
LEADER_FIELDS = ("role", "role_reply")
ANSWER_KEYS = ("answer", "by", "answered", "leader_decision", "seen", *LEADER_FIELDS)
ENTRY_KEYS = {"id", "askers", "answerer", "counts_in", "question", "asked"}


class Stop(Exception):
    """The command cannot be done. `code` is the exit code."""

    def __init__(self, message, code=2):
        super().__init__(message)
        self.code = code


def refuse(message):
    raise Stop(message, code=64)


def read_fields(required, optional=()):
    """The one line of JSON on stdin."""
    raw = sys.stdin.buffer.read(MAX_INPUT_BYTES + 1)
    if len(raw) > MAX_INPUT_BYTES:
        refuse(f"the input is longer than {MAX_INPUT_BYTES} bytes")
    try:
        text = raw.decode("utf-8-sig")
    except UnicodeDecodeError as error:
        refuse(f"the input is not UTF-8: {error}")
    # Not splitlines(): it also splits at U+2028, which JSON allows inside a text.
    line = text.removesuffix("\n").removesuffix("\r")
    if "\n" in line:
        refuse("the input must be one line of JSON, with a newline in a text written as \\n")
    try:
        fields = json.loads(line)
    except (ValueError, RecursionError) as error:
        refuse(f"the input is no JSON: {error}")
    if not isinstance(fields, dict):
        refuse("the input is no JSON object")
    if missing := [name for name in required if name not in fields]:
        refuse(f"missing fields: {', '.join(missing)}")
    if unknown := sorted(fields.keys() - {*required, *optional}):
        refuse(f"unknown fields: {', '.join(map(ascii, unknown))}")
    for name, value in fields.items():
        check_value(name, value)
    return fields


def check_value(name, value):
    if name == "leader_decision":
        if not isinstance(value, bool):
            refuse("leader_decision must be true or false")
        return
    if not isinstance(value, str) or not value.strip():
        refuse(f"{name} must be a text that is not empty")
    if len(value) > MAX_TEXT:
        refuse(f"{name} is longer than {MAX_TEXT} characters")
    try:
        value.encode("utf-8")
    except UnicodeEncodeError:
        refuse(f"{name} holds a lone surrogate")


def topic_folder(topic):
    folder = Path.home() / ".cache" / topic
    if not folder.is_dir():
        raise Stop(f"there is no folder {folder.as_posix()}")
    return folder


def load(folder):
    path = folder / FILE_NAME
    try:
        store = json.loads(path.read_text(encoding="utf-8"))
    except FileNotFoundError:
        raise Stop(f"there is no file {path.as_posix()}; only `add` creates it") from None
    except ValueError as error:
        raise Stop(f"{path.as_posix()} is broken: {error}") from None
    if not (
        isinstance(store, dict)
        and store.get("format") == FORMAT
        and isinstance(store.get("next"), int)
        and isinstance(store.get("cache"), list)
        and isinstance(store.get("questions"), list)
        and all(isinstance(entry, dict) and ENTRY_KEYS <= entry.keys() for entry in store["questions"])
    ):
        raise Stop(f"{path.as_posix()} does not have the format '{FORMAT}'")
    return store


def load_or_start(folder):
    """The store for `add`. A new one only when the topic never had a question: else an ID would be used twice."""
    if (folder / FILE_NAME).exists():
        return load(folder)
    try:
        ledger = (folder / LEDGER_NAME).read_text(encoding="utf-8", errors="replace")
    except FileNotFoundError:
        ledger = ""
    if re.search(r"\bq-\d", ledger):
        raise Stop(f"{FILE_NAME} is gone, but {LEDGER_NAME} names question IDs. Restore the file.")
    return {"format": FORMAT, "next": 1, "questions": [], "cache": []}


def replace(source, target):
    """os.replace. Windows refuses it while another program holds the target, so try for a second."""
    deadline = time.monotonic() + 1
    while True:
        try:
            os.replace(source, target)
            return
        except PermissionError:
            if time.monotonic() >= deadline:
                raise
            time.sleep(0.05)


def save(folder, store):
    store["cache"] = fresh_answers(store)
    # mkstemp creates the file with mode 600.
    handle, name = tempfile.mkstemp(prefix="questions.", suffix=".tmp", dir=folder)
    temporary = Path(name)
    try:
        with open(handle, "w", encoding="utf-8", newline="\n") as out:
            json.dump(store, out, indent=1)
        replace(temporary, folder / FILE_NAME)
    finally:
        temporary.unlink(missing_ok=True)


def fresh_answers(store):
    now = time.time()
    return [cached for cached in store["cache"] if 0 <= now - cached["answered"] < CACHE_SECONDS]


def utc_text(seconds):
    return datetime.fromtimestamp(seconds, UTC).strftime("%Y-%m-%dT%H:%M:%SZ")


def shown(record):
    """A record of the store as it is printed: times as text."""
    return {key: utc_text(value) if key in ("asked", "answered") else value for key, value in record.items()}


def one_line(record):
    # ensure_ascii, the default, also escapes control characters and U+2028.
    return json.dumps(shown(record))


def is_unseen_decision(entry):
    return entry.get("leader_decision", False) and not entry["seen"]


def all_served(entry):
    return all(asker["served"] for asker in entry["askers"])


def state(entry):
    if "answer" not in entry:
        return "waits for answer"
    return "waits for owner" if is_unseen_decision(entry) else "waits for delivery"


def open_line(entry):
    return one_line({"id": entry["id"], "state": state(entry)} | entry)


def find(store, number):
    for entry in store["questions"]:
        if entry["id"] == number:
            return entry
    raise Stop(f"there is no open question {number}")


def new_asker(number, fields):
    return {"no": number, "name": fields["asker"], "address": fields["address"], "served": False}


def remove_if_done(folder, store, entry):
    """Move a question that nothing waits for into the ledger. True when it did."""
    if not all_served(entry) or is_unseen_decision(entry):
        return False
    append_to_ledger(folder, f"- {utc_text(time.time())} CLOSED {one_line(entry)}")
    store["questions"].remove(entry)
    return True


def append_to_ledger(folder, line):
    # Before the store is saved: a failed save then gives a second line, and a record is never lost.
    path = folder / LEDGER_NAME
    try:
        content = path.read_bytes()
    except FileNotFoundError:
        content = b""
    unfinished = bool(content) and not content.endswith(b"\n")
    with path.open("a", encoding="utf-8", newline="\n") as ledger:
        ledger.write("\n" * unfinished + line + "\n")


def add(args):
    fields = read_fields(QUESTION_FIELDS)
    if fields["counts_in"] not in ("broker", "asker window"):
        refuse('counts_in must be "broker" or "asker window"')
    folder = topic_folder(args.topic)
    store = load_or_start(folder)
    if len(store["questions"]) >= MAX_QUESTIONS:
        raise Stop(f"there are {MAX_QUESTIONS} open questions already; close some")
    number = f"q-{store['next']}"
    store["next"] += 1
    store["questions"].append(
        {
            "id": number,
            "askers": [new_asker(1, fields)],
            "answerer": fields["answerer"],
            "counts_in": fields["counts_in"],
            "question": fields["question"],
            "asked": time.time(),
        }
    )
    save(folder, store)
    return [number]


def add_asker(args):
    fields = read_fields(ASKER_FIELDS)
    folder = topic_folder(args.topic)
    store = load(folder)
    askers = find(store, args.id)["askers"]
    asker = next((asker for asker in askers if asker["name"] == fields["asker"]), None)
    if asker:
        asker.update(address=fields["address"], served=False)
    elif len(askers) >= MAX_ASKERS:
        raise Stop(f"{args.id} has {MAX_ASKERS} askers already")
    else:
        asker = new_asker(len(askers) + 1, fields)
        askers.append(asker)
    save(folder, store)
    return [str(asker["no"])]


def answer(args):
    fields = read_fields(("answer", "by"), ("leader_decision", *LEADER_FIELDS))
    leader = fields.pop("leader_decision", False)
    given = [name for name in LEADER_FIELDS if name in fields]
    if len(given) != (len(LEADER_FIELDS) if leader else 0):
        refuse("a leader decision has leader_decision true, role and role_reply; another answer has none of them")
    if leader and fields["by"] == "owner":
        refuse('a leader decision is not "by": "owner"; an answer of the owner has no leader_decision')
    folder = topic_folder(args.topic)
    store = load(folder)
    entry = find(store, args.id)
    by_owner = not leader and fields["by"] == "owner"
    asker_window = entry["counts_in"] == "asker window"
    if entry.get("by") == "owner" and not by_owner:
        raise Stop(f"the owner has answered {args.id} already")
    if leader and asker_window:
        refuse(f"{args.id} counts in the asker window, so a leader cannot decide it")
    if is_unseen_decision(entry) and not by_owner:
        raise Stop(
            f"the owner has not seen the leader decision of {args.id}; only an answer by \"owner\" replaces it, "
            f"or run `seen {args.id}` first"
        )
    if by_owner and entry.get("leader_decision"):
        entry["overruled"] = {key: entry[key] for key in ("answer", "by", *LEADER_FIELDS)}
    if "answer" in entry:
        for asker in entry["askers"]:
            asker["served"] = False
    for key in ANSWER_KEYS:
        entry.pop(key, None)
    entry.update(fields, answered=time.time())
    store["cache"] = [cached for cached in store["cache"] if cached["id"] != args.id]
    if leader:
        entry.update(leader_decision=True, seen=False)
    elif not asker_window:
        store["cache"].append({key: entry[key] for key in ("id", "question", "answer", "by", "answered")})
    save(folder, store)
    return [f"{args.id}: stored"]


def close(args):
    folder = topic_folder(args.topic)
    store = load(folder)
    entry = find(store, args.id)
    asker = next((asker for asker in entry["askers"] if asker["no"] == args.asker), None)
    if not asker:
        raise Stop(f"{args.id} has no asker {args.asker}")
    asker["served"] = True
    removed = remove_if_done(folder, store, entry)
    save(folder, store)
    if not removed:
        return [f"{args.id}: open, {state(entry)}"]
    return [f"{args.id}: removed" if "answer" in entry else f"{args.id}: removed without an answer"]


def seen(args):
    folder = topic_folder(args.topic)
    store = load(folder)
    entry = find(store, args.id)
    if not entry.get("leader_decision"):
        raise Stop(f"{args.id} has no leader decision")
    entry["seen"] = True
    removed = remove_if_done(folder, store, entry)
    save(folder, store)
    # The record names the askers, who need the ruling if the owner rejects the decision.
    return [one_line(entry), f"{args.id}: removed" if removed else f"{args.id}: open, {state(entry)}"]


def list_open(args):
    entries = load(topic_folder(args.topic))["questions"]
    return [open_line(entry) for entry in entries] or ["no open questions"]


def answers(args):
    cached = fresh_answers(load(topic_folder(args.topic)))
    return [one_line(record) for record in cached] or ["no cached answers"]


def standup(args):
    folder = topic_folder(args.topic)
    store = load(folder)
    store["cache"] = []
    save(folder, store)
    entries = sorted(store["questions"], key=lambda entry: not is_unseen_decision(entry))
    return [open_line(entry) for entry in entries] or ["no open questions"]


class Parser(argparse.ArgumentParser):
    def error(self, message):
        self.print_usage(sys.stderr)
        print(f"{self.prog}: {message}", file=sys.stderr)
        sys.exit(64)


def matching(pattern, what):
    """An argument type: the whole word must match."""

    def check(word):
        if not re.fullmatch(pattern, word):
            raise argparse.ArgumentTypeError(f"{word!r} is no {what}")
        return word

    return check


def arguments():
    parser = Parser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    # No "." or "-" in front: the topic must not leave ~/.cache.
    parser.add_argument("topic", type=matching(r"[A-Za-z0-9][A-Za-z0-9._-]*", "topic name"))
    commands = parser.add_subparsers(dest="command", required=True)
    for name, run in (
        ("add", add), ("add-asker", add_asker), ("answer", answer), ("close", close), ("list", list_open),
        ("answers", answers), ("standup", standup), ("seen", seen),
    ):
        command = commands.add_parser(name)
        command.set_defaults(run=run)
        if name in ("add-asker", "answer", "close", "seen"):
            command.add_argument("id", type=matching(r"q-[1-9][0-9]*", "question ID such as q-1"))
        if name == "close":
            command.add_argument("asker", type=int, help="number of the asker")
    return parser.parse_args()


def main():
    sys.stdout.reconfigure(encoding="utf-8")
    sys.stderr.reconfigure(encoding="utf-8", errors="backslashreplace")
    args = arguments()
    try:
        lines = args.run(args)
    except Stop as stop:
        print(f"No result: {stop}", file=sys.stderr)
        return stop.code
    except Exception as error:  # noqa: BLE001 - a crash must end with 2, not with 1
        print(f"No result, the script failed: {type(error).__name__}: {error}", file=sys.stderr)
        return 2
    print("\n".join(lines))
    return 0


if __name__ == "__main__":
    sys.exit(main())
