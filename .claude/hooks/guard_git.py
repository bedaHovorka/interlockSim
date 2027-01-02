#!/usr/bin/env python3
"""PreToolUse guard for Bash calls of Claude Code sessions in interlockSim.

It reads the tool call as JSON on stdin and exits with 2 (the only code that blocks a tool call) when the
command would do one of the owner-only or unsafe actions below. The reason goes to stderr, where the
session reads it.

Blocked:
  - a push of a commit that has no recorded gate pass (scripts/gate.sh writes the pass)
  - a push in one command line with a step that moves the branch (the pass is checked before the line runs)
  - a push to develop or main, a plain --force, a +refspec, a delete of a remote branch
  - merge and close by any route (gh pr merge, gh pr close, gh issue close, gh stack merge, gh api)
  - gh api on a repository security advisory, except GET and the creation of a draft (POST on
    repos/<owner>/<repo>/security-advisories with literal words and --input <file>, a payload that the guard
    can read). In such a call each variable is in double quotes, there is one word that is no option, and
    each option is one that gh api has
  - gh api with a variable, a substitution or a brace in front of `api`, or with a brace expansion after it
  - a PR that is not a draft (gh pr create without --draft, gh pr ready, --open of gh stack submit and link)
  - gh stack link with a branch name (it pushes it), with a number that a local branch uses or that the
    same line will create as a branch, and with any row when the directory of the line cannot be read
  - a gh api payload file that the guard cannot read, is not a plain file or is bigger than 1000000
    bytes (when the line creates the file itself first, the text of the line counts), and a relative
    payload after a `cd` that the guard cannot follow
  - pkill or killall on Gradle by pattern
  - a call on stdin that the guard cannot read, when its text holds a word such as push or merge, or the
    words gh and api
  - a heredoc without an end line whose text holds one of these

In a text of an inner shell that the guard cannot read (`sh -c`, `eval`, `env -S`) and that holds no such
word, a word such as commit or checkout (or a pair such as `stack add`) counts as a step that ran; the
counting also applies to a text of `cmd` or PowerShell, which reaches the same unreadable path. After
such an `eval` that holds a `cd` or the like, the directory is unknown.

Limits: the guard reads the command text. It follows `cd`, `git -C`, `rtk`, `sh -c`, `eval`, `$(...)`,
subshells, `env -S`, `winpty`, `start`, `cmd /c`, `powershell -c` and `gh -R`, and it blocks a push whose
directory or refspec it cannot read. After a `cd` or the like inside cmd or PowerShell the directory is
unknown. A folder of another repository that a wrapper option names (`env -C`, `sudo -D`, `start /D`,
`-WorkingDirectory`) does not replace the folder of the shell: the line is checked where the shell stands.
It does not see:
  - what a script file, an alias, a .bat or `-File` script holds, or text piped into a shell
  - a command behind `find -exec`, `su -c`, `ssh`, `wsl`, `flock`, `script -c`, `coproc`, `Start-Process`,
    `Invoke-Expression`, `if` or `for` of cmd, doas, taskset or git-bash, or more than three shells deep
  - a program name from a variable, a brace or glob pattern, `$"..."`, a `^` escape or a short name (GIT~1)
  - a gh command word (such as `api`, `pr` or `merge`) that comes from a variable, a command substitution, a
    brace expansion, a glob or a `$'...'` string
  - a brace expansion in the arguments of gh api that an unquoted `$((...))`, `<(...)` or `${x:- }` cuts before its
    first comma or behind an earlier `}`, such as `{$((1)),-XPUT,...}` or `{A:b},-XPUT$((0))}`
  - arguments that xargs adds, or an option with a value at the end of a bundle (`sudo -Eu x`)
  - a gh api payload that comes through a pipe or `<` from another file, or is copied from one
  - an advisory path that comes from a variable or a substitution, when the line does not spell out
    `security-advisories` and no folder of the path starts with `security-` and holds the variable
  - the folder a `cd` inside `iex` moves to, and a command behind a title of `start` plus one more word
  - the lines behind a shift outside the recognised arithmetic forms (`${y:1<<n}`, `unset a[1<<n]` and
    similar forms): it is read as a heredoc, and they pass when a later line equals the delimiter
A quoted or escaped `&&`, `;` or `|` of its own is read as an operator of Bash, not as a word for cmd.
It does not run for the PowerShell tool on Windows, and it does not know if a row is the top of a stack (a
`--row` pass is enough for it). It is a safety net for mistakes, not a security boundary. Branch protection
on GitHub is the stronger lock.
On Windows a rooted Git Bash path such as /tmp/x is read against the current drive, so the guard can read
another folder if C:\\tmp\\x exists.
"""

import functools
import itertools
import json
import os
import re
import shlex
import stat
import subprocess
import sys
import urllib.parse

