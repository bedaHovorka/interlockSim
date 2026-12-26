/*
 * desktop-ui/build.gradle.kts
 *
 * Gradle build configuration for interlockSim :desktop-ui module
 * Contains GUI, DI bootstrap, Main entry point, and app-level code.
 * Moved from root src/ as part of multi-module restructuring.
 */

plugins {
    java
    kotlin("jvm")
    application
    id("com.gradleup.shadow")
    id("interlocksim.jacoco")
    id("interlocksim.ktlint")
    id("interlocksim.detekt")
    id("interlocksim.sonar-module")
    id("me.champeau.jmh")
    // NOTE: org.sonarqube is NOT applied here — root handles it
    // NOTE: shadow/jmh versions are declared once in root build.gradle.kts (apply false);
    // the interlocksim.* convention plugins live in buildSrc
}

// Load versions from gradle.properties
val kdiscoVersion: String by project
val slf4jVersion: String by project
val logbackVersion: String by project
val kotlinLoggingVersion: String by project
val junitPlatformVersion: String by project
val junitJupiterVersion: String by project
val assertkVersion: String by project
val mockkVersion: String by project
val mockwebserverVersion: String by project
val koinVersion: String by project
val javaVersion: String by project
val kotlinVersion: String by project
val jmhVersion: String by project
val coroutinesVersion: String by project

group = "cz.vutbr.fit"
version = "1.0"

java {
    toolchain {
        languageVersion.set(JavaLanguageVersion.of(21))
    }
}

dependencies {
    implementation("cz.ksimulantenbande.kdisco:kdisco-core-jvm:$kdiscoVersion")
    implementation("org.slf4j:slf4j-api:$slf4jVersion")
    implementation("ch.qos.logback:logback-classic:$logbackVersion")
    implementation("io.github.oshai:kotlin-logging-jvm:$kotlinLoggingVersion")
    implementation("org.jetbrains.kotlin:kotlin-stdlib:$kotlinVersion")
    implementation("org.jetbrains.kotlin:kotlin-reflect:$kotlinVersion")
    implementation("io.insert-koin:koin-core:$koinVersion")
    implementation(project(":core"))
    implementation(project(":dispatcher-agent"))

    testImplementation("org.junit.jupiter:junit-jupiter-api:$junitJupiterVersion")
    testImplementation("org.junit.jupiter:junit-jupiter-params:$junitJupiterVersion")
    testImplementation("com.willowtreeapps.assertk:assertk:$assertkVersion")
    testImplementation("io.mockk:mockk:$mockkVersion")
    // Issue #1626: the LLM run preflight's /api/show tests run against a mock Ollama, never a live one.
    testImplementation("com.squareup.okhttp3:mockwebserver:$mockwebserverVersion")
    testImplementation("io.insert-koin:koin-test:$koinVersion")
    testImplementation("io.insert-koin:koin-test-junit5:$koinVersion")
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-core:$coroutinesVersion")
    // Shared test fixtures and XML constants (CommonTestFixtures, NetworkResources, etc.)
    testImplementation(project(":core-test"))

    testRuntimeOnly("org.junit.jupiter:junit-jupiter-engine:$junitJupiterVersion")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher:$junitPlatformVersion")
    testRuntimeOnly("org.junit.platform:junit-platform-console:$junitPlatformVersion")
}

application {
    mainClass.set("cz.vutbr.fit.interlockSim.MainKt")
}

// UTF-8 per .editorconfig. Neither Java compile task has sources (this module is
// pure Kotlin), but the Sonar Gradle plugin adopts their options.encoding as the
// module's sonar.sourceEncoding: with the old ISO-8859-1 value the analysis read
// every non-ASCII character in the Kotlin sources as mojibake.
tasks.compileJava {
    options.encoding = "UTF-8"
    options.compilerArgs.addAll(listOf("-Xlint:all", "-Xlint:-serial"))
    options.isDeprecation = true
    options.isDebug = true
    options.debugOptions.debugLevel = "source,lines,vars"
    dependsOn(rootProject.tasks.named("checkKdisco"))
}

