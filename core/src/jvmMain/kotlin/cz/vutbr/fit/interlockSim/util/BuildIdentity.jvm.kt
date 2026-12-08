/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator
 *
 * Bedrich Hovorka
 */
package cz.vutbr.fit.interlockSim.util

import java.nio.file.Files
import java.nio.file.Paths
import java.util.Locale
import java.util.jar.JarFile

/**
 * The JVM's [BuildIdentity] (Issue #1482, fix round 1): the build is read from the manifest of the jar these classes
 * were loaded from (the application jar's `Implementation-Version` and `Build-Commit`, written by `:desktop-ui`'s
 * `jar` and `shadowJar` tasks); classes loaded from a directory are [DEVELOPMENT_BUILD].
 */
actual object BuildIdentity {
	/** The manifest attribute that holds the git commit the jar was built from. */
	const val BUILD_COMMIT_ATTRIBUTE: String = "Build-Commit"

	actual val build: String by lazy { manifestBuild() ?: DEVELOPMENT_BUILD }

	actual val platform: String =
		listOf("jvm", System.getProperty("os.name"), System.getProperty("os.arch"))
			.joinToString("/") { it.orEmpty().lowercase(Locale.ROOT).replace(' ', '_') }

	/**
	 * The build of a jar whose manifest has [version] and [commit] (`Build-Commit`, which can end in `+dirty`):
	 * `<version>+<commit>`, `?` for a missing one; `null` when both are missing.
	 */
	fun buildOf(
		version: String?,
		commit: String?
	): String? = if (version == null && commit == null) null else "${version ?: "?"}+${commit ?: "?"}"

	private fun manifestBuild(): String? =
		runCatching {
			val location =
				BuildIdentity::class.java.protectionDomain
					?.codeSource
					?.location
			val path = location?.toURI()?.let(Paths::get)
			if (path == null || !Files.isRegularFile(path)) {
				null
			} else {
				JarFile(path.toFile()).use { jar ->
					val attributes = jar.manifest?.mainAttributes
					buildOf(attributes?.getValue("Implementation-Version"), attributes?.getValue(BUILD_COMMIT_ATTRIBUTE))
				}
			}
		}.getOrNull()
}
