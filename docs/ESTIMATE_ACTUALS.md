# Estimates against real numbers

A living table. Each plan step gets a row when it is planned, and the same row gets the real numbers when
the work ends. The agent-architect and the blind second estimator compare a new estimate with the rows
here (skill `agent-design`), so a row that is missing or wrong makes the next estimate worse.

Units: pull requests (PRs), calendar days from the first PR to the last merge, and hours of LLM/GPU runs.
An estimate has a low and a high value. Write "none" when no estimate existed; do not invent one later.

Who writes: the `project-assistant`, for the session that calls it and commits the change. It adds the row with the
estimate when the plan is approved, and fills in the real numbers up to the handover when the last pull request is
green (`pr-handover`, step 9). The first pull request of the next work adds the merge date, and the row of
work that had no pull request (`agent-design`, step 9).

## Table

| Work | Kind | Estimate: PRs | Estimate: days | Estimate: run h | Real: PRs | Real: days | Real: run h | Note |
|---|---|---|---|---|---|---|---|---|
| #1823 JDK 25, Kotlin 2.5.0, libraries | upgrade, deterministic | 10 steps | none | none | 19 | 3.3 (steps 2 to 10: about 1) | 1 smoke run | 4 unplanned PRs (#1850, #1856, #1871, #1873) |
| Goal 10 LLM dispatcher (#532) | new feature with LLM | none | 180 (6 months) | none | 1 parent PR #721 | 61 | not recorded | Pass bar of 8/10 not reached: best LLM cell 5/10 |
| Goal 9B (#1434) | feature with LLM campaigns | 10 orders | 38 (to 2027-01-03) | exit campaign 72 | 86 PRs, 15 orders | 30 | exit campaign did not run | 5 replans; 50 items moved to Goal 9C; the code puts the exit campaign at about 300 h |
| Goal 9B Order 8 | build order | not recorded | not recorded | not recorded | 33 (unchecked) | 6 | not recorded | One stack of 25 rows, 3 full rebases; the reason for the 8/8 limit |
| Goal 10 SP2c dispatcher redesign (#822) | feature with LLM runs | none | 74 (Gantt chart in #822, 3 August to mid-October) | none | 23 (with SP2c in the title) | 25 | not recorded | Far faster than planned, but the pass bar of 8/10 was not reached |
| Goal 9B Order 11 | build order | not recorded | not recorded | not recorded | 8 | 0.9 | 3.5 | Fixes before the acceptance run. PRs #1810 to #1814, #1817, #1818, #1820. Run hours from #1809; outside this sum: a stopped start of about 2 minutes and a GUI run without a recorded time |
| Goal 9B Order 12 (#1445) | live run | none | not recorded | 14, slot of 20 reserved | 0 | 1 | 7.7 | 6 wired runs at a measured rate of 0.21, planned with 0.1; the acceptance failed (19 of 20) |
| Goal 9B Order 13 (#1448) | live run | not recorded | not recorded | 15 | 1 (#1834) | 1 | 6.9 | One run of 5400 simulated seconds; measured rate 0.217, planned with 0.1 |
| Goal 9B Order 15 (#1434) | documents close-out, no live run | 3 (one stack of 3 rows) | none | 0 | 2 (#1843, #1846), 3 with the not linked #1844 (unchecked) | 0.3 | 0 | Days: #1843 (2026-12-25 19:17Z) to the merge of #1846 (2026-12-26 03:23Z); the same with the not linked #1844. Planned PRs from the replan comment 8072653505 on #1434. Time box: first 2026-12-31, cut by the owner to 2026-12-26 22:00 before the first PR (comment 8073067108 on #1448) |
| #986 CLAUDE.md split | documents | none | none | 0 | 1 | under 1 | 0 | +612 / -504 lines, 8 files |
| #1874 Claude Code setup, part 1 | documents and hooks | 1 | 1 (0.5 to 1.5) | 0 | 1 (#1878) | 0.1 (opened and merged on 2026-12-27; 0.5 with the work before the PR) | 0 | Reference: #986. Not planned: four review rounds after the first push, mostly for the push guard |
| #1877 Claude Code setup, part 2 | documents and local notes | 1 | 0.5 (0.5 to 1) | 0 | 1 (#1880) | 0.2 (merged 2026-12-28; 0.1 to the handover on 2026-12-27) | 0 | Reference: #1874 part 1. Two reviews and a dry run of the new skills found 11 serious gaps before the first push, the Copilot review 4 more after it |
| #1876 Claude Code setup, part 3 | documents, hooks and one small code fix | 4 (stack of 3 and a collecting PR) | 1.5 (0.7 to 1.5, without the wait for merges) | 0 | 4 (#1884 and stack #1888: #1885, #1886, #1887) | 0.2 (merged 2026-12-28 07:33Z; about the same with the work before the first PR) | 0 | Reference: #1874 and #1877. 5 to 12 gates planned, 11 run. The stack review took 2.4 hours: 10 Copilot threads, a fix in each row. Added after approval: a check of the setup on Windows (#1889), and a review fix of the pushed head with its own gate |
| #1879 Claude Code setup, part 4 | documents and one Python script with tests | 1 | 0.2 (0.1 to 0.4) | 0 | 1 (#1893) | 0.1 (merged 2026-12-28 11:49Z; under 0.1 to the handover on 2026-12-28) | 0 | Reference: #1874, #1877 and #1876. The issue planned 0.5 (0.5 to 1). 3 gates planned (2 to 5), and about 3 hours (2 to 5) before the first PR. Real: 3 gates, the third one for the review fix; about 0.7 hours from the plan approval (09:31 CET) to the first PR. The first trial of the agent failed (7 pull requests of Goal 9B Order 11 instead of 8), the second passed |
| #1891 Claude Code setup, part 5 (PR 1) | documents and agent files | 1 | 0.2 (0.1 to 0.4) | 0 | 1 (#1899) | 0.2 (merged 2026-12-28 17:36Z; under 0.1 to the handover) | 0 | Reference: #1874, #1877, #1876 and #1879 (0.1 to 0.2 days each). Time box: 2026-12-31, 2 pull requests (with the next row). The issue text of #1891 planned 1 pull request; the owner added the second one in the plan session, before the approval. Real days of the earlier parts: #1874 0.1, #1877 0.2 (0.1 to the handover), #1876 0.2, #1879 0.1 (under 0.1 to the handover); real PRs there: 1, 1, 4, 1; run hours 0 in all four. Real here: #1899 opened 2026-12-28 13:05Z, merged 17:36Z; about 0.5 hours from the plan approval (13:38 CET) to the first PR (#1879: about 0.7). 1 gate (full) to the handover, passed at the first try (#1879: 3 gates; #1876: 11), and 1 short gate for the review fix |
| #1895 to #1898 Scripts and hooks: linters, repair, tests, Windows gaps (PR 2, stacked on PR 1 of #1891) | scripts and hooks | 1 | 0.4 (0.2 to 0.8) | 0 | 1 (#1900) | 0.2 (merged 2026-12-28 18:08Z; under 0.1 to the handover) | 0 | Reference: #1876 (hooks, stack of 3): 0.2 days. No past row for Windows fixes or linters. Time box: 2026-12-31, 2 pull requests (with the row above). The issue text of #1891 planned 1 pull request; the owner added this one in the plan session, before the approval. Real days of the earlier parts: see the row above. Real here: #1900 opened 2026-12-28 13:48Z, merged 18:08Z; both pull requests of part 5 from the first opening to the last merge: 0.2 days. 5 to 8 gates planned for both pull requests, 4 run to the handover, 7 to the merge (4 by the build session, 3 by the review session; the result of the Gradle gate after the rebase is (unchecked)). Windows runs: the first passed, but it led to one more finding; the second followed the fix, and the last one, after the review, passed at a934ed2e1. Added after the approval: two older holes in the push guard (a python3 that does not start, a call from a folder that does not exist), a fix for other spellings of git and gh (`git.exe`, `winpty`) that took two review rounds, and the Windows run after the review. The reviews of parts 1 to 3 had found none of the three. The review added one commit of fixes to each pull request. Follow-ups, all in Backlog: #1902 (wording of a block reason), #1903 (`rebaseline_timeouts.py` stops on the real tree), #1904 (17 imports against the rule of #91) |
| #1892 Claude Code setup, part 6 | documents and agent files | 1 | 0.2 (0.1 to 0.4) | 0 | open | open | open | Reference: #1877 (0.2 days), #1879 (0.1) and #1891 (0.2); the issue names #1874, #1877 and #1876. Time box: 2026-12-31, 1 pull request. 2 to 4 gates planned, and about 1.5 hours (1 to 3) before the first pull request (#1879: about 0.7; #1891: about 0.5). Added in the plan session, before the approval, to what the issue planned: a skill (`customer-view`), the vote, and three retrospective trials instead of one |

## How to read it

- Compare with work of the same kind. An upgrade with machine-checkable success (#1823) is no reference
  for a campaign whose result depends on a model.
- A measured rate (seconds per cycle, success rate) is valid only for the model, the Koog version and the
  hardware state it was measured on. Measure again after a change of any of them.
- When no similar row exists, the estimate says so, and the first step of the plan is a small measurement
  that creates the row.
