/*
 * core/build.gradle.kts
 *
 * Gradle build configuration for interlockSim :core module
 * Uses Kotlin Multiplatform (JVM primary runtime target, with linuxX64
 * also configured for native compilation/testing)
 * Extracts domain, context, objects, sim, util, exceptions packages
 *
 * ## commonMain vs JVM target
 *
 * The JVM target is currently the primary runtime target, and linuxX64
 * is also configured for native compilation/testing. `commonMain` is
 * still effectively JVM-constrained today. The Kotlin Multiplatform
 * plugin was chosen deliberately to keep the future path open:
 *
 *  1. Additional non-JVM targets (for example JS for a web demo) can
 *     be added by registering a new `kotlin { ... }` target;
 *     commonMain stays portable.
 *  2. The long-term simulation engine target is Kalasim
 *     (Kotlin-coroutines-based, Phase 2 in docs/jdisco-research.md),
 *     which benefits from commonMain staying free of JVM-only APIs.
 *  3. kDisco 0.4.0 ships multiplatform artifacts (jvm + linuxX64
 *     klibs) and this module consumes the multiplatform coordinate
 *     (`cz.ksimulantenbande.kdisco:kdisco-core`; see commonMain dependencies
 *     below). Remaining blockers for fully portable common code are
 *     test infrastructure (MockK/JUnit5 are JVM-only; commonTest is
 *     restricted to kotlin.test) and a Koin/xmlutil native audit on
 *     all intended targets.
 *
 * The `checkCoreCommonMainPurity` task (declared later in this file
 * under "CommonMain Purity Gate") enforces that commonMain stays free
 * of `java.*` / `javax.*` / `android.*` imports so the day a non-JVM
 * target is enabled, nothing in commonMain has to move.
 */

import java.time.Duration

plugins {
    kotlin("multiplatform")
    kotlin("plugin.serialization")
    id("interlocksim.detekt")
    id("interlocksim.ktlint")
    id("app.cash.burst")
    id("dev.mokkery")
    id("interlocksim.jacoco")
    id("interlocksim.sonar-module")
}

// Load versions from root gradle.properties
val kdiscoVersion: String by project
val slf4jVersion: String by project
val logbackVersion: String by project
val kotlinLoggingVersion: String by project
val kotlinVersion: String by project
val junitJupiterVersion: String by project
val junitPlatformVersion: String by project
val assertkVersion: String by project
val mockkVersion: String by project
val koinVersion: String by project
val coroutinesVersion: String by project
val xmlutilVersion: String by project
val serializationVersion: String by project
val kotlinxIoVersion: String by project
val atomicfuVersion: String by project

group = "cz.vutbr.fit"
version = "1.0"

val isLinuxHost: Boolean by gradle.extra

