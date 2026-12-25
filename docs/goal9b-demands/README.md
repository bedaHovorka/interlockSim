# Goal 1B demands on Goal 9B: the index

**Written:** 2026-12-25 (Issue #1765, Order 15 of Goal 9B).

Goal 1B wrote down what it asked of Goal 9B, one document per subproject. This index has one row per demand and says
what became of it:

- **delivered:** a closed issue built it. A few were built by a Goal 1B issue before Goal 9B started; the note says so.
- **moved out:** an open issue of a later goal holds it. The state of Goal 9C is in [GOAL_9C_DEMANDS.md](../GOAL_9C_DEMANDS.md).
- **not needed:** the note names the ruling or the sentence that says so.
- Sub-rows (`-b`) split a composite demand of the same id into the parts that went different ways; `S` rows
record a seam rule. The heading count is the number of rows, not the number of original demand ids.

The documents themselves are deleted (owner ruling of 2026-12-25). Each heading below links the old text at commit
`4b2dcd625`, the last one that holds them. A code comment that names `SPn-....md` means that old document. The
"#895 re-baseline" procedure moved to [CONTROL_ARM_REBASELINE.md](../CONTROL_ARM_REBASELINE.md).

`DemandIndexTripwireTest` (`:core`) keeps the index complete. The issue states are those of 2026-12-25.

| Status | Rows |
|---|---|
| delivered | 78 |
| moved out | 28 |
| not needed | 12 |
| all | 118 |

## [SP1-fail-fast-harness.md](https://github.com/bedaHovorka/interlockSim/blob/4b2dcd625c06cce8a284ab3f5bda3bdf3d6417eb/docs/goal9b-demands/SP1-fail-fast-harness.md) (5 demands)

| Demand | Words | Status | Issue or ruling | Note |
|---|---|---|---|---|
| SP1-1 | Never list every path in a hot path; use a search that stops early or a static per-pair route cache | delivered | #1466 | SwitchBlindListingCallersTest, findAllSwitchConstrainedPaths cache and budget; also #1462, Goal 1B #1151 |
| SP1-2 | Retry a blocked entry on a release event, not on every dispatcher cycle | delivered | #1154 | Built by Goal 1B. MultiTrainLoop.onReleaseSignal; #1154 is Goal 1B; ADR leaf #1474 (Goal 9B) takes up 1B-SP1 D2 for the command pipeline |
| SP1-3 | A scale scenario must draw its entry-exit pairs from the switch-legal routes of the network | delivered | #1179 | Built by Goal 1B. MultiTrainStressSpecs.LEGAL_PAIRS, MultiTrainStressSpecsTest; #1179 is Goal 1B; doc marks it Done |
| SP1-4 | EntryFailure (kind, attempts, last result) is the hand-off point for a conflict resolver | delivered | #1464 | MultiTrainLoop.EntryFailure.lastDenial (typed Denial); spec in #1463 |
| SP1-4b | The resolver side that consumes EntryFailure: show a given-up entry and a mutual wait | moved out | #1762 | #1762 cites 1B-SP1 D4 and the #1463 resolver rule |

## [SP2-station-abstraction.md](https://github.com/bedaHovorka/interlockSim/blob/4b2dcd625c06cce8a284ab3f5bda3bdf3d6417eb/docs/goal9b-demands/SP2-station-abstraction.md) (4 demands)

| Demand | Words | Status | Issue or ruling | Note |
|---|---|---|---|---|
| SP2-D1 | The agent stack reads capacity from the Station, never from the vyhybna constant | delivered | #1303 #1155 | Built by Goal 1B. ExampleRegistry.wireDispatcherAgent passes loop.stationCapacity (StationCapacity); both Goal 1B; constant remains as a parameter default |
| SP2-D2 | Give the home signal(s) reached from an InOut through switch-only throat blocks, per running direction | moved out | #1751 | #1751 cites 1B-SP2 D2 |
| SP2-D3 | Per-track reachability and usable length, so capacity can be stated per line and per train | delivered | #1640 | throughRouteCapacityOf, ThroughRouteCapacity; telling the LLM is SP8-7 (#1749) |
| SP2-D4 | Station-track rule must respect signal direction (doc: resolved by #1192) | delivered | #1192 | Built by Goal 1B. Station.from signal direction, StationSignalDirectionTest; #1192 is Goal 1B |

## [SP3-cerveny-ujezd-scenario.md](https://github.com/bedaHovorka/interlockSim/blob/4b2dcd625c06cce8a284ab3f5bda3bdf3d6417eb/docs/goal9b-demands/SP3-cerveny-ujezd-scenario.md) (9 demands)

| Demand | Words | Status | Issue or ruling | Note |
|---|---|---|---|---|
| SP3-D1 | A conflict set per route pair from the topology, so a dispatcher is told why and a test asserts the table | delivered | #1535 #1592 | ConflictingRoutesTable, ConflictingRoutesView, ConflictingRoutePair; spec #1487 |
| SP3-D1b | Flank conflicts and protection in the conflict set, checked against an interlocking table | moved out | #1501 #1502 | ConflictingRoutesView marks FLANK(e) as not modelled (limitation B2); both issues cite SP3 D1 |
| SP3-D2 | A line-clear consent step at an InOut; consent for one direction withholds the other on single track | moved out | #1500 | #1500 quotes 1B-SP3 D2 |
| SP3-D3 | A shunting movement type with own permissions and speed limit, and reversal at a station track | moved out | #1504 | #1504 quotes 1B-SP3 D3; reversal without shunting is also #1495 |
| SP3-D4 | Reachability and usable length per entry line and train | delivered | #1640 | throughRouteCapacityOf, StationBlock.usableLengthMetres; repeats SP2-D3 |
| SP3-D5 | The agent stack takes capacity and signal direction from the station (repeats SP2 D1 and D4) | delivered | #1303 #1192 | Built by Goal 1B. loop.stationCapacity passed by ExampleRegistry; Station.from; both Goal 1B |
| SP3-D6 | Give every signal a stable name (loader and editor), or address signals by position | delivered | #1473 #1273 | GeneratedSemaphoreName (#1273, Goal 1B); GeneratedElementName for switches and sections (#1473) |
| SP3-D7 | A wait-for graph over open contentions: a cycle is a deadlock, a chain is a queue, with wait age | moved out | #1745 | Graph itself exists (WaitForGraph.findKnot, Goal 1B #1270, MultiTrainLoop only); report with wait age is #1745 |
| SP3-D7b | Build wait-for edges from the owner recorded at contention start or rescan the registry at flush | moved out | #1745 #1743 | #1745 owner at the start; #1743 stale and superseded contention entries |

## [SP4-bounded-route-search.md](https://github.com/bedaHovorka/interlockSim/blob/4b2dcd625c06cce8a284ab3f5bda3bdf3d6417eb/docs/goal9b-demands/SP4-bounded-route-search.md) (5 demands)

| Demand | Words | Status | Issue or ruling | Note |
|---|---|---|---|---|
| SP4-D1 | Incremental reservation stays deferred; its case must rest on capacity, not on route-search time | moved out | #1499 | R12: incremental reservation belongs to Goal 2B; #1499 cites 1B-SP4 demand 1 |
| SP4-D2 | Every new topology search goes through the cached, budgeted navigator, never a fresh unbounded listing | delivered | #1466 #1462 #1471 | SwitchBlindListingCallersTest; RouteTableBuilder; findAllSwitchConstrainedPaths |
| SP4-D3 | Give an over-budget route search its own reason in ReservationResult, not an empty list or NoPathExists | delivered | #1464 | ReservationResult.RouteSearchInconclusive, RouteRequestResult.RouteSearchInconclusive; probes #1466 |
| SP4-D4 | Remove the switch-blind listing as the remaining unbounded search | delivered | #1466 | SwitchBlindListingCallersTest; TopologyNavigator.findCandidatePaths removed |
| SP4-D5 | Memoise the route expansion per start | not needed | #1471 | Doc: not needed at today's sizes. Ruling R3 in the #1471 comments: Do not memoise the expansion per start |

## [SP5-target-selection-path.md](https://github.com/bedaHovorka/interlockSim/blob/4b2dcd625c06cce8a284ab3f5bda3bdf3d6417eb/docs/goal9b-demands/SP5-target-selection-path.md) (7 demands)

| Demand | Words | Status | Issue or ruling | Note |
|---|---|---|---|---|
| SP5-D1 | A comparable cost or priority per candidate, chosen by the dispatcher, not one global policy | moved out | #1749 | Only the spec is delivered (#1488, closed); ranked cost in the V2 cycle message is #1749 |
| SP5-D2 | A per-candidate statement of progress toward the destination, used so trains leave by their own exit | delivered | #1655 | BlockInputObservation.destinationReachableVia, ReservationTargetPolicy.pick; also #1461, Goal 1B #1278 #1299 |
| SP5-D2b | Show the LLM dispatcher which candidate does not lead to the exit, and the cost toward it | moved out | #1750 #1749 | #1750 exit reachability clause; cites 1B-SP5 D2 |
| SP5-D3 | A structured reason why a candidate is unavailable, in the ReservationResult vocabulary | moved out | #1750 | Partial: a refused request carries a typed Denial (#1464); CandidateTarget still has one bit |
| SP5-D4 | A multi-hop candidate view, or a statement that one section at a time is permanent | moved out | #1751 | #1751 takes the multi-hop view; cites 1B-SP5 D4 |
| SP5-D5 | An expected-free time or blocked-by-train attribution for unavailable candidates | moved out | #1750 | #1750 expected-free time W and blocker |
| SP5-C1 | The control-arm re-baseline must log the longest natural own-exit wait; above 96 s the bound is reopened | delivered | #1591 | Readings on #1447: ready owner 84 s max, 114 s only in a dwell; measured on Praha peak, not Cerveny Ujezd |

## [SP7-retry-and-watchdog.md](https://github.com/bedaHovorka/interlockSim/blob/4b2dcd625c06cce8a284ab3f5bda3bdf3d6417eb/docs/goal9b-demands/SP7-retry-and-watchdog.md) (9 demands)

| Demand | Words | Status | Issue or ruling | Note |
|---|---|---|---|---|
| SP7-D1 | Publish who blocks whom: block-owner query and a blocked-by result, carried to the ports | delivered | #1464 | Denial.blockedBy; service half BlockOwnerQuery.getBlockOwner, BlockedCandidate (#1269, Goal 1B) |
| SP7-D1b | Carry blocked-by through multi-target reservations so a waiter has all its alternative routes | moved out | #1743 | #1743 cites 1B-SP7 D1; reservePathToAny keeps the last target list only |
| SP7-D2 | Avoid wait cycles by granting a route only when the whole remaining path is free | not needed | #1499 | R12; #1499: Goal 9B keeps the atomic whole-path grant, the other way to avoid cycles that 1B-SP7 demand 2 names |
| SP7-D2b | Alternative: grant incremental routes in one global block order (and re-check the watchdog assumption) | moved out | #1499 | #1499 cites 1B-SP7 demand 2 and approximation 2 |
| SP7-D3 | Every state change that can unblock a train must reach the retry as a release event | delivered | #1460 #1623 | MultiTrainLoop.onReleaseSignal, SwitchClaimsReleased, BlockReleasePathWakeTest; audit table redone by #1460 |
| SP7-D3b | Pin that route cancel and renew each send the release wake event | moved out | #1743 | #1743 Wake pins, moved from the #1443 (b) checklist |
| SP7-D4 | Treat SimulationStalled as a verdict: the dispatcher releases one holding before the persistence bound | moved out | #1745 #1746 | #1746 records where 1B-SP7 D4 lands: knot reported at first sighting |
| SP7-D5 | Size maxEntryAttempts for the number of releases a scenario produces, not for its duration | delivered | #1645 #1627 | RunRecord.entryAttemptsByTrain, retry caps sized from releases |
| SP7-A4 | Known approximation: a deferred release inside reservePath can let a fresh train pass an older waiter | moved out | #1505 | #1505 cites 1B-SP7 approximation 4 (Backlog) |

## [SP8-prompt-tool-generalisation.md](https://github.com/bedaHovorka/interlockSim/blob/4b2dcd625c06cce8a284ab3f5bda3bdf3d6417eb/docs/goal9b-demands/SP8-prompt-tool-generalisation.md) (9 demands)

| Demand | Words | Status | Issue or ruling | Note |
|---|---|---|---|---|
| SP8-1 | No static enumeration of routes in the prompt; use a per-train NEXT SECTION line | delivered | #1588 #1637 | V2SystemPrompt; PromptBudget V2 budgets ROUTES 0. Shipped qwen2.5 default is still V1 (#1740, open) |
| SP8-2 | State a token budget for each prompt part | delivered | #1637 | PromptBudget, PromptPart |
| SP8-3 | Give a name to every element the prompt mentions, including switches and blocks | delivered | #1473 | GeneratedElementName |
| SP8-4 | Take worked examples from the station structure, measured in an A/B arm | delivered | #1301 | Built by Goal 1B. WorkedExampleSource.STRUCTURAL, PromptVariant.REVISED_STRUCTURAL (not default); Goal 1B. V2 has no examples; #1629 superseded (R80) |
| SP8-5 | The observation must carry the entry InOut of a queued train | delivered | #1415 | QueuedTrainObservation.entryInOutName |
| SP8-6 | Exit hints in NEXT SECTION must respect the train destination | delivered | #1461 #1655 | ReservationTargetPolicy.eligibleTarget, destinationReachableVia, RouteRequestAdmission |
| SP8-7 | The prompt states capacity per line and per train, not one number per station | moved out | #1749 | Data delivered by #1640; ruling in #1749: capacity reaches the LLM through the cost |
| SP8-8 | A legality gate for a cycle that acted but skipped a train | delivered | #1413 | Rule fallback removed, so the skipped-fallback premise is gone; SkippedTrainsNote names skipped trains next cycle |
| SP8-9 | A NEXT SECTION source for stations ShuntingLoop rejects (Praha) | delivered | #1157 | Built by Goal 1B. prahaHlavniNadraziAI wiring (ExampleNames.PRAHA_HLAVNI_NADRAZI_AI); Goal 1B |

## [SP9-kdisco-review.md](https://github.com/bedaHovorka/interlockSim/blob/4b2dcd625c06cce8a284ab3f5bda3bdf3d6417eb/docs/goal9b-demands/SP9-kdisco-review.md) (11 demands)

| Demand | Words | Status | Issue or ruling | Note |
|---|---|---|---|---|
| SP9-1 | Sec 6 guarantees: rely on event order, one-thread process bodies and teardown only while runBlocking drives the run | delivered | #1452 | EngineLivenessGuard runs the kernel inside runBlocking; DefaultSimulationContext calls sim.run; kdiscoVersion=0.7.0 |
| SP9-2 | Sec 6 exception propagation: a completed run must not be read as nothing failed until kdisco#84 ships and #1112 is wired | delivered | #1112 | DefaultSimulationContext: sim.onProcessFailure(::stopOnProcessFailure); ProcessFailedException |
| SP9-3 | Sec 6 publication: consumers off the simulation thread must use a snapshot taken on the engine thread (also F5, F9) | delivered | #1472 #1583 | SimulationSnapshot carries the train sample taken on the simulation thread; getTrainSnapshot KDoc states the rule |
| SP9-4 | Sec 6 cross-thread stop: stop runs by thread interrupt or run-until-time, not stop() from another thread (also F4) | delivered | #1586 | SimulationRunner.stop interrupts the simulation thread; ADR part 1 keeps the F4 ban on cross-thread stop() |
| SP9-5 | Sec 6 liveness: Goal 9B needs its own wall-clock watchdog around every run (F1, F3) | delivered | #1485 | EngineLivenessWatchdog, EngineLivenessGuard; IdleWorkWatchdog |
| SP9-6 | Sec 6 thread confinement outside JVM: one simulation per process on :fast-sim (F7) | delivered | #1474 | docs/GOAL_9B_COMMAND_MODEL_ADR.md, item (d): :fast-sim runs one simulation per process. A design constraint, no code symbol |
| SP9-7 | Sec 6 solver convergence: do not assert a located crossing time to full precision (F2) | delivered | #1452 | kdiscoVersion=0.7.0 holds the kdisco#88 probe-limit log (issue #1434 comment). The no-assert part is a constraint with no symbol |
| SP9-8 | Sec 6 pause/resume off runBlocking: re-verify which thread resumes the engine if the controller is driven elsewhere (F6) | delivered | #1452 #1618 | kdisco#87 in 0.7.0; DispatcherPacing is the pacing controller; EngineLivenessGuard keeps runBlocking |
| SP9-9 | F5: every embedder, Goal 9B included, needs the off-thread read contract written down | delivered | #1452 #1449 | kdisco#87 threading contract in kdiscoVersion=0.7.0; KDoc of MultiTrainLoop.getTrainSnapshot |
| SP9-10 | Sec 4, #1128: an off-thread consumer that acts on switch state makes unpublished switch reads not waivable | delivered | #1128 | @Volatile fields of DynamicRailSwitch |
| SP9-11 | Sec 7.1: document that getTrainSnapshot runs on the simulation thread; an off-thread consumer gets one immutable value | delivered | #1449 #1472 | KDoc of MultiTrainLoop.getTrainSnapshot (Threading, #1449); SimulationSnapshot |

## [SP10-praha-llm-dispatcher.md](https://github.com/bedaHovorka/interlockSim/blob/4b2dcd625c06cce8a284ab3f5bda3bdf3d6417eb/docs/goal9b-demands/SP10-praha-llm-dispatcher.md) (9 demands)

| Demand | Words | Status | Issue or ruling | Note |
|---|---|---|---|---|
| SP10-1 | Decide C7 fallback ownership: the rule fallback is part of the dispatcher, or the LLM owns every action | delivered | #1413 | Commit acc2c75f0 removes the rule fallback from LLM runs; silent-cycle rule (ruling R6) |
| SP10-2 | Destination awareness: the next-section guard refuses a candidate not toward the exit, or the prompt shows reachability | delivered | #1461 #1655 | RouteRequestAdmission refuses with DenialCode.TARGET_NOT_TOWARD_OWN_EXIT; HOLDING_FOR_OWN_EXIT |
| SP10-3 | Recovery hints: a NO_ROUTE_EXISTS denial carries the facing-signal hint | delivered | #1402 | CandidateScreen.facingNextSignalNames fills NoPathExists.alternatives |
| SP10-4 | Runaway generation: a layer before Ollama propagates the client cancel, or num_predict is set | delivered | #1342 | DispatcherModelProfile numPredict read from /api/show; OllamaReplyObserver detects a cut generation |
| SP10-5 | Prompt size is not the limit on Praha (6.7-8.7 k of 16 k tokens) | not needed | SP10 Demands: "Prompt size is not the limit on Praha." States a finding, asks nothing (budget later built in #1637) | - |
| SP10-6 | Capacity is not the limit at this traffic | not needed | SP10 Demands: "Capacity is not the limit at this traffic." States a finding, asks nothing | - |
| SP10-7 | Deadlock avoidance was not exercised: a denser timetable is the next measurement | moved out | #1753 | #1447: denser traffic for the LLM arm is #1753 (Goal 9C, R124). Control-arm part done in #1591 |
| SP10-8 | Later campaigns: no measurement layer between dispatcher and Ollama unless it passes the client disconnect upstream | delivered | #1593 | docs/GOAL_9B_PRAHA_CAMPAIGN_PROTOCOL.md: "No measurement layer stands between the dispatcher and Ollama" |
| SP10-9 | Later campaigns: record prompt_eval_count in the dispatcher run JSON, so no proxy is needed | delivered | #1637 | DispatcherRunSnapshot promptEvalCount (p50, p95, max); OllamaReplyObserver |

## [SP10.1-cerveny-ujezd-llm-baseline.md](https://github.com/bedaHovorka/interlockSim/blob/4b2dcd625c06cce8a284ab3f5bda3bdf3d6417eb/docs/goal9b-demands/SP10.1-cerveny-ujezd-llm-baseline.md) (7 demands)

| Demand | Words | Status | Issue or ruling | Note |
|---|---|---|---|---|
| SP10.1-S1 | Entry and exit per train: queued origin check, cycle message entry InOut, next-section hint toward the own exit | delivered | #1414 #1415 #1461 | legalOriginsOf; snapshot shows the queued entry InOut; RouteRequestAdmission. First fix was #1155 (Goal 1B) |
| SP10.1-S2 | Capacity from the topology in prompt, cycle header and fallback dispatcher; throat conflicts handled before raising it | delivered | #1442 #1413 | Station.capacity and StationCapacity; conflicting-routes table (#1535). Capacity itself came in #1155 (Goal 1B) |
| SP10.1-S3 | Topology text built for the station: switch names, block names, signal/block name clash, worked EXAMPLE | delivered | #1473 | Stable switch names; BlockIdentity.stableBlockId; confusableBlockExample (#1155). EXAMPLE default is still ALPHABETICAL |
| SP10.1-S4 | No vyhybna literals in tool texts (ShuntingLoop, kA) | delivered | #1155 | Built by Goal 1B. StationPromptGeneralisationTest VYHYBNA_LITERALS. #1155 is milestone Goal 1B, not Goal 9B |
| SP10.1-G1 | A dispatcher error must not kill the railway: a non-contiguous path setup is a refused route | delivered | #1457 | DenialCode.ORIGIN_NOT_CONTIGUOUS; commit 15b915cdb |
| SP10.1-G2 | Exit choice is a railway fact: target selection on two InOuts per side needs a topology answer, not a prompt fix | delivered | #1461 | ReservationTargetPolicy.eligibleTarget and towardOwnExit, one next-section rule (also #1278 #1299, Goal 1B) |
| SP10.1-G3 | The measurement pipeline must see FATALs of failed runs | delivered | #1625 | DispatcherRunSnapshot.loggedFatalSimExceptionCount and the in-run FATAL count |

## [SP11-exit-calibration.md](https://github.com/bedaHovorka/interlockSim/blob/4b2dcd625c06cce8a284ab3f5bda3bdf3d6417eb/docs/goal9b-demands/SP11-exit-calibration.md) (2 demands)

| Demand | Words | Status | Issue or ruling | Note |
|---|---|---|---|---|
| SP11-D1 | Capacity limit, concurrent trains versus wall time: cost is not the limit, plan with full-route reservation | not needed | SP11 D1: "Goal 9B can plan with full-route reservation at these levels." R12: incremental reservation is Goal 2B (#1499) | - |
| SP11-D2 | Expect refused entries at every traffic level and treat them as a normal retry, not an error | delivered | #1627 | RefusedEntry, EntryRefusalKind; MultiTrainLoop starts and ends the refused-entry wait |

## [SP12-routing-decomposition.md](https://github.com/bedaHovorka/interlockSim/blob/4b2dcd625c06cce8a284ab3f5bda3bdf3d6417eb/docs/goal9b-demands/SP12-routing-decomposition.md) (13 demands)

| Demand | Words | Status | Issue or ruling | Note |
|---|---|---|---|---|
| SP12-1 | Read-only snapshot of open contentions (train, block, owner, since) or a resolved event, one of the two | delivered | #1470 | SimulationSnapshot.contentions / ContentionReading; kernel ContentionQuery.openContentions came from #1305 (Goal 6) |
| SP12-2 | Show which train a lit signal belongs to (semaphore to train view) | delivered | #1469 | SimulationSnapshot.signalClearances, SignalClearanceReading, DefaultNetworkPerceptionPort.allSignalClearances |
| SP12-3 | One semaphore cache instead of two (allSemaphores and DefaultNetworkPerceptionPort) | not needed | Row says "kept for layering, see 3.10"; 3.10: "Kept (SP12.3 D2): the kernel must not depend on a port and the port must not reach into the kernel." | - |
| SP12-4 | Carry switch, holder, held, required of a Locked switch outcome through the reservation result | delivered | #1464 | CandidateStep.locked, CandidateBlockerScan.scan, ports/denial/ConflictElement holder/held/required |
| SP12-5 | Per-candidate cost, structured unavailability reason, multi-hop horizon | moved out | #1749 #1750 #1751 | cost #1749, reason #1750, horizon #1751 (all Goal 9C); CandidateTarget.available is still a Boolean |
| SP12-6 | A new registry query for why a switch is held (flank or running) or when a holding became stale | moved out | #1748 | #1748 holds why and since-when; it says "became stale" bookkeeping is not in its scope |
| SP12-7 | A ReservationExpired event (train, age, TTL) that names the stalled RESERVED tail case, with a production consumer | delivered | #1249 | event: #1243 (Goal 1B), ReservationExpired.Kind; #1249 consumes deadlines (ExpiryDeadlineQuery, RouteReading.expiresAtSimTime), not the event |
| SP12-8 | Per-train or per-route-class TTL | moved out | #1628 | only DEFAULT_RESERVATION_TTL_SIM_SECONDS today; #1628 parked in Goal 9C |
| SP12-9 | Machine-readable denial instead of the English reason string | delivered | #1464 | PathReservationService.GeometricFailure, GeometricFailures.first, ports/denial/Denial, DenialCode |
| SP12-10 | Commit-time precondition re-checked before registration; structured rejection instead of null | delivered | #1465 | PreconditionRecheck.kt, PreconditionChangedText, CandidateStep in CandidateCommitter.registerAndFinalizeCandidate |
| SP12-11 | Stricter origin policy: the origin must bound the train's front block | delivered | #1414 | RouteRequestAdmission.legalOriginsOf, StandingOriginBoundsFrontBlockTest; PR #1515: kernel guard "not added, by ruling", rejectNonContiguousStart unchanged |
| SP12-12 | Open debt: #1255 acceptance item 3, Goal 10 aiSweep before/after measurement of the cancel_route prompt change | not needed | #1434 comment 7882363386: "Not plan items (accepted, no issue): The #1255 debt, item 3 (LLM before and after): owner decision of 2026-10-29, kept on 2026-12-12." | - |
| SP12-S | Keep to the seam list: a dispatcher observes and requests through service and ports, never mutates ownership state | delivered | #1460 | TargetSelectionSingleEntryTest, FlushUnresolvedConflictsReachTest; internal units in context/navigation |

## [SP12.1-contention-tracking.md](https://github.com/bedaHovorka/interlockSim/blob/4b2dcd625c06cce8a284ab3f5bda3bdf3d6417eb/docs/goal9b-demands/SP12.1-contention-tracking.md) (3 demands)

| Demand | Words | Status | Issue or ruling | Note |
|---|---|---|---|---|
| SP12.1-D1 | Read-only snapshot of open contentions (train, block, owner, since) through PathReservationService | delivered | #1470 | SimulationSnapshot.contentions; ContentionQuery.openContentions / OpenContention came from #1305 (Goal 6) |
| SP12.1-D2 | A contention resolved event, or the D1 snapshot | not needed | Doc: "either a resolution event or the snapshot of D1; one of the two, not both." and "SP7 chose the snapshot ... no resolution event exists" (#1305) | - |
| SP12.1-S | Keep to the seam list: consume ConflictDetectedEvent; never flush, record or clear contention state | delivered | #1460 | FlushUnresolvedConflictsReachTest; internal ReservationContentionTracker |

## [SP12.2-release-rollback.md](https://github.com/bedaHovorka/interlockSim/blob/4b2dcd625c06cce8a284ab3f5bda3bdf3d6417eb/docs/goal9b-demands/SP12.2-release-rollback.md) (1 demand)

| Demand | Words | Status | Issue or ruling | Note |
|---|---|---|---|---|
| SP12.2-S | Keep to the seam list: release only via releasePathDetailed and the partial-release seams; no releasePath, unregister, rollback | delivered | #1546 | RollbackBlockReachTest, internal RouteReleaser, TargetSelectionSingleEntryTest; releasePath/unregister are still public |

## [SP12.3-signal-configuration.md](https://github.com/bedaHovorka/interlockSim/blob/4b2dcd625c06cce8a284ab3f5bda3bdf3d6417eb/docs/goal9b-demands/SP12.3-signal-configuration.md) (3 demands)

| Demand | Words | Status | Issue or ruling | Note |
|---|---|---|---|---|
| SP12.3-D1 | Read-only signal ownership view (semaphore to train) through facade or perception, never the ledger | delivered | #1469 | SimulationSnapshot.signalClearances, SignalClearanceReading, PathReservationService.signalClearedFor |
| SP12.3-D2 | Duplicate semaphore caches in the kernel and in DefaultNetworkPerceptionPort | not needed | Doc: "Kept for now: the kernel must not depend on a port, and the port must not reach into the kernel."; SP12 3.10 verdict kept | - |
| SP12.3-S | Keep to the seam list: ask for routes, never for aspects; ledger and signal configurator stay private | delivered | #1469 | internal ClearedSignalLedger and RouteSignalConfigurator; snapshot exposes values only (PlanningSnapshotValueTypeArchitectureTest) |

## [SP12.4-switch-configuration.md](https://github.com/bedaHovorka/interlockSim/blob/4b2dcd625c06cce8a284ab3f5bda3bdf3d6417eb/docs/goal9b-demands/SP12.4-switch-configuration.md) (3 demands)

| Demand | Words | Status | Issue or ruling | Note |
|---|---|---|---|---|
| SP12.4-D1 | Carry switch, holder, held, required of SwitchConfigOutcome.Locked through the reservation result or observation | delivered | #1464 | CandidateStep.locked, CandidateBlockerScan.scan, ports/denial/ConflictElement holder/held/required |
| SP12.4-D2 | The switches a candidate would set, read-only behind a query, for conflict prediction | not needed | Doc: extractUniqueSwitches is read-only and "Not needed by any dispatcher today." | - |
| SP12.4-S | Keep to the seam list: SwitchConfigurator lock, register, reclaim and release stay private | delivered | #1464 | internal SwitchConfigurator (compiler visibility); only the Locked facts leave, as typed denial values |

## [SP12.5-target-discovery.md](https://github.com/bedaHovorka/interlockSim/blob/4b2dcd625c06cce8a284ab3f5bda3bdf3d6417eb/docs/goal9b-demands/SP12.5-target-discovery.md) (4 demands)

| Demand | Words | Status | Issue or ruling | Note |
|---|---|---|---|---|
| SP12.5-D1 | SP5 D1: per-candidate priority or cost in findReservationTargetCandidates | moved out | #1749 | Goal 9C cost per candidate route (#1488) |
| SP12.5-D3 | SP5 D3: structured unavailability reason instead of one boolean from isPathAvailableFor | moved out | #1750 | CandidateTarget.available is still a Boolean; typed denials of #1464 cover refused requests only |
| SP12.5-D4 | SP5 D4: multi-hop view of candidate targets beyond one section | moved out | #1751 | #1751 names 1B-SP5 D4 |
| SP12.5-S | Keep to the seam list: choose from findReservationTargetCandidates; raw enumeration and availability stay private | delivered | #1461 | internal ReservationTargetDiscovery; TargetSelectionSingleEntryTest |

## [SP12.6-registry-split.md](https://github.com/bedaHovorka/interlockSim/blob/4b2dcd625c06cce8a284ab3f5bda3bdf3d6417eb/docs/goal9b-demands/SP12.6-registry-split.md) (2 demands)

| Demand | Words | Status | Issue or ruling | Note |
|---|---|---|---|---|
| SP12.6-D1 | Any missing fact (why a switch is held, when a holding went stale) is a new read-only registry query, not unit access | moved out | #1748 | #1748 holds why and since-when; "became stale" is outside its scope |
| SP12.6-S | Keep to the seam list: read-only registry queries only; mutators and ownership tables stay private | delivered | #1469 | internal BlockOwnershipTable, SwitchOwnershipTable, PathInfoStore, PathInfoMerger, getSwitchClaim; mutators are still public |

## [SP12.8-reservation-expiry.md](https://github.com/bedaHovorka/interlockSim/blob/4b2dcd625c06cce8a284ab3f5bda3bdf3d6417eb/docs/goal9b-demands/SP12.8-reservation-expiry.md) (4 demands)

| Demand | Words | Status | Issue or ruling | Note |
|---|---|---|---|---|
| SP12.8-D1 | A ReservationExpired event (train, age, TTL) so a dispatcher can tell a withdrawn grant from a consumed route | delivered | #1249 | event: #1243 (Goal 1B), ReservationExpired; #1249 consumes deadlines (RouteReading.expiresAtSimTime), not the event; #1250 closed as not needed |
| SP12.8-D2 | Per-train or per-route-class TTL instead of one 60 s constant | moved out | #1628 | DEFAULT_RESERVATION_TTL_SIM_SECONDS; #1628 parked in Goal 9C |
| SP12.8-D3 | Phase 2: free the stalled RESERVED tail of a train on the track and announce it as OCCUPYING_TRAIN_TAIL | delivered | #1220 #1243 | Built by Goal 1B. TailStallTracker, PathReservationRegistry.occupyingHoldings; both issues are milestone Goal 1B, not Goal 9B |
| SP12.8-S | Keep to the seam list: expiry query, isTrainOnBlock and the TTL stay private; release only as releasePathDetailed | delivered | #1249 | internal expiredHoldings, occupyingHoldings, isTrainOnBlock; deadlines read through ExpiryDeadlineQuery |

## [SP12.9-candidate-screen.md](https://github.com/bedaHovorka/interlockSim/blob/4b2dcd625c06cce8a284ab3f5bda3bdf3d6417eb/docs/goal9b-demands/SP12.9-candidate-screen.md) (3 demands)

| Demand | Words | Status | Issue or ruling | Note |
|---|---|---|---|---|
| SP12.9-D1 | Stricter origin policy: a dispatcher origin must bound the train's front block | delivered | #1414 | RouteRequestAdmission.legalOriginsOf, StandingOriginBoundsFrontBlockTest; doc Outcome: "no kernel guard was added"; moving and mid-block cases keep rejectNonContiguousStart |
| SP12.9-D2 | Structured machine-readable denial instead of the rearFacingEndReason / GeometricFailures.reason string | delivered | #1464 | RouteCandidateScreen.rearFacingEndFailure returns GeometricFailure; GeometricFailures.first |
| SP12.9-S | Keep to the seam list: screening guards stay private; verdicts reach a dispatcher only as typed results | delivered | #1414 | internal RouteCandidateScreen (compiler visibility); TargetSelectionSingleEntryTest |

## [SP12.10-candidate-commit.md](https://github.com/bedaHovorka/interlockSim/blob/4b2dcd625c06cce8a284ab3f5bda3bdf3d6417eb/docs/goal9b-demands/SP12.10-candidate-commit.md) (3 demands)

| Demand | Words | Status | Issue or ruling | Note |
|---|---|---|---|---|
| SP12.10-D1 | Commit-time precondition (dispatcher hold) re-checked just before registration, with its rollback | delivered | #1465 | PreconditionRecheck.kt; CandidateCommitter.registerAndFinalizeCandidate |
| SP12.10-D2 | Structured machine-readable rejection instead of null for a rejected candidate | delivered | #1465 #1464 | CandidateStep (outcome, failures, locked); PreconditionChangedText |
| SP12.10-S | Keep to the seam list: commit, finalize and rollback steps stay private | delivered | #1465 | internal CandidateCommitter; RollbackBlockReachTest |

## [SP13-dtmax.md](https://github.com/bedaHovorka/interlockSim/blob/4b2dcd625c06cce8a284ab3f5bda3bdf3d6417eb/docs/goal9b-demands/SP13-dtmax.md) (2 demands)

| Demand | Words | Status | Issue or ruling | Note |
|---|---|---|---|---|
| SP13-1 | A planner may treat event times as exact and a wait as at most one step late; speed bound 0.004 m/s per step | not needed | SP13: "so a plan needs no extra margin for the integration step." An assumption a planner may use, no work asked | - |
| SP13-2 | A planner must not assume a coarser integration step for speed | not needed | SP13 Decision: "The value is unchanged" (Generator.DT_MAX = 1e-3, pinned by DtMaxSingleSiteTripwireTest, Goal 1B #1160) | - |
