# Manual QA script — SEMI_AUTO approval as a non-modal row (Issue #1619)

Goal 9B SP6.5; ADR part 1 §4 (`docs/GOAL_9B_COMMAND_MODEL_ADR.md`). The row replaces the modal
`SemiAutoApprovalDialog`: a decision waits translated in `SemiAutoRowHolder`, the operator approves or rejects it
in the dispatcher dock (`SemiAutoRowsPanel`), and it commits at the first drain after approval with author
`OPERATOR`, or is refused `STALE_SNAPSHOT` once D − N > K = 2 control steps. K counts control steps, so a pause
freezes a row's age.

## Setup

- Model: `qwen2.5:7b-instruct` (R35). Example: `exampleGui shuntingLoopAI`.
- Jar: `./gradlew :desktop-ui:shadowJar`, then
  `java -ea -Dinterlocksim.dispatcher.runsRoot=build/qa-1619 -jar desktop-ui/build/libs/interlockSim.jar exampleGui shuntingLoopAI 600`.
- Driver: xdotool, one screenshot per step.
- Record: the commit (`git rev-parse HEAD`), the jar's sha256 (`sha256sum desktop-ui/build/libs/interlockSim.jar`)
  and the run JSON of each run.

## Preflight (the machine-state checks of the replan)

1. Ollama answers and the model is pulled: `ollama ps` shows the model on the GPU (PROCESSOR is not CPU).
2. GPU power cap: `nvidia-smi --query-gpu=enforced.power.limit --format=csv` reads at least 95 W.
3. No other `interlockSim.jar` runs: `pgrep -f interlockSim.jar` prints nothing.
4. The GUI window has the focus. No drop-down terminal (Guake or similar) may take it: close or hide it first.
5. In the dispatcher dock, set the mode to `SEMI_AUTO` **before** Start.
6. The row header reads "Pause to judge a row".

## Steps and pass bar (each read from the run JSON)

| # | Speed | Action | Pass bar |
|---|---|---|---|
| 1 | 1x | Approve a row within 1 s wall time of its appearance | It commits with author `OPERATOR` (`actionsByAuthor.OPERATOR` grows; the row shows "committed") |
| 2 | 1x | Approve a row without a pause, after reading it | Record whether it commits or is refused `STALE_SNAPSHOT` (no bar) |
| 3 | 50x preset | Approve with no pause | Expected: refused `STALE_SNAPSHOT`, author `OPERATOR` (`staleRefusalsByAuthor.OPERATOR` grows; one Warnings entry "SEMI_AUTO row stale, replanned"). Record what happened: the wall window is 0.04–0.08 s |
| 4 | 50x preset | Pause (`Space`), approve, resume | It commits with author `OPERATOR` |
| 5 | any | Reject a row | `operatorRejected` grows by exactly 1; no refusal count changes (`denialsByCode`, `staleRefusals`) |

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
