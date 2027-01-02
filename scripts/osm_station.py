#!/usr/bin/env python3
"""Lists the switches, tracks and crossings of one station from OpenStreetMap.

  osm_station.py SOUTH WEST NORTH EAST            one Overpass call for the box; the reply is saved
  osm_station.py SOUTH WEST NORTH EAST --save station.json
  osm_station.py --read station.json              works offline on a saved reply

The box is in decimal degrees, with sides of at most 0.2. Take one small box per station and do not
loop: the public server is shared, and after error 429 or 504 wait before the next call. Only the box
and the tags are sent.
Data: (c) OpenStreetMap contributors, ODbL. It has no routes, flank protection or locking.
Exit code 0: done. 2: no result (no full reply, no rails in the box, or a file or the output cannot
be written). 64: wrong arguments, also a --save path that cannot be written.
"""

import argparse
import errno
import http.client
import itertools
import json
import os
import re
import shutil
import sys
import tempfile
import unicodedata
import urllib.error
import urllib.parse
import urllib.request
from collections import defaultdict
from dataclasses import dataclass
from pathlib import Path

ENDPOINT = "https://overpass-api.de/api/interpreter"
NODE_KINDS = "switch|railway_crossing|signal|station|halt|stop|buffer_stop|derail"
# Names nobody: the operator of the server needs no project or person.
USER_AGENT = "osm-query"
MAX_SIDE = 0.2  # degrees: more than any station needs, and the public server is shared
NOT_JSON = "not a readable Overpass reply: it is not JSON"
# Metro, light rail, tram, funicular and monorail stations carry the same railway=station or halt as
# those of the railway.
OTHER_MODES = ("subway", "light_rail", "tram", "funicular", "monorail")


class NoResult(Exception):
    pass


@dataclass(frozen=True)
class Segment:
    way: int
    level: tuple
    nodes: tuple
    start: tuple  # (lon, lat)
    end: tuple


class Parser(argparse.ArgumentParser):
    def error(self, message):
        self.print_usage(sys.stderr)
        print(f"{self.prog}: {message}", file=sys.stderr)
        sys.exit(64)


def not_empty(text):
    # Else an empty value of a shell variable would mean the public server or the current folder.
    if not text.strip():
        raise argparse.ArgumentTypeError("must not be empty")
    return text


def http_url(text):
    # urllib also opens file: and data: URLs.
    if not text.startswith(("http://", "https://")):
        raise argparse.ArgumentTypeError("must start with http:// or https://")
    return text


def file_path(text):
    return Path(not_empty(text))


def refuse_special(path):
    # To open a FIFO blocks, and to replace a device destroys it.
    if path.exists() and not path.is_file():
        raise OSError(errno.EINVAL, "not a regular file", str(path))


def make_writable(path):
    """Creates the folder and tries the write, so that no call is made for a reply that cannot be saved."""
    path.parent.mkdir(parents=True, exist_ok=True)
    refuse_special(path)
    if path.exists():
        path.open("a", encoding="utf-8").close()
    with tempfile.TemporaryFile(dir=path.resolve().parent):
        pass


def arguments():
    parser = Parser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("box", type=float, nargs="*", metavar="SOUTH WEST NORTH EAST")
    parser.add_argument("--endpoint", type=http_url, help=f"Overpass interpreter (default {ENDPOINT})")
    parser.add_argument("--save", type=file_path, help="where to save the reply (default: a new temporary folder)")
    parser.add_argument("--read", type=file_path, help="a saved reply; no call is made")
    args = parser.parse_args()
    if args.read:
        if args.box or args.endpoint or args.save:
            parser.error("--read takes no box, --endpoint or --save")
        return args
    if len(args.box) != 4:
        parser.error("give SOUTH WEST NORTH EAST, or --read")
    south, west, north, east = args.box
    if not (-90 <= south < north <= 90 and -180 <= west < east <= 180):
        parser.error("the box needs -90 <= SOUTH < NORTH <= 90 and -180 <= WEST < EAST <= 180")
    # Rounded, because 49.7 - 49.5 is a little more than 0.2.
    if round(max(north - south, east - west), 7) > MAX_SIDE:
        parser.error(f"a side of the box is over {MAX_SIDE} degrees: take one small box per station")
    if args.save:
        try:
            make_writable(args.save)
        except OSError as error:
            parser.error(f"--save {args.save.as_posix()}: {error.strerror}")
    return args


