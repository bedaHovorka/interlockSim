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
    15: (90, 0), 16: (90, 10), 17: (100, 0), 18: (100, 10),  # more stations
}


def at(point):
    x, y = POINTS[point]
    return {"lat": 49.55 + y / 10000, "lon": 14.55 + x / 10000}


def way(number, nodes, **tags):
    tags = {"railway": "rail"} | {name.replace("__", ":"): value for name, value in tags.items()}
    return {"type": "way", "id": number, "nodes": nodes, "geometry": [at(n) for n in nodes], "tags": tags}


def node(number, **tags):
    tags = {name.replace("__", ":"): value for name, value in tags.items()}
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
        self.server.meanwhile()
        status, text = self.server.answer
        data = text.encode("utf-8")
        self.send_response(status)
        if 300 <= status < 400:
            self.send_header("Location", "/elsewhere")
        self.send_header("Content-Length", str(len(data)))
        self.end_headers()
        self.wfile.write(data)

    def do_GET(self):
        # Only a followed redirect comes here.
        self.server.requests.append((dict(self.headers), {}))
        self.send_error(404)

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
        env |= {"NO_PROXY": "127.0.0.1", "no_proxy": "127.0.0.1"}
        # A proxy that refuses: a fault in the script or in a test cannot reach the public server.
        env |= {"HTTPS_PROXY": "http://127.0.0.1:1", "https_proxy": "http://127.0.0.1:1"} | variables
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

    def test_stations_of_other_modes_are_not_named(self):
        content = station()
        content["elements"] += [
            node(4, railway="station", station="subway", name="Metro kind"),
            node(5, railway="station", subway="yes", name="Metro mode"),
            node(6, railway="halt", station="light_rail", name="Light rail kind"),
            node(11, railway="halt", light_rail="yes", name="Light rail mode"),
            node(12, railway="station", tram="yes", name="Tram mode"),
            node(15, railway="station", station="funicular", name="Funicular kind"),
            node(16, railway="halt", funicular="yes", name="Funicular mode"),
            node(17, railway="station", station="monorail", name="Monorail kind"),
            node(18, railway="halt", monorail="yes", name="Monorail mode"),
            node(13, railway="station", train="yes", subway="yes", name="Přestup"),
            node(14, railway="halt", train="yes", name="Zastávka"),
        ]
        self.assertIn(f"Station: Přestup, Zastávka, {STATION}\n", self.listing(content))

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

    def test_switches_and_crossings_off_the_rail_ways_are_left_out(self):
        content = station()
        content["elements"] += [node(21, railway="switch", ref="T1"), node(23, railway="railway_crossing")]
        content["elements"].append(way(400, [21, 23]) | {"tags": {"railway": "tram"}})
        out = self.listing(content)
        self.assertIn("Switches: 2", out)
        self.assertNotIn("switch T1", out)
        self.assertNotIn("node 23", out)
        self.assertIn("Crossing nodes: 0", out)
        self.assertIn("Left out, on no railway=rail way of the reply: switches: 1, crossing nodes: 1", out)

    def test_counts_are_for_the_whole_box(self):
        self.assertIn("All counts are for the whole box, which can hold several stations.", self.listing(station()))

    def test_track_refs_in_number_order(self):
        refs = ("10", "2", "101a", "1a", "1", "²", "B")
        out = self.listing(reply(*(way(n, [1, 2], railway__track_ref=ref) for n, ref in enumerate(refs))))
        found = [line.split(":")[0].removeprefix("  track ") for line in out.splitlines() if line.startswith("  track ")]
        self.assertEqual(found, ["1", "1a", "2", "10", "101a", "B", "²"])

    def test_switches_in_ref_order(self):
        tags = ({}, {"ref": "10"}, {"ref": "2"}, {"ref": "1"})
        switches = [node(number, railway="switch", **more) for number, more in enumerate(tags, start=1)]
        out = self.listing(reply(*switches, way(1, [1, 2, 3, 4])))
        found = [line.split(",")[0].strip() for line in out.splitlines() if line.startswith("  switch")]
        self.assertEqual(found, ["switch 1", "switch 2", "switch 10", "switch without ref"])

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
        self.assertIn("ways 200 and 201 at 49.5505000 14.5555000", out)
        self.assertIn("Intersections without a common node (check for a mapping error): 1", out)
        self.assertIn("Crossing nodes: 0", out)

    def test_another_level_is_not_a_crossing(self):
        for tags in ({"layer": "1"}, {"bridge": "yes"}, {"tunnel": "yes"}):
            with self.subTest(tags):
                out = self.listing(pair({}, tags))
                self.assertIn("Intersections without a common node (check for a mapping error): 0", out)
                self.assertIn("ways 200 and 201 are on different levels (layer, bridge or tunnel)", out)

    def test_bridge_no_is_the_same_level(self):
        out = self.listing(pair({"layer": "0"}, {"bridge": "no"}))
        self.assertIn("Intersections without a common node (check for a mapping error): 1", out)

    def test_common_node_with_four_legs_and_the_untested_rule(self):
        out = self.listing(reply(way(300, [21, 22, 23]), way(301, [24, 22, 25])))
        self.assertIn("Crossing nodes: 1", out)
        self.assertIn("Intersections without a common node (check for a mapping error): 0", out)
        self.assertIn("node 22, 49.5505000 14.5575000, legs 4, ways 300, 301", out)
        self.assertIn("rule for a true diamond is untested", out)

    def test_tagged_crossing_node(self):
        out = self.listing(reply(node(22, railway="railway_crossing"), way(300, [21, 22, 23]), way(301, [24, 22, 25])))
        self.assertIn("Crossing nodes: 1", out)
        self.assertIn("legs 4, ways 300, 301, railway=railway_crossing", out)

    def test_no_crossing_in_two_parallel_tracks(self):
        out = self.listing(reply(way(1, [1, 2]), way(2, [5, 6])))
        self.assertIn("Crossing nodes: 0", out)
        self.assertIn("Intersections without a common node (check for a mapping error): 0", out)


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
        self.check("<html>", "No result: not a readable Overpass reply: it is not JSON\n")

    def test_not_utf8(self):
        path = self.folder / "reply.json"
        path.write_bytes(b"\xff\xfe")
        code, _, err = self.run_script("--read", str(path))
        self.assertEqual(code, 2)
        self.assertIn("it is not JSON", err)

    def test_no_data_date(self):
        self.check({"elements": station()["elements"]}, "not a readable Overpass reply")

    def test_unexpected_shape_is_no_result(self):
        content = station()
        del content["elements"][3]["geometry"]
        self.check(content, "KeyError")

    def test_fields_that_the_report_needs(self):
        # Element 1 is a switch node, element 3 is a rail way of two nodes.
        faults = (
            (1, "lat", None),
            (1, "lon", "14.5"),
            (1, "id", "2"),
            (1, "tags", []),
            (1, "tags", {"railway": "switch", "ref": 1}),
            (3, "id", "100"),
            (3, "nodes", None),
            (3, "nodes", [1, "2"]),
            (3, "geometry", [at(1)]),
            (3, "geometry", [at(1), None]),
            (3, "geometry", [at(1), {"lat": 49.5}]),
            (3, "geometry", [at(1), {"lat": float("nan"), "lon": 14.5}]),
            (3, "tags", {"railway": "rail", "name": 5}),
        )
        for index, field, value in faults:
            with self.subTest((index, field, value)):
                content = station()
                content["elements"][index][field] = value
                self.check(content, "not a readable Overpass reply")
        for index, field in ((1, "lat"), (1, "lon"), (3, "nodes")):
            with self.subTest((index, field)):
                content = station()
                del content["elements"][index][field]
                self.check(content, "not a readable Overpass reply")

    def test_missing_file_with_a_czech_name(self):
        code, _, err = self.run_script("--read", str(self.folder / "chybí-ř.json"), PYTHONIOENCODING="cp1252")
        self.assertEqual(code, 2)
        self.assertIn("No result: cannot read", err)
        self.assertIn("chybí-ř.json", err)
        self.assertNotIn("Error", err)


