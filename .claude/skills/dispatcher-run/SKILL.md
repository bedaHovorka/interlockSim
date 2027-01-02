---
name: dispatcher-run
description: Use when you start, resume, watch or read a live LLM run of the interlockSim dispatcher - an aiSweep grid, the modelAcceptance test, a smoke run or a cycle capture - when a dispatcher run is suddenly slow or fails, or when you write down the numbers of a run
---

# Dispatcher run

## Why

A live run blocks the GPU for minutes to days, and a run on a bad machine looks like a weak model. In 2026 a
35 W power cap and an Ollama on the CPU were both first read as a regression in the code. Other runs lose
their value because the jar, the model or the folder changed on the way. This skill holds the order of the steps.

It is for runs that exist. How to design a prompt, choose an option, set a bar or estimate a campaign is in
`agent-design`; the loop that fixes a bug with an LLM part is in `llm-bugfix`. Axes, grid examples and run-file keys are in [grid-reference.md](grid-reference.md).

## Steps

1. **May this run start?**
   - **A smoke run of up to 15 minutes needs no plan.** Bound it: one cell, `--repeat 1 --timeout 900`, or a direct
     `example` line inside `timeout 900`. Record each smoke run (date, question, wall time) in a comment on the
     issue that its spike round or plan names, and in the session ledger otherwise. The 15 minutes are live model
     time for one question in total, across sessions and reruns; the next live run for that question needs an
     approved plan that names its hours.
   - **Every other live run needs an approved plan that names it with its hours.** A spike of `agent-design` is
     named by the plan of its round 1. Without a plan, stop and ask the owner. A resumed run stays inside the hours
     of its plan. A run without a model needs no plan.
   - **No live model on a #1489 example, not even as a smoke run:** `prahaHlavniNadraziPeakAI`,
     `prahaHlavniNadraziLevel16AI`, `prahaHlavniNadraziLevel16LateBunchedAI`. This holds until the campaign
     protocol is signed (`docs/GOAL_9B_PRAHA_CAMPAIGN_PROTOCOL.md` section 2, `docs/GOAL_9C_DEMANDS.md`). No tool
     stops you: the dry run accepts them. `prahaHlavniNadraziAI` is allowed. The one exception is the shakedown run
     of `prahaHlavniNadraziLevel16AI` that protocol section 2 item 7 sanctions (R57, amended by R104-R110): it
     still needs an approved plan that names it.
   - **Calculate before you start:** hours = runs x `endTimeSeconds` / rate / 3600. The rate is simulated seconds
     per wall second, measured on this model and example. Without one, take the profile's `minimumPacedSpeed` (0.1 in
     both shipped profiles) and say that it is the slow end. Name the worst case too: runs x timeout.
   - **`perRunTimeoutSeconds`** = 2 x the larger of (`endTimeSeconds` / `minimumPacedSpeed`) and (cycles x
     expected p95 latency), rounded up to a multiple of 1800. Take cycles and p95 from a measured run; without one,
     use `endTimeSeconds` / 2 and the profile's p95. `qwen25-7b-instruct` has no p95: take it from a smoke run.
     ThinkingCap for 600 s: 12600 with measured values (Order 13: 0.4 cycles per simulated second; p95 up to
     24.6 s). It took 34 to 56 minutes for 600 s (2051 to 3376 s: the 8 recorded wired runs of Orders 12 and
     14), so the 900 s of the example grid stop every run of it. A measured value replaces the formula term it
     covers: a measured rate replaces `minimumPacedSpeed`, a measured p95 replaces the profile p95, a measured
     cycle count replaces the `endTimeSeconds`/2 fallback, each for this model, example and end time; the 2 x
     measured-wall clause below is an outside-a-campaign allowance only. Outside a campaign, a shorter timeout is
     allowed if it is at least 2 x the longest measured wall time of this model, example and end time
     (`qwen2.5` on vyhybna: about 320 s; unchecked: no run record found in the tree as of 2026-12-28, so 900 s).