// commonMain is KMP-clean: no java.*/javax.* imports, no JVM-only idioms.
// JVM-only code (xml/, context factories) lives in jvmMain.
// linuxX64 target added for native compilation verification.
@OptIn(org.jetbrains.kotlin.gradle.ExperimentalKotlinGradlePluginApi::class)
kotlin {
    // Pin the :core KMP JVM compile to JDK 21 (project's Java 21 LTS toolchain and CI)
    // for reproducible security-patched builds. Consistent with :desktop-ui's
    // JavaLanguageVersion.of(21) toolchain; grouped with the Logback/Docker security
    // fixes so the whole branch yields a clean, JDK-21-pinned patched build.
    jvmToolchain(21)
    applyDefaultHierarchyTemplate()

    // Applies to every compilation (metadata, jvm, linuxX64). expect/actual classes are
    // still Beta in Kotlin; this flag opts into the behaviour the warning asks for.
    compilerOptions {
        freeCompilerArgs.add("-Xexpect-actual-classes")

        // Issue #713: the build is warning-free as of this commit. A new warning is a
        // regression, so fail on it. If a Kotlin version bump introduces a brand-new
        // warning kind, fix the warning — do not turn this flag back off.
        allWarningsAsErrors.set(true)
    }

    jvm {
        compilations.all {
            compileTaskProvider.configure {
                compilerOptions {
                    jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_21)
                }
            }
        }
        testRuns["test"].executionTask.configure {
            useJUnitPlatform {
                excludeTags("integration-test", "heavy-test")
            }
            // commonTest has no @Timeout, so a hung run there would block the whole task without a name.
            // An explicit @Timeout still wins (Issue #1821).
            systemProperty("junit.jupiter.execution.timeout.testable.method.default", "120 s")
            maxParallelForks = Runtime.getRuntime().availableProcessors().coerceAtLeast(1)
            testLogging {
                events("passed", "skipped", "failed")
                exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL
                showExceptions = true
                showCauses = true
                showStackTraces = true
                showStandardStreams = false
                afterSuite(
                    KotlinClosure2({ desc: TestDescriptor, result: TestResult ->
                        if (desc.parent == null) {
                            println("\n:core Test Results: ${result.resultType}")
                            println("  Tests run: ${result.testCount}")
                            println("  Passed: ${result.successfulTestCount}")
                            println("  Failed: ${result.failedTestCount}")
                            println("  Skipped: ${result.skippedTestCount}")
                        }
                    }),
                )
            }
        }
    }

    // linuxX64 target: linuxX64Test runs every commonTest test natively, plus the native-only
    // tests in src/nativeTest (the source set applyDefaultHierarchyTemplate() creates; today only
    // the Goal 1B exit-calibration seed, Issue #1346); jvmTest stays JVM-only (Issue #1148 audit).
    // kDisco 0.5.0 ships a linuxX64 klib; kotlinx-coroutines-core, koin-core, assertk all have native variants.
    // Note: KMP automatically creates a debugTest binary for linuxX64 — no explicit binaries.test() needed.
    if (isLinuxHost) {
        linuxX64 {
            compilations["main"].cinterops {
                create("libxml2") {
                    definitionFile.set(file("src/nativeInterop/cinterop/libxml2.def"))
                }
            }
        }
    }

    sourceSets {
        val commonMain by getting {
            dependencies {
                // KMP multiplatform artifacts (jvm + linuxX64 klibsavailable in mavenLocal)
                implementation("cz.ksimulantenbande.kdisco:kdisco-core:$kdiscoVersion")
                implementation("io.insert-koin:koin-core:$koinVersion")
                implementation("io.github.oshai:kotlin-logging:$kotlinLoggingVersion")
                implementation("org.jetbrains.kotlin:kotlin-stdlib:$kotlinVersion")
                // runBlocking needed for DefaultSimulationContext (bridging suspend Simulation.run())
                implementation("org.jetbrains.kotlinx:kotlinx-coroutines-core:$coroutinesVersion")
                implementation("io.github.pdvrieze.xmlutil:core:$xmlutilVersion")
                // kotlinx.serialization: SP3.2 operating-vocabulary types (Aspect, identifiers,
                // TrainRoute, MovementAuthority, …) live in :core commonMain so they are reachable
                // from :fast-sim linuxX64 and shareable by the dispatcher agent runtime. KMP-clean
                // (jvm + linuxX64 klibs), satisfies the commonMain purity gate. Version aligned with
                // the transitive dep brought in by koog-agents (see :dispatcher-agent).
                implementation("org.jetbrains.kotlinx:kotlinx-serialization-core:$serializationVersion")
                implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:$serializationVersion")
                // kotlinx-io: multiplatform file I/O — used by native Resources actual to read
                // resource files from disk (JVM uses classpath instead).
                implementation("org.jetbrains.kotlinx:kotlinx-io-core:$kotlinxIoVersion")
                // atomicfu: multiplatform synchronization (SynchronizedObject) in commonMain
                implementation("org.jetbrains.kotlinx:atomicfu:$atomicfuVersion")
            }
        }
        val commonTest by getting {
            dependencies {
                implementation(kotlin("test"))
                implementation("com.willowtreeapps.assertk:assertk:$assertkVersion")
                implementation("io.insert-koin:koin-test:$koinVersion")
                // Shared test fixtures and XML constants (CommonTestFixtures, NetworkResources, etc.)
                implementation(project(":core-test"))
            }
        }
        val jvmMain by getting {
            dependencies {
                // kotlin-reflect is JVM-only; not needed in KMP commonMain
                implementation("org.jetbrains.kotlin:kotlin-reflect:$kotlinVersion")
                // SLF4J API for JVM (logging backend wiring)
                implementation("org.slf4j:slf4j-api:$slf4jVersion")
            }
        }
        val jvmTest by getting {
            dependencies {
                implementation("org.junit.jupiter:junit-jupiter-api:$junitJupiterVersion")
                implementation("org.junit.jupiter:junit-jupiter-params:$junitJupiterVersion")
                implementation("io.mockk:mockk:$mockkVersion")
                implementation("io.insert-koin:koin-test-junit5:$koinVersion")
                implementation("ch.qos.logback:logback-classic:$logbackVersion")
                runtimeOnly("org.junit.jupiter:junit-jupiter-engine:$junitJupiterVersion")
                runtimeOnly("org.junit.platform:junit-platform-launcher:$junitPlatformVersion")
                runtimeOnly("org.junit.platform:junit-platform-console:$junitPlatformVersion")
            }
        }
    }
}

// ===========================================
// Native Resource Root Generation
// ===========================================
// Native targets have no classpath. The multiplatform Resources.read() actual
// for linuxX64 needs a list of directories to search on disk. This task
// generates a Kotlin file containing that list as a constant, and registers
// the generated directory as a Kotlin srcDir for nativeMain.
//
// KNOWN LIMITATION (Phase 1): the generated NATIVE_RESOURCE_ROOTS contains
// absolute paths into the local checkout (e.g. /home/.../core/src/commonMain/
// resources). This is sufficient for running tests and applications from the
// build tree, but a :fast-sim CLI binary copied to a different machine or
// path will fail with IllegalArgumentException at first Resources.read() call.
// Phase 2 will switch to binary-relative / klib-embedded resource lookup when
// kotlinx.io + KMP resources APIs mature. Until then: distribute :fast-sim
// alongside its resource roots, or invoke it from the build tree.

val nativeResourceRootDir =
    layout.buildDirectory.dir("generated/nativeResourceRoot/kotlin")

/** Escape a filesystem path for safe embedding as a Kotlin string literal. */
fun String.escapeKotlinStringLiteral(): String = replace("\\", "\\\\").replace("\"", "\\\"").replace("$", "\\$")

