# Real stations from OpenStreetMap

How to read the track plan of a real station from OpenStreetMap (OSM), what the data cannot tell, and the first comparison
of one of our networks with its real station. For the agents `railway-civil-engineer` and `station-dispatcher` (#1945).

Use it to compare a network with the real station, or to propose a real station for a scenario. OSM is a source for
people, not an input of the program.

## Limits: read these first

- **No routes, no flank protection, no locking.** OSM also has no conflicting routes, overlaps, limits of track circuits
  or clearance points. A design derives or assumes them, says so, and the `railway-civil-engineer` checks it.
- **A second source is needed**, best the official data or plan of SŽ (Správa železnic, the Czech infrastructure
  manager). Volunteers map OSM: positions are drawn by hand and speeds can be old. What no second source supports is
  marked "not confirmed".
- **Licence ODbL.** Write "© OpenStreetMap contributors, ODbL" with the data date at everything that is derived. Before
  a derived file is published, check the share-alike rule of the licence.
- **In this repository:** only counts and our own words. Commit no saved reply and no layout XML that is derived from OSM.

## Recipe

### 1. Get the data: one call, then work offline

`scripts/osm_station.py` sends the query, saves the reply and lists the switches, tracks and crossings.

    python3 scripts/osm_station.py SOUTH WEST NORTH EAST --save /tmp/my-station/reply.json
    python3 scripts/osm_station.py --read /tmp/my-station/reply.json

| Part | Meaning |
|---|---|
| `SOUTH WEST NORTH EAST` | The box in decimal degrees, each side at most 0.2 |
| `--save PATH` | Where the reply goes. A missing folder is created. Without it, the script makes a new temporary folder and prints the path |
| `--read PATH` | Work on a saved reply, without a call. Takes no box, `--save` or `--endpoint` |
| `--endpoint URL` | Another Overpass server |
| Exit code | 0 done, 2 no result (no full reply, no rails in the box, or a file or the output cannot be written), 64 wrong arguments |

An empty value of an option, a box that is too large and a `--save` path that cannot be written end with 64 before any
call.

- **Take a tight box**: from the first to the last switch of the station, with a small margin. The box of the first
  version of this recipe was about 14 km by 12 km and held several places. Find the station by its coordinates, because
  its name can be missing: take them from the station's Wikipedia article or from openstreetmap.org. You do not know the
  first and last switch before the call, so start with a box of about 1 km by 1 km along the tracks and check the edges.
- **Not too tight.** A box edge can cut a throat. Count the line tracks that leave the station against the second source:
  if one is missing, each count is only a lower bound.
- **A dense box is slow.** With many thousand track pieces (a large city), the list of tracks that cross takes minutes
  and prints nothing meanwhile. The reply is saved before that; use `--save` for a dense box, so that you know where it is.
- **One call per station, no loops.** Only if the box cut the station, make one second call with a corrected box; then
  report what is still cut as a lower bound. The public server is shared. After error 429 or 504, wait before the next call.
- **Only the box and the tags are sent.** Never add a project or personal name.
- The first line of the output has the data date. Copy it into the text that uses the data.

### 2. Tags

| Thing | Tags |
|---|---|
| Switch | Node `railway=switch`, number in `ref`, kind in `railway:switch` (`default`, `wye`, `three_way`, `single_slip`, `double_slip`), turnout side in `railway:turnout_side` (`left` or `right`). Turnout side and normal position are often missing |
| Track | Way `railway=rail`; `usage=main`; `service=siding`, `yard` or `crossover`; track number in `railway:track_ref` |
| Speed | `maxspeed`. A crossover way has its own speed |
| Signal | Node `railway=signal`, name in `ref`; `railway:signal:main`, `railway:signal:combined` (main and distant in one) and, in Czech data, `railway:signal:combined_repeated` are on main signals. The wiki calls the last one a duplicated signal, but at Praha hl.n. it is on real intermediate signals, so check `ref` and the `:function` and `:states` tags. `railway:signal:shunting` is a shunting signal. Many signals have a name but no kind |
| Direction of a signal | `railway:signal:direction`: `forward` is for trains that run in the node order of the way, `backward` against it, `both` for both (OSM wiki). *Not tested by us* |
| End of track | Node `railway=buffer_stop` |
| Derailer | Node `railway=derail` |
| Platform | `railway=platform` or `public_transport=platform`. *Not tested*; the script does not ask for it |

The script lists the names of stations and halts, the switches, the tracks and the crossings. It names stations of
the regular railway only: it leaves out a station or halt that is tagged as metro, light rail, tram, funicular or
monorail and has no `train=yes`. So a railway station with such a tag and without `train=yes` is missing too, and no
line says so: look for it in the saved JSON file. The query also asks for signals, stops, buffer stops and derailers:
they are in the saved reply, but not in the list: search the saved JSON file for their tags. The script also gives no
count of line tracks: follow the ways that leave the station box.

### 3. Topology

- `nodes` and `geometry` of a way have the same order. A switch belongs to a way if its node is in `nodes`.
- **Legs** (the script prints them): the end of a way counts 1, the middle of a way 2. A normal switch has 3 legs; a
  single or double slip and a `three_way` switch have 4. A switch at a box edge or at a mapping gap can show fewer.
- **Which two legs are straight** is not in the list. Judge it from the angle; `usage=main` helps only on the running line. *Not tested.*
- **Two crossovers** have four switches with 3 legs each, no common node and no intersection.
- **A diamond crossing** is a common node with 4 legs that is not a `railway=switch`, normally `railway=railway_crossing`. At Praha hl.n. all ten such
  nodes have 4 legs, but no second source confirms them.
- **Tracks that meet without a common node**: on one level the script lists them in a count of their own, to check for a
  mapping error; they are not in the count of crossing nodes. With a different `layer`, `bridge` or `tunnel` it lists them
  under "Not crossings".

### 4. Traps

- **A neighbour station in the box.** All counts are for the whole box. Station names, switch numbers and track numbers
  repeat. The script puts all ways
  with one `railway:track_ref` into one line, so track 1 of two stations looks like one track. If a smaller box cannot
  separate the stations, split the saved reply by connected tracks: keep the ways that hang together with one known switch.
- **Trams.** `railway=switch` is also a tram switch. The script leaves out a switch or a diamond crossing that lies on
  no `railway=rail` way of the reply, so also one on a closed or removed track, and prints how many. A node tagged
  `railway=railway_crossing` on a rail way is listed also with 2 legs: the other track is then not in the reply, for
  example a tram track.
- **Not every `railway:track_ref` is a station track.** At Praha hl.n. the short pieces between switches have a value too,
  with a capital letter at the end, and so have the tracks of the open line.
- **`service=siding` is not our siding.** At Praha hl.n. OSM gives it to most through platform tracks, which SŽ lists
  as main tracks. Take the kind of a track from the second source.
- **The grid is not a map.** Our layouts need simplified lengths and their own names.

### 5. Second source

Official data of SŽ that opened without a login on 2027-01-01:

| Source | Has | Has not |
|---|---|---|
| [railML export of the network](https://provoz.spravazeleznic.cz/Portal/ViewArticle.aspx?oid=2276482) | For each station the names, kinds and lengths of its tracks, and its line tracks | Switches, signals, crossings, connections between station tracks |
| [Service facilities](https://provoz.spravazeleznic.cz/Portal/ViewArticle.aspx?oid=2308885), list of stabling tracks | Number, length and electrification of each stabling track | All other tracks |

In the railML export a station has the ID `CZ` with the first five digits of its station code; the code is the OSM tag
`railway:ref` of the station node. Neither page showed a licence, so use them for a check and commit only counts and your
own words. Czech Wikipedia is the next choice, for counts only.

## First comparison: Praha hlavní nádraží

Done on 2027-01-01 by the `railway-civil-engineer`; all OSM numbers were counted again on 2027-01-02 from a new reply.
© OpenStreetMap contributors, ODbL; data date 2027-01-02T02:48:51Z.

**Our network:** `praha-hlavni-nadrazi-station.xml` (`BuiltinNetworks.PRAHA_HLAVNI_NADRAZI_STATION_XML`), the network of the
`prahaHlavniNadrazi` examples. It says itself that it is not the real station plan.

**How the OSM numbers were made.** One call with the box 50.0780 14.4310 50.0880 14.4430. Only the regular railway of
Praha hl.n. is counted. The box also holds Praha Masarykovo nádraží, and the two stations are so close that no box
separates them. So the numbers below count only the `railway=rail` ways that hang together with the switches of
Praha hl.n.: of the 97 switches in the list of the script, 87 belong to Praha hl.n. and 10 to Masarykovo nádraží.

**Second sources**

- SŽ railML export, file of 2026-12-08, valid 2026-12-13 to 2027-12-11; and the SŽ list of stabling tracks, read
  2027-01-02. They confirm tracks.
- [Czech Wikipedia, *Praha hlavní nádraží*](https://cs.wikipedia.org/wiki/Praha_hlavn%C3%AD_n%C3%A1dra%C5%BE%C3%AD),
  version of 2026-11-22: counts only.
- No official track plan was found in the open. The plan that Wikipedia cites (SŽ, October 2021) has no link there, and the
  plan of the station at SŽ shows only rooms of the building.

| | Our network | OSM | Second source | State |
|---|---|---|---|---|
| Named station tracks | 9 | All 44 names of SŽ are present | SŽ: 44 (36 main tracks, 8 sidings) | Confirmed |
| Through lines beside each other, throat to throat | 9 (8 platform tracks and a bypass) | 15 | SŽ: 30 of the track names pair into 15 lines (our reading of the names; 3a is left over). Wikipedia: 17 through tracks | 15 supported by SŽ; the difference to 17 is open |
| Dead-end tracks | 0 | 13 with a buffer stop | SŽ has the same 13 tracks, 8 as sidings and 5 as main tracks, but does not say that they end. Wikipedia: 5 | 5 dead-end main tracks supported |
| Line tracks, north | 4, and a bypass | 2 (the other two start outside the box) | SŽ: 4 (2 to Libeň, 2 to Vítkov) | Confirmed by SŽ |
| Line tracks, south | 5, and a bypass | 6 | SŽ: 6 (2 to Vyšehrad and Smíchov, 4 to Vršovice) | Confirmed |
| Switches | 50, all simple | At least 87: 77 simple and 10 double slips; no single slip | None | **Not confirmed** |
| Diamond crossings | 0 | 10 | None | **Not confirmed** |
| Connections in the throats | Own design | Not compared | None | **Not confirmed** |
| Platforms | Not modelled as objects | Not asked for | Wikipedia: 9 platforms, 16 edges | Counts only |

"At least" for the switches: the north-east corner of the box cuts the throat before all four line tracks are reached.

### What is different

None of these is a fault: the README and the network file state the simplification. They matter when a scenario or a result
is called "real".

1. **Most real through lines are two tracks one behind the other.** By our reading of the SŽ names, each of the 15 lines
   has two named main tracks. These 30 and the 5 dead-end main tracks leave one of the 36 main tracks: 3a. In OSM it
   lies between two switches at the south end of the station, so it is not counted as a line. In OSM, 14 of the 15 lines
   have a pair of intermediate main signals (*cestová návěstidla*) near the middle, one for each direction. The line of
   tracks 34a and 34 has no such pair: there a switch to a dead-end track lies between the two. No second source confirms
   the signals. Two short trains can stand in one line, one behind the other. Our station track is one block for one train.
   This is the largest difference for a dispatcher: the real station holds more trains than its number of through lines
   says.
2. **Nothing ends in our station.** Five real main tracks end at a buffer (ends from OSM). Our trains always run through, see
   "Turnarounds" in [PRAHA_PEAK_TIMETABLE.md](PRAHA_PEAK_TIMETABLE.md).
3. **The line to Vršovice has four tracks, ours has three** (`S-Vrs-1` to `S-Vrs-3`). North and the line to Smíchov have the
   right number.
4. **The two bypasses** (`N-Bypass`, `S-Bypass`) match no line track of SŽ. This agrees with the timetable document, which
   calls them fictional.
5. **Double slips and diamonds.** The network format has neither. In OSM the real throats use both. Our judgment: they need
   less length and have other conflicts between routes than ours. Our network has no crossing tracks, see
   [INTERLOCKING_SCOPE_LIMITATIONS.md](INTERLOCKING_SCOPE_LIMITATIONS.md), section B6.

### What this comparison does not show

- If a route of our network exists in the real station. No source read here has routes.
- Which switches protect the flank of a route, and how the station locks them.
- Lengths: our blocks are model values and were not compared.
- The use of tracks by trains.
