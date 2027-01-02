#!/usr/bin/env python3
"""Tests of gui_session.sh. Run: python3 .claude/skills/gui-acceptance/gui_session_test.py

The first part replaces Xvfb, openbox, xdotool, import and java with small programs. The fake Xvfb
listens on the socket of the display that the script names, as a server does.
The second part runs the real programs and takes about half a minute. It runs only if
GUI_SESSION_TEST_JAR names the jar to test: the gate has no jar of the commit that it checks.
"""

import os
import shutil
import signal
import socket
import subprocess
import sys
import tempfile
import time
import unittest
from pathlib import Path

SCRIPT = Path(__file__).resolve().parent / "gui_session.sh"
JAR = os.environ.get("GUI_SESSION_TEST_JAR")
# The display of the caller without its screen number, so that `:0.0` is `:0`.
CALLER_DISPLAY = os.environ.get("DISPLAY", "").split(".")[0]
REAL_TOOLS = ("Xvfb", "openbox", "xdotool", "import", "magick")
SYSTEM_TOOLS = ("bash", "uname", "sed", "dirname", "mkdir", "rm", "mv", "tail", "sleep", "setsid", "flock",
                "timeout", "readlink", "tr", "cp")
# A guard against a hang, not a measure of speed: a start that takes 0.65 s on an idle machine took
# over 10 s with its CPU shared with 24 busy loops. It is also longer than the 40 s that the limits of
# the script allow up to the start of the program (10 s each for the record and the readiness of Xvfb
# and of openbox), so that a stuck start ends with the message of the script.
SCRIPT_SECONDS = 60

LOOP = "while :; do sleep 0.05; done\n"
FAKE_XVFB = """
import os, signal, socket, sys, time
number = sys.argv[1].removeprefix(":")
path = f"/tmp/.X11-unix/X{number}"
lock_path = f"/tmp/.X{number}-lock"
taken = f"Server is already active for display {number}"

def drop(file):
    try:
        os.unlink(file)
    except FileNotFoundError:
        pass

def holder_is_dead(holder):
    if not holder.isdigit():
        return False
    try:
        os.kill(int(holder), 0)
    except PermissionError:
        return False
    except ProcessLookupError:
        return True
    return False

def given_up(claimed):
    # One record for each attempt, in the order that the script tried the numbers.
    with open(os.environ["FAKE_LOG"] + ".claims", "a", encoding="utf-8") as log:
        log.write(f"{number} {1 if claimed else 0}\\n")

def is_claimed():
    # A display is claimed by a lock file or by the socket that a live server listens on.
    if os.path.exists(lock_path):
        return True
    with open("/proc/net/unix", encoding="utf-8") as kernel:
        return any(line.split()[-1].removeprefix("@") == path for line in kernel if line.strip())

def claim_display_lock(owner):
    # A real Xvfb keeps the lock of the display that it took while it serves it, and one that ends
    # leaves its lock behind. A lock of an ended server stands in the way until someone takes it
    # over: wait for the holder's end, clear the stale lock and write our own. If a live holder
    # stands in the way for good, the write fails and a claim stays with the display all the same.
    deadline = time.monotonic() + 5
    while True:
        try:
            with open(lock_path, "x", encoding="utf-8") as lock:
                lock.write(f"{owner:>10}\\n")
            return True
        except FileExistsError:
            try:
                with open(lock_path, encoding="utf-8") as lock:
                    holder = lock.read().strip()
            except FileNotFoundError:
                continue
            if holder_is_dead(holder):
                drop(lock_path)
                continue
            if time.monotonic() >= deadline:
                return False
            time.sleep(0.01)

with open(os.environ["FAKE_LOG"] + ".numbers", "a+", encoding="utf-8") as log:
    log.write(number + "\\n")
    log.seek(0)
    attempts = len(log.readlines())

def taken_message():
    # A real Xvfb keeps the lock of the display that it took while it serves it. One that finds the
    # display taken ends here: with the lock of the winner still there, or with its own written now.
    # Both keep the search of the script from coming back to the number.
    claim_display_lock(os.environ["TAKEN_TOKEN"])
    given_up(True)
    sys.exit(taken)

if attempts <= int(os.environ.get("TAKEN_TIMES", "0")):
    taken_message()
if os.environ.get("XVFB_FAILS"):
    # The script decides in the next instant whether the number is worth another try. A copy of the
    # suite that runs along can claim it in just that instant: before the end, wait a moment for
    # such a claim, so that the record of the test tells a legitimate retry apart from a crash.
    claimed = is_claimed()
    deadline = time.monotonic() + 0.5
    while not claimed and time.monotonic() < deadline:
        time.sleep(0.01)
        claimed = is_claimed()
    given_up(claimed)
    sys.exit("boom from Xvfb")
if attempts <= int(os.environ.get("LOCKLESS_TIMES", "0")):
    # The number is claimed by a server that keeps no lock: wait until the claim of the test (or of
    # a copy of the suite that runs along) shows, so that the script meets it, then end as Xvfb does.
    deadline = time.monotonic() + 8
    while not is_claimed() and time.monotonic() < deadline:
        time.sleep(0.01)
    given_up(is_claimed())
    sys.exit(taken)
if not claim_display_lock(os.getpid()):
    given_up(True)
    sys.exit(taken)
with open(os.environ["FAKE_LOG"] + ".xvfb", "w", encoding="utf-8") as log:
    log.write(f"{os.environ.get('DISPLAY')} {os.environ.get('WAYLAND_DISPLAY')}")
server = socket.socket(socket.AF_UNIX)
server.bind(path)
server.listen()
with open(os.environ["FAKE_LOG"] + ".sockets", "a", encoding="utf-8") as log:
    log.write(f"{number} {os.stat(path).st_ino}\\n")
given_up(True)

def leave(*_):
    if not os.environ.get("KEEP_SOCKET"):
        drop(path)
    drop(lock_path)
    sys.exit(0)

signal.signal(signal.SIGTERM, leave)
while True:
    time.sleep(1)
"""
FAKES = {
    "openbox": LOOP,
    "xdotool": """
echo "$DISPLAY ${WAYLAND_DISPLAY:-} $*" >>"$FAKE_LOG"
case "$1" in
    search) [[ -e "$FAKE_LOG.ready" ]] && echo 4194305 ;;
    getwindowgeometry) [[ -z "${GEOMETRY_HANGS:-}" ]] || exit 124; echo "  Geometry: 800x600" ;;
    key) [[ "$3" != NoSuchKey ]] || echo "No such key name" >&2 ;;
esac
""",
    "import": 'echo "$DISPLAY picture"\n',
}
FAKE_JAVA = """
echo "$*" >"$FAKE_LOG.java"
echo "$PWD" >"$FAKE_LOG.folder"
[[ -z "${JAVA_FAILS:-}" ]] || { echo "boom from java" >&2; exit 1; }
[[ -z "${IGNORE_TERM:-}" ]] || trap '' TERM
: >"$FAKE_LOG.ready"
""" + LOOP