val generateNativeResourceRoot =
    tasks.register("generateNativeResourceRoot") {
        group = "build"
        description = "Generate NativeResourceRoots.kt with the absolute resource paths baked in"
        val coreMainResources = layout.projectDirectory.dir("src/commonMain/resources").asFile
        val coreTestResources = layout.projectDirectory.dir("src/commonTest/resources").asFile
        val coreTestProjectResources =
            rootProject.layout.projectDirectory
                .dir("core-test/src/commonMain/resources")
                .asFile
        val outDirProvider = nativeResourceRootDir
        // Paths (not contents) are the only inputs — the generated file only lists roots,
        // it does not embed resource content. Directory content changes are tracked
        // separately by tasks that consume those directories (native test, compile).
        inputs.property("coreMain", coreMainResources.absolutePath)
        inputs.property("coreTest", coreTestResources.absolutePath)
        inputs.property("coreTestProj", coreTestProjectResources.absolutePath)
        outputs.dir(outDirProvider)
        doLast {
            val file =
                outDirProvider
                    .get()
                    .asFile
                    .resolve("cz/vutbr/fit/interlockSim/util/NativeResourceRoot.kt")
            file.parentFile.mkdirs()
            val main = coreMainResources.absolutePath.escapeKotlinStringLiteral()
            val test = coreTestResources.absolutePath.escapeKotlinStringLiteral()
            val proj = coreTestProjectResources.absolutePath.escapeKotlinStringLiteral()
            file.writeText(
                buildString {
                    appendLine("// Generated by Gradle task generateNativeResourceRoot — do not edit.")
                    appendLine("package cz.vutbr.fit.interlockSim.util")
                    appendLine()
                    appendLine("internal val NATIVE_RESOURCE_ROOTS: List<String> =")
                    appendLine("\tlistOf(")
                    appendLine("\t\t\"$main\",")
                    appendLine("\t\t\"$test\",")
                    appendLine("\t\t\"$proj\"")
                    appendLine("\t)")
                },
            )
        }
    }

if (isLinuxHost) {
    kotlin.sourceSets.named("nativeMain") {
        kotlin.srcDir(nativeResourceRootDir)
    }

    tasks.named("compileKotlinLinuxX64").configure { dependsOn(generateNativeResourceRoot) }

    // ktlint's per-source-set check tasks consume the generated dir too; declare dependency explicitly
    // so Gradle doesn't warn about an implicit producer/consumer relationship.
    tasks
        .matching {
            it.name == "runKtlintCheckOverNativeMainSourceSet" ||
                it.name == "runKtlintFormatOverNativeMainSourceSet"
        }.configureEach { dependsOn(generateNativeResourceRoot) }
}

// ===========================================
// linuxX64 Test Output Configuration
// ===========================================

if (isLinuxHost) {
    tasks.named<org.jetbrains.kotlin.gradle.targets.native.tasks.KotlinNativeTest>("linuxX64Test") {
        // Gradle's TestOutputStore.onOutput is not thread-safe; KotlinTest forwards a native
        // test process's stdout/stderr on two separate reader threads, and concurrent calls
        // corrupt the binary result index. This later surfaces as "Could not write XML test
        // results" / IllegalArgumentException: Multiple entries with same key, failing the
        // task despite all tests passing. Unresolved upstream: gradle/gradle#33990 (KT-69896
        // tracks the Kotlin-side fix). No consumer reads this task's XML report, so disabling
        // it sidesteps the crash without losing anything — console output (via testLogging
        // below) still reports full pass/fail detail.
        reports.junitXml.required.set(false)
        reports.html.required.set(false)

        testLogging {
            events("passed", "skipped", "failed")
            exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL
            showExceptions = true
            showCauses = true
            showStackTraces = true
            showStandardStreams = false
            afterSuite(
                KotlinClosure2({ desc: TestDescriptor, result: TestResult ->
                    if (desc.parent == null) {
                        println("\n:core linuxX64 Test Results: ${result.resultType}")
                        println("  Tests run: ${result.testCount}")
                        println("  Passed: ${result.successfulTestCount}")
                        println("  Failed: ${result.failedTestCount}")
                        println("  Skipped: ${result.skippedTestCount}")
                    }
                }),
            )
        }
    }
}

// The combined HTML report of allTests reads the captured output of every test task. The race
// described above damages that output for linuxX64Test, and the Gradle 9 reader fails on it ("Index
// 101 out of bounds for length 2"). So the report covers the JVM tests only. allTests still runs
// linuxX64Test, and a failed native test fails that task itself: kotlin.tests.individualTaskReports
// in gradle.properties sees to that. Without it only allTests would fail, and allTests counts as up
// to date when just the native results change (they are no longer its input), so a native failure
// would pass unnoticed.
if (isLinuxHost) {
    tasks.named<org.jetbrains.kotlin.gradle.testing.internal.KotlinTestReport>("allTests") {
        testResults.setFrom(tasks.named<AbstractTestTask>("jvmTest").flatMap { it.binaryResultsDirectory })
    }
}

// ===========================================
// Integration Test Task
// ===========================================

val integrationTest by tasks.registering(Test::class) {
    group = "verification"
    description = "Run :core integration tests (tagged with @Tag(\"integration-test\"))"

    useJUnitPlatform {
        includeTags("integration-test")
        excludeTags("heavy-test")
    }

    maxParallelForks = 1

    testLogging {
        events("passed", "skipped", "failed")
        exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL
        showExceptions = true
        showCauses = true
        showStackTraces = true
        showStandardStreams = false

        afterSuite(
            KotlinClosure2({ desc: TestDescriptor, result: TestResult ->
                if (desc.parent == null) {
                    println("\n:core Integration Test Results: ${result.resultType}")
                    println("  Tests run: ${result.testCount}")
                    println("  Passed: ${result.successfulTestCount}")
                    println("  Failed: ${result.failedTestCount}")
                    println("  Skipped: ${result.skippedTestCount}")
                }
            }),
        )
    }

    reports {
        junitXml.required.set(true)
        junitXml.outputLocation.set(file("${layout.buildDirectory.get()}/test-results/integrationTest"))
        html.required.set(true)
        html.outputLocation.set(file("${layout.buildDirectory.get()}/reports/tests/integrationTest"))
    }

    ignoreFailures = false

    testClassesDirs =
        kotlin
            .jvm()
            .compilations["test"]
            .output.classesDirs
    classpath = kotlin.jvm().compilations["test"].runtimeDependencyFiles
}