PROTECTED = {"develop", "main", "master"}
SHELLS = {"sh", "bash", "zsh", "dash"}
KEYWORDS = {"if", "then", "else", "elif", "fi", "do", "done", "while", "until", "for", "in", "!", "{", "}"}
EXECUTABLE_SUFFIX = re.compile(r"\.(exe|cmd|bat|com)$")
# Programs that run the command in their arguments, in a process of their own.
LAUNCHERS = {"winpty", "busybox", "call"}
PS_OPTIONS_WITH_VALUE = (
    "executionpolicy", "windowstyle", "version", "inputformat", "outputformat", "workingdirectory",
    "configurationname", "psconsolefile", "settingsfile", "custompipename",
)
# A change of directory in the words of cmd or PowerShell. The guard does not follow any of them.
DIRECTORY_CHANGE = re.compile(
    r"(?<![\w.-])(?:cd|chdir|pushd|popd|sl|set-location|push-location|pop-location)(?![\w-])", re.IGNORECASE
)
# Wrappers that are part of the shell, in this spelling only. Any other runs its command as a program.
IN_SHELL = {"command", "builtin", "exec", "time"}
# The option of a wrapper that sets the directory of its command.
CHDIR_OPTIONS = {"env": re.compile(r"(?:-C|--chdir=?)(.*)$"), "sudo": re.compile(r"(?:-D|--chdir=?)(.*)$")}
# Wrapper commands: the options of each that take a value. The real command follows the options.
WRAPPERS = {
    "command": set(),
    "exec": {"-a"},
    "builtin": set(),
    "nohup": set(),
    "setsid": set(),
    "time": set(),
    "sudo": {"-u", "-g", "-C", "-h", "-p", "-D", "--user", "--group", "--close-from", "--host", "--prompt", "--chdir"},
    "env": {"-u", "--unset", "-C", "--chdir", "-a", "--argv0"},
    "nice": {"-n", "--adjustment"},
    "ionice": {"-c", "-n", "-p", "--class", "--classdata", "--pid"},
    "stdbuf": {"-i", "-o", "-e", "--input", "--output", "--error"},
    "timeout": {"-k", "--kill-after", "-s", "--signal"},
    "xargs": {"-n", "-I", "-P", "-L", "-d", "-E", "-s", "-a"},
}
PUNCTUATION = re.compile(r"^[();<>|&]+$")
ASSIGNMENT = re.compile(r"^[A-Za-z_][A-Za-z0-9_]*=")
HEREDOC = re.compile(r"<<-?[ \t]*\\?(['\"]?)([A-Za-z_][A-Za-z0-9_.\-]*)\1")
# The start of an array subscript or of `$[...]`: the `<<` in it is a shift.
SUBSCRIPT = re.compile(r"(?:(?<![^\s;&|()])[A-Za-z_]\w*|\$\{[#!]?[A-Za-z_]\w*|\$)\[")
PUSH_OPTIONS_WITH_VALUE = {"-o", "--push-option", "--receive-pack", "--exec"}
GIT_OPTIONS_WITH_VALUE = {"-c", "--git-dir", "--work-tree", "--namespace", "--exec-path", "--super-prefix"}
# Steps that give a branch a new tip: after one of them in the same line, no push can be checked,
# because the guard reads the gate pass before the line runs.
GIT_MOVES_TIP = {"commit", "merge", "rebase", "cherry-pick", "revert", "reset", "pull", "am"}
GH_MOVES_TIP = {("stack", "rebase"), ("stack", "add")}
# Steps that only change which branch HEAD names: after one of them, a push that relies on HEAD
# (no refspec, or the word HEAD) cannot be checked. A push of a branch by name still can.
GIT_MOVES_HEAD = {"checkout", "switch"}
GH_MOVES_HEAD = {
    ("pr", "checkout"), ("stack", "checkout"), ("stack", "up"), ("stack", "down"), ("stack", "top"),
    ("stack", "bottom"),
}
# Options of the gh commands that this guard reads (gh pr create, gh stack add and others): their value is
# text, not an option and not a command word.
GH_OPTIONS_WITH_VALUE = {
    "-R", "--repo", "-t", "--title", "-b", "--body", "-F", "--body-file", "-B", "--base", "-H", "--head",
    "-a", "--assignee", "-l", "--label", "-m", "--milestone", "--message", "-p", "--project", "-r", "--reviewer",
    "-T", "--template", "--recover", "--remote", "-c", "--comment", "--reason",
}
GH_API_OPTIONS_WITH_VALUE = {
    "-H", "--header", "-q", "--jq", "-t", "--template", "--cache", "--hostname", "-p", "--preview",
    # gh reads it in front of `api`: its value must not pass for the endpoint.
    "-R", "--repo",
    "-X", "--method", "-f", "--raw-field", "-F", "--field", "--input",
}
# The options of gh api without a value. An advisory call with any other option is blocked.
GH_API_SWITCHES = {
    "-i", "--include", "--paginate", "--silent", "--slurp", "--verbose", "--allow-escape-sequences", "--help",
}
GRAPHQL_OWNER_ONLY = re.compile(
    r"\b(mergePullRequest|closePullRequest|closeIssue|enablePullRequestAutoMerge|enqueuePullRequest"
    r"|markPullRequestReadyForReview|deleteRef)\s*\(|\bstate\s*:\s*CLOSED\b"
)
OWNER_ONLY = "This action belongs to the owner. Tell the owner that it is ready; do not try another route."
# The paths of a payload that is read from stdin.
STDIN_PATHS = ("-", "/dev/stdin", "/dev/fd/0", "/proc/self/fd/0")
ADVISORIES = "security-advisories"
ADVISORY_RULE = (
    "only the owner publishes or closes a repository security advisory. A session may read advisories (GET) and "
    "create a draft. The one way to create it: POST to repos/<owner>/<repo>/security-advisories with "
    "--input <file>, every word written out, and a JSON object in the file that an earlier command wrote and that "
    "does not set state to published or closed. Fields (-f, -F) alone are not accepted. " + OWNER_ONLY
)
UNREADABLE_ENDPOINT = (
    "the guard cannot read the endpoint of this gh api call, because it is a `$'...'` string. Write it as a plain "
    "string."
)
UNKNOWN_DIRECTORY = (
    "a variable in `cd` or `git -C`, `cd -`, a folder that is not there, or a `cd` in an `eval` text that "
    "the guard cannot read"
)
# What scan() leaves in place of `$(...)` or backticks, with a number. It has a `$`, so a path or a
# refspec that holds it counts as "cannot read".
SUBSTITUTION = "$GUARD_SUBSTITUTION_"
PLACEHOLDER = re.compile(r"\$GUARD_SUBSTITUTION_\d+")
COUNTER = iter(range(10 ** 9))
RISKY_WORDS = re.compile(
    r"\b(push|merge|close|ready|create|new|sync|submit|link|pkill|killall|closed|DELETE|security-advisories)\b"
)


# A `gh api` call can spell its path so that no risky word is in it, such as with %2D for "-". Where the
# guard cannot read a text, both words together are enough to block it. guard-git.sh has the same rule.
GH_API_WORDS = (re.compile(r"\bgh\b", re.IGNORECASE), re.compile(r"\bapi\b"))
QUOTING = re.compile(r"[\\'\"]")
# The placeholder of a `$'...'` string. It has a `$`, so it counts as a variable.
ANSI_STRING = "$GUARD_STRING"
# scan() writes these in place of a `$`, a `{` or a `}` that no quotes protect; PARAMETER is the `{` of a
# `${`. A mark is as long as its character, because shlex gets slow on long words.
DOLLAR, OPENING, CLOSING, PARAMETER = "\x01", "\x02", "\x03", "\x04"
MARKS = DOLLAR + OPENING + CLOSING + PARAMETER
MARK = str.maketrans("${}", DOLLAR + OPENING + CLOSING)
UNMARK = str.maketrans(MARKS, "${}{")
# A mark in the command itself becomes another control character: it stays a part of its word, as in Bash.
NO_MARKS = str.maketrans(MARKS, "\x06" * len(MARKS))
QUOTE_ADVISORY = (
    "a session may read advisories, but here a variable or a substitution must stand in double quotes, such as "
    '"repos/<owner>/<repo>/security-advisories/$ID".'
)


class Block(Exception):
    """The command must not run."""


class Word(str):
    """A word of a command line that remembers what Bash can still make of it."""

    splits = False  # a variable or a substitution can give several words, or none
    braces = False


def has_array_expansion(word):
    """`$@` and `${...@...` give several words even inside double quotes."""
    # Not a regular expression: `\$\{[^}]*@` starts over at each `${`, which takes quadratic time.
    return "$@" in word or any("@" in part.partition("${")[2] for part in word.split("}"))


def brace_expands(token):
    """True when Bash can make several words of a brace of this marked token. It reads the token once.

    As in Bash, `${...}` is never expanded, and a `}` that comes before any comma does not end the
    outermost brace: `{a},b}` gives `a}` and `b`.
    """
    commas = []  # for each open brace: has it a comma of its own
    parameter = 0  # the open braces of a `${...}`
    sequence = None  # None outside the innermost brace, else: has it a `..`
    previous = ""
    for char in token:
        if char in (OPENING, PARAMETER):
            if parameter or char == PARAMETER:
                parameter += 1
            else:
                commas.append(False)
                sequence = False
        elif char == CLOSING:
            if parameter:
                parameter -= 1
            elif commas:
                if commas[-1] or sequence:
                    return True
                sequence = None
                if len(commas) > 1:
                    commas.pop()
        elif commas and not parameter:
            if char == ",":
                commas[-1] = True
            elif char == previous == "." and sequence is not None:
                sequence = True
        previous = char
    return False


def cut_inside_brace(token):
    """True when a brace or `${` is still open where the token ends, and a `,` or `..` follows a brace.
    shlex also cuts a word where Bash does not, as in `{a,$((1))}`, so brace_expands() misses the end."""
    depth = 0
    for char in token:
        if char in (OPENING, PARAMETER):
            depth += 1
        elif char == CLOSING and depth:
            depth -= 1
    tail = token.partition(OPENING)[2]
    return depth > 0 and ("," in tail or ".." in tail)


def read_word(token):
    word = Word(token.translate(UNMARK))
    word.splits = DOLLAR in token or has_array_expansion(word)
    word.braces = brace_expands(token) or cut_inside_brace(token)
    return word


def is_risky(text):
    """True when a text that the guard cannot read must not run."""
    plain = QUOTING.sub("", text)
    return bool(RISKY_WORDS.search(text)) or all(word.search(plain) for word in GH_API_WORDS)


def native_path(path, platform=sys.platform):
    """The path as this Python reads it. Git Bash writes C:/x also as /c/x, which Python on Windows does
    not know. Elsewhere /c/x is a normal path."""
    drive = re.match(r"^/([A-Za-z])(/.*)?$", path) if platform == "win32" else None
    return f"{drive[1].upper()}:{drive[2] or '/'}" if drive else path


def run_text(args, cwd, timeout):
    """git and gh print UTF-8 on every system. A byte that is not UTF-8 is replaced, so it cannot crash."""
    return subprocess.run(
        args, check=False, cwd=cwd, capture_output=True, encoding="utf-8", errors="replace", timeout=timeout
    )


