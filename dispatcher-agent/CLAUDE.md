# CLAUDE.md — :dispatcher-agent

Guidance for Claude Code when working in `:dispatcher-agent`. Repo-wide rules live in the
[root CLAUDE.md](../CLAUDE.md). This file holds what you must know before you change code here; the details are in
the KDoc of the named symbols. How to start, watch and read a live LLM run is in the skill `dispatcher-run`; how to
design a prompt, a tool or a campaign is in the skill `agent-design`.

The module holds the LLM dispatcher: Koog agents, the Ollama executor, run observation and metrics, plan adapters, the
`aiSweep` grid runner and the model acceptance test. Plain JVM module.

**Dependency direction (do not break):** `:core` ← `:dispatcher-agent` ← `:desktop-ui`. `:fast-sim` must NEVER depend
on this module: the native binary must not pull LLM dependencies. `RuleBasedDispatcher` and the command model
(`HighLevelCommand`) live in `:core` on purpose, to avoid a dependency cycle. The wire names of the V1 tools
(`ReleaseRoute`, `NoAction`, `cancel_route`, `no_action`) stay, pinned by `CommandWireNamesTest`.

**AWT.** The only AWT use is the check in `DispatcherRuntime.join` that refuses a join on the event dispatch thread,
because it would freeze the GUI (`DispatcherRuntimeJoinTest`). GUI callers stop the runtime without waiting. Do not
remove the check, and keep the module otherwise free of AWT.

## Build and Test

```bash
./gradlew :dispatcher-agent:test              # Unit tests (no integration/heavy/ollama tags)
./gradlew :dispatcher-agent:integrationTest   # Probes Ollama; see below
./gradlew :dispatcher-agent:heavyTest         # Manual only: skill heavy-tests
./gradlew :dispatcher-agent:dispatcherReliabilityReport   # Renders report from stored run JSONs
```

- **`integrationTest` probes `localhost:11434` first.** With a live Ollama it includes the `ollama-test` tests. Without
  one it fails locally with instructions, and in CI it warns and skips the tag. `:dispatcher-agent:test` never runs
  that tag.
- **`-PwithoutOllama=true`** makes `integrationTest` leave out the `ollama-test` tests with a warning and without a probe,
  also when an Ollama answers. Only the Docker test stage uses it; it affects no other task.
- **The model of the `ollama-test` tests** comes from `-Dinterlocksim.dispatcher.profile=<profile id>` (an id of
  `dispatcher-model-profiles.properties`); without it, the default profile runs.
- **A new test on an LLM example must pass without Ollama,** because CI has none and every LLM run starts with
  `LlmRunPreflight` (a failure is CLI exit code 5; no production switch skips it). A test that goes through Koin keeps
  the fake `ModelfileHashSource` of `InterlockSimTestModule`. A test that goes through `Main` points its
  `OllamaExecutorConfig` at a `MockOllamaServer`, as `MainLlmRunPreflightTest` does. Proof: the test passes alone with
  `CI=true` and `OLLAMA_BASE_URL` on a closed port.

### When heavy tests are needed

The root cases (root `CLAUDE.md`, "Tests") need all three modules. A change of behaviour in these places needs the modules in
the second column:

| Changed | Modules |
|---|---|
| Concurrency and pacing: `AgentLoopDriver`, `SnapshotSignal`, `DispatcherRuntime`, `DispatchDecisionApplier` | `:dispatcher-agent`, `:desktop-ui` |
| `OrphanReservationSweeper`, `RegistryPartialRouteReleaser` | `:dispatcher-agent`, `:desktop-ui` |
| The routed pipeline (`routing`) | `:dispatcher-agent`, `:desktop-ui` |
| `RuleBasedPlanAdapter` (the wired default planner) | `:desktop-ui` |
| The run recorder and the run snapshot (`DefaultDispatcherRunRecorder`, `DefaultRunSnapshotStore`), not reports or LLM-only classes | `:dispatcher-agent`, `:desktop-ui` |

## Run JSON schema changes

A change to the run JSON (`DispatcherRunSnapshot`, `RunParameters`, `RailwayOutcome`, or an enum that they store) needs
three edits: `DispatcherRunSnapshot.CURRENT_SCHEMA_VERSION`, its KDoc history, and `RunRecordJsonWriter` in `:core`
(package `persistence`), which writes the same JSON for runs without an LLM and spells the keys and the schema number
as strings. `RunRecordJsonReadBackTest` in `:desktop-ui` fails until the two match.

## Wire check (agent request bodies)