// ===========================================
// Heavy Test Task
// ===========================================

val heavyTest by tasks.registering(Test::class) {
    group = "verification"
    description = "Run :core heavy tests (tagged with @Tag(\"heavy-test\")). " +
        "Run after changes to simulation logic to detect deadlocks, race conditions, or resource leaks."

    // Whole-task ceiling: a healthy run takes ~15 min; a wedged run (deadlocked
    // rep, hung Gradle test worker) must self-terminate instead of blocking forever.
    // Per-repetition deadlock detection is the @Timeout on the test method itself.
    timeout.set(Duration.ofMinutes(30))

    useJUnitPlatform {
        includeTags("heavy-test")
    }

    maxParallelForks = 1

    testLogging {
        events("passed", "skipped", "failed")
        exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL
        showExceptions = true
        showCauses = true
        showStackTraces = true
        showStandardStreams = false

        afterSuite(
            KotlinClosure2({ desc: TestDescriptor, result: TestResult ->
                if (desc.parent == null) {
                    println("\n:core Heavy Test Results: ${result.resultType}")
                    println("  Tests run: ${result.testCount}")
                    println("  Passed: ${result.successfulTestCount}")
                    println("  Failed: ${result.failedTestCount}")
                    println("  Skipped: ${result.skippedTestCount}")
                }
            }),
        )
    }

    reports {
        junitXml.required.set(true)
        junitXml.outputLocation.set(file("${layout.buildDirectory.get()}/test-results/heavyTest"))
        html.required.set(true)
        html.outputLocation.set(file("${layout.buildDirectory.get()}/reports/tests/heavyTest"))
    }

    ignoreFailures = false

    testClassesDirs =
        kotlin
            .jvm()
            .compilations["test"]
            .output.classesDirs
    classpath = kotlin.jvm().compilations["test"].runtimeDependencyFiles
}

// ===========================================
// SonarQube Configuration
// ===========================================

// The Kotlin analyzer needs the dependency classpath (sonar.java.libraries) for type
// resolution. The Gradle plugin auto-detects it from the java plugin's source sets, which a
// Kotlin Multiplatform project does not have, so :core has to supply it.
//
// It is written to a file by a task that belongs to :core, so the configuration is resolved
// in its OWN project context. That is what keeps it clear of the Gradle 9 cross-project
// resolution error (issue #1000).
val sonarJavaLibrariesFile = layout.buildDirectory.file("sonar/java-libraries.txt")

val sonarJavaLibraries by tasks.registering {
    group = "verification"
    description = "Write :core's jvm compile classpath for the Sonar Kotlin analyzer"

    val classpath = configurations.named("jvmCompileClasspath")
    val out = sonarJavaLibrariesFile
    inputs.files(classpath)
    outputs.file(out)

    doLast {
        val target = out.get().asFile
        target.parentFile.mkdirs()
        target.writeText(classpath.get().files.joinToString(",") { it.absolutePath })
    }
}

// sonar.junit.reportPaths and sonar.coverage.jacoco.xmlReportPaths come from the
// interlocksim.sonar-module convention plugin (buildSrc), which adds the cross-module aggregate.
sonarModule {
    coverageReport.set(layout.buildDirectory.file("reports/jacoco/jvmTest/jacocoTestReport.xml"))
    junitReportPaths.set(
        listOf(
            "build/test-results/jvmTest",
            "build/test-results/integrationTest",
            "build/test-results/docLineAnchorCheck",
            "build/test-results/dtMaxSingleSiteCheck",
            "build/test-results/navListingCallersCheck",
            "build/test-results/crossThreadStopCheck",
            "build/test-results/armCommandExecutionFactoryCheck",
            "build/test-results/emptyRouteTableCheck",
            "build/test-results/renewRouteProducerCheck",
            "build/test-results/deferredCancelRegistrationCheck",
            "build/test-results/retiredDecisionTypesCheck",
        ),
    )
}

// :core declares its own Sonar paths. The root build.gradle.kts deliberately lists none,
// so nothing is indexed twice (Issue #762).
//
// The plugin auto-detects sonar.sources and sonar.tests for a Kotlin Multiplatform project,
// but NOT sonar.java.binaries and NOT sonar.java.libraries: those come from the java plugin's
// source sets, which a KMP project does not have. The Kotlin analyzer needs both for type
// resolution, so they are wired here from the jvm target.
//
// jvmCompileClasspath is this project's OWN configuration, so resolving it here is safe —
// it is exactly the cross-project resolution that issue #1000 was about that we must avoid.
sonar {
    properties {
        property("sonar.java.binaries", "build/classes/kotlin/jvm/main")
        property("sonar.java.test.binaries", "build/classes/kotlin/jvm/test")
        // Read from the file that :core:sonarJavaLibraries writes. Resolving the configuration
        // here instead would repeat issue #1000: the sonar {} properties block is evaluated
        // lazily during the ROOT :sonar task, so touching :core's own configuration from there
        // is cross-project resolution — a hard error on Gradle 9. Reading a file is plain IO.
        val librariesFile = sonarJavaLibrariesFile.get().asFile
        property(
            "sonar.java.libraries",
            if (librariesFile.isFile) librariesFile.readText() else "",
        )
        // nativeMain compiles to linuxX64. JaCoCo cannot instrument native code; that
        // coverage comes from :core:linuxX64Test instead. Paths are module-relative.
        // RequireFunctions.kt declares all nine public functions inline, so the compiler copies
        // each body into its call site: JaCoCo credits the caller and the synthetic non-inlined
        // copy in the class file is never executed, leaving the file permanently unmeasurable.
        // It is already covered by core/src/jvmTest/kotlin/cz/vutbr/fit/interlockSim/exceptions/
        // RequireFunctionsTest.kt and desktop-ui/src/test/kotlin/cz/vutbr/fit/interlockSim/
        // exceptions/RequireFunctionsTest.kt.
        // Tracked by Issue #1022. Removal condition: permanent, unless these nine functions stop
        // being `inline` — there is no test that can move this number while they stay inline.
        property(
            "sonar.coverage.exclusions",
            "src/nativeMain/**,src/commonMain/kotlin/cz/vutbr/fit/interlockSim/exceptions/RequireFunctions.kt",
        )
    }
}

