# JDK 25, Kotlin 2.5 and Gradle 9.8

Issue #1823, December 2026. This page is for developers: what to install, what changed in the tools, and which
versions belong together. The versions themselves live in `gradle.properties` and in the Gradle wrapper.

## Setup

1. Install a JDK 25 with `javac` and the libxml2 headers. Fedora: `sudo dnf install java-25-openjdk-devel libxml2-devel`.
   The native targets of `:core` and `:fast-sim` need the headers.
2. Set `JAVA_HOME` to that JDK (Fedora: `/usr/lib/jvm/java-25-openjdk`) and check it with `$JAVA_HOME/bin/javac -version`.
3. Set `GITHUB_ACTOR` and `GITHUB_TOKEN` (scope `read:packages`), or publish kDisco to `mavenLocal()`. See "GitHub
   Packages Authentication" in [KOTLIN_STYLE_GUIDE.md](KOTLIN_STYLE_GUIDE.md).
4. Run `./gradlew build` as the first check.
5. Start Ollama on port 11434 before you run `integrationTest`. Without it, that task fails on a local machine.

Good to know:

- `java -jar interlockSim.jar` needs Java 25 too. An older `java` stops with `UnsupportedClassVersionError` (class file
  version 69.0). Then start `$JAVA_HOME/bin/java`.
- `javaVersion` in `gradle.properties` is the one place that sets the toolchain, the Kotlin and Java bytecode target
  and the detekt target of the JVM modules (`fast-sim` is native: only its detekt target). Change `JAVA_VERSION` in `gradle-build.yml` and the Temurin tags in
  `Dockerfile` and `Dockerfile.fast-sim` in the same commit. The Sonar workflow reads `javaVersion` itself.
- Keep the `-noble` suffix of the Docker tags. The plain `25-jdk` tag has a newer Ubuntu whose libxml2 does not work
  with the `fast-sim` binary (#519).

## Versions that belong together

| Group | Rule |
|:--|:--|
| Kotlin, Gradle | Each Kotlin version supports Gradle only up to a limit (2.5.0: 9.8.1; we use the patch 9.8.2). Check it before you raise the wrapper. |
| Kotlin, Burst, Mokkery | Burst and Mokkery are compiler plugins. Raise them together with Kotlin. |
| Kotlin, serialization, xmlutil | Their native libraries need a Kotlin compiler that is new enough. |
| detekt, ktlint | detekt brings its own ktlint. Keep `ktlintVersion` equal. |
| Koog, Ktor, MockWebServer | Koog decides. Ktor is a compile-only pin to Koog's version, and MockWebServer has the version of Koog's OkHttp. |
| kDisco, coroutines | kDisco brings its coroutines version at run time. Keep `coroutinesVersion` equal. |
| JUnit Jupiter, Platform | One version number since JUnit 6. |

Jackson, OpenTelemetry, httpclient5 and httpcore5 come through Koog in versions with known holes.
`dispatcher-agent/build.gradle.kts` raises the first two with a BOM and the other two with constraints, and names the
reason next to each. Raise httpclient5 and httpcore5 together. Remove a pin when Koog brings a fixed version.

## What changed for daily work

- **CI:** the build workflow is `gradle-build.yml`, "Gradle Build with Kotlin 2.5 and Java 25". `sonarqube.yml`
  starts on that name. If you change the name, first bring a `sonarqube.yml` that accepts the new name to `develop`.
- **Console output:** Gradle shows progress bars with test counts in a terminal, and plain text in a pipe, in Docker
  and on CI. Only failed tests are named, and each test task prints one total line. `<module>/build/test-logs/<task>.log`
  lists every test with its result. Deprecation warnings are one summary line: use `--warning-mode=all` to list them.
- **detekt 2:** the plugin id is `dev.detekt`, and rule options are named `allowed…`. `detekt-baseline/` holds the
  old findings of rules that could not run before detekt 2. Do not add new code to it.
- **Kotlin 2.5** warns about an ignored result of most standard library functions and of lambda calls, and warnings are
  errors here. Write `val _ = call()` when you ignore a result on purpose. It does not check our own functions.
- **JUnit 6:** one version, no `koin-test-junit5`. `@CsvSource` does not accept text after a closing quote.
  A test in a JVM module can be a `suspend fun`, so new tests need no `runBlocking` around the body. `delay` waits in
  real time there. In `commonTest`, keep `runBlocking`.
- **Koin 4:** `Scope.declare` keeps an instance in its own scope. Never use `declare(holdInstance = true)`: it
  brings the old leak back. `ContextSlots` stays the way to publish one.
- **kotlin-logging 8:** native settings are in `KotlinLoggingConfiguration.direct`. The library prints one start
  line on stdout. `fast-sim` switches it off, because its stdout carries only results. `interlockSim.jar` prints it.
- **Run JSON:** `javaRuntimeVersion` names the Java version of a run. Do not mix runs of two Java versions in one
  campaign: the reports do not notice it.

## A new version of a library

Follow "Dependency Verification" in [KOTLIN_STYLE_GUIDE.md](KOTLIN_STYLE_GUIDE.md). A shortcut works on your machine
and fails on CI and in Docker. Golden values and the pinned request bodies of `AgentWireBodyTest` never change with a
version: if one moves, find the cause first.

What the new versions offer for later work: [JDK25_KOTLIN25_LIBRARY_SUMMARY.md](JDK25_KOTLIN25_LIBRARY_SUMMARY.md).
