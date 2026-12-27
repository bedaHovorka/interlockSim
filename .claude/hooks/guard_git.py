#!/usr/bin/env python3
"""PreToolUse guard for Bash calls of Claude Code sessions in interlockSim.

It reads the tool call as JSON on stdin and exits with 2 (the only code that blocks a tool call) when the
command would do one of the owner-only or unsafe actions below. The reason goes to stderr, where the
session reads it.

Blocked:
  - a push of a commit that has no recorded gate pass (scripts/gate.sh writes the pass)
  - a push to develop or main, a plain --force, a +refspec, a delete of a remote branch
  - merge and close by any route (gh pr merge, gh pr close, gh issue close, gh stack merge, gh api)
  - a PR that is not a draft (gh pr create without --draft, gh pr ready, gh stack submit --open)
  - pkill or killall on Gradle by pattern

Limits: the guard reads the command text. It follows `cd`, `git -C`, `rtk`, `sh -c` and `gh -R`, but it
does not see a push inside a script file, an alias or a variable. It is a safety net for mistakes, not a
security boundary. Branch protection on GitHub is the stronger lock.
"""

import json
import os
import re
import shlex
import subprocess
import sys

PROTECTED = {"develop", "main", "master"}
SHELLS = {"sh", "bash", "zsh", "dash"}
KEYWORDS = {"if", "then", "else", "elif", "do", "while", "until", "!", "{", "}", "time"}
WRAPPERS = {"command", "exec", "builtin", "nohup", "sudo", "env"}
KNOWN = {"git", "gh", "pkill", "killall"} | SHELLS
SEPARATOR = re.compile(r"^[();<>|&]+$")
ASSIGNMENT = re.compile(r"^[A-Za-z_][A-Za-z0-9_]*=")
HEREDOC = re.compile(r"(?<!<)<<(?!<)-?\s*(['\"]?)([A-Za-z_][A-Za-z0-9_]*)\1")
PUSH_OPTIONS_WITH_VALUE = {"-o", "--push-option", "--repo", "--receive-pack", "--exec"}
GIT_OPTIONS_WITH_VALUE = {"-c", "--git-dir", "--work-tree", "--namespace", "--exec-path", "--super-prefix"}
GH_API_OPTIONS_WITH_VALUE = {
    "-X", "--method", "-f", "-F", "--field", "--raw-field", "--input", "-H", "--header",
    "-q", "--jq", "-t", "--template", "--cache", "--hostname", "-p", "--preview",
}
GRAPHQL_OWNER_ONLY = re.compile(
    r"mergePullRequest|closePullRequest|closeIssue|enablePullRequestAutoMerge|enqueuePullRequest"
    r"|markPullRequestReadyForReview|deleteRef|state\s*:\s*CLOSED"
)
OWNER_ONLY = "This action belongs to the owner. Tell the owner that it is ready; do not try another route."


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


def strip_heredocs(command):
    """Remove heredoc bodies: they are data, and their quotes would break the tokenizer."""
    lines = command.split("\n")
    kept = []
    index = 0
    while index < len(lines):
        line = lines[index]
        tags = [match.group(2) for match in HEREDOC.finditer(line)]
        kept.append(HEREDOC.sub(" ", line))
        index += 1
        for tag in tags:
            while index < len(lines) and lines[index].strip() != tag:
                index += 1
            index += 1
    return "\n".join(kept)


def segments(command):
    """Split a shell command line into simple commands (lists of words)."""
    text = strip_heredocs(command).replace("\\\n", " ").replace("\n", " ; ")
    lexer = shlex.shlex(text, posix=True, punctuation_chars=True)
    lexer.whitespace_split = True
    lexer.commenters = ""
    current = []
    for token in lexer:
        if SEPARATOR.match(token):
            if current:
                yield current
            current = []
        else:
            current.append(token)
    if current:
        yield current


def strip_prefix(words):
    """Drop variable assignments, shell keywords and wrapper commands in front of the real command."""
    index = 0
    while index < len(words):
        word = words[index]
        name = os.path.basename(word)
        if ASSIGNMENT.match(word) or word in KEYWORDS:
            index += 1
        elif name in WRAPPERS:
            index += 1
            while index < len(words) and (words[index].startswith("-") or ASSIGNMENT.match(words[index])):
                index += 1
        elif name in ("rtk", "timeout", "xargs", "nice", "ionice"):
            # These take their own options and sub-commands: jump to the first command that we know.
            following = [i for i in range(index + 1, len(words)) if os.path.basename(words[i]) in KNOWN]
            if not following:
                return []
            index = following[0]
        else:
            break
    return words[index:]


def expand(base, path):
    return os.path.normpath(os.path.join(base, os.path.expanduser(path)))


def check_push(args, cwd):
    if "--dry-run" in args or "-n" in args or not same_repo(cwd):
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


def check_ref(cwd, source, target):
    target = target.removeprefix("refs/heads/")
    if target in PROTECTED:
        raise Block(f"a push to {target} belongs to the owner. Push your own branch and open a draft PR.")
    is_tag = git(["show-ref", "--verify", "-q", f"refs/tags/{source}"], cwd)[0] == 0
    is_branch = git(["show-ref", "--verify", "-q", f"refs/heads/{source.removeprefix('refs/heads/')}"], cwd)[0] == 0
    if is_tag and not is_branch:
        return
    code, sha = git(["rev-parse", "--verify", "-q", f"{source}^{{commit}}"], cwd)
    if code != 0 or not sha:
        raise Block(f"the guard cannot resolve '{source}' to a commit. Push a branch by name.")
    if not has_gate_pass(cwd, sha):
        raise Block(
            f"no gate pass is recorded for {source} ({sha[:9]}). Run scripts/gate.sh on that commit "
            "(scripts/gate.sh --row for a stack row that has a child), then push again."
        )


