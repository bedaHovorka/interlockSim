# Goal 9B: the campaign protocol for the LLM dispatcher on the Praha timetable

**Status:** written 2026-12-12, before any outcome is seen (Issue #1593, Goal 9B SP14.1; checklist item "Campaign
protocol" of #1448). Amended 2026-12-21 (Issue #1738, replan of 2026-12-20 on #1434, rulings R53-R71): the Order
numbers, the size of the LLM arm (R65), the shakedown run (R57 replaces R51), the harness and the wall-time
arithmetic. Dated note of 2026-12-25 (owner rulings R104-R110 on #1434): the shakedown run of R57 uses the provisional
ThinkingCap profile ([section 2](#2-the-freeze-rule), item 7). Not frozen yet: see [section 2](#2-the-freeze-rule). Per
R66 it is signed off after the shakedown run.

**Note of 2026-12-25, at the close of Goal 9B:** this protocol is **not signed**. Goal 9B ran neither campaign. Both
campaigns are Goal 9C (#1836 gate G1 and sign-off, #1753 the LLM arm, #1756 the exit campaign), and "Order 13" and
"Order 14" below are no longer Goal 9B work. The rule "no live model on a #1489 example before the sign-off" still binds.

This document fixes how the LLM campaigns on the Praha hl.n. timetable (#1489) are run and judged. It serves two
campaigns:

- the **#1447 LLM arm** (Order 13);
- the **exit campaign of #1448** (Order 14).

"Outcome" means the result of an LLM run on a #1489 example, at any level. Control-arm results are an input, not an
outcome. No LLM run on a #1489 example was looked at when this text was written.

Every number below is an owner ruling, a role ruling, a measurement with its source, or is marked **estimate**.

## 1. Owner decision of 2026-12-12: the exit level is the 16-train level (R12)

The full 24-train peak does not fit the rule-based control arm at the 180 s stall horizon. One normal-range seed of the
peak golden (seed 4) ends by the 180 s error stop of `Train.waitForPathOrReportStall` on a correct long wait (#1591
measurement, #1655 re-measure, result comment of 2026-12-12 on #1447). The owner kept the 180 s horizon. So R12
applies, said plainly:

> Since #1675 (owner decision O4 of 2026-12-14, the stall deferral: a wait backed by a train that progresses on its
> own is not stopped at 180 s, up to 180 s + the longest planned dwell) peak seed 4 completes its 24 trains, and its
> golden row is re-pinned. R12 was decided on the old outcome and stays as the owner decided: the 16-train level stays
> the exit level, and the peak pair keeps no exit bar.

> Note of 2027-01-01 (#1976): the bound of 180 s + the longest planned dwell is gone. In every run with a dispatcher a
> train waits as long as a train ahead can still clear its route; the run stops at a standstill (60 s without that, and
> at least 180 s of waiting), and a normal wait is no open work of the idle-work trigger. The golden rows of the control
> arms did not change. End causes, exits and passes of LLM runs before and after #1976 cannot be compared, so a campaign
> never pools runs from both sides of it.

**Goal 9B exits at the 16-train level of the #1489 timetable (R46), not at the scaled peak of 24 trains.**

Both campaigns of this protocol run the 16-train level. They are separate campaigns: each has its own identity binding
([section 9](#9-the-identity-part-bound-per-campaign)) and their runs are never pooled.

**The size of the two campaigns (owner ruling R65, 2026-12-20):** the #1447 LLM arm is 3 seeds x 2 runs = 6 runs; the
exit campaign stays 10 seeds x 2 runs = 20 runs. The arm is a rehearsal of the harness and the model, not evidence for
the exit ([section 4](#4-the-exit-gate) gives its pass rule).

---

## 2. The freeze rule

Ruling of the traffic-simulation-expert on a condition of the qa-engineer, 2026-12-08:

1. The merge commit of this document and a sign-off comment of both reviewers on #1448 freeze it. The sign-off comments
   cite the commit they sign.
2. Before the sign-off no live model of any tag drives a #1489 example at any level, except the one shakedown run of
   R57 (item 7). Those examples run otherwise only with Ollama unreachable or with a scripted source.
3. The **judging part** (gate, seed rule, range, levels, bars, reported figures, rerun rule) may be amended as said
   above, until the first wired run of a live model on a #1489 example. After that run it never changes.
4. The **identity part** (jar, model digest, profile, harness lines, pacing settings) is bound per campaign before that
   campaign's first run and never inside it. A new binding is the recorded change that the Attempts rule asks for
   ([section 8](#8-attempts)).
5. The profile that passed the acceptance test of Order 10 comes in as such a binding. The acceptance test has no wired
   run on a #1489 example. Its wired runs are by station (R68): `shuntingLoopAI`, `cervenyUjezdAI` and the low-traffic
   `prahaHlavniNadraziAI`; none of them is a #1489 example.
6. A run of another model after the sign-off is listed as a non-campaign run ([section 14](#14-non-campaign-runs)) and
   is never pooled. After Order 10 a live run on Praha uses the accepted ThinkingCap profile (R56, R69); the accepted
   model of another station is not a Praha model.
7. **Exception (owner ruling R57, which amends R51):** one shakedown run of the 16-train example
   `prahaHlavniNadraziLevel16AI` on the accepted ThinkingCap profile (`thinkingcap-qwen-dispatcher:latest`) is allowed
   before the sign-off. It runs on one traffic seed named in the PR that carries the run's harness line, before the run:
   the seed is outside the candidates 0-19 of [section 4](#4-the-exit-gate), so no campaign seed is looked at (the seed
   rule is in [section 14](#14-non-campaign-runs); this document names no seed). It runs after the acceptance test of
   Order 10 passes and before the sign-off (R66). Only interface facts are read from it: the wall time and the
   **measured** simulated-seconds-per-wall-second rate, the cycle latency, the prompt size against `num_ctx`, the cut
   flags, the stale counters and the end cause. Its railway outcome (exits, waits, the clean verdict, the exit bar, the
   delay figures) is not read and not reported; the run JSON is kept and nobody quotes those fields. The run is listed
   as a non-campaign run, is never pooled, and does not freeze the judging part. Its prompt size is measured, because
   #1637 is merged (`ollamaReplyStats.promptEvalCount`, `promptPartCuts`).

   **Note of 2026-12-25 (owner rulings R104-R110 on #1434).** The ThinkingCap cell did not pass the acceptance test
   (result comment of 2026-12-25 on #1445), so no accepted profile exists yet. The owner allows the one shakedown run
   before that: it uses the **provisional** ThinkingCap profile as shipped, with no override, as a measurement. For this
   run only, the conditions "on the accepted ThinkingCap profile" and "after the acceptance test of Order 10 passes" do
   not apply, nor does the accepted-profile rule of item 6 (R56, R69). It is the shakedown run of R57, not a second one:
   everything else of this item holds, so it is never pooled and does not freeze the judging part. The cycle capture
   (`PromptCapture`) is on, so the run is a diagnostic run; a script reads the capture and reports counts only (R108).
   The gate, the seed rule, the range, the levels, the bars, the reported figures and the rerun rule do not change. One
   rerun under [section 7](#7-the-infrastructure-rerun-rule) may start without a new word of the owner; a second one
   needs it (R109).

Appending a row to [section 14](#14-non-campaign-runs) is not an amendment.

# Part A: the judging part

The judging part is sections 3 to 8. It may get a dated amendment, with its reason and the sign-offs of both reviewers
(traffic-simulation-expert, qa-engineer), only until the first wired run of a live model (any tag, campaign or not) on a
#1489 example. After that run nothing in the judging part changes. The shakedown run of R57 does not count as that run
([section 2](#2-the-freeze-rule)).

## 3. The levels

Owner ruling R46 and the owner decision of 2026-12-12 (R12). A level is named only with its example pair, its
control-arm golden and its `ExitPassBars` entry.

| Level | Trains | Control example | LLM example | Control-arm golden | `ExitPassBars` entry | Role |
|---|---|---|---|---|---|---|
| 16-train level, `PrahaPeakTimetable.Level.LEVEL_16` | 16: #1-#12, #13, #16, #18, #23 | `prahaHlavniNadraziLevel16` | `prahaHlavniNadraziLevel16AI` | `PrahaLevel16ControlArmGoldenTest` (no disturbance + seeds 0-9, 5400 s) | `prahaHlavniNadraziLevel16`: bar **8**; the LLM example reads it through `ExitPassBars.LLM_TWINS` | the level of the #1447 LLM arm (R46) **and** of the exit campaign (R12) **and** the R57 shakedown run |
| scaled peak, `PrahaPeakTimetable.Level.PEAK` | 24 | `prahaHlavniNadraziPeak` | `prahaHlavniNadraziPeakAI` | `PrahaPeakControlArmGoldenTest` (no disturbance + seeds 0-9, 5400 s; seed 4 pinned `TERMINATED_EARLY` until #1675, `NATURAL_COMPLETION` since) | none: the pair stays in `EXCLUDED_FROM_EXIT_BARS` of `ExitPassBarsTest` | no campaign and no live run |

Both levels run the Station variant `praha-hlavni-nadrazi-station.xml` and the same timetable revision
([section 10](#10-timetable-identity)).

**The exit bar** (source: `ExitBarSource` of the `prahaHlavniNadraziLevel16` entry; #1643 measurement):

| Field | Value |
|---|---|
| bar | 8 own-InOut exits (half of the fewest, rounded up: ceil(16 / 2)) |
| horizon | 5400 s |
| provenance | Issue #1643 on PR #1667 (branch `goal9b-1643-level-16`), pre-rebase commit `f63c6b4b`; re-measured unchanged by #1675 |
| run count | 11 (the golden set: no disturbance + normal-range seeds 0-9) |
| raw figures | 16/16 entered/exited, 0 wrong exits, `NATURAL_COMPLETION` on all 11; cross-check over seeds 0-29: 16 own-InOut exits on all 31 runs |

The bar of the low-traffic examples was measured at 600 s (`ExitPassBars.CONTROL_ARM_HORIZON_SECONDS`); the bar of the
16-train level was measured at its own horizon of 5400 s. A campaign runs at the horizon of its bar.

The peak entry of the original #1593 scope (bar 12 from #1591) is not added: the peak does not fit the control arm, so
it has no exit bar. This answers the open point of #1593 "which PR commits the `ExitPassBars` entry of the peak
example": none. The level's entry came with #1643.

## 4. The exit gate

The gate equals the "Wired proof (the exit gate)" of #1448. Nothing in it is softened. Only the level is the one of
[section 1](#1-owner-decision-of-2026-12-12-the-exit-level-is-the-16-train-level-r12).

**What a traffic seed varies** (the #1447 ruling of 2026-11-26: arrival disturbance only). The timetable is fixed. The
seed varies only the arrival disturbance around it: the lateness or earliness of each train at its entry InOut. The
seed adds, removes or reorders no timetable train and changes no route. So the 10 seeds sample 10 different conflict
situations, and the 2 runs per seed sample the LLM's own variance (Koog has no sampling seed).

**Seeds.**

1. Candidates in the order 0, 1, 2, ….
2. Each candidate is validated by the Goal 1B seed rule ([SP10-praha-llm-dispatcher.md](https://github.com/bedaHovorka/interlockSim/blob/4b2dcd625c06cce8a284ab3f5bda3bdf3d6417eb/docs/goal9b-demands/SP10-praha-llm-dispatcher.md), narrowed
   rule): the control arm completes the seed's traffic (`NATURAL_COMPLETION`, every train entered has exited), and its
   blind class-A count is 0. The classes are read from the `WRONG_OUT` log lines of `ShuntingLoop`. Fallback class A
   and class B are recorded, not judged.
3. A seed whose control-arm event list equals that of a seed accepted before it is rejected, so no situation is counted
   twice. The control arm is deterministic, so its event list follows from the planned entries of the seed: two seeds
   are equal when `PlannedEntries.ofLevel(Level.LEVEL_16, ArrivalDisturbance.Normal(seed))` gives the same list
   (train number, entry InOut, entry second) for both.
4. A rejected seed is reported, never retried.
5. **Candidate cap: 20** (proposal of the railway-civil-engineer; **confirmed by the traffic-simulation-expert in this
   amendment**, and the sign-off on #1448 records it). If the cap is reached with fewer than the campaign's seeds
   accepted (10 for the exit campaign, 3 for the #1447 LLM arm), the campaign does not start and R12 applies again: a
   thinner timetable, said plainly.
6. The first 10 accepted seeds are the seeds of the exit campaign. The first 3 accepted seeds are the seeds of the
   #1447 LLM arm.

The control arm validates the seeds on the same jar as the campaign, before the campaign's first LLM run
([section 12](#12-the-harness)).

**Runs.** 2 LLM runs per seed = 20 runs, all on one frozen jar, one model digest and one profile.

**Pass.** The campaign passes when all three hold:

- every run is clean by the pass-bar rule (#1476, `CleanRunRule`) and ends `NATURAL_COMPLETION`;
- at least 16 of 20 runs pass `ExitPassBars` for the example (8 own-InOut exits, [section 3](#3-the-levels));
- every seed passes at least once.

`TIMEOUT_ABORT` and a watchdog stop (either trigger of #1485) are failures, never infrastructure.

**Reported with the verdict** (owner ruling R6 stands: every run clean): the per-run clean rate and its 95 % lower bound
(20 of 20 clean gives 0.86).

**The #1447 LLM arm (Order 13)** uses the same level and the same seed rule (R65, [section 1](#1-owner-decision-of-2026-12-12-the-exit-level-is-the-16-train-level-r12)):
the first 3 accepted seeds, 2 runs each = 6 runs, on one frozen jar, one model digest and one profile. Its pass rule
(ruled by the traffic-simulation-expert as arbiter, 2026-12-20; the qa-engineer confirms it at the sign-off) is the
gate scaled to 6 runs; all three hold:

- every run is clean by the pass-bar rule (`CleanRunRule`) and ends `NATURAL_COMPLETION`;
- at least 5 of 6 runs pass `ExitPassBars` for the example (the 16-of-20 share, 0.8 x 6 = 4.8, rounded up);
- every seed passes at least once.

`TIMEOUT_ABORT` and a watchdog stop are failures, never infrastructure. Reported with the verdict: the per-run clean
rate and its 95 % lower bound (6 of 6 clean gives 0.61). The arm is a rehearsal: a pass is no evidence for the exit,
and the exit campaign judges on its own 20 runs.

## 5. The range of the seed: the normal range (R45)

Owner ruling R45: the exit campaign draws from the normal range. The range is fixed here, not by a later amendment.
**Late-and-bunched is a separate arm (R13): it is reported, never the exit gate.**

The normal range as `ArrivalDisturbance.Normal(seed)` draws it (ruling of the railway-civil-engineer, 2026-12-08, on
#1590; **estimates**, domain practice; `docs/PRAHA_PEAK_TIMETABLE.md`, section 6):

| Parameter | Value | Symbol |
|---|---|---|
| share of early trains | 10 %, uniform on [-60, 0) s | `ArrivalDisturbance.EARLY_SHARE`, `EARLY_MIN_SECONDS` |
| share of trains 0-180 s late | 75 %, uniform on [0, 180] s | `ON_TIME_SHARE`, `ON_TIME_MAX_SECONDS` |
| the rest | 15 %, uniform on (180, 600] s | `LATE_MAX_SECONDS` |
| unit | whole seconds | |
| generator | one `kotlin.random.Random(seed)`, one draw per train in train-number order | `ArrivalDisturbance.Normal` |
| draws of a level | made for all 24 trains in train-number order, then the trains outside the level are dropped, then the spacing runs (ruling of the railway-civil-engineer and the traffic-simulation-expert, 2026-12-12) | `PlannedEntries.ofLevel` |
| spacing per entry InOut | planned order kept (no overtaking on a line track), at least 120 s apart, a train that breaks this moves later, no entry before second 0 | `PlannedEntries.MIN_ENTRY_SPACING_SECONDS` |

About 89 % of arrivals are within 5 min (ČD, first half of 2023: 88.8-89.8 %). The CLI seed `args[3]` always means
`ArrivalDisturbance.Normal` of that seed; no disturbance is not a campaign seed.

The late-and-bunched arm is a later leaf of #1447 (#1642 for its control part; its LLM part in Order 13), with its own
parameters (on the 16-train level, R12: 3 trains 300-1200 s late and one train 1200-1800 s, 4 of 16 = 25 %, one bunch
of 2 or 3 trains of one entry InOut at 120 s, the rest in the normal range; horizon 7200 s; **estimates**,
railway-civil-engineer 2026-12-08, re-ruled for the level with the traffic-simulation-expert on 2026-12-13;
`LateAndBunched`). Its result never enters the gate of [section 4](#4-the-exit-gate).

## 6. Reported figures (never a pass rule)

Ruling of the railway-civil-engineer, 2026-12-08. Per run, and for the control arm of the same seed:

- the departure delay: mean, max, and the count of trains more than 5 min late;
- the delay the station added: exit delay minus entry delay, per train, with mean and max;
- the station-track deviations (train, planned track, actual track).

These figures are reported beside the verdict. None of them makes a run pass or fail.

**R40 counts.** The record of any Červený Újezd campaign of Orders 7-16 holds the two counts of #1440: the episodes in
which both routes of a not-enforced pair were live at once, and the episodes in which both track sections of a crossing
section pair were occupied at once, for the LLM arm and for the control arm. A run with a count above 0 is reported
apart and is no evidence of safe movement. A Praha record holds the counts too if #1592 finds a crossing section pair
on the Station variant; #1592 pinned none.

## 7. The infrastructure rerun rule

The rule of #1448, unchanged, fixed before any outcome is seen:

1. A run is rerun only on a recorded signal:
   - Ollama unreachable before or after the run;
   - enforced GPU power limit below 90 W;
   - `ollama ps` not at 100 % GPU;
   - a truncated generation in the Ollama server log.
2. Reruns use the same jar. The originals are kept and reported.
3. More than 3 reruns make the campaign void.

Owner ruling R50: the rule holds for every campaign of Orders 7-16. A 10-run wiring campaign is void when it needs more
than 2 reruns. The rule also holds for the 3-run sets and the 20-trial sets (for example the V2 check of R47): the same
signals, the same jar, the originals kept. The void bounds are rulings of the traffic-simulation-expert (the sign-off on #1448
records them; the qa-engineer confirms the bound of the 6-run campaign there): a 3-run set is void at more than 1
rerun, a 20-trial set at more than 3 reruns (the campaign bound), and the 6-run campaign of the #1447 LLM arm
([section 4](#4-the-exit-gate)) at **more than 1 rerun**.

A failed preflight check of [section 11](#11-the-machine-state-preflight) before a run means the run does not start;
after a run it is a recorded signal of this rule.

## 8. Attempts

- One campaign per binding.
- A failed or void campaign is reported.
- A new campaign needs a recorded change: code, profile or timetable (a new identity binding). Its report lists every
  earlier attempt with its verdict.
- A code change inside a campaign makes it void.

---

# Part B: the identity part

## 9. The identity part, bound per campaign

Each campaign binds these before its first run, in a dated comment on #1448 that cites the commit of this document. The
binding never changes inside the campaign.

| Item | What is bound | Source |
|---|---|---|
| jar | sha256 of `interlockSim.jar` and its `Build-Commit` manifest value. The jar is built from a clean checkout of the tip that holds the bound protocol (`git status --porcelain` is empty; no `+dirty`, not `unknown`), so the replay header pins it. Nothing sets `Build-Commit` automatically on a dirty tree (PR #1600) | `./gradlew :desktop-ui:shadowJar` |
| `kdiscoVersion` | the value in `gradle.properties` at the bound commit | frozen at 0.7.0 today |
| model tag | `thinkingcap-qwen-dispatcher:latest` (R25) | |
| model digest | the `/api/tags` digest of the tag and the digest of its base weights; agent-architect, 2026-12-08: `370bb6a4da10` (tag) and `0ca43d94af99` (base weights) on that day | `curl -s http://localhost:11434/api/tags` |
| Modelfile hash | the hash the run JSON records (the `/api/show` read of `ModelProfileHolder`), taken from the Modelfile text with its `PARAMETER` lines sorted by key (#1835). A run JSON of a jar from before #1835 hashes the raw text. The hash of the authored Modelfile is provenance only | the run JSON |
| profile | the profile id and every value of the shipped `DispatcherModelProfile` (#1587: profile id `thinkingcap-qwen-dispatcher`, resolved at wiring and published as `publishedOrNull<DispatcherModelProfile>()`). For the campaigns of Orders 13 and 14 it is the profile that passed the Order 10 acceptance test (the accepted ThinkingCap profile, R56) | `dispatcher-model-profiles.properties` at the bound commit |
| harness lines | the exact command lines of [section 12](#12-the-harness), with the paths filled in | |
| pacing settings | the settings of the pacing controller of #1440 as the bound jar and profile give them | the profile; the pacing leaf of #1440 |
| Ollama | the Ollama version and its `OLLAMA_*` service settings | `ollama --version`; the service environment |

**One frozen jar, one digest and one profile for the whole campaign.** Every run JSON of the campaign has the same
non-null Modelfile hash, the recorded profile matches the bound one (`profileMatch`), and no profile value is
overridden (`profileOverrides` is empty; the keys of #1587).

The values of the shipped ThinkingCap profile were provisional until the Order 10 acceptance test (ruling F2 of #1587;
the comments of `dispatcher-model-profiles.properties` list what that test measures). Its accepted values (the accepted
`expectedP95CycleLatencySeconds` and `numCtx`, R56; **to be measured**, nothing here fixes them) are the ones each
campaign binds: the binding names them in its comment on #1448. The shipped values today, used below only as the
arithmetic's example, are `expectedP95CycleLatencySeconds` 36, `minimumPacedSpeed` 0.1 and `numCtx` 16384.

## 10. Timetable identity

The timetable is a Kotlin value in the jar, not a file. Its identity is the revision constant
`PrahaPeakTimetable.REVISION` (2 since #1643; one revision covers the rows and the levels), pinned by
`PrahaPeakTimetableDataTest` (whose fingerprint covers the level lists; `PrahaLevel16DataTest` pins the level's rows),
together with the jar's sha256 and `Build-Commit`
([section 9](#9-the-identity-part-bound-per-campaign)). The disturbance parameters are those of
[section 5](#5-the-range-of-the-seed-the-normal-range-r45), read from the bound jar.

## 11. The machine-state preflight

**Before and after each run:**

| Check | Pass | How |
|---|---|---|
| enforced GPU power limit | 90 W or more | `nvidia-smi --query-gpu=enforced.power.limit --format=csv` |
| loaded models | `ollama ps` after a prewarm call shows exactly one model, at 100 % GPU, with the context of the profile's `num_ctx` (16384 in both shipped profiles today) | `ollama ps` |
| Ollama reachable | the API answers | `curl -s http://localhost:11434/api/version` |

**Once per campaign:**

- the Ollama version and its `OLLAMA_*` settings;
- AC power (`/sys/class/power_supply/*/online` of the mains supply is 1);
- no other Gradle build and no other campaign on the machine (`pgrep -fa GradleDaemon`, `pgrep -fa interlockSim.jar`);
- the jar sha256.

If a check fails, the campaign does not start, or the run falls under the rerun rule
([section 7](#7-the-infrastructure-rerun-rule)). The Ollama service settings named in the #1446 results comment are set
before Order 10 starts (owner action of the replan of 2026-12-20). After a manual GUI run no `interlockSim.jar` process
is left.

## 12. The harness

Since #1636 `aiSweep` has a traffic-seed axis. Arbiter ruling of 2026-12-20 (with the qa-engineer's part): the
shakedown run and the campaigns of Orders 13 and 14 run in the `aiSweep` mode of the frozen jar, with the `trafficSeed`
axis, so a run that the timeout kills leaves a `RunEndCause.TIMEOUT_ABORT` record and the grid file is the harness line
of the binding. The grid is written for the campaign, kept out of `docs/`, and its content goes into the binding
(skill `dispatcher-run`). A direct `java -jar ... example ...` line is used only
for a single smoke run: a JVM killed by `timeout` persists nothing, and `replay <run.json>` is impossible for it.

**Seed validation** (control arm, rule-based, no Ollama needed): one control grid on the candidates in the order of
[section 4](#4-the-exit-gate), on the same jar as the campaign:

```jsonc
// control-grid.json
{
  "endTimeSeconds": 5400,
  "repeat": 1,
  "perRunTimeoutSeconds": 1800,
  "axes": {
    "example": ["prahaHlavniNadraziLevel16"],
    "trafficSeed": [0, 1, 2, 3]   // the candidates in order; the list grows to the cap of 20 as needed
  }
}
```

```bash
java -ea -jar interlockSim.jar aiSweep --grid <campaign>/control-grid.json --out <campaign>/control
```

The blind class-A count of [section 4](#4-the-exit-gate) is read from the `WRONG_OUT` lines of the per-run log that
`aiSweep` writes for each run under its output directory (`AiSweepDriver`, `RUN_LOG_DIR`). That the line reaches the log
at the default log level of the jar is **to be confirmed on the first control grid**, before any seed is accepted.

**Campaign (or shakedown) grid**: the LLM example, the profile of the binding, one `trafficSeed` value per accepted
seed (the shakedown: the one named seed, `repeat` 1):

```jsonc
// llm-grid.json
{
  "campaign": true,
  "endTimeSeconds": 5400,
  "repeat": 2,
  "perRunTimeoutSeconds": 108000,
  "axes": {
    "example": ["prahaHlavniNadraziLevel16AI"],
    "profile": ["thinkingcap-qwen-dispatcher"],
    "trafficSeed": [<seed>, ...]
  }
}
```

```bash
java -ea -jar interlockSim.jar aiSweep --grid <campaign>/llm-grid.json --out <campaign>/llm
```

`"campaign": true` refuses a profile override before the first run (`profileOverrides` stays empty), except the
prompt variant of the default profile (R47). The sweep is resumable. A supervisor script, written before the run, samples the run log at least every 10 min of wall time (wall
time, last simulated time).

- **End time:** 5400 simulated seconds, the horizon of the bar ([section 3](#3-the-levels)).
- **Order of runs:** seed by seed in the accepted order, run 1 then run 2 of each seed.
- **Repeat:** 2 per seed (the shakedown run: 1).
- **Tool surface, prompt variant and every other dispatcher value:** from the bound profile. No override of a profile
  key is passed.
- **Pacing settings:** from the bound jar and profile (identity part).

**How the pacing sets the wall time.** The pacing is interlockSim's own code: `PacingSimulationController` calls
`RateThrottle`, and `ThrottlingSimulationController` sleeps (simulated delta divided by the rate) for each event. No
kDisco throttle baseline is used (`PacingOneThrottleArchitectureTest` pins that), and a headless run cannot pause.
`DispatcherPacing` sets the rate to (K - 0.5) x Δ / p95 with K = `LowLevelDrain.STALENESS_BOUND_STEPS` (2) and
Δ = `ReplayHeader.CONTROL_STEP_SIM_SECONDS` (2.0 s), that is 3 / p95 simulated seconds per wall second. The result is
clamped from below to the profile's `minimumPacedSpeed` (`DispatcherModelProfile.DEFAULT_MINIMUM_PACED_SPEED`, which is
`SimulationPacing.MIN_SPEED`, 0.1) and from above to the user's speed (2.0 in a headless LLM run,
`PlannerCapabilities.AGENT_MAX_SPEED_MULTIPLIER`). The rate is recomputed at most once per control step, from the
rolling p95 of the last `CycleLatencyWindow.WINDOW_SIZE` (20) model-call cycles; empty slots hold the profile's
expected p95. The formula holds the staleness bound only down to a p95 of 30 s (3 / 30 = 0.1).

With the shipped ThinkingCap value `expectedP95CycleLatencySeconds` 36: 3 / 36 = 0.083, below the minimum, so the run
sits at 0.1. The own-code pacing has no baseline and no catch-up: the run's own computation and every sleep overshoot
add wall time, so **the real rate can only be at or below the applied rate. The rate is measured by the shakedown run,
not derived from 3 / p95**; the figures below are lower bounds of the wall time at the shipped values, while the applied
rate stays at the 0.1 minimum (a faster measured p95 raises the applied rate under its own rule and shortens the run). At the minimum
rate the staleness bound of 2 control steps (4 simulated seconds) is 40 s of wall time, so slow cycles can be refused as
stale; the shakedown run reads the stale counters for that ([section 14](#14-non-campaign-runs)).

- **`perRunTimeoutSeconds`** (a rule): twice the larger of (a) and (b), rounded up to a whole multiple of 1800 s:
  - (a) the end time divided by the lowest simulated-seconds-per-wall-second rate the bound pacing settings allow;
  - (b) the cycle count of one run times the bound profile's expected p95 cycle latency. Under pacing the dispatcher can
    start a cycle at every control step, so a run of 5400 s has up to 2700 cycles (5400 / 2.0), not the 153 that the
    #992 census gave for the clock-paused regime (11-17 cycles per 600 simulated seconds), a regime that does not exist
    since #1618. The cycle count of (b) is computed from the **measured** cycle count of the shakedown run.

  With the shipped values (a) is 5400 / 0.1 = 54 000 s, and twice that is **108 000 s** (30 h), a whole multiple of
  1800 s. That holds as long as (b) is not larger than 54 000 s (at most 1500 cycles at a p95 of 36 s); the accepted
  values and the measured cycle count replace the shipped ones in the binding, which records the computed value. The
  shakedown runs 108 000 s as prescribed - its own (b) is not measured yet; the measured cycle count feeds the
  campaigns' bindings.

  A run that the timeout kills leaves a `TIMEOUT_ABORT` record in the `aiSweep` output, a failed run of the pass rule,
  never infrastructure. A killed direct `java -jar` line leaves none; the report then writes it from the supervisor's
  log with its seed and run number.

**Wall time** (arithmetic at the minimum rate 0.1; a lower bound, not a measurement; the shakedown run measures the
real rate and the owner decides at gate G1 if the campaign fits, R67):

| What | Simulated | Wall time at 0.1 |
|---|---|---|
| one run, 5400 s | 5400 s | 54 000 s, about 15 h |
| the #1447 LLM arm, 6 runs | 6 x 5400 s | about 90 h (4 days) |
| the exit campaign, 20 runs | 20 x 5400 s | about 300 h (12.5 days); with up to 3 reruns (23 runs) about 345 h |

The seed validation adds about 3 s per control run (#1643: 2.4-3.9 s).

**What is recorded per run** (as #1448 lists it): jar sha256, `kdiscoVersion`, model tag and digest, the profile with
its Modelfile hash, Ollama version, `num_ctx`, the timetable revision constant with the jar's `Build-Commit` and the
disturbance parameters, the seed, the run-JSON root, the CLI line, the enforced GPU power limit, `ollama ps` before and
after each run, and each run's command stream (#1482), so a failed run can be replayed (`replay <run.json>`).

`prompt_eval_count` comes from the run JSON, never from a proxy: `ollamaReplyStats.promptEvalCount` (with
`contextShiftCalls` and `maxPromptPlusEvalCount`), added by #1637.

The same leaf records the prompt parts it cut per cycle (`promptPartCuts`, by part). A run with a `TRAINS` cut hid
trains from the model in at least one cycle: it is reported apart, beside the verdict.

No measurement layer stands between the dispatcher and Ollama ([SP10-praha-llm-dispatcher.md](https://github.com/bedaHovorka/interlockSim/blob/4b2dcd625c06cce8a284ab3f5bda3bdf3d6417eb/docs/goal9b-demands/SP10-praha-llm-dispatcher.md),
"Rule for later campaigns").

---

# Part C: reading a result

## 13. What a clean run proves, and what it does not

**A clean run proves:**

- every dispatching command was the LLM's;
- no safety-net automatic acted;
- at least the bar's count of trains (8 of 16) left by their timetabled InOut; wrong exits among the rest are reported
  figures, never gated ([section 6](#6-reported-figures-never-a-pass-rule)).

Cleanliness alone proves nothing about exit correctness beyond the bar's count, and nothing about throughput.

**A clean run does not prove:**

- **punctuality:** the gate has no delay figure ([section 6](#6-reported-figures-never-a-pass-rule) reports them);
- **safe movement where the model is thinner than a real interlocking:** no flank protection (`docs/INTERLOCKING_SCOPE_LIMITATIONS.md`
  §B2), no overlap (§B3), no approach-locking timer (§B1), no diamond crossing (§B6; none on the Station variant,
  pinned by #1592);
- **the capacity of the real station:** the model has 9 of 22 tracks; the exit level has 16 of the 24 peak trains (R12);
  turnarounds run as through trains (#1495; 14 of 24 = 58 % of the peak, 6 of 16 = 38 % of the 16-train level); one
  train length; an empty station at 07:00; no line occupancy behind an InOut.

## 14. Non-campaign runs

Runs of a live model on a #1489 example that are not campaign runs. They are never pooled. Appending a row is not an
amendment ([section 2](#2-the-freeze-rule)).

| Date | Example | Model | Why | What was read |
|---|---|---|---|---|
| 2026-12-25 | `prahaHlavniNadraziLevel16AI`, 5400 s, traffic seed 100 | `thinkingcap-qwen-dispatcher:latest`, provisional profile | the R57 shakedown (R105, R106) | interface facts only (below); result comment on #1448 |

The single shakedown run of R57 ran on 2026-12-25, with no rerun (a rerun under
[section 7](#7-the-infrastructure-rerun-rule) is a second row; both stay listed). The row names the traffic seed after
the run, as #1738 asks. The words "names no seed" in [section 2](#2-the-freeze-rule), item 7, and "not named here" in
step 3 below are about the text before the run. The run follows this sequence:

1. **The accepted profile.** The Order 10 acceptance test has passed, and the ThinkingCap values are no longer
   provisional. (Waived for this run by the note of 2026-12-25 in [section 2](#2-the-freeze-rule), item 7: the run uses
   the provisional profile, and step 2 is done with it.)
2. **The model-free peak check** (`PromptPeakCheck`, left open by PR #1681): the cycle messages rendered from the
   control runs of #1591 (peak) and of the 16-train level, on the V2 surface with the accepted profile. Its result
   (system, tools, largest message, output reserve, `num_ctx`, fits or not) goes into the result comment. A message
   that does not fit stops the sequence and goes to gate G1. This step is done before the run, and before this
   amendment merges: it precedes the docs PR in the binding sequence of #1738. This document records no result.
3. **The seed.** The first seed from 100 upward on which the control arm (`prahaHlavniNadraziLevel16`, 5400 s) ends
   `NATURAL_COMPLETION` (ruling of the arbiter, 2026-12-20). It is named in the PR before the run; it is not named here.
4. **The run:** one run, manual, never in CI, on the jar of [section 9](#9-the-identity-part-bound-per-campaign) built
   from a clean checkout of the tip that holds this amended protocol, with the grid of
   [section 12](#12-the-harness) (`perRunTimeoutSeconds` 108 000 s with the shipped values).
   The run of 2026-12-25 uses the jar of commit `c32955685`: it holds the protocol as amended on 2026-12-21, before the
   note of 2026-12-25.

**Read and reported** (interface facts only; a script prints only these keys): `wallSeconds` and the **measured rate**
(end time divided by `wallSeconds`, and the rate of each sampled stretch), the applied-rate distribution
(`pacingRateDistribution`, the recomputations summed per two-decimal rate; no timestamps), `secondsAtMinimumSpeed`,
every stretch in which simulated time did not move; the cycle
latency `latencyP50Ms`, `latencyP95Ms`, `latencyMaxMs` and the number of cycles; `ollamaReplyStats.promptEvalCount`
p50, p95 and max against `num_ctx`, `contextShiftCalls`, `maxPromptPlusEvalCount`; the cut flags (`promptPartCuts`, by
part); the end cause (`endCause` with `railwayOutcome.endClassification`). Also read, as queue facts and not railway
outcomes: `cyclesStale`, `staleRefusals`, `drainLagDnDistribution`, and the stale share (`cyclesStale` against the
cycles of the run). A stale share above 5 % is the trigger of the parked leaf #1739 at gate G1.

For the numbers table that the replan of Orders 15+ needs, the script also prints these interface facts: the drain lag
to the observation (`drainLagDoDistribution`), the silent cycles by cause (`silentCyclesByCause`), the timed-out cycles
(`cyclesTimedOut`), the cycles that failed after a command by cause (`cyclesFailedAfterEmissionByCause`), the cycles
with a cut reply (`generationCutCycles`), the reply and token counts of `ollamaReplyStats`, the calls per cycle
(derived: `ollamaReplyStats.replies` divided by `totalTicks`), and the `SetRoute` commands that repeat a command of the
cycle before (#1833; derived: counted from `commandStream`). From the cycle capture a script reports counts only, for
example the lost tool calls (R108).

**Not read and not reported:** the exits, the waits, the clean verdict, the exit bar, the delay figures.

The result comment on #1448 gives the measured rate beside the applied rates and says if they differ by more than 5 %.
The run of 2026-12-25 alone brings no G1 decision and no sign-off (R105): the owner decides at gate G1 (R67) at a later
time, and then both reviewers sign off ([section 2](#2-the-freeze-rule)).

## Sources

- #1448 (exit gate, rerun rule, recorded items, freeze rule); #1447 (seed ruling of 2026-11-26; result comments of
  2026-12-12); #1593.
- Replan of 2026-12-08 on #1434: owner rulings R6, R12, R13, R25, R40, R45, R46, R50, R51; the role ruling on the
  campaign protocol; machine state.
- Replan of 2026-12-20 on #1434: owner rulings R55-R57 and R65-R69, the arbiter rulings of 2026-12-20 (pass rule and
  void bound of the 6-run arm, the shakedown seed rule, the `aiSweep` harness, the stale counters); #1738.
- Note of 2026-12-25 on #1434: owner rulings R104-R111; #1738.
- Measurements: #1591 (peak control arm, 31 runs), the #1655 re-measure, #1643 (16-train level, 31 runs); the #992
  census comment of 2026-11-27.
- #1587 (PR #1662): `DispatcherModelProfile`, `dispatcher-model-profiles.properties`, the Order 10 measurement list in
  the comments of that properties file.
- `docs/PRAHA_PEAK_TIMETABLE.md` (sections 4 and 6), [SP10-praha-llm-dispatcher.md](https://github.com/bedaHovorka/interlockSim/blob/4b2dcd625c06cce8a284ab3f5bda3bdf3d6417eb/docs/goal9b-demands/SP10-praha-llm-dispatcher.md),
  `docs/INTERLOCKING_SCOPE_LIMITATIONS.md`, `docs/GOAL_9B_COMMAND_MODEL_ADR.md`.
- Symbols: `DispatcherPacing`, `PacingSimulationController`, `ThrottlingSimulationController`, `RateThrottle`,
  `CycleLatencyWindow`, `LowLevelDrain.STALENESS_BOUND_STEPS`, `ReplayHeader.CONTROL_STEP_SIM_SECONDS`,
  `DispatcherModelProfile.DEFAULT_MINIMUM_PACED_SPEED`, `PlannerCapabilities.AGENT_MAX_SPEED_MULTIPLIER`,
  `PromptPeakCheck`, `ExitPassBars`, `ExitBarSource`, `RunReportAggregator.runPassed`, `CleanRunRule`, `ArrivalDisturbance`,
  `PlannedEntries`, `PrahaPeakTimetable`, `DispatcherRunSnapshot`.
