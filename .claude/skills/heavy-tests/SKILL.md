---
name: heavy-tests
description: Use when you must decide if the heavy tests of interlockSim (Gradle task heavyTest) are needed for a change, when you run them or read their result, when one failed, or when the kDisco session asks for a run against a kDisco snapshot before a merge to its main
---

# Heavy tests

## Why

Heavy tests (JUnit tag `heavy-test`) repeat a simulation up to 1000 times to find deadlocks, races and results that
differ from run to run. They never run in CI or in the gate, so nobody sees it when they are forgotten. This skill
holds how to run them. **When** a run is needed stands in the `CLAUDE.md` files, because a case belongs to its code.

## Calls

| Call | What it does |
|---|---|
| no argument | Checks the changed files against the cases and runs the modules that need it. If none does, it says so with the reason |
| `all` | Runs `:core`, `:desktop-ui` and `:dispatcher-agent`, without the check |
| `<module>`, for example `core` | Checks only the cases of that module and the root cases, and runs only that module. It names the other modules that the change also needs |
| `<module> all` | Runs that module, without the check |
| `kdisco <version> <kDisco sha> <hash file> [<branch>] [<mode>]` | Runs against a kDisco snapshot, see below. Default branch `develop`, default mode `all`; a mode is one of the calls above |

## 1. Check if a run is needed

Not for `all`. The check works on any tree, also with changes that are not committed.

1. List the changed files:

   ```bash
   base=$(git merge-base origin/<base branch> HEAD)   # develop; for a stack row, the branch of its parent
   git diff --name-only "$base"; git ls-files --others --exclude-standard
   ```

2. Read the cases: root `CLAUDE.md`, "Tests", and "When heavy tests are needed" in `core/CLAUDE.md`,
   `desktop-ui/CLAUDE.md` and `dispatcher-agent/CLAUDE.md`. Read the diff too, not only the paths: a change of a comment
   or a log text in `sim/` needs no run.
3. A root case needs all three modules. A case of a module guide needs the modules that the guide names there.
4. Not every case is in a diff. If you chase an intermittent failure, say so when you call the skill.
5. Answer with one line per module: needed or not, the case, and the file that hit it. If you are not sure, it is needed.

## 2. Conditions for a run

They hold for every call.

- **A commit.** Commit first: a result belongs to a sha. Use your own worktree, never the main checkout of the owner.
- **A free machine.** No live LLM campaign, no gate, no second heavy run. Look first:
  `pgrep -af 'interlockSim[.]jar|gradle-wrapper[.]jar|docker.*build'`. A process of the owner has priority: wait for its end.
- **Tell the others.** Send "busy: heavy tests, about <minutes>" to the sessions on this machine (`ListAgents`), and "free" at the
  end. The kDisco session starts no Gradle run in between.
- **Hands off the worktree.** Do not edit files or switch branches while it runs. An edit of a `.kt` file starts a second
  Gradle build through the ktlint hook. A push of the same commit is allowed, and does not wait for the result.
- **No plan needed.** A run uses no LLM. The rule about approved hours is only for live LLM runs.

## 3. Run

In the background, with a log file. About 15 minutes for all three modules, about 14 for `:core` alone.

```bash
export JAVA_HOME=/usr/lib/jvm/java-25-openjdk
set -a; source <main checkout>/.env; set +a
date +%s > <folder>/start
./gradlew :core:heavyTest --rerun :desktop-ui:heavyTest --rerun :dispatcher-agent:heavyTest --rerun --continue \
  > <folder>/heavy.log 2>&1; echo "exit $?" >> <folder>/heavy.log
```

- For one module, keep only its task. `--rerun` belongs to the task before it, so each task needs its own. Without it, Gradle
  can answer with an old result from the build cache.
- `--continue` runs the other modules after a failure. The build still ends red.
- Do not stop a healthy run. `:core:heavyTest` stops itself after 30 minutes (`timeout` in `core/build.gradle.kts`); the two
  others have no such limit. If neither `heavy.log` nor a `<module>/build/test-logs/heavyTest.log` grows for 15 minutes, stop the
  run that you started, by its process id, and treat it as a hang: that is a failure.

## 4. Read the result

- `heavy.log` ends with `BUILD SUCCESSFUL` and `exit 0`.
- Count tests, failures, errors and skipped in `<module>/build/test-results/heavyTest/*.xml`. Every file must be newer than
  `start`: after a compile error the old files are still there. Each test with its result is in
  `<module>/build/test-logs/heavyTest.log`.