class ControlCharacters(Case):
    DIRTY = "a\x1b[2J\nb\x9b\u2028c"
    CLEAN = "a?[2J?b??c"

    def test_in_the_listing(self):
        out = self.listing(
            reply(
                node(1, railway="station", name=self.DIRTY),
                node(2, railway="switch", ref=self.DIRTY, railway__switch=self.DIRTY),
                way(100, [1, 2], name=self.DIRTY, usage=self.DIRTY, service=self.DIRTY, maxspeed=self.DIRTY),
                way(101, [2, 3], railway__track_ref=self.DIRTY),
            )
            | {"osm3s": {"timestamp_osm_base": self.DIRTY}}
        )
        self.assertNotIn("\x1b", out)
        self.assertNotIn("\x9b", out)
        self.assertNotIn("\u2028", out)
        for text in ("Data date: ", "Station: ", "switch ", "track ", "name=", "usage=", "service=", "maxspeed="):
            self.assertIn(text + self.CLEAN, out)

    def test_in_the_remark(self):
        code, _, err = self.run_script("--read", self.saved(station() | {"remark": self.DIRTY}))
        self.assertEqual((code, err), (2, f"No result: Overpass remark: {self.CLEAN}\n"))


class Output(Case):
    def check(self, stdout):
        done = subprocess.run(
            [sys.executable, SCRIPT, "--read", self.saved(station())],
            check=False,
            stdout=stdout,
            stderr=subprocess.PIPE,
            encoding="utf-8",
            timeout=60,
        )
        self.assertEqual(done.returncode, 2, done.stderr)
        self.assertIn("the output cannot be written", done.stderr)
        self.assertNotIn("Traceback", done.stderr)
        self.assertNotIn("Exception ignored", done.stderr)

    def test_closed_pipe(self):
        read_end, write_end = os.pipe()
        os.close(read_end)
        self.addCleanup(os.close, write_end)
        self.check(write_end)

    @unittest.skipUnless(os.path.exists("/dev/full"), "no /dev/full on this system")
    def test_full_device(self):
        with open("/dev/full", "wb") as full:
            self.check(full)


