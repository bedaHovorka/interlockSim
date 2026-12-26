/*
 * dispatcher-agent/build.gradle.kts
 *
 * :dispatcher-agent — Goal 10 dispatcher module
 *
 * This module houses the Dispatcher seam and its implementations:
 *
 *   - The deterministic [RuleBasedDispatcher] baseline (SP0.1, Issue #540) lives in
 *     :core for practical dependency-graph reasons: :core must not depend on
 *     :dispatcher-agent (circular), and :fast-sim must not pull in LLM framework
 *     transitive dependencies.
 *
 *   - The command model the Dispatcher seam returns,
 *     [HighLevelCommand][cz.vutbr.fit.interlockSim.command.HighLevelCommand], also lives in
 *     :core for the same reason (the decision type it replaced retired in Issue #1634).
 *
 *   - This module is the designated home for:
 *       • SP1 (Issues #546–#551): Koog + Koin agent runtime, Ollama executor
 *       • SP2b (Issues #556–#566, #695): LLM dispatcher richness (e.g. HoldTrain,
 *         switch/signal/speed decisions), Koin module, DispatcherControlPanel wiring
 *       • SP3 (Issues #570–#578): Operating-language DSL and pluggable planners
 *
 *   - It intentionally has NO Koog/Ollama dependencies at SP0.1 stage.  Those are
 *     added in SP1 (#546, #547) once the module structure is validated end-to-end.
 *
 * Module position:
 *   :core  ←  :dispatcher-agent  (depends on :core; never the other way round)
 *   :dispatcher-agent  ←  :desktop-ui  (GUI wiring, Stage B)
 *   :fast-sim does NOT depend on :dispatcher-agent (native binary, no LLM deps)
 *
 * @since Issue #540 (SP0.1 — Goal 10)
 */

import org.gradle.api.tasks.testing.junitplatform.JUnitPlatformOptions
import org.jetbrains.kotlin.gradle.dsl.JvmTarget
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Socket

plugins {
    kotlin("jvm")
    kotlin("plugin.serialization")
    id("interlocksim.detekt")
    id("interlocksim.ktlint")
    id("interlocksim.jacoco")
    id("interlocksim.sonar-module")
}

// Load versions from root gradle.properties
val kdiscoVersion: String by project
val kotlinLoggingVersion: String by project
val junitJupiterVersion: String by project
val junitPlatformVersion: String by project
val assertkVersion: String by project
val koinVersion: String by project
val logbackVersion: String by project
val slf4jVersion: String by project
val mockkVersion: String by project
val coroutinesVersion: String by project
val koogVersion: String by project
val serializationVersion: String by project
val mockwebserverVersion: String by project
val ktorVersion: String by project
val jacksonVersion: String by project
val opentelemetryVersion: String by project
val httpclient5Version: String by project
val httpcore5Version: String by project
val javaVersion: String by project

group = "cz.vutbr.fit"
version = "1.0"

java {
    toolchain {
        languageVersion.set(JavaLanguageVersion.of(javaVersion))
    }
}

kotlin {
    jvmToolchain(javaVersion.toInt())
    compilerOptions {
        jvmTarget.set(JvmTarget.fromTarget(javaVersion))
        // Issue #713: the build is warning-free as of this commit. A new warning is a
        // regression, so fail on it. If a Kotlin version bump introduces a brand-new
        // warning kind, fix the warning — do not turn this flag back off.
        allWarningsAsErrors.set(true)
    }
}