def git(args, cwd):
    try:
        result = run_text(["git", *args], cwd, 10)
    except (OSError, subprocess.SubprocessError):
        return 1, ""
    return result.returncode, result.stdout.strip()


def common_dir(path):
    code, out = git(["rev-parse", "--path-format=absolute", "--git-common-dir"], path)
    return os.path.realpath(out) if code == 0 and out else None


def project_dir():
    return os.environ.get("CLAUDE_PROJECT_DIR") or os.path.dirname(os.path.dirname(os.path.dirname(__file__)))


def same_repo(path):
    """True when `path` is a checkout of the repository that this guard belongs to."""
    here = common_dir(path)
    return here is not None and here == common_dir(project_dir())


def has_gate_pass(path, sha):
    return os.path.isfile(os.path.join(common_dir(path) or "", "gate-stamps", sha))


def resolve(base, path):
    """The directory after `cd path`, or None when the guard cannot know it (a variable, `cd -`)."""
    if base is None:
        return None
    path = native_path(os.path.expandvars(os.path.expanduser(path)))
    if "$" in path or "`" in path or path == "-":
        return None
    path = os.path.normpath(os.path.join(base, path))
    return path if os.path.isdir(path) else None


def heredoc_at(command, index):
    """The heredoc operator that starts at `index`, or None. `<<<` and a shift such as `1 << 2` are none."""
    if command.startswith("<<", index) and not command.startswith("<<<", index) and command[index - 1:index] != "<":
        return HEREDOC.match(command, index)
    return None


def closing_bracket(command, start):
    """The index of the bracket that closes the `(` or `[` at `start`, or the length of the command.
    Quoted text does not count."""
    opening = command[start]
    closing = {"(": ")", "[": "]"}[opening]
    depth = 0
    quote = None
    index = start
    while index < len(command):
        char = command[index]
        if char == "\\" and quote != "'":
            index += 1
        elif quote:
            quote = None if char == quote else quote
        elif char in "'\"":
            quote = char
        elif char == opening:
            depth += 1
        elif char == closing:
            depth -= 1
            if depth == 0:
                return index
        index += 1
    return len(command)


def arithmetic_end(command, index):
    """Where the arithmetic that starts at `index` ends: `((...))`, `$((...))`, `$[...]` or an array
    subscript. `index` itself when none starts there. A `<<` before that end is a shift, not a heredoc."""
    if command.startswith("((", index):
        # `((` with the tail `))` is arithmetic; `((a); (b))` is two subshells. In both cases the region
        # ends at the first inner close and the tail is read on. Without any `)` behind, the `((` never
        # closes (a bash parse error): the region runs to the end, so a shift there hides no heredoc.
        # An unmatched quote that hides the parens of balanced subshells keeps the region off as before.
        end = closing_bracket(command, index + 1)
        return end if end < len(command) or ")" not in command[index:] else index
    match = SUBSCRIPT.match(command, index)
    if not match:
        return index
    end = closing_bracket(command, match.end() - 1)
    # `name[...]` alone is an argument of a command; only an assignment makes it a subscript. A `$`
    # form counts without one, but only while its `[` closes before the end of the command: a `$[1<<n`
    # with no `]` behind is not recognized. That is harmless: an unclosed `$[` is a bash parse error,
    # and leaving the region off keeps the heredoc check alive, which refuses the body of risky words
    # that has no end line instead of trusting the whole tail.
    assigned = command.startswith(("]=", "]+="), end)
    return end if assigned or match[0].startswith("$") and end < len(command) else index


def heredoc_tag(match):
    """(delimiter, quoted) of a heredoc operator. The shell expands the body only when it is not quoted."""
    return match.group(2), bool(match.group(1)) or "\\" in match.group(0)


def skip_heredocs(command, index, tags):
    """Read the heredoc bodies that start at `index` (the line after the operators). Return (index, bodies)."""
    bodies = []
    size = len(command)
    for tag, _ in tags:
        body = []
        ended = False
        while index < size and not ended:
            end = command.find("\n", index)
            line = command[index:] if end == -1 else command[index:end]
            index = size if end == -1 else end + 1
            ended = line.strip() == tag
            if not ended:
                body.append(line)
        bodies.append("\n".join(body))
        # A misread operator or end line would drop real commands as heredoc text.
        if not ended and is_risky(bodies[-1]):
            raise Block(
                f"the heredoc `<<{tag}` has no end line, so the guard cannot tell which of the following lines "
                "Bash runs. Close it with a line that holds only the delimiter."
            )
    return index, bodies


def body_substitutions(body):
    """The commands that the shell runs while it expands an unquoted heredoc body. Quotes are plain text there."""
    found = []
    index = 0
    size = len(body)
    while index < size:
        if body[index] == "\\":
            index += 2
        elif body[index] == "`":
            end = body.find("`", index + 1)
            end = size if end == -1 else end
            found.append(body[index + 1:end])
            index = end + 1
        elif body.startswith("$(", index) and not body.startswith("$((", index):
            end = closing_paren(body, index + 1)
            found.append(body[index + 2:end])
            index = end + 1
        else:
            index += 1
    return found


def closing_paren(command, start):
    """The index of the `)` that closes the `(` at `start`. Quotes and heredoc bodies do not count."""
    depth = 0
    quote = None
    pending = []
    index = start
    size = len(command)
    arithmetic = start
    while index < size:
        char = command[index]
        if not quote and arithmetic <= index:
            arithmetic = max(arithmetic, arithmetic_end(command, index))
        if quote:
            if quote == '"' and char == "\\":
                index += 1
            elif char == quote:
                quote = None
        elif char == "\\":
            index += 1
        elif char in "'\"":
            quote = char
        elif index >= arithmetic and heredoc_at(command, index):
            match = heredoc_at(command, index)
            pending.append(heredoc_tag(match))
            index = match.end() - 1
        elif char == "\n" and pending:
            index, _ = skip_heredocs(command, index + 1, pending)
            pending = []
            continue
        elif char == "(":
            depth += 1
        elif char == ")":
            depth -= 1
            if depth == 0:
                return index
        index += 1
    return size


def scan(command):
    """Take comments, heredoc bodies and command substitutions out of a shell command line.

    Return (code, heredoc bodies, substitutions). Comments and heredoc bodies are data, and their quotes
    would break the tokenizer. The code inside `$(...)` and backticks is returned apart, as a dict from
    a numbered placeholder to the code, and the placeholder takes its place. The scan follows quotes:
    inside single quotes nothing is special. A `$'...'` string becomes one unreadable word. What Bash can
    still expand into other words is marked: DOLLAR, OPENING and CLOSING stand for an unquoted `$`, `{`
    and `}`, and PARAMETER for the `{` of an unquoted `${`.
    """
    command = command.translate(NO_MARKS)
    out = []
    bodies = []
    inner = {}
    pending = []
    quote = None
    word_start = True
    index = 0
    size = len(command)
    arithmetic = 0
    while index < size:
        char = command[index]
        if not quote and arithmetic <= index:
            arithmetic = max(arithmetic, arithmetic_end(command, index))
        if quote != "'" and (char == "`" or command.startswith("$(", index) and not command.startswith("$((", index)):
            if char == "`":
                end = command.find("`", index + 1)
                end = size if end == -1 else end
                text = command[index + 1:end]
            else:
                end = closing_paren(command, index + 1)
                text = command[index + 2:end]
            name = SUBSTITUTION + str(next(COUNTER))
            inner[name] = text
            out.append(name if quote else name.translate(MARK))
            index = end + 1
            word_start = False
            continue
        if quote:
            out.append(char)
            if quote == '"' and char == "\\" and index + 1 < size:
                out.append(command[index + 1])
                index += 1
            elif char == quote:
                quote = None
            index += 1
            continue
        if command.startswith("$'", index):
            index += 2
            start = index
            while index < size and command[index] != "'":
                index += 2 if command[index] == "\\" else 1
            text = command[start:index]
            # Kept only when it names git or gh: any other such string stays a word that nothing can resolve.
            out.append(text if re.fullmatch(r"(git|gh)(\.exe)?", text, re.IGNORECASE) else ANSI_STRING)
            index += 1
            word_start = False
            continue
        if char == "\\" and index + 1 < size:
            out.append(command[index:index + 2])
            index += 2
            word_start = False
            continue
        if char in "'\"":
            quote = char
            out.append(char)
            index += 1
            word_start = False
            continue
        if char == "#" and word_start:
            while index < size and command[index] != "\n":
                index += 1
            continue
        match = heredoc_at(command, index) if index >= arithmetic else None
        if match:
            pending.append(heredoc_tag(match))
            out.append(" ")
            index = match.end()
            word_start = True
            continue
        if char == "\n":
            out.append(char)
            index, found = skip_heredocs(command, index + 1, pending)
            for (_, quoted), body in zip(pending, found):
                for text in [] if quoted else body_substitutions(body):
                    name = SUBSTITUTION + str(next(COUNTER))
                    inner[name] = text
                    out.append(name + "\n")
            bodies += found
            pending = []
            word_start = True
            continue
        parameter = char == "{" and out and out[-1] == DOLLAR
        out.append(PARAMETER if parameter else char.translate(MARK))
        word_start = char in " \t;&|()"
        index += 1
    return "".join(out), bodies, inner