2. **Prepare the jar and the folder.** First run the process check of step 3 (`pgrep`): nothing runs, before a
   build too. Then build in a run worktree with a clean tree, and copy the jar out of
   `build/`: each run of a sweep starts from this file, so a rebuild changes a running sweep. Use one Bash call,
   because variables do not survive to the next one.

   ```bash
   T=<run worktree>; W=~/.cache/<session-topic>/run; export JAVA_HOME=/usr/lib/jvm/java-25-openjdk
   cd $T && [ -z "$(git status --porcelain)" ] || exit 1
   set -a; source <main checkout>/.env; set +a
   [ ! -e $W/interlockSim.jar ] || exit 1     # one folder per jar
   ./gradlew :desktop-ui:shadowJar && mkdir -p $W && cp desktop-ui/build/libs/interlockSim.jar $W/ || exit 1
   unzip -p $W/interlockSim.jar META-INF/MANIFEST.MF | grep Build-Commit   # the sha, without +dirty
   sha256sum $W/interlockSim.jar
   $JAVA_HOME/bin/java -ea -jar $W/interlockSim.jar aiSweep --grid $W/grid.json --dry-run
   ```

   The dry run needs no Ollama. Read the number of runs and each run id: `h-3` in an id means that the grid forgot
   `historyN` (the shipped value is 0). For a new set of runs, the `--out` folder must not
   exist yet; only the control arm of the same set, with the same jar and end time, goes into the same folder.

3. **Check the machine, in this order.** The run-start check (`LlmRunPreflight`) reads only if Ollama answers and
   if the model is pulled and has the needed capabilities. It does not see a slow machine. `modelAcceptance`
   checks GPU share and power itself; `aiSweep` does not.

   ```bash
   pgrep -af 'interlockSim[.]jar|gradle-wrapper[.]jar|docker[ -].*build'     # nothing
   curl -s http://localhost:11434/api/generate \
     -d '{"model":"<tag>","prompt":"","keep_alive":"60m","options":{"num_ctx":<numCtx of the profile>}}'
   ollama ps                                              # one model, 100% GPU, CONTEXT = that num_ctx
   journalctl -u ollama -b | grep "inference compute"     # only if ollama ps shows CPU: is there a library=CUDA line?
   nvidia-smi --query-gpu=enforced.power.limit --format=csv,noheader    # 95 W or more
   ```

   - `numCtx` is 16384 in both shipped profiles (`dispatcher-model-profiles.properties`).
   - Read `enforced.power.limit`. On this machine `power.limit` prints `[N/A]` and hides a cap.
   - 95 W is the value in the code (`AcceptanceRules`). 90 W is enough only for a campaign under the Praha
     protocol (section 11).
   - A second model in `ollama ps`: `ollama stop <tag>`, if no other session uses it.
   - Repairs are the owner's. CPU only: `sudo systemctl restart ollama`, after the nvidia module is loaded. Power
     cap: the rated AC adapter, or `sudo systemctl restart nvidia-powerd`. Do not start until the check passes.

4. **Start it** in the background with the output in a file beside `$W/out`. Set `W` and `JAVA_HOME` again, and
   call `$JAVA_HOME/bin/java`. For a run of hours, put `systemd-inhibit --what=sleep:idle:handle-lid-switch` in
   front. Orders 12 to 14 did this.
   - **Sweep:** `$JAVA_HOME/bin/java -ea -jar $W/interlockSim.jar aiSweep --grid $W/grid.json --out $W/out`. Always
     give `--out`: the default is a folder below `build/`. Exit code 2: wrong option or refused grid. 5: the Ollama
     check failed and no run started. 0: the sweep ended, and runs in it can still have failed.
   - **Smoke run:** the same with `--repeat 1 --timeout 900`, a one-cell grid with `"endTimeSeconds": 60`, and its own
     `--out`. It shows that the run starts and the model answers. It says nothing about quality. After the last
     smoke run, `ollama stop <tag>`, unless a longer run follows right away: the prewarm's `keep_alive` of 60 m
     holds the model in GPU memory for about an hour and spoils the next step-3 check.
   - **Acceptance test**, in the run worktree, with `.env` and `JAVA_HOME` as in step 2 and absolute paths:
     `./gradlew :dispatcher-agent:modelAcceptance -PacceptanceRun=<run.json> -PacceptanceOut=<folder>`. It builds and
     uses the jar in `build/`, so leave that worktree alone until the end. It refuses the V1 tools: `qwen2.5` needs
     the override `promptVariant` `V2`. `BUILD SUCCESSFUL` is not a pass: read `passLines` in
     `<folder>/<profile>/result.json`.
   - Each run of a sweep is a child JVM. It gets neither your `-D` flags nor your `-ea`, only what the grid names and
     the environment.

