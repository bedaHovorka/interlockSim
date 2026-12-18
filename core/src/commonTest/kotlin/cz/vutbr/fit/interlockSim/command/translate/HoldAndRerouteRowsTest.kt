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
import assertk.assertions.isEqualTo
import assertk.assertions.isNotNull
import assertk.assertions.isNull
import cz.vutbr.fit.interlockSim.command.ActionAuthor
import cz.vutbr.fit.interlockSim.command.HighLevelCommand
import cz.vutbr.fit.interlockSim.objects.core.TrackFacility
import cz.vutbr.fit.interlockSim.ports.DispatchLoopSnapshot
import cz.vutbr.fit.interlockSim.ports.RouteLookup
import cz.vutbr.fit.interlockSim.ports.RoutePair
import cz.vutbr.fit.interlockSim.ports.RouteTable
import cz.vutbr.fit.interlockSim.ports.RouteTableEntry
import cz.vutbr.fit.interlockSim.ports.denial.DenialCode
import cz.vutbr.fit.interlockSim.sim.BlockInputObservation
import cz.vutbr.fit.interlockSim.testutil.inOutCandidate
import kotlin.test.Test

/**
 * The PRE_CHECK rows of `hold_train` and `reroute` (Issue #1639; ADR part 2 §2.3), each at O (the V2 tool's pre-check,
 * [CommandTranslator.preCheck], stamped with the tick of the snapshot the cycle observed) and at N (the routing
 * thread's translation of the same command, stamped with its own snapshot tick). The rows of
 * `HOLD_CONFLICTS_WITH_ROUTE`, `TRAIN_NOT_ADMITTED`, `BLANK_ARGUMENT` and `CLEAR_OF_NOT_AHEAD_OF_FOR_TRAIN` are pinned
 * in `HoldTrainConflictRefusedTest` and `HoldClearOfNotAheadRefusedTest`. A refusal detail never repeats a call
 * argument (amendment of 2026-12-14): the outcome line echoes the call.
 *
 * Fixture trains ([TranslatorFixtures]): `T1` at `S1` with no route, `T2` holding `R1` (`S2 -> B`, not entered),
 * `T3` on `R3` (entered), `T4` queued. The reroute rows of the `set_route` guards add an exit `C` beside `T2`'s
 * own exit `B` (ADR §2.3: a reroute is refused by every `set_route` row but the held-route ones).
 */
class HoldAndRerouteRowsTest {
	private fun assertRow(
		command: HighLevelCommand,
		code: DenialCode,
		detail: String,
		table: RouteTable = TranslatorFixtures.routeTable,
		snapshot: (Long) -> DispatchLoopSnapshot = { TranslatorFixtures.snapshot(tick = it) }
	) {
		val atO = CommandTranslator.preCheck(snapshot(O), table, command)
		assertThat(atO, name = "refusal at O").isNotNull()
		assertThat(atO!!.tick, name = "tick at O").isEqualTo(O)
		assertThat(atO.denial.code, name = "code at O").isEqualTo(code)
		assertThat(atO.denial.detail, name = "detail at O").isEqualTo(detail)
		val atN =
			CommandTranslator
				.translate(
					snapshot(N),
					table,
					listOf(command),
					ActionAuthor.LLM,
					cycleId = 1L,
					observedTick = O
				).refusals
				.single()
		assertThat(atN.tick, name = "tick at N").isEqualTo(N)
		assertThat(atN.denial.code, name = "code at N").isEqualTo(code)
		assertThat(atN.denial.detail, name = "detail at N").isEqualTo(detail)
	}

	@Test
	fun `hold_train of an unknown train is refused UNKNOWN_TRAIN`() =
		assertRow(HighLevelCommand.HoldTrain("T9", "T3", "B"), DenialCode.UNKNOWN_TRAIN, NOT_IN_RUN)

	@Test
	fun `hold_train for an unknown for_train is refused UNKNOWN_TRAIN naming for_train`() =
		assertRow(HighLevelCommand.HoldTrain("T1", "T9", "B"), DenialCode.UNKNOWN_TRAIN, "for_train: $NOT_IN_RUN")

	@Test
	fun `hold_train with an unknown clear_of is refused UNKNOWN_ENDPOINT`() =
		assertRow(
			HighLevelCommand.HoldTrain("T1", "T3", "Nowhere"),
			DenialCode.UNKNOWN_ENDPOINT,
			"clear_of names no signal or track"
		)

	@Test
	fun `hold_train with a station track as clear_of is refused UNKNOWN_ENDPOINT`() =
		assertRow(
			HighLevelCommand.HoldTrain("T2", "T1", "k3"),
			DenialCode.UNKNOWN_ENDPOINT,
			"clear_of takes a signal, switch or exit"
		)