def check_stack_push(cwd):
    if not same_repo(cwd):
        return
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


def check_gh_api(args, cwd, raw):
    text = raw
    method = None
    has_body = False
    for index, arg in enumerate(args):
        if arg in ("-X", "--method") and index + 1 < len(args):
            method = args[index + 1].upper()
        elif arg.startswith("--method="):
            method = arg.split("=", 1)[1].upper()
        elif arg.startswith("-X") and len(arg) > 2:
            method = arg[2:].upper()
        elif arg in ("-f", "-F", "--field", "--raw-field", "--input"):
            has_body = True
            value = args[index + 1] if index + 1 < len(args) else ""
            path = value.split("=@", 1)[1] if "=@" in value else (value if arg == "--input" else "")
            if path and path != "-":
                try:
                    with open(expand(cwd, path), encoding="utf-8", errors="replace") as handle:
                        text += "\n" + handle.read()
                except OSError:
                    pass
    method = method or ("POST" if has_body else "GET")
    endpoint = ""
    index = args.index("api") + 1
    while index < len(args) and not endpoint:
        if args[index] in GH_API_OPTIONS_WITH_VALUE:
            index += 2
        elif args[index].startswith("-"):
            index += 1
        else:
            endpoint = args[index]
    if "graphql" in endpoint:
        if GRAPHQL_OWNER_ONLY.search(text):
            raise Block("this GraphQL call merges, closes or marks a pull request ready. " + OWNER_ONLY)
        return
    if method == "GET":
        return
    if re.search(r"/merge(-async|-queue)?(/|$|\?)", endpoint):
        raise Block("this API call merges a pull request. " + OWNER_ONLY)
    if re.search(r"state[\"']?\s*[=:]\s*[\"']?closed", text):
        raise Block("this API call closes an issue or a pull request. " + OWNER_ONLY)
    if method == "DELETE" and "git/refs/heads/" in endpoint:
        raise Block("deleting a remote branch closes its pull request. " + OWNER_ONLY)


def check_gh(args, cwd, raw):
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
    action = tuple(words[:2])
    if action in (("pr", "merge"), ("pr", "close"), ("issue", "close"), ("stack", "merge")):
        raise Block(f"'gh {' '.join(action)}' is owner-only. " + OWNER_ONLY)
    if action == ("pr", "ready") and "--undo" not in flags:
        raise Block("marking a pull request ready is owner-only. Pull requests stay drafts until the owner decides.")
    if action == ("pr", "create") and "--draft" not in flags and "-d" not in flags:
        raise Block("every pull request starts as a draft. Add --draft.")
    if action == ("stack", "sync"):
        raise Block(
            "'gh stack sync' rebases and pushes in one step, so no row can pass the gate first. "
            "Use 'gh stack rebase', run scripts/gate.sh on each row, then 'gh stack push'."
        )
    if action == ("stack", "submit") and "--open" in flags:
        raise Block("'--open' marks the pull requests ready. Pull requests stay drafts until the owner decides.")
    if action in (("stack", "push"), ("stack", "submit")):
        check_stack_push(cwd)
    if action[:1] == ("api",):
        check_gh_api(args, cwd, raw)


def check_git(args, cwd):
    index = 0
    while index < len(args):
        arg = args[index]
        if arg == "-C" and index + 1 < len(args):
            cwd = expand(cwd, args[index + 1])
            index += 2
        elif arg in GIT_OPTIONS_WITH_VALUE:
            index += 2
        elif arg.startswith("-"):
            index += 1
        else:
            break
    if index < len(args) and args[index] == "push":
        check_push(args[index + 1:], cwd)


def check_command(command, cwd, raw, depth=0):
    for words in segments(command):
        words = strip_prefix(words)
        if not words:
            continue
        name = os.path.basename(words[0])
        args = words[1:]
        if name in ("cd", "pushd") and args:
            cwd = expand(cwd, args[0])
        elif name == "git":
            check_git(args, cwd)
        elif name == "gh":
            check_gh(args, cwd, raw)
        elif name in ("pkill", "killall") and any("gradle" in arg.lower() for arg in args):
            raise Block(
                "killing Gradle by pattern can stop a run of the owner or of another session. "
                "Stop your own run by its process id."
            )
        elif name in SHELLS and depth < 3:
            for index, arg in enumerate(args[:-1]):
                if arg.startswith("-") and not arg.startswith("--") and "c" in arg:
                    check_command(args[index + 1], cwd, raw, depth + 1)
                    break
        elif name == "eval" and depth < 3:
            check_command(" ".join(args), cwd, raw, depth + 1)


def main():
    try:
        call = json.load(sys.stdin)
    except ValueError:
        return 0
    command = (call.get("tool_input") or {}).get("command") or ""
    cwd = call.get("cwd") or os.getcwd()
    try:
        check_command(command, cwd, command)
    except Block as block:
        print(f"Blocked by .claude/hooks/guard-git.sh: {block}", file=sys.stderr)
        return 2
    except Exception as error:  # noqa: BLE001 - a broken guard must not let a risky command through
        if re.search(r"\b(push|merge|close|ready)\b", command):
            print(
                f"Blocked by .claude/hooks/guard-git.sh: the guard could not read this command ({error}). "
                "Run the git or gh step as a simple command of its own.",
                file=sys.stderr,
            )
            return 2
    return 0


if __name__ == "__main__":
    sys.exit(main())
