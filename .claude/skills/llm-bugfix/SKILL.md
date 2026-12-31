---
name: llm-bugfix
description: Use when you fix an existing interlockSim issue that has an LLM part - the dispatcher prompt, tools, Koog, Ollama or a model - or when a dispatcher bug can have its cause on both sides of the LLM
---

# LLM bug fix

## Why

A dispatcher bug often has two causes at once: one in the code around the model and one in what the model reads. Goal
10 was finished with a loop that repairs the code first (phase alpha) and the LLM part after it (phase beta) (owner,
2026-12-30). Goal 9B did not use it: prompts were measured while tool calls were lost on the way (#1830) and the model
read an old picture (#1833). Those numbers were worth nothing.

**Core rule: no live measurement of a prompt while a known non-LLM defect touches the same mark.**

This skill repairs existing behaviour. A new tool, mode, model or acceptance bar goes to `agent-design`.

## Steps

1. **Start with a short plan** (skill `plan-session`). Read the issue with all its comments. The
   `railway-civil-engineer` numbers the railway requirements and the railway marks. The plan that the owner approves
   holds:
   - the reproduction, and all marks as numbers, railway marks included (exits, wrong exits, conflicts, clean record)
   - the live hours for all rounds together, with a baseline for each round and the retest
   - the most candidates per round, and the cut line

   All marks are fixed before the baseline runs. The baseline runs in step 4, after alpha.

2. **Sort every known defect.**

   | Question | Phase |
   |---|---|
   | Does it show with a scripted model, or with no model (code, Koog, Ollama client, harness)? | alpha |
   | Does it need the real model? | beta |
   | Not sure | alpha |

   A defect that touches a mark is part of this work, also when it has its own issue or a small rate: 1 lost call in
   50 moves the number that you want to measure. Every other defect becomes an issue and is not fixed here. The one
   exception is a defect found in the last allowed round (step 5).

3. **Phase alpha: the part without the LLM.** Repeat for each alpha defect:
   1. Find the cause with `superpowers:systematic-debugging`.
   2. The owning role rules on the cause and the fix. For `sim/`, `context/navigation/` and kDisco use this is the
      `traffic-simulation-expert`, who also defines the task and reviews the result. For the rest it is the
      `kotlin-tech-lead`. A fix that changes dispatcher or interlocking behaviour also goes to the
      `railway-civil-engineer` (veto) before it is built. A change in `:core` is allowed after these rulings and does
      not wait for the owner. In `sim/` it stays minimal, with no refactoring, and golden outputs stay unchanged or
      each difference has a stated reason (`core/CLAUDE.md`). kDisco itself is never changed here.
   3. A `kotlin-junior-dev` writes the failing test, then the fix.
   4. A changed golden file of `AgentWireBodyTest` needs the owner. Ask for it in the plan.
   5. A fix that lets more commands through also has tests for a repeated, a conflicting and a late command. A safe
      refusal is correct behaviour: never remove an interlocking check to raise a rate.

   A defect inside Koog or Ollama is repaired around the library in our code, or the role rules it a known limit. In
   that case the marks must hold with the limit in place.

   Alpha ends when no alpha defect is open, the tests are green, the skill `heavy-tests` passed or answered "not needed",
   and a fresh `qa-engineer` repeated the reproduction of each defect. It gets the defect, its reproduction and the
   requirements, not the diff, and judges the defect only, not the marks.

4. **Phase beta: the LLM part.** Take a baseline on the build that alpha left. If it holds all marks, change no prompt
   and go to step 6 with this build. Otherwise repeat for each candidate:
   1. Look for ideas with `superpowers:brainstorming`. The `agent-architect` proposes, the `traffic-simulation-expert`
      approves, and the `railway-civil-engineer` checks the candidate before its first run. They answer in place of
      the owner, because the owner approved the plan. Marks and scope stay with the owner.
   2. Change one thing. A candidate of several edits is allowed only if the plan names it, and then no single edit
      gets the credit. Check the freeze in `dispatcher-agent/CLAUDE.md` first: while it holds, the V2 cycle message
      and the trial corpora stay byte-equal, and a candidate is a new variant. Replay recorded messages first, then do
      short wired runs with the skill `dispatcher-run`. Run a candidate from a throwaway patch, kept beside the ledger
      with its sha256. Only a candidate that holds all marks becomes real code, with a test that pins its message.
   3. First write into the ledger whether each run is valid (`dispatcher-run`, step 5). Then read end cause, exits,
      wrong exits and conflicts, and the model rates last. A better rate with fewer exits is no improvement.
   4. Add unit tests. An `ollama-test` test checks the mechanics (a call arrives, a reply is read), never the quality
      of the model, because the gate runs it.

   A command is only a real tool call. Never carry out a command that was parsed from text.

5. **Beta shows a non-LLM defect: go back to alpha at once.** The owning role first confirms the defect from the
   recorded messages or the code; a bad result alone is no defect. Then do not finish the set: its runs have expired.
   Keep them as evidence of the defect and go to step 3. This ends the round. After alpha, beta starts again with a
   new baseline. If that baseline misses a mark, the stopped candidate runs again unchanged and counts as one
   candidate. In the last allowed round, also after its last run set, there is no way back: file the defect as an
   issue, say that the numbers come from a defective build, and count each rate twice, with and without the calls of
   the defect, for the candidate set and the retest. The owning role first writes down the rule that picks those
   calls. A rate holds only if the retest holds it both ways. Exits cannot be counted again: report each run beside the
   baseline run of the same seed. Then go to step 7.

6. **Retest a candidate that holds all marks,** with fresh runs on the final build. A fresh `qa-engineer` gets the
   issue, the reproduction, the requirements, the marks and the run files. It does not get the diff, the explanation
   of the fix or your verdict. It reports each run, never only a pool, and each rate with its counts. "Not settled"
   counts as "does not hold", and that ends the round.

   **A change after the retest,** by a review, a Sonar fix or a rebase, keeps the retest valid only if both hold.
   Compare the trees: `git diff <retested commit> <new head>`.
   - The tests that pin messages and request bodies are green, with unchanged expected texts, goldens and hashes.
   - The `agent-architect` reads the diff and finds no change, on the path of the retested variant, in what the model
     reads, its settings or versions, what happens to its calls, the cycle timing or the count of a mark. For a diff in
     `:core` or of the kDisco version, the `traffic-simulation-expert` finds none in the simulation.

   Write the result into the ledger and the PR. Otherwise the retest expires. So a finding that does not block the merge
   becomes an issue, and the code stays as it is. For one that does, a new text for the model is a new candidate (step
   4, then a retest); any other change, also from a rebase, repeats the whole retest. If no round or hours are left, ask
   the owner. Without a valid retest the prompt change leaves the pull request.

7. **Stop** at the first of these:
   - all marks hold in the retest
   - 3 rounds are done, or fewer if the plan says so — the limit holds also when hours are left and one more idea is ready
   - the hours that are left do not cover the next part: before a round a baseline, one candidate and its retest;
     inside a round one candidate and its retest; after a candidate that holds, the retest
   - the cut line of the plan is reached, also in phase alpha
   - the `agent-architect` shows with numbers that a mark needs a better model

   If the marks do not hold or were never measured, write the evidence on the issue and ask the owner: go on, a
   smaller goal, or park. If the owner is away, leave the question there and end. Never lower a mark, also not because
   the numbers are noisy, and never merge a prompt text that missed one. Alpha fixes that passed the check at the end
   of step 3 can go into a pull request alone. Keep the prompt change as a patch beside the ledger.

**A round** starts with alpha, also when alpha has nothing to do. It ends when beta goes back to alpha, when the last
allowed candidate missed a mark, or when the retest does not hold. The next alpha pass opens the next round.

**Live hours** count every use of the real model for this issue: baselines, candidates, replays, retests and void
runs. A gate and a live run never overlap: plan each full gate between two run sets. A set may pause between two runs,
never inside one and never because of its numbers. A campaign or an acceptance run of a model is a run issue of its
own, except when the approved plan names it here (owner, 2026-12-30: an issue under this skill can build and run).

## Second opinion

If you are unsure about a plan or a prompt, ask the owning role first. Then ask `gemma4:latest` on the local Ollama.
Do not do that during a live run, because it takes the GPU. `glm-5.2:cloud` is only for a hard case that `gemma4` did
not settle: the text leaves this machine, so send no secrets, no personal data and nothing from `.env`. The role still
rules.

## Ledger

One row per defect or candidate in `~/.cache/<session-topic>/`. Post the table on the issue at the end of each round.

| Round | Phase | Defect or candidate | Evidence | Who ruled what | Result | Live hours used |
|---|---|---|---|---|---|---|

## Keep this skill current

The evidence is #1830, #1833 and #1804 (Goal 9B) and the trial in #1934. The agent-architect proposes changes, the
traffic-simulation-expert approves them, and they go through a pull request. A rule that a round breaks for the second
time gets a row below.

## Red flags

| Thought | What is true |
|---|---|
| "The lost calls are another issue, I measure the prompt first" | They touch your mark. Alpha first, or the number is worth nothing. |
| "Only one run is left, I finish the set" | The set expired when the defect was found. Go to step 5. |
| "It is a `:core` change, so I wait for the owner" | The owning role rules on it. The owner approved this loop. |
| "The tester needs my diff" | Then the tester checks your idea, not the bug. |
| "The mark came from an old setup" | Then the owner changes it before a baseline, never after a result. |
| "91 % in the replay, so it works" | A replay shows the first reply only. The wired run decides. |