// ===========================================
// JaCoCo Configuration
// ===========================================

// The engine pin comes from the interlocksim.jacoco convention plugin (buildSrc).
val jacocoTestReport by tasks.registering(JacocoReport::class) {
    dependsOn(tasks.named("jvmTest"))
    mustRunAfter(tasks.named("integrationTest"))

    executionData.setFrom(
        fileTree(layout.buildDirectory).include("jacoco/*.exec"),
    )
    sourceDirectories.setFrom(
        files("src/commonMain/kotlin", "src/jvmMain/kotlin"),
    )
    classDirectories.setFrom(
        fileTree(layout.buildDirectory.dir("classes/kotlin/jvm/main")),
    )

    reports {
        xml.required.set(true)
        xml.outputLocation.set(layout.buildDirectory.file("reports/jacoco/jvmTest/jacocoTestReport.xml"))
        html.required.set(true)
        html.outputLocation.set(layout.buildDirectory.dir("reports/jacoco/jvmTest/html"))
        csv.required.set(false)
    }
}

tasks.named("jvmTest") {
    finalizedBy(jacocoTestReport)
}

// ===========================================
// Doc line-anchor tripwire task (Issue #1230)
// ===========================================
// DocLineAnchorTripwireTest reads every docs/**/*.md page and every *.kt file of the repository,
// none of which is an input of :core:jvmTest, so a docs-only change or a .kt edit in another
// module could reuse an UP-TO-DATE or FROM-CACHE jvmTest result and skip the tripwire. The test
// therefore runs on its own task that declares both trees as inputs, and jvmTest leaves it out.
// The directories neither side looks into are ONE list (anchorSkippedDirectories): it builds the
// excludes below and is handed to the test as the system property anchorSkippedDirectories, where
// DocLineAnchorTripwireTest compares it with its own SKIPPED_DIRECTORIES and fails on any difference.
//
// jvmTest is finalizedBy this task: every build that runs :core:jvmTest (root `test`, `build`,
// a non-re-use `sonar`, jacocoAggregatedReport) runs the tripwire too, and `check` depends on
// it explicitly.
// The working directory stays the default (the project directory): the test finds the repository
// root by walking up from there.

val anchorSkippedDirectories =
    listOf("build", ".git", ".gradle", ".kotlin", ".idea", ".worktrees", ".claude", "node_modules")

val docLineAnchorCheck by tasks.registering(Test::class) {
    group = "verification"
    description = "Run DocLineAnchorTripwireTest (Issue #1205) with the docs and .kt trees it scans as inputs"

    useJUnitPlatform()
    filter {
        includeTestsMatching("*.DocLineAnchorTripwireTest")
        isFailOnNoMatchingTests = true
    }

    testClassesDirs =
        kotlin
            .jvm()
            .compilations["test"]
            .output.classesDirs
    classpath = kotlin.jvm().compilations["test"].runtimeDependencyFiles

    inputs
        .files(fileTree(rootDir.resolve("docs")) { include("**/*.md") })
        .withPropertyName("anchorDocs")
        .withPathSensitivity(PathSensitivity.RELATIVE)
    inputs
        .files(
            fileTree(rootDir) {
                include("**/*.kt")
                exclude(anchorSkippedDirectories.map { "**/$it/**" })
            },
        ).withPropertyName("anchorSources")
        .withPathSensitivity(PathSensitivity.RELATIVE)

    systemProperty("anchorSkippedDirectories", anchorSkippedDirectories.joinToString(","))

    // Its coverage adds nothing; a separate .exec would only sit next to the jvmTest and
    // integrationTest data the JaCoCo reports read.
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
        junitXml.outputLocation.set(file("${layout.buildDirectory.get()}/test-results/docLineAnchorCheck"))
        html.required.set(true)
        html.outputLocation.set(file("${layout.buildDirectory.get()}/reports/tests/docLineAnchorCheck"))
    }
}

// ===========================================
// dtMax single-site tripwire task (Issue #1377)
// ===========================================
// DtMaxSingleSiteTripwireTest greps the .kt files of every source set of every top-level module
// (<module>/src/<sourceSet>/...) for a `dtMax = …` statement. Only core/src is an input of
// :core:jvmTest, so a new override in desktop-ui or dispatcher-agent alone left jvmTest
// UP-TO-DATE and the tripwire unchecked. Cloned from docLineAnchorCheck: the test runs on its own
// task that declares the scanned trees as inputs, jvmTest leaves it out and is finalizedBy it,
// and `check` depends on it. The excludes are top-level only (they keep Gradle from walking
// .worktrees and the like); no scanned tree lies below them.

