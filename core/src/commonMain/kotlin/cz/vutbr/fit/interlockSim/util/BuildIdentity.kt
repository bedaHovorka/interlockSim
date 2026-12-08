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

/**
 * The build and the platform this code runs as (Issue #1482, fix round 1): what a replay header pins, so a
 * recording replays only on the build and the platform that made it.
 *
 * @since Issue #1482 (Goal 9B SP5.9)
 */
expect object BuildIdentity {
	/**
	 * The build: on the JVM the packaged jar's `Implementation-Version` and `Build-Commit` (the git commit the jar
	 * was built from), `<version>+<commit>`; [DEVELOPMENT_BUILD] for code run from the build tree, which carries no
	 * manifest. A native binary records no command stream and reports [DEVELOPMENT_BUILD].
	 */
	val build: String

	/** The platform: `jvm` or `native`, then the operating system and the architecture, `/`-separated. */
	val platform: String
}

/** The [BuildIdentity.build] of code run from the build tree rather than from a packaged jar. */
const val DEVELOPMENT_BUILD: String = "development"