	@Test
	fun `hold_train with a signal on the way of for_train as clear_of passes the pre-check`() {
		val hold = HighLevelCommand.HoldTrain("T1", "T2", "S2")

		assertThat(CommandTranslator.preCheck(TranslatorFixtures.snapshot(tick = O), TranslatorFixtures.routeTable, hold))
			.isNull()
	}

	@Test
	fun `reroute of an unknown train is refused UNKNOWN_TRAIN`() =
		assertRow(HighLevelCommand.Reroute("T9", "S2"), DenialCode.UNKNOWN_TRAIN, NOT_IN_RUN)

	@Test
	fun `reroute of a train with no route is refused NO_ROUTE_HELD`() =
		assertRow(HighLevelCommand.Reroute("T1", "S2"), DenialCode.NO_ROUTE_HELD, "holds no route to reroute")

	@Test
	fun `reroute of a train on its entered route is refused TRAIN_ON_RESERVED_BLOCK`() =
		assertRow(
			HighLevelCommand.Reroute("T3", "S2"),
			DenialCode.TRAIN_ON_RESERVED_BLOCK,
			"has entered every route it holds"
		)

	@Test
	fun `reroute to the target its route already has is refused ROUTE_ALREADY_HELD_TO_SAME_TARGET`() =
		assertRow(
			HighLevelCommand.Reroute("T2", "B"),
			DenialCode.ROUTE_ALREADY_HELD_TO_SAME_TARGET,
			"its held route already ends there"
		)

	private val s2ToC = RouteTableEntry("S2", "C", "S2-C", listOf("z1"), emptyList(), emptyList(), emptyList(), null)

	/** The fixture table plus an exit `C` beside `T2`'s own exit `B`, one route `S2 -> C` ahead. */
	private val withExitC: RouteTable =
		TranslatorFixtures.routeTable.let { base ->
			RouteTable(
				routes = base.routes + (RoutePair("S2", "C") to RouteLookup.Found(listOf(s2ToC))),
				throughRoutes = base.throughRoutes + (RoutePair("A", "C") to RouteLookup.NoRoute)
			)
		}

	/** `T2`'s input facing its start signal `S2`, listing both exits; [waitSeconds] 0 means it holds out for `B`. */
	private fun t2Input(
		waitSeconds: Double? = null,
		dwelling: Boolean = false
	) = BlockInputObservation(
		blockId = "k-S2",
		towardSemaphoreName = "S2",
		state = TrackFacility.State.RESERVED,
		ownerTrainId = "T2",
		isApproachingThisInput = false,
		pathSetUpTowardThisInput = true,
		pathAlreadyExtendedBeyond = false,
		candidateTargets = listOf(inOutCandidate("B", false), inOutCandidate("C", true)),
		destinationName = "B",
		destinationWaitSeconds = waitSeconds,
		ownerAwaitsPlannedDeparture = dwelling
	)

	private fun withInput(input: BlockInputObservation): (Long) -> DispatchLoopSnapshot =
		{ TranslatorFixtures.snapshot(tick = it).copy(innerBlockInputs = listOf(input)) }

	@Test
	fun `reroute to another exit its inputs do not list is refused TARGET_NOT_TRAIN_DESTINATION`() =
		assertRow(
			HighLevelCommand.Reroute("T2", "C"),
			DenialCode.TARGET_NOT_TRAIN_DESTINATION,
			"its exit is B",
			table = withExitC
		)

	@Test
	fun `reroute to another exit while the train holds out for its own is refused HOLDING_FOR_OWN_EXIT`() =
		assertRow(
			HighLevelCommand.Reroute("T2", "C"),
			DenialCode.HOLDING_FOR_OWN_EXIT,
			"waits for its own exit B",
			table = withExitC,
			snapshot = withInput(t2Input(waitSeconds = 0.0))
		)

	@Test
	fun `reroute of a dwelling train is refused TRAIN_DWELLING`() =
		assertRow(
			HighLevelCommand.Reroute("T2", "C"),
			DenialCode.TRAIN_DWELLING,
			"T2 awaits its planned departure at 'S2'; no route to 'C' is set before then",
			table = withExitC,
			snapshot = withInput(t2Input(dwelling = true))
		)

	@Test
	fun `reroute to another exit of the own line passes once the own-exit wait is over`() {
		val snapshot = withInput(t2Input(waitSeconds = null))(O)

		assertThat(CommandTranslator.preCheck(snapshot, withExitC, HighLevelCommand.Reroute("T2", "C"))).isNull()
	}

	private companion object {
		const val O = 4L
		const val N = 6L
	}
}