def query(box):
    area = "({})".format(",".join(f"{value:.7f}" for value in box))
    nodes = f'node["railway"~"^({NODE_KINDS})$"]{area}'
    ways = f'way["railway"="rail"]{area}'
    return f"[out:json][timeout:80];({nodes};{ways};);out body geom;"


class NoRedirect(urllib.request.HTTPRedirectHandler):
    """urllib would repeat a redirected POST as a GET without the query, to any host."""

    def redirect_request(self, *args):
        return None  # The 3xx answer is then an HTTPError.


def fetch(endpoint, box):
    """One POST without a retry. Returns the text of the reply."""
    try:
        request = urllib.request.Request(
            endpoint,
            data=urllib.parse.urlencode({"data": query(box)}).encode("ascii"),
            headers={"User-Agent": USER_AGENT},
        )
        with urllib.request.build_opener(NoRedirect).open(request, timeout=100) as response:
            if response.status != 200:
                raise NoResult(f"the server answered HTTP {response.status}")
            return response.read().decode("utf-8")
    except urllib.error.HTTPError as error:
        wait = "; wait before the next call" if error.code in (429, 504) else ""
        raise NoResult(f"the server answered HTTP {error.code} {error.reason}{wait}") from error
    except (OSError, http.client.HTTPException, ValueError) as error:
        raise NoResult(f"no reply from {endpoint}: {error}") from error


def read(path):
    try:
        return path.read_text(encoding="utf-8")
    except OSError as error:
        raise NoResult(f"cannot read {path.as_posix()}: {error.strerror}") from error
    except UnicodeDecodeError as error:
        raise NoResult(NOT_JSON) from error


def require(condition, fault):
    if not condition:
        raise ValueError(fault)


def check_element(element):
    """The fields of each node and way that the report reads."""
    number = element["id"]
    require(isinstance(number, int), f"an id is not a number: {number!r}")
    tags = element.get("tags", {})
    require(
        isinstance(tags, dict) and all(isinstance(value, str) for value in tags.values()),
        f"bad tags of element {number}",
    )


def check_point(point):
    for key, limit in (("lat", 90), ("lon", 180)):
        value = point[key]
        # The range also refuses NaN.
        require(isinstance(value, (int, float)) and -limit <= value <= limit, f"bad {key}: {value!r}")


def check_node(node):
    check_element(node)
    check_point(node)


def check_way(way):
    check_element(way)
    nodes, points = way["nodes"], way["geometry"]
    require(all(isinstance(number, int) for number in nodes), f"bad nodes of way {way['id']}")
    require(len(points) == len(nodes), f"way {way['id']} needs one point per node")
    for point in points:
        check_point(point)


def parse(text):
    """The data date, the tagged nodes and the rail ways of a reply that is complete."""
    try:
        reply = json.loads(text)
        # Overpass reports a timeout or lack of memory with HTTP 200, a remark and partial data.
        if "remark" in reply:
            raise NoResult(f"Overpass remark: {reply['remark']}")
        date = reply["osm3s"]["timestamp_osm_base"]
        require(isinstance(date, str), "the data date is not a text")
        elements = reply["elements"]
        nodes = {e["id"]: e for e in elements if e["type"] == "node"}
        ways = [e for e in elements if e["type"] == "way" and e.get("tags", {}).get("railway") == "rail"]
        for node in nodes.values():
            check_node(node)
        for way in ways:
            check_way(way)
    except json.JSONDecodeError as error:
        raise NoResult(NOT_JSON) from error
    except (ValueError, KeyError, TypeError, AttributeError) as error:
        raise NoResult(f"not a readable Overpass reply: {type(error).__name__}: {printable(str(error))}") from error
    if not ways:
        raise NoResult("no rails in the box")
    return date, nodes, sorted(ways, key=lambda way: way["id"])


def replace_file(text, path):
    """In one step, so that a failed write leaves the old file."""
    refuse_special(path)
    target = path.resolve()  # A symbolic link stays one.
    with tempfile.TemporaryDirectory(dir=target.parent) as folder:
        draft = Path(folder) / target.name
        draft.write_text(text, encoding="utf-8", newline="\n")
        if target.exists():
            shutil.copymode(target, draft)
        os.replace(draft, target)


