#!/usr/bin/env python3
"""Tests of osm_station.py. Run: python3 scripts/osm_station_test.py

The replies are invented. A server on 127.0.0.1 stands for Overpass, so no test touches the network.
"""

import json
import os
import subprocess
import sys
import tempfile
import threading
import unittest
import urllib.parse
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path

SCRIPT = os.path.join(os.path.dirname(os.path.abspath(__file__)), "osm_station.py")
BOX = ("49.5", "14.5", "49.6", "14.6")
DATE = "2030-01-02T03:04:05Z"
STATION = "Železná Lhůtka u Říčan"

# Invented nodes: id -> (x, y) in steps of 0.0001 degrees.
POINTS = {
    1: (0, 0), 2: (10, 0), 3: (20, 0), 4: (30, 0), 5: (20, 10), 6: (30, 10),  # two tracks and a crossover
    11: (50, 0), 12: (60, 10), 13: (50, 10), 14: (60, 0),  # two ways that intersect without a node
    21: (70, 0), 22: (75, 5), 23: (80, 10), 24: (70, 10), 25: (80, 0),  # a common node with 4 legs
}


def at(point):
    x, y = POINTS[point]
    return {"lat": 49.55 + y / 10000, "lon": 14.55 + x / 10000}


def way(number, nodes, **tags):
    tags = {"railway": "rail"} | {name.replace("__", ":"): value for name, value in tags.items()}
    return {"type": "way", "id": number, "nodes": nodes, "geometry": [at(n) for n in nodes], "tags": tags}


def node(number, **tags):
    return {"type": "node", "id": number, **at(number), "tags": tags}


def reply(*elements, **more):
    return {"osm3s": {"timestamp_osm_base": DATE}, "elements": list(elements), **more}


def station():
    return reply(
        node(1, railway="station", name=STATION),
        node(2, railway="switch", ref="1"),
        node(3, railway="switch"),
        way(100, [1, 2], railway__track_ref="1", usage="main", maxspeed="100"),
        way(101, [2, 3, 4], railway__track_ref="1", usage="main"),
        way(102, [2, 5], service="crossover"),
        way(103, [5, 6], railway__track_ref="2", service="siding", name="Vlečka Dřevařská"),
        way(104, [3, 5]),
    )


def pair(first, second):
    return reply(way(200, [11, 12], **first), way(201, [13, 14], **second))


class Overpass(BaseHTTPRequestHandler):
    def do_POST(self):
        body = self.rfile.read(int(self.headers["Content-Length"])).decode("ascii")
        self.server.requests.append((dict(self.headers), urllib.parse.parse_qs(body)))
        status, text = self.server.answer
        data = text.encode("utf-8")
        self.send_response(status)
        self.send_header("Content-Length", str(len(data)))
        self.end_headers()
        self.wfile.write(data)

    def log_message(self, *args):
        pass


class Case(unittest.TestCase):
    def setUp(self):
        folder = tempfile.TemporaryDirectory()
        self.addCleanup(folder.cleanup)
        self.folder = Path(folder.name)

    def run_script(self, *args, **variables):
        env = {k: v for k, v in os.environ.items() if k not in ("PYTHONIOENCODING", "PYTHONUTF8")}
        env |= {name: str(self.folder) for name in ("TMPDIR", "TEMP", "TMP")}
        env |= {"NO_PROXY": "127.0.0.1", "no_proxy": "127.0.0.1"} | variables
        done = subprocess.run(
            [sys.executable, SCRIPT, *args], check=False, capture_output=True, encoding="utf-8", env=env, timeout=60
        )
        return done.returncode, done.stdout, done.stderr

    def saved(self, content, name="reply.json"):
        path = self.folder / name
        path.write_text(content if isinstance(content, str) else json.dumps(content), encoding="utf-8")
        return str(path)

    def listing(self, content):
        code, out, err = self.run_script("--read", self.saved(content))
        self.assertEqual((code, err), (0, ""))
        return out


