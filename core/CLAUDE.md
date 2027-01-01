# CLAUDE.md — :core

Guidance for Claude Code when working in the `:core` subproject. Repo-wide rules
(English-only output, Koin rules, code quality) live in the
[root CLAUDE.md](../CLAUDE.md); how a heavy test is run stands in the root file and the skill `heavy-tests`,
and the cases of this module are in this file.

`:core` is the Kotlin Multiplatform heart of the simulator: domain model,
simulation engine integration, and XML layer. Targets: `jvm` (primary) and
`linuxX64` (built only on a Linux host).

## Build and Test

```bash
./gradlew :core:jvmTest                     # Unit tests (excludes integration/heavy tags)
./gradlew :core:allTests                    # All targets, incl. linuxX64Test on Linux
./gradlew :core:integrationTest             # @Tag("integration-test"), single fork
./gradlew :core:heavyTest                   # Manual only: skill heavy-tests
./gradlew :core:checkCoreCommonMainPurity   # commonMain purity gate (part of check)
./gradlew :core:docLineAnchorCheck          # doc line-anchor tripwire (docs/**/*.md)
./gradlew :core:dtMaxSingleSiteCheck        # dtMax single-site tripwire (every module's src)
./gradlew :core:navListingCallersCheck      # switch-blind listing-caller tripwire (every module's src)
./gradlew :core:crossThreadStopCheck        # no cross-thread Simulation.stop() tripwire (every module's src)
./gradlew :core:armCommandExecutionFactoryCheck  # arm executor/hold-port factory tripwire (every module's src)
./gradlew :core:emptyRouteTableCheck        # empty route table only on the rule-based wirings (every module's src)
./gradlew :core:renewRouteProducerCheck     # low-level RenewRoute producer tripwire (every module's src)
./gradlew :core:deferredCancelRegistrationCheck  # deferred-cancel registration caller tripwire (every module's src)
```

- **Purity gate:** `checkCoreCommonMainPurity` fails the build if
  `src/commonMain/kotlin` references `java.*`, `javax.*`, `android.*`, or
  `System.*`. Move such usages to `jvmMain` actuals.
- **Doc line anchors are forbidden:** `docLineAnchorCheck` runs `DocLineAnchorTripwireTest`
  (`jvmTest/.../docs/`), which scans `docs/**/*.md` and fails on any `Name.kt:123` anchor.
  Reference code by symbol instead.
- **dtMax has one production site:** `dtMaxSingleSiteCheck` runs `DtMaxSingleSiteTripwireTest`
  (`jvmTest/.../sim/`), which greps every module's `src/` trees (declared as the task's inputs,
  #1377) and fails on any `dtMax = …` statement outside `Generator.startAction` and its test allowlist.
- **Switch-blind listing callers:** `navListingCallersCheck` (Issue #1466) runs
  `SwitchBlindListingCallersTest`, which pins the production callers of `findAllTopologicalPaths`
  across every module's `src/` trees (also declared as the task's inputs).