dependencies {
    // :core provides Dispatcher / DispatcherTickContext interfaces, RuleBasedDispatcher,
    // and all domain types (Train, DynamicTrackBlock, PathReservationService, …).
    implementation(project(":core"))

    // Logging
    implementation("io.github.oshai:kotlin-logging:$kotlinLoggingVersion")
    implementation("org.slf4j:slf4j-api:$slf4jVersion")

    // Koin: used for DI of dispatcher implementations (SP1 will expand this)
    implementation("io.insert-koin:koin-core:$koinVersion")

    // Koog: LLM agent framework for SP1 (Goal 10 dispatcher agent runtime, Issue #547)
    implementation("ai.koog:koog-agents:$koogVersion")

    // koog-agents 1.5.0 brings these libraries in versions with known vulnerabilities, and they are
    // in the shipped jar (#1823). The project code does not call them. The platforms raise a whole
    // library family to one version; :desktop-ui inherits everything through its project dependency.
    // jackson-core CVE-2026-89425, CVE-2026-89407 and CVE-2026-68494; jackson-databind CVE-2026-91777,
    // CVE-2026-91776, CVE-2026-68497, CVE-2026-54512, CVE-2026-54513 and moderate ones (all fixed by 2.21.7)
    implementation(platform("com.fasterxml.jackson:jackson-bom:$jacksonVersion"))
    // opentelemetry-api CVE-2026-118259 and CVE-2026-45292 (fixed by 1.67.0)
    implementation(platform("io.opentelemetry:opentelemetry-bom:$opentelemetryVersion"))
    constraints {
        implementation("org.apache.httpcomponents.client5:httpclient5:$httpclient5Version") {
            because("CVE-2026-71290 (critical) and CVE-2026-64607, fixed by 5.6.4")
        }
        implementation("org.apache.httpcomponents.core5:httpcore5:$httpcore5Version") {
            because("CVE-2026-54399, fixed in 5.4.3")
        }
        implementation("org.apache.httpcomponents.core5:httpcore5-h2:$httpcore5Version") {
            because("CVE-2026-54428, fixed in 5.4.3")
        }
    }

    // kotlinx.serialization: SP3.2 vocab and SP3.3 proto packages use @Serializable
    // The core and json libs are also available transitively through koog-agents,
    // but listed explicitly here for compile-time clarity and stable versioning.
    implementation("org.jetbrains.kotlinx:kotlinx-serialization-core:$serializationVersion")
    implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:$serializationVersion")

    // kotlinx-coroutines-core: SP2b.9 (Issue #566) KoogAgentPlanAdapter uses withTimeout
    // and CancellationException. Available transitively via koog-agents, but listed
    // explicitly here for compile-time clarity and stable versioning.
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-core:$coroutinesVersion")

    // compileOnly: the Ktor CIO engine pin for the Ollama client (Issue #1341). The full
    // rationale — why CIO, why compile-only, what the ServiceLoader order means — lives in
    // CancellableOllamaHttpClientFactory's KDoc. Keep $ktorVersion in step with the Ktor version
    // koog's Ollama client ships (no new library reaches the runtime; koog's transitive copy runs).
    // The tests need no CIO symbol at compile time (the pin test reads the engine's runtime class
    // name over reflection); if one ever does, add a testCompileOnly twin of this line — never a
    // test dependency, which would reorder Ktor's ServiceLoader on the test classpath and blind
    // the un-pinned mutants of the pin tests.
    compileOnly("io.ktor:ktor-client-cio:$ktorVersion")

    // Test dependencies
    testImplementation(project(":core-test"))
    testImplementation("org.junit.jupiter:junit-jupiter-api:$junitJupiterVersion")
    testImplementation("org.junit.jupiter:junit-jupiter-params:$junitJupiterVersion")
    testImplementation("com.willowtreeapps.assertk:assertk-jvm:$assertkVersion")
    testImplementation("io.mockk:mockk:$mockkVersion")
    testImplementation("ch.qos.logback:logback-classic:$logbackVersion")
    // MockWebServer (SP2b.9, Issue #815): network-free HTTP mock for OllamaModelPrewarmer's
    // live POST path/method/body assertion. Test-only; production code uses the JDK HttpClient.
    // The version lives in gradle.properties; the 5.x pin is explained there.
    testImplementation("com.squareup.okhttp3:mockwebserver:$mockwebserverVersion")
    // kDisco: :core uses implementation() so the kDisco API is not exported transitively;
    // add explicitly so test code that compiles against ShuntingLoop (a kDisco Process
    // subclass) can resolve kDisco supertype members.
    testImplementation("cz.ksimulantenbande.kdisco:kdisco-core-jvm:$kdiscoVersion")
    // kotlinx-coroutines-core: :core uses implementation() so it is not exported
    // transitively; add explicitly for test code that uses runBlocking (e.g. AgentLoopDriverTest).
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-core:$coroutinesVersion")
    testRuntimeOnly("org.junit.jupiter:junit-jupiter-engine:$junitJupiterVersion")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher:$junitPlatformVersion")
}