val dtMaxSingleSiteCheck by tasks.registering(Test::class) {
    group = "verification"
    description = "Run DtMaxSingleSiteTripwireTest (Issue #1160) with every module's src trees as inputs"

    useJUnitPlatform()
    filter {
        includeTestsMatching("*.DtMaxSingleSiteTripwireTest")
        isFailOnNoMatchingTests = true
    }

    testClassesDirs =
        kotlin
            .jvm()
            .compilations["test"]
            .output.classesDirs
    classpath = kotlin.jvm().compilations["test"].runtimeDependencyFiles

    inputs
        .files(
            fileTree(rootDir) {
                include("*/src/**/*.kt")
                exclude(anchorSkippedDirectories.map { "$it/**" })
            },
        ).withPropertyName("dtMaxScannedSources")
        .withPathSensitivity(PathSensitivity.RELATIVE)

    // Same reason as docLineAnchorCheck: its coverage adds nothing to the JaCoCo reports.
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
        junitXml.outputLocation.set(file("${layout.buildDirectory.get()}/test-results/dtMaxSingleSiteCheck"))
        html.required.set(true)
        html.outputLocation.set(file("${layout.buildDirectory.get()}/reports/tests/dtMaxSingleSiteCheck"))
    }
}

// ===========================================
// Switch-blind listing tripwire task (Issue #1466; cloned from dtMaxSingleSiteCheck, #1377)
// ===========================================
// SwitchBlindListingCallersTest scans the listed main source trees of every module (a missing tree
// fails the test loudly); those trees are otherwise no input of :core:jvmTest.

val navListingCallersCheck by tasks.registering(Test::class) {
    group = "verification"
    description = "Run SwitchBlindListingCallersTest (Issue #1466) with the main source trees it scans as inputs"

    useJUnitPlatform()
    filter {
        includeTestsMatching("*.SwitchBlindListingCallersTest")
        isFailOnNoMatchingTests = true
    }

    testClassesDirs =
        kotlin
            .jvm()
            .compilations["test"]
            .output.classesDirs
    classpath = kotlin.jvm().compilations["test"].runtimeDependencyFiles

    inputs
        .files(
            fileTree(rootDir) {
                include("*/src/**/*.kt")
                exclude(anchorSkippedDirectories.map { "$it/**" })
            },
        ).withPropertyName("navListingScannedSources")
        .withPathSensitivity(PathSensitivity.RELATIVE)

    // Same reason as the other tripwire tasks: its coverage adds nothing to the JaCoCo reports.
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
        junitXml.outputLocation.set(file("${layout.buildDirectory.get()}/test-results/navListingCallersCheck"))
        html.required.set(true)
        html.outputLocation.set(file("${layout.buildDirectory.get()}/reports/tests/navListingCallersCheck"))
    }
}

// ===========================================
// Cross-thread Simulation.stop() tripwire task (Issue #1485; cloned from navListingCallersCheck, #1466)
// ===========================================
// NoCrossThreadSimulationStopArchitectureTest scans the main source trees of every module; those trees
// are otherwise no input of :core:jvmTest.

val crossThreadStopCheck by tasks.registering(Test::class) {
    group = "verification"
    description =
        "Run NoCrossThreadSimulationStopArchitectureTest (Issue #1485) with the main source trees it scans as inputs"

    useJUnitPlatform()
    filter {
        includeTestsMatching("*.NoCrossThreadSimulationStopArchitectureTest")
        isFailOnNoMatchingTests = true
    }

    testClassesDirs =
        kotlin
            .jvm()
            .compilations["test"]
            .output.classesDirs
    classpath = kotlin.jvm().compilations["test"].runtimeDependencyFiles

    inputs
        .files(
            fileTree(rootDir) {
                include("*/src/**/*.kt")
                exclude(anchorSkippedDirectories.map { "$it/**" })
            },
        ).withPropertyName("crossThreadStopScannedSources")
        .withPathSensitivity(PathSensitivity.RELATIVE)

    // Same reason as the other tripwire tasks: its coverage adds nothing to the JaCoCo reports.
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
        junitXml.outputLocation.set(file("${layout.buildDirectory.get()}/test-results/crossThreadStopCheck"))
        html.required.set(true)
        html.outputLocation.set(file("${layout.buildDirectory.get()}/reports/tests/crossThreadStopCheck"))
    }
}

val armCommandExecutionFactoryCheck by tasks.registering(Test::class) {
    group = "verification"
    description =
        "Run ArmCommandExecutionFactoryArchitectureTest (Issue #1582) with the main source trees it scans as inputs"

    useJUnitPlatform()
    filter {
        includeTestsMatching("*.ArmCommandExecutionFactoryArchitectureTest")
        isFailOnNoMatchingTests = true
    }

    testClassesDirs =
        kotlin
            .jvm()
            .compilations["test"]
            .output.classesDirs
    classpath = kotlin.jvm().compilations["test"].runtimeDependencyFiles

    inputs
        .files(
            fileTree(rootDir) {
                include("*/src/**/*.kt")
                exclude(anchorSkippedDirectories.map { "$it/**" })
            },
        ).withPropertyName("armCommandExecutionFactoryScannedSources")
        .withPathSensitivity(PathSensitivity.RELATIVE)

    // Same reason as the other tripwire tasks: its coverage adds nothing to the JaCoCo reports.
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
        junitXml.outputLocation.set(
            file("${layout.buildDirectory.get()}/test-results/armCommandExecutionFactoryCheck"),
        )
        html.required.set(true)
        html.outputLocation.set(
            file("${layout.buildDirectory.get()}/reports/tests/armCommandExecutionFactoryCheck"),
        )
    }
}