def events(code):
    """Split shell code into events: ("command", words), ("open",) and ("close",) for subshells."""
    text = code.replace("\\\n", " ").replace("\n", " ; ")
    lexer = shlex.shlex(text, posix=True, punctuation_chars=True)
    lexer.whitespace_split = True
    lexer.commenters = ""
    tokens = list(lexer)
    words = []
    index = 0
    while index < len(tokens):
        token = tokens[index]
        index += 1
        if not PUNCTUATION.match(token):
            words.append(read_word(token))
            continue
        redirects = "<" in token or ">" in token
        if redirects and "(" not in token and ")" not in token:
            # A redirection: drop the file descriptor in front of it and the target after it.
            # The target of `> >(tee log)` is a process substitution: it stays, as a subshell.
            if words and words[-1].isdigit():
                words.pop()
            if not (index < len(tokens) and PUNCTUATION.match(tokens[index]) and "(" in tokens[index]):
                index += 1
            continue
        if words:
            yield ("command", words)
        words = []
        for char in token:
            if char == "(":
                yield ("open",)
            elif char == ")":
                yield ("close",)
        if redirects and "(" not in token:
            index += 1
    if words:
        yield ("command", words)


def program_name(word):
    """The program that a word starts: C:\\Git\\cmd\\GIT.EXE is git. Windows finds a program by each of these
    spellings; on another system reading them so can only block more."""
    return EXECUTABLE_SUFFIX.sub("", re.split(r"[/\\]", word)[-1].lower())


def split_string(text, line):
    """The words of the text of `env -S`."""
    try:
        return shlex.split(text)
    except ValueError as error:
        unreadable(text, error, line)
        return []


def strip_prefix(words, line):
    """Drop variable assignments, shell keywords and wrapper commands in front of the real command.

    Return (words, apart, directory): apart is True when a wrapper runs the command as a program of its own,
    so a `cd` there does not move the shell. directory is where a wrapper option sends it, or None.
    """
    apart = False
    directory = None
    index = 0
    while index < len(words):
        word = words[index]
        name = program_name(word)
        if ASSIGNMENT.match(word) or word in KEYWORDS:
            index += 1
        elif name == "rtk":
            apart = True
            index += 2 if words[index + 1:index + 2] in (["proxy"], ["bypass"]) else 1
        elif name in WRAPPERS:
            apart = apart or word not in IN_SHELL
            with_value = WRAPPERS[name]
            index += 1
            while index < len(words) and (words[index].startswith("-") or ASSIGNMENT.match(words[index])):
                split = name == "env" and re.match(r"(?:-[iv0]*S|--split-string=?)(.*)$", words[index], re.DOTALL)
                if split:
                    # `env -S 'git push'` is the words of that text, which may start with options again.
                    value = split[1] or " ".join(words[index + 1:index + 2])
                    words = words[:index] + split_string(value, line) + words[index + (1 if split[1] else 2):]
                    continue
                chdir = name in CHDIR_OPTIONS and CHDIR_OPTIONS[name].match(words[index])
                if chdir:
                    directory = chdir[1] or " ".join(words[index + 1:index + 2])
                index += 2 if words[index] in with_value else 1
            if name == "timeout":
                index += 1
        else:
            break
    return words[index:], apart, directory


class Line:
    """The state of one command line while the guard walks through it."""

    def __init__(self, cwd, bodies, raw):
        self.cwd = cwd
        self.bodies = bodies
        self.raw = raw
        self.tip_moved = False
        self.head_moved = False
        self.gradle_pids = False
        self.new_tags = set()
        self.new_branches = set()
        self.values = {}
        self.stack_link = False
        self.subshells = []
        self.pushed = []

    def child(self, bodies=None):
        """The state for a nested piece of code: `$(...)`, `sh -c`, a heredoc fed to a shell."""
        line = Line(self.cwd, self.bodies if bodies is None else bodies, self.raw)
        line.tip_moved, line.head_moved, line.gradle_pids = self.tip_moved, self.head_moved, self.gradle_pids
        line.new_tags, line.values = self.new_tags, self.values
        line.new_branches = set(self.new_branches)
        line.stack_link = self.stack_link
        return line

    def take(self, child):
        """What a nested piece of code did counts for the rest of the line."""
        self.tip_moved = self.tip_moved or child.tip_moved
        self.head_moved = self.head_moved or child.head_moved
        self.gradle_pids = self.gradle_pids or child.gradle_pids
        self.new_branches = self.new_branches | child.new_branches
        self.stack_link = self.stack_link or child.stack_link


def check_push(args, line):
    if "--dry-run" in args or "-n" in args or "--help" in args or "-h" in args:
        return
    if line.cwd is None:
        raise Block(
            f"the guard cannot follow the directory of this push ({UNKNOWN_DIRECTORY}). "
            "Write the path out, and push in a command of its own."
        )
    cwd = line.cwd
    if not same_repo(cwd):
        return
    force = delete = everything = False
    positional = []
    index = 0
    while index < len(args):
        arg = args[index]
        if arg == "--":
            positional += args[index + 1:]
            break
        if arg in PUSH_OPTIONS_WITH_VALUE:
            index += 2
            continue
        if arg == "--repo" or arg.startswith("--repo="):
            raise Block("the guard cannot read a push with --repo. Name the remote: git push origin <branch>.")
        if arg == "--force":
            force = True
        elif arg == "--delete":
            delete = True
        elif arg in ("--all", "--mirror", "--branches"):
            everything = True
        elif arg.startswith("--"):
            pass
        elif arg.startswith("-") and len(arg) > 1:
            force = force or "f" in arg[1:]
            delete = delete or "d" in arg[1:]
        else:
            positional.append(arg)
        index += 1
    if force:
        raise Block("a plain --force push can destroy another session's commits. Use --force-with-lease.")
    if delete:
        raise Block("deleting a remote branch closes its pull request. " + OWNER_ONLY)
    if everything:
        raise Block("the guard cannot check a push of all branches. Push one branch: git push origin <branch>.")
    moved = Block(
        "this command line moves the branch or adds a commit before the push, and the guard checks the "
        "gate pass before the line runs. Run scripts/gate.sh on the final commit, then push in a command "
        "of its own."
    )
    if line.tip_moved:
        raise moved
    refspecs = positional[1:]
    if line.head_moved and (not refspecs or any("HEAD" in spec for spec in refspecs)):
        raise moved
    if not refspecs:
        if "--tags" in args:
            return
        code, branch = git(["symbolic-ref", "-q", "--short", "HEAD"], cwd)
        if code != 0 or not branch:
            raise Block("HEAD is detached. Name the branch: git push origin <commit>:refs/heads/<branch>.")
        remote = positional[0] if positional else git(["config", "--get", f"branch.{branch}.remote"], cwd)[1]
        configured = git(["config", "--get-all", f"remote.{remote or 'origin'}.push"], cwd)[1]
        if configured or git(["config", "--get", "push.default"], cwd)[1] == "matching":
            raise Block(
                "the git config (remote push refspec or push.default=matching) decides where a push without "
                "a branch name goes, and the guard cannot check that. Name it: git push origin <branch>."
            )
        code, upstream = git(["rev-parse", "--abbrev-ref", "--symbolic-full-name", "@{u}"], cwd)
        target = upstream.split("/", 1)[1] if code == 0 and "/" in upstream else branch
        check_ref(cwd, branch, target)
        return
    index = 0
    while index < len(refspecs):
        spec = refspecs[index]
        index += 1
        if spec == "tag":
            index += 1
            continue
        if "$" in spec or "`" in spec:
            raise Block("the guard cannot read a refspec with a shell variable. Write the branch name out.")
        if spec in line.new_tags:
            continue
        if spec.startswith("+"):
            raise Block("a +refspec is a forced push. Use --force-with-lease.")
        source, _, target = spec.partition(":")
        if ":" in spec and not source:
            raise Block("deleting a remote branch closes its pull request. " + OWNER_ONLY)
        target = target or source
        if target.startswith("refs/tags/"):
            continue
        if target == "HEAD":
            _, target = git(["symbolic-ref", "-q", "--short", "HEAD"], cwd)
        check_ref(cwd, source, target)