tasks.test {
    useJUnitPlatform {
        // "ollama-test" (SP1.3, Issue #548): proof-of-connection tests against a real local
        // Ollama instance. Never run as part of the plain unit-test task; only conditionally
        // included by the `integrationTest` task below, based on a live reachability probe.
        excludeTags("integration-test", "heavy-test", "ollama-test")
    }
    jvmArgs("-ea")

    testLogging {
        events("passed", "skipped", "failed")
        exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL
    }
}

/**
 * Whether Ollama answers on its default port. Checked fresh every time [integrationTest]
 * actually executes (see the `doFirst` block below) rather than once at configuration time,
 * since local Ollama availability can change between builds.
 */
fun isOllamaReachable(): Boolean =
    try {
        Socket().use {
            it.connect(InetSocketAddress("localhost", 11434), 300)
        }
        true
    } catch (e: IOException) {
        false
    }

// GitHub Actions sets both CI=true and GITHUB_ACTIONS=true; checking either covers CI running
// outside GitHub Actions too, without hardcoding a single CI vendor's env var.
val isCi = System.getenv("CI") == "true" || System.getenv("GITHUB_ACTIONS") == "true"

val integrationTest by tasks.registering(Test::class) {
    group = "verification"
    description = "Run integration tests (tagged with @Tag(\"integration-test\"))"

    useJUnitPlatform {
        includeTags("integration-test")
        excludeTags("heavy-test", "ollama-test")
    }

    jvmArgs("-ea")
    maxParallelForks = 1

    // Issue #1633: the ollama-test classes read their model from one property, the profile id of
    // dispatcher-model-profiles.properties (OllamaExecutorConfig.forLocalTesting). A test JVM does not
    // inherit -D, so it is forwarded only when set; unset, the default profile runs.
    providers.systemProperty("interlocksim.dispatcher.profile").orNull?.let {
        systemProperty("interlocksim.dispatcher.profile", it)
    }

    testLogging {
        events("passed", "skipped", "failed")
        exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL
        showExceptions = true
        showCauses = true
        showStackTraces = true
    }

    reports {
        junitXml.required.set(true)
        junitXml.outputLocation.set(file("${layout.buildDirectory.get()}/test-results/integrationTest"))
        html.required.set(true)
        html.outputLocation.set(file("${layout.buildDirectory.get()}/reports/tests/integrationTest"))
    }

    testClassesDirs =
        sourceSets.test
            .get()
            .output.classesDirs
    classpath = sourceSets.test.get().runtimeClasspath

    // SP1.3 (Issue #548): decide whether "ollama-test"-tagged tests are part of this run based
    // on a live reachability probe, not a manual flag. CI is intentionally Ollama-free (real
    // LLM-output benchmarking is SP3.5/SP2b.9's job, not SP1.3's) so an unreachable Ollama there
    // just warns and excludes the tag. Locally, an unreachable Ollama fails the build outright —
    // integrationTest must not silently skip its proof-of-connection coverage on a dev machine.
    doFirst {
        val ollamaAvailable = isOllamaReachable()
        if (!ollamaAvailable) {
            if (isCi) {
                logger.warn(
                    "Ollama not reachable at localhost:11434 - excluding ollama-test-tagged tests (expected in CI)",
                )
            } else {
                throw org.gradle.api.GradleException(
                    "Ollama not reachable at localhost:11434. Local integrationTest requires Ollama - " +
                        "start it natively ('ollama serve') or via 'docker compose up -d ollama', then retry.",
                )
            }
        }
        val options = options as JUnitPlatformOptions
        options.setIncludeTags(
            if (ollamaAvailable) setOf("integration-test", "ollama-test") else setOf("integration-test"),
        )
        options.setExcludeTags(setOf("heavy-test"))
    }
}

