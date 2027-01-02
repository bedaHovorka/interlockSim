# Test Utilities Guide

Quick reference for writing tests in the interlockSim project.

## Overview

The `testutil` package provides:
- **TestFixtures** - XML configuration loading
- **TestTopologies** - Programmatic network creation
- **TestContextBuilder** - Custom topology builder
- **KoinTestBase** - Base class for Koin DI tests; `tracked()` registers a context for
  automatic close in `tearDownKoin()` (Issue #1038)
- **KoinTestBaseCleanupContractTest** - Contract test pinning the KoinTestBase teardown
  wiring: `tearDownKoin()` closes every `tracked()` context, clears the registry, and
  closing an already-closed context again is safe
- **AssertKExtensions** - Custom assertions
- **HeadingFlipSampler** - Per-train raw/resolved heading sampling for the heading-flip
  regression tests (`gui.animation`), owner of the #789 per-train skip contract
- **HeadingSamplerTestBase** - Shared scaffolding for those regression tests: injects the
  process factory and exposes `startSamplerContext()`, which creates the shunting context,
  registers it with `tracked()` for `tearDownKoin()` cleanup (Issues #1026, #1038), and points the
  `calculator`/`sampler` fields at it
- **ContextRoundTrip** - `saveAndReloadThroughFile` / `saveAndReloadThroughStream`
  extensions on `ContextFactory`: save a context, load it back, run a verify lambda, and
  close the loaded context (Issue #1035). The source context stays open — the caller owns it
- **ContextPropertyEvents** - `TestPropertyChangeListener` plus
  `assertMaxSpeedPropertyEventFires` / `assertNetworkProperties` / `assertFrozen`, shared by
  the context lifecycle workflow integration tests
- **NetworkBuilders** - `buildLinearNetwork`: two InOuts on a square grid joined by one
  track, the smallest network that can be transformed and simulated. The caller owns the
  returned context and must close it (`.use`)
- **RailwayNetGridAssertions** - `gridContainsCellType<T>` and `countCellTypes`: one shared
  grid scan replacing the four private copies that classified cells by type
- **PathExistence** - `existPath(from, to, context)`: BFS connectivity check between two
  InOuts over the context's track graph; one shared copy replacing the three private
  helpers of the XML factory tests (PR #1043 review round)
- **SimulationTransform** - `withSimulationContext` (transform an editing context and
  close the simulation context around a verify lambda, mirroring the ContextRoundTrip
  ownership contract) and `assertNetworkTopology` (InOut count + non-empty graph
  preamble), shared by the editing-to-simulation integration tests (PR #1043 review round)
- **EditingContextCleanupContractTest** - Contract tests pinning cleanup: a failure inside
  a `.use {}` block still closes the context's scope, a round trip closes the loaded context
  and leaves the source to the caller, and a round trip fails at the save step when the
  source cannot be saved (Issue #1035; happy-path close and double close are pinned by
  KoinTestBaseCleanupContractTest — removed here by the Issue #1046 dedupe)
- **CervenyUjezdStructure** - `assertCervenyUjezdStationInOuts`: asserts the four station
  InOuts of the `cerveny_ujezd.xml` fixture exist and returns them (f1, f2, s1, s2); shared by
  the parse test and the stream round trip of the XML factory tests. Also
  `CERVENY_UJEZD_STATION_CAPACITY` (4): the shared loop-capacity pin of the ExampleRegistry
  Cerveny Ujezd tests — one copy replacing the two private companions (PR #1282 review round)
- **ExampleRegistryTestFactory** - how a test builds an ExampleRegistry context without running
  it: `createExampleContext` reaches a private factory by method name (Issue #955), and
  `createExampleContextFromMap` resolves the name through `registry.examples` / `guiExamples`
  (PR #1282 review round); hand the result to `tracked()`
- **EdtFlush** - `flushEDT(times = 2)`: drains the Swing event queue with
  `invokeAndWait` flushes; the default two cover a pending `invokeLater` task and the
  nested EDT work it queues. Must not be called on the EDT itself. One shared copy
  replacing the seven private helpers of the GUI tests (Issue #1124)
- **ReplayRunFixtures** - the shared fixtures of the `replay <run.json>` tests:
  `replayRunParameters`, `emptyReplayOutcome`, `replayCommand()`, the running `shuntingLoopAI`
  header (`shuntingLoopAiReplayHeader`), a hand-built recording (`shuntingLoopAiRecording`)
  and the two run JSON writers (`writeReplayRunJson`, `writeReplayStreamJson`: from a
  recording, or from a stored stream as it is); one copy replacing the three of the Replay*
  test classes (Issue #1787)
- **LayoutVariants** (in `:core-test` jvmMain since Issue #2011, same package) - the XML variants of the
  file-run tests (Issue #1955): the bundled
  layouts read through their production path constants (`vyhybna()`, `cervenyUjezd()`,
  `prahaStation()`), the unfit fixture of `:core-test` by name (`fixture(...)`), variant
  splices (`withDeadEndTrack()`, `withoutThroughRoute()`, `twoLoopsInSeries()`) built by
  textual surgery under `check(...)` guards so a layout refactor fails loudly, and
  `trackLengths()` / `writeBelowWorkingDirectory()` for the context-building paths
- **HangGuards** - the hang-guard constants of the desktop-ui tests (Issue #1935):
  `HANG_GUARD_SECONDS` / `HANG_GUARD_MILLIS` (30) bound a wait that must happen,
  `HOLD_GUARD_SECONDS` (180) holds a fake run until its test releases it, also on a
  failure; the default test-method timeout (180 s) is wired in
  `desktop-ui/build.gradle.kts` and pinned by **HangGuardWiringTest**

Shared fixture-library helpers from `:core-test` (same package, KMP `commonMain`) are also
visible here: `ContextTracker` (the registry behind `tracked()`), `runSampled` (listener-wiring
harness), `ArrivalTally` (completed-journey witness), `sameStatic`/`separatorLabel`
(dynamic-wrapper-safe separator identity). From `:core-test` `jvmMain`:
`TrainKinematicSampler`/`TrainKinematicSample` and `AspectFlipOnce` (Issue #989 train-kinematics
sampling and one-shot aspect flips).

## Quick Start

### 1. Loading XML Configurations

```kotlin
import cz.vutbr.fit.interlockSim.testutil.TestFixtures

@Test
fun myTest() {
    TestFixtures.loadShuntingXml().use { stream ->
        val context = factory.createContext(stream)
        // Test code
    }
}
```

**Available XML Fixtures:**
- `loadShuntingXml()` - vyhybna.xml (main example)
- `loadLinearTrackXml()` - Simple A→B
- `loadSwitchBasicXml()` - Basic switch
- `loadSemaphoreBasicXml()` - Basic semaphore
- ...and 18 more (22 XML loaders in `TestFixtures`, `:core-test` jvmMain)

### 2. Using Pre-built Topologies

```kotlin
import cz.vutbr.fit.interlockSim.testutil.TestTopologies

// For EditingContext (editor/topology tests)
@Test
fun testTopology() {
    TestTopologies.simpleLinearPath().use { context ->
        // Test topology navigation
    }
}

// For SimulationContext (simulation/train tests)
@Test
fun testSimulation() {
    TestTopologies.simpleLinearPathSimulation().use { context ->
        val trainService = context.getTrainNavigationService()
        // Test train behavior
    }
}
```

**Available Topologies:**

| Topology | EditingContext | SimulationContext |
|----------|----------------|-------------------|
| A→B (100m) | `simpleLinearPath()` | `simpleLinearPathSimulation()` |
| A→[S]→B | `linearPathWithSemaphore(allowing)` | `linearPathWithSemaphoreSimulation(allowing)` |
| **Y-Junction** (1 entry, 1 switch, 2 exits - diverging) | `yJunctionWithSwitch()` | `yJunctionWithSwitchSimulation()` |
| **Multi-Semaphore** (A→[S1]→...→[Sn]→B) | `linearPathWithSemaphoreSequence(count, allowing)` | `linearPathWithSemaphoreSequenceSimulation(count, allowing)` |
| Dead-end | `deadEndSingleInOut()` | `deadEndSingleInOutSimulation()` |

**Note:** For complex switch patterns with multiple switches AND semaphore sequences on each route, use XML fixtures:
- Simple switch: `TestFixtures.loadSwitchBasicXml()`
- Complex routing: `TestFixtures.loadShuntingXml()` (vyhybna.xml)

### 3. Building Custom Topologies

```kotlin
import cz.vutbr.fit.interlockSim.testutil.TestContextBuilder

@Test
fun customTopology() {
    val context = TestContextBuilder()
        .withInOut("A", 2, 3, true)
        .withInOut("B", 8, 9, false)
        .withConnection(2, 3, 8, 9, 150.0, 100.0)
        .buildEditingContext()

    context.use {
        // Test with custom topology
    }
}
```

## Resource Management

**Always use `.use {}` with contexts:**

```kotlin
// ✅ CORRECT - auto-closes
TestTopologies.simpleLinearPath().use { context ->
    // Test code
}

// ❌ WRONG - resource leak
val context = TestTopologies.simpleLinearPath()
// ... test code ...
// context never closed!
```

**Contexts held across a whole test method (KoinTestBase subclasses):** register them with
`.tracked()` — `tearDownKoin()` closes every tracked context after each test, in reverse
registration order (Issues #1026, #1038):

```kotlin
val context = TestFixtures.newShuntingSimulationContext(...).tracked()  // tearDownKoin() closes it
```

The heading-flip regression tests get this from `HeadingSamplerTestBase.startSamplerContext()`.

**Nested contexts (XML → Editing → Simulation):**

```kotlin
TestFixtures.loadShuntingXml().use { stream ->
    editingFactory.createContext(stream).use { editing ->
        simulationFactory.createContext(editing).use { simulation ->
            // All resources auto-close in reverse order
        }
    }
}
```

## Choosing the Right Tool

```
┌─ Need test network?
│
├─ Real-world config (vyhybna.xml)?
│  └─ TestFixtures.loadShuntingXml()
│
├─ Simple topology (A→B, A→[S]→B)?
│  ├─ Editor/topology test?
│  │  └─ TestTopologies.simpleLinearPath()
│  └─ Simulation/train test?
│     └─ TestTopologies.simpleLinearPathSimulation()
│
└─ Custom topology?
   └─ TestContextBuilder()
```

## Common Patterns

### Pattern 1: Simple Test with Topology

```kotlin
@Test
fun testFeature() {
    TestTopologies.simpleLinearPath().use { context ->
        // Arrange
        val navigator = context.getTopologyNavigator()

        // Act
        val result = navigator.findPath(...)

        // Assert
        assertThat(result).isNotNull()
    }
}
```

### Pattern 2: Test with XML Config

```kotlin
@Test
fun testWithShuntingLoop() {
    TestFixtures.loadShuntingXml().use { stream ->
        editingFactory.createContext(stream).use { editing ->
            simulationFactory.createContext(editing).use { simulation ->
                // Test with real vyhybna.xml topology
            }
        }
    }
}
```

### Pattern 3: Save-and-Reload Round Trip

```kotlin
@Test
fun roundTrip(@TempDir tempDir: File) {
    DefaultEditingContext(40, 40).use { editingContext ->
        // ... build the network ...

        xmlFactory.saveAndReloadThroughFile(editingContext, File(tempDir, "test.xml")) { loaded ->
            // Verify the loaded context; it is closed by the helper afterwards
        }
    }
}
```

The stream variant `saveAndReloadThroughStream(editingContext) { loaded -> ... }` does the
same through `ByteArrayOutputStream`/`ByteArrayInputStream`. Both close the loaded context
and leave the source context to the caller (Issue #1035).

### Pattern 4: Shared Contexts Across Tests

```kotlin
class MyTestSuite : KoinTestBase() {
    private lateinit var editing: EditingContext
    private lateinit var context: SimulationContext

    @BeforeEach
    fun setUp() {
        editing = editingContextFactory.createEmptyContext().tracked()
        context = simulationContextFactory.createContext(editing).tracked()
        // tearDownKoin() closes both (simulation first, then editing) — no manual @AfterEach needed
    }

    @Test
    fun test1() { /* use context */ }

    @Test
    fun test2() { /* use context */ }
}
```

## Anti-Patterns (Don't Do This!)

❌ **Hardcoded paths:**
```kotlin
File("src/main/resources/.../vyhybna.xml")  // BAD
```

❌ **Duplicate topologies:**
```kotlin
// Duplicated across 15 test methods
TestContextBuilder()
    .withInOut("A", 1, 1, true)
    .withInOut("B", 5, 5, false)
    .withConnection(1, 1, 5, 5, 100.0, 80.0)
    .buildEditingContext()
```

❌ **Forgotten closes:**
```kotlin
val context = factory.createContext(stream)
// ... test ...
// Never closed!
```

❌ **Wrong context type:**
```kotlin
val context = TestTopologies.simpleLinearPath()  // EditingContext
context.getTrainNavigationService()  // ERROR - not available!
```

## See Also

- **Style guide**: `docs/KOTLIN_STYLE_GUIDE.md` (points here for test fixtures; this README is canonical)
- **API Documentation**: `TestFixtures.kt` and `TestTopologies.kt` (inline KDoc)
- **Examples**: See any test in `context/navigation/` package

## Contributing

When adding new test fixtures:

1. **XML files** → Add to `core-test/src/commonMain/resources/cz/vutbr/fit/interlockSim/xml/fixtures/`
2. **Add loader** → Add `loadXxxXml()` function to `TestFixtures` (`core-test/src/jvmMain/.../testutil/`)
3. **Common topologies** → Consider adding to `TestTopologies`
4. **Update docs** → Update this README

## New Topologies (Issue #253 Post-Implementation)

The following topologies were added based on common duplication patterns found in tests:

### Y-Junction with Switch

```kotlin
TestTopologies.yJunctionWithSwitch().use { context ->
    // Diverging Y-junction: single entry splits at switch to two exits
    // Entry → Switch → ExitMain (straight, segment F - main route)
    //              → ExitBranch (diagonal, segment G - branch route)
    // 3 track segments: 180-250m, speeds 80-100 m/s
    // Grid: 60x50, switch at (30,30)
    // IMPORTANT: SIMPLE switch supports exactly 3 connections (segments A, F, G)
}
```

**Use cases:**
- Multi-route path finding tests
- Switch configuration testing
- Complex network topology validation

### Linear Path with Multiple Semaphores

```kotlin
TestTopologies.linearPathWithSemaphoreSequence(
    semaphoreCount = 5,
    semaphoresAllowing = false
).use { context ->
    // Creates A→[S1]→[S2]→[S3]→[S4]→[S5]→B
    // Semaphores evenly spaced (5 grid units apart)
    // 100m track segments, 80 m/s speed
    // Grid size auto-calculated
}
```

**Use cases:**
- Multi-signal coordination testing
- Complex path reservation scenarios
- Train progression through multiple control points
- Signal sequencing validation

---

**Last Updated**: 2027-01-02 (Issue #2011: `LayoutVariants` moved to `:core-test`); earlier 2026-10-29 (fixture loader count and fixture path corrected; earlier 2026-09-11: PR #1021 round: `:core-test` jvmMain sampling helpers `TrainKinematicSampler`/`AspectFlipOnce` listed; earlier: PR #1043 review round — shared PathExistence BFS helper, Issue #1035 round-trip helpers, shared network builder and grid scan, cerveny_ujezd structure check, cleanup contract; PR #1047 review round — cleanup contract narrowed to the non-duplicated cases)