def branch_name(ref):
    for prefix in ("refs/heads/", "heads/"):
        ref = ref.removeprefix(prefix)
    return ref


def check_ref(cwd, source, target):
    target = branch_name(target)
    if target in PROTECTED:
        raise Block(f"a push to {target} belongs to the owner. Push your own branch and open a draft PR.")
    is_tag = git(["show-ref", "--verify", "-q", f"refs/tags/{source}"], cwd)[0] == 0
    is_branch = git(["show-ref", "--verify", "-q", f"refs/heads/{branch_name(source)}"], cwd)[0] == 0
    if is_tag and not is_branch:
        return
    code, sha = git(["rev-parse", "--verify", "-q", f"{source}^{{commit}}"], cwd)
    if code != 0 or not sha:
        raise Block(f"the guard cannot resolve '{source}' to a commit. Push a branch by name.")
    if not has_gate_pass(cwd, sha):
        raise Block(
            f"no gate pass is recorded for {source} ({sha[:9]}). Run scripts/gate.sh on that commit "
            "(scripts/gate.sh --row for a stack row that has a child). Then push in a command of its own."
        )


def check_stack_push(line):
    if line.cwd is None:
        raise Block(
            f"the guard cannot follow the directory of this stack push ({UNKNOWN_DIRECTORY}). "
            "Write the path out, and push in a command of its own."
        )
    if not same_repo(line.cwd):
        return
    if line.stack_link:
        raise Block(
            "'gh stack link' in this command line changes the rows that the push reads, and the new row is "
            "not gate-checked. Run the link, then push each row by its name in a command of its own."
        )
    if line.tip_moved or line.head_moved:
        raise Block(
            "this command line moves or switches a branch before the stack push. Run scripts/gate.sh on each row, "
            "then push in a command of its own."
        )
    cwd = line.cwd
    try:
        view = run_text(["gh", "stack", "view", "--json"], cwd, 30)
        rows = json.loads(view.stdout)["branches"] if view.returncode == 0 else []
        readable = bool(rows)
        # gh does not push merged and queued rows. The trunk is not a row: gh never pushes it.
        names = [row["name"] for row in rows if not row.get("isMerged") and not row.get("isQueued")]
    except (OSError, subprocess.SubprocessError, ValueError, KeyError, TypeError, AttributeError):
        names, readable = [], False
    if not readable:
        raise Block("the guard cannot read the branches of this stack. Push each row: git push origin <branch>.")
    for name in names:
        check_ref(cwd, name, name)


def check_stack_link(rows, line):
    """`gh stack link` pushes each argument that is a branch name. Only numbers and URLs of PRs may pass."""
    for row in rows:
        if re.match(r"^https?://[^$`]+/pull/\d+([/?#][^$`]*)?$", row):
            continue
        if line.cwd is None:
            raise Block(
                f"the guard cannot follow the directory of 'gh stack link' ({UNKNOWN_DIRECTORY}). "
                "Write the path out, and name the pull requests by number."
            )
        if not same_repo(line.cwd):
            return
        # gh reads a PR number first and treats the argument as a branch name only when no PR with that
        # number exists. A branch named like the number is pushed without a gate check either way, so the
        # guard refuses the number when a local branch of that name exists, or when the same line creates one.
        if row in line.new_branches:
            raise Block(
                f"this command line creates the branch '{row}' before 'gh stack link'. The argument is then "
                "pushed as that branch without a gate check. Run the link in a command of its own."
            )
        if row.isdigit() and git(["show-ref", "--verify", "-q", f"refs/heads/{row}"], line.cwd)[0] != 0:
            continue
        if "$" in row or "`" in row:
            raise Block("the guard cannot read 'gh stack link' with a shell variable. Write the PR number out.")
        raise Block(
            f"'gh stack link' pushes the branch '{row}' without a gate check. Push it with "
            "'git push origin <branch>', open its draft PR, and link the PR numbers."
        )


def named_twice(path, line):
    """True when the line mentions the file name again, so it may write the file before gh reads it."""
    return line.raw.count(os.path.basename(path)) > 1


def read_payload(value, line):
    """The content behind `@file`, `@-`, `@/dev/stdin` of a gh api field, or the value itself.

    A path that the line mentions again (usually the line writes the file first) is not there yet or
    holds old text, so the text of the command line counts too. Any other payload must be a plain file
    of at most 1000000 bytes: a bigger file, another file type or an unreadable file is blocked. A
    relative path after a `cd` that the guard cannot follow is blocked too, so the guard never reads a
    file from the wrong directory.
    """
    if not value.startswith("@"):
        return value
    path = os.path.expandvars(os.path.expanduser(value[1:]))
    if path in STDIN_PATHS:
        return "\n".join(line.bodies) or line.raw
    path = native_path(path)
    if line.cwd is None and not os.path.isabs(path):
        raise Block(
            f"the guard cannot follow the directory of this payload file ({UNKNOWN_DIRECTORY}). "
            "Write the directory and the path out."
        )
    written = named_twice(path, line)
    try:
        if not stat.S_ISREG(os.stat(os.path.join(line.cwd or "", path)).st_mode):
            raise Block(
                f"the guard reads only a plain payload file, not '{path}'. Write the payload into a plain file."
            )
        with open(os.path.join(line.cwd or "", path), encoding="utf-8", errors="replace") as handle:
            content = handle.read(1000001)
    except OSError:
        if written:
            return line.raw
        raise Block(
            f"the guard cannot read the payload file '{path}', so it cannot check it. Create the file in a "
            "command of its own first, and write its full path out, without a variable."
        )
    if len(content) > 1000000:
        raise Block(
            f"the payload file '{path}' is bigger than 1000000 bytes, so the guard cannot check it. "
            "Keep it smaller."
        )
    return content + "\n" + line.raw if written else content


def has_variable(word):
    """True when the shell fills in a part of the word: a variable or a substitution."""
    return "$" in word or "`" in word


def has_braces(word):
    return getattr(word, "braces", False)


def word_splits(word):
    return getattr(word, "splits", False)


def is_unresolved(word):
    """True when the guard cannot know which words Bash makes of this one."""
    return has_variable(word) or has_braces(word)


def split_api_options(words):
    """One word for each option and for each value: `-isXPOST` is `-i -s -X POST`, `--input=f` is
    `--input f`."""
    split = []
    rest = iter(words)
    for word in rest:
        if word.startswith("--"):
            name, equals, value = word.partition("=")
            if name in GH_API_OPTIONS_WITH_VALUE:
                split += [name, value if equals else next(rest, "")]
            else:
                split.append(word)
        elif word.startswith("-") and len(word) > 1:
            for position, letter in enumerate(word[1:], start=1):
                if letter == "=":  # the value of a yes/no option, as in -i=false
                    break
                if f"-{letter}" in GH_API_OPTIONS_WITH_VALUE:
                    attached = word[position + 1:]
                    split += [f"-{letter}", attached.removeprefix("=") if attached else next(rest, "")]
                    break
                split.append(f"-{letter}")
        else:
            split.append(word)
    return split


