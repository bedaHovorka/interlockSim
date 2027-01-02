/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator
 *
 * Bedrich Hovorka
 */
package cz.vutbr.fit.interlockSim.testutil

import cz.vutbr.fit.interlockSim.BuiltinNetworks
import java.io.File

/** Layouts of the file start tests (Issue #1955) and of long-block runs (Issue #2011), as XML text: the bundled networks and small variants of `vyhybna.xml`. */
object LayoutVariants {
	private const val FIXTURES = "cz/vutbr/fit/interlockSim/xml/fixtures/"
	private const val SHIFT = 20
	private const val K1 = """fromX="16" fromY="8" toX="25" toY="8" fromSegment="F" toSegment="A" length="100.0""""
	private const val K2 = """fromX="17" fromY="9" toX="24" toY="9" fromSegment="F" toSegment="A" length="100.0""""

	private fun resource(path: String): String =
		checkNotNull(LayoutVariants::class.java.classLoader.getResourceAsStream(path)) { "no resource $path" }
			.use { it.readBytes().decodeToString() }

	fun fixture(name: String): String = resource(FIXTURES + name)

	fun vyhybna(): String = resource(BuiltinNetworks.VYHYBNA_XML_PATH)

	fun cervenyUjezd(): String = resource(BuiltinNetworks.CERVENY_UJEZD_XML_PATH)

	fun prahaStation(): String = resource(BuiltinNetworks.PRAHA_HLAVNI_NADRAZI_STATION_XML_PATH)

	/** `vyhybna.xml` with its two station tracks [k1] and [k2] metres long. */
	fun trackLengths(
		k1: Double,
		k2: Double
	): String =
		vyhybna()
			.replacing(K1, K1.replace("100.0", k1.toString()))
			.replacing(K2, K2.replace("100.0", k2.toString()))

	/** `vyhybna.xml` with a second track from the inner end of the entry signal zA, to a signal beside the station. */
	fun withTwoTracksAtOneEnd(): String =
		vyhybna().withElements(
			"""
			<RailSemaphore X="25" Y="20" SpatialType="HORIZONTAL" orientation="false" name="side"/>
			${block(14, 8, 25, 20, "F", "A")}
			"""
		)

	/** `vyhybna.xml` with a third station track that no route reaches. */
	fun withDeadEndTrack(): String =
		vyhybna().withElements(
			"""
			<RailSemaphore X="16" Y="20" SpatialType="HORIZONTAL" orientation="true" name="doA3"/>
			<RailSemaphore X="25" Y="20" SpatialType="HORIZONTAL" orientation="false" name="doB3"/>
			${block(16, 20, 25, 20, "F", "A")}
			"""
		)

	/**
	 * A passing loop at A and another one at B, with no track between them: it fits, but no pair has a route. (To take
	 * a short block out is not enough: neighbour cells are joined when the file is read.)
	 */
	fun withoutThroughRoute(): String = twoLoops(emptyList())

	/**
	 * Two passing loops in series: `vyhybna.xml` with its B side moved behind a second loop, 20 cells to the right, and
	 * a single track of [linkMetres] between them.
	 */
	fun twoLoopsInSeries(linkMetres: Double = 100.0): String =
		twoLoops(listOf(block(26, 8, 15 + SHIFT, 8, "F", "A").replacing("""length="100.0"""", """length="$linkMetres"""")))

	private fun twoLoops(link: List<String>): String {
		val shifted = Regex("""(X|fromX|toX)="(\d+)"""")
		val elements =
			vyhybna().lines().map { it.trim() }.filter { line ->
				listOf("<Rail", "<InOut", "<Simple").any { line.startsWith(it) }
			}
		check(elements.any { "name=\"A\"" in it } && elements.any { "name=\"B\"" in it }) {
			"the layout has no InOuts A and B to split into two loops"
		}
		val first =
			elements.filterNot { "name=\"B\"" in it || "name=\"zB\"" in it || "fromX=\"30\"" in it || "fromX=\"27\"" in it }
		val second =
			elements
				.filterNot { "name=\"A\"" in it || "name=\"zA\"" in it || "fromX=\"11\"" in it || "fromX=\"14\"" in it }
				.map { line ->
					shifted
						.replace(line) { "${it.groupValues[1]}=\"${it.groupValues[2].toInt() + SHIFT}\"" }
						.replace(Regex("""name="(\w+)"""")) {
							if (it.groupValues[1] in setOf("B", "zB")) it.value else "name=\"${it.groupValues[1]}x\""
						}
				}
		check(first.size < elements.size && second.size == first.size) {
			"the two-loop split removed something unexpected; the layout changed"
		}
		val head = listOf("<?xml version=\"1.0\"?>", "<!DOCTYPE net>", "<net X=\"100\" Y=\"100\">")
		return (head + first + second + link + "</net>").joinToString("\n")
	}

	/** Writes [xml] as [name] below the working directory, as `Main.createContext` requires; the caller deletes it. */
	fun writeBelowWorkingDirectory(
		directory: File,
		name: String,
		xml: String
	): File = File(directory.apply { mkdirs() }, name).apply { writeText(xml) }

	private fun block(
		fromX: Int,
		fromY: Int,
		toX: Int,
		toY: Int,
		fromSegment: String,
		toSegment: String
	): String =
		"""<SimpleTrackBlock fromX="$fromX" fromY="$fromY" toX="$toX" toY="$toY" fromSegment="$fromSegment" """ +
			"""toSegment="$toSegment" length="100.0" maxSpeedfrom="24.0" maxSpeedto="24.0"/>"""

	private fun String.withElements(elements: String): String = replacing("</net>", "$elements</net>")

	private fun String.replacing(
		old: String,
		new: String
	): String {
		check(old in this) { "the layout has no $old" }
		return replace(old, new)
	}
}
