#!/usr/bin/env python3
"""Checks the session memory after notes were moved to the archive. It only reads.

Usage: memory_check.py <memory folder> <backup folder made before the move>

The archive is the folder `memory-archive` beside the memory folder. The memory folder stays flat.
The archive may hold subfolders: the checks read it recursively and name its files by their path
under the archive. Exit code 0: all checks
pass. 1: a check found something. 2: no result, the check failed. 64: wrong folders, nothing was
checked. Notes with a changed text are named, but they are no error.
"""

import re
import sys
from fnmatch import fnmatch
from pathlib import Path

LIMIT = 6 * 1024
WIKI_LINK = re.compile(r"\[\[([^\]\n]+)\]\]")
# The file part before an optional `#fragment`, so `[x](g.md#top)` checks `g.md`.
FILE_LINK = re.compile(r"\]\(([^)\s#]+\.\w+)(?:#[^()\s]*)?\)")
ARCHIVE_NAME = re.compile(r"memory-archive/([\w./-]+\.\w+)")


def slug(name):
    return re.sub(r"[-_ ]+", "-", name.strip().lower())


def slugs_of(path, text):
    """A note answers to its file name and to the `name:` of its frontmatter."""
    names = {slug(path.stem), slug(re.sub(r"^(project|feedback|reference|user)_", "", path.stem))}
    match = re.search(r"^name:\s*(.+)$", text, re.MULTILINE)
    if match:
        names.add(slug(match.group(1).strip("\"' ")))
    return names


def read_text(path):
    """The text of a note, or None when it cannot be read (the finding names the file)."""
    try:
        return path.read_text(encoding="utf-8")
    except (OSError, UnicodeDecodeError):
        return None


def files_under(folder):
    """All files below a folder. Unlike `rglob`, it fails on a folder that it cannot read."""

    def refuse(error):
        raise OSError(f"cannot read {Path(error.filename).as_posix()}: {error.strerror}") from error

    paths = (top / name for top, _, names in folder.walk(on_error=refuse) for name in names)
    return [path for path in paths if path.is_file()]


def slug_home(notes):
    """Which file each wiki link of a memory note reaches: the first memory note with the slug."""
    home = {}
    for path in sorted(notes):
        text = notes[path] or ""
        for name in slugs_of(path, text):
            home.setdefault(name, path.name)
    return home


def reachable(memory, home):
    """The files that a reader finds from MEMORY.md by following file and wiki links."""
    seen = set()
    todo = ["MEMORY.md"]
    while todo:
        raw = todo.pop()
        name = (memory / raw).name
        if name in seen:
            continue
        path = memory / raw
        if not path.is_file():
            continue
        seen.add(name)
        text = read_text(path)
        if text is not None and path.suffix == ".md":
            todo += FILE_LINK.findall(text)
            todo += [home[s] for s in (slug(link) for link in WIKI_LINK.findall(text)) if s in home]
    return seen


def link_slugs(text):
    """The wiki links of a text: slug to the link as written; shell tests ([[ a > b ]]) are no links."""
    found = {}
    for link in WIKI_LINK.findall(text):
        name = slug(link.strip())
        if re.fullmatch(r"[a-z0-9][a-z0-9-]*", name or ""):
            found.setdefault(name, link.strip())
    return found