def path_segments(endpoint):
    """The folders of an endpoint or a full URL, without the query, in the most readable spelling."""
    path = urllib.parse.unquote(urllib.parse.urlsplit(endpoint).path)
    return [part for part in path.lower().split("/") if part]


def publishes(payload):
    """True unless the payload is a JSON object that neither publishes nor closes an advisory."""
    try:
        data = json.loads(payload)
    except ValueError:
        return True
    return not isinstance(data, dict) or str(data.get("state")).lower() in ("published", "closed")


# Cached: each `gh api` call of a line asks, and a search of the whole line each time takes quadratic time.
@functools.lru_cache(maxsize=1)
def mentions_advisories(raw):
    return ADVISORIES in raw


def may_name_advisories(positionals, line):
    """True when a path of the call is, or a variable may make it, a security advisory path."""
    if any(ADVISORIES in path_segments(word) or ANSI_STRING in word for word in positionals):
        return True
    endpoint = positionals[0] if positionals else ""
    return has_variable(endpoint) and (
        # The variable can hold the path, or the rest of a half-written folder name.
        mentions_advisories(line.raw)
        or any(part.startswith("security-") and has_variable(part) for part in path_segments(endpoint))
    )


def quoting_helps(words):
    """True when double quotes make one word of each word that can split."""
    splitting = [word for word in words if word_splits(word)]
    return bool(splitting) and not any(map(has_array_expansion, splitting))


def check_advisory(args, method, positionals, fields, input_paths, inputs, words, unknown_option, line):
    """A session reads advisories and creates drafts; everything else is blocked. `words` are the words of
    the call as Bash got them, `unknown_option` is True for an option that gh api does not have."""
    unreadable = ANSI_STRING in positionals[0] and not any(ADVISORIES in path_segments(w) for w in positionals)
    rule = UNREADABLE_ENDPOINT if unreadable else ADVISORY_RULE
    # gh takes one positional word, so a second one means that the guard misread the call.
    if unknown_option or any(map(word_splits, words)) or len(positionals) > 1:
        read = method == "GET" and not unknown_option and len(positionals) == 1
        raise Block(QUOTE_ADVISORY if read and quoting_helps(words) else rule)
    if method == "GET":
        return
    segments = path_segments(positionals[0])
    creates = (
        method == "POST"
        and len(segments) == 4
        and segments[0] == "repos"
        and segments[3] == ADVISORIES
        # GitHub can read a query parameter as a part of the body.
        and "?" not in positionals[0]
    )
    readable = (
        input_paths
        and not any(map(has_variable, args))
        and not any(path in STDIN_PATHS for path in input_paths)
    )
    sets_state = any(
        key == "state" and value.strip().strip('"').lower() in ("published", "closed")
        for key, _, value in (field.partition("=") for field in fields)
    )
    if not creates or not readable or sets_state:
        raise Block(rule)
    if any(named_twice(path, line) for path in input_paths):
        raise Block(
            "the payload file is named more than once in this command, so the guard cannot tell what gh will "
            "send. Run the POST on its own line, in a command of its own."
        )
    if any(map(publishes, inputs)):
        raise Block(ADVISORY_RULE)


def check_gh_api(args, line):
    method = None
    positionals = []
    fields = []
    input_paths = []
    inputs = []
    unknown_option = False
    start = args.index("api")
    if any(map(is_unresolved, args[:start])):
        raise Block(
            "a variable, a substitution or a brace in front of `api` can hold any option, so the guard cannot "
            "check this call. Write the options out after `api`."
        )
    if any(map(has_braces, args)):
        raise Block("Bash makes several words of a brace in this gh api call. Write them out, or quote the word.")
    words = args[:start] + args[start + 1:]
    args = ["api", *split_api_options(words)]
    index = 1
    while index < len(args):
        arg = args[index]
        value = args[index + 1] if index + 1 < len(args) else ""
        index += 2
        if arg in ("-X", "--method"):
            method = value.upper()
        elif arg in ("-f", "--raw-field"):
            fields.append(value)
        elif arg in ("-F", "--field"):
            key, _, content = value.partition("=")
            fields.append(f"{key}={read_payload(content, line)}")
        elif arg == "--input":
            # `--input -` reads stdin: a heredoc, or a pipe or here-string that only the raw text shows.
            input_paths.append(value)
            inputs.append(read_payload("@" + value, line))
        elif arg in GH_API_OPTIONS_WITH_VALUE:
            pass
        else:
            index -= 1
            if not arg.startswith("-"):
                positionals.append(arg)
            elif arg.partition("=")[0] not in GH_API_SWITCHES:
                unknown_option = True
    method = method or ("POST" if fields or inputs else "GET")
    endpoint = positionals[0] if positionals else ""
    if may_name_advisories(positionals, line):
        check_advisory(args, method, positionals, fields, input_paths, inputs, words, unknown_option, line)
        return
    path = endpoint.split("?", 1)[0]
    if "graphql" in path:
        queries = [field.partition("=")[2] for field in fields if field.startswith("query=")] + inputs
        for query in queries:
            for name, text in line.values.items():
                query = query.replace(name, text)
            if SUBSTITUTION in query:
                raise Block("the guard cannot read a GraphQL query from a shell substitution. Use -F query=@<file>.")
            if GRAPHQL_OWNER_ONLY.search(query):
                raise Block("this GraphQL call merges, closes or marks a pull request ready. " + OWNER_ONLY)
        return
    if method == "GET":
        return
    if re.search(r"/pulls/[^/]+/merge(-async)?$|/merge-queue|/merges$", path):
        raise Block("this API call merges. " + OWNER_ONLY)
    closes = any(field.partition("=")[::2] in (("state", "closed"), ("state", '"closed"')) for field in fields)
    if closes or any(re.search(r'"state"\s*:\s*"closed"', body) for body in inputs):
        raise Block("this API call closes an issue or a pull request. " + OWNER_ONLY)
    ref = re.search(r"/git/refs/heads/(.+)$", path)
    if ref and method == "DELETE":
        raise Block("deleting a remote branch closes its pull request. " + OWNER_ONLY)
    if ref and ref.group(1) in PROTECTED:
        raise Block(f"this API call moves {ref.group(1)}. " + OWNER_ONLY)


def switched_on(flags, name):
    """True when a yes/no option is on: --open or --open=true, but not --open=false. The last one wins."""
    values = [flag for flag in flags if flag == name or flag.startswith(name + "=")]
    return bool(values) and values[-1].partition("=")[2] not in ("false", "False", "FALSE", "f", "F", "0")


def is_api_call(args):
    """`gh api`, also with options in front of `api`: gh accepts `gh -X PATCH api <path>`."""
    if "api" not in args:
        return False
    before = args[:args.index("api")]
    # Each word in front is an option or the value of one. A variable can be an option too.
    return all(
        word.startswith("-") or previous.startswith("-") or is_unresolved(word) or is_unresolved(previous)
        for previous, word in zip(["", *before], before)
    )