def write_program(path, body, interpreter="/usr/bin/env bash"):
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_text(f"#!{interpreter}\n{body}", encoding="utf-8", newline="\n")
    path.chmod(0o755)


def is_running(pid):
    try:
        stat = Path(f"/proc/{pid}/stat").read_text(encoding="utf-8")
    except FileNotFoundError:
        return False
    return stat.rsplit(") ", 1)[1][0] not in "ZX"


def is_served(number):
    """Whether a server has a socket at the path of the display."""
    path = f"/tmp/.X11-unix/X{number}"
    lines = Path("/proc/net/unix").read_text(encoding="utf-8").splitlines()
    return any(line.split()[-1].removeprefix("@") == path for line in lines)


def recorded_pids(session):
    """The pid of each process that the session has a record of."""
    return {path.stem: int(path.read_text(encoding="utf-8").split()[0]) for path in session.glob("*.proc")}


class ScriptTest(unittest.TestCase):
    def setUp(self):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.tmp = Path(tmp.name)
        self.session = self.tmp / "a session"

    def run_script(self, *args, env=None, script=SCRIPT, timeout=30):
        return subprocess.run(
            [shutil.which("bash"), str(script), *map(str, args)], check=False, capture_output=True,
            encoding="utf-8", cwd=self.tmp, env=env, timeout=timeout,
        )

    def assert_exit(self, code, result, text=""):
        self.assertEqual(code, result.returncode, result.stdout + result.stderr)
        self.assertIn(text, result.stderr)