def check(memory, backup):
    archive = memory.parent / "memory-archive"
    archive_files = files_under(archive)
    index = set(re.findall(r"[\w.-]+\.\w+", read_text(archive / "INDEX.md") or ""))
    notes = {path: read_text(path) for path in sorted(memory.iterdir()) if fnmatch(path.name, "*.md")}
    archive_notes = {path: read_text(path) for path in sorted(archive_files) if fnmatch(path.name, "*.md")}
    if notes or archive_notes:
        known = set().union(
            *(
                slugs_of(path, "" if text is None else text)
                for path, text in {**archive_notes, **notes}.items()
            )
        )
    else:
        known = set()
    home = slug_home(notes)
    now = {path.name for folder in (memory, archive) for path in files_under(folder)}
    found = reachable(memory, home)
    size = (memory / "MEMORY.md").stat().st_size

    # A text link of a memory note into the archive is checked by its own branch, so it is named once.
    missing = sorted(
        f"{path.name}: {link}"
        for path, text in notes.items()
        for link in FILE_LINK.findall("" if text is None else text)
        if "://" not in link and not ARCHIVE_NAME.search(link) and not (memory / link).exists()
    ) + sorted(
        f"{path.name}: memory-archive/{name}"
        for path, text in notes.items()
        for name in ARCHIVE_NAME.findall("" if text is None else text)
        if not (archive / name).exists()
    ) + sorted(
        # An archived note links relative to its own folder, with the archive root as a second choice,
        # so a subfolder note may name a root file plainly. A saved copy of an old
        # MEMORY.md (its name starts with MEMORY) is history: its file links are not rewritten on a move.
        f"memory-archive/{path.relative_to(archive).as_posix()}: {link}"
        for path, text in archive_notes.items()
        if not path.name.startswith("MEMORY")
        for link in FILE_LINK.findall("" if text is None else text)
        if "://" not in link and not (path.parent / link).exists() and not (archive / link).exists()
    )
    return {
        "lost (in the backup, now in neither folder)": sorted(
            path.name for path in files_under(backup) if path.name not in now
        ),
        "in both folders": sorted(
            path.name for path in memory.iterdir() if path.is_file() and (archive / path.name).exists()
        ),
        "broken links": sorted(
            # A wiki link of a memory note must reach a memory note: [[x]] into the archive needs
            # its file spelling, so the link is broken however the archive knows the name.
            f"{path.name}: [[{link}]]"
            for path, text in notes.items()
            for name, link in sorted(link_slugs("" if text is None else text).items())
            if name not in home
        ) + sorted(
            f"memory-archive/{path.relative_to(archive).as_posix()}: [[{link}]]"
            for path, text in archive_notes.items()
            if not path.name.startswith("MEMORY")
            for name, link in sorted(link_slugs("" if text is None else text).items())
            if name not in known
        ),
        "links to a missing file": missing,
        "not reachable from MEMORY.md": sorted(
            path.name for path in memory.iterdir() if path.is_file() and path.name not in found
        ),
        "archived without a line in INDEX.md": sorted(
            f"memory-archive/{path.relative_to(archive).as_posix()}"
            for path in archive_files if path.name != "INDEX.md" and path.name not in index
        ),
        "unreadable (not UTF-8)": sorted(
            [
                f"memory-archive/{path.relative_to(archive).as_posix()}"
                for path, text in archive_notes.items() if text is None
            ]
            + [path.relative_to(memory).as_posix() for path, text in notes.items() if text is None]
        ),
        "MEMORY.md too large": [f"{size} bytes, limit {LIMIT}"] if size > LIMIT else [],
    }


def changed(memory, backup, archive):
    """Notes whose text differs from their backup copy. A person must read these."""
    different = set()
    targets = [target for folder in (memory, archive) for target in files_under(folder)]
    for path in files_under(backup):
        for target in targets:
            if target.name == path.name and path.read_bytes() != target.read_bytes():
                different.add(path.relative_to(backup).as_posix())
                break
    return sorted(different)


def run():
    folders = [Path(arg).resolve() for arg in sys.argv[1:]]
    if len(folders) != 2 or folders[0] == folders[1]:
        print(__doc__, file=sys.stderr)
        return 64
    memory, backup = folders
    needed = [memory / "MEMORY.md", backup / "MEMORY.md", memory.parent / "memory-archive" / "INDEX.md"]
    missing = [path.as_posix() for path in needed if not path.is_file()]
    if missing:
        print(f"Not found: {', '.join(missing)}", file=sys.stderr)
        return 64
    results = check(memory, backup)
    for name in changed(memory, backup, memory.parent / "memory-archive"):
        print(f"changed text, read it: {name}")
    for title, items in results.items():
        print(f"{len(items)} {title}")
        for item in items:
            print(f"    {item}")
    return 1 if any(results.values()) else 0


def main():
    # Output to a pipe or a file on Windows is not UTF-8 by default, and file names hold any character.
    for stream in (sys.stdout, sys.stderr):
        stream.reconfigure(encoding="utf-8", errors="backslashreplace")
    try:
        return run()
    except Exception as error:  # noqa: BLE001 - a crash must not end with 1: that code means "found something".
        print(f"No result, the check failed: {type(error).__name__}: {error}", file=sys.stderr)
        return 2


if __name__ == "__main__":
    sys.exit(main())
