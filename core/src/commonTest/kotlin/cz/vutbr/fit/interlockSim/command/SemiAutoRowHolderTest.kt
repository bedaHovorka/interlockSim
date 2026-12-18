/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator
 *
 * Bedrich Hovorka
 */
package cz.vutbr.fit.interlockSim.command

import assertk.assertThat
import assertk.assertions.containsExactly
import assertk.assertions.isEmpty
import assertk.assertions.isEqualTo
import assertk.assertions.isFalse
import assertk.assertions.isTrue
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.time.Duration.Companion.seconds

/**
 * The SEMI_AUTO row holder (Issue #1619; ADR part 1 §1, §4): a row waits translated; Approve and Reject only mark it
 * (the EDT never waits for the simulation thread); the drain at D takes the approved rows and every row with
 * D − N > K, re-stamped with author `OPERATOR`, and the rejected rows. Converted from the tests of the modal
 * `SemiAutoApprovalGateway`, whose blocking approver the row replaces.
 */
class SemiAutoRowHolderTest {
	private fun batch(
		snapshotTick: Long,
		vararg trains: String
	) = LowLevelBatch(
		cycleId = 7L,
		observedTick = snapshotTick,
		snapshotTick = snapshotTick,
		commands = trains.mapIndexed { i, t -> LowLevelCommand.AdmitTrain(t, ActionAuthor.LLM, i.toLong()) }
	)

	@Test
	fun `a held row waits and is not due before approval within K`() {
		val holder = SemiAutoRowHolder()
		val row = holder.hold(batch(10L, "T1"), "admit T1")

		assertThat(holder.views().single().state).isEqualTo(SemiAutoRowState.WAITING)
		assertThat(holder.takeDue(11L).toPost).isEmpty()
		assertThat(holder.takeDue(12L).toPost).isEmpty()
		assertThat(holder.views().single().id).isEqualTo(row.id)
	}

	@Test
	fun `an approved row is due at the next drain and is re-stamped with author OPERATOR`() {
		val holder = SemiAutoRowHolder()
		val row = holder.hold(batch(10L, "T1", "T2"), "admit T1, T2")

		assertThat(holder.approve(row.id)).isTrue()
		val due = holder.takeDue(11L)

		assertThat(due.toPost.map { it.id }).containsExactly(row.id)
		assertThat(
			due.toPost
				.single()
				.batch.commands
				.map { it.author }
		).containsExactly(ActionAuthor.OPERATOR, ActionAuthor.OPERATOR)
		assertThat(
			due.toPost
				.single()
				.batch.snapshotTick,
			name = "N is kept"
		).isEqualTo(10L)
		assertThat(holder.takeDue(12L).toPost, name = "taken once").isEmpty()
		assertThat(holder.views().single().state).isEqualTo(SemiAutoRowState.POSTED)
	}

	@Test
	fun `a row never approved is due at the first drain with D minus N above K`() {
		val holder = SemiAutoRowHolder()
		val row = holder.hold(batch(10L, "T1"), "admit T1")

		assertThat(holder.takeDue(12L).toPost).isEmpty()
		val due = holder.takeDue(13L)

		assertThat(due.toPost.map { it.id }).containsExactly(row.id)
		assertThat(
			due.toPost
				.single()
				.batch.commands
				.single()
				.author
		).isEqualTo(ActionAuthor.OPERATOR)
		assertThat(holder.approve(row.id), name = "too late to approve").isFalse()
	}

	@Test
	fun `a rejected row is taken once as rejected and never posted`() {
		val holder = SemiAutoRowHolder()
		val row = holder.hold(batch(10L, "T1"), "admit T1")

		assertThat(holder.reject(row.id)).isTrue()
		assertThat(holder.approve(row.id), name = "a rejected row cannot be approved").isFalse()
		val due = holder.takeDue(11L)

		assertThat(due.toPost).isEmpty()
		assertThat(due.rejected.map { it.id }).containsExactly(row.id)
		assertThat(holder.takeDue(20L).rejected).isEmpty()
		assertThat(holder.views().single().outcome).isEqualTo(SemiAutoRowHolder.OUTCOME_REJECTED)
	}

	@Test
	fun `the age counts drains and not wall time so a paused GUI freezes it`() {
		val holder = SemiAutoRowHolder()
		holder.hold(batch(10L, "T1"), "admit T1")

		holder.takeDue(11L)
		assertThat(holder.views().single().ageSteps).isEqualTo(1L)
		assertThat(holder.views().single().stepsLeft).isEqualTo(1L)
		// No drain while paused: the age stays where it was.
		assertThat(holder.views().single().ageSteps).isEqualTo(1L)
	}

