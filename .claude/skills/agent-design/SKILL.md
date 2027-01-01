---
name: agent-design
description: Use when you design, plan, estimate or review anything about the LLM dispatcher agent in interlockSim - a prompt, a tool, a Koog or Ollama setting, a model choice, an acceptance bar, a live campaign - or when you change the agent files in .claude/agents
---

# Agent design

## Why

Every dispatcher stage of 2026 was too optimistic about what the model and Koog can do, and most misses
have one cause: a design or a pass bar rested on something that nobody had measured.
`docs/RETROSPECTIVE_2026.md` lists them (seed that Koog cannot send, `maxTokens` that Koog drops, a 20/20
bar that the interface makes a correct model fail, a campaign planned at 72 h that needs about 300 h).

So the rule of this skill is: railway requirements first, several options, a small spike for each, then
a ladder that starts easy. Nothing big starts before something small has passed.

This skill is for something new or for a changed goal: a tool, a mode, a model, a bar, a campaign. To repair existing
behaviour of the dispatcher, use `llm-bugfix`; it comes back here when a fix needs one of these.

## Two approvals, because spikes run code

Plan mode allows reading only, and a spike writes code and runs the model. So the work has two rounds:

- **Round 1, in plan mode:** steps 1 and 2. The owner approves a short plan: which spikes run, the time
  box (at most 1 hour each), the number that decides. Then leave plan mode and do step 3.
- **Round 2, back in plan mode:** steps 4 to 7. The owner approves the ladder with its estimate. Then do
  step 8.

If no assumption is unmeasured, there is nothing to spike: say so, and do both rounds as one plan.

## The sequence

Do the steps in this order. Each arrow is a handover with a written result.

1. **Railway requirements** - call `railway-civil-engineer`. Result: numbered requirements, the simplest
   real situation that has value, the harder ones in order, and what "correct" means in railway terms.
   Skip this step only for work with no effect on dispatcher behaviour (for example a pure refactoring),
   and say so in the plan.

2. **Options** - call `agent-architect` (it runs on opus; do not pass a model). Give it the task, the
   requirements from step 1 and the files. This first report must hold: sources read with versions,
   assumptions marked measured or unmeasured, at least three options with the simplest first, and for
   each option the spike and the number that decides. It holds no recommendation, ladder or estimate
   yet: the spikes have not run. If a part is missing, send the report back; do not fill the gap yourself.

3. **Spikes** (after the owner approved round 1) - run the spike of each option that survived on paper. The main session or a
   `kotlin-junior-dev` agent runs them, because the architect writes no files. A spike takes at most
   1 hour, uses a small fixture and the real model through Koog, and ends with the number that was named
   in advance. Do the machine checks of the skill `dispatcher-run` first and run no Gradle build at the same
   time, or the timing is worthless. Record the raw numbers and the commands in the session
   ledger. A spike is thrown away.

4. **Choice** - call the `agent-architect` again with the spike results and the table of the `project-assistant`
   (similar past rows and measured rates, each with its source). This second report must hold
   the rest: the recommendation with its reasons, the ladder with a pass mark per level, the estimate,
   the stop conditions and the open questions. An option that failed its spike is out, also when it
   looked best on paper.

5. **Blind second estimate** - start a fresh `general-purpose` agent on opus. Give it the list of ladder
   steps, `docs/ESTIMATE_ACTUALS.md` and the same table of the `project-assistant`. Do not give it the architect's
   numbers, and no run hours calculated from them. It estimates PRs, days
   and run hours alone. Compare the two estimates. If any number differs by more than 2x, the plan shows
   both and the owner rules.

6. **Review** - call `traffic-simulation-expert` on the plan with both estimates. For work with railway
   effect, the `railway-civil-engineer` reviews the plan too.

7. **Owner approval** of round 2 - through the `plan-session` skill.

8. **Ladder** - build level by level:
   - L0: a direct Ollama call with the real prompt
   - L1: one Koog agent with one tool
   - L2: one small scenario end to end
   - L3: the campaign
   Each level has a pass mark that is a number. Record the pass (numbers, command, commit) before you
   plan the next level in detail. If a level fails, stop and go back to step 2 with the evidence; do not
   raise the level and do not lower the bar on your own.

9. **Close** - step 9 of `pr-handover` writes the real numbers. For work without a pull request (a live run), the
   `project-assistant` collects them at its close from the comment on the run issue and reports them (its task 10);
   it writes the finished row into the session ledger only after the caller has checked the numbers (its task 11).
   The first pull request of the next work puts that row into `docs/ESTIMATE_ACTUALS.md`.

## Rules that past misses taught

- **Measure the interface before you set a bar.** Know how many calls Koog or Ollama lose on a correct
  model before you demand 20 of 20.
- **Check the interface before you blame the model.** Read the request body (`AgentWireBodyTest`, the
  wire check in `dispatcher-agent/CLAUDE.md`) before you conclude that a model is too weak.
- **A Koog gap is not fixed in the goal that finds it.** Record it as a known limit, file an issue, and
  retest it on each new Koog version before you call it fixed. Exception: under `llm-bugfix`, a gap
  that touches a mark is repaired around the library in our code.
- **Calculate campaign hours from code** and from a measured rate. A measured rate is valid only for the
  model, Koog version and hardware state it was measured on.
- **Run a cheap live check on the first change of what the model reads** (a prompt, a tool schema, a
  message format). A V2 format stalled in 3 of 6 runs, and that showed only late (#1736).
- **Start a new role once before its review**, also after a change of its duties or of the way it starts; not after a
  change of wording. The calling session starts each form once, with a small harmless task, and the role lists each
  place where it must guess. Play through one failure, the most likely one; read the others through on paper. This is
  no dispatcher run and needs no approved hours. A harmless try-out does not prove duties that need real work, such as
  cron jobs, standups or ID issuing. If only the owner can start a form, ask for that start before the review, or name
  the form as unproven in the pull request. In #1993 the review found 11 points, and the first real run of the second
  form found 12 more, of which 8 changed the text.
- **Do not build behind an open live gate.** If a live run decides whether the design works, run it
  before the next PRs, not after them.
- **Simple first.** The first level must be reachable with today's model, Koog version and GPU. A goal
  that needs a better model than we have is not a plan; say so and offer the smaller goal.

## Keep this skill current

The rules above come from the lessons table in `docs/RETROSPECTIVE_2026.md` (lessons 6 to 10, 12 and 15) and
from the Koog gap table there. The real numbers are written as step 9 says. When a miss shows a second time, it becomes a rule in this file, with the
issue number as its evidence. When a new Koog or Ollama version removes a gap, retest it and take the
rule out. Changes to this file are proposed by the agent-architect and go through a pull request.

## Red flags

| Thought | What is true |
|---|---|
| "Koog surely supports this setting" | Read the source jar for `koogVersion`. Four such beliefs were wrong. |
| "One option is clearly best, no spike needed" | The spike costs an hour. The wrong option cost Goal 9B weeks. |
| "The architect's estimate looks fine" | Get the blind second number first. |
| "L1 passed, so L3 will work" | Small results do not prove the campaign. Run L2. |
| "The bar is 20/20 because that is what correct means" | Ask what a correct model scores through this interface. |
