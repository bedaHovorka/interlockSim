// Prints the kDisco files that the heavy tests of each module use, one line each:
//   KDISCO <module> <coordinate> <file>   from the task resolvedKdisco, before the run
//   KDISCO-RUN <task> <file>              from heavyTest itself, the classpath that the run really uses
// Used by the skill heavy-tests (SKILL.md, "Run against a kDisco snapshot"). It changes no build file:
//   ./gradlew -q --no-configuration-cache -I <this file> :core:resolvedKdisco -PkdiscoVersion=<version>
allprojects {
	tasks.register("resolvedKdisco") {
		val modulePath = project.path
		val testClasspath =
			provider {
				listOf("jvmTestRuntimeClasspath", "testRuntimeClasspath")
					.firstNotNullOfOrNull { project.configurations.findByName(it) }
					?: error("$modulePath has no JVM test classpath")
			}
		doLast {
			val files =
				testClasspath.get().incoming.artifacts.artifacts
					.filter { it.id.componentIdentifier.displayName.contains("kdisco") }
			check(files.isNotEmpty()) { "$modulePath resolves no kDisco file" }
			files.forEach { println("KDISCO $modulePath ${it.id.componentIdentifier.displayName} ${it.file}") }
		}
	}
	tasks.withType<Test>().matching { it.name == "heavyTest" }.configureEach {
		val heavyTest = this
		doFirst {
			heavyTest.classpath
				.filter { "ksimulantenbande" in it.path }
				.forEach { println("KDISCO-RUN ${heavyTest.path} $it") }
		}
	}
}
