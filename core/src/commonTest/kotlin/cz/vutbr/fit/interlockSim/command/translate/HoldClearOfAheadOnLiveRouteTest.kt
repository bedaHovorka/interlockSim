/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator
 *
 * Bedrich Hovorka
 */
package cz.vutbr.fit.interlockSim.command.translate

import assertk.assertThat
import assertk.assertions.isEmpty
import assertk.assertions.isEqualTo
import assertk.assertions.isNull
import assertk.assertions.isTrue
import cz.vutbr.fit.interlockSim.command.ActionAuthor
import cz.vutbr.fit.interlockSim.command.HighLevelCommand
import cz.vutbr.fit.interlockSim.command.HoldRelease
import cz.vutbr.fit.interlockSim.command.LowLevelCommand
import cz.vutbr.fit.interlockSim.objects.cells.Signal
import cz.vutbr.fit.interlockSim.ports.DefaultTrainLifecyclePort
import cz.vutbr.fit.interlockSim.ports.DispatchLoopSnapshot
import cz.vutbr.fit.interlockSim.ports.FakeHoldWorld
import cz.vutbr.fit.interlockSim.ports.HoldOutcome
import cz.vutbr.fit.interlockSim.ports.RouteLookup
import cz.vutbr.fit.interlockSim.ports.RoutePair
import cz.vutbr.fit.interlockSim.ports.RouteReading
import cz.vutbr.fit.interlockSim.ports.RouteTable
import cz.vutbr.fit.interlockSim.ports.RouteTableEntry
import cz.vutbr.fit.interlockSim.ports.clearOfAhead
import cz.vutbr.fit.interlockSim.ports.denial.DenialCode
import kotlin.test.Test

/**
 * The far-side rule of `hold_train` reads X's live route from X's tail (ADR part 2 §2.5, Issue #1483 review
 * findings I1 and I2): a point is ahead of X when X still runs over it on a live route, and the route-table
 * search finds a chain through the point whatever the order of the table.
 *
 * Fixtures ([TranslatorFixtures], plus a pair `Q -> A` so that `Q`, a signal facing the other way on the route
 * `S1 -> S2`, is a known name): X = `T3` runs on to `B` and is checked at O (the pre-check), N (the
 * translation) and D (the train-lifecycle port, on the same snapshot).
 */
class HoldClearOfAheadOnLiveRouteTest {
	private val routeTable =
		RouteTable(
			routes =
				TranslatorFixtures.routeTable.routes +
					(RoutePair(REVERSE_SIGNAL, "A") to RouteLookup.Found(listOf(entry(REVERSE_SIGNAL, "A")))),
			throughRoutes = TranslatorFixtures.routeTable.throughRoutes
		)

	/** T3 has entered `S1 -> S2` over the switch `v1` and the reverse-facing signal `Q` and runs on. */
	private val onIntermediatePoints =
		snapshot(
			RouteReading(
				"R4",
				"T3",
				"S1",
				"S2",
				listOf("a1", "a2", "a3"),
				entered = true,
				innerPointNames = listOf(REVERSE_SIGNAL, "v1")
			)
		)

	/** T3 straddles its start signal S3: its front is on R3 (`S3 -> B`), its tail still on R2 (`S1 -> S3`). */
	private val straddlingS3 =
		snapshot(
			RouteReading("R2", "T3", "S1", "S3", listOf("k3s"), entered = true),
			RouteReading("R3", "T3", "S3", "B", listOf("y1"), entered = true)
		)

	private fun snapshot(vararg forTrainRoutes: RouteReading): DispatchLoopSnapshot =
		TranslatorFixtures.snapshot(routes = listOf(TranslatorFixtures.r1) + forTrainRoutes)

	private fun holdFor(point: String) = HighLevelCommand.HoldTrain("T1", forTrain = "T3", clearOf = point)

	private fun acceptedAtO(
		snapshot: DispatchLoopSnapshot,
		point: String
	) = assertThat(CommandTranslator.preCheck(snapshot, routeTable, holdFor(point)), name = "refusal at O").isNull()