val heavyTest by tasks.registering(Test::class) {
    group = "verification"
    description = "Run heavy tests (tagged with @Tag(\"heavy-test\")). " +
        "Run after changes to simulation-adjacent concurrency/pacing primitives " +
        "(e.g. AgentLoopDriver / SnapshotSignal, Issue #746) to detect deadlocks, " +
        "race conditions, or resource leaks."

    useJUnitPlatform {
        includeTags("heavy-test")
    }

    jvmArgs("-ea")
    maxParallelForks = 1

    testLogging {
        events("passed", "skipped", "failed")
        exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL
        showExceptions = true
        showCauses = true
        showStackTraces = true
        showStandardStreams = false
    }

    reports {
        junitXml.required.set(true)
        junitXml.outputLocation.set(file("${layout.buildDirectory.get()}/test-results/heavyTest"))
        html.required.set(true)
        html.outputLocation.set(file("${layout.buildDirectory.get()}/reports/tests/heavyTest"))
    }

    ignoreFailures = false

    testClassesDirs =
        sourceSets.test
            .get()
            .output.classesDirs
    classpath = sourceSets.test.get().runtimeClasspath
}

// ===========================================
// Removed-types tripwire task (Issues #1620, #1617; cloned from :core:dtMaxSingleSiteCheck, #1377)
// ===========================================
// TickLoopFamilyRemovedTripwireTest (#1620) and TickLoopUsersRemovedTripwireTest (#1617) scan the src trees of every
// module; those trees are otherwise no input of :dispatcher-agent:test, so an edit in another module would leave the
// tests UP-TO-DATE. This task runs the two alone with those trees as declared inputs. test excludes them and is
// finalizedBy it; check depends on it.

val removedTypesSkippedDirectories =
    listOf("build", ".git", ".gradle", ".kotlin", ".idea", ".worktrees", ".claude", "node_modules")

val removedTypesCheck by tasks.registering(Test::class) {
    group = "verification"
    description =
        "Run TickLoopFamilyRemovedTripwireTest (Issue #1620) and TickLoopUsersRemovedTripwireTest (Issue #1617) " +
        "with every module's src trees as inputs"

    useJUnitPlatform()
    filter {
        includeTestsMatching("*.TickLoopFamilyRemovedTripwireTest")
        includeTestsMatching("*.TickLoopUsersRemovedTripwireTest")
        isFailOnNoMatchingTests = true
    }

    testClassesDirs =
        sourceSets.test
            .get()
            .output.classesDirs
    classpath = sourceSets.test.get().runtimeClasspath

    inputs
        .files(
            fileTree(rootDir) {
                include("*/src/**/*.kt")
                exclude(removedTypesSkippedDirectories.map { "$it/**" })
            },
        ).withPropertyName("removedTypesScannedSources")
        .withPathSensitivity(PathSensitivity.RELATIVE)

    // A tripwire's coverage adds nothing to the JaCoCo reports.
    extensions.configure<JacocoTaskExtension> { isEnabled = false }

    testLogging {
        events("passed", "skipped", "failed")
        exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL
        showExceptions = true
        showCauses = true
        showStackTraces = true
        showStandardStreams = false
    }

    reports {
        junitXml.required.set(true)
        junitXml.outputLocation.set(file("${layout.buildDirectory.get()}/test-results/removedTypesCheck"))
        html.required.set(true)
        html.outputLocation.set(file("${layout.buildDirectory.get()}/reports/tests/removedTypesCheck"))
    }
}