class Call(Case):
    def setUp(self):
        super().setUp()
        self.server = ThreadingHTTPServer(("127.0.0.1", 0), Overpass)
        self.server.requests = []
        self.server.meanwhile = lambda: None  # what happens to the disk during the call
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

    def test_missing_folder_of_the_save_path_is_created(self):
        path = self.folder / "a" / "b" / "reply.json"
        code, _, err = self.call("--save", str(path))
        self.assertEqual((code, err), (0, ""))
        self.assertEqual(path.read_bytes(), self.server.answer[1].encode("utf-8"))

    def test_unusable_save_path_is_refused_before_the_call(self):
        file = Path(self.saved("old"))
        for path in (self.folder, file / "reply.json"):
            with self.subTest(path):
                code, out, err = self.call("--save", str(path))
                self.assertEqual((code, out), (64, ""))
                self.assertIn("--save", err)
        self.assertEqual(self.server.requests, [])
        self.assertEqual(file.read_text(encoding="utf-8"), "old")

    def test_the_check_of_the_save_path_leaves_no_file(self):
        self.server.answer = (500, "busy")
        self.assertEqual(self.call("--save", str(self.folder / "new.json"))[0], 2)
        self.assertEqual(list(self.folder.iterdir()), [])

    def test_wait_before_the_next_call(self):
        for status, wait in ((429, True), (504, True), (500, False)):
            with self.subTest(status):
                self.server.answer = (status, "busy")
                self.assertEqual("wait before the next call" in self.call()[2], wait)

    def test_bad_reply_is_not_saved(self):
        self.server.answer = (200, json.dumps(station() | {"remark": "runtime error: out of memory"}))
        code, _, err = self.call()
        self.assertEqual(code, 2)
        self.assertIn("out of memory", err)
        self.assertEqual(list(self.folder.iterdir()), [])

    def test_bad_reply_leaves_the_old_file(self):
        path = Path(self.saved("old", "old.json"))
        content = station()
        del content["elements"][1]["lat"]
        self.server.answer = (200, json.dumps(content))
        code, _, err = self.call("--save", str(path))
        self.assertEqual(code, 2)
        self.assertIn("not a readable Overpass reply", err)
        self.assertEqual(path.read_text(encoding="utf-8"), "old")

    def test_save_replaces_the_file_in_one_step(self):
        path = Path(self.saved("old", "old.json"))
        other = self.folder / "other-name.json"
        os.link(path, other)
        self.assertEqual(self.call("--save", str(path))[0], 0)
        # A write into the old file would show here too, and a failed one would destroy it.
        self.assertEqual(other.read_text(encoding="utf-8"), "old")
        self.assertEqual(path.read_text(encoding="utf-8"), self.server.answer[1])
        self.assertEqual(sorted(self.folder.iterdir()), [path, other])

    @unittest.skipIf(os.name == "nt", "a symbolic link needs a privilege on Windows")
    def test_save_through_a_symbolic_link(self):
        target = Path(self.saved("old", "target.json"))
        link = self.folder / "link.json"
        link.symlink_to(target)
        self.assertEqual(self.call("--save", str(link))[0], 0)
        self.assertTrue(link.is_symlink())
        self.assertEqual(target.read_text(encoding="utf-8"), self.server.answer[1])

    def test_save_fails_after_the_call(self):
        gone = self.folder / "gone"
        taken = self.folder / "taken.json"
        for path, meanwhile in ((gone / "reply.json", gone.rmdir), (taken, taken.mkdir)):
            with self.subTest(path):
                self.server.meanwhile = meanwhile
                code, out, err = self.call("--save", str(path))
                self.assertEqual((code, out), (2, ""))
                self.assertIn(f"No result: cannot save {path.as_posix()}", err)

    @unittest.skipUnless(hasattr(os, "mkfifo"), "no FIFO on this system")
    def test_fifo_as_save_path(self):
        path = self.folder / "pipe"
        os.mkfifo(path)
        code, _, err = self.call("--save", str(path))
        self.assertEqual(code, 64)
        self.assertIn("not a regular file", err)
        self.assertEqual(self.server.requests, [])

        late = self.folder / "late"
        self.server.meanwhile = lambda: os.mkfifo(late)
        code, _, err = self.call("--save", str(late))
        self.assertEqual(code, 2)
        self.assertIn("cannot save", err)
        self.assertTrue(late.is_fifo())

    def test_redirect_is_not_followed(self):
        for status in (301, 302, 303, 307, 308):
            with self.subTest(status):
                self.server.requests.clear()
                self.server.answer = (status, "")
                code, out, err = self.call()
                self.assertEqual((code, out), (2, ""))
                self.assertIn(f"HTTP {status}", err)
                self.assertEqual(len(self.server.requests), 1)

    def test_no_server(self):
        code, _, err = self.run_script(*BOX, "--endpoint", "http://127.0.0.1:1/")
        self.assertEqual(code, 2)
        self.assertIn("No result", err)


