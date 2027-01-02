---
name: pr-handover
description: Use when work on a branch in interlockSim is committed and must become a pull request, when you push or rebase a PR branch, when you link a PR to its issue or put it into a stack, or when you check that CI and SonarCloud are green before a handover to a reviewer session
---

# PR handover

## Why

The way from "the code is done" to "the PR is ready for review" has traps that cost the owner time in 2026:
a push without `ktlintCheck`, a fix that was never committed, a stacked PR that could not be linked to its
issue any more, "green" read from an old Sonar analysis. The push guard stops some of them. This skill holds
the order of the steps, because most of the traps are steps in the wrong order.

It is for the session that builds. The session that reviews uses `pr-review`, and that skill comes back here for
steps 2 to 4 and 6.

## Steps

1. **Check the commit, not only the files.** `git status --short` is empty, and
   `git diff --stat origin/<base>...HEAD` lists every file that you changed. An edit that is not committed passes a local build and is missing in the push.
   Commit messages say what changed and why. They do not mention lint fixes, and never say `[WIP]`.

2. **Rebase onto the newest base.** If the branch is already on GitHub, first write down
   `git rev-parse origin/<branch>`: this is the lease for step 4. Then `git fetch origin`. If the fetch moves
   `origin/<branch>`, another session pushed: stop and find out who. Check
   `git merge-base --is-ancestor origin/<base> HEAD`. If it fails, rebase:
   - The base only got new commits: `git rebase origin/<base>`.
   - The base is a stack row that was rewritten: `git rebase --onto <new parent> <old parent sha> <branch>`.
     A plain rebase replays the old commits of the parent and conflicts. The sign of a rewritten row:
     `git log origin/<base>..HEAD` shows commits that are not yours. The old parent sha is then the parent of
     your first own commit.
   - After a solved conflict, run the Gradle gate before `git rebase --continue`. `scripts/gate.sh` refuses a
     tree in the middle of a rebase; it runs on the final commit in step 3. Use one Bash call, because variables
     do not survive to the next one. No `clean`: it breaks other builds in the same tree.

     ```bash
     git add <solved files>
     set -a; source <main checkout>/.env; set +a
     JAVA_HOME=/usr/lib/jvm/java-25-openjdk ./gradlew build detekt ktlintCheck test integrationTest
     ```

3. **Run the gate after the last commit:** `scripts/gate.sh`; with `--row` only for a stack row that has a
   child. This holds for docs and test PRs too, because the guard asks for a pass of the exact commit.
   - Run it in the background with the output in a log file. Read the `gate: PASS` line, not the exit code of
     a pipe.
   - One failed test is a failed gate. Do not call it "only load" or "only a timeout": find the cause, or run
     the gate again alone on a clean tree and write down both results.
   - A golden test that fails, or a conflict in golden values, is a change of behaviour until the opposite is
     shown. Never record new values, and never pick one side of the conflict, only to make the gate pass. Find
     the commit that moved the values. The `traffic-simulation-expert` rules on it, and the PR text gives the
     reason for each changed value. This also holds for a stack row that changed only through a rebase.
   - The gate log is silent during a long test task. Look at `<module>/build/test-logs/<task>.log` too. If
     neither file grows for 15 minutes, stop the run that you started. Never stop a Gradle run that you did not
     start.

4. **Push in a command of its own.** `git push -u origin <branch>` the first time, `git push origin <branch>` for a new commit.
   After a rebase: `git push --force-with-lease=<branch>:<sha from step 2> origin <branch>`. The explicit sha
   matters: without it, a `git fetch` in between makes the lease accept work of another session. After each push,
   `git ls-remote origin refs/heads/<branch>` must show the sha of `git rev-parse HEAD`.

5. **Create the draft PR right after the first push, and link it, in this order.** GitHub makes the link only while the base is the default
   branch, and it locks the base as soon as the PR is in a stack.
   1. `gh pr create --draft --base develop --label <a,b> --milestone "<name>"`, with one line `Closes #N` per issue in
      the body. The PR carries every label and the milestone of the issues that it closes (no milestone there: none here;
      different ones: the milestone of the first `Closes` line that has one, and the PR text names the difference).
   2. Wait 5 seconds, then let the `project-assistant` run `check-pr` with the issues that this PR must close. Fix each
      gap before the base changes; labels and milestone with `gh pr edit <N> --add-label <a,b> --milestone "<name>"`.
   3. Only if the real base is another branch: `gh pr edit <N> --base <real base>`. The link stays.
   4. If the base is the branch of another open PR, the two form a stack:
      `gh stack link --base <base of the bottom row> <PR> <PR> ...`, bottom to top. To add to an existing stack:
      `gh stack link <stack number> <PR>`. Without `--base` the bottom PR of a new stack goes to `develop`: check
      its `baseRefName`. Use PR numbers: the guard blocks branch names, because the command pushes them.

   `Part of #N` makes no link. If the PR does only a part of an issue, first move the rest into a new issue
   (labels, milestone and sub-issue link like the old one), and cut the old issue down to what this PR does. Then
   the PR closes the old issue in full.
   The link is the job of this session, also for a PR that one of its agents opened.