def check_gh(args, line):
    words = []
    flags = []
    index = 0
    while index < len(args):
        # `-d=false` is the short form of --draft=false.
        arg = re.sub(r"^-d(?==|$)", "--draft", args[index])
        index += 1
        if arg in GH_OPTIONS_WITH_VALUE:
            index += 1
        elif arg.startswith("--"):
            flags.append(arg)
        elif arg.startswith("-") and len(arg) > 1:
            # A cluster such as -dt: the first letter that takes a value ends it. The value is the rest
            # of the word, or the next word. `-d` in a cluster counts as a --draft at its place, so the
            # last of `--draft` and `--draft=false` wins.
            for position, letter in enumerate(arg[1:], start=1):
                if f"-{letter}" in GH_OPTIONS_WITH_VALUE:
                    index += position == len(arg) - 1
                    break
                flags.append("--draft" if letter == "d" else f"-{letter}")
        else:
            words.append(arg)
    # Not for gh api: it has no -h, and the letters of an attached field such as -fhtml=1 look like one.
    if ("--help" in flags or "-h" in flags) and not is_api_call(args):
        return
    action = tuple(words[:2])
    line.tip_moved = line.tip_moved or action in GH_MOVES_TIP
    line.head_moved = line.head_moved or action in GH_MOVES_HEAD
    if action in (("pr", "merge"), ("pr", "close"), ("issue", "close"), ("stack", "merge")):
        raise Block(f"'gh {' '.join(action)}' is owner-only. " + OWNER_ONLY)
    if action == ("pr", "ready") and "--undo" not in flags:
        raise Block("marking a pull request ready is owner-only. Pull requests stay drafts until the owner decides.")
    if action in (("pr", "create"), ("pr", "new")) and not switched_on(flags, "--draft"):
        raise Block("every pull request starts as a draft. Add --draft.")
    if action == ("stack", "sync"):
        raise Block(
            "'gh stack sync' rebases and pushes in one step, so no row can pass the gate first. "
            "Use 'gh stack rebase', run scripts/gate.sh on each row, then push each row by its name: "
            "'git push --force-with-lease=<branch>:<old sha> origin <branch>'."
        )
    if action in (("stack", "submit"), ("stack", "link")) and switched_on(flags, "--open"):
        raise Block("'--open' marks the pull requests ready. Pull requests stay drafts until the owner decides.")
    if action in (("stack", "push"), ("stack", "submit")):
        check_stack_push(line)
    if action == ("stack", "link"):
        line.stack_link = True
        check_stack_link(words[2:], line)
    if is_api_call(args):
        check_gh_api(args, line)


def check_git(args, line):
    index = 0
    cwd = line.cwd
    while index < len(args):
        arg = args[index]
        if arg == "-C" and index + 1 < len(args):
            cwd = resolve(cwd, args[index + 1])
            index += 2
        elif arg in GIT_OPTIONS_WITH_VALUE:
            index += 2
        elif arg.startswith("-"):
            index += 1
        else:
            break
    if index >= len(args):
        return
    here = cwd is None or same_repo(cwd)
    if args[index] in GIT_MOVES_TIP:
        line.tip_moved = line.tip_moved or here
    elif args[index] in GIT_MOVES_HEAD:
        line.head_moved = line.head_moved or here
        # A branch that this checkout or switch creates in the same line: a following `gh stack link`
        # pushes its number as that branch. Switch/checkout -b/-B/-c/-C, their long --create,
        # --force-create and --orphan forms, and the attached -cname/long=value spellings.
        pending = False
        for arg in args[index + 1:]:
            if pending:
                line.new_branches.add(arg)
                pending = False
            elif arg in ("-b", "-B", "-c", "-C", "--orphan", "--create", "--force-create"):
                pending = True
            elif arg.startswith(("--create=", "--force-create=", "--orphan=")):
                line.new_branches.add(arg.partition("=")[2])
            elif arg.startswith("-") and len(arg) > 2 and arg[1] in "bBcC":
                line.new_branches.add(arg[2:])
    elif args[index] == "branch":
        # `git branch <name> [start]` creates; -m/-M/-c/-C move or copy and name the new branch last.
        rest = args[index + 1:]
        if not any(arg in ("-d", "-D", "--delete") for arg in rest):
            plain = [arg for arg in rest if not arg.startswith("-")]
            if plain:
                creates_last = any(arg in ("-m", "-M", "-c", "-C", "--move", "--copy", "-e", "--edit") for arg in rest)
                line.new_branches.add(plain[-1] if creates_last else plain[0])
    elif args[index] == "tag":
        line.new_tags.update(arg for arg in args[index + 1:] if not arg.startswith("-"))
    elif args[index] == "push":
        saved = line.cwd
        line.cwd = cwd
        try:
            check_push(args[index + 1:], line)
        finally:
            line.cwd = saved


def check_command(command, line, depth=0):
    code, bodies, inner = scan(command)
    line.bodies = line.bodies + bodies
    for name, text in inner.items():
        # `$(cat <<'EOF' ... EOF)` is a way to write a long string: its value is the heredoc body.
        plain, found, _ = scan(text)
        if plain.split() == ["cat"] and len(found) == 1:
            line.values[name] = found[0]
    for event in events(code):
        if event[0] == "open":
            line.subshells.append(line.cwd)
            continue
        if event[0] == "close":
            if line.subshells:
                line.cwd = line.subshells.pop()
            continue
        if depth < 3:
            # A substitution runs where its command stands: after the `cd` steps in front of it.
            for word in event[1]:
                for name in PLACEHOLDER.findall(word):
                    if name in inner and name not in line.values:
                        nested = line.child()
                        check_command(inner[name], nested, depth + 1)
                        line.take(nested)
        check_words(event[1], line, bodies, depth)


def refuse_if_risky(text, error):
    """For a text that the guard cannot read, inside a line that it can: the rest of the line is checked."""
    if is_risky(text):
        raise Block(
            f"the guard could not read a part of this command ({error}). Run the git or gh step as a simple "
            "command of its own."
        ) from error


def unreadable(text, error, line):
    """A text that the guard cannot split into commands: block it when a word is risky, else count each
    word that moves a branch as a step that ran."""
    refuse_if_risky(text, error)
    words = re.findall(r"[\w-]+", text)
    pairs = set(itertools.pairwise(words))  # the gh steps are two words, such as `stack add`
    # `git-commit` runs the step of `commit`: check_program strips the prefix of a readable `git-`
    # program, so the count reads the stripped words too. The gh pairs keep their own words.
    stripped = [word.removeprefix("git-") for word in words]
    line.tip_moved = line.tip_moved or bool(GIT_MOVES_TIP.intersection(stripped) or pairs & GH_MOVES_TIP)
    line.head_moved = line.head_moved or bool(GIT_MOVES_HEAD.intersection(stripped) or pairs & GH_MOVES_HEAD)


def check_inner(text, line, depth):
    """The command line that a shell of its own runs: `sh -c`, eval, cmd, PowerShell.
    False when the guard cannot read it."""
    try:
        check_command(text, line, depth)
    except ValueError as error:
        unreadable(text, error, line)
        return False
    return True


def check_words(words, line, bodies, depth):
    """One simple command. `bodies` are the heredocs of its code, which a shell can read as its script."""
    words, apart, directory = strip_prefix(words, line)
    if not words:
        return
    if not apart:
        check_program(words, line, bodies, depth)
        return
    nested = line.child()
    if directory is not None:
        target = resolve(nested.cwd, directory)
        # A folder of another repository does not replace that of the shell: the guard would check less.
        if target is None or same_repo(target):
            nested.cwd = target
    check_program(words, nested, bodies, depth)
    line.take(nested)


