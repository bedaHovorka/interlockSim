---
name: plan-session
description: Use when a session starts in plan mode, or when you plan a goal, an order, a replan, an issue tree or any multi-step work in interlockSim, before you write the plan and before ExitPlanMode
---

# Plan session

## Why

The owner wants to rule on every real fork before the plan exists, and then to be left alone while the
session works. In 2026 the plans that went wrong were too big for their time (Goal 9B: 10 planned orders
became 22), rested on numbers that nobody calculated (72 h planned, about 300 h by code), and were
approved before a role checked them. The plan that went well (#1823) took the owner's decisions and a
checked version table first. `docs/RETROSPECTIVE_2026.md` has the facts.

If the superpowers plugin is installed, this skill works together with `superpowers:brainstorming` (what the owner wants) and
`superpowers:writing-plans` (task detail). It adds the project's own steps.

## Steps

1. **Look first.** Read the issue with all its comments (`gh issue view <number> --json body,comments`), the code it
   touches, `docs/ESTIMATE_ACTUALS.md` and the memory notes on the topic. The owner puts later decisions into the
   comments (#1892). Check existing issues before you invent a task. Never ask the owner what the repository
   already answers. Let the `project-assistant` collect the data: past rows of the same kind, real numbers of similar
   work, and existing issues on the topic.

1a. **Hear the customers.** For a new goal, stage or feature that a user will see, run the skill `customer-view` now, in
   the mode "feature". For a replan, run it after step 4, in the mode "retrospective", with the proposed changes as
   part E of its sheet. If a next goal is needed and none is chosen, run the mode "vote" first. Put the short part of
   the report into the plan. A recommendation that changes the scope is a fork: ask it as in step 3. Skip this step
   for all other work.

2. **Ask the time box first.** "By when, and in how many PRs?" Everything else is sized against the answer.

3. **Ask every real fork.** Use `AskUserQuestion`, up to four questions in one batch, your recommendation
   as the first option with its reason. A real fork is a choice that changes what gets built, who does an
   outward action, or what moves out of scope. Ask again when a review or new evidence opens a new fork,
   and before you make an approved list longer. Do not ask about process steps; decide those and say so.

4. **Size it.**
   - Plan at most 60% of the time box. Name the cut line: what leaves first if time runs out.
   - An order has at most 8 leaf issues. A stack has at most 8 PRs.
   - A leaf either builds something or runs a live LLM campaign. Never both in one leaf: half-done
     leaves were closed in the past. The one exception is an issue under the skill `llm-bugfix`, whose approved plan
     names its live hours (owner, 2026-12-30).
   - Put a cheap live check early in the order, not at its end, and leave room for the defects it finds.
   - Offer what to cut or to move (a later order, another goal, the backlog) instead of adding orders.
   - A limit per order does not limit the goal. State the planned number of orders at the start. When a
     replan would add an order, ask the owner what leaves the goal in exchange.

5. **Estimate.** For each step give PRs, calendar days and hours of LLM/GPU runs, each with a low and a
   high value, next to the rows of `docs/ESTIMATE_ACTUALS.md` that you compare with. Days count from the first
   PR to the last merge, as in that table; work before the first PR goes into the note. For work on
   documents, hooks and skills, start from the real days of #1874, #1877 and #1876 (0.1 to 0.2): all three estimates
   were 2.5 to 10 times too high. The work before the first PR took 0.5 to 0.7 hours in
   #1879, #1891 and #1892; of the two estimates that existed (#1879 and #1892), both were 2 to 4 times too high.
   For small bug fixes and test work from an election list, start from 0.1 days per pull request: #1964, #1965,
   #1966, #1970 and #1972 had 0.2 to 0.4 days in the plan and took about 0.1 or less to the handover. For a stack of
   them, do not add the days of the rows: #1975 to #1984 (7 rows) had 1.0 days in the plan and took 0.2.
   For a sweep over many files, ask first if one default or a script does it, and do not count places as hand work:
   #1935 (310 limits) had 0.8 days in the plan and took 0.1 to the handover.
   Calculate run hours
   from code and measured rates (runs x cycles x seconds per cycle). If no similar past work exists, say
   so. For dispatcher or prompt work the estimate comes from the `agent-design` skill.

6. **Decisions before work.** Write the owner's decisions as a table at the top of the plan. For an
   upgrade or a migration, record a baseline (test counts, golden hashes, benchmark numbers) as the first
   step, as #1823 did.

7. **Role reviews of the plan file, before `ExitPlanMode`.** Run them as read-only agents, in parallel,
   with an adversarial brief and the plan file path (not your conclusions):
   - `traffic-simulation-expert`: every goal, order or replan plan, and any plan that orders simulation
     work.
   - `agent-architect`: any plan with dispatcher, prompt, tool, Koog or Ollama work.
   - `railway-civil-engineer`: any plan that touches dispatcher behaviour, interlocking rules, XML
     layouts or pass criteria.
   - `cyber-security-leader`: any plan that changes a place in its row of `pr-review`, step 2. Call it as "look at a
     plan".
   A small code-change plan needs no role review, unless it changes a place in the cyber-security-leader's row of
   `pr-review`, step 2; then it still gets that security review. Fold the blockers into the plan. Show the owner the
   findings that need a ruling and ask them as forks (step 3).

8. **The plan names its branch, its issue and its verification.** After approval the plan covers a push
   to that branch, a draft PR and a rebase with `--force-with-lease`, so the session does not come back
   for them.

## After approval

Work alone. For an open question, the role agent that owns the topic rules; for a dispatcher or prompt
question, also ask `gemma4:latest` on the local Ollama for a second opinion. Record each ruling in
`~/.cache/<session-topic>/` and in the PR text when it changes the design. Go back to the owner only for
an owner-only action (merge, close, scope change, a new outward action that the plan did not name).

Give the `project-assistant` the approved plan file: it creates and links the issues that the plan lists, and adds
the estimate row in your worktree. For each new issue the plan gives title, text, labels, milestone and parent.
You commit the row before the work starts.

## Keep this skill current

The rules above come from the lessons table in `docs/RETROSPECTIVE_2026.md` (lessons 1 to 5, 9 and 11).
After each order or goal, compare the plan with the real numbers in `docs/ESTIMATE_ACTUALS.md`. When the
same miss shows a second time, it becomes a rule in this file, with the issue number as its evidence. A
rule that never fires and has no evidence goes out. Changes to this file go through a pull request, as
all code does.

## Red flags

| Thought | What is true |
|---|---|
| "I can decide this fork myself, it is small" | In plan mode the owner wants to rule. Ask it in the next batch. |
| "The owner approved the idea, so the longer list is fine" | Approval covers what the owner saw. Ask before you extend it. |
| "The run will take about a day" | Calculate it from the code. The last guess was wrong by 4x. |
| "This order needs 12 leaves" | Split it. Eight is the limit, because a long stack is rebased again and again. |
| "The review can wait until the PR" | A plan review found 5 blockers on 2026-12-20. Review the plan. |
