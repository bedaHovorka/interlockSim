# CLAUDE.md — :core-test

Guidance for Claude Code when working in `:core-test`. Repo-wide rules live in
the [root CLAUDE.md](../CLAUDE.md).

`:core-test` is a shared **test-fixture library** (KMP, `commonMain`/`jvmMain`
only). It exists so other modules can reuse fixtures from their test scopes. Its
tests are `RepeatedTestCapExtensionTest`, `ArrivalTallyTest`,
`FaultInjectionProcessFixtureTest` and the `TestLoggingSingleStreamTest` tripwire
of Issue #1011 (see Contents).

## Design Rules

- **Fixtures live in the main source sets (`commonMain`, plus `jvmMain` for
  JVM-only helpers), never in this library's test source sets**, so consuming
  modules can use them from their test scopes: `core/commonTest`,
  `desktop-ui/test`, `dispatcher-agent/test`, `fast-sim/linuxX64Test`.
- AssertK is exposed as `api(...)` on purpose — consumers get it transitively.
- The ktlint plugin is deliberately NOT applied here; detekt runs with the
  permissive root `detekt.yml`.

## Contents

- `src/commonMain/kotlin/.../testutil/` — `CommonTestFixtures`, `TestTopologies`,
  `TestContextBuilder`, `MockSimulationContext`, `CommonKoinTestBase`,
  `SharedSimulationTestScopesModule` (shared Koin test bindings, Issue #1029),
  `ContextTracker`, `FaultInjectionProcessFixture` (a kDisco process that holds until simulated time `failAt`
  — absolute, not a duration: a delayed activation holds only the remaining stretch, and an activation after
  the target is rejected — and throws a configurable throwable, default a FATAL `SimulationException`; Issue
  #1451, pinned by `FaultInjectionProcessFixtureTest` in `jvmTest`; the default fault is built when thrown, so
  its model time equals `failAt`, while a read before the throw returns an uncached preview; on Kotlin/Native
  an uncaught process exception kills the test process, so native tests configure a `CancellationException`, as
  `:core` commonTest `FaultInjectionProcessFixtureThrowTimeTest` does), `ShuntingLoopRuns`, `ArrivalTally`, `runSampled`/`sameStatic`/`separatorLabel`
  (sampling-regression helpers), `ScriptedPlanner`/`ScriptedPlannerScripts` (the scripted
  `HighLevelCommandSource` CI twin of Issue #1479: fixed-list, rule-driven and silent modes;
  trains addressed by generation ordinal; it writes `HighLevelCommand`s, which go to the translator
  directly since #1480, through `wireInlineCommandSource` in `:core`), `LaggedInlinePipeline` (the
  test-only lagged inline translator of ADR part 1 §6, #1480: translate at N, drain at D = N + m),
  `LaggedReplayRuns` (record a lagged run and replay it with no dispatcher thread, Issue #1482), and others.
  The Praha hl.n. peak-hour timetable (`PrahaPeakTimetable`, Issue #1489) is no fixture any more: since
  Issue #1590 it is a production value in `:core` `commonMain` (package `timetable`).
- `src/jvmMain/kotlin/.../testutil/` — JVM-only helpers (`TestFixtures`,
  `NavigationDecoratingContext`, `FirstTrainOwnershipConflict` (holds one train in an
  ownership-conflict wait, Issues #943/#1244), `TrainErrorStopMessages` (the `Train`
  stall-diagnostic wording fragments, `errorStop` and stall WARN, Issues #1375/#1380/#1391), `ShuntingLoopLookups`,
  `TrainKinematicSampler`/`TrainKinematicSample` and `AspectFlipOnce`
  (Issue #989 sampling/aspect-flip helpers; cadence pinned by
  `:core` jvmTest `TrainKinematicSamplerContractTest`), and `RepeatedTestCapExtension`
  (Issue #1110 `@RepeatedTest` cap, registered in
  `src/jvmMain/resources/META-INF/services/org.junit.jupiter.api.extension.Extension`).
  The caps follow the `heavy-test` tag and are configurable through gradle.properties
  (`testRepeatMaxCount` / `heavyTestRepeatMaxCount`, passed by the root build script as
  `interlockSim.test.repeat.*` system properties; `DEFAULT_CAP`/`HEAVY_CAP` are the fallbacks).
- `src/jvmTest/kotlin/.../testutil/RepeatedTestCapExtensionTest.kt` — the test of
  this module's cap extension. It runs `cap-fixture`-tagged fixtures through EngineTestKit; the module's
  `jvmTest` task excludes that tag (plus `integration-test` and `heavy-test`, like every
  other JVM unit-test task). Each JVM module also keeps a `RepeatedTestCapWiringTest`
  tripwire proving the extension is wired into its own test tasks.
- `src/jvmTest/kotlin/.../testutil/TestLoggingSingleStreamTest.kt` + its
  `logback-test.xml` (Issue #1011) — the same single-console-stream wiring every other
  JVM test config has. The module ships no logging engine of its own, so this dependency
  (`logback-classic`) also stops SLF4J's no-provider banner writing to stderr.
- `src/commonMain/resources/cz/vutbr/fit/interlockSim/xml/fixtures/` — 29 XML
  fixture files: 19 station/track networks from `minimal-network.xml` up to
  `praha-hlavni-nadrazi.xml`, six `invalid-*.xml` negative cases and four
  `roundtrip-*.xml` helpers. (`cerveny_ujezd.xml` left the directory with the
  duplicate-file relink of PR #1287 — `NetworkResources.CERVENY_UJEZD_XML`
  delegates to `BuiltinNetworks.CERVENY_UJEZD_XML`.) This directory is one of the
  roots baked into `:core`'s generated `NATIVE_RESOURCE_ROOTS` — see
  [core/CLAUDE.md](../core/CLAUDE.md).
