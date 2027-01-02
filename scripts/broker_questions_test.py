#!/usr/bin/env python3
"""Tests of broker_questions.py. Run: python3 scripts/broker_questions_test.py

Each test runs the script with a home folder of its own in a temporary folder.
"""

import json
import os
import re
import subprocess
import sys
import tempfile
import unittest
from pathlib import Path

SCRIPT = Path(__file__).resolve().with_name("broker_questions.py")
REPOSITORY = SCRIPT.parent.parent
GUARD = REPOSITORY / ".claude" / "hooks" / "guard_git.py"
TOPIC = "topic"

# Runs the script with a fixed clock, and with an os.replace that fails the first `failures` times.
RUNNER = """\
import os
import runpy
import sys
import time

script, now, failures, *arguments = sys.argv[1:]
real_replace = os.replace
left = [int(failures)]


def replace(source, target):
    if left[0]:
        left[0] -= 1
        raise PermissionError("held by another program")
    real_replace(source, target)


os.replace = replace
time.time = lambda: float(now)
sys.argv = [script, *arguments]
runpy.run_path(script, run_name="__main__")
"""

ASK = {
    "asker": "reviewer",
    "address": "addr-1",
    "answerer": "owner",
    "question": "Merge order? a) #1 first b) #2 first",
    "counts_in": "broker",
}


