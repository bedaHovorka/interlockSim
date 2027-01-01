# Retrospective 2026: what one year of work teaches about plans and estimates

Written 2026-12-27 for issue #1874. It covers 2025-12-27 to 2026-12-27 (264 commits on `develop`). The
numbers of that year stand as written and are not updated later; the only later additions are rows in the lessons and
Koog gap tables below, a lesson dated by its own issue, a gap updated by the Koog or Ollama version that retested it.
The living table of plans against real numbers is [ESTIMATE_ACTUALS.md](ESTIMATE_ACTUALS.md).

Sources: `git log`, GitHub issues and pull requests, the documents in this directory, and the notes of the
Claude Code sessions. A number without a mark was checked against GitHub or git on 2026-12-27. A number
marked "(unchecked)" comes from session notes or issue text only.

## Timeline

| Period | What was done | Main numbers |
|---|---|---|
| January | Gradle build, Java 21, Java to Kotlin, Koin, first tests | #30, #73 |
| February | Animated simulation in the GUI | #268 |
| March | kDisco as the engine, Kotlin Multiplatform modules, native `fast-sim` | #372, #392, #399, #421 |
| April to June | Goal 7 (speed control), Goal 8 (pause and step) | #482, #506 |
| July (first week) | Goals 1, 2, 3: many trains, path finding, collision detection | #603, #601, #690 |
| 28 June to 28 August | Goal 10: LLM dispatcher | #532, #721 |
| August to October | SonarCloud repair and cleanup, navigation fixes | #1012 |
| 10 October to 25 November | Goal 1B (scale scenarios), Goal 6 (performance metrics) | #1147, #1311 |
| 26 November to 26 December | Goal 9B: conflict resolution and command threading | #1434, #1518 |
| 24 to 27 December | JDK 25, Kotlin 2.5.0, newest libraries | #1823, #1851 |

## What went well: issue #1823 (JDK 25)

| Fact | Value |
|---|---|
| Filed to closed | 2026-12-24 05:47 to 2026-12-27 14:51 UTC, about 3.4 days |
| Steps | 10 |
| Pull requests | 19: #1824, #1850, 14 in three stacks (5 + 3 + 6), #1871, #1873, and the collecting PR #1851 |
| Collecting PR #1851 | +8,678 / -1,920 lines, 321 files |

Why it worked:

- **Decisions came first.** The issue starts with three owner decisions, a table of every tool and library
  with its current and target version, the risks, and a list of what is out of scope.
- **The versions were checked,** not assumed, and the issue says "check again at the start of step 2".
- **One step was one pull request with a green gate.** The order of the steps had reasons (detekt 2 before
  JDK 25).
- **A baseline was recorded before the first change:** test counts, coverage, the hash of the event
  lines, benchmark numbers, the raw request bodies of the agent.
- **It waited for its base.** Steps 2 to 10 started only after Goal 9B was merged, because the strict
  golden tests existed only there.
- **Each stack had its own review session.**
- **Success could be checked by a machine.** Only one live LLM run was needed.

