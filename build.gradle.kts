/*
 * build.gradle.kts (root aggregator)
 *
 * Thin aggregator for interlockSim multi-module project.
 * Application code lives in :desktop-ui, domain code in :core.
 * This file owns: SonarQube config, checkKdisco, and delegation tasks.
 */

plugins {
    // Declare versions for subprojects (apply false — subprojects opt in).
    // kotlin/burst/mokkery versions come from gradle.properties via pluginManagement in
    // settings.gradle.kts. ktlint, detekt and org.sonarqube are on the buildSrc classpath
    // (convention plugins interlocksim.*), so they carry no version here. The Kotlin Gradle
    // plugin is on that classpath too, at the same kotlinVersion (see buildSrc/build.gradle.kts).
    kotlin("jvm") apply false
    kotlin("multiplatform") apply false
    id("com.gradleup.shadow") version "9.6.1" apply false
    id("me.champeau.jmh") version "0.7.4" apply false
    id("app.cash.burst") apply false
    id("dev.mokkery") apply false

    // Version: sonarPluginVersion in gradle.properties (read by buildSrc/build.gradle.kts),
    // which also records why it is pinned where it is.
    id("org.sonarqube")
    // JaCoCo engine pin and the aggregate report path, shared with the modules (buildSrc).
    id("interlocksim.jacoco")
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
val koinVersion: String by project

group = "cz.vutbr.fit"
version = "1.0"

// ===========================================
// checkKdisco — must live here so both subprojects can depend on it
// ===========================================

val checkKdisco by tasks.registering {
    group = "verification"
    description = "Verify kDisco library is installed in Maven local repository"

    doLast {
        val kdiscoJar =
            file(
                "${System.getProperty("user.home")}/.m2/repository/cz/ksimulantenbande/kdisco/kdisco-core-jvm/$kdiscoVersion/kdisco-core-jvm-$kdiscoVersion.jar",
            )

        if (kdiscoJar.exists()) {
            logger.info("✓ kDisco $kdiscoVersion found in mavenLocal: ${kdiscoJar.absolutePath}")
        } else {
            // Normal when kDisco comes from GitHub Packages; settings.gradle.kts warns when its credentials are missing too.
            logger.info("⚠ kDisco $kdiscoVersion not found in mavenLocal")
            logger.info("  To install: cd ~/work/kdisco && ./gradlew :kdisco-core:publishToMavenLocal")
        }
    }
}

// ===========================================
// @RepeatedTest repetition caps (Issue #1110)
// ===========================================
// Turns on JUnit extension auto-detection for every Test task, so :core-test's
// RepeatedTestCapExtension (registered in its META-INF/services) runs everywhere. The
// extension ships via :core-test's classpath, so a module that drops its :core-test test
// dependency also drops its cap enforcement — each JVM module keeps a
// RepeatedTestCapWiringTest tripwire that catches this. The cap values come from
// gradle.properties and follow the heavy-test tag, not the task.

val testRepeatMaxCount: String by project
val heavyTestRepeatMaxCount: String by project
require(testRepeatMaxCount.toIntOrNull() != null) { "testRepeatMaxCount must be an integer: '$testRepeatMaxCount'" }
require(heavyTestRepeatMaxCount.toIntOrNull() != null) { "heavyTestRepeatMaxCount must be an integer: '$heavyTestRepeatMaxCount'" }

subprojects {
    tasks.withType<Test>().configureEach {
        systemProperty("junit.jupiter.extensions.autodetection.enabled", "true")
        systemProperty("interlockSim.test.repeat.maxCount", testRepeatMaxCount)
        systemProperty("interlockSim.test.repeat.heavyMaxCount", heavyTestRepeatMaxCount)
    }
}

// ===========================================
// clean runs before everything else (Issue #1011, failure 1)
// ===========================================
// `org.gradle.parallel=true` (gradle.properties) lets tasks of different projects run at the
// same time, and Gradle declares no ordering between one project's `clean` and another
// project's work. In the `clean build …` gate that means `:core-test:clean` or
// `:desktop-ui:clean` may still be deleting while `:core:jvmJar` has already produced its
// output — or `:core:clean` may run after it, wiping the classes the other modules compile
// against. The observed symptom was `:core-test:compileKotlinJvm` and
// `:dispatcher-agent:compileKotlin` failing with "Unresolved reference: SimulationContext" on
// a commit that compiles cleanly, while the same gate with `--max-workers=1` was green.
//
// The project dependencies are declared correctly; what is missing is ordering against the
// `clean` tasks, which no dependency edge can express. `mustRunAfter` adds exactly that, and
// only for tasks already in the graph — a build without `clean` is unaffected. Every `clean*`
// task is excluded: `clean` depends on the Kotlin `cleanAllTests` aggregate, which depends on the
// `clean<Task>` rule tasks, so ordering any of them after `clean` forms a task-graph cycle.
//
// The list is resolved late, with a Callable, and keeps only the `clean` tasks that exist. A
// partial build context (an included project without its build script) leaves a project without a
// `clean` task, and a fixed path to one fails with "Task with path ':<project>:clean' not found".
subprojects {
    tasks.configureEach {
        if (!name.startsWith("clean")) {
            mustRunAfter(
                Callable {
                    rootProject.subprojects.mapNotNull { it.tasks.findByName("clean") }
                },
            )
        }
    }
}

// ===========================================
// Lifecycle delegation tasks
// ===========================================

tasks.register("test") {
    group = "verification"
    description = "Run the unit tests of every JVM subproject"
    dependsOn(":core:jvmTest", ":core-test:jvmTest", ":desktop-ui:test", ":dispatcher-agent:test")
}

tasks.register("integrationTest") {
    group = "verification"
    description = "Run the integration tests of every JVM subproject"
    dependsOn(":core:integrationTest", ":desktop-ui:integrationTest", ":dispatcher-agent:integrationTest")
}

listOf(
    "runSim", "runEditor", "runExample", "runExampleGui", "runSimFromXml",
    "shadowJar", "verifyKoinConfiguration", "koinStatus", "printConfig",
).forEach { name ->
    tasks.register(name) {
        group = "application"
        description = "Delegate to :desktop-ui:$name"
        dependsOn(":desktop-ui:$name")
    }
}

// :fast-sim and native subprojects are only included on Linux hosts; guard lifecycle tasks accordingly.
// Defined in settings.gradle.kts and shared via gradle.extra.
val isLinuxHost: Boolean by gradle.extra
if (isLinuxHost) {
	listOf(
		Triple("buildFastSim", "build", ":fast-sim:linkDebugExecutableLinuxX64"),
		Triple("runFastSim", "application", ":fast-sim:runDebugExecutableLinuxX64"),
		Triple("buildFastSimRelease", "build", ":fast-sim:linkReleaseExecutableLinuxX64"),
		Triple("runFastSimRelease", "application", ":fast-sim:runReleaseExecutableLinuxX64"),
	).forEach { (name, taskGroup, target) ->
		tasks.register(name) {
			group = taskGroup
			description = "Delegate to $target"
			dependsOn(target)
		}
	}
}

// ===========================================
// SonarQube Configuration
// ===========================================

sonar {
    properties {
        property("sonar.projectKey", "bedaHovorka_interlockSim")
        property("sonar.projectName", "interlockSim - Railway Interlocking Simulator")
        property("sonar.projectVersion", version.toString())

        // Server coordinates. Neither value is a secret, so a local run needs only a token:
        //   SONAR_TOKEN=… ./gradlew sonar
        // A -Dsonar.host.url / -Dsonar.organization system property overrides either value
        // at scan time (see docs/KOTLIN_STYLE_GUIDE.md, "Running SonarQube Analysis").
        property("sonar.host.url", "https://sonarcloud.io")
        property("sonar.organization", "bedahovorka")

        // Sources, tests, binaries, test reports and coverage reports are NOT listed here.
        // Every analyzed module declares its own in its own build script, so this file no
        // longer duplicates the module layout (Issue #699). Letting the plugin see each
        // module also lets it auto-detect sonar.java.libraries — the dependency classpath
        // the Kotlin analyzer needs for type resolution. While :core and :desktop-ui were
        // skipped with isSkipProject, they had no classpath at all and every Kotlin rule
        // that needs type information was degraded on them.
        //
        // sonar.java.source / sonar.java.target are gone too: this project has zero .java
        // files, so the Java sensor never runs and both properties did nothing.
        //
        // Read lazily through a provider: the v7 plugin fails on eager gradle-property reads
        // inside this block (component2(...) must not be null). See issue #1000.
        // major.minor only — the analyzer does not know patch versions and warns
        // "Failed to find Kotlin version ..." and falls back to its own default if given the full one.
        property(
            "sonar.kotlin.source.version",
            providers.gradleProperty("kotlinVersion").get().substringBeforeLast('.'),
        )

        property("sonar.sourceEncoding", "UTF-8")
        property("sonar.qualitygate.wait", "false")

        // Coverage exclusions live in the module they belong to. A pattern set here is
        // inherited by every module and matched against the MODULE-relative path, so a
        // repo-relative pattern such as "desktop-ui/src/main/kotlin/**/gui/Frame.kt" would
        // silently never match inside :desktop-ui, where the path is "src/main/kotlin/...".
        //
        // :fast-sim and :core-test need no entry at all: neither is analyzed (both set
        // isSkipProject = true), so there is nothing to exclude.
    }
}

// CI reuses the compiled classes, test results and coverage reports that the build
// workflow already produced, so it must not re-run any of that. It used to cancel the
// dependencies with nine -x flags in sonarqube.yml — a second copy of the module layout
// that had to be kept in step with this list by hand (issue #699). One flag replaces them:
//
//     ./gradlew sonar -PsonarReuseOutputs=true
//
// The value is read, not just its presence: a bare -PsonarReuseOutputs would set an empty
// string, which is invisible in a build log. getOrElse("false").toBoolean() also fails
// safe — a typo makes the tasks run, which is slower but never a silently empty analysis.
val sonarReuseOutputs = providers.gradleProperty("sonarReuseOutputs").getOrElse("false").toBoolean()

tasks.named("sonar") {
    // Always: writes :core's jvm compile classpath for the Kotlin analyzer. It is cheap and
    // CI cannot supply it from the artifact, so reuse must never drop it.
    dependsOn(":core:sonarJavaLibraries")

    if (!sonarReuseOutputs) {
        dependsOn(
            ":desktop-ui:test", ":desktop-ui:integrationTest", ":desktop-ui:jacocoTestReport",
            ":core:jvmTest", ":core:integrationTest", ":core:jacocoTestReport",
            ":dispatcher-agent:test", ":dispatcher-agent:integrationTest", ":dispatcher-agent:jacocoTestReport",
            "jacocoAggregatedReport",
        )
    }
}

// ===========================================
// Aggregated JaCoCo Report (cross-module)
// ===========================================

// interlocksim.jacoco (applied above) pins the aggregate's engine to the same version the
// modules pin: without that the report every module's xmlReportPaths consumes would float on
// Gradle's default. It also publishes the aggregate's XML path as the extra property
// aggregatedCoverageReport, the one place both this task and the modules' Sonar paths read it.

// Read at project level: inside the task block below, `extra` would be the task's own.
val aggregatedCoverageReport = project.extra["aggregatedCoverageReport"] as String

val jacocoAggregatedReport by tasks.registering(JacocoReport::class) {
    group = "verification"
    description = "Generate aggregated JaCoCo coverage report across all modules"

    dependsOn(
        ":core:jvmTest", ":core:integrationTest",
        ":desktop-ui:test", ":desktop-ui:integrationTest",
        ":dispatcher-agent:test", ":dispatcher-agent:integrationTest",
    )

    executionData.setFrom(
        fileTree("core/build").include("jacoco/*.exec"),
        fileTree("desktop-ui/build").include("jacoco/*.exec"),
        fileTree("dispatcher-agent/build").include("jacoco/*.exec"),
    )
    sourceDirectories.setFrom(
        files("core/src/commonMain/kotlin", "core/src/jvmMain/kotlin", "desktop-ui/src/main/kotlin", "dispatcher-agent/src/main/kotlin")
    )
    classDirectories.setFrom(
        fileTree("core/build/classes/kotlin/jvm/main"),
        fileTree("desktop-ui/build/classes/kotlin/main"),
        fileTree("dispatcher-agent/build/classes/kotlin/main"),
    )

    reports {
        // XML is the only output anything consumes — Sonar through the modules'
        // xmlReportPaths, the sonar-inputs artifact, the workflow's verify step.
        // The HTML site (13 MB, about 1200 files per CI run) had no consumer, so
        // stop generating it; the per-module HTML reports stay for local browsing.
        xml.required.set(true)
        xml.outputLocation.set(file(aggregatedCoverageReport))
        html.required.set(false)
        csv.required.set(false)
    }
}
