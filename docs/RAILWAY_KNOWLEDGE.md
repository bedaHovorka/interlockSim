# Railway knowledge

Shared memory of the agents `railway-civil-engineer` and `station-dispatcher`: what both need to judge a run, a GUI or a layout. State:
2026-12-30.

## How to use it

- Cite a fact by its number ("K12"). A number is never used again for another fact.
- **Each fact has a mark.**

| Mark | Meaning |
|---|---|
| *documented* | A source and its article stand behind it, and the article itself was read. The validity is in the source table |
| *practice* | How dispatchers usually work, judged by the agents. No written rule was found |
| *assumption* | Our own choice, for example a number or a weight. It can be wrong |
| *historical* | True for old equipment or an old edition. Never a rule of today |

- **Who changes it.** The `railway-civil-engineer` owns the facts. Everybody else proposes a change in a report.
- **Two worlds.** What the simulator does is described in [INTERLOCKING_SCOPE_LIMITATIONS.md](INTERLOCKING_SCOPE_LIMITATIONS.md), and this
  file never overrides it: a deliberate simplification is no fault. The other way round, the simulator never proves a real rule.
- **Own summaries only.** SŽ (Správa železnic, the Czech infrastructure manager) forbids passing its regulations on. Write links, article
  numbers and own words here, never copied text.
- This file serves a simulator. Never run a real railway by it.

## Sources

"Articles read" means that only the articles cited below were read, not the whole document.