// ===========================================
// Empty route table tripwire task (Issue #1588; cloned from armCommandExecutionFactoryCheck, #1582)
// ===========================================
// EmptyRouteTableTripwireTest scans the main source trees of every module; those trees are otherwise no
// input of :core:jvmTest.

val emptyRouteTableCheck by tasks.registering(Test::class) {
    group = "verification"
    description =
        "Run EmptyRouteTableTripwireTest (Issue #1588) with the main source trees it scans as inputs"

    useJUnitPlatform()
    filter {
        includeTestsMatching("*.EmptyRouteTableTripwireTest")
        isFailOnNoMatchingTests = true
    }

    testClassesDirs =
        kotlin
            .jvm()
            .compilations["test"]
            .output.classesDirs
    classpath = kotlin.jvm().compilations["test"].runtimeDependencyFiles

    inputs
        .files(
            fileTree(rootDir) {
                include("*/src/**/*.kt")
                exclude(anchorSkippedDirectories.map { "$it/**" })
            },
        ).withPropertyName("emptyRouteTableScannedSources")
        .withPathSensitivity(PathSensitivity.RELATIVE)

    // Same reason as the other tripwire tasks: its coverage adds nothing to the JaCoCo reports.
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
        junitXml.outputLocation.set(
            file("${layout.buildDirectory.get()}/test-results/emptyRouteTableCheck"),
        )
        html.required.set(true)
        html.outputLocation.set(
            file("${layout.buildDirectory.get()}/reports/tests/emptyRouteTableCheck"),
        )
    }
}

val renewRouteProducerCheck by tasks.registering(Test::class) {
    group = "verification"
    description =
        "Run RenewRouteProducerArchitectureTest (Issue #1589) with the main source trees it scans as inputs"

    useJUnitPlatform()
    filter {
        includeTestsMatching("*.RenewRouteProducerArchitectureTest")
        isFailOnNoMatchingTests = true
    }

    testClassesDirs =
        kotlin
            .jvm()
            .compilations["test"]
            .output.classesDirs
    classpath = kotlin.jvm().compilations["test"].runtimeDependencyFiles

    inputs
        .files(
            fileTree(rootDir) {
                include("*/src/**/*.kt")
                exclude(anchorSkippedDirectories.map { "$it/**" })
            },
        ).withPropertyName("renewRouteProducerScannedSources")
        .withPathSensitivity(PathSensitivity.RELATIVE)

    // Same reason as the other tripwire tasks: its coverage adds nothing to the JaCoCo reports.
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
        junitXml.outputLocation.set(
            file("${layout.buildDirectory.get()}/test-results/renewRouteProducerCheck"),
        )
        html.required.set(true)
        html.outputLocation.set(
            file("${layout.buildDirectory.get()}/reports/tests/renewRouteProducerCheck"),
        )
    }
}

val deferredCancelRegistrationCheck by tasks.registering(Test::class) {
    group = "verification"
    description =
        "Run DeferredCancelRegistrationArchitectureTest (Issue #1664) with the main source trees it scans as inputs"

    useJUnitPlatform()
    filter {
        includeTestsMatching("*.DeferredCancelRegistrationArchitectureTest")
        isFailOnNoMatchingTests = true
    }

    testClassesDirs =
        kotlin
            .jvm()
            .compilations["test"]
            .output.classesDirs
    classpath = kotlin.jvm().compilations["test"].runtimeDependencyFiles

    inputs
        .files(
            fileTree(rootDir) {
                include("*/src/**/*.kt")
                exclude(anchorSkippedDirectories.map { "$it/**" })
            },
        ).withPropertyName("deferredCancelRegistrationScannedSources")
        .withPathSensitivity(PathSensitivity.RELATIVE)

    // Same reason as the other tripwire tasks: its coverage adds nothing to the JaCoCo reports.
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
        junitXml.outputLocation.set(
            file("${layout.buildDirectory.get()}/test-results/deferredCancelRegistrationCheck"),
        )
        html.required.set(true)
        html.outputLocation.set(
            file("${layout.buildDirectory.get()}/reports/tests/deferredCancelRegistrationCheck"),
        )
    }
}

// ===========================================
// Retired decision types tripwire task (Issue #1634; cloned from dtMaxSingleSiteCheck, #1377)
// ===========================================
// RetiredDispatchDecisionArchitectureTest (#1634) and RetiredHoldDecisionArchitectureTest (#1483) scan the
// .kt files of every module's src trees; only core/src is an input of :core:jvmTest, so a retired name brought
// back in desktop-ui or dispatcher-agent alone left jvmTest UP-TO-DATE and both tripwires unchecked.

val retiredDecisionTypesCheck by tasks.registering(Test::class) {
    group = "verification"
    description =
        "Run the retired decision type tripwires (Issues #1483, #1634) with every module's src trees as inputs"

    useJUnitPlatform()
    filter {
        includeTestsMatching("*.RetiredDispatchDecisionArchitectureTest")
        includeTestsMatching("*.RetiredHoldDecisionArchitectureTest")
        isFailOnNoMatchingTests = true
    }

    testClassesDirs =
        kotlin
            .jvm()
            .compilations["test"]
            .output.classesDirs
    classpath = kotlin.jvm().compilations["test"].runtimeDependencyFiles

    inputs
        .files(
            fileTree(rootDir) {
                include("*/src/**/*.kt")
                exclude(anchorSkippedDirectories.map { "$it/**" })
            },
        ).withPropertyName("retiredDecisionTypesScannedSources")
        .withPathSensitivity(PathSensitivity.RELATIVE)

    // Same reason as the other tripwire tasks: its coverage adds nothing to the JaCoCo reports.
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
        junitXml.outputLocation.set(
            file("${layout.buildDirectory.get()}/test-results/retiredDecisionTypesCheck"),
        )
        html.required.set(true)
        html.outputLocation.set(
            file("${layout.buildDirectory.get()}/reports/tests/retiredDecisionTypesCheck"),
        )
    }
}

