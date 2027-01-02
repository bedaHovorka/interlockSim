# CLAUDE.md — :desktop-ui

Guidance for Claude Code when working in `:desktop-ui`. Repo-wide rules
(English-only output, Koin rules, code quality) live in the
[root CLAUDE.md](../CLAUDE.md); how a heavy test is run stands in the root file and the skill `heavy-tests`,
and the cases of this module are in this file.

`:desktop-ui` is the JVM application module: the Swing editor and animated
simulation GUI, the Koin bootstrap, and the `Main` entry point.

## GUI tests in CI

CI runs `integrationTest` on a virtual display (`xvfb-run`), so the tests on `AbstractFrameTestBase` run there. Without a
display they skip; `INTERLOCKSIM_REQUIRE_DISPLAY=true` turns that skip into a failure and makes Gradle run the task again
instead of taking an old result. Locally the tests open windows on your screen. To avoid that:

```bash
INTERLOCKSIM_REQUIRE_DISPLAY=true xvfb-run -a -s "-screen 0 1600x1000x24" ./gradlew :desktop-ui:integrationTest
```

`INTERLOCKSIM_REQUIRE_PARITY_ARTIFACTS=true` does the same for `CrossPlatformParityTest`, which needs the jar and the native
binary. Only the CI job `fast-sim` has both.

## Entry Point and Modes

`cz.vutbr.fit.interlockSim.Main` handles seven modes (see `VALID_MODES` in
`Main.kt`): `sim`, `simgui`, `edit`, `example`, `exampleGui`, `aiSweep`, `replay`.
The `aiSweep` mode is manual-only and never runs in CI: see
[dispatcher-agent/CLAUDE.md](../dispatcher-agent/CLAUDE.md) and the skill
`dispatcher-run`.

