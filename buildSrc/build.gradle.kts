import java.util.Properties

import org.gradle.api.tasks.testing.logging.TestExceptionFormat
import org.gradle.api.tasks.testing.logging.TestLogEvent

plugins { `kotlin-dsl` }

// buildSrc has its own build; read the root gradle.properties so plugin
// versions stay declared in one place (the same keys settings.gradle.kts uses).
val rootProps = Properties().apply { file("../gradle.properties").inputStream().use { load(it) } }
val detektPluginVersion: String = rootProps.getProperty("detektPluginVersion")
val ktlintPluginVersion: String = rootProps.getProperty("ktlintPluginVersion")
val sonarPluginVersion: String = rootProps.getProperty("sonarPluginVersion")
val kotlinVersion: String = rootProps.getProperty("kotlinVersion")
val junitJupiterVersion: String = rootProps.getProperty("junitJupiterVersion")
val junitPlatformVersion: String = rootProps.getProperty("junitPlatformVersion")

repositories { gradlePluginPortal(); mavenCentral() }

dependencies {
	// The detekt and ktlint plugins react to the Kotlin plugins and load Kotlin Gradle plugin
	// types (KotlinMultiplatformExtension, ...). A plugin on this classpath only sees classes
	// on this classpath, so the Kotlin Gradle plugin has to sit here too; the module scripts
	// then apply kotlin("jvm") / kotlin("multiplatform") from it.
	// It is here only so detekt/ktlint/sonar can see KGP types: buildSrc itself compiles with
	// Gradle's embedded Kotlin, so a convention plugin must not call KGP APIs directly without
	// checking that the embedded compiler can read this KGP version.
	implementation("org.jetbrains.kotlin:kotlin-gradle-plugin:$kotlinVersion")
	implementation("dev.detekt:detekt-gradle-plugin:$detektPluginVersion")
	implementation("org.jlleitschuh.gradle:ktlint-gradle:$ktlintPluginVersion")
	// interlocksim.sonar-module configures the SonarExtension, so the plugin has to be on
	// this classpath. The root build.gradle.kts therefore applies org.sonarqube without a
	// version: a plugin already on the buildSrc classpath cannot be requested with one.
	implementation("org.sonarsource.scanner.gradle:sonarqube-gradle-plugin:$sonarPluginVersion")
	// Unit tests for the convention-plugin code in this build (TestLogListener). They cover our own
	// build tooling only — the application's tests live in the modules. kotlin-test on JUnit
	// Jupiter, in the platform versions the modules use (see gradle.properties).
	testImplementation("org.jetbrains.kotlin:kotlin-test-junit5:$kotlinVersion")
	testImplementation("org.junit.jupiter:junit-jupiter-api:$junitJupiterVersion")
	testRuntimeOnly("org.junit.jupiter:junit-jupiter-engine:$junitJupiterVersion")
	testRuntimeOnly("org.junit.platform:junit-platform-launcher:$junitPlatformVersion")
}

tasks.withType<Test>().configureEach {
	// Gradle rebuilds buildSrc — including this test task — before the root build whenever the
	// buildSrc sources change. This CI step keeps that suite always visible regardless of staleness;
	// locally run it the same way: `./gradlew -p buildSrc test`.
	useJUnitPlatform()
	testLogging {
		events(TestLogEvent.FAILED)
		exceptionFormat = TestExceptionFormat.FULL
	}
}
