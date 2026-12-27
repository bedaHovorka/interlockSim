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
  - a PR that is not a draft (gh pr create without --draft, gh pr ready, gh stack submit --open)
  - pkill or killall on Gradle by pattern

Limits: the guard reads the command text. It follows `cd`, `git -C`, `rtk`, `sh -c`, `$(...)`, subshells
and `gh -R`, and it blocks a push whose directory or refspec it cannot read. It does not see a push inside
a script file or an alias, and it does not know if a row is the top of a stack (a `--row` pass is enough
for it). It is a safety net for mistakes, not a security boundary. Branch protection on GitHub is the
stronger lock.
"""

import json
import os
import re
import shlex
import subprocess
import sys

PROTECTED = {"develop", "main", "master"}
SHELLS = {"sh", "bash", "zsh", "dash"}
KEYWORDS = {"if", "then", "else", "elif", "fi", "do", "done", "while", "until", "for", "in", "!", "{", "}"}
# Wrapper commands: the options of each that take a value. The real command follows the options.
WRAPPERS = {
    "command": set(),
    "exec": {"-a"},
    "builtin": set(),
    "nohup": set(),
    "setsid": set(),
    "time": set(),
    "sudo": {"-u", "-g", "-C", "-h", "-p"},
    "env": {"-u", "--unset", "-C", "--chdir"},
    "nice": {"-n"},
    "ionice": {"-c", "-n", "-p"},
    "stdbuf": {"-i", "-o", "-e"},
    "timeout": {"-k", "--kill-after", "-s", "--signal"},
    "xargs": {"-n", "-I", "-P", "-L", "-d", "-E", "-s", "-a"},
}
PUNCTUATION = re.compile(r"^[();<>|&]+$")
ASSIGNMENT = re.compile(r"^[A-Za-z_][A-Za-z0-9_]*=")
HEREDOC = re.compile(r"<<-?[ \t]*(['\"]?)([A-Za-z0-9_.\-]+)\1")
PUSH_OPTIONS_WITH_VALUE = {"-o", "--push-option", "--receive-pack", "--exec"}
GIT_OPTIONS_WITH_VALUE = {"-c", "--git-dir", "--work-tree", "--namespace", "--exec-path", "--super-prefix"}
# git and gh steps that move HEAD or a branch: a push after one of them in the same line is not checked.
GIT_MOVES = {"commit", "merge", "rebase", "cherry-pick", "revert", "reset", "checkout", "switch", "pull", "am"}
GH_MOVES = {
    ("pr", "checkout"), ("stack", "rebase"), ("stack", "checkout"),
    ("stack", "up"), ("stack", "down"), ("stack", "top"), ("stack", "bottom"),
}
GH_API_OPTIONS_WITH_VALUE = {
    "-H", "--header", "-q", "--jq", "-t", "--template", "--cache", "--hostname", "-p", "--preview",
}
GRAPHQL_OWNER_ONLY = re.compile(
    r"\b(mergePullRequest|closePullRequest|closeIssue|enablePullRequestAutoMerge|enqueuePullRequest"
    r"|markPullRequestReadyForReview|deleteRef)\s*\(|\bstate\s*:\s*CLOSED\b"
)
OWNER_ONLY = "This action belongs to the owner. Tell the owner that it is ready; do not try another route."
# What scan() leaves in place of `$(...)` or backticks. It has a `$`, so a path or a refspec that
# holds it counts as "cannot read".
SUBSTITUTION = "$GUARD_SUBSTITUTION"
RISKY_WORDS = re.compile(r"\b(push|merge|close|ready|create|new|sync|submit|pkill|killall)\b")


class Block(Exception):
    """The command must not run."""


def git(args, cwd):
    try:
        result = subprocess.run(["git", *args], cwd=cwd, capture_output=True, text=True, timeout=10)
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
    path = os.path.expandvars(os.path.expanduser(path))
    if "$" in path or "`" in path or path == "-":
        return None
    return os.path.normpath(os.path.join(base, path))


def scan(command):
    """Take comments, heredoc bodies and command substitutions out of a shell command line.

    Return (code, heredoc bodies, substitutions). Comments and heredoc bodies are data, and their quotes
    would break the tokenizer. The code inside `$(...)` and backticks is returned apart, and a placeholder
    takes its place. The scan follows quotes: inside single quotes nothing is special.
    """
    out = []
    bodies = []
    inner = []
    pending = []
    quote = None
    word_start = True
    index = 0
    size = len(command)
    while index < size:
        char = command[index]
        if quote != "'" and (char == "`" or command.startswith("$(", index) and not command.startswith("$((", index)):
            if char == "`":
                end = command.find("`", index + 1)
                end = size if end == -1 else end
                inner.append(command[index + 1:end])
            else:
                depth = 0
                end = index + 1
                while end < size:
                    depth += command[end] == "("
                    depth -= command[end] == ")"
                    if depth == 0:
                        break
                    end += 1
                inner.append(command[index + 2:end])
            out.append(SUBSTITUTION)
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
        if command.startswith("<<", index) and not command.startswith("<<<", index) and command[index - 1:index] != "<":
            match = HEREDOC.match(command, index)
            if match:
                pending.append(match.group(2))
                out.append(" ")
                index = match.end()
                word_start = True
                continue
        if char == "\n":
            out.append(char)
            index += 1
            for tag in pending:
                body = []
                while index < size:
                    end = command.find("\n", index)
                    line = command[index:] if end == -1 else command[index:end]
                    index = size if end == -1 else end + 1
                    if line.strip() == tag:
                        break
                    body.append(line)
                bodies.append("\n".join(body))
            pending = []
            word_start = True
            continue
        out.append(char)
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
            words.append(token)
        elif ("<" in token or ">" in token) and "(" not in token:
            # A redirection: drop the file descriptor in front of it and the target after it.
            if words and words[-1].isdigit():
                words.pop()
            index += 1
        else:
            if words:
                yield ("command", words)
            words = []
            for char in token:
                if char == "(":
                    yield ("open",)
                elif char == ")":
                    yield ("close",)
    if words:
        yield ("command", words)


def strip_prefix(words):
    """Drop variable assignments, shell keywords and wrapper commands in front of the real command."""
    index = 0
    while index < len(words):
        word = words[index]
        name = os.path.basename(word)
        if ASSIGNMENT.match(word) or word in KEYWORDS:
            index += 1
        elif name == "rtk":
            index += 2 if words[index + 1:index + 2] in (["proxy"], ["bypass"]) else 1
        elif name in WRAPPERS:
            with_value = WRAPPERS[name]
            index += 1
            while index < len(words) and (words[index].startswith("-") or ASSIGNMENT.match(words[index])):
                index += 2 if words[index] in with_value else 1
            if name == "timeout":
                index += 1
        else:
            break
    return words[index:]


class Line:
    """The state of one command line while the guard walks through it."""

    def __init__(self, cwd, bodies, raw, moved=False):
        self.cwd = cwd
        self.bodies = bodies
        self.raw = raw
        self.moved = moved
        self.subshells = []
        self.pushed = []


def check_push(args, line):
    if "--dry-run" in args or "-n" in args:
        return
    if line.cwd is None:
        raise Block(
            "the guard cannot follow the directory of this push (a variable in `cd` or `git -C`, or `cd -`). "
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
    if line.moved:
        raise Block(
            "this command line moves the branch or adds a commit before the push, and the guard checks the "
            "gate pass before the line runs. Run scripts/gate.sh on the final commit, then push in a command "
            "of its own."
        )
    refspecs = positional[1:]
    if not refspecs:
        if "--tags" in args:
            return
        code, branch = git(["symbolic-ref", "-q", "--short", "HEAD"], cwd)
        if code != 0 or not branch:
            raise Block("HEAD is detached. Name the branch: git push origin <commit>:refs/heads/<branch>.")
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
    if line.cwd is None or not same_repo(line.cwd):
        return
    if line.moved:
        raise Block(
            "this command line moves a branch before the stack push. Run scripts/gate.sh on each row, "
            "then push in a command of its own."
        )
    cwd = line.cwd
    try:
        view = subprocess.run(["gh", "stack", "view", "--json"], cwd=cwd, capture_output=True, text=True, timeout=30)
        data = json.loads(view.stdout) if view.returncode == 0 else None
    except (OSError, subprocess.SubprocessError, ValueError):
        data = None
    _, heads = git(["for-each-ref", "--format=%(refname:short)", "refs/heads"], cwd)
    local = set(heads.split("\n")) - PROTECTED
    names = set()

    def walk(node):
        if isinstance(node, dict):
            for value in node.values():
                walk(value)
        elif isinstance(node, list):
            for value in node:
                walk(value)
        elif isinstance(node, str) and node in local:
            names.add(node)

    walk(data)
    if not names:
        raise Block("the guard cannot read the branches of this stack. Push each row: git push origin <branch>.")
    for name in sorted(names):
        check_ref(cwd, name, name)


def read_payload(value, line):
    """The content behind `@file` or `@-` of a gh api field, or the value itself."""
    if not value.startswith("@"):
        return value
    path = value[1:]
    if path == "-":
        return "\n".join(line.bodies)
    try:
        with open(resolve(line.cwd or project_dir(), path) or path, encoding="utf-8", errors="replace") as handle:
            return handle.read()
    except OSError:
        return ""


def check_gh_api(args, line):
    method = None
    endpoint = ""
    fields = []
    inputs = []
    index = args.index("api") + 1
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
            inputs.append(read_payload("@" + value, line))
        elif arg in GH_API_OPTIONS_WITH_VALUE:
            pass
        else:
            index -= 1
            if arg.startswith("--method="):
                method = arg.split("=", 1)[1].upper()
            elif arg.startswith("-X") and len(arg) > 2:
                method = arg[2:].upper()
            elif not arg.startswith("-") and not endpoint:
                endpoint = arg
    method = method or ("POST" if fields or inputs else "GET")
    path = endpoint.split("?", 1)[0]
    if "graphql" in path:
        queries = [field.partition("=")[2] for field in fields if field.startswith("query=")] + inputs
        for query in queries:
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


def check_gh(args, line):
    words = []
    flags = []
    index = 0
    while index < len(args):
        arg = args[index]
        if arg in ("-R", "--repo"):
            index += 2
            continue
        (flags if arg.startswith("-") else words).append(arg)
        index += 1
    if "--help" in flags or "-h" in flags:
        return
    action = tuple(words[:2])
    if action in GH_MOVES:
        line.moved = True
    if action in (("pr", "merge"), ("pr", "close"), ("issue", "close"), ("stack", "merge")):
        raise Block(f"'gh {' '.join(action)}' is owner-only. " + OWNER_ONLY)
    if action == ("pr", "ready") and "--undo" not in flags:
        raise Block("marking a pull request ready is owner-only. Pull requests stay drafts until the owner decides.")
    if action in (("pr", "create"), ("pr", "new")):
        long_draft = any(flag == "--draft" or flag.startswith("--draft=") and flag != "--draft=false" for flag in flags)
        short_draft = any(not flag.startswith("--") and "d" in flag for flag in flags)
        if not long_draft and not short_draft:
            raise Block("every pull request starts as a draft. Add --draft.")
    if action == ("stack", "sync"):
        raise Block(
            "'gh stack sync' rebases and pushes in one step, so no row can pass the gate first. "
            "Use 'gh stack rebase', run scripts/gate.sh on each row, then 'gh stack push'."
        )
    if action == ("stack", "submit") and "--open" in flags:
        raise Block("'--open' marks the pull requests ready. Pull requests stay drafts until the owner decides.")
    if action in (("stack", "push"), ("stack", "submit")):
        check_stack_push(line)
    if action[:1] == ("api",):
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
    if args[index] in GIT_MOVES:
        line.moved = True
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
    if depth < 3:
        for text in inner:
            check_command(text, Line(line.cwd, line.bodies, line.raw, line.moved), depth + 1)
    for event in events(code):
        if event[0] == "open":
            line.subshells.append(line.cwd)
            continue
        if event[0] == "close":
            if line.subshells:
                line.cwd = line.subshells.pop()
            continue
        words = strip_prefix(event[1])
        if not words:
            continue
        name = os.path.basename(words[0])
        args = words[1:]
        if name == "cd":
            target = [arg for arg in args if arg != "--"]
            line.cwd = resolve(line.cwd, target[0]) if target else os.path.expanduser("~")
        elif name == "pushd" and args:
            line.pushed.append(line.cwd)
            line.cwd = resolve(line.cwd, args[0])
        elif name == "popd":
            line.cwd = line.pushed.pop() if line.pushed else None
        elif name == "git":
            check_git(args, line)
        elif name == "gh":
            check_gh(args, line)
        elif name in ("pkill", "killall") and any("gradle" in arg.lower() for arg in args):
            raise Block(
                "killing Gradle by pattern can stop a run of the owner or of another session. "
                "Stop your own run by its process id."
            )
        elif name in ("pgrep", "pidof") and "kill" in line.raw and any("gradle" in arg.lower() for arg in args):
            raise Block(
                "killing every Gradle process that a pattern finds can stop a run of the owner or of another "
                "session. Stop your own run by its process id."
            )
        elif name in SHELLS and depth < 3:
            flags = [i for i, arg in enumerate(args[:-1]) if arg.startswith("-") and arg[1:2] != "-" and "c" in arg]
            if flags:
                check_command(args[flags[0] + 1], Line(line.cwd, [], line.raw, line.moved), depth + 1)
            elif not [arg for arg in args if not arg.startswith("-")]:
                for body in bodies:
                    check_command(body, Line(line.cwd, [], line.raw, line.moved), depth + 1)
        elif name == "eval" and depth < 3:
            check_command(" ".join(args), Line(line.cwd, line.bodies, line.raw, line.moved), depth + 1)


def main():
    try:
        call = json.load(sys.stdin)
    except ValueError:
        return 0
    command = (call.get("tool_input") or {}).get("command") or ""
    cwd = call.get("cwd") or os.getcwd()
    if not os.path.isdir(cwd):
        cwd = project_dir()
    try:
        check_command(command, Line(cwd, [], command))
    except Block as block:
        print(f"Blocked by .claude/hooks/guard-git.sh: {block}", file=sys.stderr)
        return 2
    except Exception as error:  # noqa: BLE001 - a broken guard must not let a risky command through
        if RISKY_WORDS.search(command):
            print(
                f"Blocked by .claude/hooks/guard-git.sh: the guard could not read this command ({error}). "
                "Run the git or gh step as a simple command of its own.",
                file=sys.stderr,
            )
            return 2
    return 0


if __name__ == "__main__":
    sys.exit(main())
