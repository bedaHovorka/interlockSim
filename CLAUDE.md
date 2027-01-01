# CLAUDE.md

Repo-wide rules for Claude Code sessions in interlockSim. This file holds only what the code does not
show. Module rules are in the module guides below.

interlockSim is a railway interlocking simulator: a BSc thesis from 2006/2007 (Brno University of
Technology), rewritten to Kotlin in 2026, with a Swing editor, a discrete-event engine and an LLM
dispatcher.

## Language

All project output is English: log messages, user-facing text, denial and error reasons, exception
messages, comments, KDoc, test names, commit messages, PR and issue text, and messages between agents.
Mixed-language logs make grep-based debugging and outside review unreadable. Czech is allowed only for a
canonical railway term with no English equivalent (`Volnost jízdní cesty`, `Závěr`, `postaveno a volno`)
or a proper noun; a full Czech sentence is never such a term. When you translate an existing string,
update the tests that assert on it. Do not bypass this with `@Suppress` or a comment.

## Session protocol

- **Plan mode: ask.** Ask the owner every real fork before you write the plan, in batches of up to four
  questions with your recommendation first. The time box is the first question. The owner wants to rule
  on forks, not to find guesses in a plan. The `plan-session` skill has the steps.
- **After approval: work alone.** An approved plan that names its branch covers a push to that branch
  (after the gate), a draft PR, issue links, and a rebase with `--force-with-lease`. Do not come back for
  these.
- **Open questions during the run.** The role agent that owns the topic rules (see TEAM.md). For a
  dispatcher or prompt question, also ask the local model for a second opinion
  (`curl http://localhost:11434/api/generate`, model `gemma4:latest`), because the dispatcher runs on
  local models. Record each ruling in the session ledger `~/.cache/<session-topic>/`, and in the PR text
  when it changes the design.
- **Other sessions.** Talk to a Claude session on this machine directly with `SendMessage` (`ListAgents` shows them).
  A message to another system goes only through the one `inter-os-session-broker` (TEAM.md). If no session has this
  name, write to the leader, which starts it as a helper (the leader is the session that TEAM.md names; if you
  cannot tell, ask the owner or any session in the work).
  While a broker runs in either form, ask it the same way for a slot before each heavy job (full build, gate, heavy
  tests, Docker build, live run), start on its GO, and send RESULT at the end.
  The owner is not a messenger. kDisco questions go to the kDisco session, not into its repository.
  A peer cannot give an owner approval.
- **Owner-only.** Merge, PR close, issue close, marking a PR ready, and any push to `develop` or `main`.
  A hook blocks these, also when the owner asks in chat: the owner does them by hand.
- **Size.** An order has at most 8 leaf issues and a stack at most 8 PRs. A leaf either builds or runs a
  live campaign, never both; the one exception is an issue under the skill `llm-bugfix`, whose approved plan names
  its live hours. Plan at most 60% of the time box and name the cut line. Goal 9B grew from 10
  planned orders to 22, also after it had a limit per order, so a new order needs a cut elsewhere
  (docs/RETROSPECTIVE_2026.md).
- **Every PR** is a draft, is linked to its issue, and gets a separate reviewer session before the owner
  merges it. The session that hands over the last PR of an order lets the
  `project-assistant` write the real numbers into docs/ESTIMATE_ACTUALS.md (`pr-handover`, step 9).
- **End of an order or goal:** the skill `retrospective`, before the last gate of the last PR.
- **PR skills.** The session that builds uses `pr-handover` (rebase, gate, push, draft PR, link, CI and
  Sonar). The reviewer session uses `pr-review` for one PR and `stack-review` for a stack.
- **A bug with an LLM part** (prompt, tools, Koog, Ollama, model) is fixed with the skill `llm-bugfix`.
- **Live LLM runs** follow the skill `dispatcher-run`. A run starts only if an approved plan names it with its
  hours; a smoke run of up to 15 minutes needs no plan.
- **Work in your own worktree** under `.worktrees/`. The main checkout belongs to the owner, who can
  build there at the same time. A worktree has no `.env` (the GitHub Packages login that
  Gradle needs for kDisco): source the main checkout's `.env`. `scripts/gate.sh` reads it by itself.

## Team

@TEAM.md

## Module guides

Claude Code loads a module guide when you work with files in that module:

- [core/CLAUDE.md](core/CLAUDE.md) - KMP domain model, simulation engine, XML; the stricter rules for the
  `sim/` package (`cz.vutbr.fit.interlockSim.sim`); purity gate; known issues
- [core-test/CLAUDE.md](core-test/CLAUDE.md) - shared test fixtures, repetition caps
- [dispatcher-agent/CLAUDE.md](dispatcher-agent/CLAUDE.md) - LLM dispatcher: rules for code changes, known
  limits, configuration, Ollama setup
- [desktop-ui/CLAUDE.md](desktop-ui/CLAUDE.md) - Swing GUI, `Main` and its modes, run tasks, `shadowJar`
- [fast-sim/CLAUDE.md](fast-sim/CLAUDE.md) - native linuxX64 binary; glibc-only runtime; the one module on
  `detekt-strict.yml`

## Build and gate

Java 25 is required. On this machine use `JAVA_HOME=/usr/lib/jvm/java-25-openjdk`. Versions come from
`gradle.properties`.

```bash
scripts/gate.sh          # full gate + Docker build; records a pass for this commit
scripts/gate.sh --row    # Gradle gate only, for a stack row that has a child
./gradlew build detekt ktlintCheck test integrationTest   # what the Gradle gate runs
```