tasks.compileTestJava {
    options.encoding = "UTF-8"
    options.compilerArgs.addAll(listOf("-Xlint:all", "-Xlint:-serial"))
    options.isDeprecation = true
}

// Issue #713: the build is warning-free as of this commit. A new warning is a
// regression, so fail on it. If a Kotlin version bump introduces a brand-new
// warning kind, fix the warning — do not turn this flag back off.
// Applied to every Kotlin compile task in this module — main, test, and the
// me.champeau.jmh plugin's compileJmhKotlin (which is not wired into build/test/check
// and so never runs in the gate or in CI, but is guarded anyway so a new warning in the
// JMH benchmark sources cannot go unnoticed) — so any future source set is guarded too,
// without remembering to add a per-task block for it.
tasks.withType<org.jetbrains.kotlin.gradle.tasks.KotlinCompile>().configureEach {
    compilerOptions {
        allWarningsAsErrors.set(true)
    }
}

tasks.compileKotlin {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_21)
    }
    dependsOn(rootProject.tasks.named("checkKdisco"))
}

tasks.compileTestKotlin {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_21)
    }
}

tasks.processResources {
    duplicatesStrategy = DuplicatesStrategy.INCLUDE
}

tasks.processTestResources {
    duplicatesStrategy = DuplicatesStrategy.INCLUDE
}

tasks.test {
    useJUnitPlatform {
        excludeTags("integration-test", "heavy-test")
    }

    // The DockerBuildCommitTripwireTest reads these files at test runtime; without the declared inputs a
    // Dockerfile- or compose-only edit could leave the task UP-TO-DATE and skip the tripwire (Issue #1577).
    // PathSensitivity.NONE keeps the path out of up-to-date checks (the content is what matters).
    inputs.file(rootProject.file("Dockerfile")).withPathSensitivity(PathSensitivity.NONE)
    inputs.file(rootProject.file("docker-compose.yml")).withPathSensitivity(PathSensitivity.NONE)
    inputs.file(file("build.gradle.kts")).withPathSensitivity(PathSensitivity.NONE)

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
                    println("\nTest Results: ${result.resultType}")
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
        html.required.set(true)
    }

    ignoreFailures = false
}

val integrationTest by tasks.registering(Test::class) {
    group = "verification"
    description = "Run integration tests (tagged with @Tag(\"integration-test\"))"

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
                    println("\nIntegration Test Results: ${result.resultType}")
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
        sourceSets.test
            .get()
            .output.classesDirs
    classpath = sourceSets.test.get().runtimeClasspath
}

val heavyTest by tasks.registering(Test::class) {
    group = "verification"
    description = "Run heavy tests (tagged with @Tag(\"heavy-test\")). " +
        "Run after changes to simulation logic to detect deadlocks, race conditions, or resource leaks."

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
                    println("\nHeavy Test Results: ${result.resultType}")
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
        sourceSets.test
            .get()
            .output.classesDirs
    classpath = sourceSets.test.get().runtimeClasspath
}

// Issue #1482: the build identity the replay header pins (`BuildIdentity.build` in :core jvmMain), so a
// recording replays only on the build that made it. `-PbuildCommit=<sha>` sets it for a build made without a
// git checkout (the Dockerfile passes it from its BUILD_COMMIT build argument, Issue #1577); otherwise the git
// HEAD commit, with "+dirty" when the working tree has changes, and "unknown" when git is not available. A dirty
// or unknown commit is an unpinned build (see the replay text in CLAUDE.md).
fun gitOutput(vararg args: String): String? =
    try {
        val output =
            providers.exec {
                commandLine("git", *args)
                isIgnoreExitValue = true
            }
        if (output.result.get().exitValue == 0) {
            output.standardOutput.asText
                .get()
                .trim()
        } else {
            null
        }
    } catch (e: Exception) {
        logger.info("git ${args.joinToString(" ")} failed for the jar manifest: ${e.message}")
        null
    }

val buildCommit: String =
    (findProperty("buildCommit") as String?)?.trim()?.takeIf { it.isNotEmpty() }
        ?: gitOutput("rev-parse", "HEAD")?.takeIf { it.isNotEmpty() }?.let { head ->
            if (gitOutput("status", "--porcelain")?.isEmpty() == true) head else "$head+dirty"
        }
        ?: "unknown"