	private fun acceptedAtN(
		snapshot: DispatchLoopSnapshot,
		point: String
	) {
		val translation = CommandTranslator.translate(snapshot, routeTable, listOf(holdFor(point)), ActionAuthor.LLM, 1L)

		assertThat(translation.refusals, name = "refusals at N").isEmpty()
		assertThat((translation.batch.commands.single() as LowLevelCommand.Hold).release)
			.isEqualTo(HoldRelease.AfterTrainClears("T3", point))
	}

	private fun acceptedAtD(
		snapshot: DispatchLoopSnapshot,
		point: String
	) {
		val world =
			FakeHoldWorld().apply {
				active += setOf("T1", "T2", "T3")
				signalAhead["T1"] = "S1"
				aspects["S1"] = Signal.FREE
			}
		val port = DefaultTrainLifecyclePort(world, { snapshot }, { routeTable })

		assertThat(port.hold("T1", HoldRelease.AfterTrainClears("T3", point)), name = "outcome at D")
			.isEqualTo(HoldOutcome.Accepted)
	}

	@Test
	fun `an intermediate reverse-facing signal on the live route is accepted at O`() =
		acceptedAtO(onIntermediatePoints, REVERSE_SIGNAL)

	@Test
	fun `an intermediate reverse-facing signal on the live route is accepted at N`() =
		acceptedAtN(onIntermediatePoints, REVERSE_SIGNAL)

	@Test
	fun `an intermediate reverse-facing signal on the live route is accepted at D`() =
		acceptedAtD(onIntermediatePoints, REVERSE_SIGNAL)

	@Test
	fun `an intermediate switch on the live route is accepted at O and D`() {
		acceptedAtO(onIntermediatePoints, "v1")
		acceptedAtD(onIntermediatePoints, "v1")
	}

	@Test
	fun `the start signal that for_train straddles is accepted at O`() = acceptedAtO(straddlingS3, "S3")

	@Test
	fun `the start signal that for_train straddles is accepted at N`() = acceptedAtN(straddlingS3, "S3")

	@Test
	fun `the start signal that for_train straddles is accepted at D`() = acceptedAtD(straddlingS3, "S3")

	@Test
	fun `a point the tail has passed is still refused at O`() {
		// The route held from the tail on: S1 and v1 are behind T3, only S2 and B are ahead.
		val passed = snapshot(RouteReading("R4", "T3", "S1", "S2", listOf("a3"), entered = true))

		val refusal = CommandTranslator.preCheck(passed, routeTable, holdFor("v1"))

		assertThat(refusal?.denial?.code).isEqualTo(DenialCode.CLEAR_OF_NOT_AHEAD_OF_FOR_TRAIN)
	}

	@Test
	fun `a chain through a cycle is found whatever the order of the route table`() {
		// Edges O->A, O->C, A->X, A->B, C->X, X->P, P->A; exit B; the point P lies only on X->P->A. A depth-first
		// search that cached failures by (node, passed) refused when O->A came before O->C.
		val aFirst = cyclicTable(listOf("O" to "A", "O" to "C"))
		val cFirst = cyclicTable(listOf("O" to "C", "O" to "A"))
		val forTrainAtO = snapshot(RouteReading("R7", "T3", "W", "O", listOf("w1"), entered = true))

		assertThat(clearOfAhead(forTrainAtO, aFirst, "T3", "P"), name = "O->A listed first").isTrue()
		assertThat(clearOfAhead(forTrainAtO, cFirst, "T3", "P"), name = "O->C listed first").isTrue()
	}

	private fun cyclicTable(fromO: List<Pair<String, String>>): RouteTable =
		RouteTable(
			routes =
				(fromO + listOf("A" to "X", "A" to "B", "C" to "X", "X" to "P", "P" to "A")).associate { (from, to) ->
					RoutePair(from, to) to RouteLookup.Found(listOf(entry(from, to)))
				},
			throughRoutes = emptyMap()
		)

	private companion object {
		/** A signal on the route `S1 -> S2` that faces the other way; it starts the route `Q -> A`. */
		const val REVERSE_SIGNAL = "Q"

		fun entry(
			from: String,
			to: String
		) = RouteTableEntry(from, to, "$from-$to", listOf("$from$to"), emptyList(), emptyList(), emptyList(), null)
	}
}