class Arguments(Case):
    def test_endpoint_must_be_http(self):
        reply_url = Path(self.saved(station())).as_uri()
        for endpoint in (reply_url, "ftp://127.0.0.1/", "127.0.0.1:1", "data:,x", " http://127.0.0.1:1/"):
            with self.subTest(endpoint):
                code, out, err = self.run_script(*BOX, "--endpoint", endpoint)
                self.assertEqual((code, out), (64, ""))
                self.assertIn("http://", err)

    def test_box_of_the_allowed_size(self):
        # Port 1 refuses the connection: code 2 says that the arguments were accepted.
        for box in (("49.52", "14.56", "49.65", "14.72"), ("49.5", "14.5", "49.7", "14.7")):
            with self.subTest(box):
                self.assertEqual(self.run_script(*box, "--endpoint", "http://127.0.0.1:1/")[0], 2)

    def test_wrong_arguments(self):
        reply_file = self.saved(station())
        dead = ("--endpoint", "http://127.0.0.1:1/")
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
            ("49.5", "14.5", "49.71", "14.6", *dead),
            ("49.5", "14.5", "49.6", "14.71", *dead),
            ("--read", ""),
            (*BOX, "--endpoint", ""),
            (*BOX, "--save", "", *dead),
        ):
            with self.subTest(args):
                code, out, err = self.run_script(*args)
                self.assertEqual((code, out), (64, ""))
                self.assertIn("usage:", err)


if __name__ == "__main__":
    unittest.main()