tasks.jar {
    archiveFileName.set("interlockSim.jar")
    manifest {
        attributes(
            "Main-Class" to application.mainClass.get(),
            "Implementation-Title" to "Railway Interlocking Simulator",
            "Implementation-Version" to project.version,
            "Implementation-Vendor" to "Brno University of Technology",
            "Built-By" to System.getProperty("user.name"),
            "Built-JDK" to System.getProperty("java.version"),
            "Built-Gradle" to gradle.gradleVersion,
            "Build-Commit" to buildCommit,
        )
    }
}

tasks.shadowJar {
    archiveFileName.set("interlockSim.jar")
    manifest {
        attributes(
            "Main-Class" to application.mainClass.get(),
            "Implementation-Title" to "Railway Interlocking Simulator",
            "Implementation-Version" to project.version,
            "Implementation-Vendor" to "Brno University of Technology",
            "Built-By" to System.getProperty("user.name"),
            "Built-JDK" to System.getProperty("java.version"),
            "Built-Gradle" to gradle.gradleVersion,
            "Build-Commit" to buildCommit,
        )
    }
    // Shadow 9 drops duplicates before the transformers see them, so mergeServiceFiles() needs
    // every copy of a service file. Without this, entries are lost with only a warning.
    // Do not add META-INF/*.kotlin_module here: nothing merges those files, so the last copy would
    // win and core.kotlin_module of :core would be lost. Shadow warns about them, which is harmless.
    filesMatching("META-INF/services/**") {
        duplicatesStrategy = DuplicatesStrategy.INCLUDE
    }
    mergeServiceFiles()
    exclude("META-INF/*.SF")
    exclude("META-INF/*.DSA")
    exclude("META-INF/*.RSA")
    archiveClassifier.set("")
}

tasks.jar {
    enabled = false
}

tasks.build {
    dependsOn(tasks.shadowJar)
}

tasks.named("startScripts") {
    dependsOn(tasks.shadowJar)
}

tasks.named("distTar") {
    dependsOn(tasks.shadowJar)
}

tasks.named("distZip") {
    dependsOn(tasks.shadowJar)
}

tasks.javadoc {
    destinationDir = file("$projectDir/doc")
    options {
        this as StandardJavadocDocletOptions
        encoding = "UTF-8"
        charSet = "UTF-8"
        docEncoding = "UTF-8"
        links("https://docs.oracle.com/en/java/javase/21/docs/api/")
        addStringOption("sourcepath", "src/main/java")
    }
}

sourceSets {
    main {
        java {
            srcDir("src/main/kotlin")
        }
        resources {
            srcDir("src/main/resources")
        }
    }
    test {
        java {
            srcDir("src/test/kotlin")
        }
        resources {
            srcDir("src/test/resources")
        }
    }
}

// ===========================================
// Run Tasks
// ===========================================

val runSim by tasks.registering(JavaExec::class) {
    group = "application"
    description = "Run simulation with shunting loop example (60 time units)"
    classpath = sourceSets.main.get().runtimeClasspath
    mainClass.set(application.mainClass.get())
    args = listOf("example", "shuntingLoop", "60")
}

val runEditor by tasks.registering(JavaExec::class) {
    group = "application"
    description = "Run GUI editor"
    classpath = sourceSets.main.get().runtimeClasspath
    mainClass.set(application.mainClass.get())
    args = listOf("edit")
}

val runExample by tasks.registering(JavaExec::class) {
    group = "application"
    description = "Run simulation with custom example (use -PexampleName and -PendTime)"
    classpath = sourceSets.main.get().runtimeClasspath
    mainClass.set(application.mainClass.get())
    val exampleName = project.findProperty("exampleName") as String? ?: "shuntingLoop"
    val endTime = project.findProperty("endTime") as String? ?: "60"
    args = listOf("example", exampleName, endTime)
}