	@Test
	fun `a settled row keeps its outcome until the operator clears it`() {
		val holder = SemiAutoRowHolder()
		val row = holder.hold(batch(10L, "T1"), "admit T1")
		holder.takeDue(13L)

		assertThat(holder.clear(row.id), name = "a posted row is not settled yet").isFalse()
		holder.settle(row.id, SemiAutoRowState.STALE, SemiAutoRowHolder.OUTCOME_STALE)

		assertThat(holder.views().single().outcome).isEqualTo(SemiAutoRowHolder.OUTCOME_STALE)
		assertThat(holder.clear(row.id)).isTrue()
		assertThat(holder.views()).isEmpty()
	}

	@Test
	fun `listeners hear every change`() {
		val holder = SemiAutoRowHolder()
		var heard = 0
		holder.addListener { heard++ }
		val row = holder.hold(batch(10L, "T1"), "admit T1")
		holder.approve(row.id)
		holder.takeDue(11L)
		holder.settle(row.id, SemiAutoRowState.COMMITTED, SemiAutoRowHolder.OUTCOME_COMMITTED)

		assertThat(heard).isEqualTo(4)
	}

	@Test
	fun `concurrent approvals and drains take each row exactly once`() =
		runBlocking {
			val holder = SemiAutoRowHolder()
			val rows = (1..200).map { holder.hold(batch(10L, "T$it"), "admit T$it") }
			val taken = mutableListOf<Long>()
			withTimeout(10.seconds) {
				val approver = launch(Dispatchers.Default) { rows.forEach { holder.approve(it.id) } }
				val drainer =
					launch(Dispatchers.Default) {
						repeat(50) { taken += holder.takeDue(11L).toPost.map { it.id } }
					}
				joinAll(approver, drainer)
			}
			taken += holder.takeDue(12L).toPost.map { it.id }
			assertThat(taken.sorted()).isEqualTo(rows.map { it.id })
		}

	@Test
	fun `a drain notifies the listeners only when a row changed or a waiting row aged`() {
		val holder = SemiAutoRowHolder()
		var notified = 0
		holder.addListener { notified++ }
		holder.takeDue(10L)
		assertThat(notified, name = "no rows: nothing changed").isEqualTo(0)

		val row = holder.hold(batch(10L, "T1"), "admit T1")
		notified = 0
		holder.takeDue(11L)
		assertThat(notified, name = "a waiting row aged").isEqualTo(1)
		holder.takeDue(11L)
		assertThat(notified, name = "the same drain tick again: nothing moved").isEqualTo(1)

		holder.approve(row.id)
		holder.takeDue(12L)
		holder.settle(row.id, SemiAutoRowState.COMMITTED, SemiAutoRowHolder.OUTCOME_COMMITTED)
		notified = 0
		holder.takeDue(13L)
		assertThat(notified, name = "only a settled row: nothing changed").isEqualTo(0)
	}

	@Test
	fun `the run end settles every open row and a row held after it at once`() {
		val holder = SemiAutoRowHolder()
		val waiting = holder.hold(batch(10L, "T1"), "admit T1", routed = true)
		val approved = holder.hold(batch(10L, "T2"), "admit T2")
		val rejected = holder.hold(batch(10L, "T3"), "admit T3")
		holder.approve(approved.id)
		holder.reject(rejected.id)

		holder.endRun()
		val late = holder.hold(batch(11L, "T4"), "admit T4")

		val views = holder.views().associateBy { it.id }
		listOf(waiting.id, approved.id, late.id).forEach { id ->
			assertThat(views.getValue(id).state, name = "row $id").isEqualTo(SemiAutoRowState.RUN_ENDED)
			assertThat(views.getValue(id).outcome, name = "row $id").isEqualTo(SemiAutoRowHolder.OUTCOME_RUN_ENDED)
		}
		assertThat(views.getValue(rejected.id).outcome).isEqualTo(SemiAutoRowHolder.OUTCOME_REJECTED)
		assertThat(holder.approve(waiting.id), name = "no Approve after the run end").isFalse()
		assertThat(holder.takeDue(12L).toPost, name = "nothing due after the run end").isEmpty()
		assertThat(holder.pendingCycleIds().toList(), name = "the routed row was never drained").containsExactly(7L)
	}

	@Test
	fun `at most five settled rows are kept with the oldest dropped first and a waiting row never dropped`() {
		val holder = SemiAutoRowHolder()
		val waiting = holder.hold(batch(10L, "T0"), "admit T0")
		val settled = (1..7).map { holder.hold(batch(10L, "T$it"), "admit T$it") }
		settled.forEach { holder.approve(it.id) }
		holder.takeDue(11L)

		settled.forEach { holder.settle(it.id, SemiAutoRowState.COMMITTED, SemiAutoRowHolder.OUTCOME_COMMITTED) }

		assertThat(holder.views().map { it.id }).containsExactly(waiting.id, *settled.drop(2).map { it.id }.toTypedArray())
	}
}
