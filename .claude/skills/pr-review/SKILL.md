---
name: pr-review
description: Use when a session is asked to review one pull request of interlockSim, to resolve its review threads (Copilot, owner, other sessions), or to fix its SonarCloud findings before the owner merges it; also for each row of a stack, called by stack-review
---

# PR review

## Why

Every PR gets a reviewer session before the owner merges it, because the session that built the code reads it
with the same assumptions that produced it. This session reviews **and fixes**: it hands the owner a PR with no
open finding, not a list of remarks. For a whole stack, start with `stack-review`; it calls this skill per row.

## Start condition

CI is green and the Sonar gate status is `OK` in a new analysis, both for the head commit of the PR. Check only
these three points of step 6 in `pr-handover`. Open Sonar issues or hotspots are no reason to stop: step 5 here
fixes them.

If they are not green, stop. Change nothing. Tell the build session (`ListAgents`, `SendMessage`) or, if none
runs, the owner, what is red. The build session makes it green first. A review on a red PR mixes two kinds of
fixes, and nobody knows later which change repaired what. For a row of a stack, `stack-review`, row step 4, names
two exceptions.

## Steps

1. **Take the PR.** Read the PR text, and its issue with all comments (`gh issue view <number> --json body,comments`)
   and boxes: owner decisions can stand in a comment. `git fetch origin`, then create your own
   worktree under `.worktrees/` of the main checkout, on the remote head. Run `git -C <main checkout> ...`: a
   relative `.worktrees/` path from your own worktree would nest the new one inside it:
   - The branch does not exist on this machine:
     `git -C <main checkout> worktree add -b <branch> .worktrees/<name> origin/<branch>`.
   - It exists and equals `origin/<branch>`: `git -C <main checkout> worktree add .worktrees/<name> <branch>`.
   - It exists and differs: ask the session that owns it. An old copy is not the PR: a review of a stale one
     called a real defect false (#853).
   - Another worktree holds it: ask its session to run `git checkout --detach` there. If that session no longer
     runs and `git -C <worktree> status --short` is empty, run it yourself.

   Note the head sha.

2. **Review only the PR's own change:** `git diff origin/<base>...HEAD`, not against `develop` when the base is
   another branch.
   - Run `superpowers:requesting-code-review` with the issue and all its comments as the requirement,
     `git merge-base origin/<base> HEAD` as the base sha, and the worktree path. Do not tell the reviewer your own
     opinion.
   - Call the role agents that own the changed code. Give them the worktree path and the diff range, not a
     summary. Tell each one that it is read-only: it reports, and this session makes the fixes.

   | Changed | Agent |
   |---|---|
   | `sim/`, `context/navigation/`, event timing, physics, path discovery and reservation, kDisco use, a changed golden value or event hash | `traffic-simulation-expert` |
   | Other Kotlin code, build scripts, CI files, Docker, settings, skills | `kotlin-tech-lead` |
   | Python and Bash scripts | `kotlin-tech-lead`; for `.claude/hooks/` and `scripts/gate.sh` then `traffic-simulation-expert` approves |
   | Layouts (XML), interlocking rules, dispatcher behaviour, `docs/RAILWAY_KNOWLEDGE.md`, `docs/CZECH_RAILWAY_TERMINOLOGY.md` | `railway-civil-engineer` |
   | Prompts, tools, Koog, Ollama | `agent-architect` |
   | `TEAM.md`, agent files, skills `agent-design`, `dispatcher-run`, `customer-view`, `issue-election`, `llm-bugfix` and `gui-acceptance` (without its script, its test, and the positions in its section "Where things are") | `agent-architect`, then `traffic-simulation-expert` approves |
   | The skill `penetration-test` | `agent-architect`, then `cyber-security-leader` approves |
   | GUI, or a new or changed Python or Bash script | `qa-engineer` |
   | CI files, Docker, `.claude/hooks/`, settings, dependencies, network code; what input a program accepts; what a session, an agent or a tool can do | `cyber-security-leader`, as "look at a pull request": no testers, and a further call only to check a fix of a hole. If it returns a test order, use the skill `penetration-test`. It comes on top of the row that owns the code |
   | Code that the Java version also had, null safety | `java-senior-dev` |

3. **Read every open review thread.** An open thread is never too old to decide, also one that a push made
   outdated. Put the query into a file outside the worktree, with an absolute path (a new file in it makes the
   gate refuse, and a relative path breaks when the shell comes back in another directory); a long query on the
   command line fails:

   ```graphql
   query($n: Int!) { repository(owner: "bedaHovorka", name: "interlockSim") { pullRequest(number: $n) {
     reviewThreads(first: 100) { pageInfo { hasNextPage } nodes { id isResolved isOutdated path line
       comments(first: 20) { nodes { author { login } body } } } } } } }
   ```

   `gh api graphql -F query=@<absolute path> -F n=<PR>`. If `hasNextPage` is true, or a thread has 20 comments, get
   the rest too (`pageInfo { hasNextPage endCursor }` and `after:`): an open thread or the last answer can be there.
   Read the normal PR comments too
   (`gh pr view <PR> --comments`).

4. **Decide each finding in the code,** the ones of the agents and the ones in the threads. Use
   `superpowers:receiving-code-review`.
   - Right: fix it, and add or change a test that fails without the fix. For a Python or Bash script the
     `python-developer` does both.
   - The PR has a live retest, and a fix (also a Sonar fix of step 5) or a rebase touches the code between the
     simulation and the model: check it with `llm-bugfix`, end of step 6, before the push. If it would end the retest,
     do not make it alone: decide with the build session, or with the owner if none runs.
   - Wrong: say why, with the place in the code (symbol name) that shows it.
   - Right, but large or not part of this PR: first prove it in the code or in a result file, also if another session
     or agent reported it. The read-only seats reported in the review of #1991 that a test never runs, and nobody had
     looked at the results, where its 9 tests
     stood. Then search for an existing issue, else file one with labels, milestone and parent. If the existing issue has an open PR, write a comment and do not edit it. A small thing is fixed
     here, not filed.
   - Security: the secrecy rule of the skill `penetration-test` comes before steps 4, 6, 7 and 9 here. An open hole goes into
     a draft advisory, not into an issue, a thread, a commit message or the report. Do not fix it in this PR, also if it is
     small, unless this PR makes it worse.
   - Two agents disagree: the arbitration rule of `TEAM.md`. A question of scope goes to the owner.

5. **Fix the Sonar findings of the PR,** also when the gate is `OK`.
   - New issues and hotspots: fix them in the code. Mark one as false positive only with a written reason, and
     name it in the report.
   - Coverage value under 80 %, or a changed branch with no test (no value at all is fine): use `superpowers:brainstorming` to find
     tests that check behaviour. The role agent that owns the code answers its questions, not the owner. An
     `inline fun` can show as not covered although tests run it.
   - Duplication: use `/simplify`. It also looks for a helper that exists already. Not in `sim/` or
     `context/navigation/`: there, ask the `traffic-simulation-expert` first (`core/CLAUDE.md`, "sim/ Package
     Rules (Critical)").

6. **Commit, gate, push, wait.** Put the fixes into a new commit; do not amend commits that were reviewed.
   If the commit changes production code in `sim/` or `context/navigation/`, or how `:core` uses kDisco, or
   `.claude/hooks/` or `scripts/gate.sh`, give its diff to the `traffic-simulation-expert` before the gate; a
   plain script fix goes to the `kotlin-tech-lead` first, and a hooks or `gate.sh` diff goes on to the expert
   after the tech lead. The gate starts only after the approval. Then
   steps 2 to 4 and 6 of `pr-handover`: rebase, gate, push, CI, new Sonar analysis. If something is red now, it is
   yours to fix. No fix: no commit, no gate and no push. For a stack row, `stack-review` says which gate mode and which rebase to use.

7. **Answer and resolve the threads after the push,** with the sha of the fix.
   Put these into files too; `-F` fills the variables.

   ```graphql
   mutation($id: ID!, $body: String!) { addPullRequestReviewThreadReply(input: {
     pullRequestReviewThreadId: $id, body: $body}) { comment { id } } }
   mutation($id: ID!) { resolveReviewThread(input: {threadId: $id}) { thread { isResolved } } }
   ```

   Threads that the owner opened get an answer and stay open: the owner resolves them.
   Read the threads once more. A push can bring new ones.

8. **End.** The review is done when no finding and no thread is unanswered, CI is green, Sonar is green on a new
   analysis for the last head, and the answer of the skill `heavy-tests` for that head is a pass or "not needed"
   (for a stack row,
   `stack-review` checks that at the end). A second Copilot run is not a condition. If Copilot comments again before
   the end, treat it as step 3.

9. **Report** in one PR comment and to the session or owner that asked: head sha, what was fixed, findings that
   were wrong and why, threads (answered, resolved, left for the owner), CI, Sonar numbers (issues, coverage,
   duplication), new issues, what is open. If something is not green, say it in the first line.
   If the `cyber-security-leader` looked at the PR, add the fixed line of the skill `penetration-test`, and with an open veto
   its first line. Tell the owner in your session what the leader found, also if it is nothing. An open veto
   goes to the owner at once, and the review does not end before it is lifted or overruled.
   If the review added commits, update `~/Desktop/<PR number>.txt` (`pr-handover`, step 8) so that it matches the head.

Do not merge, close or mark the PR ready.

**heavyTest.** Call the skill `heavy-tests` without an argument on the last head, before the report. The push does not
wait for the run, but the end of the review does. A failure is a finding: after the fix, go back to step 6. For a stack
row, `stack-review` runs it once on the top row instead.

## Keep this skill current

After each review, ask which finding came late: from the owner, from Copilot, or after the merge. If a step
here had to find it and did not, change that step and name the PR. If a kind of finding shows up in every
review, it belongs into detekt, a hook or an agent file, not into this text. The other two skills name the
steps of this one by number, so renumbering a step needs a check of `pr-handover` and `stack-review`. Changes
go through a pull request.

## Red flags

| Thought | What is true |
|---|---|
| "CI is red, but I can fix it while I review" | Stop and report. The build session makes it green first. |
| "This thread is outdated, skip it" | Outdated means that the line moved. Check the point in the code. |
| "Copilot said it, so I change it" | Check it first. A wrong finding gets a reason, not a change. |
| "The reviewer found nothing, so I am done" | Threads, Sonar issues, coverage and duplication are separate steps. |
| "Coverage is 79 %, one more assert will do" | A test must fail when the behaviour breaks. |
| "I wait for Copilot to run again" | It is not a condition. Finish when step 8 holds. |