`AgentWireBodyTest` pins the raw `/api/chat` request bodies of the production agent as golden files
(`agent_wire_*_golden.json` under the test resources; `-text` in `.gitattributes` keeps them byte-stable). They were
recorded on Koog 1.1.1 and proven byte-equal on Koog 1.5.0; the bodies of the JSON-plan mode and of the unknown tool
were recorded on 1.5.0. A version upgrade must keep them byte-equal: a difference means that the model gets another
input. Stop, name the cause and ask the owner. Record a golden again only for a deliberate change of the prompt, the
tools or the profile, in that change's own PR. A mismatch writes the actual bodies below `build/wire-actual/`.

**Freeze (Goal 9C):** the V2 cycle message and the trial corpora do not change from the acceptance run (#1829) to the
end of the exit campaign (#1756). One exception, accepted by the owner on 2026-12-31: #1923 (PR #1972) added a
refusal line for `approve_train` to the V2 cycle message (`APPROVE_REJECTED`); a useless approval was silently
applied before. The V1 cycle message stays byte-equal: YOUR ROUTES (`YourRoutesBlock`) is V2 only.

## How a cycle behaves

- **The simulation never waits for the LLM.** The routed pipeline commits at one point, the low-level queue, and
  `DispatcherPacing` sets the pace of an LLM run (#1618).
- **Settled observation (V2 only, #1833).** The simulation publishes an observation before it carries out the commands
  of that step. So after a batch the next cycle starts only on an observation later than the drain of that batch, or
  after 5 control steps with a WARN (`SettledPictureGate`). A harness that releases the driver by hand must ask
  `permits` first, or it waits for a cycle that never comes.
- **Silent cycles.** An LLM cycle without a command counts under exactly one `SilentCycleCause`; no rule-based fallback
  acts (#1413), and it never breaks a clean run (`CleanRunRule`). `TIMEOUT`, `TRANSPORT`, `EXCEPTION` and
  `THINKING_TRUNCATED` feed the circuit breaker; the other causes do not count as a failure there.
- **Prompt budget.** Every part of a prompt has a token budget in `PromptBudget` (`PromptPart`): a new part needs its
  own. The budgets plus `expectedNumPredict` must stay below the profile's `numCtx`, or the profile does not load. A
  static part over its budget stops the run start (`KoogAgentFactory.checkWiring`); dynamic parts are cut, and the run
  JSON counts the cuts (`promptPartCuts`).

## Known limits at the close of Goal 9B

The open work is Goal 9C (#1841); the state is in [GOAL_9C_DEMANDS.md](../docs/GOAL_9C_DEMANDS.md).

- No model passed the acceptance test on the V2 tools. Order 12 failed item L3; Order 14 has no verdict.
- Koog (1.1.1 and 1.5.0) drops a tool call that comes beside text after a tool result. On the V2 tools
  `ToolCallTextRemovingPromptExecutor` removes that text first, so the call runs (#1830). The V1 tools still lose it.
- Koog (1.1.1 and 1.5.0) and Ollama drop earlier reasoning (#1831).
- The default `qwen2.5:7b-instruct` runs on the V1 tools. Its first round on V2 failed.
- The prompt token factor of ThinkingCap ships as 1.0. Measured values go up to 1.194.
- `expectedModelfileSha256` is not set in a shipped profile, so `profileMatch` proves no identity.
- `DispatcherMode.MANUAL` is monitor-only, and the Goal 9A conflict-resolution classes still exist.
- #1808 (Goal 4): in the low-traffic Praha examples (`prahaHlavniNadrazi`, `prahaHlavniNadraziAI`) a train without a
  planned track can get a track with no way to its own exit, when every track toward that exit is busy. The rule-based
  arm and V2 let it leave by another exit (`WRONG_OUT`); V1 refuses and the run ends at the standstill stop. Seen on traffic
  seeds 5, 7 and 8, not on 0 to 4. The timetabled Praha examples are not affected. It is never an unsafe route.
- The wait rule of #1976 (2027-01) changed when a run ends, in the rule-based arm and the LLM arm. A normal wait ends no run
  (no 180 s stop, no `DISPATCHER_IDLE`), so end causes, exits and passes measured before it cannot be compared with
  later ones.

## Configuration

`dispatcher-defaults.properties` (under `src/main/resources/.../dispatcher/`) is the middle of three tiers:
`-Dinterlocksim.dispatcher.*` > this file > code constant. A missing or malformed value logs a WARN and falls through;
only a missing or unknown `defaultProfile` fails the loading. `DispatcherDefaultsResourceTest` locks the shipped
values: change both together, and only with a measured justification.

**Model profiles (#1587).** Every model-dependent setting is a value of one profile per model in
`dispatcher-model-profiles.properties` beside it (loader `DispatcherModelProfiles`; the comments there give the source
of each number). Precedence: `-D` > profile > code.

- The model tag picks the profile. A tag without a shipped profile starts no LLM run unless
  `-Dinterlocksim.dispatcher.profile=<id>` names one.
- **No model-dependent value is a constant in code** (#1633, `ModelConstantsTripwireTest`): no tag, no list of model
  names, no timeout. A new model needs a profile, not a code change.
- The warning lead time must stay below the 60 s route TTL, or a shipped profile does not load.
- Shipped: `qwen25-7b-instruct` (default, V1 tools) and `thinkingcap-qwen-dispatcher` (V2 tools, provisional).

**Prompt variant `V2_REAL_CALLS` (#1804).** `V2` with the same system prompt and an edited cycle message
(`CycleMessageRenderer`). No profile and no default selects it: name it (`promptVariant`). It does not load with
`JSON_PLAN`. It held its marks on `qwen2.5` at Červený Újezd: a better call rate, but not more
exits than `V2` (#1804). Keep it out of every profile and default until #1948 is fixed and the variant is retested
with the full bar recorded on #1948: per-seed exits not below the old text and 0 emergency cancels without a danger.
The V2 gate tells a train that waits at its entry to cancel its valid route.

**JSON-plan mode (#1632).** `toolMode=JSON_PLAN` makes one `/api/chat` call per cycle with `format` and a sampling seed,
and never `tools` (`JsonPlanDispatchAgent`). It needs the V2 prompt variant: a shipped V1 profile with it does not load,
and a `-D` tool mode on V1 is ignored with a WARN.

**Koog limits.** On the tool-calling path no sampling seed can reach Ollama, and `format` must never be combined with
`tools` (`ConstrainedJsonMutualExclusivityTest`). Evidence:
[GOAL_10_SP2C27_OLLAMA_CAPABILITY_AUDIT.md](../docs/GOAL_10_SP2C27_OLLAMA_CAPABILITY_AUDIT.md).

**Cycle capture (#1727).** `-Dinterlocksim.dispatcher.promptCaptureDir=<dir>` records every cycle (`PromptCapture`).
It is for diagnostic runs only; run a campaign with it off.

## Manual-only dispatcher sweep (`aiSweep`) — never in CI

`aiSweep` is a CLI mode of the [desktop-ui jar](../desktop-ui/CLAUDE.md), not a Gradle task. It needs a live Ollama,
forks one JVM per run, and a full grid takes hours. Nothing in `test`, `integrationTest`, `build` or CI starts it, and
nothing may. The use is in the skill `dispatcher-run`, the grid format in its `grid-reference.md`. No grid file is
committed.

For code changes: `SweepGridCheck` refuses a wrong grid before the first run, and `SweepCell.slug` keeps the run ids of
older grids stable, because resume finds a run by its id. **A new example has no exit bar until one is measured** and
entered in `ExitPassBars` with its source and horizon; until then its gate prints `exit bar not measured`.

## Model acceptance test (`modelAcceptance`, Issue #1631) — manual only, never in CI

`./gradlew :dispatcher-agent:modelAcceptance -PacceptanceRun=/abs/path/run.json` runs the acceptance test of #1445 on a
live Ollama (`ModelAcceptanceHarness`, test package `acceptance`). The use and the run file are in the skill
`dispatcher-run`. The pass rules are in `AcceptanceRules`; a change of them needs the owner. CI runs the whole harness
on scripted models (`ModelAcceptanceSelfCheckTest`).

## Reports

- [GOAL_10_SP2C14_RELIABILITY_REPORT.md](../docs/GOAL_10_SP2C14_RELIABILITY_REPORT.md) (#837): the campaigns of Goal 10.
- [GOAL_10_SP2C15_FRONTIER_DIAGNOSTIC_SETUP.md](../docs/GOAL_10_SP2C15_FRONTIER_DIAGNOSTIC_SETUP.md) (#838): the
  larger-model diagnostic, prepared but never run.
- [GOAL_9C_DEMANDS.md](../docs/GOAL_9C_DEMANDS.md): the live runs of Goal 9B, and which numbers are stale.

## Ollama Setup

- Default endpoint `http://localhost:11434`; model `qwen2.5:7b-instruct`.
- Start natively (`ollama serve`) or with `docker compose --profile ollama up -d --wait ollama`.
- Build model clients only through `cancellableOllamaClient`, which pins Ktor's CIO engine (#1341, guarded by
  `DispatcherOllamaClientTripwireTest`).
- Setup and troubleshooting: [SP1_5_OLLAMA_EXECUTOR_SETUP.md](../docs/SP1_5_OLLAMA_EXECUTOR_SETUP.md). Model evaluation
  history: [GOAL_10_SP3_1_LLM_MODEL_EVALUATION.md](../docs/GOAL_10_SP3_1_LLM_MODEL_EVALUATION.md).