tasks.test {
    filter.excludeTestsMatching("*.TickLoopFamilyRemovedTripwireTest")
    filter.excludeTestsMatching("*.TickLoopUsersRemovedTripwireTest")
    finalizedBy(removedTypesCheck)
}

tasks.named("check") {
    dependsOn(removedTypesCheck)
}

// ===========================================
// modelAcceptance task (Issue #1631, SP11.12) — manual only, never in CI
// ===========================================
//
// The model acceptance test of #1445 in one command: the preflight, L1-L3, the per-cell runs of items 6-7
// and the wired aiSweep runs of item 8, then one result file per model under build/acceptance/<profile>/.
// Needs a live Ollama with the run file's models. Resumable: re-invoke after an interrupt.
//
// Usage: ./gradlew :dispatcher-agent:modelAcceptance -PacceptanceRun=<run file> [-PacceptanceOut=<folder>]

val modelAcceptance by tasks.registering(Test::class) {
    group = "verification"
    description = "Run the model acceptance test of Issue #1631 on a live Ollama (manual only; -PacceptanceRun=<file>)"

    useJUnitPlatform {
        includeTags("ollama-test")
    }
    filter {
        includeTestsMatching("cz.vutbr.fit.interlockSim.dispatcher.acceptance.Acceptance*LiveCheck")
    }
    testClassesDirs =
        sourceSets.test
            .get()
            .output.classesDirs
    classpath = sourceSets.test.get().runtimeClasspath
    // The wired runs of item 8 run the shaded jar's aiSweep.
    dependsOn(":desktop-ui:shadowJar")
    outputs.upToDateWhen { false }
    jvmArgs("-ea")
    // A margin only (Issue #1807): a finished trial releases its context, so the heap does not grow with the trials.
    maxHeapSize = "2g"
    maxParallelForks = 1
    // The stages run in their @Order: preflight, L1, L2, L3, items 6-7, item 8, result.
    systemProperty("junit.jupiter.testclass.order.default", "org.junit.jupiter.api.ClassOrderer\$OrderAnnotation")
    val runFile = providers.gradleProperty("acceptanceRun")
    val jar = rootProject.file("desktop-ui/build/libs/interlockSim.jar")
    val out = providers.gradleProperty("acceptanceOut").map { file(it) }.orElse(rootProject.file("build/acceptance"))
    val commit = providers.exec { commandLine("git", "rev-parse", "HEAD") }.standardOutput.asText
    // A dirty tree is not the commit it names (the BUILD_COMMIT rule of the root CLAUDE.md): the result records
    // "<sha>-dirty", so a result is never tied to a clean commit it did not run.
    val dirty = providers.exec { commandLine("git", "status", "--porcelain") }.standardOutput.asText
    doFirst {
        require(runFile.isPresent) { "modelAcceptance needs -PacceptanceRun=<run file> (Issue #1631)" }
        systemProperty("interlocksim.acceptance.runFile", file(runFile.get()).absolutePath)
        systemProperty("interlocksim.acceptance.jar", jar.absolutePath)
        systemProperty("interlocksim.acceptance.out", out.get().absolutePath)
        val suffix = if (dirty.get().isNotBlank()) "-dirty" else ""
        systemProperty("interlocksim.acceptance.commit", commit.get().trim() + suffix)
    }
    testLogging {
        events("passed", "skipped", "failed")
        exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL
        showStandardStreams = true
    }
    reports {
        junitXml.outputLocation.set(file("${layout.buildDirectory.get()}/test-results/modelAcceptance"))
        html.outputLocation.set(file("${layout.buildDirectory.get()}/reports/tests/modelAcceptance"))
    }
}