6. **Wait until the remote is green.** All of these must hold for the head commit of the PR:
   - **CI:** the run of the Gradle build workflow for this head sha ended with `success`:
     `gh run list --workflow gradle-build.yml --commit <sha> --json conclusion,updatedAt`. `gh pr checks <N>`
     lists the CI checks. A Copilot review is not one of them: it arrives as review threads, which `pr-review`
     step 3 reads. Do not wait for a Copilot run. An empty list is not green: right after a push, a wait
     loop on `gh pr checks` took a list without checks for green (stack #1888). It must see the finished
     run of this head sha.
   - **A new Sonar analysis.** Sonar starts only after a successful CI run. The analysis is new when its
     `analysisDate` is later than the end of that CI run, and no CI run of an older commit of this PR ended in
     between. If one did (a rerun, for example), this timestamp check proves nothing: the analysis you see can
     belong to that older commit. Find the run in `gh run list --workflow sonarqube.yml` that started right
     after the CI run of this head, and read its log: the scan step prints `PR analysis mode: PR #<N>
     (<head branch> → <base>)`. Do not compare the commit sha: Sonar shows the sha of the default branch there.
   - **Gate status `OK`.** `NONE` means that there is no analysis, and then "0 issues" proves nothing. This
     happens when the PR did not exist yet when CI ended: `gh run rerun <run id>`, and Sonar follows.
   - **0 open issues and 0 hotspots to review.** The gate can be `OK` with an open issue.
   - **New coverage at least 80 %, new duplication at most 3 %.** The Sonar gate checks both and fails
     (#1981: 72.9 %). A dialog or window that has only a GUI test by hand counts as not covered: write its
     test before the push. An
     empty `measures` list means that the PR has no new code that Sonar measures: that is fine. The value is in
     `periods[0].value`.

   The API answers without a login:

   ```bash
   S=https://sonarcloud.io/api; K=bedaHovorka_interlockSim; N=<PR>
   curl -s "$S/project_pull_requests/list?project=$K"        # analysisDate
   curl -s "$S/qualitygates/project_status?projectKey=$K&pullRequest=$N"
   curl -s "$S/issues/search?componentKeys=$K&pullRequest=$N&resolved=false&ps=100"
   curl -s "$S/hotspots/search?projectKey=$K&pullRequest=$N&status=TO_REVIEW"
   curl -s "$S/measures/component?component=$K&pullRequest=$N&metricKeys=new_coverage,new_duplicated_lines_density"
   ```

7. **If the remote is red, find out why first.**
   - The code: reproduce the failing step on this machine, fix it, and go back to step 1.
   - Not the code (HTTP 429 from Maven Central, a runner that was lost, the 45-minute job limit): wait until
     the cause is gone, then `gh run rerun <run id> --failed`. A job that hangs: `gh run cancel <run id>` first.
     A red run without a test result is a missing
     result, not a pass.

8. **Hand over.** First do step 9, if it applies to this PR. The secrecy rule of the skill `penetration-test` covers
   the commit messages, the PR text and this file. Write the message for the squash merge into
   `~/Desktop/<PR number>.txt`: the title, what changed and why, and the `Closes` lines of the PR text. It has
   no `Co-Authored-By:`, `Claude-Session:` or other trailer lines (owner, 2027-01-01); the commits on the branch keep
   theirs. One file per PR, also in a stack. On a rebase or a new handover of the same PR,
   update the file that the earlier handover made (a reviewer session updates it after its commits, `pr-review`,
   step 9). Do not overwrite a file that this work did not create. The PR text says what changed, what was checked with its numbers, what is not done, the
   answer of the skill `heavy-tests` (the result, "not needed", or "needed, not run"), and "needs a reviewer session before the merge". Role reviews inside the build session do not replace that session. Always
   run `git checkout --detach` in your worktree at the end, so that the reviewer session can take the branch. If
   one runs (`ListAgents`), send it the PR number and the head sha. After that, do not push to the PR. A later finding goes into a PR comment. The owner merges.

9. **Write the real numbers (after step 6 is green, before step 8).** This is for the last PR of an order, or the only PR
   of an issue with a row in `docs/ESTIMATE_ACTUALS.md`. The `project-assistant` fills in the row up to the handover, and
   the merge date stays open.
   - Read the row, do steps 1 to 4 of `retrospective` (step 3a when it applies), and commit both as the last commit of
     this PR. Then
     steps 2 to 4 and 6 again: this commit needs its own gate, push, CI and Sonar analysis. It holds no fix for a red
     CI or Sonar: that comes before it, in a commit of its own. If this commit turns red, a fix commit follows, and the
     row changes only if a number in it is now wrong.
   - In a stack, only the top row gets this commit, when all rows are green: then no other row has to move. If the rows
     merge into a collecting PR, that PR gets it, after its rows are merged.

## Keep this skill current

The evidence: a push without lint (#847), a PR stacked before its link (#1252, #1253, #1698), a bottom row on
`develop` (PR #1557, stack #1563 unstacked on 2026-12-03), a green gate with open issues (#1550, #1555). When a
handover goes wrong in a way that no step covers, add the step with the PR number. When the guard or
`scripts/gate.sh` starts to enforce a step, cut the text here to one line. `pr-review` and `stack-review` name
the steps of this one by number, so renumbering a step needs a check of those two. Changes go through a pull request.

## Red flags

| Thought | What is true |
|---|---|
| "The gate passed before my last small commit" | The pass belongs to a commit. Run the gate again. |
| "It is only a docs PR, the gate is not needed" | The guard asks for a pass for every commit that is pushed. |
| "I stack it now and link the issue later" | The base of a stacked PR is locked. Only the owner could link it by hand. |
| "The Sonar gate is OK, so the PR is clean" | Read the issue list too, and check that the analysis is new. |
| "CI is red, but it is just the network" | Then there is no result yet. Rerun it and wait. |
| "The guard blocks this, so I do it another way" | Read its reason. An owner-only action goes to the owner. |