def check_program(words, line, bodies, depth):
    # cd, pushd, popd and eval are built into the shell: only these spellings change what it does.
    builtin = os.path.basename(words[0])
    name = program_name(words[0])
    args = words[1:]
    if builtin == "cd":
        target = [arg for arg in args if arg != "--"]
        line.cwd = resolve(line.cwd, target[0]) if target else os.path.expanduser("~")
    elif builtin == "pushd" and args:
        line.pushed.append(line.cwd)
        line.cwd = resolve(line.cwd, args[0])
    elif builtin == "popd":
        line.cwd = line.pushed.pop() if line.pushed else None
    elif name == "git":
        check_git(args, line)
    elif name.startswith("git-"):
        check_git([name.removeprefix("git-"), *args], line)
    elif name == "gh":
        check_gh(args, line)
    elif name in ("pgrep", "pidof", "grep") and any("gradle" in arg.lower() for arg in args):
        line.gradle_pids = True
    elif name in ("pkill", "killall") and any("gradle" in arg.lower() for arg in args) or (
        name == "kill" and line.gradle_pids
    ):
        raise Block(
            "killing Gradle by pattern can stop a run of the owner or of another session. "
            "Stop your own run by its process id."
        )
    elif name in SHELLS and depth < 3:
        flags = [i for i, arg in enumerate(args[:-1]) if arg.startswith("-") and arg[1:2] != "-" and "c" in arg]
        scripts = [args[flags[0] + 1]] if flags else []
        if not flags and not [arg for arg in args if not arg.startswith("-")]:
            scripts = bodies
        for script in scripts:
            nested = line.child(bodies=[])
            check_inner(script, nested, depth + 1)
            line.take(nested)
    elif builtin == "eval" and depth < 3:
        # eval runs in this shell: a cd inside moves the directory that the rest of the line is checked in.
        nested = line.child()
        text = " ".join(args)
        readable = check_inner(text, nested, depth + 1)
        line.take(nested)
        # A `cd` in a text that the guard cannot read is not followed.
        line.cwd = nested.cwd if readable or not DIRECTORY_CHANGE.search(text) else None
    elif name == "iex" and depth < 3:
        # At the Bash level there is no iex program, so its cd is not followed (see the Limits).
        nested = line.child()
        check_inner(" ".join(args), nested, depth + 1)
        line.take(nested)
    elif name in LAUNCHERS:
        while args and args[0].startswith("-"):
            args = args[1:]
        nested = line.child()
        check_words(args, nested, bodies, depth)
        line.take(nested)
    elif name == "start" and depth < 3:
        check_start(args, line, bodies, depth)
    elif name == "cmd" and depth < 3:
        check_cmd(args, line, bodies, depth)
    elif name in ("powershell", "pwsh") and depth < 3:
        check_powershell(args, line, bodies, depth)


def windows_text(text):
    """A command line of cmd or PowerShell in the form that the guard reads: a backslash separates folders,
    cmd hides the echo with `@`, and a PowerShell block is in braces and can assign the output."""
    text = re.sub(r"\\(?![\"'])", "/", text)
    text = re.sub(r"[{}]", " ; ", text)
    text = re.sub(r"\$[\w:]+\s*=", "", text)
    return re.sub(r"(^|[&|;(]\s*)@", r"\1", text)


def check_foreign(words, nested, depth):
    """The command that cmd or PowerShell got: one quoted text, or words that they join to a line."""
    text = " ".join(words)
    # A first "word" such as 'git push' is a text too. A path to a program may hold spaces.
    one_text = len(words) == 1 or " " in program_name(words[0])
    if not one_text:
        check_words([words[0].lstrip("@"), *words[1:]], nested, nested.bodies, depth + 1)
        return
    nested.bodies = []
    moves = DIRECTORY_CHANGE.search(text)
    text = windows_text(text)
    if moves:
        nested.cwd = None
        text = DIRECTORY_CHANGE.sub("elsewhere", text)
    check_inner(text, nested, depth + 1)
    # `cmd /c "..."` can drop the outer pair of quotes, so the line without them is read too.
    if len(text) > 1 and text[0] == text[-1] == '"':
        check_inner(text[1:-1], nested, depth + 1)


def check_start(args, line, bodies, depth):
    """`start ["title"] [/switch ...] command`, in cmd and in Git Bash."""
    nested = line.child()
    index = 0
    while index < len(args) and re.match(r"$|//?[A-Za-z]+$|//?[Dd].", args[index]):
        # /D sets the directory, as the next word or attached.
        folder = re.match(r"//?[Dd](.*)$", args[index])
        if folder:
            target = resolve(nested.cwd, folder[1] or " ".join(args[index + 1:index + 2]))
            # A folder of another repository does not replace that of the shell: the guard would check less.
            if target is None or same_repo(target):
                nested.cwd = target
        index += 2 if folder and not folder[1] else 1
    # The first word can be the title of the new window, so the words after it are read as a command too.
    for start in (index, index + 1):
        check_words(args[start:], nested, bodies, depth + 1)
    line.take(nested)


def check_cmd(args, line, bodies, depth):
    """`cmd /c command`; Git Bash writes //c. Without /c, or a bare /k, cmd reads its commands from stdin."""
    words = None
    for index, arg in enumerate(args):
        # Switches can be written as one word: /d/c.
        switch = re.match(r"(?://?[a-z])*?//?[ck](.*)$", arg, re.IGNORECASE | re.DOTALL)
        if switch:
            words = ([switch[1]] if switch[1] else []) + args[index + 1:]
            break
    if words:
        nested = line.child()
        check_foreign(words, nested, depth)
        line.take(nested)
        return
    nested = line.child()
    for text in bodies:
        check_foreign([text], nested, depth)
    line.take(nested)


def check_powershell(args, line, bodies, depth):
    """`powershell -Command command`, also with a shorter switch, a colon form, or with the command as the
    first word. PowerShell 5.1 rejects a colon switch and runs the words after it as script text, so a
    colon form of -File is read like -Command."""
    nested = line.child()
    index = 0
    attached_command = None
    while index < len(args):
        switch = re.match(r"(?:--?|//?)([A-Za-z]+)(?::(.*))?$", args[index], re.DOTALL)
        if not switch:
            break
        flag = switch[1].lower()
        attached = switch.group(2)
        if flag == "ec" or "encodedcommand".startswith(flag):
            raise Block("the guard cannot read a PowerShell -EncodedCommand. Write the command out with -Command.")
        index += 1
        if "command".startswith(flag) or attached is not None and "file".startswith(flag):
            if attached:
                attached_command = attached
            break
        if "file".startswith(flag):
            return
        if flag in ("ep", "wd") or any(option.startswith(flag) for option in PS_OPTIONS_WITH_VALUE):
            # -w alone is -WindowStyle.
            folder = attached if attached is not None else args[index] if index < len(args) else None
            if (flag == "wd" or flag.startswith("wo")) and folder is not None:
                target = resolve(nested.cwd, folder)
                # A folder of another repository does not replace that of the shell: the guard would check less.
                if target is None or same_repo(target):
                    nested.cwd = target
            if attached is None:
                index += 1
    words = args[index:] if attached_command is None else [attached_command, *args[index:]]
    if words in ([], ["-"]):
        for text in bodies:
            check_foreign([text], nested, depth)
    else:
        check_foreign(words, nested, depth)
    line.take(nested)


def read_call(raw):
    """(command, cwd) of the tool call. ValueError or TypeError when it does not have the shape of a Bash call."""
    call = json.loads(raw)
    if not isinstance(call, dict):
        raise TypeError("the call is no JSON object")
    tool_input = call.get("tool_input", {})
    if not isinstance(tool_input, dict):
        raise TypeError("tool_input is no JSON object")
    command = tool_input.get("command", "")
    if not isinstance(command, str):
        raise TypeError("the command is no text")
    return command, call.get("cwd")


def call_directory(cwd):
    """The directory of the call. None (unknown, so no push passes) when the call names one that is no
    folder: another folder in its place would have the guard check another checkout."""
    if cwd is None or cwd == "":
        return os.getcwd()
    path = native_path(cwd) if isinstance(cwd, str) else ""
    return path if os.path.isdir(path) else None


def main():
    # Claude Code writes and reads UTF-8; Python on Windows would take cp1252.
    sys.stdin.reconfigure(encoding="utf-8", errors="replace")
    sys.stderr.reconfigure(encoding="utf-8", errors="backslashreplace")
    raw = ""
    command = None
    try:
        raw = sys.stdin.read()
        command, cwd = read_call(raw)
        check_command(command, Line(call_directory(cwd), [], command))
    except Block as block:
        print(f"Blocked by .claude/hooks/guard-git.sh: {block}", file=sys.stderr)
        return 2
    except Exception as error:  # noqa: BLE001 - a broken guard must not let a risky command through
        # Without a command, look at the call as it came. A JSON line break would else glue to the next word.
        if is_risky(re.sub(r"\\[nrt]", " ", raw) if command is None else command):
            print(
                f"Blocked by .claude/hooks/guard-git.sh: the guard could not read this command ({error}). "
                "Run the git or gh step as a simple command of its own.",
                file=sys.stderr,
            )
            return 2
    return 0


if __name__ == "__main__":
    sys.exit(main())