// ===========================================
// dispatcherReliabilityReport task (SP2c.23, Issue #846)
// ===========================================
//
// Aggregates per-run JSON snapshots from build/reports/dispatcher-runs/ into a Markdown
// report at build/reports/dispatcher-runs/report.md.
//
// Usage: ./gradlew dispatcherReliabilityReport
//
// No simulation is re-run; the task reads existing JSON files only.

val dispatcherReliabilityReport by tasks.registering(JavaExec::class) {
    group = "reporting"
    description = "Aggregate dispatcher run JSONs into build/reports/dispatcher-runs/report.md (no simulation re-run)"

    classpath = sourceSets.main.get().runtimeClasspath
    mainClass.set("cz.vutbr.fit.interlockSim.dispatcher.planner.DispatcherReliabilityReportKt")

    // Issue #847: headless runs write DEFAULT_ROOT relative to the repository root, so pass that
    // directory explicitly. Reading the module-relative default would render an all-zero report.
    args(rootProject.file("build/reports/dispatcher-runs").absolutePath)

    dependsOn(tasks.named("classes"))
}

// ===========================================
// checkKdisco dependency
// ===========================================

tasks.named("compileKotlin") {
    dependsOn(rootProject.tasks.named("checkKdisco"))
}

// ===========================================
// Detekt configuration
// ===========================================

// Shared settings (and ktlint) come from the interlocksim.detekt and interlocksim.ktlint
// convention plugins (buildSrc); only the source root is this module's own.
detekt {
    source.setFrom("src/main/kotlin")
}

// ===========================================
// JaCoCo Report Configuration
// ===========================================

// The engine pin comes from the interlocksim.jacoco convention plugin (buildSrc).
tasks.named<JacocoReport>("jacocoTestReport") {
    dependsOn(tasks.named("test"))
    mustRunAfter(tasks.named("integrationTest"))

    executionData.setFrom(
        fileTree(layout.buildDirectory).include("jacoco/*.exec"),
    )
    sourceDirectories.setFrom(
        files("src/main/kotlin"),
    )
    classDirectories.setFrom(
        fileTree(layout.buildDirectory.dir("classes/kotlin/main")),
    )

    reports {
        xml.required.set(true)
        xml.outputLocation.set(layout.buildDirectory.file("reports/jacoco/test/jacocoTestReport.xml"))
        html.required.set(true)
        html.outputLocation.set(layout.buildDirectory.dir("reports/jacoco/test/html"))
        csv.required.set(false)
    }
}

// ===========================================
// SonarQube per-module configuration
// ===========================================
//
// The SonarQube Gradle plugin v6+ auto-detects source sets for every Kotlin JVM
// subproject. If the root build.gradle.kts ALSO lists this module's source paths in
// sonar.sources / sonar.tests, the same files get indexed twice, causing:
//   "File ... can't be indexed twice. Please check that inclusion/exclusion patterns
//    produce disjoint sets for main and test files"  (Issue #762)
//
// Fix: declare sources/tests explicitly here so the scanner uses ONLY this configuration
// for the :dispatcher-agent module. The root sonar{} block intentionally omits these paths.
// The report paths (JUnit results, JaCoCo XML plus the cross-module aggregate) go through the
// interlocksim.sonar-module convention plugin (buildSrc).

sonarModule {
    coverageReport.set(layout.buildDirectory.file("reports/jacoco/test/jacocoTestReport.xml"))
    junitReportPaths.set(
        listOf("build/test-results/test", "build/test-results/integrationTest", "build/test-results/removedTypesCheck"),
    )
}

sonar {
    properties {
        property("sonar.sources", "src/main/kotlin")
        property("sonar.tests", "src/test/kotlin")
        property("sonar.java.binaries", "build/classes/kotlin/main")
        property("sonar.java.test.binaries", "build/classes/kotlin/test")
    }
}
