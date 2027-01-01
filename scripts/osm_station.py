#!/usr/bin/env python3
"""Lists the switches, tracks and crossings of one station from OpenStreetMap.

  osm_station.py SOUTH WEST NORTH EAST            one Overpass call for the box; the reply is saved
  osm_station.py SOUTH WEST NORTH EAST --save station.json
  osm_station.py --read station.json              works offline on a saved reply

The box is in decimal degrees. Take one small box per station and do not loop: the public server is
shared, and after error 429 or 504 wait before the next call. Only the box and the tags are sent.
Data: (c) OpenStreetMap contributors, ODbL. It has no routes, flank protection or locking.
Exit code 0: done. 2: no result (no full reply, or no rails in the box). 64: wrong arguments.
"""

import argparse
import http.client
import itertools
import json
import sys
import tempfile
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


def arguments():
    parser = Parser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("box", type=float, nargs="*", metavar="SOUTH WEST NORTH EAST")
    parser.add_argument("--endpoint", help=f"Overpass interpreter (default {ENDPOINT})")
    parser.add_argument("--save", type=Path, help="where to save the reply (default: a new temporary folder)")
    parser.add_argument("--read", type=Path, help="a saved reply; no call is made")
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
    return args


def query(box):
    area = "({})".format(",".join(f"{value:.7f}" for value in box))
    nodes = f'node["railway"~"^({NODE_KINDS})$"]{area}'
    ways = f'way["railway"="rail"]{area}'
    return f"[out:json][timeout:80];({nodes};{ways};);out body geom;"


def fetch(endpoint, box):
    """One POST without a retry. Returns the text of the reply."""
    try:
        request = urllib.request.Request(
            endpoint,
            data=urllib.parse.urlencode({"data": query(box)}).encode("ascii"),
            headers={"User-Agent": USER_AGENT},
        )
        with urllib.request.urlopen(request, timeout=100) as response:
            if response.status != 200:
                raise NoResult(f"the server answered HTTP {response.status}")
            return response.read().decode("utf-8")
    except urllib.error.HTTPError as error:
        raise NoResult(f"the server answered HTTP {error.code} {error.reason}") from error
    except (OSError, http.client.HTTPException, ValueError) as error:
        raise NoResult(f"no reply from {endpoint}: {error}") from error


def parse(text):
    """The data date, the tagged nodes and the rail ways of a reply that is complete."""
    try:
        reply = json.loads(text)
        # Overpass reports a timeout or lack of memory with HTTP 200, a remark and partial data.
        if "remark" in reply:
            raise NoResult(f"Overpass remark: {reply['remark']}")
        date = reply["osm3s"]["timestamp_osm_base"]
        elements = reply["elements"]
        nodes = {e["id"]: e for e in elements if e["type"] == "node"}
        ways = [e for e in elements if e["type"] == "way" and e.get("tags", {}).get("railway") == "rail"]
    except (ValueError, KeyError, TypeError) as error:
        raise NoResult(f"not a readable Overpass reply: {type(error).__name__}: {error}") from error
    if not ways:
        raise NoResult("no rails in the box")
    return date, nodes, sorted(ways, key=lambda way: way["id"])


def save(text, path):
    if path is None:
        path = Path(tempfile.mkdtemp(prefix="osm-station-")) / "reply.json"
    path.write_text(text, encoding="utf-8", newline="\n")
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


def switch_lines(nodes, legs):
    lines = []
    for number, node in sorted(nodes.items()):
        tags = node.get("tags", {})
        if tags.get("railway") != "switch":
            continue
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
            for ref in sorted(tracks)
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
            flat.add(f"  {pair} intersect without a common node at {position(*point)} (check for a mapping error)")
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
    crossings = crossing_nodes(nodes, ways, legs, members) + flat
    return [
        f"Crossings: {len(crossings)}",
        *crossings,
        (
            "  Note: the rule for a true diamond is untested (a common node with 4 legs, normally"
            " railway=railway_crossing). Check with a second source."
        ),
        f"Not crossings: {len(separated)}",
        *separated,
    ]


def report(date, nodes, ways, source):
    legs, members = legs_of(ways)
    names = sorted(
        {
            node["tags"]["name"]
            for node in nodes.values()
            if node.get("tags", {}).get("railway") in ("station", "halt") and "name" in node["tags"]
        }
    )
    return [
        f"© OpenStreetMap contributors, ODbL. Data date: {date}",
        f"Saved reply: {source.as_posix()}",
        f"Station: {', '.join(names) or 'no name in the box'}",
        *switch_lines(nodes, legs),
        *track_lines(ways),
        *crossing_lines(nodes, ways, legs, members),
    ]


def station(args):
    if args.read:
        return report(*parse(args.read.read_text(encoding="utf-8")), args.read)
    text = fetch(args.endpoint or ENDPOINT, args.box)
    data = parse(text)  # Before the save, so that a bad reply replaces no good one.
    return report(*data, save(text, args.save))


def main():
    # Output to a pipe or a file on Windows is not UTF-8 by default, and names hold any character.
    for stream in (sys.stdout, sys.stderr):
        stream.reconfigure(encoding="utf-8", errors="backslashreplace")
    args = arguments()
    try:
        print("\n".join(station(args)))
    except NoResult as error:
        print(f"No result: {error}", file=sys.stderr)
        return 2
    except Exception as error:  # noqa: BLE001 - a crash must not end with 1.
        print(f"No result, the script failed: {type(error).__name__}: {error}", file=sys.stderr)
        return 2
    return 0


if __name__ == "__main__":
    sys.exit(main())
