---
name: retrospective
description: Use when an order, a goal or another planned piece of work in interlockSim ends - before the last gate of its last pull request - to compare the plan with the real numbers, to turn a repeated miss into a rule, or to archive finished session memory notes
---

# Retrospective

## Why

Goal 9B grew from 10 planned orders to 22 and ended after 15, with five replans, and the same causes came back: a
number that nobody calculated, a live check that came last. A lesson that stands only in a report is forgotten.
This skill makes a short check at the end of each order, so that the next plan starts from real numbers and a
repeated miss becomes a rule in the skill that a session reads at the right moment.

The numbers of one pull request are step 9 of `pr-handover`. This skill does not repeat that step. It checks the
row of the whole order and does what comes after it.

## When

Run steps 1 to 4 (step 3a when it applies) when the last pull request of the order is green and the row is written
(`pr-handover`, step 9),
**before the gate of that last commit**: a correction of the row or a new rule then goes into the same commit. Step 5 waits until the last merge. What the reviewer
session finds later goes into the first pull request of the next work. The same holds when the work is already
merged, or when an order has no pull request at all (Order 12 was only live runs).

For one pull request with nothing that step 3 calls a miss, do step 2, one sentence for the owner, step 3a if it
applies, and step 5. "Order" below also means a single issue.

## Steps

1. **Collect plan and result side by side.** Plan: the plan file, the body or the planning comment of the order's
   issue, the ledger `~/.cache/<session-topic>/` (it has the approval time), and the estimate columns of its row in
   `docs/ESTIMATE_ACTUALS.md`. Result: GitHub, git and the run logs, not your memory and not the session ledger
   alone.

   ```bash
   gh issue view <order issue> --json body,comments
   ```

   Give the `project-assistant` the plan file, the full list of leaf issues (also those added later) and the run logs:
   it fills in the table. You check the rows "Added" and "Cut or moved", because they need judgment.

   | Topic | Planned | Real | Source |
   |---|---|---|---|
   | Leaf issues, pull requests | | | |
   | Days (first pull request to last merge) | | | |
   | LLM run hours | | | |
   | Added after the plan was approved | | | |
   | Cut or moved, and where to | | | |

   Days count from the first pull request to the last merge. Work before the first pull request goes into the note.
   "Added" means new scope, not the fixes from a review. Each number has its source (issue, pull request, run log)
   or the mark "(unchecked)". Do not fill a gap with a guess, and do not write an estimate afterwards: "none" is
   the right value when no estimate existed.

2. **Check the row in `docs/ESTIMATE_ACTUALS.md`.** Step 9 of `pr-handover` writes it. Compare each value with your
   table and correct the row if it is wrong. The merge date of the last pull request is not known yet: the row says
   so, and the first pull request of the next work fills it in. The `project-assistant` also lists
   older rows with an open value or merge date and what GitHub gives now: check each value and let it fill them in.

3. **Name each miss and its cause.** A miss is a number outside the low-high range of its estimate (or off by more
   than 2x without a range), new scope after the approval, a serious defect that an earlier review step let
   through, or a rule that was not followed. Rank the misses by how far they are beyond their estimate (days, run
   hours or scope), largest first, and take the first five. Write one line for each: what, cause,
   evidence. "Took longer" is not a cause. Also name what went better than planned and why.

3a. **Ask the customers.** At the end of a goal, or of an order whose result a user can see (not a bug fix, a
   refactoring, a setup or a document), run the skill `customer-view` in the mode "retrospective", also when step 3
   found no miss. The table of step 1 and the misses of step 3 are sources for its sheet. The short part of its report
   goes into step 6. A product problem that came back is a recommendation to the owner there, not a rule in step 4. If
   this step does not apply, write "no customer view" and go on.