@unittest.skipUnless(sys.platform == "linux", "gui_session.sh runs on Linux only")
@unittest.skipUnless(os.path.isdir("/tmp/.X11-unix"), "NOT RUN, there is no /tmp/.X11-unix")
class FakeProgramsTest(ScriptTest):
    def setUp(self):
        super().setUp()
        self.bin = self.tmp / "bin"
        self.bin.mkdir()
        for tool in SYSTEM_TOOLS:
            (self.bin / tool).symlink_to(shutil.which(tool))
        for name, body in FAKES.items():
            write_program(self.bin / name, body)
        write_program(self.bin / "Xvfb", FAKE_XVFB, sys.executable)
        write_program(self.tmp / "jdk/bin/java", FAKE_JAVA)
        self.jar = self.tmp / "app.jar"
        self.jar.touch()
        self.log = self.tmp / "fake.log"
        # A real Xvfb writes its pid into the lock of the display that it takes. The fake that lost
        # the race writes the pid of this test instead: another suite of the same pid runs never,
        # so the cleanup knows the locks of this run alone and leaves the locks of others alone.
        self.token = str(os.getpid())
        self.taken_lock = f"{self.token:>10}\n"
        self.env = {
            "PATH": str(self.bin), "JAVA_HOME": str(self.tmp / "jdk"), "FAKE_LOG": str(self.log),
            "DISPLAY": ":0", "WAYLAND_DISPLAY": "wayland-0", "TAKEN_TOKEN": self.token,
        }
        self.numbers = []
        self.addCleanup(self.remove_leftovers)

    def remove_leftovers(self):
        killed = self.started_here()
        for pid in killed:
            os.kill(pid, signal.SIGKILL)
        # A server is still listening for a moment after KILL, and the kernel stops answering a
        # display only when the socket of its server closes. The start of the next test must not
        # meet that name: wait until every display of this test is free again.
        deadline = time.monotonic() + 5
        while (any(map(is_running, killed)) or any(map(is_served, self.numbers))) and time.monotonic() < deadline:
            time.sleep(0.01)
        for number in self.tried_numbers():
            lock = Path(f"/tmp/.X{number}-lock")
            try:
                owner = lock.read_text(encoding="utf-8").strip()
            except FileNotFoundError:
                continue
            # A lock that a fake of this process lost the race for, or one whose fake is dead now.
            # The lock of a live server, of another copy or of a real Xvfb, stays where it is.
            if owner == self.token or (owner.isdigit() and not is_running(int(owner))):
                lock.unlink(missing_ok=True)
        # A real session can have the number by now, and the kept socket of a server of another copy
        # of the suite must stand for the check of its own stop: unlink only a socket that a fake of
        # this test bound, and only when no server holds it at this moment. The numbers of the tries
        # that ended before the display record was written are in it, so that no socket of an ended
        # start is left to stand in the way of the next one.
        holders = self.socket_holders()
        for number in dict.fromkeys([*self.tried_numbers(), *self.numbers]):
            socket_file = Path(f"/tmp/.X11-unix/X{number}")
            try:
                inode = socket_file.stat().st_ino
            except FileNotFoundError:
                continue
            if not is_served(number) and holders.get(number) == inode:
                socket_file.unlink()

    def tried_numbers(self):
        """The display numbers that the fake Xvfb was started with, in order."""
        log = Path(f"{self.log}.numbers")
        return [int(line) for line in log.read_text(encoding="utf-8").split()] if log.exists() else []

    def claim_records(self):
        """The (display, was the number claimed at its end) record of each attempted Xvfb, in order."""
        log = Path(f"{self.log}.claims")
        return [line.split() for line in log.read_text(encoding="utf-8").splitlines()] if log.exists() else []

    def socket_holders(self):
        """The inode of each socket that a fake of this test has bound, per display number."""
        log = Path(f"{self.log}.sockets")
        if not log.exists():
            return {}
        return {int(number): int(inode) for number, inode in
                (line.split() for line in log.read_text(encoding="utf-8").splitlines())}

    def is_claimed(self, number):
        """Whether anything holds the display: the lock of an Xvfb or the socket of a server."""
        return Path(f"/tmp/.X{number}-lock").is_file() or is_served(number)

    def started_here(self):
        """The processes that name the folder of this test on their command line."""
        pids = []
        for process in Path("/proc").glob("[0-9]*"):
            try:
                command = (process / "cmdline").read_bytes()
            except OSError:
                continue
            if str(self.tmp).encode() in command and is_running(process.name):
                pids.append(int(process.name))
        return pids

    def gui(self, *args, **env):
        return self.run_script(*args, env={**self.env, **env})

    def start(self, **env):
        result = self.gui("start", self.session, "--jar", self.jar, "--", "exampleGui", "a name", **env)
        if (self.session / "display").is_file():
            self.numbers.append(int((self.session / "display").read_text(encoding="utf-8")))
        return result

    def started(self, **env):
        # The fake java writes it, and the fake xdotool finds the window only then.
        Path(f"{self.log}.ready").unlink(missing_ok=True)
        self.assert_exit(0, self.start(**env))
        return recorded_pids(self.session)

    def start_in_background(self, **env):
        """A `start` that goes on while the test does, and the file with all that it prints."""
        command = [shutil.which("bash"), str(SCRIPT), "start", str(self.session), "--jar", str(self.jar),
                   "--", "edit"]
        output = self.tmp / "start.output"
        with output.open("wb") as sink:
            script = subprocess.Popen(command, env={**self.env, **env}, cwd=self.tmp, stdout=sink,
                                      stderr=subprocess.STDOUT)
        return script, output

    def wait_for_script(self, script, output, ready):
        """Wait for `ready` while the script runs, and fail with what the script has to say."""
        deadline = time.monotonic() + SCRIPT_SECONDS
        while True:
            # Asked before `ready`: what the script did just before its end still counts.
            ended = script.poll() is not None
            if ready():
                return
            if ended or time.monotonic() >= deadline:
                break
            time.sleep(0.01)
        state = "ended too early" if ended else f"still ran after {SCRIPT_SECONDS} s and got TERM"
        if not ended:
            script.terminate()
            try:
                script.wait(timeout=20)
            except subprocess.TimeoutExpired:
                script.kill()
                script.wait()
        self.fail(f"the script {state}, exit code {script.returncode}:\n{output.read_text(encoding='utf-8')}")

    def calls(self):
        return self.log.read_text(encoding="utf-8").splitlines() if self.log.exists() else []

    def assert_all_ended(self, pids):
        self.assertEqual([], [name for name, pid in pids.items() if is_running(pid)])
        self.assertEqual({}, recorded_pids(self.session))

    def test_wrong_arguments_exit_64_and_do_nothing(self):
        s = self.session
        for args in (
            (), ("start",), ("stop", ""), ("nothing", s), ("start", s), ("start", s, "exampleGui"),
            ("start", s, "--jar"), ("start", s, "--file"), ("start", s, "--file", self.jar), ("stop", s, "extra"), ("shot", s), ("shot", s, "picture.jpg"),
            ("click", s, 1), ("click", s, 1600, 1), ("click", s, 1, 1000), ("click", s, -1, 1),
            ("click", s, "08", 1), ("click", s, "a[0]", 1), ("click", s, 1, 1, 9), ("key", s, "a b"),
            ("key", s, "--window"), ("type", s, ""), ("drag", s, 1, 1, 1), ("drag", s, 1, 1, 1, 5000),
        ):
            with self.subTest(args=args):
                self.assert_exit(64, self.gui(*args))
        self.assertFalse(s.exists())
        self.assertEqual([], self.calls())

    def test_another_system_is_refused(self):
        (self.bin / "uname").unlink()
        write_program(self.bin / "uname", "echo MINGW64_NT\n")
        self.assert_exit(2, self.gui("stop", self.session), "Linux only")

    def test_a_missing_program_exits_two_and_starts_nothing(self):
        for name in ("Xvfb", *FAKES, "setsid"):
            with self.subTest(name=name):
                (self.bin / name).rename(self.tmp / name)
                self.assert_exit(2, self.start(), f"program not found: {name}")
                (self.tmp / name).rename(self.bin / name)
        self.assert_exit(2, self.start(JAVA_HOME=str(self.tmp)), "Java 25 not found")
        self.assertFalse(self.session.exists())

    def test_without_the_default_jar_the_gradle_task_is_named(self):
        script = self.tmp / "repo/.claude/skills/gui-acceptance" / SCRIPT.name
        script.parent.mkdir(parents=True)
        shutil.copy(SCRIPT, script)
        result = self.run_script("start", self.session, "--", "edit", env=self.env, script=script)
        self.assert_exit(2, result, "./gradlew :desktop-ui:shadowJar")
        self.assertIn(str(self.tmp / "repo/desktop-ui/build/libs/interlockSim.jar"), result.stderr)

    def test_start_runs_the_jar_and_stop_ends_all_three(self):
        result = self.start()
        self.assert_exit(0, result)
        number = self.numbers[0]
        self.assertIn(f"display :{number}", result.stdout)
        self.assertIn("Geometry: 800x600", result.stdout)
        self.assertIn(number, range(100, 1000))
        self.assertEqual("None None", Path(f"{self.log}.xvfb").read_text(encoding="utf-8"))
        pids = recorded_pids(self.session)
        self.assertEqual({"xvfb", "openbox", "app"}, set(pids))
        # They outlive the shell of `start`, each in a session of its own.
        self.assertEqual(pids, {name: os.getsid(pid) for name, pid in pids.items()})
        # The Xvfb keeps the lock of its display with its own pid in it, as a real Xvfb does.
        self.assertEqual(f"{pids['xvfb']:>10}\n", Path(f"/tmp/.X{number}-lock").read_text(encoding="utf-8"))
        java_line = Path(f"{self.log}.java").read_text(encoding="utf-8")
        self.assertIn(f"-ea -Djava.util.prefs.userRoot={self.session}/prefs -jar {self.jar} exampleGui a name",
                      java_line)
        self.assert_exit(0, self.gui("stop", self.session))
        self.assert_all_ended(pids)
        # The socket of the display of this session is gone. A server of a copy of the suite that
        # runs along can have the number by then: its socket is a new one, at another inode.
        inode = self.socket_holders().get(number)
        if inode is not None:
            socket_file = Path(f"/tmp/.X11-unix/X{number}")
            self.assertFalse(socket_file.exists() and socket_file.stat().st_ino == inode,
                             "the socket of the display of this session is left over")
        self.assert_exit(2, self.gui("stop", self.session), "no session")

    def test_input_goes_only_to_the_display_of_the_session(self):
        self.started()
        display = f":{self.numbers[0]}"
        before = len(self.calls())
        for args in (("click", 10, 20), ("click", 1599, 999, 3), ("key", "ctrl+s"), ("type", "a b"),
                     ("drag", 0, 0, 100, 50)):
            with self.subTest(args=args):
                self.assert_exit(0, self.gui(args[0], self.session, *args[1:]))
        calls = self.calls()[before:]
        self.assertEqual({display}, {call.split()[0] for call in calls})
        self.assertNotIn("wayland", "".join(calls))
        self.assertEqual(f"{display}  mousemove 10 20 click 1", calls[0])
        self.assertIn("mousedown 1 sleep 0.03 mousemove 10 5 ", calls[-1])
        self.assertTrue(calls[-1].endswith("mousemove 100 50 sleep 0.1 mouseup 1"), calls[-1])
        self.assert_exit(1, self.gui("key", self.session, "NoSuchKey"), "No such key name")

    def test_shot_writes_a_new_file_and_never_overwrites_one(self):
        self.started()
        picture = self.tmp / "a picture.png"
        self.assert_exit(0, self.gui("shot", self.session, picture))
        self.assertEqual(f":{self.numbers[0]} picture\n", picture.read_text(encoding="utf-8"))
        picture.write_text("mine", encoding="utf-8")
        self.assert_exit(64, self.gui("shot", self.session, picture), "file exists")
        self.assertEqual("mine", picture.read_text(encoding="utf-8"))
        write_program(self.bin / "import", "exit 1\n")
        self.assert_exit(1, self.gui("shot", self.session, self.tmp / "none.png"), "no picture")
        self.assertFalse((self.tmp / "none.png").exists())

    def test_a_display_that_is_not_the_one_of_the_session_is_refused(self):
        pids = self.started()
        record = self.session / "display"
        own = record.read_text(encoding="utf-8")
        before = len(self.calls())
        for forged in ("0\n", "29999\n", ":0\n"):
            with self.subTest(forged=forged):
                record.write_text(forged, encoding="utf-8")
                self.assert_exit(2, self.gui("click", self.session, 1, 1))
                self.assert_exit(2, self.gui("shot", self.session, self.tmp / "p.png"))
        self.assertEqual(before, len(self.calls()))
        record.write_text(own, encoding="utf-8")
        self.assert_exit(0, self.gui("stop", self.session))
        self.assert_all_ended(pids)

    def test_a_stale_session_takes_no_input_and_can_be_stopped(self):
        pids = self.started()
        os.kill(pids["xvfb"], signal.SIGTERM)
        deadline = time.monotonic() + 5
        while is_running(pids["xvfb"]):
            self.assertLess(time.monotonic(), deadline)
            time.sleep(0.01)
        self.assert_exit(2, self.gui("click", self.session, 1, 1), "has ended")
        self.assert_exit(1, self.start(), "live session")
        self.assert_exit(0, self.gui("stop", self.session))
        self.assert_all_ended(pids)

    def test_a_reused_pid_is_not_taken_for_the_session(self):
        with subprocess.Popen([shutil.which("sleep"), "30"]) as stranger:
            self.addCleanup(stranger.kill)
            self.session.mkdir()
            for name in ("xvfb", "openbox", "app"):
                (self.session / f"{name}.proc").write_text(f"{stranger.pid} 1\n", encoding="utf-8")
            (self.session / "display").write_text("29999\n", encoding="utf-8")
            self.assert_exit(2, self.gui("click", self.session, 1, 1), "has ended")
            self.assert_exit(0, self.gui("stop", self.session))
            self.assertIsNone(stranger.poll())
            stranger.kill()

    def test_a_damaged_record_exits_two(self):
        self.session.mkdir()
        (self.session / "xvfb.proc").write_text("-1 x\n", encoding="utf-8")
        self.assert_exit(2, self.gui("stop", self.session), "damaged")
        (self.session / "xvfb.proc").unlink()

    def damaged_display(self, text):
        """A session whose display record the script did not write."""
        pids = self.started()
        (self.session / "display").write_text(text, encoding="utf-8")
        self.assert_exit(2, self.gui("click", self.session, 1, 1),
                         f"damaged session file: {self.session}/display")
        return pids

    def test_an_empty_display_file_exits_two(self):
        pids = self.damaged_display("")
        self.assert_exit(2, self.gui("stop", self.session),
                         f"damaged session file: {self.session}/display")
        self.assert_all_ended(pids)

    def test_a_display_file_without_a_newline_exits_two(self):
        pids = self.damaged_display("29999")
        self.assert_exit(2, self.gui("stop", self.session),
                         f"damaged session file: {self.session}/display")
        self.assert_all_ended(pids)

    def test_a_program_that_ignores_term_is_killed(self):
        pids = self.started(IGNORE_TERM="1")
        began = time.monotonic()
        self.assert_exit(0, self.gui("stop", self.session))
        self.assertGreater(time.monotonic() - began, 4)
        self.assert_all_ended(pids)

    def test_a_socket_that_is_left_over_fails_stop(self):
        pids = self.started(KEEP_SOCKET="1")
        self.assert_exit(1, self.gui("stop", self.session), "left over")
        self.assert_all_ended(pids)

    def test_a_failed_start_stops_what_it_started(self):
        result = self.start(JAVA_FAILS="1")
        self.assert_exit(1, result, "boom from java")
        self.assert_all_ended({})
        self.assertEqual([], self.started_here())

    def wait_for_free_display(self, number, deadline):
        path = f"/tmp/.X11-unix/X{number}"
        while Path(path).exists() or is_served(number):
            self.assertLess(time.monotonic(), deadline, f"display :{number} never became free")
            time.sleep(0.01)

    def serve(self, number):
        """A server that has only the path of the display, as some have."""
        server = socket.socket(socket.AF_UNIX)
        self.addCleanup(server.close)
        path = f"/tmp/.X11-unix/X{number}"
        # A name that another server has just given up can still be in the way, and a claim of the
        # copy of the suite that runs along can land on it: wait for the name to be free, take it,
        # and wait for a free name again if that take lost a race.
        deadline = time.monotonic() + 20
        self.wait_for_free_display(number, deadline)
        try:
            server.bind(path)
        except OSError:
            self.wait_for_free_display(number, deadline)
            server.bind(path)
        self.addCleanup(Path(path).unlink, missing_ok=True)
        server.listen()
        return Path(path)

    def test_a_display_that_another_server_has_is_not_taken(self):
        number = next(
            n for n in range(100, 1000)
            if not (os.path.exists(f"/tmp/.X11-unix/X{n}") or os.path.exists(f"/tmp/.X{n}-lock") or is_served(n))
        )
        path = self.serve(number)
        inode = path.stat().st_ino
        self.started()
        self.assertNotEqual(number, self.numbers[0])
        self.assert_exit(0, self.gui("stop", self.session))
        self.assertEqual(inode, path.stat().st_ino)

    def test_stop_leaves_a_server_that_took_the_number_over(self):
        pids = self.started()
        os.kill(pids["xvfb"], signal.SIGTERM)
        deadline = time.monotonic() + 5
        while is_running(pids["xvfb"]):
            self.assertLess(time.monotonic(), deadline)
            time.sleep(0.01)
        path = self.serve(self.numbers[0])
        inode = path.stat().st_ino
        self.assert_exit(0, self.gui("stop", self.session))
        self.assertEqual(inode, path.stat().st_ino)
        self.assert_all_ended(pids)

    def test_a_locked_folder_is_refused(self):
        import fcntl  # not on Windows, where this whole test is skipped

        pids = self.started()
        folder = os.open(self.session, os.O_RDONLY)
        try:
            fcntl.flock(folder, fcntl.LOCK_EX)
            self.assert_exit(1, self.start(), "another start or stop")
            self.assert_exit(1, self.gui("stop", self.session), "another start or stop")
            self.assertTrue(all(map(is_running, pids.values())))
        finally:
            os.close(folder)
        self.assert_exit(0, self.gui("stop", self.session))

    def test_term_while_a_program_is_on_its_way_leaves_nothing(self):
        real = shutil.which("setsid")
        (self.bin / "setsid").unlink()
        write_program(self.bin / "setsid", f"""
[[ "$*" != *app.proc* ]] || {{ : >"$FAKE_LOG.delayed"; sleep 1; }}
exec {real} "$@"
""")
        script, output = self.start_in_background()
        with script:
            self.wait_for_script(script, output, Path(f"{self.log}.delayed").exists)
            self.numbers.append(int((self.session / "display").read_text(encoding="utf-8")))
            script.terminate()
            self.assertEqual(1, script.wait(timeout=20), output.read_text(encoding="utf-8"))
        self.assertEqual([], self.started_here())
        self.assertEqual({}, recorded_pids(self.session))

    def test_a_wait_for_a_script_that_has_ended_shows_why(self):
        script, output = self.start_in_background(XVFB_FAILS="1")
        with script, self.assertRaisesRegex(AssertionError, r"ended too early, exit code 1:(.|\n)*boom from Xvfb"):
            self.wait_for_script(script, output, Path(f"{self.log}.delayed").exists)

    def test_stop_needs_no_record_of_the_xvfb(self):
        self.session.mkdir()
        with subprocess.Popen([shutil.which("sleep"), "30"]) as program:
            self.addCleanup(program.kill)
            stat = Path(f"/proc/{program.pid}/stat").read_text(encoding="utf-8")
            started = stat.rsplit(") ", 1)[1].split()[19]
            (self.session / "app.proc").write_text(f"{program.pid} {started}\n", encoding="utf-8")
            self.assert_exit(0, self.gui("stop", self.session))
            self.assertIsNotNone(program.wait(timeout=5))

    def test_a_damaged_record_does_not_keep_the_other_programs_alive(self):
        pids = self.started()
        record = self.session / "app.proc"
        record.write_text("x\n", encoding="utf-8")
        self.assert_exit(2, self.gui("stop", self.session), "damaged")
        self.assertEqual([False, False, True], [is_running(pids[name]) for name in ("xvfb", "openbox", "app")])
        self.assertEqual(["app.proc"], [path.name for path in self.session.glob("*.proc")])
        record.unlink()

    def test_a_window_that_cannot_be_read_fails_the_start(self):
        self.assert_exit(1, self.start(GEOMETRY_HANGS="1"), "cannot read the window")
        self.assert_all_ended({})
        self.assertEqual([], self.started_here())

    def test_start_does_not_write_into_a_folder_with_other_files(self):
        self.session.mkdir()
        (self.session / "app.log").write_text("mine", encoding="utf-8")
        self.assert_exit(64, self.start(), "not a session folder")
        self.assertEqual(["app.log"], os.listdir(self.session))
        self.assertEqual("mine", (self.session / "app.log").read_text(encoding="utf-8"))

    def test_cdpath_does_not_change_the_default_jar(self):
        repo = self.tmp / "repo"
        script = Path(".claude/skills/gui-acceptance") / SCRIPT.name
        (repo / script).parent.mkdir(parents=True)
        shutil.copy(SCRIPT, repo / script)
        result = subprocess.run(
            [shutil.which("bash"), str(script), "start", str(self.session), "--", "edit"], check=False,
            capture_output=True, encoding="utf-8", cwd=repo, env={**self.env, "CDPATH": str(repo)}, timeout=30)
        self.assert_exit(2, result, f"jar not found: {repo}/desktop-ui/build/libs/interlockSim.jar")

    def test_a_program_that_has_ended_takes_no_input_and_gives_no_picture(self):
        pids = self.started()
        os.kill(pids["app"], signal.SIGKILL)
        deadline = time.monotonic() + 5
        while is_running(pids["app"]):
            self.assertLess(time.monotonic(), deadline)
            time.sleep(0.01)
        before = len(self.calls())
        picture = self.tmp / "black.png"
        for args in (("shot", picture), ("click", 1, 1), ("key", "Return"), ("type", "a"), ("drag", 1, 1, 2, 2)):
            with self.subTest(args=args):
                self.assert_exit(2, self.gui(args[0], self.session, *args[1:]), f"{self.session}/app.log, then run stop")
        self.assertFalse(picture.exists())
        self.assertEqual(before, len(self.calls()))
        self.assert_exit(0, self.gui("stop", self.session))

    def test_the_program_runs_in_the_session_and_a_relative_jar_is_found(self):
        self.assert_exit(0, self.gui("start", self.session, "--jar", "app.jar", "--", "edit"))
        self.numbers.append(int((self.session / "display").read_text(encoding="utf-8")))
        deadline = time.monotonic() + 5
        folder = Path(f"{self.log}.folder")
        program = recorded_pids(self.session)["app"]
        while not (folder.exists() and folder.read_text(encoding="utf-8")):
            log = (self.session / "app.log").read_text(encoding="utf-8")
            self.assertTrue(is_running(program), f"the program ended too early:\n{log}")
            self.assertLess(time.monotonic(), deadline, f"the program still runs and wrote no folder:\n{log}")
            time.sleep(0.01)
        self.assertEqual(f"{self.session}/work\n", folder.read_text(encoding="utf-8"))
        self.assertIn(f"-jar {self.jar} edit", Path(f"{self.log}.java").read_text(encoding="utf-8"))
        self.assert_exit(0, self.gui("stop", self.session))

    def test_help_exits_zero_and_tells_what_a_caller_must_know(self):
        result = self.gui("--help")
        self.assert_exit(0, result)
        for text in ("start <session-dir>", "[--file <path>]...", "1600x1000", "ctrl+s", "must be absolute",
                     "JAVA_TOOL_OPTIONS"):
            self.assertIn(text, result.stdout)

    def test_without_a_session_the_next_step_is_named(self):
        for args in (("click", self.session, 1, 1), ("stop", self.session)):
            with self.subTest(args=args):
                self.assert_exit(2, self.gui(*args), "run start first")

    def test_shot_into_a_missing_folder_gives_one_message(self):
        self.started()
        result = self.gui("shot", self.session, self.tmp / "none/p.png")
        self.assert_exit(2, result, f"cannot write into the folder: {self.tmp}/none")
        self.assertEqual(1, len(result.stderr.splitlines()), result.stderr)

    def source(self, name, text):
        path = self.tmp / name
        path.parent.mkdir(parents=True, exist_ok=True)
        path.write_text(text, encoding="utf-8")
        return path

    def start_with(self, *files, **env):
        options = [argument for file in files for argument in ("--file", file)]
        result = self.gui("start", self.session, "--jar", self.jar, *options, "--", "simgui", "loop.xml", **env)
        if (self.session / "display").is_file():
            self.numbers.append(int((self.session / "display").read_text(encoding="utf-8")))
        return result

    def test_files_are_copied_into_the_folder_of_the_program(self):
        self.source("in/loop.xml", "relative").chmod(0o444)
        other = self.source("in/a name ř.xml", "absolute")
        self.assert_exit(0, self.start_with("in/loop.xml", other))
        work = self.session / "work"
        self.assertEqual("relative", (work / "loop.xml").read_text(encoding="utf-8"))
        self.assertEqual("absolute", (work / other.name).read_text(encoding="utf-8"))
        self.assertTrue(os.access(work / "loop.xml", os.W_OK), "the program cannot save it")
        self.assert_exit(0, self.gui("stop", self.session))
        (work / "loop.xml").write_text("saved by the program", encoding="utf-8")
        self.assert_exit(64, self.start_with("in/loop.xml"), "file exists")
        self.assertEqual("saved by the program", (work / "loop.xml").read_text(encoding="utf-8"))
        self.assertEqual({}, recorded_pids(self.session))

    def test_a_missing_file_or_a_name_twice_starts_nothing(self):
        first = self.source("a/loop.xml", "a")
        second = self.source("b/loop.xml", "b")
        self.assert_exit(2, self.start_with(first, "none.xml"), "no readable file: none.xml")
        self.assert_exit(64, self.start_with(first, second), "two files with the name loop.xml")
        self.assertFalse(self.session.exists())

    def test_a_failed_start_takes_its_copies_away(self):
        file = self.source("loop.xml", "x")
        self.assert_exit(1, self.start_with(file, JAVA_FAILS="1"))
        self.assertEqual([], list((self.session / "work").iterdir()))
        self.assert_exit(0, self.start_with(file))
        self.assert_exit(0, self.gui("stop", self.session))

    def test_a_display_that_is_taken_meanwhile_gives_the_next_number(self):
        pids = self.started(TAKEN_TIMES="2")
        tried = self.tried_numbers()
        # The search gave up at least the first two numbers, and a second copy of the suite that
        # runs at the same time can claim more on the way. None of them comes back, and the session
        # runs on the last one. That a given-up number is still claimed now is left to the one that
        # claimed it: its own search and end of session can have come first.
        records = self.claim_records()
        self.assertEqual(len(tried), len(set(tried)), tried)
        self.assertGreaterEqual(len(tried), 3, tried)
        self.assertEqual(tried[-1], self.numbers[0])
        for number, was_claimed in records[:-1]:
            self.assertTrue(int(was_claimed) or self.is_claimed(number), (tried, records))
        self.assert_exit(0, self.gui("stop", self.session))
        self.assert_all_ended(pids)

    def test_a_claim_without_a_lock_is_retried(self):
        # A server can hold a display over a socket with no lock file at all. The script must let the
        # claim stand and search on, while a plain crash, with no claim, still ends the start.
        script, output = self.start_in_background(LOCKLESS_TIMES="1")
        with script:
            self.wait_for_script(script, output, self.tried_numbers)
            claimed = self.serve(self.tried_numbers()[0])
            inode = claimed.stat().st_ino
            self.assertEqual(0, script.wait(timeout=30), (claimed, output.read_text(encoding="utf-8")))
        tried = self.tried_numbers()
        self.numbers.append(int((self.session / "display").read_text(encoding="utf-8")))
        # The first display was claimed by the server of this test. The search went on to another
        # one, and a copy of the suite that runs along can claim numbers in between, none of which
        # comes back.
        records = self.claim_records()
        self.assertEqual(len(tried), len(set(tried)), tried)
        self.assertGreaterEqual(len(tried), 2, tried)
        self.assertEqual(tried[-1], self.numbers[0])
        self.assertEqual(inode, claimed.stat().st_ino, "the claim was taken away")
        for number, was_claimed in records[:-1]:
            self.assertTrue(int(was_claimed) or self.is_claimed(number), (tried, records))
        self.assert_exit(0, self.gui("stop", self.session))
        self.assert_all_ended(recorded_pids(self.session))

    def test_the_search_for_a_display_has_a_limit(self):
        self.assert_exit(1, self.start(TAKEN_TIMES="1000"), "Server is already active")
        tried = self.tried_numbers()
        # The search ends at or under the limit of the attempts. With no second set of searches
        # running along it ends with the try that the limit names; the claim of an attempt can end
        # in the meantime, and then the search is right to end early. Every gave-up number was
        # claimed at the end of its attempt, and none of them comes back.
        self.assertLessEqual(len(tried), 20, tried)
        self.assertEqual(len(tried), len(set(tried)), tried)
        self.assertTrue(tried, "the search made no attempt")
        records = self.claim_records()
        self.assertEqual(len(records), len(tried), (tried, records))
        self.assertTrue(all(int(was_claimed) for _, was_claimed in records), (tried, records))
        # Most of the locks of the gave-up tries name the token of this suite.
        ours = [number for number in tried
                if Path(f"/tmp/.X{number}-lock").is_file()
                and Path(f"/tmp/.X{number}-lock").read_text(encoding="utf-8") == self.taken_lock]
        self.assertTrue(ours, tried)
        self.assert_all_ended({})

    def test_an_xvfb_that_fails_for_another_reason_is_not_tried_again(self):
        self.assert_exit(1, self.start(XVFB_FAILS="1"), "boom from Xvfb")
        records = self.claim_records()
        # A number that another party claims while the search runs is worth a new try, also for a
        # copy of the suite that runs along. A number that nothing claims is not: every attempt
        # before the last one must have seen the claim that brought the search further.
        self.assertTrue(records, "the search made no attempt")
        for number, was_claimed in records[:-1]:
            self.assertTrue(int(was_claimed) or self.is_claimed(number),
                            f"the search went on from :{number} with no claim, records: {records}")
        self.assert_all_ended({})

    def test_two_sessions_run_side_by_side(self):
        first = self.started()
        self.session = self.tmp / "other"
        second = self.started()
        self.assertNotEqual(self.numbers[0], self.numbers[1])
        self.assert_exit(0, self.gui("stop", self.session))
        self.assert_all_ended(second)
        self.assertTrue(all(map(is_running, first.values())))
        self.session = self.tmp / "a session"
        self.assert_exit(0, self.gui("stop", self.session))
        self.assert_all_ended(first)