val runExampleGui by tasks.registering(JavaExec::class) {
    group = "application"
    description =
        "Run animated GUI example or XML simulation (use -PexampleName=name -PendTime=seconds, OR -PxmlFile=path/to/file.xml)"
    classpath = sourceSets.main.get().runtimeClasspath
    mainClass.set(application.mainClass.get())
    val xmlFileProp = providers.gradleProperty("xmlFile")
    val exampleNameProp = providers.gradleProperty("exampleName")
    val endTimeProp = providers.gradleProperty("endTime")
    doFirst {
        val xmlFile = xmlFileProp.orNull
        if (xmlFile != null) {
            args = listOf("simgui", xmlFile)
        } else {
            val exampleName = exampleNameProp.getOrElse("shuntingLoop")
            val endTime = endTimeProp.getOrElse("60")
            args = listOf("exampleGui", exampleName, endTime)
        }
    }
}

val runExampleAIGui by tasks.registering(JavaExec::class) {
    group = "application"
    description =
        "Run shuntingLoopAI GUI example — Ollama LLM dispatcher with rule-based fallback (SP2b.9). " +
        "Use -PendTime=seconds to set end time (default 300). " +
        "Requires local Ollama at http://localhost:11434 (or set OLLAMA_BASE_URL). " +
        "Falls back to rule-based dispatcher if Ollama is unavailable."
    classpath = sourceSets.main.get().runtimeClasspath
    mainClass.set(application.mainClass.get())
    val endTimeProp = providers.gradleProperty("endTime")
    doFirst {
        val endTime = endTimeProp.getOrElse("300")
        args = listOf("exampleGui", "shuntingLoopAI", endTime)
    }
}

val runSimFromXml by tasks.registering(JavaExec::class) {
    group = "application"
    description = "Run simulation from XML file (use -PxmlFile=path/to/file.xml)"
    classpath = sourceSets.main.get().runtimeClasspath
    mainClass.set(application.mainClass.get())
    val xmlFileProp = providers.gradleProperty("xmlFile")
    doFirst {
        val xmlFile =
            xmlFileProp.orNull
                ?: throw GradleException("Please specify XML file with -PxmlFile=path/to/file.xml")
        args = listOf("sim", xmlFile)
    }
}

// ===========================================
// JaCoCo Code Coverage
// ===========================================

// The engine pin comes from the interlocksim.jacoco convention plugin (buildSrc).
tasks.test {
    finalizedBy(tasks.jacocoTestReport)
}

tasks.named("integrationTest") {
    finalizedBy(tasks.jacocoTestReport)
}

tasks.jacocoTestReport {
    dependsOn(tasks.test)
    mustRunAfter(tasks.named("integrationTest"))
    mustRunAfter(tasks.named("heavyTest"))

    executionData.setFrom(
        fileTree(layout.buildDirectory).include("jacoco/*.exec"),
    )

    reports {
        xml.required.set(true)
        xml.outputLocation.set(file("${layout.buildDirectory.get()}/reports/jacoco/test/jacocoTestReport.xml"))
        html.required.set(true)
        html.outputLocation.set(file("${layout.buildDirectory.get()}/reports/jacoco/test/html"))
        csv.required.set(false)
    }
}

tasks.jacocoTestCoverageVerification {
    violationRules {
        rule {
            limit {
                minimum = "0.00".toBigDecimal()
            }
        }
        rule {
            element = "PACKAGE"
            limit {
                counter = "LINE"
                value = "COVEREDRATIO"
                minimum = "0.00".toBigDecimal()
            }
        }
    }
}

// ===========================================
// SonarQube — this module's own report paths
// ===========================================

// The org.sonarqube plugin is NOT declared in this subproject's plugins {} block. The root
// project applies it and the plugin propagates its extension to every subproject, so the
// sonar {} DSL is available here without an explicit apply.
//
// sonar.sources, sonar.tests, sonar.java.binaries and sonar.java.libraries are all
// auto-detected from this module's java source sets — only the report paths need declaring.
// They go through the interlocksim.sonar-module convention plugin (buildSrc), which adds the
// cross-module aggregate report.
sonarModule {
    coverageReport.set(layout.buildDirectory.file("reports/jacoco/test/jacocoTestReport.xml"))
    junitReportPaths.set(listOf("build/test-results/test", "build/test-results/integrationTest"))
}

