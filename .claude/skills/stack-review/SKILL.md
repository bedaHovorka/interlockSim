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
pushed when its turn comes. With a fix in each row of a stack of 8, gating all rows above after each fix costs 28 extra
gates of about 13 minutes. This way it costs 7: one more for each row that was rebased.

## Plan (plan mode, read-only)

1. Build a table, bottom to top: PR, branch, base, issue, open threads, CI, Sonar, head sha. Source:
   `gh pr list --json number,headRefName,baseRefName,headRefOid`, `git ls-remote origin <branch>`, the open threads
   as in `pr-review`, step 3, then the checks of `pr-handover`, step 6.
2. Show the owner the table, and say:
   - which rows do not meet the start condition of `pr-review`, and if there are more than 8 rows (the limit is 8);
   - if `develop` (or another trunk) moved, or a row is behind the row below: should the whole stack be rebased
     first, or stay on its old base? Recommend the rebase if the trunk moved in `sim/`, `context/navigation/` or
     the kDisco version: without it, the gates do not cover the combination that gets merged;
   - the time: a row with a fix costs up to two gates, and two CI runs if you push before the review. A CI run
     takes 25 to 40 minutes, and Sonar comes after it. Stack #1888 (3 rows, a fix in each) took 2.4 hours.

The approval covers pushes to the branches of this stack. Then work alone.

## Set up (after the approval)

1. Create your own worktree:
   `git -C <main checkout> worktree add --detach .worktrees/<name> origin/<trunk>`, and stay in it. Never
   use the main checkout: it belongs to the owner. One worktree is enough for the whole stack, because the
   `gh stack` commands switch branches in it. If another worktree holds a branch of the stack, free it as in
   step 1 of `pr-review`: `gh stack up` does not move to such a branch, it prints a note and stays.
2. `git config rerere.enabled true` writes the shared config of the repo (there is no per-worktree config), so
   the main checkout and every worktree read it too; the value is already on, the line is only insurance. Do not
   set `remote.pushDefault`: every push of this skill names `origin`. Then `git switch <branch of the bottom row>`,
   because `gh stack checkout` refuses on a detached `HEAD`, then `gh stack checkout <stack>` and
   `gh stack view --short`. `⚠` means "needs rebase".
3. Open the notes `~/.cache/stack-review-<stack>/progress.md` with the table. The head shas in it are the leases
   for the later pushes and the way back after a mistake.
4. Only if the owner chose a rebase first: `gh stack rebase` moves the whole stack onto the trunk, on this
   machine only. If only the rows were behind each other, go to the lowest row that is out of step and use
   `gh stack rebase --upstack --no-trunk`. Conflicts: as in row step 6. Push nothing now. Write into the notes
   which rows changed. Each of them, also the bottom row, goes through step 3 below.

## For each row, bottom to top

1. **Go to the row.** `gh stack bottom` first, later `gh stack up`. Check the branch name before you do
   anything. Do not switch branches and do not edit files while a gate runs in this worktree.

2. **Check the state before the campaign.** If the table says that this row was red before you touched it, stop
   here, push nothing, and report: the build session makes it green.

3. **Bring the row to the remote,** if its local head differs from `origin/<branch>` because of a rebase, in the
   set-up or after a fix in a lower row. If the two are equal, skip this step:
   - Gate: `scripts/gate.sh --row`, and `scripts/gate.sh` (full, with the Docker build) for the top row. The guard
     cannot see which row is the top one, so this is your job.
   - Push only this row, in a command of its own:
     `git push --force-with-lease=<branch>:<sha in the notes> origin <branch>`.
   - Wait for CI and for a new Sonar analysis (`pr-handover`, step 6).

