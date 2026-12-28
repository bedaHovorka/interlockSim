#!/usr/bin/env python3
"""Checks the session memory after notes were moved to the archive. It only reads.

Usage: memory_check.py <memory folder> <backup folder made before the move>

The archive is the folder `memory-archive` beside the memory folder. Exit code 0: all checks pass. 1: a check found
something. 64: wrong folders, nothing was checked. Notes with a changed text are named, but they are no error.
"""

import re
import sys
from pathlib import Path

LIMIT = 6 * 1024
WIKI_LINK = re.compile(r"\[\[([^\]\n]+)\]\]")
FILE_LINK = re.compile(r"\]\(([^)\s]+\.\w+)\)")
ARCHIVE_NAME = re.compile(r"memory-archive/([\w.-]+\.\w+)")


def slug(name):
    return re.sub(r"[-_ ]+", "-", name.strip().lower())


def slugs_of(path, text):
    """A note answers to its file name and to the `name:` of its frontmatter."""
    names = {slug(path.stem), slug(re.sub(r"^(project|feedback|reference|user)_", "", path.stem))}
    match = re.search(r"^name:\s*(.+)$", text, re.M)
    if match:
        names.add(slug(match.group(1).strip("\"' ")))
    return names


def reachable(memory):
    """The files that a reader finds from MEMORY.md by following links to files."""
    seen = set()
    todo = ["MEMORY.md"]
    while todo:
        name = todo.pop()
        path = memory / name
        if name in seen or not path.is_file():
            continue
        seen.add(name)
        if path.suffix == ".md":
            todo += FILE_LINK.findall(path.read_text(encoding="utf-8"))
    return seen


def check(memory, backup):
    archive = memory.parent / "memory-archive"
    index = set(re.findall(r"[\w.-]+\.\w+", (archive / "INDEX.md").read_text(encoding="utf-8")))
    notes = {path: path.read_text(encoding="utf-8") for path in memory.glob("*.md")}
    known = set().union(*(slugs_of(path, text) for path, text in notes.items()))
    now = {path.name for folder in (memory, archive) for path in folder.iterdir() if path.is_file()}
    found = reachable(memory)
    size = (memory / "MEMORY.md").stat().st_size
    return {
        "lost (in the backup, now in neither folder)": sorted(
            path.name for path in backup.iterdir() if path.is_file() and path.name not in now
        ),
        "in both folders": sorted(
            path.name for path in memory.iterdir() if path.is_file() and (archive / path.name).exists()
        ),
        "broken links": sorted(
            f"{path.name}: [[{link}]]"
            for path, text in notes.items()
            for link in WIKI_LINK.findall(text)
            if slug(link) not in known
        ),
        "links to a missing file": sorted(
            f"{path.name}: {link}"
            for path, text in notes.items()
            for link in FILE_LINK.findall(text)
            if "://" not in link and not (memory / link).exists()
        )
        + sorted(
            f"{path.name}: memory-archive/{name}"
            for path, text in notes.items()
            for name in ARCHIVE_NAME.findall(text)
            if not (archive / name).exists()
        ),
        "not reachable from MEMORY.md": sorted(
            path.name for path in memory.iterdir() if path.is_file() and path.name not in found
        ),
        "archived without a line in INDEX.md": sorted(
            path.name
            for path in archive.iterdir()
            if path.is_file() and path.name != "INDEX.md" and path.name not in index
        ),
        "MEMORY.md too large": [f"{size} bytes, limit {LIMIT}"] if size > LIMIT else [],
    }


def changed(memory, backup):
    """Notes that are in both folders with a different text. A person must read these."""
    return sorted(
        path.name
        for path in backup.iterdir()
        if path.is_file() and (memory / path.name).is_file() and path.read_bytes() != (memory / path.name).read_bytes()
    )


def main():
    folders = [Path(arg).resolve() for arg in sys.argv[1:]]
    if len(folders) != 2 or folders[0] == folders[1]:
        print(__doc__, file=sys.stderr)
        return 64
    memory, backup = folders
    needed = [memory / "MEMORY.md", backup / "MEMORY.md", memory.parent / "memory-archive" / "INDEX.md"]
    missing = [str(path) for path in needed if not path.is_file()]
    if missing:
        print(f"Not found: {', '.join(missing)}", file=sys.stderr)
        return 64
    results = check(memory, backup)
    for name in changed(memory, backup):
        print(f"changed text, read it: {name}")
    for title, items in results.items():
        print(f"{len(items)} {title}")
        for item in items:
            print(f"    {item}")
    return 1 if any(results.values()) else 0


if __name__ == "__main__":
    sys.exit(main())