5. **While it runs, the GPU belongs to it.** No gate, no other Gradle build, no other Ollama use, so no `gemma4`
   question either. With a broker, ask it for the machine slot before the run starts: it sends QUIET-START to every
   session on that machine, tells the owner, and answers with its GO; start on that GO, and send your RESULT at the
   end. A GO is a machine slot, not the approval of step 1. Without a broker, tell the other sessions (`ListAgents`)
   as before. `ollama ps` and `nvidia-smi` are fine. The output is in
   `<out>/logs/<run id>.log`. For a run longer than a smoke run, log the machine every 20 s to a file outside
   `--out`: time, `enforced.power.limit`, `ollama ps`, the HTTP code of `/api/version`, running Gradle and Docker
   builds. After the run, do the checks of step 3 again, and read the builds in the run's time window from
   `~/.gradle/daemon/*/daemon-*.out.log` (`Received command: Build`, `Finishing executing command: Build`): a build
   can be shorter than the log interval (8 s in #1804). That log does not show Docker builds: read them from
   `journalctl` (`buildkit`). A bad line is: a Gradle or Docker build of any session, the HTTP code of
   `/api/version` not 200, `ollama ps` not exactly one model at 100 % GPU with the profile's `num_ctx`, or
   `enforced.power.limit` `[N/A]`, below 85 W once, or below 95 W in two samples in a row or in more than 10 % of the
   samples of the run (a campaign under the Praha protocol keeps its own limit: below 90 W, section 11). A run with a
   bad line in its time window has an infrastructure signal (step 6): its numbers are not valid. Decide this from the
   logs before you read the result of the run. Without a log, a failed check afterwards makes every run since the last
   good check invalid.

6. **Resume with the same command and the same jar.** Do not do step 2 again: compare the `sha256sum` with your notes.
   - `aiSweep` skips a run when its id is on a JSON file anywhere below `--out`. The id holds the axis values and
     the repeat number only. **A new jar, commit, model build, profile value, end time or timeout needs a new
     `--out` folder**, or old and new runs mix in one report.
   - A run that ended as `TIMEOUT_ABORT` or `CRASH` is on disk too, so it is not run again. Run one again only for
     a recorded infrastructure signal: Ollama not reachable, no answer in time at the start check (a `CRASH` whose run
     log says `LLM preflight failed` and `did not answer in time`), a bad power line as in step 5, not 100% GPU, a
     Gradle or Docker build in the run's time window, a truncated generation in the Ollama server log. A run timeout
     (`TIMEOUT_ABORT`) alone is a failed run. Only before such a rerun, move the JSON and the log of the replaced run
     to a folder outside `--out`, keep them, and report the rerun. Use the same jar. The set is void above 1 rerun
     (3 or 6 runs), 2 (10 runs) or 3 (20 runs), unless the plan is stricter.
   - A run that you or a reboot stopped leaves no JSON, and resume starts it again: move its log away first and report
     it as a rerun. Never stop a run because its result looks bad.
   - `modelAcceptance` refuses to resume with another run file, commit, jar, profile or model. It does the
     infrastructure reruns itself, at most 2 per set; then the set is `VOID`. A wired set of 3 runs with 2 reruns is
     void too (protocol section 7), but the code does not say so: count its reruns yourself.

7. **Read the result, railway first.** `<out>/report.md` has one row per cell; the run JSON is in `<out>/<arm>/`.
   - **`llmSuccessRate` is a share of cycles, not a railway result.** It was 84.6 % on a railway where no train
     arrived (#927). Each single LLM run passes only with natural completion, a clean record (`CleanRunRule`:
     only the LLM acted), `actionableTickRate` of 0.8 or more, and enough exits. A median of a cell proves no run.
   - **Exits:** `trainsExited` minus `wrongExits` must reach the bar of the example (`ExitPassBars`; an LLM example
     uses the bar of its rule-based twin: vyhybna 6, Červený Újezd 10, Praha 4). A bar is valid only at its
     horizon: 600 s, or 5400 s for `prahaHlavniNadraziLevel16`. The code does not check the horizon. Praha peak and
     the late-and-bunched level have no bar: the report says `exit bar not measured`, and the exits then fail no
     run.
   - **Gate:** at least 10 runs, 8 of them passed, and no unclean run among those that completed. A timeout counts
     as one of the 10 and as failed. One run is no gate. This is the gate of the report. A pass rule in the plan or
     protocol goes first: in an exit campaign every run must be clean (R6), and its cells of 2 runs always show
     `FAIL` here.
   - **A slow run:** `latencyP50Ms`, `railwayOutcome.wallSeconds`, `pacingRateDistribution`, `secondsAtMinimumSpeed`.

8. **A bad result: look at the machine, then the interface, then the model.** First step 3 again: with the power cap
   `latencyP50Ms` went from 264 to 2507 on the same profile. Then the request and the lost calls, with a capture run
   (below). Only then the model. The reasons are in `agent-design`, "Rules that past misses taught".

9. **Write the numbers down** in a comment on the run issue of the order, with the run hours. From there
   they go into `docs/ESTIMATE_ACTUALS.md` as step 9 of `agent-design` says. Above the table: commit, jar sha256, model tag and digest (`ollama list`), profile and
   overrides, `num_ctx`, `historyN`, Koog and Ollama version, the grid, the checks before and after, each rerun, the
   path of the raw folder. `profileMatch` proves no model identity, because no shipped profile pins a hash.

   | Run id | End cause | Own exits / bar | Failed terms | Actionable rate | p50 / p95 ms | Wall s | Sim s per wall s |
   |---|---|---|---|---|---|---|---|

   Grids are not committed. **A number expires:** measure again after a change of the model, Koog, the hardware
   state or the behaviour of the code.

## Capture what the model read and said

Only for a diagnostic run, never in a measured one. One exception: a comparison under the skill `llm-bugfix` whose marks are
read from the capture has it on in every arm, the baseline and the retest included. Set `W` and `JAVA_HOME` again, and source `.env` for Gradle.
The flag `-Dinterlocksim.dispatcher.promptCaptureDir=<dir>` writes one folder per run: `system.txt` and, per cycle,
message, reply and tool results. A sweep needs it through the environment:
`JAVA_TOOL_OPTIONS="-Dinterlocksim.dispatcher.promptCaptureDir=<dir>" java -ea -jar ...`.

This records the input of `JsonPlanSeedReproducibilityOllamaTest` (3 messages of one JSON-plan run):

```bash
timeout 900 $JAVA_HOME/bin/java -ea -Dinterlocksim.dispatcher.promptCaptureDir=$W/capture \
  -Dinterlocksim.dispatcher.runsRoot=$W/capture-runs \
  -Dinterlocksim.dispatcher.toolMode=JSON_PLAN -Dinterlocksim.dispatcher.promptVariant=V2 \
  -Dinterlocksim.dispatcher.samplingSeed=42 -Dinterlocksim.dispatcher.model=qwen2.5:7b-instruct \
  -jar $W/interlockSim.jar example cervenyUjezdAI 333
INTERLOCKSIM_JSONPLAN_MESSAGES=$W/capture/run-<...> ./gradlew :dispatcher-agent:integrationTest \
  --tests '*JsonPlanSeedReproducibilityOllamaTest*' --rerun
```

The variable names one run folder, not the capture folder. A run that `timeout` stops leaves no run JSON. Run the
test in the run worktree: a filtered test run can make the next gate in the same tree skip tests.

## Keep this skill current

The evidence: a power cap (seen 2026-10-24, 2026-11-03 and 2026-12-22), Ollama on the CPU (seen 2026-11-08), the
success rate (#926, #927), a change built on an expired number (#931), run times and timeouts (Order 12 and 14 on
#1445, Order 13 on #1448). When a run is lost in a way that no step covers, add the step with the issue number.
When the code starts to check a step, cut the text here to one line. When the Praha protocol is signed, change step
1. The agent-architect proposes changes, the traffic-simulation-expert approves them, and they go through a pull
request.

## Red flags

| Thought | What is true |
|---|---|
| "The dry run is fine, so I may start" | It checks the grid, not the permission. Go back to step 1. |
| "I only resume, the new jar is almost the same" | The run id knows no jar. Use a new `--out` folder. |
| "The run timed out, I delete it and try again" | It is a failed run. Without a machine signal it stays. |
| "95 % success, the dispatcher works" | That is a share of cycles. Read the exits. |
| "The model got worse since yesterday" | Read the GPU share and the power limit first. |
| "One quick question to `gemma4` does no harm" | It loads a second model beside a measured run. |
| "We know the rate from the last order" | It belongs to that jar, model and hardware state. |
