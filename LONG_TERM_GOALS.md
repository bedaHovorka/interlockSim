# LONG_TERM_GOALS.md - InterlockSim Long-Term Development Goals

## Overview

This document defines 20 prioritized functional goals for extending the InterlockSim railway interlocking simulator. These goals were developed through a structured 5-meeting planning process involving domain experts in traffic simulation, AI/agent systems, Kotlin development, and railway engineering.

**Document Purpose:**
- Guide long-term development priorities
- Provide cost estimates for planning
- Define success criteria for each goal
- Map dependencies between goals
- Establish implementation phases

**Target Users:**
- Educators teaching railway interlocking concepts
- Students learning simulation and railway operations
- Researchers analyzing railway capacity and operations
- Railway engineers testing interlocking designs

**Planning Team:**
- traffic-simulation-expert (Meeting Leader)
- agent-architect (AI/Agent Specialist)
- kotlin-tech-lead (Technical Lead)
- railway-engineer (Domain Expert)

**Document Created:** 2026-01-09
**Planning Process:** 5 meetings, 170+ initial ideas, reduced to 20 final goals

---

## Goal Stages

Goals can have stages, and a stage of one goal can depend on a stage of another goal.

The **first stage** is mostly the simplest solution and is usually written without a letter. When a
later stage must be told apart from it, the first stage is **stage A**: Goal 9 as shipped is
**stage 9A** (owner ruling R1 of 2026-11-26, #1434). The next stages have a letter **from B onward**
(a goal can also get a stage C), and each one extends the stage before it.

The next stages are **established ad hoc**. It depends on how tough the work actually turns out
to be. This document therefore names a later stage only after somebody decided it is needed.

**Next planned after Goal 10 (first stage)** *(updated 2026-12-25)*:

| Order | Stage | Why now |
|---|---|---|
| 1 | ~~**Goal 1B**~~ ✅ complete 2026-11-21 | Closed Goal 1's unverified scale bar |
| 2 | ~~**Goal 9B**~~ closed with a limited exit (replan of 2026-12-25) | Specified *during* Goal 1B, built after it, from Goal 1B's findings |
| 3 | **Goal 5** | Save and restore the simulation state |
| 4 | **Goal 4** | Interlocking validation; it also holds work moved from Goal 9B (#660) |
| 5 | **Goal 3B** | Collision detection on a separate thread, feeding the dispatcher |
| 6 | **Goal 2B** | Incremental route reservation, always after Goal 3B |
| 7 | **Goal 12** | Inter-station tracks and several dispatcher agents |
| later | **Goal 9C** | What Goal 9B did not deliver; planned only when three conditions are true (see Goal 9C) |

## Goals Summary Table

**Updated 2026-12-25:** Goal 9B is closed with a limited exit. Goal 9 is **stage 9A**. Two new
stages are listed: **Goal 2B** and **Goal 9C** (#1841). The 2026-08-23 text below is history.

**Re-scoped 2026-08-23:** Goal 10's first stage is **complete**, so the 2026-07-01 critical path is
closed. **Goal 1B is now the top-priority work**, followed by Goal 9B, the new Goal 12, and
Goal 3B. Goal 11 is redefined (the old Goal 12, curved track, is folded into it) and dropped to
**Very Low** priority. The number 12 is reused for a **new goal**: inter-station tracks and
several dispatcher agents. See "Goal Stages" above and "Implementation Strategy" below.

**Priority re-scoped 2026-07-01 (historical):** Goal 10 (AI Dispatcher Routing) was made the top-priority goal. Only Goal 10's transitive dependency chain — Goal 1 → Goal 2 → Goal 3 → Goal 9 → Goal 10 — remains **Critical**. Every other goal, including the previously-Critical Goals 4, 5, 6, 7, 8, is re-scoped to **High**. This also reconciles the doc with the dependency graph established in the GitHub issue tracker (#610, #531, #532), which added **Goal 3 as a direct prerequisite of both Goal 9 and Goal 10** — a link not present in the original 2026-01-09 planning. See "Implementation Strategy" and "Risk Assessment" below for the resulting re-plan.

| ID | Stage | Title | Category | Priority | Status | Estimate |
|----|-------|-------|----------|----------|----------|----------|
| 1 | — | Multi-Train Simulation | E: Advanced Simulation | Critical | ✅ Complete | 6 months |
| 1 | **B** | Scale and Routing Test Scenarios | E: Advanced Simulation | Critical | ✅ Complete (#1147) | 4 months |
| 2 | — | Automatic Path Finding | E: Advanced Simulation | Critical | ✅ Complete | 3 months |
| 2 | **B** | Incremental Route Reservation | E: Advanced Simulation | Not set | 🆕 Planned, after Goal 3B (#1499) | Not estimated |
| 3 | — | Collision Detection and Warning | J: Safety & Compliance | Critical | ✅ Complete | 2 months |
| 3 | **B** | Snapshot Collision Detection on a Separate Thread | J: Safety & Compliance | High | 🆕 Planned | 2 months |
| 4 | — | Interlocking Validation and Generation | J: Safety & Compliance | High | 🆕 Open (#660) | 4 months |
| 5 | — | Save and Restore Simulation State | I: System Operations | High | 🆕 Open (#666) | 3 months |
| 6 | — | Performance Metrics Collection | F: Research & Analysis | High | ✅ Complete (#659) | 2 months |
| 7 | — | Simulation Speed Control | I: System Operations | High | ✅ Complete | 1 month |
| 8 | — | Pause and Single-Step Simulation | I: System Operations | High | ✅ Complete | 1 month |
| 9 | **A** | Automatic Conflict Detection and Resolution | A: Intelligent Automation | Critical | ✅ Complete (#531) | 4 months |
| 9 | **B** | Realistic Conflict Resolution and Command Threading | A: Intelligent Automation | High | ✅ Closed with a limited exit (#1434) | 4 months |
| 9 | **C** | LLM Dispatching after Goal 9B | A: Intelligent Automation | Not set | 🆕 Not planned yet (#1841) | Not estimated |
| 10 | **A** | AI Dispatcher Routing | A: Intelligent Automation | **Critical** | ✅ Complete (#532) | 6 months |
| 11 | — | Track Physics: Gradients and Curves *(redefined — old Goal 12 folded in)* | E: Advanced Simulation | **Very Low** | 🆕 Open (#664, #665) | 3 months |
| 12 | — | Inter-station Tracks and Multiple Dispatcher Agents *(new goal)* | A: Intelligent Automation | High | 🆕 Open (#821) | 5 months |
| 13 | — | Graphical Timetable Visualization | F: Research & Analysis | High | 🆕 Open (#661) | 3 months |
| 14 | — | Custom Train Types | E: Advanced Simulation | High | 🆕 Open (#667) | 2 months |
| 15 | — | Railway Interlocking Tutorials | C: Educational | High | 🆕 Open (#668) | 3 months |
| 16 | — | Signal Explanation Mode | C: Educational | High | 🆕 Open (#669) | 2 months |
| 17 | — | CSV/Excel Export | D: Data Integration | High | 🆕 Open (#662) | 1 month |
| 18 | — | Visual Train Timeline | F: Research & Analysis | High | 🆕 Open (#663) | 3 months |
| 19 | — | Czech Timetable Import | D: Data Integration | High | 🆕 Open (#670) | 4 months |
| 20 | — | Comprehensive Accessibility | B: User Experience | Medium | 🆕 Open (#671) | 3 months |

**Total Development Estimate: 71 months (29 months complete — Goals 1, 1B, 2, 3, 6, 7, 8, 9, and Goal 10's first stage; 42 months remaining, including the named stages 9B and 3B and the new Goal 12)**

*Note (2026-12-25):* the totals were not recalculated. They still count Goal 9B's 4 months as
remaining, and they hold no estimate for Goals 2B and 9C.

---

## Detailed Goal Descriptions

### Goal 1: Multi-Train Simulation

**Category:** E: Advanced Simulation
**Priority:** Critical
**Development Estimate:** 6 months
**Status:** ✅ COMPLETE

**User Value:**
Users can simulate realistic railway scenarios with multiple trains operating simultaneously on a shared track network. This enables analysis of complex traffic patterns, junction utilization, and conflict scenarios that are impossible with single-train simulation.

**Success Criteria:**
- 5+ trains running simultaneously without performance degradation
- Trains correctly share track infrastructure with proper block occupancy
- No race conditions or event ordering issues in simulation
- Performance remains acceptable up to 20 concurrent trains

**Dependencies:** None (foundation goal)

**Implementation Notes:**
- Requires kDisco scheduler modifications for concurrent entity management
- Consider prototype with 3-train scenario first
- *(Historical note from the 2026-01-09 plan: this was flagged as high risk, possibly needing a DSOL migration. It did not — see Risk Assessment below. There is no planned migration away from kDisco.)*
- Foundation for Goals 3, 9, and 10

---

### Goal 2: Automatic Path Finding

**Category:** E: Advanced Simulation
**Priority:** Critical
**Development Estimate:** 3 months
**Status:** ✅ COMPLETE

**User Value:**
Users can request automatic route calculation from any entry point to any exit point in the railway network. The system finds optimal paths considering track topology, switch positions, and current network state, eliminating manual route specification.

**Success Criteria:**
- Dijkstra-based routing algorithm finds shortest valid path
- Multiple alternative routes displayed when available
- Path calculation completes in under 1 second for networks up to 100 track elements
- Correctly handles switch positions and track directions

**Dependencies:** None (foundation goal)

**Implementation Notes:**
- Build on existing track topology graph structure
- Consider weighted paths (by distance, time, or preference)
- Foundation for Goals 4, 9, and 10

**Record (2026-12-25, Goal 9B close-out).** The Dijkstra search of this goal is in
`DefaultAutomaticPathFindingService`, but the running program does not use it:

- `findAllPaths` has no caller in any main source set.
- `findShortestPath` is called only by the default method `isPathAvailable` of
  `AutomaticPathFindingService`, and that method has no caller in any main source set either.

The program searches routes through `RouteFinder` (`DefaultRouteFinder`, since #1462). It lists the
navigator's bounded switch-constrained paths, costs them and sorts them; it is not a Dijkstra
search. Its users include `DefaultPathReservationService`, `MultiTrainLoop` and the editor's
`PathPreviewPanel`, which shows the alternative routes.

---

### Goal 3: Collision Detection and Warning

**Category:** J: Safety & Compliance
**Priority:** Critical
**Development Estimate:** 2 months
**Status:** ✅ COMPLETE

**User Value:**
Users receive immediate warnings when trains are on a collision course, enabling them to take corrective action before accidents occur. This provides a safety net during simulation and helps identify flaws in interlocking configurations.

**Success Criteria:**
- Immediate visual and optional audio warning when collision risk detected
- Detection occurs with sufficient advance time for intervention
- Option to automatically pause simulation on collision warning
- Collision prevention mode that automatically halts endangering train

**Dependencies:** Goal 1 (multi-train simulation)

**Implementation Notes:**
- Extend event system to detect track block conflicts
- Consider time-to-collision calculation for advance warning
- Foundation for Goal 4 (interlocking validation)

---

### Goal 4: Interlocking Validation and Generation

**Category:** J: Safety & Compliance
**Priority:** High *(re-scoped 2026-07-01 from Critical — not on Goal 10's dependency chain; tracked in #660)*
**Development Estimate:** 4 months

**User Value:**
Users can automatically validate that their interlocking configuration prevents all possible collisions, and optionally generate valid interlocking tables from track layouts. This ensures safety compliance and reduces manual design effort.

**Success Criteria:**
- Automatic generation of interlocking table from track layout
- Validation of user-provided interlocking tables against safety rules
- Clear reporting of any safety violations found
- Verification that no route conflicts are possible under any switch configuration

**Dependencies:** Goal 2 (pathfinding), Goal 3 (collision detection)

**Implementation Notes:**
- Requires formal railway safety rule knowledge
- Consider external railway signaling specialist consultation
- May benefit from formal verification approaches

---

### Goal 5: Save and Restore Simulation State

**Category:** I: System Operations
**Priority:** High *(re-scoped 2026-07-01 from Critical — not on Goal 10's dependency chain; tracked in #666)*
**Development Estimate:** 3 months

**User Value:**
Users can save the complete state of a running simulation at any point and restore it later to continue from that exact moment. This enables debugging, educational checkpoints, and analysis of specific scenarios.

**Success Criteria:**
- A save holds the settings, the seed, the commands and the step number, with the network content and a state checksum
- Exact restoration to the saved state with identical future behavior; a load runs the simulation again up to the saved step
- Multiple save slots supported
- Save/load completes in under 5 seconds for typical scenarios

**Dependencies:** Goal 7 (speed control), Goal 8 (pause)

**Upstream status:** Dependencies (Goals 7, 8) complete. The goal can start now (owner ruling of
2026-12-29, #1908). It uses replay for now (owner decision of 2026-12-30, #677), so it needs no kDisco work:
`bedaHovorka/kdisco#42`, `#43` and `#44` (event queue, RNG state, resume entry point) are not a precondition.
Limit of replay: a save opens only in the same build, kDisco version, network file and platform.

**Implementation Notes:**
- Every input must be deterministic or recorded: the GUI dispatcher, operator commands with their step number, and the
  LLM record during the run
- Consider versioning for save file compatibility
- Foundation for Goals 15 and 18

---

### Goal 6: Performance Metrics Collection

**Category:** F: Research & Analysis
**Priority:** High *(re-scoped 2026-07-01 from Critical — not on Goal 10's dependency chain; tracked in #659)*
**Development Estimate:** 2 months
**Status:** ✅ **COMPLETE (2026-11-25)** — parent issue #659; replanned 2026-10-31, ran in parallel with Goal 1B and finished before Goal 9B starts

**User Value:**
Users can automatically collect key performance indicators during simulation including delays, conflicts, throughput, and utilization. This provides quantitative data for research, capacity analysis, and optimization studies.

**Success Criteria:**
- Real-time dashboard showing current KPIs
- Historical data collection throughout simulation run
- Configurable metrics selection
- Data export capability for external analysis

**Dependencies:** None for the framework itself. Scheduling (replan 2026-10-31): runs in parallel with Goal 1B on branch `goal-6`, stacked on `goal-1B` (PR #1180), and must finish before the first Goal 9B sub-issue starts. SP6 additionally waits for PR #1289 and the Goal 1B stack #1284 -> #1292 -> #1294; SP5 (#676) additionally waits for PR #1289.

**Implementation Notes:**
- Build statistics collection framework
- No kDisco changes: the work publishes through the existing event path (the kDisco-side items SP9 F1/F2 are excluded)
- Foundation for Goals 13, 17, and 18
- The measuring demands formerly kept in `docs/goal9b-demands/` moved into Goal 6 (for example SP12.1 D1/D2 now belong to SP7)

**Branch model:** `goal-6` is branched from `goal-1B`; the draft parent PR `goal-6 -> goal-1B` is retargeted to `develop` when #1180 merges. Sub-PRs target `goal-6` as drafts.

**Sub-issues (task order):**

| Order | Sub-issue | Scope | Depends on |
|-------|-----------|-------|------------|
| 1 | #673 SP2 | History, journey records, thread-safe latest snapshot | - |
| 1 | #674 SP4 | Metric groups, measured overhead | - |
| 2 | #1304 SP6 | Run-end accounting, end-cause classification | SP2; Goal 1B PR #1289 + stack #1284 -> #1292 -> #1294 |
| 2 | #676 SP5 | Run-record contract for every harness | SP2, SP6, PR #1289 |
| 3 | #1305 SP7 | Per-train wait and delay KPIs, capacity pressure | SP6 (#1269 optional) |
| 3 | #1306 SP8 | Performance row, sweep aggregation, native print | SP5 |
| 4 | #675 SP3 | Swing dashboard (may trail Goal 9B's start) | SP2, SP6 |

Same order number = may run in parallel. **Critical path:** SP2 -> SP6 -> SP5 -> SP8 (about 3-4 weeks of work).

**Exit criterion:** SP2, SP4, SP5, SP6, SP7 and SP8 are merged before the first Goal 9B sub-issue starts. Every harness then prints and persists the same run record.

---

### Goal 7: Simulation Speed Control

**Category:** I: System Operations
**Priority:** High *(re-scoped 2026-07-01 from Critical — not on Goal 10's dependency chain; already complete)*
**Development Estimate:** 1 month
**Status:** ✅ COMPLETE

**User Value:**
Users can adjust simulation speed from slow motion (for detailed observation) to fast forward (for quick scenario completion). This provides flexibility for different use cases: slow for education, fast for research batch runs.

**Success Criteria:**
- Speed range from 0.1x (slow motion) to 100x (fast forward)
- Smooth speed adjustment during runtime without artifacts
- Visual indicator of current speed setting
- Keyboard shortcuts for common speed adjustments

**Dependencies:** None (quick win)

**Implementation Notes:**
- The simulation library interface used by the model (historically jDisco, now kDisco/KMP) runs in pure simulation time and has no native wall-clock speed control or synchronization.
- Speed control for `ShuntingLoop` is implemented via the `RealTimeSynch` inner process inside `sim/ShuntingLoop.kt` (enabled by `enableRealTimeSync`, paced by `speedMultiplier`). This resides in the `sim/` package.
- `SimulationRunner` provides a complementary external throttling API (`throttle()`, `awaitIfPaused()`) callable from the simulation thread; this is the designed extension point for future simulation processes that delegate pacing outside the `sim/` package.
- Quick win - implement early for immediate value

---

### Goal 8: Pause and Single-Step Simulation

**Category:** I: System Operations
**Priority:** High *(re-scoped 2026-07-01 from Critical — not on Goal 10's dependency chain; already complete)*
**Development Estimate:** 1 month
**Status:** ✅ COMPLETE

**User Value:**
Users can pause the simulation at any moment and advance it one event at a time for detailed analysis. This is essential for debugging simulation behavior, educational demonstrations, and understanding discrete-event dynamics.

**Success Criteria:**
- Pause at any time with immediate effect
- Single-step by event (advance to next scheduled event)
- Single-step by time increment (advance by configurable time delta)
- Clear indication of paused state and next pending event

**Dependencies:** Goal 7 (speed control)

**Implementation Notes:**
- kDisco supports pause; add single-step capability
- Quick win - implement early for immediate value

---

### Goal 9: Automatic Conflict Detection and Resolution

**Category:** A: Intelligent Automation
**Priority:** Critical *(re-scoped 2026-07-01 from High — direct dependency of Goal 10; superseded by Goal 9B, see "Planned Next Stages")*
**Development Estimate:** 4 months
**Status:** ✅ COMPLETE

**User Value:**
Users receive automatic detection of routing conflicts when multiple trains request the same track resources, with suggested resolution options. This assists manual dispatching and forms the foundation for automated dispatch.

**Success Criteria:**
- Detect conflicts before they cause operational issues
- Provide multiple resolution suggestions ranked by impact
- Allow user selection of preferred resolution
- Learn from user choices to improve future suggestions

**Dependencies:** Goal 1 (multi-train, ✅ complete), Goal 2 (pathfinding, ✅ complete), Goal 3 (collision detection — added 2026-07-01, per detailed design in #531: conflict resolution consumes `CollisionWarning` events from Goal 3 SP2/SP3)

**Implementation Notes:**
- Requires conflict detection logic beyond collision detection
- Consider temporal conflicts (future resource contention)
- Foundation for Goal 10 (AI dispatcher) — now the critical link on the path to the project's top-priority goal

**Completion notes (2026-07-06, revised 2026-12-25):**

This goal is **stage 9A** (owner ruling R1, #1434): only what was done and worked stays in it.
Goal 9B revised the rest. The success criteria above are the original ones; learning from user
choices is not delivered and moved to Goal 9C (#1490).

- SP1–SP7 delivered: `ConflictDetectedEvent` (spatial, at reservation time), a predictive temporal
  detector, the `ConflictResolution` model with `DefaultConflictResolver` candidate generation,
  `ConflictResolutionRanker`, a headless picker, in-memory preference learning and the
  `ConflictResolutionPanel` operator UI wired into `Frame`.
- **Today:** `ConflictDetectedEvent`, `DefaultConflictResolver`, `ConflictResolutionRanker` and
  `ConflictResolutionPanel` exist. The suggestions are advisory and "Apply" is disabled; it never
  moved a train. Real suggestions and a working "Apply" are Goal 9C (#1443), which also removes
  the old resolver and ranker (#1757).
- **The headless picker was removed** (Goal 9B SP2.1, #1453, 2026-11-28, owner ruling R1).
  `AutoConflictResolutionService` was meant to be Goal 10's wiring point. The SP2c.4 ruling (#827,
  2026-07-30) had demoted it to an information source and frozen it by test; that freeze was
  reversed and the service was deleted. The affordance-line feed of the same ruling
  (`ConflictHintLatch`, `AffordanceAnnotator`) existed only on the non-production reference loop
  (#990, #993) and was removed with it.
- **Preference learning was removed** (Goal 9B SP2.2, #1454, owner rulings R1 and R14):
  `StrategyPreferenceStore` and the `sim.conflict` `DispatcherPreferenceStore` were deleted.
- **The temporal detector was removed** (Goal 9B SP2.3, #1455): `TemporalConflictDetector` was
  deleted. Its successor is Goal 3B (#1497). Speed advice moved to Goal 9C (#1493).
- `Goal9ARemovedSymbolsTripwireTest` (`:core`) pins the absence of the removed classes.

---

### Goal 10: AI Dispatcher Routing

**Category:** A: Intelligent Automation
**Priority:** Critical *(re-scoped 2026-07-01 — was the project's top-priority goal)*
**Development Estimate:** 6 months
**Status:** ✅ **COMPLETE (first stage, 2026-08-23)** — tracked in #532

**User Value:**
Users can enable an AI-powered dispatcher that automatically routes trains through complex junctions, managing switch positions and signal states without manual intervention. The dispatcher explains its decisions and allows human override at any time. *Amended 2026-09-25 (#993): the explanation part is not delivered on the production path — see the amended B2 row below; the override capability stands.*

**Success Criteria (as amended 2026-07-30; #532 governs):**
- Autonomous operation handling all routine routing decisions
- Manual override capability at any point
- Explainable decisions — the user can ask "why this route?" **and** "what else was available?"
  *Amended 2026-09-25 (#993): not delivered on the production path — production records no
  per-decision rationale and no affordance annotation; see the 2026-09-25 correction below and
  the amended B2 row.*
- Reliability at ShuntingLoop scale, measured as a success rate over N ≥ 10 runs
- *Dropped:* "performance matching or exceeding the average human dispatcher". No human-dispatcher
  baseline can be collected in this project, so the criterion was unfalsifiable.

**Dependencies:** Goal 2 (pathfinding, ✅ complete), Goal 9 (conflict resolution, ✅ complete), Goal 3 (collision detection — added 2026-07-01, per the detailed design in #532)

**Implementation Notes:**
- Rule-based dispatcher first, LLM dispatcher behind the same seam
- Modular design for incremental enhancement
- The `Dispatcher` seam and `RuleBasedDispatcher` live in `:core`; the Koog + Ollama agent stack
  lives in the `:dispatcher-agent` module

---

#### Goal 10, first stage — completion notes (2026-08-23)

**What shipped:**
- The `Dispatcher` seam plus the deterministic `RuleBasedDispatcher`
  (`core/src/commonMain/.../sim/`), refactored out of `ShuntingLoop`.
- An LLM dispatcher on Koog + a local Ollama model, in the `:dispatcher-agent` module: four
  actuator tools and `DispatchDecisionApplier`. It also shipped a tick loop (`DispatchTickLoop`)
  with `ActionValidator` and `AffordanceAnnotator`, which was never the production loop (see the
  correction below).
- Authority: `DispatcherMode` AUTO / SEMI_AUTO / MANUAL with a persistent override and
  `DispatcherControlPanel` in `:desktop-ui`. SEMI_AUTO used a modal approval dialog; Goal 9B
  replaced it with non-modal rows (`SemiAutoRowHolder`, #1619).
- Explainability: designed as a recorded rationale per decision plus the affordance annotation
  shown at that tick. Neither was produced on the production path (see below).
- A measurement layer: per-run JSON records, a cross-run aggregator, and a headless sweep driver
  (`aiSweep`, manual only — never in CI).

**2026-09-25 correction (#990), revised 2026-12-25:** of the classes named above,
`DispatchTickLoop`, `ActionValidator` and `AffordanceAnnotator`, with the rest of the SP2c tick-loop
island, were a **non-production reference implementation**, not the production loop. Goal 9B SP6
removed that loop (#1617, #1620); `ActionValidator` still exists and has no production
construction site. The four actuator tools and `DispatchDecisionApplier` are production. The
production LLM loop is `AgentLoopDriver` (added in SP0.10), wired in `desktop-ui`'s
`ExampleRegistry.wireDispatcherAgent` since SP0.11 (Issue #733); Goal 9B moved it to its own
dispatcher thread and added a second tool surface (V2). The production path records no
per-decision rationale; the only explanation on it is `no_op`'s optional `reason`, logged at DEBUG
and not kept in the run record (see the B2 row below).

**Amended acceptance contract** (owner-decided 2026-07-30, recorded in #822 §7; #532's body is
the governing text):

| ID | What it says now |
|---|---|
| **A4** | A **measured** success rate: N ≥ 10 runs, gate at **≥ 8/10**. A per-run author breakdown is mandatory. *Changed by Goal 9B (#1619):* a run passes by the rule of `RunReportAggregator` (natural completion, no terminal fallback, a clean term, the actionable-rate term and the exit bar of its example). For an LLM or scripted run the clean term is `CleanRunRule`: only `LLM` and `TIMEOUT_NOOP` may act (an operator, rule, safety-net, expiry, orphan-sweep, emergency-system or watchdog action fails it), no action without an author, complete counters, natural completion, a run file new enough to hold the counters, and no rejected SEMI_AUTO row. One such run that completed naturally and fails the clean term fails the whole arm; a run that ended early costs only its own pass. A rule-based arm keeps the old term `c7Clean` (no `RULE_FALLBACK` and no `SAFETY_NET` action) over every run. |
| **A5** | Demoted and reframed. At ShuntingLoop scale, report **reliability**, not optimality. The optimality comparison moves to Praha (#591) and must there meet an **OR/MILP** yardstick, not only `RuleBasedDispatcher`. |
| **A6** | Split. Real-time ratio ≥ 1× gates the `RuleBasedDispatcher` only (unchanged). The LLM arm was to run acceptance with a **paused clock** (ratio not applicable) — *superseded:* the paused clock (`PausedClockTickBudget`) existed only on the non-production `DispatchTickLoop` reference path, and both were removed (#1620). Since Goal 9B (#1618) a production LLM run is paced by `PacingSimulationController`: the simulation runs at the smaller of the user's speed and a rate that follows the p95 cycle latency (`DispatcherPacing`), and it never waits or pauses for one decision. A headless run starts from a user speed of `PlannerCapabilities.AGENT_MAX_SPEED_MULTIPLIER` (2×); the GUI example does not enforce that cap. The LLM arm records the latency percentiles `latencyP50Ms` / `latencyP95Ms` / `latencyMaxMs`, not the real-time ratio. |
| **B2** | *Amended 2026-09-25 (#993):* production records no per-decision rationale. The only explanation on the production path is `no_op`'s optional `reason`, logged at DEBUG and not persisted. The "Why this route?" button of `DispatcherControlPanel` shows an empty rationale; the decision type that had a rationale list was removed (#1634). The affordance annotation was never produced on the production path, and the reference loop that produced it was removed (#1620). |
| **Non-goal** | The LLM is not responsible for action legality and is **not inside the safety envelope**. The interlocking shields all actions. |
| **Non-goal** | **No deterministic policy component may originate a dispatching action during an LLM run.** *Read since Goal 9B with its pass-bar rule (#1434):* the LLM writes every high-level command and no rule fallback acts. Translating an LLM command into low-level commands is allowed. Route expiry and the orphan sweep stay as a safety net; each time one acts it is counted and the run is not clean. |
| **Paramount example** | `vyhybna.xml` proves **reliability under autonomy**, not optimality. Praha is where a non-deterministic policy has something to win. |
| **Determinism (P8)** | What is delivered is **prompt determinism**: the same recorded snapshot sequence produces a byte-identical prompt sequence. A sampling **seed cannot reach Ollama through Koog (1.1.1 in 2026-08, the same in 1.5.0)**, so decode determinism is not available on the tool-calling path. It is reachable only on a future JSON-only decision mode. |

**Measured A4 outcome** (`docs/GOAL_10_SP2C14_RELIABILITY_REPORT.md`, 60 runs,
`qwen2.5:7b-instruct`, `vyhybna.xml`, 600 simulated seconds):

| Arm / cell | Runs | Passing | Gate (≥ 8/10) |
|---|---|---|---|
| `RULE_BASED` (two independent control sets) | 10 + 10 | 10 + 10 | ✅ PASS |
| `LLM_TOOL_CALLING`, temperature 0.28, history 3 | 10 | 0 | ❌ FAIL |
| `LLM_TOOL_CALLING`, temperature 0.5, history 3 | 10 | 0 | ❌ FAIL |
| `LLM_TOOL_CALLING`, temperature 0.28, history 0 *(shipped default)* | 10 | 5 | ❌ FAIL |
| `LLM_TOOL_CALLING`, temperature 0.5, history 0 | 10 | 3 | ❌ FAIL |
| `LLM_CONSTRAINED_JSON` | 0 | 0 | ➖ retired unmeasured (#991) |

Stated plainly: **the rule-based arm meets A4; the LLM arm does not, in any measured
configuration.** The best cell reaches 5 of 10, three passing runs short of the bar.
`SAFETY_NET` attributions are **zero everywhere** — the deterministic admission net is gone and
stayed gone — while `RULE_FALLBACK` attributions (87 and 14) are the mechanical cause of every
failed autonomy check.

The dominant failure is **structural, not decision quality**: 13 of the 40 LLM runs ended
`TERMINATED_EARLY` on a route-extension stall — a train stands at a STOP signal holding track it
cannot leave because the model stops extending its route. This is a dispatcher decision failure,
not a `:core` defect. Whether it is an **interface** problem or a **model-capacity** problem is
still open: #838 prepared the larger-model diagnostic grid but no run has been made
(`docs/GOAL_10_SP2C15_FRONTIER_DIAGNOSTIC_SETUP.md`).

**Why the first stage closes anyway.** The acceptance contract was deliberately rewritten so that an
honest LLM failure rate is publishable rather than hidden. It is now published. The rule-based
arm carries the reproducibility guarantee, and the **interlocking — not the LLM — carries
safety**, so an unreliable LLM arm cannot make the simulator unsafe. Raising the LLM success
rate is continuing work; it is not a reason to hold the first stage open.

**Moved out of Goal 10.** The old "Goal 10b" work — the agent-to-agent operating language for
inter-dispatcher coordination (#821, GitHub milestone *AI2 Protocol*) — moves into the **new
Goal 12**.

---

### Goal 11: Track Physics — Gradients and Curves

**Category:** E: Advanced Simulation
**Priority:** **Very Low** *(redefined 2026-08-23; was High)*
**Development Estimate:** 3 months
**Status:** 🆕 OPEN (#664 gradients; #665 curves, already retitled "joined with 11")

**Redefined 2026-08-23:** the old Goal 12 (Curved Track Modeling) is **folded into this goal**.
Gradients and curves are one physics goal, because they share the same equations and the same
editor work. The number 12 is reused for a new goal.

**User Value:**
Users can model track gradients and curves that realistically affect train acceleration, braking, speed limits, and energy use. This enables accurate simulation of hilly and winding routes and validation of timetables.

**Scope, deliberately restricted:**
- Keep to what Czech railway conditions really demand, and to what is easy to model and cheap to
  compute. A hump yard ("seřazovací nádraží") uses terrain gradients and some crossing tracks.
- Linear models only in this stage. Non-linear terrain is a later-stage concern of Goal 12, not
  of this goal.
- **The differential-equation solver stays in the application.** The simulator is a combined
  discrete-event and continuous simulation, and dropping the continuous half would close the
  door on this goal and on every later terrain feature. This is the main reason the solver is
  kept even while this goal waits.

**Success Criteria:**
- Configurable grade percentage and curve radius per track section
- Correct effect on acceleration, braking, and speed limit
- Visual indication of gradients and curves in the track editor
- Energy consumption calculation for gradient sections
- Gradients and curves interact correctly in one physics pass

**Dependencies:** None (physics extension)

**Implementation Notes:**
- Extend the existing physics model in the `Train` class
- Consider superelevation (cant) only if a real scenario needs it
- Required for accurate Goal 19 (Czech timetable) validation

---

### Goal 12: Inter-station Tracks and Multiple Dispatcher Agents

**Category:** A: Intelligent Automation
**Priority:** High *(new goal, defined 2026-08-23; seventh in the next-stage order of 2026-12-25)*
**Development Estimate:** 5 months
**Status:** 🆕 OPEN — absorbs #821 (milestone *AI2 Protocol*: #575, #577, #578)

**New goal 2026-08-23.** The number 12 previously held "Curved Track Modeling", which is now
part of Goal 11.

**User Value:**
Users can connect two stations with a real inter-station track and give each station its own dispatcher agent. The two dispatchers must agree on the direction of travel before a train may enter the track between them, exactly as Czech railway rules require. This is also the proof that agent-to-agent coordination works.

**Success Criteria:**
- Two shunting loops, each driven by its own dispatcher agent, in **one** simulation context
- The two dispatchers negotiate the direction of the track between them, and no train enters
  against the agreed direction
- All trains complete their journeys with no conflict events and no operator action

**Scope (first stage):**
- **A2A proof:** two shunting loops with their own agents. Join the east end of loop 1 to the
  west end of loop 2.
- **`InOut` refactor:** today's behaviour becomes `RandomInOut`; `JoinedInOut` is two InOuts
  linked by an `InterstationTrack`.
- **`SimpleInterstationTrack`:** several kilometres long, 3 km by default. Only **one train at a
  time**, even in the agreed direction. At the InOut position it is FREE in the direction leaving
  the station, and has an entry signal ("vjezdové návěstidlo") in the direction toward the
  station, with a distant signal ("předvěst") ahead of it at braking distance ("zábrzdná
  vzdálenost").
- **Negotiation protocol:** build on the inter-agent message protocol (sealed `Message`, 8 speech
  acts). It was removed from `develop` by PR #980 (b3512707); #996 restores it, so Goal 12 builds
  on #996, not on merged code. Use it together with the operating
  language of the Czech railway rules ("dopravní předpisy"). Dispatchers renegotiate direction
  often.
- **Programmatic wiring only.** Editor support for inter-station tracks is a later stage.
- Study the sibling project `../OpenCybele1` for its inter-station and inter-agent communication
  (see its `docs/message-ontology.md`).

**Prepared for, but not built in, the first stage:**
- `InterstationTrackWithBlockPost` — the Czech "hradlo": up to 2 trains in one direction, but at
  most 1 before and 1 after the block post
- Automatic block signalling, and two independent single-direction tracks between stations, where
  the direction is normally fixed for a long period — better throughput and a simpler decision
  between the two stations

**Later stages:**
- A chain of several shunting loops — Jindřichův Hradec → Nová Bystřice.
- A `MainDispatcher` above the station dispatchers. It enforces safety and the timetable and
  judges the negotiation between dispatchers. It talks **only** to subordinate dispatchers and
  never uses the tools that control a station directly. Trains can complain to it, for example
  when one waits too long in a station, and it can resolve collision detections (Goal 9C, #1443).
  No micromanagement. It needs a different model from the station dispatcher — bigger context,
  smaller memory, faster; try gemma4. Its context is a simple chain or graph of stations and
  inter-station tracks with current and maximum capacity, plus the number of trains inside and
  the trains outside the system at the InOuts of the leaf stations (see `../OpenCybele1`).
- Non-linear terrain modelling on inter-station tracks (needs Goal 11).
- Divert a train over another line, and overtake on the open line (#1909, moved from #1496). Overtaking needs
  a double-track line signalled for both directions, with crossovers at both ends (#1914).

**Dependencies:** Goal 10, first stage (✅ complete — the dispatcher seam and agent stack), Goal 1B
(scale and routing scenarios)

---

## Planned Next Stages

These sections describe the stages planned after Goal 10's first stage. They sit together, in the
order they will be worked, rather than beside their first stages. See "Goal Stages" above.

### Goal 1B: Scale and Routing Test Scenarios

**Category:** E: Advanced Simulation
**Priority:** Critical *(was the top-priority work from 2026-08-23 until completion)*
**Development Estimate:** 4 months
**Status:** ✅ **COMPLETE (2026-11-21)** — parent issue #1147, GitHub milestone *Goal 1B*

**Paramount example:** the **Praha hlavní nádraží 5-train scenario** (owner decision
2026-07-11). Goal 10 keeps `vyhybna.xml` as its paramount example; the Praha scale scenario moves
here.

**User Value:**
The scale bar that Goal 1 left unverified is finally closed, with routing tested on real station layouts instead of a two-switch loop.

**Completed 2026-11-21.** Goal 1B is marked done. The demands that Goal 1B wrote for Goal 9B are
indexed in [docs/goal9b-demands/README.md](docs/goal9b-demands/README.md), which says what became
of each one. The demand documents themselves are deleted (2026-12-25).

**Progress (2026-10-29, historical).** The plan is written and tracked in #1147 (sub-issues SP1-SP13, #1148-#1160). ✅ Done: SP1 fail-fast harness (#1148), SP2 station abstraction (#1149), SP4 bounded route search (#1151), SP5 one target-selection path (#1152), SP9 kDisco review (#1156), SP12 routing decomposition (#1159). 🆕 Open: SP3 Červený Újezd (#1150), SP6 (#1153), SP7 (#1154), SP8 (#1155), SP10 (#1157), SP11 (#1158), SP13 (#1160), and #591 last. Per-task Goal 9B demands: [index](docs/goal9b-demands/README.md).

**Scope (as planned).** Build a fresh task plan out of #591's test expectations, its `.md` documents, its code
comments, and the current state of the code. Note that **#591 is an issue, not a pull request**;
its work lives on the branch `feat/issue-591-scale-validation`, where the 5-train case passes and
the 20-train stress case livelocks. The plan must cover:

- What must be implemented as new, and what must be revisited
- Extension of the routing tests
- Generalising the shunting loop into a station
- More complex models, in order of difficulty: Červený Újezd first, Praha last (Praha is hard)
- The refactors this needs
- Tuning of prompts and tool descriptions
- Routing cleanup: smaller classes as simpler testable units, duplicate checks, facades (Goal 10
  shipped a four-condition facade until its deletion by #1460; the kernel entry is `reservePath`),
  and other design patterns
- A large review of kDisco for deadlocks, race conditions, and weak points, including research
  into existing scanners — this produces **new kDisco issues that become prerequisites of this
  goal**
- During the work, write the realistic demands on Goal 9B into an extra `.md` file as part of each
  task — at least a revision, as a retrospective

kDisco prerequisites known today: the package rename (kdisco#53) is consumed. kdisco#42/#43/#44 are not
this goal's work, and Goal 5 does not need them for now (replay, #677). kdisco#83 (filed from #1112: unhandled process
exceptions are absorbed instead of reaching the embedder) was classified by SP9 (#1156); see section 4 of
[SP9-kdisco-review.md](https://github.com/bedaHovorka/interlockSim/blob/4b2dcd625c06cce8a284ab3f5bda3bdf3d6417eb/docs/goal9b-demands/SP9-kdisco-review.md).

**Exit condition:** #591's failing tests are green at the end of the whole plan. That issue is
therefore created **last** in the plan. It runs with low traffic — long lambda times in the
parameters, and a low maximum of concurrent trains.

**Open questions (carried into #1147):**
- Is each item already part of some goal or issue?
- Does it depend on an existing open issue?
- Is the multi-loop example only usable with an agent?

**Dependencies:** Goal 1 (✅ complete), Goal 2 (✅ complete), Goal 10 first stage (✅ complete)

---

### Goal 9B: Realistic Conflict Resolution and Command Threading

**Category:** A: Intelligent Automation
**Priority:** High — second in the next-stage order
**Development Estimate:** 4 months
**Status:** ✅ **CLOSED WITH A LIMITED EXIT (December 2026)** — parent issue #1434, whose body is the
canonical description

**Why.** Goal 9 as shipped is judged **not realistic** (owner decision 2026-07-11). Goal 9B was to
rebuild conflict resolution so that the suggestions are realistic and are actually carried out,
using Goal 10's dispatcher, the Czech railway rules, and the findings written down during Goal 1B.

**How it ended.** The owner closed the goal early (replan of 2026-12-25, rulings R120–R134): it
ends with a documentation close-out and no further live run. **The paramount example is not
proven:** Praha hlavní nádraží on the 16-train level, driven by the LLM alone, with every run
clean.

**Scope, beside what was built:**

| Planned | At the close |
|---|---|
| The **dispatcher on its own thread** (a rebuild of Goal 10 **SP0**: `AgentLoopDriver` and its wiring) | Built |
| A **queue of high-level commands**: routes, and conflict-resolution commands | The queue is built; conflict-resolution commands are not (Goal 9C) |
| A deterministic **routing and command-resolving thread** that reads snapshots | Built; the knot report that the LLM reads moved to Goal 9C (#1441) |
| A **queue of low-level commands**, with a restricting emergency path | Built |
| The **simulation thread** with coroutines | Built |
| Realistic suggestions and an "Apply" that moves a train | Not built (Goal 9C, #1443); "Apply" is disabled and `DispatcherMode.MANUAL` is monitor-only |
| A model that passes the acceptance test on the V2 tools | Not reached (Goal 9C, #1445 and #1446) |
| The exit campaign on the Praha peak-hour timetable | Not run (Goal 9C, #1756) |

The 8 GB VRAM rule of Goal 10 ended for this goal (ruling R11): the budget is the whole 24 GB card.

**Moved out:** the LLM work goes to **Goal 9C** (#1841). The translator and kernel part of the
routing subproject (#1741–#1744) and the bug #1808 go to **Goal 4** (#660). Incremental reservation
is **Goal 2B** (#1499).

**Known limits:** no model passed the V2 acceptance test. The shipped `qwen2.5` profile runs on the
V1 tools. Koog (1.1.1 and 1.5.0) drops a tool call that comes beside text after a tool result (#1830, repaired for
the V2 tools in #1934) and drops earlier reasoning (#1831). The other limits are in
[docs/GOAL_9C_DEMANDS.md](docs/GOAL_9C_DEMANDS.md).

**Dependencies:** Goal 9 (✅ complete), Goal 10 first stage (✅ complete), Goal 1B (✅ complete)

---

### Goal 3B: Snapshot Collision Detection on a Separate Thread

**Category:** J: Safety & Compliance
**Priority:** High — fifth in the next-stage order (owner ruling of 2026-12-25)
**Development Estimate:** 2 months
**Status:** 🆕 PLANNED

**Scope:**
- Detect collisions from a **simulation snapshot**, on a separate thread
- The result is also an **input for the dispatcher**, not only a warning for the user
- Is the successor of the temporal detector that Goal 9B removed (#1497)
- Extends the resolution suggestions, which are rebuilt in Goal 9C (#1443)

**Dependencies:** Goal 3 (✅ complete), Goal 9B (closed; its snapshots and command threads are built)

---

### Goal 2B: Incremental Route Reservation

**Category:** E: Advanced Simulation
**Priority:** Not set
**Development Estimate:** Not estimated
**Status:** 🆕 PLANNED — #1499

**Scope:**
- Reserve a route step by step, with a global block order, instead of the whole route at once
- It is always built **after Goal 3B** (owner ruling R12, #1434)

**Dependencies:** Goal 2 (✅ complete), Goal 3B

---

### Goal 9C: LLM Dispatching after Goal 9B

**Category:** A: Intelligent Automation
**Priority:** Not set
**Development Estimate:** Not estimated
**Status:** 🆕 NOT PLANNED YET — parent issue #1841

**Scope known today** (#1841 and [docs/GOAL_9C_DEMANDS.md](docs/GOAL_9C_DEMANDS.md)):
- The Koog gap #1831 (#1830 is repaired for the V2 tools)
- An accepted model on the V2 tools, and `qwen2.5` on those tools (#1445, #1446)
- The LLM arm, the late-and-bunched arm and the exit campaign on Praha (#1447, #1756, #1836)
- Realistic suggestions, the operator panel and a working "Apply" (#1443)
- The knot report that the LLM reads (#1441)
- A track closure, a switch failure and a train that stops on its route (#1491, #1492)
- Learning from run records (#1490) and research on more than one simulation thread (#1494)

**Start (owner, 2026-12-31).** Goal 9C is planned only when all three are true:
1. all goals planned before it are finished;
2. all bugs are resolved, everywhere, also those in the milestone Goal 9C itself, except #1831 and #1948: these two go
   into a first order of Goal 9C (owner, 2026-12-31);
3. the issues of Goal 9C are the majority of all open issues.

This closes the open point R133 and replaces its two statements: "after Goals 5, 3B and 12" (drift list of
#1434) and "after #1823" (owner, 2026-12-24; #1823 is closed since 2026-12-27).

**Dependencies:** Goal 9B (closed)

---

## Detailed Goal Descriptions (continued)

### Goal 13: Graphical Timetable Visualization

**Category:** F: Research & Analysis
**Priority:** High
**Development Estimate:** 3 months

**User Value:**
Users can view simulation results as graphical timetables (time-distance diagrams), the standard visualization tool in railway planning. This enables analysis of train conflicts, capacity utilization, and schedule optimization.

**Success Criteria:**
- Standard time-distance diagram format
- Interactive zoom and pan
- Train path highlighting and selection
- Export to PDF and image formats

**Dependencies:** Goal 6 (metrics collection)

**Implementation Notes:**
- New Swing visualization component
- Consider integration with existing timeline concepts

---

### Goal 14: Custom Train Types

**Category:** E: Advanced Simulation
**Priority:** High
**Development Estimate:** 2 months

**User Value:**
Users can define custom train types with specific performance characteristics (acceleration, maximum speed, braking curves, length). This enables simulation of realistic mixed traffic with different train categories.

**Success Criteria:**
- Configurable acceleration curves, max speed, length, braking performance
- Train type library with save/load capability
- Pre-built types for common categories (passenger, freight, high-speed)
- Easy assignment of types to simulated trains

**Dependencies:** None (parameter configuration)

**Implementation Notes:**
- Extend Train class with configurable parameters
- Consider XML schema extension for train type definitions

---

### Goal 15: Railway Interlocking Tutorials

**Category:** C: Educational
**Priority:** High
**Development Estimate:** 3 months

**User Value:**
Users new to railway interlocking can learn fundamentals through interactive step-by-step tutorials. This preserves InterlockSim's educational heritage and enables use in academic settings.

**Success Criteria:**
- 5+ tutorial scenarios covering basic to intermediate concepts
- Progress tracking across tutorial completion
- Checkpoint system using save/restore functionality
- Optional assessment/quiz mode

**Dependencies:** Goal 5 (save/restore for checkpoints)

**Implementation Notes:**
- Content development alongside technical implementation
- Consider collaboration with railway education institutions

---

### Goal 16: Signal Explanation Mode

**Category:** C: Educational
**Priority:** High
**Development Estimate:** 2 months

**User Value:**
Users can click on any signal to see a detailed explanation of why it shows its current aspect (red, green, etc.). This teaches the logic of interlocking systems and helps debug configuration issues.

**Success Criteria:**
- Click any signal to see state reasoning
- Animated state transitions showing cause and effect
- Clear explanation of blocking conditions
- Integration with tutorial scenarios

**Dependencies:** None (UI enhancement)

**Implementation Notes:**
- Requires introspection of signal state logic
- Build explanation templates for common states

---

### Goal 17: CSV/Excel Export

**Category:** D: Data Integration
**Priority:** High
**Development Estimate:** 1 month

**User Value:**
Users can export simulation results to CSV or Excel format for analysis in external tools (spreadsheets, statistical packages, databases). This enables research workflows and integration with other analysis tools.

**Success Criteria:**
- Export events, metrics, and train positions
- Configurable column selection
- Support for both CSV and Excel formats
- Scheduled automatic export during batch runs

**Dependencies:** Goal 6 (metrics - data source)

**Implementation Notes:**
- Quick win - straightforward file I/O implementation
- Consider Apache POI for Excel format

---

### Goal 18: Visual Train Timeline

**Category:** F: Research & Analysis
**Priority:** High
**Development Estimate:** 3 months

**User Value:**
Users can view a visual timeline of all train movements for post-simulation review. Clicking on timeline events jumps to that simulation state for detailed analysis.

**Success Criteria:**
- Interactive timeline with zoom capability
- Click to jump to specific simulation point (requires Goal 5)
- Visual indication of conflicts and delays
- Export timeline as image

**Dependencies:** Goal 6 (metrics), Goal 5 (save/restore for jumping)

**Implementation Notes:**
- New timeline UI component
- Integration with save/restore for state jumping

---

### Goal 19: Czech Timetable Import

**Category:** D: Data Integration
**Priority:** High
**Development Estimate:** 4 months

**User Value:**
Users can import Czech railway timetables in GVD/KADR format to simulate real-world schedules and validate simulation accuracy against actual operations. This enables research validation and practical railway applications.

**Success Criteria:**
- Parse standard GVD/KADR timetable format
- Map timetable stations to network elements
- Generate train schedules from imported data
- Validate simulation results against timetable

**Dependencies:** Goal 11 (gradient and curve physics, for accurate timing)

**Implementation Notes:**
- Requires GVD/KADR format research and documentation
- Contact Czech railway authorities for format specifications
- Consider fallback to simplified publicly available format

---

### Goal 20: Comprehensive Accessibility

**Category:** B: User Experience
**Priority:** Medium
**Development Estimate:** 3 months

**User Value:**
Users with disabilities can fully use InterlockSim through comprehensive accessibility support including themes, keyboard navigation, and screen reader compatibility. This ensures inclusive design and expands the potential user base.

**Success Criteria:**
- WCAG 2.1 AA compliance
- Dark mode and colorblind-friendly themes
- Full keyboard navigation (no mouse required)
- Screen reader compatibility for core workflows

**Dependencies:** None (can implement incrementally)

**Implementation Notes:**
- Accessibility specialist consultation recommended
- Implement incrementally across releases

---

## Implementation Strategy

**Order of the next goals, owner ruling of 2026-12-25:** Goal 5, then Goal 4, Goal 3B, Goal 2B and
Goal 12. Goal 9C comes after them: it is planned only when its three start conditions are true (owner,
2026-12-31; see the Goal 9C section). This order wins over the older order in this document.
Goal 5 can start now (ruling of 2026-12-29; see the Goal 5 section).

**Re-planned 2026-08-23.** Phase 0 is **finished**: Goal 3, Goal 9, and Goal 10's first stage are all
complete. The new highest-priority block is **Next Stages** below — Goal 1B, then Goal 9B, then
Goal 12, then Goal 3B. Phases 1-2 hold the remaining High/Medium work and can proceed in parallel
with, but never ahead of, Next Stages if a second developer is available.

*Historical:* the 2026-07-01 plan put Goal 10 at the top and made Goal 3 → Goal 9 → Goal 10 the
only critical path. That path is now closed.

### ✅ Already complete (pre-dates this re-plan)

| Goal | Title | Months | Notes |
|------|-------|--------|-------|
| 1 | Multi-Train Simulation | 6 | Complete — foundation of Goal 10's dependency chain |
| 2 | Automatic Path Finding | 3 | Complete — direct dependency of Goal 9 and Goal 10 |
| 7 | Simulation Speed Control | 1 | Complete — no longer Critical (not on Goal 10's path) |
| 8 | Pause and Single-Step | 1 | Complete — no longer Critical (not on Goal 10's path) |

**Complete total: 11 months** (already delivered; excluded from the remaining-effort totals below).

### ✅ Phase 0: Critical Path to Goal 10 — COMPLETE (2026-08-23)

| Goal | Title | Months | Status | Tracking |
|------|-------|--------|--------|----------|
| 3 | Collision Detection and Warning | 2 | ✅ Complete | #610 |
| 9 | Automatic Conflict Detection and Resolution | 4 | ✅ Complete | #531 |
| 10 | AI Dispatcher Routing (first stage) | 6 | ✅ Complete | #532 |

**Phase 0 Total: 12 months, delivered.**

**Delivered:**
- Collision warnings + auto-pause/halt (Goal 3)
- Ranked, learnable conflict resolution (Goal 9)
- Autonomous, explainable AI dispatcher with human override (Goal 10, first stage). The LLM arm's
  measured success rate is published and is **below** the A4 bar — see Goal 10's completion
  notes.

### Next Stages (highest priority — strictly sequential)

**Objective (2026-08-23 wording; the current order of 2026-12-25 stands in the table below):** close Goal 1's unverified scale bar, then rebuild conflict resolution on realistic
demands, then connect stations to each other. Nothing in Phases 1-2 should take developer time
away from this phase.

| Order | Goal | Title | Months | Rationale | Tracking |
|-------|------|-------|--------|-----------|----------|
| 1 | 1B | Scale and Routing Test Scenarios | 4 | ✅ **Complete 2026-11-21.** Closed #591; produced the routing cleanup and the kDisco review everything else needs | #1147 (parent), #591 (exit condition), milestone *Goal 1B* |
| 2 | 9B | Realistic Conflict Resolution and Command Threading | 4 | Closed with a limited exit (replan of 2026-12-25) | #1434 |
| 3 | 5 | Save and Restore Simulation State | 3 | Can start (ruling of 2026-12-29); uses replay, so it needs no kDisco work for now (#677) | #666 |
| 4 | 4 | Interlocking Validation and Generation | 4 | Also holds #1741–#1744 and #1808 from Goal 9B | #660 |
| 5 | 3B | Snapshot Collision Detection on a Separate Thread | 2 | Feeds the resolution suggestions of Goal 9C | #1497 |
| 6 | 2B | Incremental Route Reservation | Not estimated | Always after Goal 3B | #1499 |
| 7 | 12 | Inter-station Tracks and Multiple Dispatcher Agents | 5 | Needs the Goal 10 dispatcher seam and Goal 1B's routing cleanup | #821 |
| later | 9C | LLM Dispatching after Goal 9B | Not estimated | Planned only when three conditions are true (see Goal 9C) | #1841 |

**Next Stages totals** were not recalculated after the new order of 2026-12-25. The older total of
15 months counted Goals 1B, 9B, 12 and 3B only.

### Phase 1: High-Priority Enhancement (parallel to Phase 0, non-blocking)

**Objective:** Everything re-scoped from Critical to High, plus the pre-existing High-priority goals — none of these block Goal 10, so they only consume developer capacity beyond what Phase 0 needs.

| Goal | Title | Months | Rationale | Tracking |
|------|-------|--------|-----------|----------|
| 6 | Performance Metrics | 2 | ✅ **Complete 2026-11-25.** Replanned 2026-10-31: parallel with Goal 1B (branch `goal-6` on `goal-1B`, #1180), no kDisco changes, SP2+SP4 -> SP6+SP5 -> SP7+SP8 -> SP3, critical path SP2 -> SP6 -> SP5 -> SP8; SP2, SP4, SP5, SP6, SP7, SP8 must merge before Goal 9B starts; foundation for Goals 13, 17, 18 | #659 |
| 5 | Save/Restore State | 3 | **Now row 3 of the Next Stages order (ruling of 2026-12-25), out of this parallel table.** Dependencies (Goals 7, 8) complete; uses replay, so it needs no kDisco work for now (#677, decision of 2026-12-30); foundation for Goals 15, 18 | #666 |
| 4 | Interlocking Validation | 4 | **Now row 4 of the Next Stages order (ruling of 2026-12-25), out of this parallel table.** Depends on Goal 2 (done) + Goal 3 (Phase 0) | #660 |
| 11 | Track Physics: Gradients and Curves | 3 | No dependencies. **Very Low priority** — kept because the differential-equation solver must stay in the application | #664, #665 |
| 14 | Custom Train Types | 2 | No dependencies | #667 |
| 16 | Signal Explanation | 2 | No dependencies | #669 |
| 13 | Graphical Timetable | 3 | Depends on Goal 6 | #661 |
| 17 | CSV/Excel Export | 1 | Depends on Goal 6 | #662 |
| 18 | Visual Timeline | 3 | Depends on Goal 6 + Goal 5 | #663 |
| 15 | Tutorials | 3 | Depends on Goal 5 | #668 |
| 19 | Czech Timetable Import | 4 | Depends on Goal 11 | #670 |

**Phase 1 Total: 30 months sequential, ~16-18 months with parallelization** (most items are independent leaves or single-hop dependents — high parallelization potential, unlike Phase 0).

### Phase 2: Medium-Priority Polish

| Goal | Title | Months | Rationale | Tracking |
|------|-------|--------|-----------|----------|
| 20 | Accessibility | 3 | No dependencies; can be implemented incrementally alongside any other phase | #671 |

**Phase 2 Total: 3 months**, absorbable into Phase 0/1 developer downtime rather than scheduled as a separate block.

---

## Total Development Effort

| Phase | Sequential | Parallel (2 devs) |
|-------|------------|-------------------|
| ✅ Complete (Goals 1, 2, 7, 8) | 11 months | — (done) |
| ✅ Phase 0: Critical Path to Goal 10 (Goals 3, 9, and Goal 10's first stage) | 12 months | — (done) |
| Next Stages *(estimate of 2026-08-23: 1B → 9B → 12 → 3B; totals not recalculated after the 2026-12-25 order)* | 15 months | 15 months *(no parallelization — strictly sequential)* |
| Phase 1: High-Priority Enhancement | 30 months | ~16-18 months |
| Phase 2: Medium-Priority Polish | 3 months | ~2 months (absorbed) |
| **Total (all goals and named stages)** | **71 months** | **~46 months** |
| **Remaining (excl. complete)** | **42 months** | **~30-32 months** |

**Resource Options:**
- 1 developer: Next Stages alone is a ~1.3-year commitment; full remaining scope ~4 years.
- 2 developers: 1 dedicated to Next Stages (5 → 4 → 3B → 2B → 12, owner ruling of 2026-12-25), 1 covering Phase 1/2 in the background.
- Phased funding: fund Next Stages to completion first (Goal 1B unblocks everything after it); revisit Phase 1/2 scope afterward.

---

## Risk Assessment

**Re-scoped 2026-08-23:** Goal 10's critical path is closed, so risk priority now follows
**Next Stages** (estimate of 2026-08-23): Goal 1B → Goal 9B → Goal 12 → Goal 3B; the order of 2026-12-25
(Goal 5, Goal 4, Goal 3B, Goal 2B, Goal 12) replaces it, and Goal 5 uses replay, so its schedule does not depend on kDisco work for now (#677). Goal 1B inherited the highest
schedule risk, because it owns the kDisco deadlock and race-condition review that everything after it depends on.
Goal 11 is Very Low priority and carries no schedule risk.

**Re-scoped 2026-07-01 (historical):** risk priority followed Goal 10's critical path (Goal 3 → Goal 9 → Goal 10). Goal 1's risk is resolved (complete). Goal 9 is promoted out of Medium-Risk into High-Risk, since it now sits directly on the only path to the top-priority goal. Goal 4's demotion to High priority does not reduce its underlying technical risk (still formal-verification-heavy) — it stays Medium-Risk, just no longer schedule-critical.

### High-Risk Goals

**✅ Resolved — Goal 1: Multi-Train Simulation**
- **Risk (historical):** kDisco scheduler may require fundamental architectural changes; concurrent entity management introduces race conditions and event ordering complexity.
- **Outcome:** Complete. No DSOL migration was needed; kDisco's atomic block reservation approach (see #601/#603) held up. Kept here for historical record only — no longer an active risk.

**Goal 9: Automatic Conflict Detection and Resolution** *(promoted from Medium-Risk 2026-07-01 — now on Goal 10's critical path)*
- **Risk (historical):** Algorithm complexity for temporal conflicts (future resource contention, configurable lookahead); the ranking-and-learning loop was new design surface with no prior art in this codebase.
- **Impact (historical):** Critical — it directly blocked Goal 10. Both are complete. Goal 9B removed the temporal detector and the preference learning; the open risk, realistic suggestions, is now in Goal 9C (#1443).
- **Mitigation (historical):**
  - Start with simple spatial-conflict detection (#580) before temporal (#583), enhance iteratively — sequencing already reflected in #531's sub-task order
  - Keep preference learning (#592) as the last sub-task, behind a working rule-based ranking engine (#588)

**✅ Resolved (first stage) — Goal 10: AI Dispatcher Routing**
- **Risk (historical):** planning algorithm complexity; integration with pathfinding; explainability requirements limiting algorithm choices.
- **Outcome:** first stage complete 2026-08-23. The mitigations held: the rule-based dispatcher came
  first and passes A4 at 10/10, the seam kept the LLM swappable, and SEMI_AUTO exists as a
  fallback. **One risk was realised:** the LLM arm's measured success rate is below the ≥ 8/10
  gate in every configuration, on a route-extension stall. That is now a Goal 12 and Goal 1B
  concern (Goal 1B since complete; the LLM-arm continuation is Goal 9C, #1753),
  not a Goal 10 blocker, because the interlocking — not the LLM — carries safety.

**Goal 1B: Scale and Routing Test Scenarios** *(new highest schedule risk 2026-08-23)*
- **Risk:** the 20-train Praha stress case livelocks today; the kDisco deadlock and race-condition
  review may produce prerequisite kDisco issues of unknown size; routing cleanup touches code that
  Goal 10 depends on.
- **Impact:** Critical — Goal 9B, Goal 12, and Goal 3B all wait behind it.
- **Mitigation:**
  - Order the models by difficulty: Červený Újezd first, Praha last
  - Run with low traffic first — long lambda times, low maximum of concurrent trains
  - Create the #591 closing task **last** in the plan, so the failing tests are the exit condition
  - ✅ Research existing scanners before hand-auditing kDisco (done in SP9, #1156)

**Goal 19: Czech Timetable Import**
- **Risk:** GVD/KADR format may be undocumented, proprietary, or vary between sources; data quality inconsistencies
- **Impact:** Medium - primarily affects validation use case; unaffected by the 2026-07-01 re-plan since it was never on Goal 10's path
- **Mitigation:**
  - Contact Czech railway authorities early for documentation
  - Start with simplified publicly available format
  - Build robust parser with comprehensive error handling
  - Consider alternative data sources (OpenRailwayMap, GTFS)

### Medium-Risk Goals

| Goal | Risk | Mitigation |
|------|------|------------|
| 4: Interlocking Validation | Requires formal safety rule knowledge | External specialist consultation |
| 5: Save/Restore State | kDisco process serialization complexity | Incremental implementation, test extensively |

### Dependency Risks

```
Critical Path A (CLOSED 2026-08-23): Foundation -> Safety -> AI
  Goal 1 (done) -> Goal 2 (done) -> Goal 3 (done) -> Goal 9 (done) -> Goal 10 first stage (done)
  Kept for historical record only.

Critical Path B (the ONLY schedule-critical path as of 2026-08-23): Scale -> Realism -> Network
  Goal 1B (scale + routing cleanup + kDisco review)
    -> Goal 9B (realistic conflict resolution, specified during 1B)
    -> Goal 12 (inter-station tracks, several dispatcher agents)
    -> Goal 3B (snapshot collision detection)
  Risk: a delay in Goal 1B delays all three stages behind it, with no other goal absorbing the
  slack. Goal 1B also owns an unbounded piece of work — the kDisco deadlock and race-condition
  review — whose findings become its own prerequisites.
  Update 2026-12-25: Goal 1B is complete and Goal 9B is closed with a limited exit. The owner set a
  new order: Goal 5, Goal 4, Goal 3B, Goal 2B, Goal 12. The place of Goal 9C was open then.
  Update 2026-12-31: Goal 9C comes after these goals, under the three start conditions in its section.

Critical Path 1: Safety Chain (re-scoped to High priority, no longer schedule-critical)
  Goal 1 (multi-train, done) -> Goal 3 (collision, shared with Path A) -> Goal 4 (interlocking)
  Risk: Goal 4 now only risks its own schedule, not Goal 10's - demoted from Critical to High.

Critical Path 2: Analytics Chain (re-scoped to High priority, no longer schedule-critical)
  Goal 6 (metrics; parallel with Goal 1B, before Goal 9B) -> Goal 13 (timetable viz) -> Goal 18 (timeline)
  Risk: Entirely independent of Goal 10 - can proceed in parallel with Phase 0 without
  any risk of delaying the top-priority goal.
```

---

## Resource Requirements

### Team Composition

**Minimum Team (1 developer):**
- Full-stack Kotlin/Java developer with Swing experience
- Timeline: ~4-5 years for all 20 goals
- Suitable for: Hobby project, academic research, individual contributor

**Recommended Team (2 developers):**
- 1 backend developer (simulation logic, AI, data)
- 1 frontend developer (UI, visualization, tutorials)
- Timeline: ~3 years for all 20 goals
- Suitable for: Funded project, commercial development

### Required Skills

**Core Skills (Required):**
- Kotlin/Java development (primary language)
- Swing GUI development (existing framework)
- Discrete-event simulation concepts
- Test-driven development
- Git version control

**Domain Skills (Can Learn):**
- Basic railway operations and terminology
- Interlocking system concepts
- Railway signaling principles

**Specialized Skills (For Specific Goals):**
- Goal 4: Formal verification concepts
- Goal 10: AI/ML, planning algorithms
- Goal 19: Czech language (for documentation)
- Goal 20: WCAG accessibility standards

### External Expertise (Optional)

| Expert | Goals Supported | Engagement |
|--------|-----------------|------------|
| Railway signaling specialist | Goal 4 | 2 weeks consultation |
| Czech railway timetable expert | Goal 19 | 1 week + format documentation |
| Accessibility specialist | Goal 20 | 1 week WCAG compliance review |

---

## Appendix: Decision Process

### Five-Meeting Planning Process

**Meeting 1: Railway System Vision (90 min)**
- Generated 86 initial goal ideas (target: 50)
- Reviewed thesis documentation and source code TODOs
- Identified target users and pain points
- Established functional (not technical) focus

**Meeting 2: Technology & AI Exploration (90 min)**
- Generated 89 additional goal ideas
- Total: 170+ goals across 10 categories
- Research presentations on AI, architecture, modern tools
- Added Safety & Compliance category (J)

**Meeting 3: Goal Prioritization & Filtering (120 min)**
- Individual rankings by all 4 team members
- Consensus analysis identified 16 high-agreement goals
- Applied 6 systematic filters
- Reduced to 45 prioritized candidates

**Meeting 4: Final Selection & Refinement (120 min)**
- Feasibility review by kotlin-tech-lead
- Domain validation by railway-engineer
- Final selection of 20 goals from 45 candidates
- Detailed specifications written

**Meeting 5: Cost Estimation & Strategy (120 min)**
- Effort estimates for all 20 goals
- Three-phase implementation strategy
- Risk assessment and mitigation
- Resource requirements defined
- Document approved and published

### Selection Criteria Applied

1. **User Value:** Does this enable something users couldn't do before?
2. **Technical Feasibility:** Can this be implemented with reasonable effort?
3. **Alignment:** Does this fit InterlockSim's educational heritage?
4. **Success Criteria:** Can we define clear, measurable outcomes?
5. **Scope:** Is the implementation scope reasonable?
6. **Dependencies:** Are prerequisites achievable first?

### Goals Deferred

The following categories of goals were deferred for future consideration:

- **Platform Goals (Web/Mobile):** 12+ month architectural changes required
- **ETCS Signaling:** Defer until Czech signaling complete
- **Multi-User Collaboration:** Requires server infrastructure
- **Advanced AI Learning:** Requires mature AI dispatcher foundation

---

**Document Version:** 1.2
**Created:** 2026-01-09
**Last Updated:** 2026-12-31 (#1954) — condition 2 for the start of Goal 9C: #1831 and #1948 go into its first order.
**Previously Updated:** 2026-12-31 (#1916) — the three start conditions of Goal 9C (owner, 2026-12-31).
**Previously Updated:** 2026-12-31 (#1908) — Goal 5 uses replay for now and needs no kDisco work (owner decision of 2026-12-30, #677).
**Previously Updated:** 2026-12-30 (#1915) — Goal 5 can start (ruling of 2026-12-29); diversion and overtaking moved from #1496 to Goal 12 (#1909).
**Previously Updated:** 2026-12-25 (#1764, #1734) — Goal 9B closed with a limited exit; Goal 9 named stage 9A; Goals 2B and 9C added; the A4, A6 and B2 rows and the text about removed classes brought up to date; the Goal 2 record added; the owner's order of the next goals (Goal 5, Goal 4, Goal 3B, Goal 2B, Goal 12; Goal 9C open) set into both tables and the strategy, resource, risk and totals texts.
**Previously Updated:** 2026-11-25 (#659) — Goal 6 marked complete.
**Previously Updated:** 2026-10-31 (#659) — Goal 6 replanned: parallel with Goal 1B on branch `goal-6`, finishes before Goal 9B, no kDisco changes, measuring demands moved from `docs/goal9b-demands/` into Goal 6.
**Last Revised:** 2026-08-24 (#839, SP2c.16) — restated the **Goal Stages** convention in the owner's own wording (the first stage carries no letter, so "Goal 10 stage A" is now "Goal 10, first stage" throughout); marked **Goal 10's first stage complete** and recorded the amended acceptance contract (#822 §7) together with SP2c.14's measured A4 result, including the LLM arm's failure to reach the ≥ 8/10 gate; corrected the P8 determinism claim (a sampling seed cannot reach Ollama through Koog 1.1.1 — prompt determinism only); **redefined Goal 11** to cover gradients *and* curves at Very Low priority, folding in the old Goal 12; **created a new Goal 12** for inter-station tracks and multiple dispatcher agents, absorbing #821; added brief **Goal 1B, 9B, 3B** sections and the new **Next Stages** block (1B → 9B → 12 → 3B); restructured Implementation Strategy, Total Development Effort, and Risk Assessment accordingly; renamed the "Phase 0B" block to **Next Stages** and the two live dependency chains to **Critical Path A** (closed) and **Critical Path B** (the schedule-critical one), per review on PR #954
**Previously Revised:** 2026-07-01 — re-prioritized around Goal 10 as the top-priority goal; only its dependency chain (Goal 1 → 2 → 3 → 9 → 10) remained Critical; Goal 9/Goal 10 dependency lines reconciled with the GitHub issue tracker (#531, #532) to include Goal 3
**Approved By:** traffic-simulation-expert, agent-architect, kotlin-tech-lead, railway-engineer
**Next Review:** After Goal 1B completion