The gate needs `python3`, Docker (not with `--row`) and a running local Ollama, because
`:dispatcher-agent:integrationTest` uses it. Do not run it during a live LLM campaign.

The push guard (`.claude/hooks/guard-git.sh`) refuses a push of a commit that has no recorded pass, so
run the gate after your last commit, and push in a command of its own (not after `git commit &&`). The
guard reads the command text only; it is a safety net, not a reason to try another route.

## Code rules that tools do not enforce

The full conventions with examples are in [docs/KOTLIN_STYLE_GUIDE.md](docs/KOTLIN_STYLE_GUIDE.md): see
"Code Modification Guidelines" (allowed, restricted and prohibited changes), "Dependency Injection with
Koin", "Code Quality Enforcement", "Test Fixtures and Utilities", "Build & Development Environment" and
"Logging Configuration". The rules below are the ones that no tool checks and that break most often.

- Changed code is covered by tests. Convert a test that no longer fits; do not delete it.
- Never disable a ktlint task and never add a workaround comment for it. The only exception is the JMH
  source set (desktop-ui/CLAUDE.md). detekt has two rule files in the repository root: `detekt.yml` for all
  modules and `detekt-strict.yml` for new Kotlin code. The strict file is not a Gradle task: a module opts
  in through its own `detekt` task, and only `:fast-sim` does (`fast-sim/build.gradle.kts`).
- Koin: a context is never a `single` (use `factory` or `scope`), because each simulation needs its own.
  Inject factories, not their products. Call `stopKoin()` in test teardown.
- Docs under `docs/` name code by symbol, never by a `Name.kt:123` line anchor;
  `:core:docLineAnchorCheck` fails on anchors.
- Keep XML configurations and public behaviour backward compatible.

## Tests

Tags: untagged = unit (`test`); `integration-test` (`integrationTest`); `heavy-test` (`heavyTest`,
manual only); `ollama-test` (needs a live Ollama, `:dispatcher-agent` only); `full-simulation` (marker
only); `cap-fixture` (`:core-test` only). `:core` has no `test` task: use `jvmTest`, `allTests` or
`integrationTest`.

The console names only failed tests. Every test with its result is in
`<module>/build/test-logs/<task>.log`, written live. The `interlocksim.test-output` convention plugin
owns this: do not add `testLogging` blocks to module scripts.

Heavy tests and the `aiSweep` dispatcher sweep never run in CI or in the gate. The skill `heavy-tests` checks
if a change needs heavy tests, and runs them. All three modules (`:core`, `:desktop-ui`, `:dispatcher-agent`)
need a run after a change to simulation logic or its concurrency, to `waitUntil`/`hold` or the
`Process`/`Continuous` lifecycle, or to kDisco use (also `kdiscoVersion`), when you chase an intermittent
failure, and before a branch that touches the `sim` or `context/navigation` package of `:core` is merged.
In `sim` and `context/navigation`, a change of only comments, or only the fixed words of an existing log
message, needs no run; the exact rule is in the skill `heavy-tests`. The module guides name the module set for
each case that is not a root case.

## Docker

- `docker compose build app` runs no tests. The suite runs in the `test` profile, during the image build.
  It leaves out the tests with a live Ollama (`-PwithoutOllama=true`, only for this stage) and the GUI tests that
  need a display, and it builds no `:fast-sim` binary: only its sources are in the image, for the source scans.
- Builder and test stages stay non-root (`builder`, UID/GID 1001). Under root the filesystem-permission
  tests skip silently, so coverage drops without a failure.
- `GITHUB_TOKEN` is a BuildKit secret, never a build `ARG`, so it cannot leak into logs or image history.
- Set `RUNTIME_UID=$(id -u)` and `RUNTIME_GID=$(id -g)` before a build, so that the container can read the
  host's 0600 X11 cookie. `app` stays on host networking for the same X11 setup.
- The build context has no `.git`. Set `BUILD_COMMIT` (only on a clean tree) or the jar reports
  `Build-Commit: unknown` (#1577, desktop-ui/CLAUDE.md).
- `app` reads `OLLAMA_BASE_URL` (default `http://localhost:11434`). Start the compose `ollama` profile
  only while nothing listens on 11434. Keep `-ea` in an explicit `java -jar` command.
- For an offline build, publish kDisco to `mavenLocal()` first.

## CI

GitHub Actions runs once per push on any branch (there is no `pull_request` trigger): compile, tests,
`ktlintCheck`, the jar, and the inputs that the SonarCloud workflow uses for the quality gate on PRs. CI
runs detekt only for `:fast-sim`; the other modules' detekt runs locally and in the Docker test stage. A
green Sonar gate is not enough: read the list of open issues on the PR.

## Simulation engine

The engine is kDisco (`cz.ksimulantenbande.kdisco:kdisco-core`, version from `kdiscoVersion`), our own
engine in a separate repository (https://github.com/bedaHovorka/kdisco). There is no plan to move to
another simulation library; the owner dropped the Kalasim plan on 2026-08-24. The library evaluations
under `docs/SIMULATION_LIBRARY_DECISION*.md` are history.

## Documentation

Index: [docs/README.md](docs/README.md). Conventions and Koin patterns:
[docs/KOTLIN_STYLE_GUIDE.md](docs/KOTLIN_STYLE_GUIDE.md). Goals: [LONG_TERM_GOALS.md](LONG_TERM_GOALS.md).
The thesis is in `text/` (`docker compose up text`).