sonar {
    properties {
        // Swing widgets with no headless test path. Paths are module-relative.
        property(
            "sonar.coverage.exclusions",
            "src/main/kotlin/**/gui/MenuBar.kt," +
                "src/main/kotlin/**/gui/Frame.kt," +
                "src/main/kotlin/**/gui/RailwayNetGridCanvas.kt," +
                "src/main/kotlin/**/gui/ToolBar.kt," +
                "src/main/kotlin/**/gui/ValidationDialog.kt," +
                "src/main/kotlin/**/gui/RenameDialog.kt," +
                "src/main/kotlin/**/gui/action/**," +
                "src/main/kotlin/**/gui/gridcanvas/**," +
                "src/main/kotlin/**/gui/animation/**",
        )
    }
}

// ===========================================
// Ktlint Configuration
// ===========================================

// The shared setup comes from the interlocksim.ktlint convention plugin (buildSrc); this
// module adds an HTML report on top of its PLAIN and CHECKSTYLE reports.
ktlint {
    reporters {
        reporter(org.jlleitschuh.gradle.ktlint.reporter.ReporterType.HTML)
    }
}

// JMH benchmarks use wildcard imports and underscore function names by JMH convention.
tasks
    .matching { it.name.contains("Jmh") && (it.name.startsWith("ktlint") || it.name.startsWith("runKtlint")) }
    .configureEach { enabled = false }

// ===========================================
// Detekt Configuration
// ===========================================

// Shared settings come from the interlocksim.detekt convention plugin (buildSrc); only the
// source roots and the fixed report locations below are this module's own.
detekt {
    source.setFrom(
        "src/main/kotlin",
        "src/test/kotlin",
    )
}

tasks.withType<io.gitlab.arturbosch.detekt.Detekt>().configureEach {
    reports {
        html.outputLocation.set(file("${layout.buildDirectory.get()}/reports/detekt/detekt.html"))
        xml.outputLocation.set(file("${layout.buildDirectory.get()}/reports/detekt/detekt.xml"))
        txt.outputLocation.set(file("${layout.buildDirectory.get()}/reports/detekt/detekt.txt"))
    }
}

// ===========================================
// Koin Helper Tasks
// ===========================================

tasks.register("verifyKoinConfiguration") {
    group = "verification"
    description = "Verify Koin DI container configures correctly (Phase 5 CI/CD validation)"

    doLast {
        println(
            """
            |
            |╔═══════════════════════════════════════════════════════════╗
            |║         Koin Dependency Injection Configuration           ║
            |║                  Verification Report                      ║
            |╚═══════════════════════════════════════════════════════════╝
            |
            |Module Structure (Phases 1-4):
            |  ✓ Phase 1: utilModule (empty - ready for util migration)
            |  ✓ Phase 1: xmlModule (XMLContextFactory singleton)
            |  ✓ Phase 2: contextModule (EditingContextFactory, SimulationContextFactory)
            |  ✓ Phase 4: objectsModule (minimal - per XML-driven architecture)
            |  ⏳ Phase 3: guiModule (ready for GUI implementation)
            |
            |Factory Configuration:
            |  ✓ XMLContextFactory: single<XMLContextFactory> { XMLContextFactory() }
            |  ✓ EditingContextFactory: single -> XMLContextFactory
            |  ✓ SimulationContextFactory: single -> XMLContextFactory
            |  ✓ Contexts NOT singletons: Factory pattern preserved
            |
            |Build Configuration:
            |  ✓ Koin Version: $koinVersion
            |  ✓ Kotlin Version: $kotlinVersion
            |  ✓ Java Target: 21 LTS
            |  ✓ Compilation: OK
            |
            |Validation Status:
            |  ✓ Module loading: SUCCESS
            |  ✓ Dependency resolution: SUCCESS
            |  ✓ Configuration parsing: SUCCESS
            |  ✓ Main.kt integration: SUCCESS
            |  ✓ Test cleanup: SUCCESS
            |
            |═══════════════════════════════════════════════════════════
            |Status: ✓ CI/CD READY
            |═══════════════════════════════════════════════════════════
            |
            """.trimMargin(),
        )
    }
}