What it did not have: a time estimate. Neither the issue nor its plan states days or hours. So "#1823 was
well estimated" is true for scope and risk, and nothing can be said about time. Four pieces of work were
not planned and appeared on the way (security pins #1856, the Sonar trigger #1850, Gradle output #1871,
Windows tests #1873).

## What grew too big: Goal 9B

| Fact | Planned | Real |
|---|---|---|
| Orders | 10 on 26 November, then 11, 16, 22 (unchecked) | ended at Order 15 |
| Replans | none | 5: 29 November; 8, 20, 23, 25 December (unchecked) |
| Milestone issues | 72 at the start (unchecked) | 171 |
| Milestone pull requests | | 86 |
| Parent PR #1518 | one merge | +156,938 / -33,134 lines, 1,386 files |
| Exit proof | 20 clean Praha runs with the LLM | did not run |
| Open at the end | | 50 items, moved to Goal 9C |

Where it grew:

- **Order 8** (12 to 18 December) had 6 groups and 33 pull requests, one stack with 25 rows. The stack
  was rebased three times in full because its base moved (unchecked).
- **The live phase came last** in an order and found new defects that reopened finished work.
- **A size limit per order did not limit the goal.** After the limit of 8 leaves per order (ruling R54),
  build-to-merge fell from about 6 days to about 1 (unchecked), but the number of orders kept growing.
- **A campaign number was never calculated.** The protocol put the exit campaign at 72 hours. The pacing
  rule in the code gives about 300 hours (#1434).

## Dispatcher plans against results

No record ties these misses to one role: the plans came from owner rulings and from all roles together.
The pattern is in the cause column.

| Plan | Result | Evidence | Cause |
|---|---|---|---|
| The LLM dispatches the shunting loop | 11 of 11 cycles were rule-based fallback, zero from the LLM | #822 | Nobody measured who decided |
| At least 8 of 10 runs pass | Best LLM cell 5 of 10; rule-based control 10 of 10 | `GOAL_10_SP2C14_RELIABILITY_REPORT.md` | Interface and model not separated |
| Runs repeat with a pinned seed | Koog cannot send a seed to Ollama | #850, #894 | Koog ability assumed |
| `maxTokens` caps the output | Koog never sends it | #1342 | Koog ability assumed |
| Praha with the LLM | 0 of 10 runs pass, though 79 of 80 trains moved | #1157 | Pass rule and model ability not matched |
| Exit campaign in 72 h | About 300 h by the code | #1434 | No arithmetic at plan time |
| A legal-call bar of 20 of 20 | The interface loses calls of a correct model (unchecked: how many) | #1830 | Bar set before the loss was measured |

Counter-evidence, so that the picture stays fair: Goal 10 had an estimate of 6 months in
`LONG_TERM_GOALS.md` and took 2 (28 June to 28 August). Calendar time was not the problem. Results, model
ability and scope were.

## Koog gaps

Found on Koog 1.1.1 unless noted. The repository now pins Koog 1.5.0 (the newest release, 2026-12-23).
None of these was retested on 1.5.0 with a live run. We filed no upstream report. Three upstream pull
requests exist and were open on 2026-12-27.

| Gap | Our issue | Upstream | Our workaround |
|---|---|---|---|
| A tool call in the same reply as text is dropped | #1830 open | JetBrains/koog PR 2175, open | none merged |
| The reasoning text of earlier assistant messages is dropped | #1831 open | PR 2307, open | none |
| `maxTokens` is not sent as `num_predict` | #1342 closed | PR 2332, open | `num_predict` in the Modelfile |
| No path for a sampling `seed` | #894 closed | none found | own client, JSON mode only |
| `topP` is not sent | none | none found | none |
| An empty user message is sent before tool results | seen in #1638 | none found | none |
| A cancelled request keeps the Ollama slot | #1341 closed | none found | CIO engine pinned |
| The default context strategy sends no `num_ctx` | #566 closed | none found | fixed window set |
| Libraries with known vulnerabilities | #1856 merged | none found | version pins |

## Lessons, and where each one is enforced

A lesson that is only written down is forgotten. Each lesson below names the rule that carries it.

| # | Lesson | Evidence | Enforced in |
|---|---|---|---|
| 1 | Take the owner's decisions and check versions before you split the work | #1823 | skill `plan-session`, steps 3 and 6 |
| 2 | Record a baseline before the first change | #1823 step 2 | skill `plan-session`, step 6 |
| 3 | An order has at most 8 leaf issues, a stack at most 8 pull requests | Order 8, ruling R54 | `CLAUDE.md` session protocol; `plan-session`, step 4 |
| 4 | A limit per order does not limit the goal: cut or move scope instead of adding orders | 10 planned orders became 22 | `plan-session`, step 4 |
| 5 | Ask the time box first and plan at most 60% of it | Orders 11 to 14 were all cut | `plan-session`, steps 2 and 4 |
| 6 | Calculate campaign hours from the code at plan time | 72 h against 300 h | agent `agent-architect`; skill `agent-design` |
| 7 | Probe Koog and Ollama before you design on them | #850 settled four unknowns in one day | agent `agent-architect`, "Assumptions" |
| 8 | Measure the interface loss before you set a pass bar | #1830 | skill `agent-design` |
| 9 | Run a cheap live check on the first change of what the model reads | #1736 | skills `agent-design` and `plan-session` |
| 10 | Check the interface before you blame the model | #1830, #1833 | skill `agent-design` |
| 11 | A leaf either builds or runs a campaign, never both | leaves closed half done | `plan-session`, step 4 |
| 12 | Do not build behind an open live gate | Orders 9 to 10b: 21 pull requests before the first live run (unchecked) | skill `agent-design` |
| 13 | A rule that must not break needs a hook, not a sentence | the old push hook never blocked | `.claude/hooks/guard-git.sh`, `scripts/gate.sh` |
| 14 | A role that is not a real agent is not used | the 7 roles existed only as text | `.claude/agents/`, `TEAM.md` |
| 15 | Try out every changed role start before review; a harmless task does not prove real-work duties | #1993: the first real run found 12 more points after the review | skill `agent-design`, rule "Start a new role once before its review" |