- **No cross-thread `Simulation.stop()`:** `crossThreadStopCheck` (Issue #1485) runs
  `NoCrossThreadSimulationStopArchitectureTest`: a kDisco `Simulation.stop()` appears only in the three
  allowed `DefaultSimulationContext` functions, and the run watchdog's package never stops, pauses or interrupts.
  These tripwire tests run only on their own tasks, which finalize `jvmTest` and are part of `check`
  (`docLineAnchorCheck` finalizes `jvmTest` the same way).
- **One factory for an arm's executor and hold port:** `armCommandExecutionFactoryCheck` (Issue #1582) runs
  `ArmCommandExecutionFactoryArchitectureTest`: a `NetworkCommandExecutor(` or `DefaultTrainLifecyclePort(`
  construction appears only in `command/ArmCommandExecution.kt`; every module's `src/` trees are declared inputs of
  its task, so a violation added in `desktop-ui`, `dispatcher-agent` or `fast-sim` alone cannot hide in an
  up-to-date `jvmTest`.
- **The route table in production (R44):** `emptyRouteTableCheck` (Issue #1588) runs `EmptyRouteTableTripwireTest`:
  in the main sources of `:core`, `:dispatcher-agent`, `:desktop-ui` and `:fast-sim`, `RouteTable.EMPTY` is spelled
  only in `wireSynchronousDispatcher` and in `desktop-ui`'s `armRouteTableOf` (the planner-less
  `wireDispatcherAgent`), and `:fast-sim` names no route table. Every other arm gets the table of the public entry
  `context.navigation.buildRouteTable`, built at wiring before `run()`.
- **Only a `renew_route` command renews a route:** `renewRouteProducerCheck` (Issue #1589) runs
  `RenewRouteProducerArchitectureTest`: a `LowLevelCommand.RenewRoute` is built only by `RouteIdTranslation`
  (the translation of a dispatcher's `renew_route`) and decoded only by the replay `CommandCodec`; no translator,
  applier, hold, sweeper or control arm renews by itself. Every module's `src/` trees are inputs of its task.
- **The V1 decision family is retired (Issue #1634):** the `Dispatcher` seam returns `HighLevelCommand`, and
  `retiredDecisionTypesCheck` runs `RetiredDispatchDecisionArchitectureTest`, which fails when any source of any
  module, KDoc included, names the retired decision type, its kind enum, its signal and switch subtypes or the
  deleted path-command translator (and `RetiredHoldDecisionArchitectureTest`, #1483). The recorded wire names
  (`ReleaseRoute`, `NoAction`) are strings and stay. Every module's `src/` trees are inputs of its task.
- **Only the command executor registers a deferred cancel:** `deferredCancelRegistrationCheck` (Issue #1664) runs
  `DeferredCancelRegistrationArchitectureTest`: the port's `registerDeferredTrainCancel` / `registerDeferredRouteCancel`
  are called only by `NetworkCommandExecutor`, and the kernel's `rememberDeferred…Cancel` only by
  `DefaultNetworkActuatorPort`, so the kernel's time release completes only a dispatcher's cancel, never a sweeper or
  expiry deferral. Every module's `src/` trees are inputs of its task.
- **`linuxX64Test` JUnit XML reports are disabled** in `core/build.gradle.kts` — a
  workaround for a Gradle × Kotlin/Native race
  ([gradle/gradle#33990](https://github.com/gradle/gradle/issues/33990), KT-69896)
  where concurrent stdout/stderr forwarding corrupts Gradle's binary test-result
  index (`Multiple entries with same key`) even when all tests pass. Do not
  re-enable without confirming the upstream fix. The record of this task is
  `core/build/test-logs/linuxX64Test.log` (CI artifact `test-logs-core-native-<sha>`).
  The same `Could not write XML test results` symptom has been seen on JVM test
  tasks: on `:desktop-ui`/`:dispatcher-agent` `integrationTest` with 0 real
  failures ([#1011](https://github.com/bedaHovorka/interlockSim/issues/1011)), and
  on 2026-10-01 under heavy machine load (load average ~90) on
  `:core:integrationTest` and `:desktop-ui:test` (that `:desktop-ui:test` run also
  had one real, load-induced timeout failure).
  **Test logging therefore stays on one console stream** (#1011): every
  `logback-test.xml` sends its console output to stdout only — the former
  `System.err` twin wrote each ERROR event twice, and Gradle drains a test JVM's
  two streams with two forwarding threads. That concurrency is the suspect
  mechanism behind the JVM XML failures — upstream only proves it for Kotlin test
  tasks, so for JVM `Test` tasks it is a probable cause and the single-stream
  policy is a precaution, not a confirmed fix. A per-module
  `TestLoggingSingleStreamTest` tripwire fails if a stderr appender reappears
  (desktop-ui's stdout `SPIKE_MEASUREMENTS` appender for the SP2c.26 F1 spike
  tests is unaffected). Gate evidence is still taken from a complete re-run's
  XML, never from a failed attempt.
- **`clean` is ordered before other build tasks** by the root build script (#1011);
  the aggregate `cleanAllTests` task is excluded to avoid a task-graph cycle.
  With `org.gradle.parallel=true`, Gradle gives no ordering between one project's
  `clean` and another project's work, so a `clean build …` gate could compile
  `:core-test`/`:dispatcher-agent` against `:core` jvm classes a `clean` was
  deleting (`Unresolved reference: SimulationContext`). The `mustRunAfter` block in
  the root `build.gradle.kts` supplies the ordering no dependency edge can express.
- **`generateNativeResourceRoot`** generates `NATIVE_RESOURCE_ROOTS` with
  **absolute** paths to the resource directories of `:core` and `:core-test`.
  A relocated native binary fails at its first `Resources.read()` — a known
  limitation (see [fast-sim/CLAUDE.md](../fast-sim/CLAUDE.md)).

## Architecture

**Simulation engine:** kDisco (`cz.ksimulantenbande.kdisco:kdisco-core`;
version comes from `kdiscoVersion` in `gradle.properties`). See the root CLAUDE.md
"Simulation Engine" section for the engine policy and the kDisco repository link.

**Context system:**
- `Context<out C : Cell, T : TrackBlock>` — base abstraction for a railway network configuration
- `EditingContext : Context<AbstractCell, TrackBlock>, NetworkState` and
  `SimulationContext : Context<Cell, DynamicTrackBlock>, SimulationEnvironment`
- `BaseContext` — shared infrastructure; `DefaultEditingContext` /
  `DefaultSimulationContext` extend it independently
- `ContextTransformer` — factory for the editing→simulation transformation
- `XMLContextFactory` (jvmMain) — creates contexts from XML files
- History (Issues #98, #153, #94): [../docs/CONTEXT_REFACTORING_DESIGN.md](../docs/CONTEXT_REFACTORING_DESIGN.md),
  [../docs/ISSUE_153_RETROSPECTIVE.md](../docs/ISSUE_153_RETROSPECTIVE.md)

**Navigation services** (`context/navigation`; replaced the removed `pathToNextSemaphore()` API),
reached through the `RoutingServices` facade (`SimulationEnvironment.getRoutingServices()`),
whose main getters return:
- `TopologyNavigator` — static topology navigation (pure graph traversal)
- `PathReservationService` — dispatcher logic: find FREE paths, reserve atomically
- `ReservationTargetQuery` — read-only next-target candidate query
- `ReservationExpiry` — kernel-side reservation expiry trigger
- `TrainNavigationService` — train-side navigation: follow RESERVED paths only
- The remaining getters are narrow query views of the same services: `getContentionQuery` (#1305),
  `getExpiryTotalsQuery` (#1360), `getRouteRenewalStep` (#1589), `getHeldSignalMarks`, `getExpiryDeadlineQuery`
  and `getExpiryClocks`

`DefaultPathReservationService` is composed of internal SP12 units (`RouteReleaser`,
`SwitchConfigurator`, `RouteSignalConfigurator`, `ReservationTargetDiscovery`,
`RouteCandidateScreen`, `CandidateCommitter`, `DefaultReservationExpiry`, and others); the seam list
and sizes are in [SP12-routing-decomposition.md](https://github.com/bedaHovorka/interlockSim/blob/4b2dcd625c06cce8a284ab3f5bda3bdf3d6417eb/docs/goal9b-demands/SP12-routing-decomposition.md).
`PathReservationRegistry` (O(1) train↔block ownership, one per context) is a facade over
`BlockOwnershipTable`, `SwitchOwnershipTable`, `PathInfoStore` and `PathInfoMerger`.
Target selection policy lives in `sim/ReservationTargetPolicy`; the station abstraction in `sim/Station`.

Details and Koin wiring: [../docs/KOTLIN_STYLE_GUIDE.md](../docs/KOTLIN_STYLE_GUIDE.md)
("Project Architecture Context"),
[../docs/PATH_DISCOVERY_ARCHITECTURE.md](../docs/PATH_DISCOVERY_ARCHITECTURE.md),
[../docs/PATH_RESERVATION_ARCHITECTURE.md](../docs/PATH_RESERVATION_ARCHITECTURE.md).

**Object model:** `objects/tracks/` (track facilities, blocks, occupants),
`objects/cells/` (grid-based spatial representation, `Array2DMap`),
`objects/paths/` (route management). Static/dynamic wrapper pattern:
[../docs/STATIC_DYNAMIC_SEPARATION_ARCHITECTURE.md](../docs/STATIC_DYNAMIC_SEPARATION_ARCHITECTURE.md).
Intentional interlocking simplifications:
[../docs/INTERLOCKING_SCOPE_LIMITATIONS.md](../docs/INTERLOCKING_SCOPE_LIMITATIONS.md).

## Package Structure

```
core/src/
├── commonMain/kotlin/cz/vutbr/fit/interlockSim/
│   ├── command/       - Goal 9B command model: `HighLevelCommand`, `LowLevelCommand`, `HoldRelease`,
│   │                    `ActionAuthor`, `HighLevelCommandSource`, the low-level queue (Issue #1478), its
│   │                    drain and executor, the inline pipeline (#1480); command/translate - the translator
│   │                    (#1480; reads only the snapshot, the route table and the commands);
│   │                    command/replay - record and replay of the command stream (#1482: header,
│   │                    canonical railway event log, ring buffer, replayer, comparator)
│   ├── context/       - Context management and factories (+ context/navigation)
│   ├── di/            - Koin modules
│   ├── domain/        - Domain value types
│   ├── exceptions/    - Domain exceptions
│   ├── lang/          - Dispatcher vocabulary (lang/vocab)
│   ├── objects/       - Domain model (tracks, cells, paths)
│   ├── pathfinding/   - Automatic path finding (`DefaultRouteFinder`, path cost); `RouteSearch` is in context/navigation
│   ├── persistence/   - Run JSON writer of a run without an LLM dispatcher (`RunRecordJsonWriter`, Issue #1327)
│   ├── ports/         - Ports for the dispatcher seam
│   ├── sim/           - Simulation engine and scenarios (+ collision, conflict, events, metrics)
│   ├── timetable/     - Planned timetables (`PrahaPeakTimetable`, Issue #1489) and the arrival disturbance
│   │                    that turns one into planned entries (`ArrivalDisturbance`, `PlannedEntries`, #1590;
│   │                    the late-and-bunched range `LateAndBunched`, #1642; the static train plan
│   │                    `trainPlanOf` into `ports.TrainPlan`, held by the scoped `TrainPlanHolder`, #1644)
│   ├── util/          - Utilities
│   └── xml/           - XML model (expect declarations)
├── commonTest/kotlin/ - Multiplatform tests
├── jvmMain/kotlin/    - JVM actuals: context/, util/, xml/ (parsing, factories)
├── jvmTest/kotlin/    - JVM-only tests, incl. testutil/ and docs/ (line-anchor tripwire)
└── nativeMain/, nativeInterop/ - linuxX64 actuals and libxml2 interop
```

## When heavy tests are needed

The root cases (root `CLAUDE.md`, "Tests") need all three modules. A change of behaviour in these places needs the modules named:

- commands, record and replay (`command/`), ports and planning snapshot (`ports/`): all three;
- the `timetable/` package (planned timetables and the arrival disturbance): `:desktop-ui` (its Praha heavy runs
  are the only tests that exercise it);
- a shared fixture of `:core-test`. It needs every module whose heavy tests import it from `testutil`, not only `:core`.

Root cases too: `sim/collision/`, and simulation logic outside `sim/` (`DefaultSimulationContext`, `context/watchdog/`,
the dynamic classes in `objects/`).

## XML Configuration

- Schema: `core/src/commonMain/resources/cz/vutbr/fit/interlockSim/resource/data.xsd`
- Bundled example: `vyhybna.xml` (shunting loop), in the same resource directory.
  Larger fixture networks (for example `praha-hlavni-nadrazi.xml`) live in
  [:core-test](../core-test/CLAUDE.md) under `src/commonMain/resources/.../xml/fixtures/`.
- Elements: RailSwitch, RailSemaphore, InOut (entry/exit points)
- **InOut minimum:** every network needs at least 1 InOut. With bidirectional
  operation (PR #356) one InOut can serve as both entry and exit.
  `XMLContextFactory` validates this during parse; the editor blocks saving
  contexts below the minimum (Issues #79, #80).

## sim/ Package Rules (Critical)

- **Minimal changes only** — be extremely conservative with simulation logic.
- **Refactoring needs approval** — do not restructure working simulation code
  on your own; only small refactorings are possible, and only after
  traffic-simulation-expert approval.
- **Tests required** — any change MUST have comprehensive test coverage first.
- **No unsolicited improvements** — only make explicitly requested changes.
- **Koin injection is allowed.**
- **Never modify kDisco** — it is maintained as a separate project.

## Known Issues

- **SIM-004:** `ShuntingLoop` runs only on a station that `ShuntingLoop.compatibilityIssues` accepts: InOuts of both
  orientations, a platform track, a home signal on every entry/exit block, and no other `RailSemaphore` than home
  signals and platform-track ends. Červený Újezd and
  `praha-hlavni-nadrazi-station.xml` pass, the hand-tuned `praha-hlavni-nadrazi.xml` does not (`StationCapacityTest`;
  background in [SP3-cerveny-ujezd-scenario.md](https://github.com/bedaHovorka/interlockSim/blob/4b2dcd625c06cce8a284ab3f5bda3bdf3d6417eb/docs/goal9b-demands/SP3-cerveny-ujezd-scenario.md)).
- SIM-001, SIM-003 and SIM-005 are minor and documented in test code comments.
- Train-physics passivation fix (Issue #291) is documented in
  [../docs/TRAIN_PASSIVATION_FIX.md](../docs/TRAIN_PASSIVATION_FIX.md) — a
  `sim/` change must not regress it.