tasks.named<Test>("jvmTest") {
    filter.excludeTestsMatching("*.DocLineAnchorTripwireTest")
    filter.excludeTestsMatching("*.DtMaxSingleSiteTripwireTest")
    filter.excludeTestsMatching("*.SwitchBlindListingCallersTest")
    filter.excludeTestsMatching("*.NoCrossThreadSimulationStopArchitectureTest")
    filter.excludeTestsMatching("*.ArmCommandExecutionFactoryArchitectureTest")
    filter.excludeTestsMatching("*.EmptyRouteTableTripwireTest")
    filter.excludeTestsMatching("*.RenewRouteProducerArchitectureTest")
    filter.excludeTestsMatching("*.DeferredCancelRegistrationArchitectureTest")
    filter.excludeTestsMatching("*.RetiredDispatchDecisionArchitectureTest")
    filter.excludeTestsMatching("*.RetiredHoldDecisionArchitectureTest")
    finalizedBy(
        docLineAnchorCheck,
        dtMaxSingleSiteCheck,
        navListingCallersCheck,
        crossThreadStopCheck,
        armCommandExecutionFactoryCheck,
        emptyRouteTableCheck,
        renewRouteProducerCheck,
        deferredCancelRegistrationCheck,
        retiredDecisionTypesCheck,
    )
}

tasks.named("check") {
    dependsOn(
        docLineAnchorCheck,
        dtMaxSingleSiteCheck,
        navListingCallersCheck,
        crossThreadStopCheck,
        armCommandExecutionFactoryCheck,
        emptyRouteTableCheck,
        renewRouteProducerCheck,
        deferredCancelRegistrationCheck,
        retiredDecisionTypesCheck,
    )
}

// ===========================================
// Detekt Configuration
// ===========================================

// Shared settings come from the interlocksim.detekt convention plugin (buildSrc); only the
// source roots are this module's own. Ktlint is configured entirely by interlocksim.ktlint.
detekt {
    source.setFrom(
        "src/commonMain/kotlin",
        "src/commonTest/kotlin",
        "src/jvmMain/kotlin",
        "src/jvmTest/kotlin",
    )
}

// ===========================================
// checkKdisco dependency
// ===========================================

tasks.named("compileKotlinJvm") {
    dependsOn(rootProject.tasks.named("checkKdisco"))
}

// ===========================================
// CommonMain Purity Gate
// ===========================================
// Ensures commonMain stays free of JVM-only imports (java.*, javax.*, android.*)
// and JVM-only idioms (System.*). This is required for adding non-JVM KMP targets
// in the future.
//
// Detection strategy: deny-list of common known-bad patterns. Any match fails the build.
// This is simpler and less strict than a whitelist, but it is not comprehensive:
// it only catches the specific JVM-only patterns matched below.

val checkCoreCommonMainPurity by tasks.registering {
    group = "verification"
    description = "Verify :core commonMain contains no java.*, javax.*, android.* imports or System.* calls"

    val commonMainDir = file("src/commonMain/kotlin")
    inputs
        .dir(commonMainDir)
        .withPathSensitivity(org.gradle.api.tasks.PathSensitivity.RELATIVE)

    doLast {
        if (!commonMainDir.exists()) {
            logger.info("commonMain directory {} does not exist, skipping purity check.", commonMainDir)
            return@doLast
        }

        // Catch import-level java.*/javax.*/android.* references
        val importRegex = Regex("^import\\s+(java|javax|android)\\..*")
        // Catch inline fully-qualified java.* references (e.g. java.util.TreeSet, java.lang.*)
        val inlineJavaRegex = Regex("(?<![\\w])java\\.[a-z]")
        // Catch inline fully-qualified android.* references (e.g. android.os.Bundle)
        val inlineAndroidRegex = Regex("(?<![\\w])android\\.[a-zA-Z]")
        // Catch System.* calls (java.lang.System is implicitly available on JVM only)
        val systemRegex = Regex("(?<![\\w.])System\\.[a-zA-Z]")
        val violations = mutableListOf<String>()

        commonMainDir.walkTopDown().filter { it.isFile && it.extension == "kt" }.forEach { file ->
            val lines = file.readLines()
            lines.forEachIndexed { index, line ->
                val trimmed = line.trim()
                // Skip comment lines
                if (trimmed.startsWith("//") ||
                    trimmed.startsWith("*") ||
                    trimmed.startsWith("/*")
                ) {
                    return@forEachIndexed
                }
                val hasViolation =
                    importRegex.containsMatchIn(line) ||
                        inlineJavaRegex.containsMatchIn(line) ||
                        inlineAndroidRegex.containsMatchIn(line) ||
                        systemRegex.containsMatchIn(line)
                if (hasViolation) {
                    if (violations.isEmpty() || violations.last() != file.path) {
                        println("PURITY VIOLATION: ${file.path}")
                        violations.add(file.path)
                    }
                    println("${index + 1}: $line")
                }
            }
        }

        if (violations.isNotEmpty()) {
            throw org.gradle.api.GradleException(
                "ERROR: commonMain contains JVM-only code. Move java.*/javax.*/android.*/System.* usages to jvmMain.",
            )
        }

        println("commonMain purity check passed - no JVM-only code found.")
    }
}

tasks.named("check") {
    dependsOn(checkCoreCommonMainPurity)
}