4. **Turn a repeated miss into a rule.** Search for the cause in the notes of `docs/ESTIMATE_ACTUALS.md`, in
   `docs/RETROSPECTIVE_2026.md`, in `.claude/skills/` and in the memory
   (`grep -ril <word> ~/.claude/projects/-home-beda-work-interlockSim/memory/`). It is the same miss when
   one rule would have stopped both.
   - **First time:** put it into the note column of the row. No rule yet.
   - **Second time:** a rule in the skill that owns the step (table), with the issue number as its evidence. If a
     test, a lint rule or a hook can check it, propose that to the owner instead, because a text can be forgotten.
   - **There is a rule and it was not followed:** do not write it again in other words. Find out why it did not work:
     wrong place, unclear, or not loaded. Change that.
   - A rule without evidence that nobody can name a use for goes out.

   | The miss is about | Owner of the rule | Who approves |
   |---|---|---|
   | Scope, size, time, owner decisions | `plan-session` | owner, through the pull request |
   | Prompts, tools, Koog, models, bars, campaign estimates | `agent-design` | `agent-architect` proposes, `traffic-simulation-expert` approves |
   | Machine state, start, resume and reading of live runs | `dispatcher-run` | `agent-architect` proposes, `traffic-simulation-expert` approves |
   | The customers: case, sheet, number of customers, use of the report | `customer-view` | `agent-architect` proposes, `traffic-simulation-expert` approves |
   | The election of issues: candidates, data sheet, grades, order | `issue-election` | `agent-architect` proposes, `traffic-simulation-expert` approves |
   | Security tests, secrecy, advisories | `penetration-test` | `agent-architect` proposes, `cyber-security-leader` approves |
   | Gate, push, links, CI, Sonar | `pr-handover` | owner, through the pull request |
   | Late review findings, threads | `pr-review`, `stack-review` | owner, through the pull request |
   | Disabled, skipped or empty tests: finding, sorting, converting | `disabled-tests` | owner, through the pull request |
   | What a role does; the rules for scripts (`python-developer`) | its file in `.claude/agents/` | `agent-architect` proposes, `traffic-simulation-expert` approves |
   | A rule for every session, a module fact | `CLAUDE.md`, the module guide | owner, through the pull request |

   `docs/RETROSPECTIVE_2026.md` is a closed record: do not edit it.

5. **Archive the finished notes (after the last merge).** The memory folder is
   `~/.claude/projects/-home-beda-work-interlockSim/memory/`, the archive is `memory-archive/` beside it. The memory
   folder stays flat; subfolders belong only in the archive. They are not
   in git, so the backup is the only way back. The `project-assistant` does this step in two calls: items 1 to 3 (backup
   and list, no note changes), and after the approval of item 4, items 5 to 7. You read the changed-text lines.
   1. `cp -aT` both folders to new folders: `~/.cache/<session-topic>/memory-before/` and
      `~/.cache/<session-topic>/archive-before/`. If one exists, take another name.
   2. Write the list: file, reason, and what holds the content now (skill with step, document, issue). A note can go
      when its work is merged or closed **and** nothing in it is open, or when a skill or document on `develop` holds
      its rule. Check the state on GitHub, not in the note. Look at the notes of this work first, then through
      `project_unmarked_index.md`.
   3. If a note holds a detail that no skill or document has, put the detail on the list, with the note that stays and takes it.
   4. Give the list to the `traffic-simulation-expert` (owner ruling in #1879). It checks for each note that
      nothing is open and that the named place holds the rule. Move only what it approves.
   5. Copy the approved details of item 3 first. Then move with `mv -n`, never delete and never change the meaning of a rule. Add one line per file to
      `memory-archive/INDEX.md`, in the table "Rules" (with what holds it now) or in the section "Project notes" (with
      its description), as the last line of that table or section, not of the file. The backup of item 1 stays the
      reference. If `diff -rq` shows that a note changed since then, make a new backup first and use it in item 7.
   6. Repair the links: a `[[name]]` or a file name of a moved note becomes `../memory-archive/<file>` (`grep -rn
      <file>`); a staying note that the moved note names becomes `../memory/<file>`. Take its line out of `MEMORY.md`
      or of `project_unmarked_index.md`. `MEMORY.md` stays under 6 KB.
   7. From the repository root, run the check until every count line starts with 0; the changed-text lines stay:
      read each one, and if the meaning of a rule changed, put the text back from the backup and make the change
      again through a pull request.
      `python3 .claude/skills/retrospective/memory_check.py <memory folder> ~/.cache/<session-topic>/memory-before`.

6. **Report to the owner.** The report of steps 1 to 4 (the table of step 1, the at-most-five misses with their
   causes, the short part of step 3a, and the new or changed rules) goes into the handover of the last pull request. The rest follows after
   step 5: the merge date, how many notes moved and how many stay, and the result of the memory check. Put the
   same text into a comment on the order's issue
   only if the approved plan names that comment; otherwise offer it.

## Keep this skill current

The evidence: the lessons table in `docs/RETROSPECTIVE_2026.md`, five replans in Goal 9B (#1434), and the memory
clean-up of #1877 (191 notes moved: 183 in the session, 8 after the merge, 0 lost;
`~/.cache/claude-setup-part2/LEDGER.md`). If two retrospectives in a row change nothing in a plan or a skill, this
skill is too long: ask the owner what to cut. Changes go through a pull request.

## Red flags

| Thought | What is true |
|---|---|
| "I remember how long it took" | Read the dates on GitHub. |
| "The estimate was wrong because the work was harder" | Name what was harder, and which step could have shown it. |
| "I write the lesson into the memory" | A rule that every session needs belongs into a skill. |
| "This happened once, I add a rule" | One line in the note column. A rule needs a second time. |
| "The note is old, so it can go" | Age is no reason. Is anything in it open? |
| "The note says DONE" | Check the issue and the pull request. |