4. **Check the start condition** of `pr-review` for the head that is on the remote now. It holds for every row,
   also after a rebase. If your rebase or a fix of yours in a lower row made the row red, you repair it.
   Two exceptions save about 30 minutes each (stack #1888), for a row that was green before your rebase:
   - The read-only role reviews can run during the gate and CI of this row. If they find something before the push,
     fix it first: one push and one CI run are enough. Edit no file in this worktree while the gate runs.
   - You need not wait for CI of the row below if that row is reviewed and its last commit has a gate pass. If that
     CI then goes red, this row needs one more gate and CI run.
   Threads get their answers, and the row counts as done, only after CI and Sonar are green.

5. **Run `pr-review`** for this PR, in this worktree. Its base is the branch of the row below. Two differences:
   in its step 1, create no worktree, only check that `HEAD` equals `origin/<branch>`; in its step 6, skip the
   rebase and use the gate mode from step 3 here. A row with no finding needs nothing more.

6. **Rebase the rows above, on this machine only.** Do this if the row got a commit:
   `gh stack rebase --upstack --no-trunk`. `--no-trunk` keeps a newer `develop` out of the middle of the
   campaign. After a conflict: solve it, `git add` and the Gradle gate as in `pr-handover`, step 2, then
   `gh stack rebase --continue`. It ends on the row where you started. `gh stack rebase --abort` restores all
   branches. Do not push the rows above now. On GitHub they are behind until their turn. That is expected.

7. **Write the notes:** PR, commits, threads, gate, CI, Sonar numbers, the new head sha on the remote, and "rows
   above rebased locally: yes or no". After a compaction, read the notes first and compare them with
   `gh stack view --json` and `git rev-parse origin/<branch>`.

## After the top row

1. Every local branch equals its `origin/` branch. If one does not, treat it as in row step 3.
   `gh stack view --short` shows no `⚠` between two rows. On the bottom row it only says that the trunk moved.
2. Every PR shows only its own changes: `git diff --stat origin/<base>...origin/<branch>`.
3. Every row is green in CI and Sonar for its current head.
4. Call the skill `heavy-tests` once, on the top branch, with the trunk as the base branch, so that it checks the changes
   of all rows. If it fails, the stack is not done. Run the failed test on lower rows
   until you find the first row that fails, fix it there, and go through "For each row" again from that row.
   Then call the skill `heavy-tests` again on the new top. If the bottom row fails too, run the test on the trunk: a failure
   that is there already gets its own issue and goes into the first line of the report.
5. Report: the trunk sha, one line per PR (fixes, threads, CI, Sonar numbers), the `heavyTest` result, new issues, what is
   open and why. Merge order is bottom to top, and the owner does it.
   Security: the secrecy rule of the skill `penetration-test` holds for this report and for the notes. A veto of the
   `cyber-security-leader` names the lowest row that must not merge; all rows above it wait too.

## Commands

| Task | Command |
|---|---|
| Get and show the stack | `gh stack checkout <stack>`, `gh stack view --short`, `gh stack view --json` |
| Move | `gh stack bottom`, `gh stack up`, `gh stack down`, `gh stack top` |
| Rebase the rows above, no push | `gh stack rebase --upstack --no-trunk` |
| Push one row | `git push --force-with-lease=<branch>:<old sha> origin <branch>` |

Not used here:

- `gh stack sync`: it rebases and pushes in one step, so no row can pass the gate first. The guard blocks it.
- `gh stack push`: it pushes all open rows at once, so the guard asks for a gate pass of each. Push each row by its
  name when its turn comes.
- `gh stack merge`: owner-only, blocked.
- `gh stack submit`, `init`, `add`, `link`, `modify`, `unstack`: they change which PRs form the stack. A review does
  not do that. A stack that must change its shape is a question for the owner.
- The personal skill `rebasing-open-pr-branches`: it rebases a whole stack onto its trunk. That is not a review.

If `gh stack` cannot run (it asks a question when one trunk belongs to several stacks), do it by hand, row by
row upwards, with the old heads from the notes:
`git rebase --onto <row below> <old sha of the row below> <branch>`. `git range-diff` shows if a row
still holds the same patches.

## Load on CI

Start at most 4 CI runs at once, and at most 3 after a run hit the 45-minute job limit: parallel runs slow the
runners down. Count the runs of other sessions too
(`gh run list --status in_progress`).

## When the stack changes under you

The build session or the owner can push or merge during the campaign. After a merge, GitHub rebases the rows
above and gives them new shas. Before each push, compare `git ls-remote origin <branch>` with the notes. If they
differ, do not force: fetch, find out who moved it, and take over the new head first.

## Keep this skill current

It replaces the prompt that the owner pasted for stacks #1238 to #1865. After each campaign, compare the number
of gates and of pushes with the number of rows. If rows were gated more than twice, find the cause and change the
step. A review step that you miss here belongs into `pr-review`. The other two skills name the steps of this one
by number, so renumbering a step needs a check of `pr-handover` and `pr-review`. Changes go through a pull request.

## Red flags

| Thought | What is true |
|---|---|
| "I push all rows now, so GitHub looks clean" | Each push needs a gate and starts a CI run. A row's turn comes when the row below is reviewed, has its last commit and a gate pass (row step 4). |
| "The rebase had no conflict, so no gate is needed" | It is a new commit. The guard asks for its pass. |
| "The row above is green on GitHub, start the review" | Not if a lower row changed: that result is for the old commit. |
| "`develop` moved, I rebase the whole stack onto it" | Not in the middle. The plan decided it; say it in the report. |
| "I review two rows in parallel to save time" | A fix in the lower one makes the work on the upper one stale. Start the upper one when the lower one has its last commit. |