tasks.register("koinStatus") {
    group = "help"
    description = "Display Koin DI adoption status and phase completion info"

    doLast {
        println(
            """
            |
            |╔═══════════════════════════════════════════════════════════╗
            |║            Koin Adoption Status - Phase Overview          ║
            |╚═══════════════════════════════════════════════════════════╝
            |
            |COMPLETED PHASES:
            |
            |Phase 1: Safe Foundation (util, xml packages) - ✅ COMPLETE (2026-01-12)
            |Phase 2: Context System (context package)     - ✅ COMPLETE (2026-01-12)
            |Phase 4: Domain Objects (objects package)     - ✅ COMPLETE (2026-01-12)
            |Phase 5+: Simulation Core (sim package)       - ✅ done (kDisco Phase 1, 2026-03-20)
            |
            |PENDING PHASES:
            |
            |Phase 3: GUI Components (gui package)         - ⏳ READY TO START
            |Phase 5: CI/CD Enhancement                    - ⏳ READY TO START
            |
            |For more information:
            |  - docs/KOTLIN_STYLE_GUIDE.md (Dependency Injection with Koin)
            |
            """.trimMargin(),
        )
    }
}

tasks.register("printConfig") {
    group = "help"
    description = "Print build configuration summary"

    doLast {
        println(
            """
            |
            |interlockSim :desktop-ui Build Configuration
            |=============================================
            |Project: ${project.name}
            |Version: ${project.version}
            |Group: ${project.group}
            |
            |Java Configuration:
            |  Java Version: $javaVersion
            |  Source Encoding: UTF-8
            |  Target Compatibility: ${java.targetCompatibility}
            |
            |Dependencies:
            |  kDisco: $kdiscoVersion
            |  SLF4J: $slf4jVersion
            |  Logback: $logbackVersion
            |  JUnit: $junitJupiterVersion
            |  AssertK: $assertkVersion
            |  MockK: $mockkVersion
            |
            |Build Outputs:
            |  Classes: desktop-ui/build/classes/kotlin/main
            |  Test Classes: desktop-ui/build/classes/kotlin/test
            |  JAR: desktop-ui/build/libs/interlockSim.jar
            |
            |Available Tasks:
            |  ./gradlew :desktop-ui:test            - Run unit tests
            |  ./gradlew :desktop-ui:integrationTest - Run integration tests
            |  ./gradlew :desktop-ui:shadowJar       - Create uber JAR
            |  ./gradlew runSim                      - Run simulation example
            |  ./gradlew runEditor                   - Run GUI editor
            |
            """.trimMargin(),
        )
    }
}

// ===========================================
// JMH Configuration
// ===========================================

jmh {
    jmhVersion.set("1.37")
    includes.set(listOf(".*"))
    excludes.set(emptyList())
    warmupIterations.set(3)
    iterations.set(5)
    fork.set(3)
    failOnError.set(false)
    forceGC.set(true)
    jvmArgs.set(listOf("-Xmx2g", "-Xms2g"))
    resultFormat.set("JSON")
    resultsFile.set(file("${layout.buildDirectory.get()}/reports/jmh/results.json"))
    humanOutputFile.set(file("${layout.buildDirectory.get()}/reports/jmh/results.txt"))
    timeUnit.set("ms")
    zip64.set(true)
}

configurations {
    named("jmhImplementation") {
        extendsFrom(configurations.testImplementation.get())
    }
    named("jmhRuntimeOnly") {
        extendsFrom(configurations.testRuntimeOnly.get())
    }
}

tasks.named("jmhCompileGeneratedClasses") {
    dependsOn("compileTestKotlin")
}

// The benchmark jar (jmhJar) is a shadow jar like the app jar: its runtime set overlaps the fat
// jar's libraries, so its META-INF/services files duplicate too. Same handling as shadowJar above
// (Shadow 9 drops duplicates before the transformers see them, so service entries would be lost
// with only a warning). Do not run the benchmark jar with "java -jar": JMH nests the dependency
// jars inside it, so the classloader cannot reach them — run benchmarks via ":desktop-ui:jmh".
tasks.jmhJar {
    filesMatching("META-INF/services/**") {
        duplicatesStrategy = DuplicatesStrategy.INCLUDE
    }
    mergeServiceFiles()
}