def missing_for_the_gui():
    missing = [tool for tool in REAL_TOOLS if not shutil.which(tool)]
    if not JAR:
        return [*missing, "GUI_SESSION_TEST_JAR=<path of interlockSim.jar>"]
    # A wrong path is not skipped: `start` fails and names it.
    return missing


@unittest.skipUnless(sys.platform == "linux", "gui_session.sh runs on Linux only")
@unittest.skipIf(missing_for_the_gui(), f"NOT RUN, the real GUI needs: {', '.join(missing_for_the_gui())}")
class RealGuiTest(ScriptTest):
    """Places on the screen are those of the window of `exampleGui shuntingLoop` at its default place."""

    CLOCK = "215x20+130+160"
    PAUSE = (446, 169)

    def setUp(self):
        super().setUp()
        self.addCleanup(self.run_script, "stop", self.session)
        self.shots = 0

    def start(self):
        result = self.run_script(
            "start", self.session, "--jar", Path(JAR).resolve(), "--", "exampleGui", "shuntingLoop", "3600",
            timeout=90)
        self.assert_exit(0, result)
        return recorded_pids(self.session)

    def clock(self):
        self.shots += 1
        picture = self.tmp / f"{self.shots}.png"
        self.assert_exit(0, self.run_script("shot", self.session, picture))
        return subprocess.run(
            [shutil.which("magick"), str(picture), "-crop", self.CLOCK, "-format", "%#", "info:"],
            check=True, capture_output=True, encoding="utf-8",
        ).stdout

    def clock_runs(self):
        before = self.clock()
        time.sleep(5)
        return before != self.clock()

    def assert_stop_leaves_nothing(self, pids):
        number = (self.session / "display").read_text(encoding="utf-8").strip()
        self.assertNotEqual(CALLER_DISPLAY, f":{number}")
        self.assert_exit(0, self.run_script("stop", self.session))
        self.assertEqual([], [name for name, pid in pids.items() if is_running(pid)])
        self.assertFalse(Path(f"/tmp/.X11-unix/X{number}").exists())

    def test_pause_stops_the_clock_and_stop_leaves_nothing(self):
        pids = self.start()
        time.sleep(2)
        self.assertTrue(self.clock_runs(), "the clock does not run")
        self.assert_exit(0, self.run_script("click", self.session, *self.PAUSE))
        time.sleep(2)
        self.assertFalse(self.clock_runs(), "the clock runs after Pause")
        self.assert_exit(0, self.run_script("click", self.session, *self.PAUSE))
        time.sleep(1)
        self.assertTrue(self.clock_runs(), "the clock stands after resume, or the run has ended")
        self.assert_stop_leaves_nothing(pids)

    def test_stop_cleans_up_after_a_jar_that_was_killed(self):
        pids = self.start()
        os.kill(pids["app"], signal.SIGKILL)
        self.assert_stop_leaves_nothing(pids)


if __name__ == "__main__":
    unittest.main(verbosity=2)