class Listing(Case):
    def test_source_line_and_station_name(self):
        out = self.listing(station())
        self.assertIn(f"© OpenStreetMap contributors, ODbL. Data date: {DATE}", out)
        self.assertIn(f"Station: {STATION}", out)

    def test_czech_names_with_a_legacy_output_encoding(self):
        code, out, err = self.run_script("--read", self.saved(station()), PYTHONIOENCODING="cp1252")
        self.assertEqual((code, err), (0, ""))
        self.assertIn(STATION, out)
        self.assertIn("Vlečka Dřevařská", self.listing(reply(way(1, [1, 2], name="Vlečka Dřevařská"))))

    def test_switches_with_their_legs(self):
        out = self.listing(station())
        self.assertIn("Switches: 2", out)
        self.assertIn("switch 1, node 2, 49.5500000 14.5510000, legs 3", out)
        self.assertIn("switch without ref, node 3, 49.5500000 14.5520000, legs 3", out)

    def test_slip_switch_is_named(self):
        content = station()
        content["elements"][1]["tags"]["railway:switch"] = "double_slip"
        self.assertIn("legs 3, double_slip", self.listing(content))

    def test_distinct_track_refs_and_ways_without_one(self):
        out = self.listing(station())
        self.assertIn("Tracks: 2 distinct railway:track_ref", out)
        self.assertIn("track 1: ways 100, 101; usage=main; maxspeed=100", out)
        self.assertIn("track 2: ways 103; name=Vlečka Dřevařská; service=siding", out)
        self.assertIn("Unnamed ways (no railway:track_ref): 2", out)
        self.assertIn("way 102; service=crossover", out)
        self.assertIn("way 104", out)


class Crossings(Case):
    def test_intersection_without_a_common_node(self):
        out = self.listing(pair({}, {}))
        self.assertIn("ways 200 and 201 intersect without a common node at 49.5505000 14.5555000", out)
        self.assertIn("Crossings: 1", out)

    def test_another_level_is_not_a_crossing(self):
        for tags in ({"layer": "1"}, {"bridge": "yes"}, {"tunnel": "yes"}):
            with self.subTest(tags):
                out = self.listing(pair({}, tags))
                self.assertIn("Crossings: 0", out)
                self.assertIn("ways 200 and 201 are on different levels (layer, bridge or tunnel)", out)

    def test_bridge_no_is_the_same_level(self):
        self.assertIn("Crossings: 1", self.listing(pair({"layer": "0"}, {"bridge": "no"})))

    def test_common_node_with_four_legs_and_the_untested_rule(self):
        out = self.listing(reply(way(300, [21, 22, 23]), way(301, [24, 22, 25])))
        self.assertIn("Crossings: 1", out)
        self.assertIn("node 22, 49.5505000 14.5575000, legs 4, ways 300, 301", out)
        self.assertIn("rule for a true diamond is untested", out)

    def test_tagged_crossing_node(self):
        out = self.listing(reply(node(22, railway="railway_crossing"), way(300, [21, 22, 23]), way(301, [24, 22, 25])))
        self.assertIn("Crossings: 1", out)
        self.assertIn("legs 4, ways 300, 301, railway=railway_crossing", out)

    def test_no_crossing_in_two_parallel_tracks(self):
        self.assertIn("Crossings: 0", self.listing(reply(way(1, [1, 2]), way(2, [5, 6]))))


class NoResult(Case):
    def check(self, content, message):
        code, out, err = self.run_script("--read", self.saved(content))
        self.assertEqual((code, out), (2, ""))
        self.assertIn(message, err)

    def test_remark(self):
        self.check(station() | {"remark": "runtime error: Query timed out"}, "runtime error: Query timed out")

    def test_no_rails(self):
        self.check(reply(node(2, railway="switch")), "no rails")

    def test_not_json(self):
        self.check("<html>", "not a readable Overpass reply")

    def test_no_data_date(self):
        self.check({"elements": station()["elements"]}, "not a readable Overpass reply")

    def test_unexpected_shape_is_no_result(self):
        content = station()
        del content["elements"][3]["geometry"]
        self.check(content, "KeyError")

    def test_missing_file_with_a_czech_name(self):
        code, _, err = self.run_script("--read", str(self.folder / "chybí-ř.json"), PYTHONIOENCODING="cp1252")
        self.assertEqual(code, 2)
        self.assertIn("chybí-ř.json", err)