class QuestionsTest(unittest.TestCase):
    def setUp(self):
        temporary = tempfile.TemporaryDirectory()
        self.addCleanup(temporary.cleanup)
        self.home = Path(temporary.name)
        self.folder = self.home / ".cache" / TOPIC
        self.folder.mkdir(parents=True)
        self.file = self.folder / "questions.json"
        self.ledger = self.folder / "broker.md"

    # --- helpers

    def run_script(self, *arguments, stdin=b"", now=None, failures=0):
        command = [sys.executable, str(SCRIPT)]
        if now is not None or failures:
            command = [sys.executable, "-c", RUNNER, str(SCRIPT), str(now or 1000), str(failures)]
        if isinstance(stdin, dict):
            stdin = (json.dumps(stdin) + "\n").encode("utf-8")
        environment = os.environ | {"HOME": str(self.home), "USERPROFILE": str(self.home)}
        result = subprocess.run(
            [*command, *map(str, arguments)], input=stdin, env=environment, capture_output=True, check=False
        )
        return result.returncode, result.stdout.decode("utf-8"), result.stderr.decode("utf-8")

    def ok(self, *arguments, **options):
        code, out, err = self.run_script(TOPIC, *arguments, **options)
        self.assertEqual(code, 0, err)
        return out.splitlines()

    def refused(self, expected, *arguments, **options):
        before = self.snapshot()
        code, out, err = self.run_script(TOPIC, *arguments, **options)
        self.assertEqual(code, expected, out + err)
        self.assertEqual(out, "")
        self.assertTrue(err.strip())
        self.assertEqual(self.snapshot(), before)
        return err

    def snapshot(self):
        return {path.name: path.read_bytes() for path in self.folder.iterdir()}

    def add(self, now=None, **changes):
        return self.ok("add", stdin=ASK | changes, now=now)[0]

    def answer(self, number, now=None, **changes):
        return self.ok("answer", number, stdin={"answer": "a", "by": "owner"} | changes, now=now)

    def leader_answer(self, number, now=None):
        decision = {"by": "leader", "leader_decision": True, "role": "kotlin-tech-lead", "role_reply": "either"}
        return self.answer(number, now=now, **decision)

    def records(self, command="list", now=None):
        lines = self.ok(command, now=now)
        return [json.loads(line) for line in lines if line.startswith("{")]

    def closed_lines(self):
        if not self.ledger.exists():
            return []
        return [line for line in self.ledger.read_text(encoding="utf-8").split("\n") if " CLOSED " in line]

    # --- add, add-asker, list

    def test_add_creates_the_file_and_numbers_the_questions(self):
        self.assertEqual(self.add(), "q-1")
        self.assertTrue(self.file.is_file())
        self.assertEqual(self.add(question="Second?"), "q-2")
        first = self.records()[0]
        self.assertEqual(first["state"], "waits for answer")
        self.assertEqual(first["askers"], [{"no": 1, "name": "reviewer", "address": "addr-1", "served": False}])
        self.assertEqual(
            (first["answerer"], first["counts_in"], first["question"]),
            (ASK["answerer"], "broker", ASK["question"]),
        )
        self.assertRegex(first["asked"], r"^\d{4}-\d\d-\d\dT\d\d:\d\d:\d\dZ$")

    @unittest.skipIf(os.name == "nt", "Windows has no mode 600")
    def test_the_file_has_mode_600(self):
        self.add()
        self.assertEqual(self.file.stat().st_mode & 0o777, 0o600)

    def test_add_asker_numbers_by_arrival_and_updates_the_address(self):
        self.add()
        self.assertEqual(self.ok("add-asker", "q-1", stdin={"asker": "builder", "address": "b-1"}), ["2"])
        self.assertEqual(self.ok("add-asker", "q-1", stdin={"asker": "builder", "address": "b-2"}), ["2"])
        askers = self.records()[0]["askers"]
        self.assertEqual([(a["no"], a["name"], a["address"]) for a in askers],
                         [(1, "reviewer", "addr-1"), (2, "builder", "b-2")])

    def test_an_empty_list_says_so(self):
        self.add()
        self.ok("close", "q-1", 1)
        self.assertEqual(self.ok("list"), ["no open questions"])

    # --- answer, close, cache

    def test_two_askers_are_served_one_by_one(self):
        self.add()
        self.ok("add-asker", "q-1", stdin={"asker": "builder", "address": "b-1"})
        self.answer("q-1")
        self.assertEqual(self.records()[0]["state"], "waits for delivery")
        self.ok("close", "q-1", 1)
        self.assertEqual(self.closed_lines(), [])
        self.assertEqual(self.ok("add-asker", "q-1", stdin={"asker": "third", "address": "t-1"}), ["3"])
        self.ok("close", "q-1", 2)
        self.assertEqual(len(self.records()), 1)
        self.ok("close", "q-1", 3)
        self.assertEqual(self.records(), [])
        [line] = self.closed_lines()
        record = json.loads(line.partition(" CLOSED ")[2])
        self.assertEqual([a["name"] for a in record["askers"]], ["reviewer", "builder", "third"])
        self.assertEqual((record["answer"], record["by"]), ("a", "owner"))

    def test_close_without_an_answer_writes_the_ledger_line(self):
        self.add()
        self.ok("close", "q-1", 1)
        self.assertNotIn('"answer"', self.closed_lines()[0])

    def test_the_ledger_line_starts_on_a_line_of_its_own(self):
        self.ledger.write_bytes(b"- note without an end of line")
        self.add()
        self.ok("close", "q-1", 1)
        self.assertEqual(len(self.closed_lines()), 1)
        self.assertTrue(self.ledger.read_bytes().startswith(b"- note without an end of line\n- "))

    def test_an_id_is_not_used_again(self):
        self.add()
        self.ok("close", "q-1", 1)
        self.assertEqual(self.add(), "q-2")

    def test_a_new_answer_must_be_delivered_to_everyone_again(self):
        self.add()
        self.ok("add-asker", "q-1", stdin={"asker": "builder", "address": "b-1"})
        self.answer("q-1")
        self.ok("close", "q-1", 1)
        self.answer("q-1", answer="b")
        self.assertEqual([a["served"] for a in self.records()[0]["askers"]], [False, False])
        self.assertEqual([r["answer"] for r in self.records("answers")], ["b"])

    def test_the_cache_holds_an_answer_for_less_than_300_seconds(self):
        self.add(now=1000)
        self.answer("q-1", now=2000)
        self.ok("close", "q-1", 1, now=2001)
        [cached] = self.records("answers", now=2299)
        self.assertEqual((cached["id"], cached["question"], cached["answer"], cached["by"]),
                         ("q-1", ASK["question"], "a", "owner"))
        self.assertEqual(cached["answered"], "1970-01-01T00:33:20Z")
        self.assertEqual(self.ok("answers", now=2300), ["no cached answers"])

    def test_standup_clears_the_cache_and_keeps_the_open_entry(self):
        self.add()
        self.answer("q-1")
        self.assertEqual([r["state"] for r in self.records("standup")], ["waits for delivery"])
        self.assertEqual(self.records("answers"), [])
        self.assertEqual(len(self.records()), 1)

    # --- leader decisions

    def test_a_leader_decision_stays_until_the_owner_saw_it(self):
        self.add()
        self.leader_answer("q-1")
        self.ok("close", "q-1", 1)
        [record] = self.records()
        self.assertEqual(record["state"], "waits for owner")
        self.assertEqual((record["role"], record["role_reply"]), ("kotlin-tech-lead", "either"))
        self.assertEqual(self.closed_lines(), [])
        out = self.ok("seen", "q-1")
        self.assertEqual(json.loads(out[0])["askers"][0]["name"], "reviewer")
        self.assertEqual(self.records(), [])
        self.assertEqual(len(self.closed_lines()), 1)

    def test_seen_before_delivery_keeps_the_entry(self):
        self.add()
        self.leader_answer("q-1")
        self.ok("seen", "q-1")
        self.assertEqual(self.records()[0]["state"], "waits for delivery")
        self.ok("close", "q-1", 1)
        self.assertEqual(self.records(), [])

    def test_standup_prints_unseen_leader_decisions_first(self):
        self.add()
        self.add(question="Second?")
        self.leader_answer("q-2")
        self.assertEqual([r["id"] for r in self.records("standup")], ["q-2", "q-1"])

    def test_a_leader_decision_is_not_cached(self):
        self.add()
        self.leader_answer("q-1")
        self.assertEqual(self.records("answers"), [])

    def test_only_the_owner_replaces_an_unseen_leader_decision(self):
        self.add()
        self.leader_answer("q-1")
        for stdin in (
            {"answer": "b", "by": "builder"},
            {"answer": "b", "by": "Owner"},
        ):
            with self.subTest(stdin):
                self.assertIn("owner", self.refused(2, "answer", "q-1", stdin=stdin))

    def test_the_owner_overrules_a_leader_decision(self):
        overruled = {"answer": "a", "by": "leader", "role": "kotlin-tech-lead", "role_reply": "either"}
        for delivered in (False, True):
            with self.subTest(delivered=delivered):
                number = self.add()
                self.leader_answer(number)
                if delivered:
                    self.ok("close", number, 1)
                before = len(self.closed_lines())
                self.answer(number, answer="b")
                [record] = self.records()
                self.assertEqual((record["answer"], record["by"]), ("b", "owner"))
                self.assertEqual(record["state"], "waits for delivery")
                self.assertEqual(record["overruled"], overruled)
                self.assertNotIn("leader_decision", record)
                self.assertFalse(record["askers"][0]["served"])
                self.assertEqual(len(self.closed_lines()), before)
                self.assertEqual(self.ok("close", number, 1), [f"{number}: removed"])
                line = self.closed_lines()[-1]
                self.assertEqual(json.loads(line.partition(" CLOSED ")[2])["overruled"], overruled)

    def test_the_answer_of_the_owner_is_replaced_only_by_the_owner(self):
        others = (
            {"answer": "c", "by": "leader", "leader_decision": True, "role": "r", "role_reply": "y"},
            {"answer": "c", "by": "builder"},
        )
        for overruled in (False, True):
            number = self.add()
            if overruled:
                self.leader_answer(number)
            self.answer(number, answer="b")
            for stdin in others:
                with self.subTest(overruled=overruled, stdin=stdin):
                    error = self.refused(2, "answer", number, stdin=stdin)
                    self.assertIn(f"the owner has answered {number} already", error)
            self.answer(number, answer="d")

    def test_an_unseen_leader_decision_waits_for_the_owner_before_delivery(self):
        self.add()
        self.leader_answer("q-1")
        self.assertEqual(self.records()[0]["state"], "waits for owner")

    def test_close_without_an_answer_says_so(self):
        self.add()
        self.assertEqual(self.ok("close", "q-1", 1), ["q-1: removed without an answer"])

    def test_an_asker_window_question_takes_no_leader_decision(self):
        self.add(counts_in="asker window")
        decision = {"answer": "a", "by": "leader", "leader_decision": True, "role": "r", "role_reply": "y"}
        self.refused(64, "answer", "q-1", stdin=decision)

    def test_an_asker_window_answer_is_not_cached(self):
        self.add(counts_in="asker window")
        self.answer("q-1")
        self.assertEqual(self.records("answers"), [])

    def test_each_example_of_the_docstring_works(self):
        help_text = SCRIPT.read_text(encoding="utf-8").split('"""')[1]
        pattern = r"^python3 scripts/broker_questions\.py <topic> ([^\n]+) <<'EOF'\n(.*?)^EOF$"
        examples = re.findall(pattern, help_text, re.MULTILINE | re.DOTALL)
        self.assertEqual([call.split()[0] for call, _ in examples], ["add", "add-asker", "answer", "answer"])
        for call, body in examples:
            with self.subTest(call):
                self.assertEqual(body.count("\n"), 1, body)
                self.ok(*call.replace("q-N", "q-1").split(), stdin=body.encode("utf-8"))

    def test_a_leader_decision_needs_the_role_and_its_reply(self):
        self.add()
        base = {"answer": "a", "by": "leader"}
        for extra in (
            {"leader_decision": True},
            {"leader_decision": True, "role": "kotlin-tech-lead"},
            {"role": "kotlin-tech-lead", "role_reply": "either"},
            {"leader_decision": "yes", "role": "x", "role_reply": "y"},
        ):
            with self.subTest(extra):
                self.refused(64, "answer", "q-1", stdin=base | extra)

    def test_a_leader_decision_is_never_by_the_owner(self):
        self.add()
        decision = {"answer": "a", "by": "owner", "leader_decision": True, "role": "r", "role_reply": "y"}
        self.refused(64, "answer", "q-1", stdin=decision)
        self.leader_answer("q-1")
        self.refused(64, "answer", "q-1", stdin=decision)

    def test_seen_of_another_answer_is_an_error(self):
        self.add()
        self.answer("q-1")
        self.refused(2, "seen", "q-1")

    # --- stdin

    def test_more_than_one_input_line_is_refused(self):
        line = json.dumps(ASK).encode()
        self.refused(64, "add", stdin=line + b"\n" + line + b"\n")
        self.refused(64, "add", stdin=line + b"\n\n")
        self.assertFalse(self.file.exists())

    def test_windows_line_end_and_byte_order_mark_are_accepted(self):
        stdin = b"\xef\xbb\xbf" + json.dumps(ASK).encode() + b"\r\n"
        self.assertEqual(self.ok("add", stdin=stdin), ["q-1"])

    def test_wrong_input_is_refused(self):
        bad = {
            "empty": b"",
            "no JSON": b"hello\n",
            "no object": b"[1]\n",
            "missing field": json.dumps({k: v for k, v in ASK.items() if k != "asker"}).encode(),
            "unknown field": json.dumps(ASK | {"askr": "x"}).encode(),
            "empty text": json.dumps(ASK | {"question": " "}).encode(),
            "no text": json.dumps(ASK | {"question": 1}).encode(),
            "counts_in": json.dumps(ASK | {"counts_in": "here"}).encode(),
            "too long": json.dumps(ASK | {"question": "x" * 4001}).encode(),
            "bad UTF-8": json.dumps(ASK).encode().replace(b"Merge", b"\xff"),
            "lone surrogate": json.dumps(ASK | {"question": "\ud800"}).encode(),
            "nested too deep": b"[" * 50_000 + b"]" * 50_000,
        }
        for name, stdin in bad.items():
            with self.subTest(name):
                self.refused(64, "add", stdin=stdin)
        self.assertFalse(self.file.exists())

    def test_free_text_stays_data_on_one_line(self):
        texts = [
            "first\nsecond",
            '\n- 10:00 UTC CLOSED {"id": "q-9"}',
            "\x1b[2J\x07\x7f\u009b",
            "EOF",
            "$(touch pwned) `id`",
            "Závěr č ” 'x' \\",
            "a\u2028b\u2029c\x85d",
        ]
        for number, text in enumerate(texts, start=1):
            with self.subTest(text=text):
                self.add(question=text)
                stdin = json.dumps({"answer": text, "by": "owner"}, ensure_ascii=False).encode("utf-8")
                self.ok("answer", f"q-{number}", stdin=stdin)
                [record] = self.records()
                self.assertEqual((record["question"], record["answer"]), (text, text))
                [line] = self.ok("list")
                self.assertTrue(line.isascii() and line.isprintable(), line)
                self.ok("close", f"q-{number}", 1)
        ledger = self.ledger.read_bytes()
        self.assertNotIn(b"\r", ledger)
        lines = ledger.decode("ascii").split("\n")[:-1]
        self.assertEqual(len(lines), len(texts))
        self.assertTrue(all(line.isprintable() for line in lines))

    def test_output_does_not_depend_on_the_console_code_page(self):
        environment = os.environ | {
            "HOME": str(self.home), "USERPROFILE": str(self.home), "PYTHONIOENCODING": "cp1252",
        }
        self.add(question="Dvořák?")
        result = subprocess.run(
            [sys.executable, str(SCRIPT), TOPIC, "list"], env=environment, capture_output=True, check=False
        )
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertIn(b"Dvo\\u0159\\u00e1k", result.stdout)

    # --- errors

    def test_a_missing_file_is_no_empty_list(self):
        commands = (("list",), ("answers",), ("standup",), ("close", "q-1", 1), ("seen", "q-1"))
        for command in commands:
            with self.subTest(command):
                self.assertIn("questions.json", self.refused(2, *command))

    def test_a_missing_folder_is_an_error(self):
        code, out, err = self.run_script("no-such-topic", "add", stdin=ASK)
        self.assertEqual((code, out), (2, ""), err)
        self.assertFalse((self.home / ".cache" / "no-such-topic").exists())

    def test_a_broken_file_is_an_error_and_stays(self):
        self.add()
        good = json.loads(self.file.read_text(encoding="utf-8"))
        broken = [
            b"", b"{", b"[]", b'{"questions": []}', b"\xff",
            json.dumps(good | {"format": "other"}).encode(),
            json.dumps(good | {"questions": {}}).encode(),
            json.dumps(good | {"questions": [{}]}).encode(),
        ]
        for content in broken:
            for command in (("list",), ("add",)):
                with self.subTest(content=content, command=command):
                    self.file.write_bytes(content)
                    self.refused(2, *command, stdin=ASK)

    def test_a_lost_file_is_not_started_again(self):
        self.add()
        self.ok("close", "q-1", 1)
        self.file.unlink()
        self.assertIn("broker.md", self.refused(2, "add", stdin=ASK))

    def test_unknown_id_and_asker_are_errors(self):
        self.add()
        self.refused(2, "close", "q-7", 1)
        self.refused(2, "close", "q-1", 7)
        self.refused(2, "answer", "q-7", stdin={"answer": "a", "by": "owner"})
        self.refused(2, "add-asker", "q-7", stdin={"asker": "a", "address": "b"})

    def test_wrong_arguments(self):
        for arguments in ((), ("nothing",), ("close", "q-1"), ("close", "1", 1), ("answer",), ("list", "q-1")):
            with self.subTest(arguments):
                self.refused(64, *arguments)
        for topic in ("..", "a/b", "a\\b", ""):
            with self.subTest(topic=topic):
                code, _, _ = self.run_script(topic, "list")
                self.assertEqual(code, 64)

    def test_the_number_of_open_questions_is_limited(self):
        self.add()
        store = json.loads(self.file.read_text(encoding="utf-8"))
        store["questions"] *= 200
        self.file.write_text(json.dumps(store), encoding="utf-8")
        self.assertIn("200", self.refused(2, "add", stdin=ASK))

    def test_a_held_file_is_tried_again(self):
        self.assertEqual(self.ok("add", stdin=ASK, failures=3), ["q-1"])
        self.assertEqual(sorted(path.name for path in self.folder.iterdir()), ["questions.json"])

    def test_a_file_that_stays_held_is_an_error_without_a_rest(self):
        self.add()
        self.refused(2, "add", stdin=ASK, failures=10**6)

    # --- the push guard

    def test_the_push_guard_lets_the_heredoc_call_through(self):
        text = "May I git push origin develop, gh pr merge 5 and gh issue close 7? EOF $(git push --force)"
        command = (
            f"python3 scripts/broker_questions.py {TOPIC} add <<'EOF'\n"
            f"{json.dumps(ASK | {'question': text})}\n"
            "EOF"
        )
        call = {"tool_name": "Bash", "tool_input": {"command": command}, "cwd": str(REPOSITORY)}
        guard = subprocess.run(
            [sys.executable, str(GUARD)], input=json.dumps(call), encoding="utf-8", capture_output=True, check=False
        )
        self.assertEqual(guard.returncode, 0, guard.stderr)
        stdin = re.fullmatch(r"[^\n]*\n(.*\n)EOF", command, re.DOTALL)[1]
        self.assertEqual(self.ok("add", stdin=stdin.encode("utf-8")), ["q-1"])
        self.assertEqual(self.records()[0]["question"], text)


if __name__ == "__main__":
    unittest.main()
