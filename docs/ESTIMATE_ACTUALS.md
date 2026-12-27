# Estimates against real numbers

A living table. Each plan step gets a row when it is planned, and the same row gets the real numbers when
the work ends. The agent-architect and the blind second estimator compare a new estimate with the rows
here (skill `agent-design`), so a row that is missing or wrong makes the next estimate worse.

Units: pull requests (PRs), calendar days from the first PR to the last merge, and hours of LLM/GPU runs.
An estimate has a low and a high value. Write "none" when no estimate existed; do not invent one later.

Who writes: the session that plans adds the row with the estimate. The session that hands over the last
pull request of the work fills in the real numbers.

## Table

| Work | Kind | Estimate: PRs | Estimate: days | Estimate: run h | Real: PRs | Real: days | Real: run h | Note |
|---|---|---|---|---|---|---|---|---|
| #1823 JDK 25, Kotlin 2.5.0, libraries | upgrade, deterministic | 10 steps | none | none | 19 | 3.4 (steps 2 to 10: about 1) | 1 smoke run | 4 unplanned PRs (#1850, #1856, #1871, #1873) |
| Goal 10 LLM dispatcher (#532) | new feature with LLM | none | 180 (6 months) | none | 1 parent PR #721 | 61 | not recorded | Pass bar of 8/10 not reached: best LLM cell 5/10 |
| Goal 9B (#1434) | feature with LLM campaigns | 10 orders | 38 (to 2027-01-03) | exit campaign 72 | 86 PRs, 15 orders | 30 | exit campaign did not run | 5 replans; 50 items moved to Goal 9C; the code puts the exit campaign at about 300 h |
| Goal 9B Order 8 | build order | not recorded | not recorded | not recorded | 33 (unchecked) | 6 | not recorded | One stack of 25 rows, 3 full rebases; the reason for the 8/8 limit |
| Goal 9B Order 13 | live run | not recorded | not recorded | not recorded | 1 (#1834) | 1 | 6.92 (unchecked) | Success rate 0.217 (unchecked) |
| #986 CLAUDE.md split | documents | none | none | 0 | 1 | under 1 | 0 | +612 / -504 lines, 8 files |
| #1874 Claude Code setup, part 1 | documents and hooks | 1 | 1 (0.5 to 1.5) | 0 | 1 (#1878) | 0.5 to handover on 2026-12-27; the merge date is open | 0 | Reference: #986. Not planned: a second commit, because a review of the guard found false blocks and misses; 2 gate runs of about 14 minutes |

## How to read it

- Compare with work of the same kind. An upgrade with machine-checkable success (#1823) is no reference
  for a campaign whose result depends on a model.
- A measured rate (seconds per cycle, success rate) is valid only for the model, the Koog version and the
  hardware state it was measured on. Measure again after a change of any of them.
- When no similar row exists, the estimate says so, and the first step of the plan is a small measurement
  that creates the row.