- Compare the counts with the last known numbers: 2461 (`:core`), 355 (`:desktop-ui`), 1020 (`:dispatcher-agent`) on `develop` at
  `a5b1b51aa`, 2026-12-31. Fewer tests without a reason in the diff is not a pass.
- A run with a filter (`--tests`) proves only that test. Before the next gate in the same worktree, run the task once without it.

**Report:** verdict (passed, failed, or not run with the reason), sha, modules with the case that needed them, tests / failed / skipped
and duration per module, and these limits: JVM only, `:fast-sim` is not covered; `ExitCalibrationRowsTest` and
`PrahaPeakControlArmMeasurementTest` write numbers but do not judge them, so a pass says nothing about these numbers.

## 5. After a failure

1. A failed heavy test is a finding. The work is not done until it is solved.
2. Find the cause with the `traffic-simulation-expert`. Keep the XML and the log before the next run overwrites them.
3. Do not call it flaky, "only load" or "only a timeout" without a run of the same test on the base that fails in the same way:
   `./gradlew :<module>:heavyTest --rerun --tests '<class>'` in a second worktree.
4. If the base fails too, the failure is older than the change: it gets its own issue and stands in the first line of the report.
5. A different golden value or a different result between two runs is a change of behaviour. Never record new values to get a pass.
6. After the fix, run the module again in full on the new commit.

For a stack, `stack-review` finds the row that broke it.

## Run against a kDisco snapshot

The kDisco session asks for this before a merge to its `main`, when its change touches the library or its build (kdisco#99). It
publishes the snapshot into `mavenLocal()` and sends the call. An interlockSim session runs it. If none is open, the
kDisco session asks the owner to open one. This session never reads or builds kDisco itself.

`<hash file>` is the output of `sha256sum`, with absolute paths, for these files in `~/.m2/repository/cz/ksimulantenbande/kdisco/`:
the `.module` file of `kdisco-core`, and the jar and the `.module` file of `kdisco-core-jvm`.

1. **Refuse the call** and say why, if:
   - the version does not contain the first 8 or more characters of the kDisco sha. A version without it can be overwritten;
   - the version equals `kdiscoVersion` in `gradle.properties`;
   - the hash file misses one of the three files, or `sha256sum -c <hash file>` fails.
2. Make a fresh worktree of the application branch: `git worktree add --detach .worktrees/kdisco-<sha8> origin/<branch>`.
3. **Prove the version before the run.** With `JAVA_HOME` and `.env` as in part 3:

   ```bash
   ./gradlew -q --no-configuration-cache -I <this folder>/resolved-kdisco.init.gradle.kts \
     :core:resolvedKdisco :desktop-ui:resolvedKdisco :dispatcher-agent:resolvedKdisco -PkdiscoVersion=<version>
   ```

   Each module must print the jar of the hash file, under `~/.m2`. Any other path or version, or an error, stops the call.
4. Run part 3 with `-PkdiscoVersion=<version>` added. Commit nothing.
5. Run `sha256sum -c <hash file>` again. A difference means that somebody published during the run: the result is void.
6. If a test fails, run it once more in the same worktree without `-PkdiscoVersion`. If it passes there, the snapshot is the
   likely cause, and the kDisco session gets the finding. If it fails too, it is ours.
7. **Answer the kDisco session** with the report of part 4, and also: kDisco sha and version, the hash table, the `KDISCO` lines,
   application branch and sha, mode, JDK, command, paths and times of the XML files, and the result of step 6. More limits: linuxX64
   and JS of kDisco are not tested here, name its own CI run on the same sha for them; benchmarks are not covered;
   `KDISCO_VERSION` in replay headers still names the pinned version.
8. Remove the worktree after the kDisco session has confirmed the report.

## Keep this skill current

Update the counts and the times when a run on `develop` shows new ones. If a heavy test finds a fault that the cases did not ask a run
for, add the case to the `CLAUDE.md` of the module, with the issue number. Changes go through a pull request.

## Red flags

| Thought | What is true |
|---|---|
| "`BUILD SUCCESSFUL` in 20 seconds, good" | Old result from the cache. Use `--rerun` and check the times. |
| "The gate is green, so the heavy tests are fine" | The gate never runs them. |
| "It failed once and passed once, so it is load" | That is what a race looks like. Go to part 5. |
| "The snapshot tests are green, so the snapshot was used" | Only the `KDISCO` lines and the hashes prove that. |
