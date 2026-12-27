# JDK 25, Kotlin 2.5.0 and new libraries: what is new and what it means for us

This document lists what the move of #1823 brings and how it touches the open issues and `LONG_TERM_GOALS.md`.
State of 2026-12-26: all steps passed the full gate (build, detekt, ktlint, unit and integration tests), from JDK 25 on with JDK 25.

"Not tested" means: known from release notes or sources only.

## Versions

| Library | Old | New | Why it matters for us |
|:--|:--|:--|:--|
| JDK | 21 | 25 | The only LTS JDK in Fedora 45 |
| Kotlin | 2.3.20 | 2.5.0 | Finds ignored results |
| Gradle | 8.12 | 9.8.2 | Runs on JDK 25 |
| Koog | 1.1.1 | 1.5.0 | Same requests; #1830 and #1831 stay |
| Ktor | 3.3.3 | 3.3.3 | Follows Koog |
| coroutines | 1.10.1 | 1.11.0 | Already ran, through kDisco |
| serialization | 1.10.0 | 1.13.0 | Nesting limit, better JSON errors |
| kotlinx-io | 0.5.4 | 0.9.3 | Resource reading |
| atomicfu | 0.26.0 | 0.33.0 | Works with new Kotlin |
| kDisco | 0.7.0 | 0.7.0 | Links with Kotlin 2.5.0 on linuxX64 |
| Koin | 3.5.6 | 4.2.2 | Cleaner scopes |
| xmlutil | 0.91.0 | 1.0.2.1 | Stricter parser |
| kotlin-logging | 7.0.3 | 8.0.7 | New native settings |
| SLF4J / Logback | 2.0.17 / 1.5.37 | 2.0.20 / 1.6.10 | Maintenance |
| JUnit | 5.11.4 | 6.1.3 | Suspend tests, one version number |
| MockK | 1.13.14 | 1.14.13 | Reads Java 25 classes |
| Burst / Mokkery | 2.12.2 / 3.3.0 | 2.15.0 / 3.7.0 | Tied to Kotlin |
| MockWebServer | 5.0.0 | 5.3.2 | Same as Koog's OkHttp |
| detekt | 1.23.8 | 2.0.0-alpha.8 | Works on JDK 25 |
| ktlint / plugin | 1.6.0 / 13.1.0 | 2.0.0 / 15.0.1 | Same rules as detekt |
| JaCoCo | 0.8.11 | 0.8.16 | Reads Java 25 classes |
| Shadow | 8.3.8 | 9.6.1 | Service files need `INCLUDE` |
| SonarQube / JMH plugin | 7.3.1 / 0.7.2 | 7.6.0 / 0.7.4 | Bug SCANGRADLE-441 is fixed |

`:dispatcher-agent` also raises jackson, httpclient5, httpcore5 and opentelemetry, because Koog brings versions with known holes.

## What is new and useful

