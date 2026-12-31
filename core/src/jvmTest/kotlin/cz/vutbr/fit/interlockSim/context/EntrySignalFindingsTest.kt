/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator
 *
 * Bedrich Hovorka
 */
package cz.vutbr.fit.interlockSim.context

import assertk.assertThat
import assertk.assertions.containsExactly
import assertk.assertions.hasSize
import assertk.assertions.isEmpty
import assertk.assertions.startsWith
import cz.vutbr.fit.interlockSim.BuiltinNetworks
import cz.vutbr.fit.interlockSim.objects.cells.InOut
import cz.vutbr.fit.interlockSim.objects.cells.RailSemaphore
import cz.vutbr.fit.interlockSim.objects.cells.RailSwitch
import cz.vutbr.fit.interlockSim.objects.core.Cell
import cz.vutbr.fit.interlockSim.objects.tracks.SimpleTrackBlock
import cz.vutbr.fit.interlockSim.testutil.KoinTestBase
import cz.vutbr.fit.interlockSim.util.Point
import cz.vutbr.fit.interlockSim.util.Resources
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import org.koin.test.inject

/** The entry signal check (Issue #1956) on the shared layouts, for the editing context and the simulation context. */
@DisplayName("Line ends without an entry signal before the first switch (#1956)")
class EntrySignalFindingsTest : KoinTestBase() {
	private companion object {
		const val FIXTURES = "cz/vutbr/fit/interlockSim/xml/fixtures/"
	}

	private val editingContextFactory: JvmEditingContextFactory by inject()
	private val simulationContextFactory: SimulationContextFactory by inject()

	/** The texts for the layout [path], after a check that both contexts give the same ones. */
	private fun findings(path: String): List<String> =
		(editingContextFactory.createContext(Resources.read(path).byteInputStream()) as EditingContext).use { editing ->
			val texts = entrySignalFindings(editing).map { it.text }
			simulationContextFactory.createContext(editing).use { simulation ->
				simulation.getInOuts()
				assertThat(entrySignalFindings(simulation).map { it.text }, name = "in the simulation context").isEqualToList(texts)
			}
			texts
		}

	private fun assertk.Assert<List<String>>.isEqualToList(expected: List<String>) =
		given { actual -> assertThat(actual).containsExactly(*expected.toTypedArray()) }

	@Test
	fun `a turned entry signal gives one finding that names it`() {
		assertThat(findings(FIXTURES + "station-home-signal-facing-away.xml"))
			.containsExactly("Line end A has no entry signal before switch vA. Signal zA faces the other way.")
	}

	@Test
	fun `line ends without any signal give findings without a signal name`() {
		assertThat(findings(FIXTURES + "parallel-routes.xml")).containsExactly(
			"Line end A has no entry signal before switch swA.",
			"Line end B has no entry signal before switch swB."
		)
	}

	@Test
	fun `each line end is judged for itself`() {
		assertThat(findings(FIXTURES + "switch-between-semaphores.xml")).containsExactly(
			"Line end B has no entry signal before switch sw1. Signal semB faces the other way.",
			"Line end C has no entry signal before switch sw1."
		)
	}

	@Test
	fun `the hand-tuned Praha layout has six line ends without an entry signal`() {
		assertThat(findings(FIXTURES + "praha-hlavni-nadrazi.xml")).hasSize(6)
	}

	@Test
	fun `an element without a name shows its position`() {
		editingContextFactory.createEmptyContext().use { context ->
			context.putCell(Point(5, 5), InOut("", false, Cell.SpatialType.HORIZONTAL))
			context.putCell(Point(6, 5), RailSemaphore(true, Cell.SpatialType.HORIZONTAL))
			context.putCell(Point(7, 5), RailSwitch(Cell.SpatialType.HORIZONTAL, RailSwitch.Type.SIMPLE_RIGHT_FALSE))

			assertThat(entrySignalFindings(context).map { it.text }).containsExactly(
				"Line end at (5,5) has no entry signal before the switch at (7,5). The signal at (6,5) faces the other way."
			)
		}
	}

	@Test
	fun `a signal without a name in the file shows the name that the program gives it`() {
		val texts = findings(FIXTURES + "station-unnamed-home-signal.xml")

		assertThat(texts).hasSize(1)
		assertThat(texts.single()).startsWith("Line end A has no entry signal before switch ")
	}

	@Test
	fun `two tracks at one end of an element give no finding and no exception`() {
		val a = InOut("A", false, Cell.SpatialType.HORIZONTAL)
		val signal = RailSemaphore(true, Cell.SpatialType.HORIZONTAL)
		val first = RailSwitch(Cell.SpatialType.HORIZONTAL, RailSwitch.Type.SIMPLE_RIGHT_FALSE)
		val second = RailSwitch(Cell.SpatialType.HORIZONTAL, RailSwitch.Type.SIMPLE_RIGHT_FALSE)
		editingContextFactory.createEmptyContext().use { context ->
			context.putCell(Point(5, 5), a)
			context.putCell(Point(10, 5), signal)
			context.putCell(Point(20, 5), first)
			context.putCell(Point(20, 15), second)
			val graph = context.getGraph()
			graph.put(Point(5, 5), Cell.Segment.F, Point(10, 5), Cell.Segment.A, SimpleTrackBlock(a, signal, 100.0, 80.0))
			graph.put(Point(10, 5), Cell.Segment.F, Point(20, 5), Cell.Segment.A, SimpleTrackBlock(signal, first, 100.0, 80.0))
			graph.put(Point(10, 5), Cell.Segment.F, Point(20, 15), Cell.Segment.A, SimpleTrackBlock(signal, second, 100.0, 80.0))

			assertThat(entrySignalFindings(context)).isEmpty()
		}
	}

	@ParameterizedTest
	@ValueSource(
		strings = [
			BuiltinNetworks.VYHYBNA_XML_PATH,
			BuiltinNetworks.CERVENY_UJEZD_XML_PATH,
			BuiltinNetworks.PRAHA_HLAVNI_NADRAZI_STATION_XML_PATH,
			FIXTURES + "linear-track.xml",
			FIXTURES + "station-throat-and-automatic-block.xml",
			FIXTURES + "two-switch-line.xml",
			FIXTURES + "single-inout.xml"
		]
	)
	fun `a layout with its entry signals has no finding`(path: String) {
		assertThat(findings(path)).isEmpty()
	}
}
