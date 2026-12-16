/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator - Test Suite
 *
 * Goal 9B SP13.6 (Issue #1644): the holder of the static train plan.
 */
package cz.vutbr.fit.interlockSim.ports

import assertk.assertThat
import assertk.assertions.isEqualTo
import assertk.assertions.isNull
import assertk.assertions.isSameInstanceAs
import kotlin.test.Test
import kotlin.test.assertFailsWith

/**
 * [TrainPlanHolder] (Issue #1644): the empty plan until wiring installs one, one install per context, and a train name
 * finds its plan row through the train number the install's lookup gives.
 */
class TrainPlanHolderTest {
	private val row =
		PlannedTrainReading(
			trainNumber = 7,
			plannedStationTrack = "k8",
			plannedEntrySecond = 3300.0,
			plannedDepartureSecond = 3420.0,
			plannedDwellSeconds = 120.0,
			minimumDwellSeconds = 30.0,
			category = PlannedTrainCategory.OS_SP,
			entryInOutName = "S-Vrs-1",
			exitInOutName = "N-Vys-2"
		)

	private val plan = TrainPlan(mapOf(7 to row), setOf("k9"))

	@Test
	fun aHolderWithoutInstallReadsTheEmptyPlan() {
		val holder = TrainPlanHolder()

		assertThat(holder.plan, name = "plan").isSameInstanceAs(TrainPlan.EMPTY)
		assertThat(holder.rowOf("Train #1"), name = "row of a name").isNull()
	}

	@Test
	fun theInstalledPlanIsTheSameInstanceOnEveryRead() {
		val holder = TrainPlanHolder()
		holder.install(plan) { null }

		assertThat(holder.plan, name = "first read").isSameInstanceAs(plan)
		assertThat(holder.plan, name = "second read").isSameInstanceAs(plan)
	}

	@Test
	fun aSecondInstallIsRejected() {
		val holder = TrainPlanHolder()
		holder.install(plan) { null }

		val failure = assertFailsWith<IllegalStateException> { holder.install(TrainPlan.EMPTY) { null } }

		assertThat(failure.message, name = "message")
			.isEqualTo("The train plan of this simulation context is already installed")
	}

	@Test
	fun aTrainNameFindsItsRowThroughTheTrainNumber() {
		val holder = TrainPlanHolder()
		holder.install(plan) { name -> if (name == "Train #12") 7 else null }

		assertThat(holder.rowOf("Train #12"), name = "row of Train #12").isEqualTo(row)
		assertThat(holder.rowOf("Train #13"), name = "row of an unplanned name").isNull()
	}

	@Test
	fun aPlanRejectsARowUnderAnotherNumber() {
		val failure = assertFailsWith<IllegalArgumentException> { TrainPlan(mapOf(8 to row), emptySet()) }

		assertThat(failure.message, name = "message").isEqualTo("Plan row 8 holds train 7")
	}
}
