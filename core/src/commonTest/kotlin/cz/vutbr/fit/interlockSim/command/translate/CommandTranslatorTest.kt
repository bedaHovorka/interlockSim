/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator - Test Suite
 *
 * Goal 9B (#1480): the translator, one test per command type.
 */
package cz.vutbr.fit.interlockSim.command.translate

import assertk.assertThat
import assertk.assertions.containsExactly
import assertk.assertions.isEmpty
import assertk.assertions.isEqualTo
import assertk.assertions.isNotNull
import assertk.assertions.isNull
import cz.vutbr.fit.interlockSim.command.ActionAuthor
import cz.vutbr.fit.interlockSim.command.HighLevelCommand
import cz.vutbr.fit.interlockSim.command.HoldRelease
import cz.vutbr.fit.interlockSim.command.LowLevelCommand
import cz.vutbr.fit.interlockSim.ports.RouteLookup
import cz.vutbr.fit.interlockSim.ports.RoutePair
import cz.vutbr.fit.interlockSim.ports.RoutePrecondition
import cz.vutbr.fit.interlockSim.ports.RouteTable
import cz.vutbr.fit.interlockSim.ports.denial.DenialCode
import kotlin.test.Test

class CommandTranslatorTest {
	private val author = ActionAuthor.LLM

	private fun translate(vararg commands: HighLevelCommand): Translation =
		CommandTranslator.translate(
			snapshot = TranslatorFixtures.snapshot(),
			routeTable = TranslatorFixtures.routeTable,
			commands = commands.toList(),
			author = author,
			cycleId = 9L
		)

	@Test
	fun `the batch carries the cycle id and the snapshot tick as both O and N for an inline call`() {
		val batch = translate(HighLevelCommand.ApproveTrain("T4")).batch

		assertThat(batch.cycleId).isEqualTo(9L)
		assertThat(batch.observedTick).isEqualTo(TranslatorFixtures.TICK)
		assertThat(batch.snapshotTick).isEqualTo(TranslatorFixtures.TICK)
	}

	@Test
	fun `an observed tick before the snapshot is kept as O`() {
		val batch =
			CommandTranslator
				.translate(
					TranslatorFixtures.snapshot(tick = 7L),
					TranslatorFixtures.routeTable,
					listOf(HighLevelCommand.ApproveTrain("T4")),
					author,
					cycleId = 1L,
					observedTick = 6L
				).batch

		assertThat(batch.observedTick).isEqualTo(6L)
		assertThat(batch.snapshotTick).isEqualTo(7L)
	}

	@Test
	fun `approve_train becomes AdmitTrain with the parent position and the author`() {
		val translation = translate(HighLevelCommand.NoOp(), HighLevelCommand.ApproveTrain("T4"))

		assertThat(translation.batch.commands).containsExactly(LowLevelCommand.AdmitTrain("T4", author, parentSeq = 1L))
		assertThat(translation.refusals).isEmpty()
	}

	@Test
	fun `no_op translates to nothing`() {
		val translation = translate(HighLevelCommand.NoOp("waiting"))

		assertThat(translation.batch.commands).isEmpty()
		assertThat(translation.refusals).isEmpty()
	}

	@Test
	fun `the first parent position can be offset for a cycle translated command by command`() {
		val batch =
			CommandTranslator
				.translate(
					TranslatorFixtures.snapshot(),
					TranslatorFixtures.routeTable,
					listOf(HighLevelCommand.ApproveTrain("T4")),
					author,
					cycleId = 1L,
					firstParentSeq = 3L
				).batch

		assertThat(batch.commands.single().parentSeq).isEqualTo(3L)
	}

	@Test
	fun `the inline reserve_path hop becomes a SetRoute with no precondition and no route key`() {
		val translation = translate(HighLevelCommand.ReservePath("T1", "S1", "S3"))

		assertThat(translation.batch.commands).containsExactly(
			LowLevelCommand.SetRoute(
				train = "T1",
				fromName = "S1",
				toName = "S3",
				routeKey = null,
				precondition = null,
				countsBlockTransition = true,
				author = author,
				parentSeq = 0L
			)
		)
	}

	@Test
	fun `V1 request_route passes both endpoints through`() {
		val translation = translate(HighLevelCommand.RequestRoute("T1", "S1", "S2"))

		assertThat(translation.batch.commands).containsExactly(
			LowLevelCommand.RequestTrainRoute("T1", "S1", "S2", author, 0L)
		)
	}

	@Test
	fun `V1 cancel_route by train becomes ReleaseTrainRoutes`() {
		val translation = translate(HighLevelCommand.CancelTrainRoutes("T2"))

		assertThat(translation.batch.commands).containsExactly(LowLevelCommand.ReleaseTrainRoutes("T2", author, 0L))
	}

	@Test
	fun `set_route plans the one route that reaches the target from the train's signal`() {
		val translation = translate(HighLevelCommand.SetRoute("T1", "S3"))

		assertThat(translation.refusals).isEmpty()
		assertThat(translation.batch.commands).containsExactly(
			LowLevelCommand.SetRoute(
				train = "T1",
				fromName = "S1",
				toName = "S3",
				routeKey = "S1-S3",
				precondition =
					RoutePrecondition(
						snapshotTick = TranslatorFixtures.TICK,
						routeKey = "S1-S3",
						fromName = "S1",
						sectionIds = listOf("k3s"),
						switchSettings = emptyList()
					),
				countsBlockTransition = false,
				author = author,
				parentSeq = 0L
			)
		)
	}

	@Test
	fun `set_route accepts the station track a route crosses as its target`() {
		val command = translate(HighLevelCommand.SetRoute("T1", "k3")).batch.commands.single()

		assertThat((command as LowLevelCommand.SetRoute).routeKey).isEqualTo("S1-S3")
	}

	@Test
	fun `set_route for a queued train starts at its entry InOut`() {
		val command = translate(HighLevelCommand.SetRoute("T4", "S1")).batch.commands.single()

		assertThat((command as LowLevelCommand.SetRoute).fromName).isEqualTo("A")
		assertThat(command.routeKey).isEqualTo("A-S1")
	}

	@Test
	fun `set_route for a train the snapshot does not know is refused UNKNOWN_TRAIN`() {
		val translation = translate(HighLevelCommand.SetRoute("T9", "S3"))

		assertThat(translation.batch.commands).isEmpty()
		assertThat(
			translation.refusals
				.single()
				.denial.code
		).isEqualTo(DenialCode.UNKNOWN_TRAIN)
	}

	@Test
	fun `set_route to a name no route reaches is refused UNKNOWN_ENDPOINT`() {
		val refusal = translate(HighLevelCommand.SetRoute("T1", "nowhere")).refusals.single()

		assertThat(refusal.denial.code).isEqualTo(DenialCode.UNKNOWN_ENDPOINT)
		assertThat(refusal.parentSeq).isEqualTo(0L)
		assertThat(refusal.tick).isEqualTo(TranslatorFixtures.TICK)
	}

	@Test
	fun `a target whose search ran over its budget is refused ROUTE_SEARCH_INCONCLUSIVE and never unknown`() {
		// `X` is found by no search, but the pair (S1, X) is tabled and its search ran over its budget, so
		// the endpoint exists as far as the table can say and the truthful refusal is the exhausted search,
		// not UNKNOWN_ENDPOINT (whose advice is to name an existing separator).
		val table =
			RouteTable(
				mapOf(
					RoutePair("S1", "X") to RouteLookup.BudgetExceeded(3),
					RoutePair("A", "S1") to RouteLookup.Found(listOf(TranslatorFixtures.aToS1))
				),
				emptyMap()
			)
		val refusal =
			CommandTranslator
				.translate(
					TranslatorFixtures.snapshot(),
					table,
					listOf(HighLevelCommand.SetRoute("T1", "X")),
					author,
					cycleId = 9L
				).refusals
				.single()

		assertThat(refusal.denial.code).isEqualTo(DenialCode.ROUTE_SEARCH_INCONCLUSIVE)
		assertThat(refusal.denial.detail).isEqualTo("the route search from S1 ran over its budget")
	}

	@Test
	fun `set_route to a known target no route from the origin reaches is refused TARGET_NOT_NEXT_SECTION`() {
		// Issue #1639: B is now reached by a chain of two routes (MultiRouteSetRouteChainTest). S9 starts a route of
		// the table, so it is a known name, but no route and no chain from S1 ends there.
		val s9ToB = TranslatorFixtures.entry("S9", "B", "S9-B", listOf("n1"))
		val table =
			RouteTable(
				routes = TranslatorFixtures.routeTable.routes + (RoutePair("S9", "B") to RouteLookup.Found(listOf(s9ToB))),
				throughRoutes = TranslatorFixtures.routeTable.throughRoutes
			)
		val refusal =
			CommandTranslator
				.translate(TranslatorFixtures.snapshot(), table, listOf(HighLevelCommand.SetRoute("T1", "S9")), author, 9L)
				.refusals
				.single()

		assertThat(refusal.denial.code).isEqualTo(DenialCode.TARGET_NOT_NEXT_SECTION)
		assertThat(refusal.denial.alternatives).containsExactly("S2", "S3")
	}

	@Test
	fun `reroute cancels the train's unentered route and sets the new one`() {
		val snapshot =
			TranslatorFixtures.snapshot(
				routes = listOf(TranslatorFixtures.r1.copy(trainId = "T1", fromName = "S1", toName = "S2"))
			)
		val translation =
			CommandTranslator.translate(
				snapshot,
				TranslatorFixtures.routeTable,
				listOf(HighLevelCommand.Reroute("T1", "S3")),
				author,
				cycleId = 1L
			)

		assertThat(translation.refusals).isEmpty()
		assertThat(translation.batch.commands.map { it::class.simpleName }).containsExactly("ReleaseRoute", "SetRoute")
		assertThat(translation.batch.commands.first()).isEqualTo(LowLevelCommand.ReleaseRoute("R1", author, 0L))
		assertThat((translation.batch.commands.last() as LowLevelCommand.SetRoute).routeKey).isEqualTo("S1-S3")
	}

	@Test
	fun `the reroute replacement waits for the cancellation it was translated with`() {
		val snapshot =
			TranslatorFixtures.snapshot(
				routes = listOf(TranslatorFixtures.r1.copy(trainId = "T1", fromName = "S1", toName = "S2"))
			)
		val commands =
			CommandTranslator
				.translate(snapshot, TranslatorFixtures.routeTable, listOf(HighLevelCommand.Reroute("T1", "S3")), author, 1L)
				.batch
				.commands

		assertThat((commands.last() as LowLevelCommand.SetRoute).afterReleaseOf).isEqualTo("R1")
	}

	@Test
	fun `a plain set_route and the inline hop wait on no cancellation`() {
		val commands = translate(HighLevelCommand.SetRoute("T1", "S3"), HighLevelCommand.ReservePath("T1", "S1", "S3"))

		val waitedOn = commands.batch.commands.map { (it as LowLevelCommand.SetRoute).afterReleaseOf }

		assertThat(waitedOn).containsExactly(null, null)
	}

	@Test
	fun `reroute of a train with no unentered route is refused NO_ROUTE_HELD`() {
		val refusal = translate(HighLevelCommand.Reroute("T1", "S3")).refusals.single()

		assertThat(refusal.denial.code).isEqualTo(DenialCode.NO_ROUTE_HELD)
	}

	@Test
	fun `reroute to the target the held route already has is refused ROUTE_ALREADY_HELD_TO_SAME_TARGET`() {
		val snapshot =
			TranslatorFixtures.snapshot(
				routes = listOf(TranslatorFixtures.r1.copy(trainId = "T1", fromName = "S1", toName = "S3"))
			)
		val refusal =
			CommandTranslator
				.translate(
					snapshot,
					TranslatorFixtures.routeTable,
					listOf(HighLevelCommand.Reroute("T1", "S3")),
					author,
					cycleId = 1L
				).refusals
				.single()

		assertThat(refusal.denial.code).isEqualTo(DenialCode.ROUTE_ALREADY_HELD_TO_SAME_TARGET)
	}

	@Test
	fun `cancel_route of a live unentered route becomes ReleaseRoute`() {
		assertThat(translate(HighLevelCommand.CancelRoute("R1")).batch.commands)
			.containsExactly(LowLevelCommand.ReleaseRoute("R1", author, 0L))
	}

	@Test
	fun `cancel_route of an id the snapshot does not show is refused NO_ROUTE_HELD`() {
		assertThat(
			translate(HighLevelCommand.CancelRoute("R9"))
				.refusals
				.single()
				.denial.code
		).isEqualTo(DenialCode.NO_ROUTE_HELD)
	}

	@Test
	fun `cancel_route of an entered route of an active train is refused TRAIN_ON_RESERVED_BLOCK`() {
		assertThat(
			translate(HighLevelCommand.CancelRoute("R3"))
				.refusals
				.single()
				.denial.code
		).isEqualTo(DenialCode.TRAIN_ON_RESERVED_BLOCK)
	}

	@Test
	fun `an emergency cancel_route becomes EmergencyCancel for the emergency channel outside the routing batch`() {
		val translation = translate(HighLevelCommand.CancelRoute("R1", emergency = true))

		// Issue #1484: the emergency channel exists; the command is not part of the routing batch and is not refused.
		assertThat(translation.batch.commands).isEmpty()
		assertThat(translation.refusals).isEmpty()
		assertThat(translation.emergency).containsExactly(LowLevelCommand.EmergencyCancel("R1", author, 0L))
	}

	@Test
	fun `renew_route of a live route becomes RenewRoute and of an unknown id is refused NO_ROUTE_HELD`() {
		assertThat(translate(HighLevelCommand.RenewRoute("R1")).batch.commands)
			.containsExactly(LowLevelCommand.RenewRoute("R1", author, 0L))
		assertThat(
			translate(HighLevelCommand.RenewRoute("R9"))
				.refusals
				.single()
				.denial.code
		).isEqualTo(DenialCode.NO_ROUTE_HELD)
	}

	@Test
	fun `hold_train becomes a hold released after the other train clears the point`() {
		// B is ahead of T3, which runs on R3 (S3 -> B); a clear_of behind it is HoldClearOfNotAheadRefusedTest's.
		val translation = translate(HighLevelCommand.HoldTrain("T1", forTrain = "T3", clearOf = "B"))

		assertThat(translation.refusals).isEmpty()
		assertThat(translation.batch.commands).containsExactly(
			LowLevelCommand.Hold("T1", HoldRelease.AfterTrainClears("T3", "B"), author, 0L)
		)
	}

	@Test
	fun `release_hold becomes ReleaseHold`() {
		assertThat(translate(HighLevelCommand.ReleaseHold("T1")).batch.commands)
			.containsExactly(LowLevelCommand.ReleaseHold("T1", author, 0L))
	}

	@Test
	fun `a refused command does not stop the rest of the batch`() {
		val translation =
			translate(
				HighLevelCommand.CancelRoute("R9"),
				HighLevelCommand.ApproveTrain("T4")
			)

		assertThat(translation.refusals.single().parentSeq).isEqualTo(0L)
		assertThat(translation.batch.commands).containsExactly(LowLevelCommand.AdmitTrain("T4", author, 1L))
	}

	@Test
	fun `no translation ever emits a switch command`() {
		val everyCommand =
			listOf(
				HighLevelCommand.ApproveTrain("T4"),
				HighLevelCommand.SetRoute("T1", "S3"),
				HighLevelCommand.SetRoute("T1", "S2", via = "K2"),
				HighLevelCommand.Reroute("T2", "B"),
				HighLevelCommand.CancelRoute("R1"),
				HighLevelCommand.RenewRoute("R1"),
				HighLevelCommand.HoldTrain("T1", "T3", "S3"),
				HighLevelCommand.ReleaseHold("T1"),
				HighLevelCommand.NoOp(),
				HighLevelCommand.RequestRoute("T1", "S1", "S2"),
				HighLevelCommand.CancelTrainRoutes("T1"),
				HighLevelCommand.ReservePath("T1", "S1", "S2")
			)

		val commands = translate(*everyCommand.toTypedArray()).batch.commands

		assertThat(commands.filterIsInstance<LowLevelCommand.SetSwitch>()).isEmpty()
	}

	@Test
	fun `the translation is a pure function of its inputs`() {
		val commands = arrayOf(HighLevelCommand.SetRoute("T1", "S2"), HighLevelCommand.SetRoute("T1", "S3"))

		assertThat(translate(*commands)).isEqualTo(translate(*commands))
	}

	@Test
	fun `the pre-check gives the refusal a translation would record and stamps it with the snapshot tick`() {
		val refusal =
			CommandTranslator.preCheck(
				TranslatorFixtures.snapshot(tick = 3L),
				TranslatorFixtures.routeTable,
				HighLevelCommand.CancelRoute("R9")
			)

		assertThat(refusal).isNotNull()
		assertThat(refusal!!.tick).isEqualTo(3L)
		assertThat(refusal.denial.code).isEqualTo(DenialCode.NO_ROUTE_HELD)
		assertThat(
			CommandTranslator.preCheck(
				TranslatorFixtures.snapshot(),
				TranslatorFixtures.routeTable,
				HighLevelCommand.CancelRoute("R1")
			)
		).isNull()
	}

	@Test
	fun `an unattributed command keeps a null author`() {
		val command =
			CommandTranslator
				.translate(
					TranslatorFixtures.snapshot(),
					TranslatorFixtures.routeTable,
					listOf(HighLevelCommand.ApproveTrain("T4")),
					author = null,
					cycleId = 0L
				).batch.commands
				.single()

		assertThat(command.author).isNull()
	}
}
