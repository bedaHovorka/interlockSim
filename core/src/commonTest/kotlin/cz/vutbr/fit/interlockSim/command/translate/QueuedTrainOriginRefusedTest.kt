/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator - Test Suite
 *
 * Goal 9B (#1657): a route for a queued train starts at its entry InOut, whoever sends it.
 */
package cz.vutbr.fit.interlockSim.command.translate

import assertk.assertThat
import assertk.assertions.contains
import assertk.assertions.containsExactly
import assertk.assertions.hasSize
import assertk.assertions.isEmpty
import assertk.assertions.isEqualTo
import assertk.assertions.single
import cz.vutbr.fit.interlockSim.command.ActionAuthor
import cz.vutbr.fit.interlockSim.command.HighLevelCommand
import cz.vutbr.fit.interlockSim.command.LowLevelCommand
import cz.vutbr.fit.interlockSim.ports.RouteReading
import cz.vutbr.fit.interlockSim.ports.RouteTable
import cz.vutbr.fit.interlockSim.ports.denial.DenialCode
import kotlin.test.Test

/**
 * Issue #1657: a raw V1 `ReservePath` or `RequestRoute` (a script, a replay) for a queued train used to pass
 * the translator with any origin. A queued train holds no block, so the kernel's contiguity check passes
 * vacuously (ruling D8); a route from a signal in the station locked track the train could not reach, and
 * on admission its entry route was refused as non-contiguous, so the train never entered. The translator
 * now applies the queued-train origin rule ([cz.vutbr.fit.interlockSim.sim.RouteRequestAdmission.legalOriginsOf],
 * `AtInOut`) to both commands, as the tools and V2 `set_route` already do.
 *
 * `T4` of [TranslatorFixtures] waits queued at `A`.
 */
class QueuedTrainOriginRefusedTest {
	private fun translate(
		command: HighLevelCommand,
		routeTable: RouteTable = TranslatorFixtures.routeTable
	) = CommandTranslator.translate(
		TranslatorFixtures.snapshot(),
		routeTable,
		listOf(command),
		ActionAuthor.LLM,
		cycleId = 1L
	)

	@Test
	fun `a ReservePath for a queued train from a station signal is refused ORIGIN_NOT_AT_TRAIN_POSITION`() {
		val translation = translate(HighLevelCommand.ReservePath("T4", "S1", "S2"))

		assertThat(translation.batch.commands).isEmpty()
		val refusal = translation.refusals.single()
		assertThat(refusal.denial.code).isEqualTo(DenialCode.ORIGIN_NOT_AT_TRAIN_POSITION)
		assertThat(refusal.denial.alternatives).containsExactly("A")
		assertThat(refusal.denial.detail).contains("entry InOut A")
	}

	@Test
	fun `a RequestRoute for a queued train from a station signal is refused ORIGIN_NOT_AT_TRAIN_POSITION`() {
		val translation = translate(HighLevelCommand.RequestRoute("T4", "S1", "S2"))

		assertThat(translation.batch.commands).isEmpty()
		assertThat(translation.refusals.map { it.denial.code })
			.containsExactly(DenialCode.ORIGIN_NOT_AT_TRAIN_POSITION)
	}

	@Test
	fun `a route for a queued train from its entry InOut translates`() {
		val translation =
			CommandTranslator.translate(
				TranslatorFixtures.snapshot(),
				TranslatorFixtures.routeTable,
				listOf(HighLevelCommand.ReservePath("T4", "A", "S1"), HighLevelCommand.RequestRoute("T4", "A", "S1")),
				ActionAuthor.LLM,
				cycleId = 1L
			)

		assertThat(translation.refusals).isEmpty()
		assertThat(translation.batch.commands).hasSize(2)
		assertThat(translation.batch.commands[0]).isEqualTo(
			LowLevelCommand.SetRoute("T4", "A", "S1", null, null, true, author = ActionAuthor.LLM, parentSeq = 0L)
		)
	}

	@Test
	fun `with no InOuts in the route table the rule is inert and a queued train's route translates`() {
		val translation = translate(HighLevelCommand.ReservePath("T4", "S1", "S2"), RouteTable.EMPTY)

		assertThat(translation.refusals).isEmpty()
		assertThat(translation.batch.commands).hasSize(1)
	}

	/** `T5` is approved but has not entered: no front section and no live route; its timetable enters at `A`. */
	private fun translateForApprovedNotEntered(
		command: HighLevelCommand,
		routes: List<RouteReading> = emptyList()
	) = CommandTranslator.translate(
		TranslatorFixtures.snapshot(
			routes = routes,
			perceptions = listOf(TranslatorFixtures.perception("T5", signalAhead = null, frontSection = null))
		),
		TranslatorFixtures.routeTable,
		listOf(command),
		ActionAuthor.LLM,
		cycleId = 1L
	)

	@Test
	fun `a route for an approved train that has not entered and holds no route must start at its entry InOut`() {
		val translation = translateForApprovedNotEntered(HighLevelCommand.ReservePath("T5", "S1", "S2"))

		assertThat(translation.batch.commands).isEmpty()
		val refusal = translation.refusals.single()
		assertThat(refusal.denial.code).isEqualTo(DenialCode.ORIGIN_NOT_AT_TRAIN_POSITION)
		assertThat(refusal.denial.alternatives).containsExactly("A")
		assertThat(translateForApprovedNotEntered(HighLevelCommand.RequestRoute("T5", "S1", "S2")).refusals)
			.hasSize(1)
	}

	@Test
	fun `an approved train that has not entered may start its route at its entry InOut`() {
		val translation = translateForApprovedNotEntered(HighLevelCommand.ReservePath("T5", "A", "S1"))

		assertThat(translation.refusals).isEmpty()
		assertThat(translation.batch.commands).hasSize(1)
	}

	@Test
	fun `an approved train that has not entered but holds its entry route is left to the kernel`() {
		val entryRoute = RouteReading("R7", "T5", "A", "S1", listOf("e1"), entered = false)

		val translation =
			translateForApprovedNotEntered(HighLevelCommand.ReservePath("T5", "S1", "S2"), routes = listOf(entryRoute))

		assertThat(translation.refusals).isEmpty()
		assertThat(translation.batch.commands).hasSize(1)
	}

	@Test
	fun `a queued train that holds a route from its entry InOut is left to the kernel for its next route`() {
		val entryRoute = RouteReading("R4", "T4", "A", "S1", listOf("e1"), entered = false)

		val translation =
			CommandTranslator.translate(
				TranslatorFixtures.snapshot(routes = listOf(entryRoute)),
				TranslatorFixtures.routeTable,
				listOf(HighLevelCommand.ReservePath("T4", "S1", "S2")),
				ActionAuthor.LLM,
				cycleId = 1L
			)

		assertThat(translation.refusals).isEmpty()
		assertThat(translation.batch.commands).hasSize(1)
	}

	@Test
	fun `an approved train that has not entered and stands at its signal ahead must start at its entry InOut`() {
		val translation =
			CommandTranslator.translate(
				TranslatorFixtures.snapshot(
					routes = emptyList(),
					perceptions = listOf(TranslatorFixtures.perception("T5", signalAhead = "S1", frontSection = null))
				),
				TranslatorFixtures.routeTable,
				listOf(HighLevelCommand.ReservePath("T5", "S1", "S2")),
				ActionAuthor.LLM,
				cycleId = 1L
			)

		val refusal = translation.refusals.single()
		assertThat(refusal.denial.code).isEqualTo(DenialCode.ORIGIN_NOT_AT_TRAIN_POSITION)
		assertThat(refusal.denial.alternatives).containsExactly("A")
	}

	@Test
	fun `an approved train with no front section and no timetable entry is left to the kernel`() {
		val snapshot =
			TranslatorFixtures.snapshot(
				routes = emptyList(),
				perceptions =
					listOf(TranslatorFixtures.perception("T5", signalAhead = "S1", velocity = 3.0, frontSection = null))
			)
		val translation =
			CommandTranslator.translate(
				snapshot.copy(snapshot = snapshot.snapshot.copy(timetables = emptyList())),
				TranslatorFixtures.routeTable,
				listOf(HighLevelCommand.ReservePath("T5", "S1", "S2")),
				ActionAuthor.LLM,
				cycleId = 1L
			)

		assertThat(translation.refusals).isEmpty()
		assertThat(translation.batch.commands).hasSize(1)
	}

	@Test
	fun `a route of a train on the network is not judged by the queued rule`() {
		val translation = translate(HighLevelCommand.ReservePath("T3", "S1", "S2"))

		assertThat(translation.refusals).isEmpty()
		assertThat(translation.batch.commands).hasSize(1)
	}
}
