# CLAUDE.md — :dispatcher-agent

**Last Updated:** 2026-12-26

Guidance for Claude Code when working in `:dispatcher-agent`. Repo-wide rules
(English-only output, heavy-test policy, Koin rules, code quality) live in the
[root CLAUDE.md](../CLAUDE.md) and are not repeated here.

`:dispatcher-agent` holds the Goal 10 dispatcher: Koog agent definitions, the
Ollama executor, run observation/metrics, plan adapters, and the `aiSweep` grid
runner. Plain JVM module.

**Dependency direction (do not break):** `:core` ← `:dispatcher-agent` ←
`:desktop-ui`. `:fast-sim` must NEVER depend on this module — the native binary
must not pull LLM dependencies. `RuleBasedDispatcher` and the command model
(`HighLevelCommand`, which the `Dispatcher` seam returns) deliberately live in
`:core` to avoid a dependency cycle. The V1 decision type and its signal and
switch subtypes are retired (#1634); the V1 tools' wire names (`ReleaseRoute`,
`NoAction`, `cancel_route`, `no_action`) stay, pinned by `CommandWireNamesTest`.
The 2026 audit of that vocabulary is history:
[../docs/GOAL_10_SP2C25_DECISION_VOCABULARY_AUDIT.md](../docs/GOAL_10_SP2C25_DECISION_VOCABULARY_AUDIT.md).