def save(text, path):
    try:
        if path is None:
            path = Path(tempfile.mkdtemp(prefix="osm-station-")) / "reply.json"
        replace_file(text, path)
    except OSError as error:
        name = "the reply" if path is None else path.as_posix()
        raise NoResult(f"cannot save {name}: {error.strerror}") from error
    return path


def position(lon, lat):
    return f"{lat:.7f} {lon:.7f}"


def legs_of(ways):
    """For each node: how many track legs leave it, and the ways it belongs to."""
    legs, members = defaultdict(int), defaultdict(set)
    for way in ways:
        last = len(way["nodes"]) - 1
        for index, node in enumerate(way["nodes"]):
            legs[node] += (index > 0) + (index < last)
            members[node].add(way["id"])
    return legs, members


def tagged(nodes, kind):
    return {number for number, node in nodes.items() if node.get("tags", {}).get("railway") == kind}


def left_out_line(nodes, legs):
    # The query also returns the switches of trams and of closed tracks: their ways are not railway=rail.
    switches, crossings = (len(tagged(nodes, kind) - legs.keys()) for kind in ("switch", "railway_crossing"))
    return f"Left out, on no railway=rail way of the reply: switches: {switches}, crossing nodes: {crossings}"


def number_order(text):
    """A sort key that puts 2 before 10 and 10 before 101a."""
    return [int(part) if index % 2 else part for index, part in enumerate(re.split(r"(\d+)", text))]


def switch_order(item):
    number, tags = item
    return ("ref" not in tags, number_order(tags.get("ref", "")), number)


def switch_lines(nodes, legs):
    lines = []
    switches = [(number, nodes[number]["tags"]) for number in tagged(nodes, "switch") & legs.keys()]
    for number, tags in sorted(switches, key=switch_order):
        node = nodes[number]
        name = f"switch {tags['ref']}" if "ref" in tags else "switch without ref"
        kind = f", {tags['railway:switch']}" if "railway:switch" in tags else ""
        lines.append(f"  {name}, node {number}, {position(node['lon'], node['lat'])}, legs {legs[number]}{kind}")
    return [f"Switches: {len(lines)}", *lines]


def way_line(label, ways):
    """The label and the distinct values of the tags that describe these ways."""
    parts = [label]
    for tag in ("name", "usage", "service", "maxspeed"):
        values = sorted({way["tags"][tag] for way in ways if tag in way["tags"]})
        if values:
            parts.append(f"{tag}={', '.join(values)}")
    return "  " + "; ".join(parts)


def track_lines(ways):
    tracks, unnamed = defaultdict(list), []
    for way in ways:
        ref = way["tags"].get("railway:track_ref")
        (unnamed if ref is None else tracks[ref]).append(way)
    return [
        f"Tracks: {len(tracks)} distinct railway:track_ref",
        *(
            way_line(f"track {ref}: ways {', '.join(str(way['id']) for way in tracks[ref])}", tracks[ref])
            for ref in sorted(tracks, key=number_order)
        ),
        f"Unnamed ways (no railway:track_ref): {len(unnamed)}",
        *(way_line(f"way {way['id']}", [way]) for way in unnamed),
    ]


def level(tags):
    return (tags.get("layer", "0"), tags.get("bridge", "no") != "no", tags.get("tunnel", "no") != "no")


def segments(ways):
    for way in ways:
        points = [(point["lon"], point["lat"]) for point in way["geometry"]]
        for nodes, (start, end) in zip(itertools.pairwise(way["nodes"]), itertools.pairwise(points), strict=True):
            yield Segment(way["id"], level(way["tags"]), nodes, start, end)


def intersection(one, other):
    """The point where two segments meet, or None. Parallel segments do not cross."""

    def cross(a, b):
        return a[0] * b[1] - a[1] * b[0]

    def minus(a, b):
        return (a[0] - b[0], a[1] - b[1])

    r, s, gap = minus(one.end, one.start), minus(other.end, other.start), minus(other.start, one.start)
    denominator = cross(r, s)
    if denominator == 0:
        return None
    t, u = cross(gap, s) / denominator, cross(gap, r) / denominator
    if not (0 <= t <= 1 and 0 <= u <= 1):
        return None
    return (one.start[0] + t * r[0], one.start[1] + t * r[1])