class Call(Case):
    def setUp(self):
        super().setUp()
        self.server = ThreadingHTTPServer(("127.0.0.1", 0), Overpass)
        self.server.requests = []
        self.server.answer = (200, json.dumps(station(), ensure_ascii=False))
        thread = threading.Thread(target=self.server.serve_forever, daemon=True)
        thread.start()
        self.addCleanup(self.server.server_close)
        self.addCleanup(self.server.shutdown)
        self.endpoint = f"http://127.0.0.1:{self.server.server_address[1]}/api/interpreter"

    def call(self, *args):
        return self.run_script(*BOX, "--endpoint", self.endpoint, *args)

    def test_one_call_with_only_the_box_and_the_tags(self):
        code, _, err = self.call()
        self.assertEqual((code, err), (0, ""))
        [(headers, form)] = self.server.requests
        self.assertEqual(headers["User-Agent"], "osm-query")
        self.assertEqual(list(form), ["data"])
        box = "(49.5000000,14.5000000,49.6000000,14.6000000)"
        self.assertEqual(
            form["data"][0],
            '[out:json][timeout:80];(node["railway"~"^(switch|railway_crossing|signal|station|halt|stop'
            f'|buffer_stop|derail)$"]{box};way["railway"="rail"]{box};);out body geom;',
        )

    def test_reply_is_saved_in_a_temporary_folder_and_can_be_read_again(self):
        code, out, _ = self.call()
        self.assertEqual(code, 0)
        [path] = self.folder.glob("osm-station-*/reply.json")
        self.assertIn(f"Saved reply: {path.as_posix()}", out)
        self.assertEqual(path.read_bytes().decode("utf-8"), self.server.answer[1])
        self.assertIn(STATION, self.run_script("--read", str(path))[1])

    def test_reply_is_saved_to_the_given_path(self):
        path = self.folder / "Říčany.json"
        self.server.answer = (200, json.dumps(station(), indent=1))
        self.assertEqual(self.call("--save", str(path))[0], 0)
        self.assertEqual(path.read_bytes(), self.server.answer[1].encode("utf-8"))

    def test_http_errors_without_a_retry(self):
        path = self.folder / "old.json"
        for status in (201, 400, 406, 429, 500, 504):
            with self.subTest(status):
                self.server.requests.clear()
                self.server.answer = (status, "busy")
                code, out, err = self.call("--save", str(path))
                self.assertEqual((code, out), (2, ""))
                self.assertIn(f"HTTP {status}", err)
                self.assertEqual(len(self.server.requests), 1)
                self.assertFalse(path.exists())

    def test_bad_reply_is_not_saved(self):
        self.server.answer = (200, json.dumps(station() | {"remark": "runtime error: out of memory"}))
        code, _, err = self.call()
        self.assertEqual(code, 2)
        self.assertIn("out of memory", err)
        self.assertEqual(list(self.folder.iterdir()), [])

    def test_no_server(self):
        code, _, err = self.run_script(*BOX, "--endpoint", "http://127.0.0.1:1/")
        self.assertEqual(code, 2)
        self.assertIn("No result", err)


class Arguments(Case):
    def test_wrong_arguments(self):
        reply_file = self.saved(station())
        for args in (
            (),
            BOX[:3],
            ("49.6", "14.5", "49.5", "14.6"),
            ("49.5", "14.6", "49.6", "14.5"),
            ("nan", "14.5", "49.6", "14.6"),
            ("49.5", "14.5", "91", "14.6"),
            ("a", "14.5", "49.6", "14.6"),
            (*BOX, "--read", reply_file),
            ("--read", reply_file, "--save", "x.json"),
            ("--read", reply_file, "--endpoint", "http://127.0.0.1:1/"),
        ):
            with self.subTest(args):
                code, out, err = self.run_script(*args)
                self.assertEqual((code, out), (64, ""))
                self.assertIn("usage:", err)


if __name__ == "__main__":
    unittest.main()