**A GUI mode that cannot start (Issue #1963):** `edit`, `simgui` and `exampleGui` with a bad file, a bad or missing end
time, or an unknown example show a dialog and one message on the console (for `exampleGui` it carries the usage line;
the stack trace is at debug level), and the process ends with exit code 2
(`GUI_START_FAILED_EXIT_CODE`). Without a display there is only the message. `sim` and `example` never open a dialog.

**Exit code of a failed `sim` run (Issue #1988):** `sim` exits 1 when its run ended with a recorded failure (also an
`errorStop`), threw a `SimulationException`, or returned without reaching an end time, and 3 for an engine stall (the
run watchdog's exit action ends the process; `exitOnFailedRun` maps the other failing outcomes). A `sim` that never
started (a layout that does not load, no file) exits 2 (#2015), unlike `example`, whose usage errors exit 0. The
`runSim` and `runSimFromXml` tasks fail on a failed run like `runExample` does, and, for `sim`, on a setup error
(exit 2), which `example` does not.
`sim` starts no dispatcher, so a layout where no route gets extended stalls and exits 1: the shipped `vyhybna.xml`
is such a layout, where the exit 1 comes from a train's standstill `errorStop`, not from the safeguard.

**`replay <run.json>` (Issue #1482):** replays the command stream that a run of an LLM
example (`shuntingLoopAI`, `cervenyUjezdAI`, `prahaHlavniNadraziAI`, `prahaHlavniNadraziPeakAI`,
`prahaHlavniNadraziLevel16AI`, `prahaHlavniNadraziLevel16LateBunchedAI`) recorded in its
run JSON (the stream since schema 22; the running schema is 56 (`DispatcherRunSnapshot.CURRENT_SCHEMA_VERSION`); a schema-52 to 55 recording is still replayed, since those bumps only added the R40 count, which then compares as not recorded, and values the replay does not compare (`RunRecordJsonWriter.REPLAYABLE_OLDER_SCHEMA_VERSION` is the oldest accepted), and a recording of any older schema is refused), with no
dispatcher thread and no routing thread, and compares the railway outcome
byte for byte (`ReplayCommand`). It checks the replay header against the running build first:
the build (the jar's `Implementation-Version` and `Build-Commit`) and the platform. The effective
idle bound `idleBoundSimSeconds` of the idle-work trigger (Issue #1575) is recorded in the header: a
live LLM run takes it from its model profile (Issue #1587) and, on `prahaHlavniNadraziPeakAI`,
`prahaHlavniNadraziLevel16AI` (Issue #1643) and `prahaHlavniNadraziLevel16LateBunchedAI` (Issue #1642), from the
timetable's longest planned dwell of 1500 s (Issue #1590), both through `IdleWorkWatchdog.boundFor`; a replay is
armed with the recorded bound, never a profile's; a recording that carries no bound is refused. The build pin is
exact only for a jar built from a clean git checkout or with `-PbuildCommit=<sha>`, which pins a
build made without a git checkout (for example a build in an image:
`./gradlew :desktop-ui:shadowJar -PbuildCommit=<sha>`). The repository's Dockerfile passes it from the
`BUILD_COMMIT` build argument (Issue #1577): run
`BUILD_COMMIT=$([ -z "$(git status --porcelain)" ] && git rev-parse HEAD) docker compose build app` from a clean
checkout to pin the image's jar; the guard leaves the value empty on a dirty tree, because the copied
sources would carry the clean HEAD label (`-PbuildCommit` short-circuits the dirty check). An image built
without it stays unpinned (`1.0+unknown`) and carries the caveat below. A build-tree run
(`development`), a jar with an `unknown` commit or one built from a dirty tree (`+dirty`) is
unpinned: equal identities may stand for different code, so such a replay is not refused, but a
"different" verdict adds a line saying the difference may come from different code. Exit code 0
means byte-equal, 1 means different, 2 means refused: bad
arguments, an unreadable file, no stream, a stream that does not convert or has a parent with no
decision form, a recorded command the replay cannot feed (drained after the run's last control
step), a header mismatch (a recording that does not record its idle bound included), a run stopped from outside before its end time (manual stop,
wall-clock kill, crash, engine stall), a run whose dispatcher mode left AUTO (the replay runs in
AUTO with no approver; a recording that does not say is refused too), or a replay that delivered
no run end. Exit code 4 (`ReplayCommand.EXIT_FAILED`, Issue #1576) means the replay failed and
nothing was compared: a recorded snapshot was not kept, for example once the replay's tick
schedule diverged from the recording. (A drained command with no routed form is an input refusal:
it never starts a replay, so it exits 2.) Exit code 3 stays
`ENGINE_STALLED_EXIT_CODE` (`WatchdogSettings`): a replay runs under the run watchdog, and a
stalled replay exits 3 like every stalled run - also once the cancelled kernel never returns, when
the guard's exit action (`PROCESS_EXIT`, which only `main` installs) ends the process. Example:
`java -jar desktop-ui/build/libs/interlockSim.jar replay build/reports/dispatcher-runs/llm_tool_calling/<file>.json`.

`-Dinterlocksim.gui.startPaused=true` starts the run of `exampleGui` and `simgui` (every `showContextInGui` launch)
paused, so the operator can set `SEMI_AUTO` before the first row (Issue #1729 F1).

**Run JSON of an `example` run (Issue #1327):** with
`-Dinterlocksim.dispatcher.runsRoot=<dir>` (`DispatcherRunConfig.PROP_RUNS_ROOT`) an
`example` run writes its run JSON to `<dir>/<arm>/`, whatever its wiring, for example
`java -Dinterlocksim.dispatcher.runsRoot=build/runs -jar desktop-ui/build/libs/interlockSim.jar example cervenyUjezd 600`.
Without the property only a run with a dispatcher agent writes one, to
`build/reports/dispatcher-runs/`. The native `fast-sim` writes the same JSON with
`--runs-root=<dir>`, filed under the `*Sync` twin's name (see [fast-sim/CLAUDE.md](../fast-sim/CLAUDE.md));
`RunRecordJsonReadBackTest` holds the two equal.

**FATAL in every run JSON and the `sim` mode's run JSON (Issue #1625, owner ruling R39):** every JVM run that writes
a run JSON (`example`, `exampleGui`, `sim`) records `capturedFatalSimExceptionCount` and
`capturedFatalSimExceptionFirstMessage`, counted inside the run by `RunFatalCapture`, a run-scoped Logback appender
over `FatalExceptionScanner.FATAL_MARKER_PATTERN` that counts only the run's threads (the run thread bound by
`RunFatalCapture.bound` and the threads it creates); a native `fast-sim` run writes both as `null`. `aiSweep` keeps its
log scan (`loggedFatalSimExceptionCount`) and its report lists the runs whose two counts differ, marking only an
in-run count below the scan as a discrepancy (`captured >= scanned` is expected). The `sim` mode writes
its run JSON through `RunRecordJsonWriter` (`SimRunPersistence`), for a natural end and for a failed run, with
command source `NONE`: to `<runs root>/no_dispatcher/<yyyyMMdd-HHmmss>-<run id>.json`, the runs root being
`-Dinterlocksim.dispatcher.runsRoot` or else `build/reports/dispatcher-runs`, filed under `sim-<file name>`; a run
that spins past the watchdog's grace gets the stall sink's minimal `ENGINE_STALLED` JSON instead (one claim per run).

## Run and Package Tasks

```bash
./gradlew runSim              # Pre-configured shunting loop (example shuntingLoop 60)
./gradlew runEditor           # Editor GUI
./gradlew runExample          # -PexampleName=... -PendTime=...
./gradlew runExampleGui       # Animated GUI; -PxmlFile=... switches to simgui mode
./gradlew runExampleAIGui     # shuntingLoopAI with the LLM dispatcher (needs Ollama)
./gradlew runSimFromXml       # -PxmlFile=... (required)
./gradlew :desktop-ui:shadowJar   # Fat jar: desktop-ui/build/libs/interlockSim.jar
```

The plain `jar` task is disabled; `shadowJar` produces the only artifact
(`interlockSim.jar`, no classifier). Manual launch:
`java -jar desktop-ui/build/libs/interlockSim.jar exampleGui shuntingLoop 1024`.

## GUI and Speed Control (Goal 7)

AnimatedSim renders physics-accurate train movement (Issue #268). Speed control:

- `SimulationRunner` — wall-clock throttling without changing event semantics
- `SimulationController` — owns lifecycle, persists the selected speed,
  reapplies it on the next simulation start
- `SimulationControlPanel` — `0.1x`-`10.0x` slider plus preset buttons up to `50x`
- `StatusBar.updateSpeedIndicator()` — shows the multiplier whenever speed ≠ `1.0x`
- `SimulationKeyBindings` — global shortcuts in simulation mode:
  `1`-`5` → 0.5x/1x/2x/5x/10x, `+`/`-` → ×1.5 / ÷1.5, `Space` → pause/resume
  (toggles `SimulationRunner.isPaused`), `S` → step one event, `T` → step by a time delta
  (Goal 8 is complete)

For an XML file loaded in the desktop UI, start the run with
**Simulation → Start...**, then adjust the speed with the slider, the presets,
or the shortcuts above. After a run stopped, **Simulation → Start again** runs it
again on a fresh context built from the kept recipe (the example with its arguments,
or the XML file; owner ruling R43, #1585): one context runs once.

Details: [../docs/ANIMATION_ARCHITECTURE.md](../docs/ANIMATION_ARCHITECTURE.md)
and [../docs/SIMULATION_SPEED_CONTROL.md](../docs/SIMULATION_SPEED_CONTROL.md).

## KPI Dashboard (Goal 6 SP3)

`MetricsDashboardPanel` sits in `Frame`'s right-hand side dock, under the speed controls, in both
modes (#1421); it polls only in simulation mode and is cleared in editing mode. It reads only
`MetricsCollectionService.latestSnapshot()` and `latestOpenContentions()`, and on its final poll the volatile
`runRecord()`, all cross-thread safe, from a
`SwingWorker` driven by a `javax.swing.Timer`, never simulation-thread objects. `stop(manual)` at STOPPED,
after any stop (natural or manual), makes that final poll, which reads the record (set at
`RunEnded`) for the stall and the end cause. Since #1586 the monitor thread publishes STOPPED only after the
simulation thread ended (and joined the dispatcher thread), so `RunEnded` has come for every run that returned; a
final poll without a record (an abandoned run) still re-reads it from a one-shot timer (10 × 100 ms). After a
manual stop the end cause reads MANUAL_STOP, as the run JSON does, also for a stalled run, whose stall line stays
(#1990). A hung run
that the watchdog abandons is no manual stop: with no record it reads "–", as after a natural stop (#1326). With `MetricGroup.TRAIN_WAIT` off, Queued, Blocked and
Open contentions show "–" (not measured).

**Operator display of a failed run (#1622):** at STOPPED the dashboard also shows the run line ("Run clean" /
"Run not clean: n expiries, m sweeps", reasons in its tooltip), the failure line of the one end cause
(`RunHealthText`; a run with a failure to explain shows one sentence there instead, with the stop time, the train
and the signal or entry, `RunFailureSentence`, #1957), p95 D−N, p95 D−O and the stale and commit refusals, all from the frozen run snapshot that
`DispatcherRunSummaries.Persisted` carries (a manual stop's deferred write delivers it later); "–" while running and
for a value the arm lacks. `RunEndDisplay` installs the counted-act observers (`ExpiryActObservers`,
`OrphanReservationSweeper.actObservers`) before `run()` and lists each act, and each R9 breach at run end, as a
WARNING-only `CollisionWarning.RunNotice`: 20 per kind, then one summary entry (`RunNoticeLog`).

**Dispatcher-dock line (#1624):** under the model line of #1587, `DispatcherControlPanel` shows the queue line
("Queues: high n / low m", "+E e" only when the emergency queue holds posts, the oldest waiting batch's age in steps)
and the last silent cycle ("Last cycle: silent (CAUSE) at T=hh:mm:ss, k trains skipped"), each with its full text in
its tooltip. `DispatcherDockRefresher` reads only the published `DockQueueFigures` of the runtime's queue gauge and the
`SilentCycleBoard` on a 500 ms Swing timer from RUNNING to STOPPED; `DispatcherDockLineTest` pins that the dock code
names no queue and no lock.

**Waiting trains (#1937):** the dock also lists each train that waits for the dispatcher (in the entry queue, or standing
at a signal at stop; a planned stop is not waiting) with its last refusal and the class of it, or "no refusal recorded".
At most four lines, then "and N more waiting"; the verbatim refusal text and its time stand only in the tooltip (up
to 20 lines). `LastRefusalBoard` gets the refusals from the applier's outcome sink and from `KoogAgentFactory.recordRejection`;
a refusal stops being shown after an applied approval or route, when the train no longer waits at that place, or after
60 simulated seconds; a run whose board is missing reads "Waiting: not shown for this run". Display only: no prompt and
no run JSON reads it.

## Main Window Layout (Goal 6, #1421)

One layout for both modes, so nothing jumps when the mode changes (design:
`docs/superpowers/specs/2026-11-24-main-window-layout-design.md`):

- NORTH: toolbar and a run bar (simulation mode only): `ControlPanel` (time, status, Stop), then
  `SimulationControlPanel.stepControls` (Pause, Step Event, Step Time, delta). The clock shows
  `SimulationRunner.pacedSimulationTime()`, which moves smoothly between events.
- CENTER: a `JSplitPane` — canvas on top, `bottomTabs` below (Path Preview, Warnings (n),
  Timeline). The mode enables the tabs that have content; simulation mode opens on Timeline, and a
  CRITICAL warning selects Warnings.
- EAST: `SideDock`, 320 px — Simulation Speed, Metrics (KPI), Dispatcher, Conflict Resolution.
  Editing mode disables the speed and dispatcher controls instead of hiding them.
- SOUTH: `StatusBar` only.
- Start size: `WindowGeometry` (85% of the usable screen, at least 1024x818); the tab area starts at
  30% of the window height. The application (not tests: `windowLayoutModule` is loaded only by
  `main`) saves bounds and tab-area height in `java.util.prefs` (`WindowStateStore`) on exit.

## Run JSON Name of a GUI Run (Goal 6, #1328)

Every GUI start hands a run name to `Frame.startSimulation(runName)`; the STOPPED handler passes it to
`DispatcherRunSummaries.finishAndPersist`, which writes it as the run JSON's `example`:

- `exampleGui <name>` (`Main.runExampleGui`) records the example name (`ExampleNames` constant).
- `simgui <file>` (`Main.loadSimWithGui`) and **Simulation → Start...** (`startSimulationFromFile` in
  `MenuBar.kt`, which takes the name before it clears the current file) record
  `DispatcherRunSummaries.fileRunName`: the file's base name **with** its extension, never a path.
  No example name contains a dot (pinned), so a file with an extension (`vyhybna.xml`) never pools with
  an example; an extensionless file named like an example would. Two files with the same name in
  different directories do pool in the sweep report.

## Verification and Benchmark Tasks

```bash
./gradlew verifyKoinConfiguration   # Koin phase report (also runs in CI)
./gradlew koinStatus                # Quick Koin status
./gradlew printConfig               # Print resolved configuration
./gradlew :desktop-ui:jmh           # JMH benchmarks → build/reports/jmh/
```

Ktlint is disabled for the JMH source set only (wildcard imports and underscore
names are idiomatic there) — the one sanctioned exception to the repo-wide
ktlint rule. See `src/jmh/kotlin/README.md`.

## When heavy tests are needed

The skill `heavy-tests` runs them. The root cases (root `CLAUDE.md`, "Tests") need all three modules. A change of behaviour in these
places needs `:desktop-ui` only:

- the stop and the end cause of a GUI run (`SimulationController`);
- the Praha examples in `ExampleRegistry`: their timetable and wiring, also wiring that all examples share;
- how this module fills the fields of the run record (`DispatcherRunSnapshot`).

The guide of `:dispatcher-agent` names more cases that need this module.

## Package Structure

```
desktop-ui/src/
├── main/kotlin/cz/vutbr/fit/interlockSim/
│   ├── Main.kt              - Application entry point
│   ├── AppMetadata.kt       - Application name, version, window titles
│   ├── ExampleRegistry.kt   - Built-in console and GUI examples
│   ├── AiSweepCommand.kt    - aiSweep CLI mode (grid runner front end)
│   ├── DispatcherRunLifecycle.kt, DispatcherRunSummaries.kt, RunCompletionCheck.kt,
│   │                          SimulationTimeTracker.kt
│   ├── di/                  - Desktop Koin modules
│   └── gui/                 - Swing editor + animated GUI (action/, animation/,
│                              conflict/, gridcanvas/, warning/)
├── test/kotlin/             - Desktop tests (+ testutil/ with its own README.md)
└── jmh/kotlin/              - JMH benchmarks (own README.md)
```

## Notes

- Test utilities guide: `src/test/kotlin/cz/vutbr/fit/interlockSim/testutil/README.md`.
- Docker X11 forwarding on Fedora needs the SELinux modules in `docker-x11/`
  (`sudo semodule -i desktop-ui/docker-x11/docker-x11-complete.pp`); see
  [../docs/FEDORA_DOCKER_X11_SETUP.md](../docs/FEDORA_DOCKER_X11_SETUP.md).
