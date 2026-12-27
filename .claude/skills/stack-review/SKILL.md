---
name: stack-review
description: Use when a session is asked to review a GitHub stack of pull requests in interlockSim (a stack number, or several PRs that build on each other), or to rebase, gate and push the rows of a stack after a change in a lower row
---

# Stack review

## Why

In a stack, a fix in a low row moves every row above it. In 2026 one stack of 25 rows was rebased in full three
times. The review of one row is the job of `pr-review`. This skill holds only what a stack adds: the order,
the rebase, one gate pass per row, and notes that survive a compaction.

**One row at a time.** The rows above a changed row are rebased on this machine only. Each row is gated and
pushed when its turn comes. A gate takes about 13 minutes, so gating all rows above after each fix costs about 28
extra gates in a stack of 8 rows. This way it costs about 8.

## Before the first row (plan mode)

1. Create your own worktree under `.worktrees/`, and stay in it. Never use the main checkout: it belongs to the
   owner. One worktree is enough for the whole stack, because the `gh stack` commands switch branches in it.
   If another worktree holds a branch of the stack, ask its session to run `git checkout --detach` there.
2. `git config rerere.enabled true`, `git config remote.pushDefault origin`, then `gh stack checkout <stack>`
   and `gh stack view --short`. `⚠` means "needs rebase".
3. Show the owner a table, bottom to top: PR, branch, base, issue, open threads, CI, Sonar, head sha. Say which
   rows do not meet the start condition of `pr-review`. More than 8 rows: say so, the limit is 8.
4. Open the notes `~/.cache/stack-review-<stack>/progress.md` with this table. The head shas in it are the
   leases for the later pushes and the way back after a mistake.

After the plan is approved, work alone. The approval covers pushes to the branches of this stack.

## For each row, bottom to top

1. **Go to the row.** `gh stack bottom` first, later `gh stack up`. Check the branch name before you do
   anything. Do not switch branches and do not edit files while a gate runs in this worktree.

2. **Bring the row to the remote,** if the rebase of a lower row changed it (never needed for the bottom row, or
   when no lower row changed):
   - Gate: `scripts/gate.sh --row`, and `scripts/gate.sh` (full, with the Docker build) for the top row. The guard
     cannot see which row is the top one, so this is your job.
   - Push only this row, in a command of its own:
     `git push --force-with-lease=<branch>:<sha in the notes> origin <branch>`.
   - Wait for CI and for a new Sonar analysis (`pr-handover`, step 6).

3. **Check the start condition** of `pr-review` for the head that is on the remote now. It holds for every row,
   also after a rebase. If the row was red before you touched it, stop the campaign at this row and
   report: the build session makes it green. If your rebase or a fix of yours in a lower row made it red, you
   repair it.

4. **Run `pr-review`** for this PR. Its base is the branch of the row below. In its step 6, skip the
   rebase onto the base (this skill did it), and use the gate mode from step 2 here. A row with no finding
   needs no commit, no gate and no push.

5. **Rebase the rows above, on this machine only.** Do this if the row got a commit:
   `gh stack rebase --upstack --no-trunk`. `--no-trunk` keeps a newer `develop` out of the middle of the
   campaign. After a conflict: solve it, run the Gradle gate (`pr-handover`, step 2), then
   `gh stack rebase --continue`. `gh stack rebase --abort` restores all branches. Do not push the rows above
   now.
   On GitHub they are behind until their turn. That is expected.

6. **Write the notes:** PR, commits, threads, gate, CI, Sonar numbers, the new head sha on the remote, and "rows
   above rebased locally: yes or no". After a compaction, read the notes first and compare them with
   `gh stack view --json` and `git rev-parse origin/<branch>`.

## After the top row

1. `gh stack view --short` shows no `⚠`, and every local branch equals its `origin/` branch. If one does not,
   gate it and push it; when every row has a gate pass, `gh stack push` does all rows in one step.
2. Every PR shows only its own changes: `git diff --stat origin/<base>...origin/<branch>`.
3. Every row is green in CI and Sonar for its current head.
4. If a row touches `sim/`, `context/navigation/` or kDisco use: run `heavyTest` (`:core`, `:desktop-ui`,
   `:dispatcher-agent`) once, on the top branch.
5. Report: one line per PR (fixes, threads, CI, Sonar numbers), the `heavyTest` result, new issues, what is
   open and why. Merge order is bottom to top, and the owner does it.

## Commands

| Task | Command |
|---|---|
| Get and show the stack | `gh stack checkout <stack>`, `gh stack view --short`, `gh stack view --json` |
| Move | `gh stack bottom`, `gh stack up`, `gh stack down`, `gh stack top` |
| Rebase the rows above, no push | `gh stack rebase --upstack --no-trunk` |
| Push one row | `git push --force-with-lease=<branch>:<old sha> origin <branch>` |
| Push all rows, each with a gate pass | `gh stack push` |

Not used here:

- `gh stack sync`: it rebases and pushes in one step, so no row can pass the gate first. The guard blocks it.
- `gh stack merge`: owner-only, blocked.
- `gh stack submit`, `init`, `add`, `link`, `modify`, `unstack`: they change which PRs form the stack. A review does
  not do that. A stack that must change its shape is a question for the owner.

If `gh stack` cannot run (it asks a question when one trunk belongs to several stacks), do it by hand, row by
row upwards, with the old heads from the notes:
`git rebase --onto <row below> <old sha of the row below> <branch>`. `git range-diff` shows if a row
still holds the same patches.

## Load on CI

Start at most 4 CI runs at once. If a run hits the 45-minute job limit, go down to 3 for the later pushes:
parallel runs slow the runners down. One row at a time stays below this limit by itself; `gh stack push` at the
end does not when more than 4 rows changed, so push those rows in groups.

## When the stack changes under you

The build session or the owner can push or merge during the campaign. After a merge, GitHub rebases the rows
above and gives them new shas. Before each push, compare `git ls-remote origin <branch>` with the notes. If they
differ, do not force: fetch, find out who moved it, and take over the new head first.

## Keep this skill current

It replaces the prompt that the owner pasted for stacks #1238 to #1865. After each campaign, compare the number
of gates and of pushes with the number of rows. If rows were gated more than twice, find the cause and change the
step. A review step that you miss here belongs into `pr-review`. Changes go through a pull request.

## Red flags

| Thought | What is true |
|---|---|
| "I push all rows now, so GitHub looks clean" | Each push needs a gate and starts a CI run. Wait for the row's turn. |
| "The rebase had no conflict, so no gate is needed" | It is a new commit. The guard asks for its pass. |
| "The row above is green on GitHub, start the review" | Not if a lower row changed: that result is for the old commit. |
| "`develop` moved, I rebase the whole stack onto it" | Not in the middle. Ask the owner at the end. |
| "I review two rows in parallel to save time" | A fix in the lower one makes the work on the upper one stale. |