| Source | Valid | Read on 2026-12-30 |
|---|---|---|
| **D1**: [SŽ D1, traffic and signalling regulation, with changes 1 and 2](https://provoz.spravazeleznic.cz/Portal/Show.aspx?oid=2365411) ([page](https://provoz.spravazeleznic.cz/Portal/ViewDirective.aspx?oid=2255429)) | From 2025-12-14, change 2 from 2026-12-13 | Contents, articles read |
| **Z1**: [SŽ Z1, operation of interlocking and block equipment, with change 1](https://provoz.spravazeleznic.cz/Portal/Show.aspx?oid=2303679) ([page](https://provoz.spravazeleznic.cz/Portal/ViewDirective.aspx?oid=2186332)) | From 2024-07-01, change 1 from 2025-12-14 | Contents, articles read |
| **D7**: [SŽ D7, operational traffic control](https://provoz.spravazeleznic.cz/Portal/Show.aspx?oid=2304485) | From 2025-12-14 | Article 10 only |
| **ZTP**: ZTP 5/2000 "JOP IV", basic technical requirements for the JOP ([copy](https://vrtky.cz/documents/50004227/50157646/ZTP+5_2000+JOP/710f52ed-e077-426b-ba55-d59ebea964ce)) | Update of 2006-10-26 | Articles read, from this copy. The [address at SŽ](https://www.spravazeleznic.cz/documents/50004227/50157646/ZTP+5_2000+JOP/710f52ed-e077-426b-ba55-d59ebea964ce) did not open (certificate error). A newer edition or a supplement can exist |
| [SŽ D3, simplified traffic control](https://provoz.spravazeleznic.cz/Portal/ViewDirective.aspx?oid=1959774) | From 2022-07-01 | Not read |
| SŽ čj. 51861/2024-SŽ-GŘ-O14, release times | As cited in INTERLOCKING_SCOPE_LIMITATIONS.md, B1 | Not read |
| [SŽDC D1 with changes 1 to 4](https://profesis.ckait.cz/wp-content/uploads/2020/07/szdc-d1.pdf) | *historical*: from 2013-07-01, change 4 from 2018-06-10 | Article 38 only; replaced by D1 above |
| Manuals of ESA 11 and other makes | - | None found in the open |

Local station rules (ZDD, "basic traffic documentation") complete D1 for each station: which routes exclude each other, who checks what,
how early shunting must stop. For our layouts there are none, so such a value is always an *assumption*.

## Terms and setting a route

- **K1** *documented* (D1 art. 12): a passing loop (*výhybna*) is an operating point with switches where trains can cross and overtake. A
  station can do the same and also has a defined range of transport services. Rules for stations hold for passing loops too.
- **K2** *documented* (D1 art. 24): a route (*jízdní cesta*) is a train route or a shunting route. A variant route has the same start and
  end as the basic route but runs over other switches.
- **K3** *documented* (D1 art. 343): a train route starts at the entry signal, or at the rear of a train that stands complete in the
  station. It ends among others at the next main signal at stop, or level with the opposite entry signal.
- **K4** *practice*: crossing means two trains in opposite directions, overtaking means two in the same direction.
- **K5** *documented* (D1 art. 345, 346): before a train may run, the dispatcher makes sure that disturbing shunting has stopped, that the
  route is free (*Volnost jízdní cesty*, also at the fouling points), and that the switches lie correctly and are secured. The switches
  that give flank protection belong to this, not only those under the train.
- **K6** *documented* (D1 art. 345): an electric interlocking that detects vehicles proves the free route by itself. If it does not work
  correctly, the dispatcher must check as in a failure.
- **K7** *documented* (D1 art. 210): flank protection is direct (a switch or derailer turned away) or indirect (a signal at stop). The
  simulator locks no flank switches (limitation B2).
- **K8** *practice*: the order in the interlocking is free route, switches, route lock (*Závěr*), then the signal clears (*postaveno a
  volno*). A signal never clears first. Behind the train the sections release one after another.
- **K9** *documented* (D1 art. 82, Z1 2.1.1.9): signals must be operated early enough that no train slows down or stops without a reason.
  This is the written basis for the finding "too late".
- **K10** *documented* (D1 art. 351): the local rules name the routes that exclude each other. If two entries at once are not allowed, the
  train with the worse start from its entry signal normally goes first. A second train whose route touches the continuation of the first
  may run only after the first has stopped.
- **K11** *documented* (D1 art. 353): entry into an occupied track is either planned in the timetable or an exception that the situation
  makes necessary; the driver knows about it and runs on sight. For a routine crossing it is a wrong decision (*practice*).
- **K12** *practice*: a safe refusal changes nothing in the yard, keeps the signal at stop and names the condition that is missing. A
  refused request is normal work, not a fault. The same request repeated without any change is poor work.

## Normal order of work

- **K13** *documented* (D1 art. 342, D7 art. 10): the dispatcher follows the positions of the trains all the time, looks ahead, and learns
  the lengths of trains that will cross or overtake in good time.
- **K14** Arrival, *practice*: (1) know which train comes and when, (2) choose the track by length, stop, next departure and the other
  trains, (3) stop disturbing shunting, (4) set the entry route before the train has to brake, (5) see that the train is in complete and
  the switch area is free, (6) only then use the switches for the next route.
- **K15** *documented* (D1 art. 307): staff report "train in complete" only when its end is known and it has cleared the rear fouling
  point by about 20 m. A train that hangs over the fouling point blocks the neighbour track.
- **K16** *documented* (D1 art. 372): the track of an arriving train may not be changed while its signal shows proceed. The signal goes
  back to stop first, under the conditions of K22.
- **K17** Crossing in a passing loop, *practice*: decide early where to cross. Let the train that stops enter first, on the side track.
  When it is in complete and the throat is free, let the other one pass on the straight track. Then let the waiting train out, when the
  line behind the passing train is free and the line direction is right.
- **K18** *documented* (D1 art. 372): when one train stops and one passes, the passing train gets the main track or the track with the
  smallest speed loss.
- **K19** *practice*: never fill the last free track of a loop if a train from the other side then has no way in or out. Two trains that
  each need the track of the other are a deadlock made by the dispatcher, not bad luck.
- **K20** Departure, *practice*: the line section is free, the line direction is ours (K33), the time has come, and the exit route is set
  shortly before, not many minutes earlier when others need the switches. *Documented* (D1 art. 287): a passenger train may not leave
  before its published time, with few exceptions.

## Cancelling a route

- **K21** *documented* (Z1 2.1.2): a train route is cancelled only when really needed (changed plan, failed vehicle, mistake). Entry route
  or route through: the dispatcher knows for sure that the train is not yet between the signal and the place from where its distant signal
  can be seen. Departure route: the train stands and will not move off. If the position of the train is not known, the route stays. The
  only exception is to avert imminent danger.
- **K22** *documented* (D1 art. 82): a proceed signal may go to stop, or to a lower speed, only if the train stands and its driver knows
  and has confirmed, or if the driver can still obey the change. In danger it may change at any time, and the driver is told at once. The
  text lists the two conditions; reading them as "one or the other" is our interpretation.
- **K23** *documented* (Z1 8.1.9.2), for relay interlocking: with a full route lock the release takes 3 minutes for a train route and 1
  minute for a shunting route; before the full lock it takes 5 seconds. Limitation B1 cites 180, 202 and 60 seconds from another document.
  The simulator has no such timer (#1503). It keeps sections that a train may still enter, with a booking window of 1 second, and
  completes a deferred cancel by itself (#1664).
- **K24** *assumption*: the simulator has no distant signals as objects. "The train is approaching" (#1939) therefore needs a distance of
  our own, best the braking distance plus a reserve. The real counterpart is the approach section in front of the signal, which also
  decides how a route is cancelled (*documented*, ZTP 2.1.10).

## What an operator sees on a JOP

JOP (*jednotné obslužné pracoviště*) is the uniform computer workplace of a dispatcher.

- **K25** *documented* (ZTP 3.1, 3.2.9), track section on a black background: **grey** free without a route, **green** free and locked for
  a train route, **white** free and locked for a shunting route, **red** occupied. Also light turquoise: locked, kind unclear after a
  short failure of the detection; blue: handed over to local operation; dark violet: no communication. A brown background marks a track
  closure. Flashing means that an emergency release is running.
- **K26** *documented* (ZTP 3.2.7), main signal: grey stop, green proceed, white shunting permitted, flashing white call-on, red blocked
  at stop. So red on a JOP signal is a block by the operator, not the normal stop.
- **K27** *documented* (ZTP 2.1.7, 2.12): route commands go through a queue of 10 to 15 places in the order of their entry. A command that
  cannot run waits at the front and holds the ones behind it. A new command can be put in front.
- **K28** *documented* (ZTP 2.1.7, 2.12.1): the name of the blocking condition stands beside the waiting command. Grey text: it clears by
  itself, for example a conflicting route in use. Yellow text: the operator must take note of it, for example a warning tag, a closure or
  a set delay. This is the model for #1937.
- **K29** *documented* (ZTP 2.1.6): a command that the interlocking cannot fully check (emergency or confirmation command) needs a typed
  sequence and is recorded.
- **K30** *documented* (ZTP 2.1.13): alarms by importance: a dangerous fault sounds until it is confirmed, another fault gives a short
  tone, call-on sounds all the time, a request (for example for line consent) sounds until the operator reacts.
- **K31** *documented* (ZTP 2.1.10): the train number is shown at the track. The number of an approaching train turns red when it enters
  the approach section and the entry signal does not yet allow the entry. On a JOP this is the sign that the dispatcher is late.
- **K32** *practice*: an operator screen must answer without a click: where is each train, which routes are locked, what waits and why,
  what is out of use.

## Line between stations

- **K33** *documented* (D1 art. 322, for the semi-automatic block): on a line used in both directions, only the station that holds the
  line consent (*traťový souhlas*) and has a free line section can clear its exit signal.
- **K34** *documented* (Z1 13.2.1, 15.2.1): the consent can change only while the line is free. With the automatic block the station that
  wants to send asks and the other one gives; with the relay semi-automatic block the other one gives it, and only the giver can take it
  back. In some installations it changes by itself with the exit route.
- **K35** *documented* (D1 art. 312): without a working block, trains are offered and accepted by telephone. No train leaves before it is
  accepted, and none is offered while a train of either direction is still on that line track.
- **K36** *documented* (D1 art. 328, 331): with an automatic block or an automatic block post, a train held at the entry signal for more
  than 10 minutes is reported to the station behind it. After an irregularity the dispatcher lets following trains go so that they do not
  pile up on the line.
- **K37** *assumption*, for Goal 12: two dispatcher agents need a request, an answer and one holder of the consent at any time. The
  interlocking must enforce it; an agreement in words is not enough.

## Delay and priority

- **K38** *documented* (D1 art. 285), simplified order: special trains in the public interest; fast expresses and fast trains above 140
  km/h with certain international freight expresses; other expresses and fast trains with certain international freight trains; semi-fast
  (*spěšný*); stopping (*osobní*); other freight; light engines; service trains; trains in left-over capacity.
- **K39** *documented* (D1 art. 285): within one rank the faster train goes first, then the more delayed one, then the one on time, last
  the early one. A lower but faster train may go first if the higher one follows closely.
- **K40** *documented* (D1 art. 287, D7 art. 10): with delays the aim is that the delay goes down while safety stays. A lower train is
  held in time if it would hinder a delayed higher one. The dispatcher looks at real positions, not only at reports.
- **K41** *documented* (D7 art. 10): a train waits for a connection beyond the normal waiting time only if the operator of the train asked
  for it at least 10 minutes before the departure; a later request may be refused.
- **K42** *practice*: priority does not mean "always first". A short crossing now can cost less than a long wait for a better train that
  is still far away. Priority never overrides a missing route condition.
- **K43** *assumption*: when we compare runs, delay that a train brought with it is counted apart from delay made in our station.

## Faults and closures

- **K44** *documented* (D1 art. 422): on visible damage the dispatcher stops traffic on that part at once and reports it.
- **K45** *documented* (D1 art. 421, 428): a closed station track is protected so that no route onto it can be set by accident, for
  example by a closure tag or locked switches. It may be closed only when no vehicle stands on it that does not belong to the work. So in
  the model a closure must be refused by the interlocking, not only named in a prompt (#1491).
- **K46** *documented* (D1 art. 430): traffic returns only after the responsible person has reported the track free and fit for use, with
  possible restrictions.
- **K47** *documented* (D1 art. 60, Z1 2.2.3): if a switch does not move, first find out why (wrong operation, an obstacle, a fault). It
  is reported to the traffic controller when trains get delayed.
- **K48** *documented* (D1 art. 138, 139): call-on (*přivolávací návěst*) lets a train pass a signal that cannot be cleared, on sight (at
  most 40 km/h, D1 art. 23). Using it while the signal could be cleared normally counts as misuse. It is no tool against delay.
- **K49** *practice*: a train that fails on its route (#1492): keep the others out of its sections, release what it does not need, take
  the others around it, tell the neighbour, then plan its removal.

## Who is responsible

- **K50** *documented* (D1 art. 31, D7 art. 10): the dispatcher (*výpravčí*) organises traffic in his station and the line sections next
  to it, including the order of trains. A line dispatcher (*traťový dispečer*) does the same for a remotely controlled area. The traffic
  controller (*provozní dispečer*) works on a larger area and can change the order.
- **K51** *documented* (D1 art. 31, 32): the driver belongs to the train operator. A signaller sets routes at a signal box for the
  dispatcher.
- **K52** *practice*: the interlocking prevents a dangerous route but does not plan. The dispatcher plans but cannot overrule it in normal
  work. In interlockSim the LLM has the seat of the dispatcher. A refusal because of an occupied section, a locked switch or a conflicting
  route is the interlocking at work; a stale or malformed command is refused by the program. The simulator does not prevent every
  dangerous pair: in our drawing of Červený Újezd it can grant both crossing diagonals of a scissors crossover (limitation B6). The real
  station has no such crossing, and #1540 will correct the drawing and add the missing rule. Report such a pair to the
  `railway-civil-engineer`.

## A good and a poor shift

For the mode "shift review". All lines are *practice* unless marked. A finding is an opinion: no pass mark, no statement on safety.

- **K53** **Good:** few commands, each with a purpose. Routes are ready before the train has to brake. The crossing is decided before both
  trains are close. After a disturbance the plan changes once and then holds.
- **K54** **Too late:** a train slows down or stands although its route could have been set earlier (K9, K31). Ask first if the route was
  really free at that time; if not, the wait is no fault of the dispatcher.
- **K55** **Too early:** a route is set long before the train needs it and blocks another train meanwhile.
- **K56** **Needless:** a route is set and cancelled without a train, the same request is repeated without a change (K12), or the track is
  changed without gain. A cancel in front of an approaching train is more than needless (K21).
- **K57** **Wrong order:** a lower train goes first and holds a higher one without a gain for the traffic (K38, K39), or the last free
  track is filled (K19).
- **K58** **Waiting without a reason:** a train stands, its route is free, no condition is missing, and nobody asks for it. Silence is a
  decision too, so look for it.
- **K59** **Not a fault:** a planned stop, a wait for a published departure, a crossing, a refusal by the interlocking that is followed by
  another plan, a delay that came with the train.
- **K60** *assumption*: a minute of waiting is worth a finding only if the run shows a better decision that was possible then with the
  facts visible then. Do not judge with later knowledge.
- **K61** *assumption*, penalty sheet (#1940): a safety breach voids the sheet, and good points never pay for it. Weights are our own.
  Inherited delay stands apart (K43). It is never a pass mark.

## Historical equipment

All *historical* as technology, although some still works today.

- **K62** Mechanical and electromechanical (Z1 chapter 6, only its contents read): levers and wires move switches and signals, and block
  instruments lock a route between the office and the signal boxes. Several people prepare one route, so it takes longer.
- **K63** Relay interlocking (Z1 chapter 8, only 8.1.9.2 read): a desk with buttons and lamps. On the relay look of Hradlo a free track is
  unlit, a route white and an occupied track red; not checked with Z1.
- **K64** Electronic interlocking with JOP: today's reference for interlockSim. Automatic setting of routes exists too.
- **K65** The simulator copies none of the old types. Such a scenario needs its own operating times and people, not only another look.

## Similar apps

Read on 2026-12-30: web pages, guides and a few source files. No program was run.

| App | What it is | What we learn |
|---|---|---|
| [Hradlo](https://github.com/hradlo-app/hradlo) | Model railway control with simulator, GPL-3.0, new in December 2026 | Preview of a train's way before it goes; check of a drawn plan; deadlock guard that allows a move only if a way home still exists; looks of four panel types; browser demo |
| [Hradec Králové](https://paja.hkfree.org/vypravci/) | Browser game, real passenger timetable, no licence stated | Queue entry says what it waits for; closure, failed engine and slow running as events with a decision; penalties for late cancels and wrong routes |
| [Staničář](https://stanicar.wz.cz/) | JOP simulator, development suspended, no licence stated | Its community builds graphical timetables and wants train details on hover |
| [Gordikon](https://www.vypravci.com/gordikon.html) | Bohumín station, freeware | Density, faults and influence of neighbours can be set at the start |

- **K66** "White track means free" is the look of Hradlo, **not** of the JOP. On a JOP free is grey, and white is a shunting route (K25).
- **K67** Hradlo is GPL-3.0: we take ideas only, no code, texts or pictures. The others show no licence that lets us reuse anything;
  freeware is no permission to copy.
- **K68** None of the four describes an LLM dispatcher, runs that can be replayed exactly, or series of runs with figures. This is where
  interlockSim differs. More manual clicking does not serve this purpose.

| Idea | Issue | Value for LLM experiments | Facts |
|---|---|---|---|
| Show the reason of the last refusal | #1937 | diagnosis only | K12, K28 |
| Track colours like the JOP | #1938 | low | K25, K26 |
| Count cancels in front of an approaching train | #1939 | not proven yet | K21, K22, K24 |
| Penalty sheet beside the KPIs | #1940 | medium | K43, K61 |
| Track closure and switch failure | #1491 | high | K44 to K47 |
| Train that stops on its route | #1492 | high | K49 |
| Graphical timetable | #661 | medium | K54, K57 |
| Shunting movements | #1504 | low now | K2, K25 |
| Line consent between two agents | #821 | high | K33 to K37 |