**AWT dependency (deliberate).** This module was AWT-free until `DispatcherRuntime.join` (Issue #1586) gained its
`java.awt.EventQueue.isDispatchThread()` refusal: a join on the EDT would freeze the GUI, so every GUI-side caller
returns at once and stops the runtime without waiting, and the join refuses the EDT instead. The guard is correct
and pinned by `DispatcherRuntimeJoinTest`; do not remove it, and keep this module otherwise AWT-free.

## Build and Test

```bash
./gradlew :dispatcher-agent:test              # Unit tests (no integration/heavy/ollama tags)
./gradlew :dispatcher-agent:integrationTest   # Probes Ollama; see below
./gradlew :dispatcher-agent:heavyTest         # Manual only — see root CLAUDE.md testing policy
./gradlew :dispatcher-agent:dispatcherReliabilityReport   # Renders report from stored run JSONs
```

- **`integrationTest` probes `localhost:11434` before it runs.** If Ollama is
  reachable, `ollama-test`-tagged tests are included. If not reachable **locally**,
  the task fails with instructions (`ollama serve` or
  `docker compose --profile ollama up -d --wait ollama`). If not reachable **in CI**, it warns and skips
  the `ollama-test` tag.
- **`ollama-test` tag:** tests that need a live Ollama with the model of one profile.
  This is the only module using that tag. The model comes from one property (Issue #1633):
  `./gradlew :dispatcher-agent:integrationTest -Dinterlocksim.dispatcher.profile=<profile id>`
  (an id of `dispatcher-model-profiles.properties`, e.g. `thinkingcap-qwen-dispatcher`); Gradle forwards it
  to the test JVM only when set, and unset runs the default profile (`qwen25-7b-instruct`,
  `qwen2.5:7b-instruct`). The classes read it through `OllamaExecutorConfig.forLocalTesting`.
- **`dispatcherReliabilityReport`** passes the absolute repository-root
  `build/reports/dispatcher-runs` as its argument on purpose (Issue #847):
  `DefaultRunSnapshotStore.DEFAULT_ROOT` is that path relative to the working
  directory, so reading it from the module directory would silently produce an
  all-zero report. It reads existing JSON only.
- **An LLM run passes the LLM run preflight first (Issue #1626).** `LlmRunPreflight` checks the run's one
  `/api/show` read (Ollama reachable, model pulled, `tools`, and `thinking` when the profile sets `think`) before
  the first tick; a failure starts no run (CLI exit code 5, `PREFLIGHT_FAILED_EXIT_CODE`; GUI dialog). CI has no
  Ollama, so a test on an LLM example built through Koin keeps the fake `ModelfileHashSource` of
  `InterlockSimTestModule` (it reports `tools`), and a test that goes through `Main` points `OLLAMA_BASE_URL` at a
  `MockOllamaServer` (`:desktop-ui` test sources) that answers `/api/show` with `tools`. No production switch skips
  the preflight. **Rule for later leaves:** a leaf that adds an LLM-example test and merges after #1626 uses the same
  fake source or mock reply; its solo run with `CI=true` and `OLLAMA_BASE_URL` on a closed port proves that the test
  passes without Ollama.
- **MockWebServer is pinned to 5.x** because koog-agents' transitive aws-smithy
  forces okhttp 5.x, and mockwebserver 4.x crashes on the removed
  `okhttp3.internal.Util`.
- This module declares its **own `sonar {}` configuration**, as does every analysed
  module (`:core-test` and `:fast-sim` set `isSkipProject`; Issue #762 — the root Sonar
  config lists no module paths, so no module is indexed twice). Keep it here.

## Run JSON schema changes

A change to the run JSON (`DispatcherRunSnapshot`, `RunParameters`, `RailwayOutcome`, or an enum
vocabulary they store) bumps `DispatcherRunSnapshot.CURRENT_SCHEMA_VERSION` and its KDoc history,
and the `:core` writer: `RunRecordJsonWriter` (`:core` `commonMain`, package `persistence`) writes
the same JSON for a run without an LLM dispatcher (the native `fast-sim --runs-root`, Issue #1327)
and spells every key and the schema number as strings. `RunRecordJsonReadBackTest` in
`:desktop-ui` fails until the writer matches the JVM file again.
Schema 56 (Issue #1823) added `javaRuntimeVersion`, the `java.runtime.version` of the JVM that ran the run: `null` for a
native run and in the snapshot the sweep writes for a stopped child. It is run identity, not a parameter.

## Wire check (agent request bodies)

`AgentWireBodyTest` pins the raw `/api/chat` request bodies of the production agent as golden files
(`agent_wire_*_golden.json` under the `:dispatcher-agent` test resources; their `-text` attribute in `.gitattributes`
keeps them byte-stable). The goldens were recorded on Koog 1.1.1, Kotlin 2.3.20 and JDK 21. A version upgrade must
keep them byte-equal: a difference means the model gets another input — stop, name the cause and ask the owner.
Re-record a golden only for a deliberate change of the prompt, the tools or the profile, in that change's own PR;
on a mismatch the test writes its actual bodies below `build/wire-actual/`.

## The settled-observation gate (Issue #1833, V2 only)

The simulation publishes an observation and only then carries out the commands of that step. So after a V2 LLM cycle
that handed a batch over, `AgentLoopDriver` starts the next cycle only on an observation later than the drain of that
batch (`SettledPictureGate`, one per routed run). The simulation never waits. An emergency-only cycle waits for the
second observation after it, a SEMI_AUTO row is waited for until it leaves, and after 5 control steps the cycle starts
anyway with a WARN. A harness that releases the driver by hand (`V2TrialRun`) must ask `permits` first, or it waits
for a cycle that never comes. V1, the rule-based arms and replay have no gate.

## Silent-cycle causes

An LLM cycle that gives no command is silent (no rule fallback acts since #1413) and counts under exactly
one `SilentCycleCause` in `silentCyclesByCause` (schema 42, #1635): `TIMEOUT`, `THINKING_TRUNCATED`
(`done_reason=length`), `NO_OP`, `NO_TOOL_CALL` (a finished answer without a tool call), `PARSE_ERROR`
(an unparseable reply), `TRANSPORT` (refused or reset connection, HTTP error status, broken stream; also at
agent creation), `ITERATIONS_EXHAUSTED` (`maxAgentIterations` hit), `BREAKER_OPEN` and the catch-all
`EXCEPTION`. Files up to schema 41 carry `EMPTY_PLAN` instead of `NO_TOOL_CALL`/`PARSE_ERROR`. The mapping
from `ticksByOutcome`/`timeoutNoOpByCause` keys is the table in the `SilentCycleCause` KDoc (pinned by
`SilentCycleCauseMappingTest`); exceptions are classified by `InferenceFailureClassifier`. A silent cycle
never breaks a clean run (`CleanRunRule`). Only a server failure (`TIMEOUT`, `TRANSPORT`, `EXCEPTION`) feeds the
circuit breaker; `ITERATIONS_EXHAUSTED`, `PARSE_ERROR` and `NO_TOOL_CALL` record a breaker success (#1714). A cycle that
fails after a partial emission keeps its LLM_ACTIONS/LLM_NO_OP (or `TIMEOUT_WITH_EMERGENCY`) outcome and counts
under its cause in `cyclesFailedAfterEmissionByCause` (schema 54); the SEMI_AUTO rows are counted apart by approval in `operatorApproved`, `operatorExpired`, `operatorApprovedStale` and `operatorExpiredStale` (schema 55; author `OPERATOR` holds both kinds); `cyclesTimedOut` includes its deadline miss and
`llmSuccessRate` does not count it as a success. The live metrics (`MeasuringPlanAdapter`, `Sp2c21MetricsRecorder`)
use the same predicate, `TickRecord.countsAsLlmSuccess`. `ollamaReplyStats` holds `eval_count` and the thinking and
content lengths of the run's `/api/chat` replies (p50, p95, max per run; sums per cause).

## Prompt tokens and the prompt budget (Issue #1637, schema 47)

The run JSON keys: `ollamaReplyStats.promptEvalCount` (p50, p95, max of each call's `prompt_eval_count`, read
from Ollama's own reply by `OllamaReplyObserver`, never through a proxy), `ollamaReplyStats.contextShiftCalls`
(calls with `prompt_eval_count + eval_count >= num_ctx` of the run's profile; absent without a profile),
`ollamaReplyStats.maxPromptPlusEvalCount` (the largest such sum), and `promptPartCuts` (cycles whose message cut
a dynamic part, by part: `CYCLE_HISTORY`, `OUTCOME_LINES`, `TRAINS`, and `YOUR_ROUTES` since schema 48, #1249).
`PromptBudget` holds the token budget of every prompt part (`PromptPart`) for V1 and V2 in one place; the budgets
plus the profile's `expectedNumPredict` stay below its `numCtx` or the profile does not load. A static part over
its budget fails the run start at wiring (`KoogAgentFactory.checkWiring`); the train list, the outcome lines and
the V2 YOUR ROUTES block are cut from their end and end with one "… n more … not shown" line; the history block is
cut from its oldest end, "… n older cycles not shown" right after its header.
Tokens are `PromptTokenEstimate` times the profile's `promptTokenFactor` (with `promptTokenFactorSource` and
`promptTokenFactorProvisional`; both shipped factors are provisional until measured). `PromptPeakCheck` checks
rendered cycle messages against `num_ctx` without a model (`PromptPeakCheckTest`, the hand-built worst case).

**YOUR ROUTES (Issue #1249, V2 only).** `YourRoutesBlock` renders one line per live route of the snapshot: id,
owner, `from -> to`, state (`approach` / `occupied` / `clear`), age since set, renewals and `expires_in_s` (the
earlier of the owner's kernel deadline `RouteReading.expiresAtSimTime` and the orphan sweeper's
`OrphanReservationSweeper.deadlineOf`, minus the snapshot time; one value per owner, `none` when no clock runs),
ordered soonest first, flagged `EXPIRES SOON` inside the profile's `warningLeadTimeSimSeconds` and `ORPHAN`
when the owner is neither active nor queued. The V1 cycle message has no such block and stays byte-equal.

## Known limits at the close of Goal 9B

The open work is Goal 9C (#1841); the state is in [GOAL_9C_DEMANDS.md](../docs/GOAL_9C_DEMANDS.md).

- No model passed the acceptance test on the V2 tools. Order 12 failed item L3; Order 14 has no verdict.
- Koog (1.1.1 and 1.5.0) drops a tool call that comes beside text after a tool result (#1830), and drops earlier reasoning
  (#1831).
- The default `qwen2.5:7b-instruct` runs on the V1 tools. Its first round on V2 failed.
- The prompt token factor of ThinkingCap ships as 1.0. Measured values go up to 1.194.
- `expectedModelfileSha256` is not set in a shipped profile, so `profileMatch` proves no identity.
- `DispatcherMode.MANUAL` is monitor-only, and the Goal 9A conflict-resolution classes still exist.
- Known limit (#1808, Goal 4): in the low-traffic Praha examples (`prahaHlavniNadrazi`, `prahaHlavniNadraziAI`) a train without a planned station track can be sent to a station track that does not reach its own exit, when every track toward that exit is busy. The rule-based arm and the V2 tools then let it leave by another exit (`wrongExits`, `WRONG_OUT`). The V1 tools (the shipped `qwen2.5` default) refuse that exit and the run ends at the 180 s stop; seen on traffic seeds 5, 7 and 8, not on 0 to 4. The timetabled Praha examples are not affected. It is a wrong exit or a recorded failed run, never an unsafe route.

## Configuration

`src/main/resources/cz/vutbr/fit/interlockSim/dispatcher/dispatcher-defaults.properties`
is the middle tier of a 3-tier precedence chain:

1. `-Dinterlocksim.dispatcher.*` system property (highest)
2. the shipped properties resource
3. code fallback constant (lowest)

Missing or malformed values log WARN and fall through — never a failure (except `defaultProfile`,
whose absence or unknown id fails loading, Issue #1633). The
shipped values are locked by `DispatcherDefaultsResourceTest`; change both
together, and only with a measured justification (see the reliability report
below for how the current defaults were chosen). The file keeps `defaultProfile`
(the default model profile id, Issue #1633), `tickPeriodMs`, `historyN` and the `watchdog*` keys.

**Model profiles (Issue #1587).** Every model-dependent setting is a value of
one recorded profile per model in
`src/main/resources/cz/vutbr/fit/interlockSim/dispatcher/dispatcher-model-profiles.properties`
(keys `<profileId>.<key>`, `<profileId>.tag` names the model tag; loader
`DispatcherModelProfiles`, value `DispatcherModelProfile`): the derived tag, the
expected Modelfile hash and `num_predict`, `think`, `num_ctx`, temperature, tool
mode, prompt variant, inference timeout, `maxAgentIterations`,
`maxActionsPerTick`, the breaker, the expected p95 latency, the idle bound and
the warning lead time of #1249 (both simulated seconds), and the minimum speed of
the R10 pacing controller (`minimumPacedSpeed`, #1618; provisional 0.1x). Precedence:
`-D` > profile > code. The `model` tag (`-D`, else the tag of the file's `defaultProfile`) picks the
profile, resolved synchronously at wiring with no Ollama call; a tag with no
shipped profile does not start an LLM run unless
`-Dinterlocksim.dispatcher.profile=<id>` names one (`name` and `name:latest`
are one tag). A shipped profile with a malformed value, an unknown key, an
unknown tool mode, `JSON_PLAN` on a V1 variant or a lead time not below the 60 s route TTL fails to load;
a `-D` lead time at or above the TTL gives one WARN. The rule-based arms read
no profile. The run JSON records the profile once (`RunParameters` holds the
effective values, `modelProfile` the rest, with `profileMatch` against the
measured `/api/show` read and `profileOverrides`), and the GUI dispatcher dock
shows the tag and profile id (R52). `ModelProfileHolder` stays the measured read.
Shipped: `qwen25-7b-instruct` (the default, today's values) and
`thinkingcap-qwen-dispatcher` (the V2 prompt variant, Issue #1639; provisional, because no model passed the V2 acceptance test;
ruling F2 of #1587). Its `inferenceTimeoutSeconds` (330 s) bounds a whole cycle
of 2-3 requests: the per-request rule `num_predict / decode rate < timeout`
(8192 / 26.7 = 307 s) is necessary, not sufficient. Its pacing of 0.417 sim s
per wall s is derived from the lead time (45 = 3 x 36 x rate), never measured.
The acceptance test must measure: the decode rate on outputs of at least 4k
tokens, the `eval_count` spread and the `done_reason=length` count, requests per
cycle, cycle p95 and max, the `TIMEOUT_NOOP` count, real sim s per wall s and per
timed-out cycle, breaker opens, idle-trigger fires, and `enforced.power.limit`
of at least 95 W.

**JSON-plan mode (Issue #1632).** `toolMode=JSON_PLAN` (a profile value, or
`-Dinterlocksim.dispatcher.toolMode=JSON_PLAN` together with
`-Dinterlocksim.dispatcher.promptVariant=V2`; V2 only, a V1 variant does not load)
selects `JsonPlanAgentService` in the `KoogAgentFactory` binding: one `/api/chat`
call per cycle with `format` = `JsonPlanSchema` (derived from the V2 tools) and
the run's sampling seed (`-Dinterlocksim.dispatcher.samplingSeed`, default 42) in
`options`, never `tools`. `JsonPlanDispatchAgent` sits behind the same
`KoogDispatchAgent` seam as the tool-calling agent, so `KoogAgentPlanAdapter`
keeps every cycle ending unchanged; each parsed action runs its V2 tool (an
`emergency` cancel first), and the results lead the next cycle message. An
unparseable answer is `PARSE_ERROR`, an empty one `NO_TOOL_CALL`, a cut one
`THINKING_TRUNCATED`; nothing acts and there is no repair call. The run JSON
records `modelProfile.toolMode = JSON_PLAN` and the seed as `params.seed`
(`null` in the tool-calling mode).

**Cycle capture (Issue #1727), diagnostic runs only.** `-Dinterlocksim.dispatcher.promptCaptureDir=<dir>` makes
`PromptCapture` record every cycle in the dispatcher itself (no new proxy layer between it and Ollama): one
subdirectory per run under the named directory, allocated exclusively so runs never mix or overwrite;
`PromptCapture` owns the file layout (`system.txt`, per cycle `message-NNNN.txt`, `reply-NNNN.json`,
`tool-results-NNNN.txt` and `silent-NNNN.txt`, the last naming the `SilentCycleCause`, `none` or `interrupted` for a
stop mid-inference). The capture is off by default and changes no run JSON key. A run with it on is a diagnostic
run: the campaigns of Orders 13 and 14 run with it off.

To record the input of `JsonPlanSeedReproducibilityOllamaTest` (it needs `system.txt` and 3 `cervenyUjezdAI`
messages of a JSON-plan run, V2 prompt variant), run the example in JSON-plan mode with the capture on, then point
the test at ONE run directory (the env var names that directory, not `<dir>`):

```bash
java -ea -Dinterlocksim.dispatcher.promptCaptureDir=/tmp/capture \
  -Dinterlocksim.dispatcher.toolMode=JSON_PLAN -Dinterlocksim.dispatcher.promptVariant=V2 \
  -Dinterlocksim.dispatcher.samplingSeed=42 -Dinterlocksim.dispatcher.model=qwen2.5:7b-instruct \
  -jar interlockSim.jar example cervenyUjezdAI 333
INTERLOCKSIM_JSONPLAN_MESSAGES=/tmp/capture/run-<...> ./gradlew :dispatcher-agent:test --tests '*JsonPlanSeedReproducibilityOllamaTest*'
```

**Never hard-coded (Issue #1633).** No model-dependent value is a code constant of this module: no model tag
in code (the default model is the file's `defaultProfile` id, a missing or unknown id fails loading), no
model-name list (tool capability is the #1626 preflight's), the V1 route block is the part budget
`PromptPart.ROUTES` (3,000 of the old 5,600 `STATION_TOPOLOGY`), and `OllamaExecutorConfig`'s and
`KoogAgentPlanAdapter`'s defaults are the default profile's. `RunParameters.LEGACY_INFERENCE_TIMEOUT_SECONDS`
stays as the decode default of old run JSON. `ModelConstantsTripwireTest` pins this; a new model needs a
profile, not a code change.

**Koog limitation** (version comes from `koogVersion` in
[../gradle.properties](../gradle.properties)): no sampling seed can reach Ollama
on the tool-calling path, and `format` must never be combined with `tools`
(`ConstrainedJsonMutualExclusivityTest`).
Details and evidence:
[../docs/GOAL_10_SP2C27_OLLAMA_CAPABILITY_AUDIT.md](../docs/GOAL_10_SP2C27_OLLAMA_CAPABILITY_AUDIT.md).

**Timing regime:** the simulation never waits for the LLM. The routed pipeline commits at one point (the
low-level queue), and `DispatcherPacing` sets the pace of an LLM run (#1618). The F1 paused-clock ruling (#849)
is history since #1620:
[../docs/GOAL_10_SP2C26_F1_PAUSED_CLOCK_RULING.md](../docs/GOAL_10_SP2C26_F1_PAUSED_CLOCK_RULING.md).

## Manual-only dispatcher sweep (`aiSweep`) — never in CI

`aiSweep` is a CLI mode of the [desktop-ui jar](../desktop-ui/CLAUDE.md), not a
Gradle task, and it belongs in the same **manual-only** category as `heavyTest`:
it needs a live Ollama, forks one JVM per run, and a full grid takes hours.
Nothing in `test`, `integrationTest`, `build` or CI invokes it, and nothing
should.

It exists because Goal 10's amended A4 acceptance criterion (#822 §7) is a
*measured* success rate over N ≥ 10 runs — a claim that cannot be made without
actually performing those runs and recording each one.

**No grid files are committed.** Write the grid for the campaign you are running,
keep it out of `docs/`, and record its content in that campaign's report. The
swept axes are `example`, `model`, `temperature`, `tickPeriodMs`, `historyN`,
`maxActionsPerTick`, `inferenceTimeoutSeconds` (per-cycle LLM inference deadline)
and `promptVariant` (DISPATCHER system-prompt revision: `BASELINE`, `REVISED` — the
shipped default — or `REVISED_STRUCTURAL`, REVISED's instructions with worked examples taken
from the station's structure, Issue #1301; `V2`, the eight V2 tools `approve_train`, `set_route`
(also multi-route chains), `reroute`, `cancel_route` by route id (with `emergency`), `renew_route`,
`hold_train`, `release_hold` and `no_op(reason?)`, Issues #1588 and #1639, selected by `-D` or by the
ThinkingCap profile).

**Profile and seed axes (Issue #1636).** `profile` names model profile ids of #1587
(the child gets `-Dinterlocksim.dispatcher.profile=<id>`); a cell names a profile or a
`model`, never both. A profile cell that also sets an axis the profile owns
(`temperature`, `maxActionsPerTick`, `inferenceTimeoutSeconds`, `promptVariant`) is a
profile override: an exploratory grid runs it and the child records the keys in
`profileOverrides` with `profileMatch=false`; a grid with `"campaign": true` refuses it
before the first run, except `promptVariant` on the default profile (R47). `llmSeed` is
the LLM sampling seed (`-Dinterlocksim.dispatcher.samplingSeed`, recorded as
`params.seed`): only a cell whose effective tool mode is `JSON_PLAN` takes one (the
pinned Koog version has no seed on the tool-calling path). `toolMode` (Issue #1631) names
tool modes (`INLINED_TOOL_CALLS`, `NATIVE_TOOL_RESULTS`, `JSON_PLAN`; the child gets the plain
`-Dinterlocksim.dispatcher.toolMode`): a run axis, not a profile override, so the run keeps
`profileMatch` and a campaign grid takes it; a cell refuses a mode its profile does not load
with (`JSON_PLAN` on a V1 variant) and a mode on an example without an LLM dispatcher.
`trafficSeed` is the generator seed passed as the fourth `example` argument
(`ReplayHeader.seed`); only the examples in `TRAFFIC_SEED_EXAMPLES` take one (vyhybna,
Červený Újezd and Praha, rule-based and LLM arm; not the `*Sync` twins). `SweepGridCheck`
refuses, each with its own message and before the first run (a dry run too): a profile
with a model, an unknown or unloadable profile, a sampling seed off `JSON_PLAN`, a traffic
seed on an example without one, and two cells whose run ids collide after sanitising.
The run id gains `_pr-`, `_ls-`, `_ts-` and `_tm-` parts only when they are set, so older grids
keep their ids and resume as before. The report splits rows by profile, tool mode (named in the
Profile cell when it is not `INLINED_TOOL_CALLS`), `toolNames`, sampling seed and the traffic seed
the run JSON records (the top-level `trafficSeed` key of #1641, on both arms; a file before that
key falls back to the LLM examples' replay header).
A rule-based or dispatcher-free cell ignores `llmSeed` and `profile` (no sampler, no profile),
so a rule-based control arm can share a seeded grid without multiplying into identical runs;
an axis that lists one value twice is refused. A run that times out or crashes is recorded
with its cell's profile, `toolNames` and traffic seed, so it counts in its cell's row. With
`"poolOverSeeds": true` the report adds, right after each group's per-seed rows, one line
marked `pooled over n seed sets`; it repeats those rows' runs and is not the arm's verdict.
An axis omitted from a grid keeps its default — the example below omits
`inferenceTimeoutSeconds` and `promptVariant` on purpose.

```jsonc
// grid.json — the LLM arm. Drop the "model" axis and use "example": ["shuntingLoop"] for the
// rule-based control arm.
{
  "endTimeSeconds": 600,
  "repeat": 10,
  "perRunTimeoutSeconds": 900,
  "axes": {
    "example": ["shuntingLoopAI"],
    "model": ["qwen2.5:7b-instruct"],
    "temperature": [0.28],
    "tickPeriodMs": [0],
    "historyN": [0],
    "maxActionsPerTick": [3]
  }
}
```

Run from the repository root:

```bash
./gradlew :desktop-ui:shadowJar

# Check the grid without launching anything
java -jar desktop-ui/build/libs/interlockSim.jar aiSweep --grid grid.json --dry-run

# The real thing (hours; resumable — re-invoke after an interrupt and it continues)
java -jar desktop-ui/build/libs/interlockSim.jar aiSweep \
  --grid grid.json --out build/reports/dispatcher-sweep

# The rule-based baseline, into the same directory so one report compares both arms (~30 s)
java -jar desktop-ui/build/libs/interlockSim.jar aiSweep \
  --grid baseline-grid.json --out build/reports/dispatcher-sweep
```

Each run writes one JSON under `<out>/<arm>/`, and the sweep renders
`<out>/report.md` when it finishes. Its Arm Comparison pools every run of an arm;
its Parameter Sweep tables (Decision Hygiene, Railway Outcomes, Performance) have
one row per cell, and a cell is the run parameters **and** the example (#1333), so
two examples swept with equal parameters get a row each, with their own `Runs`
and gate (a split row can fall under the gate's 10-run minimum). A run JSON
without `example` shows `(unnamed)`.

A run passes only if its trains that left by their **timetabled InOut**
(trains exited minus wrong exits) reach the **exit bar** of its example (#1315).
The bars live in `ExitPassBars`, beside `RunReportAggregator`, keyed by the
`ExampleNames` constants, each with its control-arm source (horizon, provenance, run
count, figures): half of the deterministic arm's fewest own-InOut exits, rounded
up. The low-traffic bars were measured at 600 s (`CONTROL_ARM_HORIZON_SECONDS`);
the bar of the Praha 16-train level (`prahaHlavniNadraziLevel16`, #1643) was
measured at 5400 s, its own horizon. The Praha peak pair has no bar (owner
decision R12 of 2026-12-12); the campaigns on the Praha timetable follow
[the Praha campaign protocol](../docs/GOAL_9B_PRAHA_CAMPAIGN_PROTOCOL.md). `shuntingLoop`, `shuntingLoopAI` and a run without `example` keep the #895
bar `MIN_TRAINS_EXITED` = 6 — an unnamed file (before schema 13, e.g. an SP5-era
`cervenyUjezd` file) is judged as the #895 network whatever it ran, with its
wrong exits subtracted; an LLM example uses its twin's bar. Wrong exits
subtract, they never veto. A name with no bar (a GUI run of `vyhybna.xml`, say)
gets no exit check and the report prints `exit bar not measured` on its Gate.
The bars are tripwires: re-measure them before reading the gate at another
horizon, and record a new measurement with its source. Arm Comparison pools runs
judged against different bars; each run's verdict reads its own.

A run that exceeds `perRunTimeoutSeconds` is
killed and recorded as `TIMEOUT_ABORT` rather than left absent — an absent failed
run would silently improve the arm's measured rate.

## Model acceptance test (`modelAcceptance`, Issue #1631) — manual only, never in CI

The code of the #1445 acceptance test, so Order 10 runs it and writes no code. One command
starts the whole run on a live Ollama:

```bash
./gradlew :dispatcher-agent:modelAcceptance -PacceptanceRun=/abs/path/run.json
```

The run file (strict JSON; an unknown key such as `temperature`, `top_p`, `top_k` or `num_ctx`
does not load: a sampling point or a `num_ctx` is a profile of #1587) names `profiles` (ids),
`toolModes` (with or without `JSON_PLAN`), the `baseToolMode` (each profile's base cell), the item
plan `items` (`l1`/`l2`/`l3`/`perf`/`wired`: `BASE`, `ALL` or `NONE`; default L1-L3 and wired on
the base cells, items 6-7 in every cell), `samplingSeeds` and `trafficSeeds` (`trafficSeedsByStation`
gives a station its own). A cell is profile × tool mode × **station** (#1737): `stations` maps each
profile to its examples (`shuntingLoopAI`, `cervenyUjezdAI`, `prahaHlavniNadraziAI`), and the
station selects the corpus of L1-L3, the network of items 6-7 and the example of the wired grid. A
V2 tool with fewer target states than `trialsPerTool` on a station (on vyhybna:
`approve_train` 15, `release_hold` 6)
is `NOT_APPLICABLE` there, never dropped silently, and `check` refuses a run file in which a tool
is applicable on no station of a profile. `overrides` records, per profile, the prompt variant of the
default profile (the R47 override: `qwen25-7b-instruct` runs V2 as `profileOverrides=[promptVariant]`)
and a `num_ctx` that gives the prompt reserve of 1,600 tokens (`PromptReserve`: `num_ctx` - `num_predict`
- the sum of the V2 part budgets; ThinkingCap has 92 at 16,384 and needs 20,480). Item 8 passes only
when each of the 3 wired runs of a station cell ends `NATURAL_COMPLETION`; the wired grid cannot carry
a `num_ctx` override (no `aiSweep` axis), so wired runs use the shipped `num_ctx`. The task runs the
`ollama-test` classes `Acceptance*LiveCheck` of the `acceptance` test package in order: the
preflight (the #1626 `/api/show` verdict plus `ollama ps` 100 % GPU and one model, the Ollama
version, the digest, the enforced power limit and VRAM; a failed line stops every later stage),
L1-L3 on the committed corpora (`cervenyUjezdAI` of #1630, the Praha low-traffic corpus
`v2-trial-corpus-praha.tsv` and the vyhybna corpus `v2-trial-corpus-vyhybna.tsv`, written with
`INTERLOCKSIM_V2_CORPUS_NETWORK=SHUNTING_LOOP_AI`), one lock-stepped run per cell for items 6-7,
and an `aiSweep` campaign grid per cell for item 8, then writes `build/acceptance/<profile>/`
`result.json` and `result.md` (each cell folder also keeps two `/api/chat` request bodies of each
item, the first one, `first-request-<item>.json`, and the first one after a model reply,
`later-request-<item>.json`; the transport line names both). Pass rules: `AcceptanceRules`; R50
reruns only infrastructure failures and voids a set after 2 reruns (a wired run that `aiSweep`
records as `CRASH`, no model output, is moved aside and run again). Re-invoking the task resumes by trial id; a changed run file,
commit (`-dirty` on an unclean tree), jar, profile or measured model (`identity.json`) is refused
(`-PacceptanceOut=<folder>` starts a new run elsewhere). **Two models:** list
both profile ids in `profiles` (each gets its base cells and its own result file), or run the task
once per model with its own run file and `-PacceptanceOut`; no code changes. The CI
self-check (`ModelAcceptanceSelfCheckTest`) runs the whole harness on scripted models.

Results and interpretation live in two reports, and only these two:
[../docs/GOAL_10_SP2C14_RELIABILITY_REPORT.md](../docs/GOAL_10_SP2C14_RELIABILITY_REPORT.md)
(Issue #837 — the measured A4 outcome, and the surviving record of every campaign
run so far) and
[../docs/GOAL_10_SP2C15_FRONTIER_DIAGNOSTIC_SETUP.md](../docs/GOAL_10_SP2C15_FRONTIER_DIAGNOSTIC_SETUP.md)
(Issue #838 — the larger-model diagnostic, prepared but never run, which is the
next open step).

## Ollama Setup

- Default endpoint `http://localhost:11434`; model `qwen2.5:7b-instruct`.
- The Ollama HTTP client is pinned to Ktor's CIO engine (Issue #1341): build model clients only
  through `cancellableOllamaClient` — the module's single construction funnel, guarded by
  `DispatcherOllamaClientTripwireTest`. Full rationale in
  [CancellableOllamaHttpClientFactory.kt](src/main/kotlin/cz/vutbr/fit/interlockSim/dispatcher/executor/CancellableOllamaHttpClientFactory.kt)'s KDoc.
- Start natively (`ollama serve`) or with `docker compose --profile ollama up -d --wait ollama`
  (the compose file defines an `ollama` profile).
- Executor setup and troubleshooting:
  [../docs/SP1_5_OLLAMA_EXECUTOR_SETUP.md](../docs/SP1_5_OLLAMA_EXECUTOR_SETUP.md).
- Model evaluation history (why qwen2.5:7b):
  [../docs/GOAL_10_SP3_1_LLM_MODEL_EVALUATION.md](../docs/GOAL_10_SP3_1_LLM_MODEL_EVALUATION.md).
