/*
 * interlocksim.detekt — the detekt setup every module shares (Issue #1018).
 *
 * Each module still sets its own `detekt { source.setFrom(...) }`, because the source
 * roots differ per module. :fast-sim overrides `config` with detekt-strict.yml.
 */

import dev.detekt.gradle.Detekt
import dev.detekt.gradle.DetektCreateBaselineTask

plugins {
	id("dev.detekt")
}

val javaVersion = property("javaVersion") as String

detekt {
	buildUponDefaultConfig = true
	allRules = false
	ignoreFailures = false
	config.setFrom(rootProject.file("detekt.yml"))
	// Old findings of rules that could not run before detekt 2 (#1823). Do not add new ones by hand.
	baseline.set(rootProject.file("detekt-baseline/${project.name}.xml"))
	parallel = true
	basePath.set(rootProject.projectDir)
}

tasks.withType<Detekt>().configureEach {
	jvmTarget.set(javaVersion)
	reports {
		html.required.set(true)
		checkstyle.required.set(true)
		sarif.required.set(false)
		markdown.required.set(false)
	}
}

// detekt 2 skips every rule that needs code analysis when its task has no classpath, and it says so
// only with --debug (LongParameterList, UnusedParameter, UseRequire and others). So the plain task gets
// the compile classpaths of the module's main code and tests. A native module has no JVM classpath: it
// gets the JVM RUNTIME libraries of :core, so the :core types and the implementation dependencies
// inside them (Koin, kDisco) resolve too. Only the platform.posix cinterop types stay unresolved.
// The JAVA_RUNTIME usage is deliberate (Copilot review of #1858): the JAVA_API variant hides
// :core's implementation dependencies from the type analysis.
val nativeModuleClasspath by configurations.creating {
	isCanBeConsumed = false
	isCanBeResolved = true
	attributes {
		attribute(Usage.USAGE_ATTRIBUTE, objects.named(Usage.JAVA_RUNTIME))
		attribute(Attribute.of("org.jetbrains.kotlin.platform.type", String::class.java), "jvm")
	}
}

val analysisClasspath =
	provider {
		listOf("compileClasspath", "testCompileClasspath", "jvmCompileClasspath", "jvmTestCompileClasspath")
			.mapNotNull { configurations.findByName(it) }
			.ifEmpty { listOf(nativeModuleClasspath) }
	}

tasks.named<Detekt>("detekt") {
	libraries.from(analysisClasspath)
}

tasks.named<DetektCreateBaselineTask>("detektBaseline") {
	classpath.from(analysisClasspath)
}

tasks.withType<DetektCreateBaselineTask>().configureEach {
	jvmTarget.set(javaVersion)
}

dependencies {
	// Same version as the detekt plugin itself: the formatting rules must match the engine.
	"detektPlugins"("dev.detekt:detekt-rules-ktlint-wrapper:${property("detektPluginVersion")}")
}
