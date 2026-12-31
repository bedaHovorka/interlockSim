# Manual QA script — SEMI_AUTO approval as a non-modal row (Issue #1619)

Goal 9B SP6.5; ADR part 1 §4 (`docs/GOAL_9B_COMMAND_MODEL_ADR.md`). The row replaces the modal
`SemiAutoApprovalDialog`: a decision waits translated in `SemiAutoRowHolder`, the operator approves or rejects it
in the dispatcher dock (`SemiAutoRowsPanel`), and it commits at the first drain after approval with author
`OPERATOR`, or is refused `STALE_SNAPSHOT` once D − N > K = 2 control steps. K counts control steps, so a pause
freezes a row's age.

## Setup

- Model: `qwen2.5:7b-instruct` (R35). Example: `exampleGui shuntingLoopAI`.
- Jar: `./gradlew :desktop-ui:shadowJar`, then
  `java -ea -Dinterlocksim.gui.startPaused=true -Dinterlocksim.dispatcher.runsRoot=build/qa-1619 -jar desktop-ui/build/libs/interlockSim.jar exampleGui shuntingLoopAI 600`.
  `-Dinterlocksim.gui.startPaused=true` (Issue #1729) begins the run paused: the toolbar reads "Status: Paused" and
  nothing is simulated until Resume (`Space`) or a step. Without it the run starts at once in AUTO.
- Driver: xdotool, one screenshot per step.
- Record: the commit (`git rev-parse HEAD`), the jar's sha256 (`sha256sum desktop-ui/build/libs/interlockSim.jar`)
  and the run JSON of each run.

## Preflight (the machine-state checks of the replan)

1. Ollama answers and the model is pulled: `ollama ps` shows the model on the GPU (PROCESSOR is not CPU).
2. GPU power cap: `nvidia-smi --query-gpu=enforced.power.limit --format=csv` reads at least 95 W.
3. No other `interlockSim.jar` runs: `pgrep -f interlockSim.jar` prints nothing.
4. The GUI window has the focus. No drop-down terminal (Guake or similar) may take it: close or hide it first
   (check that none runs: `pgrep -fl guake` prints nothing).
5. The screensaver is inactive: `mate-screensaver-command -q` prints "The screensaver is inactive" (it would take
   the focus and the clicks of the driver; Issue #1729 F2).
6. With the run started paused (the `-Dinterlocksim.gui.startPaused=true` flag above), set the mode to `SEMI_AUTO` in
   the dispatcher dock while the toolbar reads "Paused", check that the combo box still reads `SEMI_AUTO`, then
   Resume. Check that the mode set during the pause stays after the Resume. The Order 8 symptom (the first setting read
   `AUTO` again after Resume) was not reproduced offline and is still open (Issue #1729 F1). Starting paused probably
   avoids it, because the dock is bound before the operator can act. That is a hypothesis, not a proof: report what you see.
7. The row header reads "Pause to judge a row".

## Steps and pass bar (each read from the run JSON)

| # | Speed | Action | Pass bar |
|---|---|---|---|
| 1 | 1x | Approve a row within 1 s wall time of its appearance | `operatorApproved` == 1 and `operatorApprovedStale` == 0; the row shows "committed" (F6 counts; the author totals are never used) |
| 2 | 1x | Approve a row without a pause, after reading it | Record whether it commits or is refused `STALE_SNAPSHOT` (no bar) |
| 3 | 50x preset | Approve with no pause | Expected: refused `STALE_SNAPSHOT`, author `OPERATOR` (`operatorApproved` == 1 and `operatorApprovedStale` == 1; one Warnings entry "SEMI_AUTO row stale, replanned"). Record what happened: the wall window is 0.04–0.08 s |
| 4 | 50x preset | Pause (`Space`), approve, resume | `operatorApproved` == 1 and `operatorApprovedStale` == 0; the row shows "committed" |
| 5 | any | Reject a row | `operatorRejected` == 1, the four row counts stay 0: a reject publishes no denial (the routed row unit test pins it) and the row panel shows "rejected". Judged from the run JSON like every step |

Known limits of this script (Issue #1729): the run JSON is written once, at the Stop, so every step is judged from
its own run's JSON. Since schema 55 (F6) the OPERATOR rows are split: `operatorApproved` (rows the operator approved
that a drain took), `operatorExpired` (rows taken past K without an approval, which go stale as author `OPERATOR`),
`operatorApprovedStale` and `operatorExpiredStale` (their `STALE_SNAPSHOT` refusals) and `operatorRejected`. Judge
steps 1 to 5 by these split counts, not by the author totals, which also hold the expired rows; the step window holds
only when no other rejection or expiry happened in the run. During the run the dashboard cannot help: it has no
`operatorRejected` counter and fills its refusal figures only at STOPPED (`MetricsDashboardPanel.showRunEnd`), so a
step is judged from the run JSON after the Stop. An approved row the run carried nowhere (the run ended or settled
NOT_CARRIED) still shows in `operatorApproved` without a commit or a refusal. At 1x
a row goes stale after K = 2 control steps, which is about 2 s of wall time, so do step 2 with the speed slider at
0.5x or less (F7). A Stop took about 10 s in the Order 8 check (F8); since Issue #1954 that slow stop is
fixed. Wait for the toolbar to read "Stopped" before the next step.

Also check in every step: no modal dialog opens, and a new row never takes the keyboard focus (the focused control
before the row appears keeps it). Approve, Reject and Clear can be reached with `Tab` and pressed with `Space`.

## Rerun rule

- A step whose click missed its window only because of tool latency may be repeated twice.
- A third miss is a defect. So is a step-1 approval within 1 s that is refused.
- Runs (R50): a run is rerun only for an infrastructure failure, that is:
  - a failed machine-state check;
  - a transport or HTTP failure before any model output;
  - a crash of the harness.
- A model answer, empty or wrong, is never a reason to rerun. A set that needs more than 2 reruns is void.

## After the run

- `pgrep -f interlockSim.jar` prints nothing. If it prints a pid, `kill` that pid.
- The PR records the result per step, the screenshots, the run JSON, the commit and the jar's sha256.
- A later push to a row at or below the tested tip voids the record, unless that push changes only tests or docs.

## Result

_Not run yet: the main session runs it on the GUI (live Ollama)._
