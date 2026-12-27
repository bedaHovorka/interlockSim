/*
 * core-test/build.gradle.kts
 *
 * :core-test — shared test-support library for interlockSim
 *
 * Contains test fixtures and utilities shared across :core, :desktop-ui, and :fast-sim.
 * Lives in commonMain (not test source sets) so it is accessible from test scopes
 * in consuming modules — core/commonTest, desktop-ui/test, and fast-sim/linuxX64Test.
 *
 * KMP targets: jvm (for :desktop-ui tests, :core jvmTest), linuxX64 (for :fast-sim)
 */

import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
	kotlin("multiplatform")
	id("interlocksim.detekt")
	id("interlocksim.test-output")
}

// Load versions from root gradle.properties
val assertkVersion: String by project
val logbackVersion: String by project
val koinVersion: String by project
val javaVersion: String by project
val kotlinVersion: String by project
val kdiscoVersion: String by project
val junitJupiterVersion: String by project
val junitPlatformVersion: String by project
val coroutinesVersion: String by project

group = "cz.vutbr.fit"
version = "1.0"

val isLinuxHost: Boolean by gradle.extra

kotlin {
	jvmToolchain(javaVersion.toInt())

	// Applies to every compilation (metadata, jvm, linuxX64).
	compilerOptions {
		// Issue #713: the build is warning-free as of this commit. A new warning is a
		// regression, so fail on it. If a Kotlin version bump introduces a brand-new
		// warning kind, fix the warning — do not turn this flag back off.
		allWarningsAsErrors.set(true)
	}

	jvm {
		compilerOptions {
			jvmTarget.set(JvmTarget.fromTarget(javaVersion))
		}
		testRuns["test"].executionTask.configure {
			useJUnitPlatform {
				// RepeatedTestCapExtensionTest runs these fixtures itself through EngineTestKit;
				// some of them are meant to fail. Like every other JVM unit-test task, keep
				// heavy and integration tests out of the CI path — they have their own tasks.
				excludeTags("cap-fixture", "integration-test", "heavy-test")
			}
		}
	}

	if (isLinuxHost) {
		linuxX64()
	}

	sourceSets {
		val commonMain by getting {
			dependencies {
				// :core commonMain provides domain classes, XmlContextReader, xmlutil, kdisco
				implementation(project(":core"))
				// koin-core: needed for CommonCoreTestModule (scoped, getSource, module DSL)
				// (:core uses implementation(koin-core) which is not transitive to consumers)
				implementation("io.insert-koin:koin-core:$koinVersion")
				// assertk: api so consumers (core, desktop-ui, fast-sim) get it transitively
				api("com.willowtreeapps.assertk:assertk:$assertkVersion")
				// kotlin.test: provides @BeforeTest/@AfterTest for CommonKoinTestBase;
				// commonMain (not commonTest) because core-test is a test-support library
				// consumed from test source sets of other modules.
				implementation(kotlin("test"))
				// kdisco: ShuntingLoopRuns and NavigationDecoratingContext name kDisco types
				// (Process, Condition) in commonMain signatures. :core declares kdisco with
				// implementation(), so it does not reach this module transitively.
				implementation("cz.ksimulantenbande.kdisco:kdisco-core:$kdiscoVersion")
				// kotlinx-coroutines: StallingProcessFixture's cooperative stall checks for cancellation (Issue #1485).
				implementation("org.jetbrains.kotlinx:kotlinx-coroutines-core:$coroutinesVersion")
			}
		}
		val jvmMain by getting {
			dependencies {
				// kotlin-test-junit5: resolves @BeforeTest/@AfterTest on the JVM target;
				// the base kotlin-test JVM artifact alone does not export these typealiases
				// when compiled outside a test source set — the junit5 variant makes them
				// available for commonMain JVM compilation of CommonKoinTestBase.
				implementation(kotlin("test-junit5"))
				// Issue #1110: RepeatedTestCapExtension (Jupiter extension API). Registered by the
				// static src/jvmMain/resources/META-INF/services file.
				implementation("org.junit.jupiter:junit-jupiter-api:$junitJupiterVersion")
				// SealedCoverageAssertions uses KClass.sealedSubclasses, which needs kotlin-reflect.
				implementation("org.jetbrains.kotlin:kotlin-reflect:$kotlinVersion")
			}
		}
		val jvmTest by getting {
			dependencies {
				// Issue #1110: RepeatedTestCapExtensionTest runs its fixtures through EngineTestKit.
				// junit-jupiter-api comes from jvmMain; only the testkit/launcher bits are extra.
				implementation("org.junit.platform:junit-platform-testkit:$junitPlatformVersion")
				// Issue #1011: this module ships no logging engine, and its only runtime classpath
				// config is :core's production logback.xml (picked up from the :core jvm jar).
				// Without a provider, SLF4J prints its no-provider banner to stderr at first use
				// and NOP-logs; with logback-classic plus the single-stream logback-test.xml below,
				// console test output stays on stdout like in every other JVM module.
				implementation("ch.qos.logback:logback-classic:$logbackVersion")
				runtimeOnly("org.junit.jupiter:junit-jupiter-engine:$junitJupiterVersion")
				runtimeOnly("org.junit.platform:junit-platform-launcher:$junitPlatformVersion")
			}
		}
	}
}

// ===========================================
// checkKdisco dependency
// ===========================================

tasks.named("compileKotlinJvm") {
	dependsOn(rootProject.tasks.named("checkKdisco"))
}

if (isLinuxHost) {
	tasks.named("compileKotlinLinuxX64") {
		dependsOn(rootProject.tasks.named("checkKdisco"))
	}
}

// ===========================================
// Detekt Configuration
// ===========================================

// :core-test holds legacy-adjacent test support code; the interlocksim.detekt convention
// plugin (buildSrc) applies the permissive detekt.yml (not strict). Only the source root is
// this module's own.
detekt {
	source.setFrom("src/commonMain/kotlin")
}

// Suppress automatic SonarQube sub-module detection for :core-test.
// Requires the org.sonarqube plugin applied at root (build.gradle.kts) via id("org.sonarqube").
// A skipped project is not analyzed at all, so it needs no coverage exclusion — there is
// nothing to exclude. The root sonar {} block lists no exclusions and no module paths.
sonar {
	isSkipProject = true
}