**Koog and LLM**
- Locks are released after a cancellation (1.5.0). This touches "Stop during a running model call", open point 2 of `GOAL_9C_DEMANDS.md`. The manual check is not repeated yet.
- An SDK for the A2A 1.0.1 protocol (beta module). A possible reference for Goal 12 (#821, #996). Not tested.
- Nothing new for `seed`, `num_predict`, `topP` and `done_reason`. Our own request path stays.

**Kotlin and Gradle**
- The unused-return-value checker is on in `check` mode. With our "warnings are errors" rule, an ignored result of most standard library functions or of a lambda breaks the build. Our own functions are **not** checked. To cover refusals in Goals 4 and 2B, mark them with `@MustUseReturnValues` or switch to the `full` mode.
- `kotlin.incremental.native=true` (beta) can shorten local builds of `:fast-sim`. Not tested.

**kotlinx**
- JSON nesting stops at 400 levels. In the JSON-plan mode, a very deep answer is now rejected and does not end in a stack overflow. A test pins the parser. No shipped profile uses this mode. Deep tool-call arguments through Koog are not tested.
- `JsonDecodingException` is public, with path and offset (experimental). It can give clear errors for old save files (#679) and bad model answers.

**JDK 25**
- Java Flight Recorder can time and trace single methods (JEP 520), and its sampling is more stable (JEP 518). Useful for #1494 and #681. Not tested.
- An ahead-of-time cache (JEP 483, 514, 515) can shorten the start of the application. Not tested.

**Test tools**
- JUnit 6 accepts `suspend` test functions. Useful in `:dispatcher-agent`, where 93 test files use `runBlocking`. `SuspendTestFunctionTest` pins that it works there. It does not help `commonTest`, because `kotlin.test` on linuxX64 has no such feature.
- JUnit can print all thread stacks on a timeout (`junit.jupiter.execution.timeout.threaddump.enabled`). Useful for #1849 and for hangs in kDisco waits.

**Quality tools**
- Eleven active detekt rules need code analysis, and our plugin gives detekt the classpath for them. Rules that never ran before now work too. They found 435 old places. Three are fixed, and the others are in one baseline file per module.

**XML, logging, DI**
- xmlutil now rejects an unknown entity in an attribute value. The old version dropped it silently. In element text it is still an event that our reader ignores. Checked by hand, no test in the project.
- Koin: a declared instance stays in its own scope. A new test pins this. Useful where two contexts live at once.
- kotlin-logging prints a start line on stdout. `:fast-sim` switches it off, because its stdout carries only results. `interlockSim.jar` prints it, as in our run on JDK 21 before the upgrades.

## Impact on open issues

The findings of this file live in two places only: this file and the summary comment on #1823
(2026-12-27). The issues in the table are not annotated with a link back to this file; that is an
open follow-up of #1823.

| Issue | Title (short) | What changes | Why |
|:--|:--|:--|:--|
| #1830 | Koog drops a tool call beside text | Needs an upstream change or our own fix | Checked on 1.5.0: same bytecode in `singleRunStrategy`, and `AgentWireBodyTest` still pins the lost call. Upstream fix 2175 is open. Our local fix was built on 1.1.1 and never run on 1.5.0 |
| #1831 | Koog drops earlier reasoning | Needs two upstream changes | See below |
| #1829, #1737 | V2 acceptance runs | Still blocked; repeat the preparation | They wait for #1830 and #1831. Jar, Koog and Java are new, so ticked boxes and old numbers do not hold |
| #1837, #1753, #1754, #1355 | Runs with a language model | Measure on the new state only | Do not compare with runs on Koog 1.1.1 or JDK 21 |
| #1756, #1836 | Exit campaign, protocol sign-off | Re-check | The report and the harness do not notice two Java or Koog versions in one run set. No issue exists for this |
| #1730 | Prompt token factor | Re-check | The pinned request bodies are byte-equal. The Goal 9C planning decides if old numbers stay valid |
| #1804 | qwen2.5 writes tool calls as text | No change, re-check | Koog orders results of unknown tools differently. One call of an unknown tool is pinned, but only on 1.5.0; a known and an unknown tool together are not tested |
| #925 | Nightly AI smoke test | Re-check | A measured baseline expires with its Koog version. Still blocked by #923 |
| #1849 | Preemptive test timeouts | Easier, but correct the issue | The property name is `junit.jupiter.execution.timeout.thread.mode.default`. The issue has `threadmode`, which JUnit does not know |
| #1139 | Keep native test results in CI | Needs an upstream change | gradle/gradle#33990 is closed as "not planned"; the fix must come from Kotlin (KT-69896). The `:fast-sim` half can be done now |
| #1364 | CI errors on stdout | No change, but update the issue | The workflow is now `gradle-build.yml`, so its line references are old |
| #1494 | More than one simulation thread | Easier to measure | New Flight Recorder events. The kDisco rules do not change |
| #677 | Save the kDisco state | No change, still blocked | kdisco#42, #43 and #44 are open |
| #679 | Save-file versioning | Easier, after #677 | JSON errors now name path and offset |
| #671 | Accessibility | Re-check | Swing and screen readers on JDK 25 are not tested |

**#1831, exactly what was tested**
- Koog: the golden V2 body on 1.5.0 still has a line break in place of the reasoning. The case with two reasoning parts is not covered.
- Ollama 0.40.9, live, with `thinkingcap-qwen-dispatcher`: `prompt_eval_count` was the same with a line break, with 3243 characters of reasoning, and without the field (2257 inlined, 2261 native).
- So a Koog fix alone has no effect on this setup. Ollama must change too: `llamaServerChatMessage` does not pass the text on (v0.40.9, v0.40.26 and `main`). Both fixes, Koog 2307 and Ollama 18281, are open.

**Goal 4 issues** (#1741 to #1744, #1808, #1684, #1540, #1502, #1501) have no Koog on their path. They do not wait for #1823.

## Impact on LONG_TERM_GOALS.md

- **Goal 9C:** the check in "First steps" item 1 is done, and the result is "not fixed". #1830 can be solved by us; #1831 cannot be solved by Koog alone. An Ollama upgrade does not help today, because no release has the fix. #1831 needs one later, and it will make all measured numbers expire.
- **Goal 5:** still blocked by kDisco. The new JSON errors help later with versioned save files.
- **Goal 12:** Koog now has an A2A 1.0.1 SDK. The plan with our own message protocol (#996) does not change.
- **Goals 13, 15, 16, 18 and 20 (GUI):** they will be built on JDK 25. The manual GUI check of #1823 must pass first.

## Watch list

- **Gradle 10** removes `by project`, `by registering` and similar delegates. Our build scripts use them and give about 88 warnings. The follow-up issue is #1862.
- **Kotlin limit:** Kotlin 2.5.0 supports Gradle up to 9.8.1. We use the patch release 9.8.2. Do not take 9.9 yet.
- **serialization:** hiding the input in error messages (`exceptionsWithDebugInfo`) will become the default. Our logs then show less of a bad model answer.
- **detekt** has no stable 2.0.0. A baseline entry has no line number, so a new finding of the same kind in a listed place can stay hidden. `PreferToOverPairSyntax` has no successor.
- **Kotlin/Native** uses a new garbage collector (CMS). Our two measured runs show no real time or memory change. `kotlin.native.binary.gc=pmcs` goes back.
- **`sun.misc.Unsafe`:** the JVM warns on its memory methods since JDK 24, and JDK 26 or later will throw (JEP 498). On JDK 25 our tests show it only from Byte Buddy (MockK) and from the Kotlin analysis library, never from our own code.
- **Koin** runs `onClose` under a lock shared by all contexts. Our two callbacks there are short and join no thread, so another context waits only for a moment.
- **Security pins:** remove the four pins in `:dispatcher-agent` when Koog brings fixed versions.
- **Holes in build and test tools:** a scan before the upgrades found entries for logback-core 1.3.15, log4j 2.24.1, assertj-core 3.26.3, bcprov 1.84, plexus-utils 4.0.2 and older Kotlin Gradle plugins. These versions are still in `gradle/verification-metadata.xml`. Which of them still run is not checked. The runtime libraries of `:desktop-ui` had no known hole after the pins.
- **Run identity:** the run JSON has `javaRuntimeVersion`, but no Koog version. Use one jar and one Java runtime for a whole run set.

## Sources

- Issue and PRs: https://github.com/bedaHovorka/interlockSim/issues/1823 (collecting PR #1851)
- Koog: https://github.com/JetBrains/koog/releases
- Ollama: https://github.com/ollama/ollama/releases
- Kotlin: https://kotlinlang.org/docs/whatsnew24.html, https://kotlinlang.org/docs/whatsnew2420.html, https://kotlinlang.org/docs/whatsnew25.html
- Gradle: https://docs.gradle.org/current/userguide/upgrading_version_9.html
- serialization: https://github.com/Kotlin/kotlinx.serialization/releases
- JDK: https://docs.oracle.com/en/java/javase/25/migrate/significant-changes-jdk-25.html, https://docs.oracle.com/en/java/javase/25/migrate/significant-changes-jdk-24.html, https://openjdk.org/jeps/498
- JUnit: https://docs.junit.org/6.0.0/release-notes/, https://docs.junit.org/6.1.3/release-notes.html, https://docs.junit.org/6.1.3/writing-tests/timeouts.html
- detekt: https://github.com/detekt/detekt/releases
- xmlutil: https://github.com/pdvrieze/xmlutil/releases
- Koin: https://github.com/InsertKoinIO/koin/releases
- kotlin-logging: https://github.com/oshai/kotlin-logging/releases