def intersections(ways):
    """Places where tracks meet without a common node: at one level, and on different levels."""
    flat, separated = set(), set()
    for one, other in itertools.combinations(segments(ways), 2):
        if set(one.nodes) & set(other.nodes):
            continue
        point = intersection(one, other)
        if point is None:
            continue
        pair = f"ways {one.way} and {other.way}"
        if one.level == other.level:
            flat.add(f"  {pair} at {position(*point)}")
        else:
            separated.add(f"  {pair} are on different levels (layer, bridge or tunnel) at {position(*point)}")
    return sorted(flat), sorted(separated)


def crossing_nodes(nodes, ways, legs, members):
    points = {}
    for way in ways:
        for node, point in zip(way["nodes"], way["geometry"], strict=True):
            points[node] = (point["lon"], point["lat"])
    lines = []
    for number in sorted(points):
        tags = nodes.get(number, {}).get("tags", {})
        tagged = tags.get("railway") == "railway_crossing"
        # A switch with 4 legs is a slip switch or a mapping matter; the switch list shows it.
        if not tagged and (legs[number] < 4 or tags.get("railway") == "switch"):
            continue
        line = (
            f"  node {number}, {position(*points[number])}, legs {legs[number]}, "
            f"ways {', '.join(map(str, sorted(members[number])))}"
        )
        lines.append(line + (", railway=railway_crossing" if tagged else ""))
    return lines


def crossing_lines(nodes, ways, legs, members):
    flat, separated = intersections(ways)
    crossings = crossing_nodes(nodes, ways, legs, members)
    return [
        f"Crossing nodes: {len(crossings)}",
        *crossings,
        (
            "  Note: the rule for a true diamond is untested (a common node with 4 legs, normally"
            " railway=railway_crossing). Check with a second source."
        ),
        f"Intersections without a common node (check for a mapping error): {len(flat)}",
        *flat,
        f"Not crossings: {len(separated)}",
        *separated,
    ]


def regular_station(tags):
    """A station or halt of the regular railway. One that trains serve too stays."""
    if tags.get("railway") not in ("station", "halt"):
        return False
    other = tags.get("station") in OTHER_MODES or any(tags.get(mode) == "yes" for mode in OTHER_MODES)
    return tags.get("train") == "yes" or not other


def report(date, nodes, ways, source):
    legs, members = legs_of(ways)
    names = sorted(
        {
            node["tags"]["name"]
            for node in nodes.values()
            if regular_station(node.get("tags", {})) and "name" in node["tags"]
        }
    )
    return [
        f"© OpenStreetMap contributors, ODbL. Data date: {date}",
        f"Saved reply: {source.as_posix()}",
        f"Station: {', '.join(names) or 'no name in the box'}",
        "All counts are for the whole box, which can hold several stations.",
        left_out_line(nodes, legs),
        *switch_lines(nodes, legs),
        *track_lines(ways),
        *crossing_lines(nodes, ways, legs, members),
    ]


def station(args):
    if args.read:
        return report(*parse(read(args.read)), args.read)
    text = fetch(ENDPOINT if args.endpoint is None else args.endpoint, args.box)
    data = parse(text)  # Before the save, so that a bad reply replaces no good one.
    return report(*data, save(text, args.save))


BIDI_CONTROLS = frozenset(map(chr, [*range(0x202A, 0x202F), *range(0x2066, 0x206A)]))


def printable(text):
    """Anyone can edit OpenStreetMap: no value of it may move the cursor or start a line."""
    return "".join(
        "?" if unicodedata.category(char) in ("Cc", "Zl", "Zp") or char in BIDI_CONTROLS else char for char in text
    )


def main():
    # Output to a pipe or a file on Windows is not UTF-8 by default, and names hold any character.
    for stream in (sys.stdout, sys.stderr):
        stream.reconfigure(encoding="utf-8", errors="backslashreplace")
    args = arguments()
    try:
        lines = station(args)
    except NoResult as error:
        print(f"No result: {printable(str(error))}", file=sys.stderr)
        return 2
    except Exception as error:  # noqa: BLE001 - a crash must not end with 1.
        print(f"No result, the script failed: {type(error).__name__}: {printable(str(error))}", file=sys.stderr)
        return 2
    try:
        print("\n".join(map(printable, lines)), flush=True)
    except OSError as error:
        # Else the interpreter flushes again at its exit, fails again and ends with 120.
        os.dup2(os.open(os.devnull, os.O_WRONLY), sys.stdout.fileno())
        print(f"No result: the output cannot be written: {error}", file=sys.stderr)
        return 2
    return 0


if __name__ == "__main__":
    sys.exit(main())
