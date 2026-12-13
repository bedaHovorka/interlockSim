/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator - Test Suite
 *
 * Goal 9B SP13.2 (Issue #1590): the planned-track pick and the planned-dwell eligibility and refusal.
 */
package cz.vutbr.fit.interlockSim.sim

import assertk.assertThat
import assertk.assertions.contains
import assertk.assertions.isEqualTo
import assertk.assertions.isNotNull
import assertk.assertions.isNull
import cz.vutbr.fit.interlockSim.objects.core.TrackFacility
import cz.vutbr.fit.interlockSim.ports.denial.DenialClass
import cz.vutbr.fit.interlockSim.ports.denial.DenialCode
import kotlin.test.Test

/**
 * The policy side of Issue #1590 (traffic-simulation-expert ruling, decisions 4 and 6), pure and on every target:
 *
 * - [ReservationTargetPolicy.pick] takes the first available signal of the planned station track
 *   ([BlockInputObservation.plannedVia]) before the #1387 step, and never waits for it;
 * - [ReservationTargetPolicy.eligibleTarget] is `null` while [BlockInputObservation.ownerAwaitsPlannedDeparture];
 * - [RouteRequestAdmission.admits] refuses every target then with `TRAIN_DWELLING`, naming the ready second.
 */
class PlannedStopPolicyTest {
	private fun semaphore(
		name: String,
		available: Boolean
	) = CandidateTarget(name, SeparatorKind.SEMAPHORE, available)

	private fun homeSignalInput(plannedVia: Set<String>) =
		BlockInputObservation(
			blockId = "kN-Lib-1",
			towardSemaphoreName = "S_4_8",
			state = TrackFacility.State.OCCUPIED,
			ownerTrainId = TRAIN,
			isApproachingThisInput = true,
			pathSetUpTowardThisInput = false,
			pathAlreadyExtendedBeyond = false,
			candidateTargets = listOf(semaphore("S2", true), semaphore("S3", true), semaphore("S4", true)),
			destinationName = "S-Vin-1",
			destinationReachableVia = setOf("S3", "S4"),
			plannedVia = plannedVia
		)

	private fun departureInput(
		awaits: Boolean,
		ready: Double? = null
	) = BlockInputObservation(
		blockId = "k6",
		towardSemaphoreName = "S15",
		state = TrackFacility.State.OCCUPIED,
		ownerTrainId = TRAIN,
		isApproachingThisInput = true,
		pathSetUpTowardThisInput = false,
		pathAlreadyExtendedBeyond = false,
		candidateTargets = listOf(CandidateTarget("S-Vrs-3", SeparatorKind.IN_OUT, available = true)),
		destinationName = "S-Vrs-3",
		ownerAwaitsPlannedDeparture = awaits,
		ownerReadySecond = ready
	)

	@Test
	fun `an available planned signal wins over the first signal toward the own exit`() {
		assertThat(homeSignalInput(plannedVia = setOf("S4")).chosenTargetName(), name = "planned S4").isEqualTo("S4")
		assertThat(homeSignalInput(plannedVia = emptySet()).chosenTargetName(), name = "no plan").isEqualTo("S3")
	}

	@Test
	fun `a busy planned signal is not waited for`() {
		val busy =
			homeSignalInput(plannedVia = setOf("S4"))
				.let {
					it.copy(
						candidateTargets =
							it.candidateTargets.map { c ->
								if (c.name ==
									"S4"
								) {
									c.copy(available = false)
								} else {
									c
								}
							}
					)
				}

		assertThat(busy.chosenTargetName(), name = "planned S4 busy").isEqualTo("S3")
	}

	@Test
	fun `the empty default keeps every pick`() {
		val candidates = listOf(semaphore("S2", true), semaphore("S3", true))

		assertThat(
			ReservationTargetPolicy.pick(candidates, destinationName = "X", destinationReachableVia = setOf("S3")),
			name = "default plannedVia"
		).isEqualTo(semaphore("S3", true))
	}

	@Test
	fun `a train awaiting its planned departure is not eligible and is again once ready`() {
		assertThat(ReservationTargetPolicy.eligibleTarget(departureInput(awaits = true)), name = "dwelling").isNull()
		assertThat(ReservationTargetPolicy.eligibleTarget(departureInput(awaits = false)), name = "ready")
			.isEqualTo("S-Vrs-3")
	}

	@Test
	fun `a route request of a dwelling train is refused with TRAIN_DWELLING naming the ready second`() {
		val refusal =
			RouteRequestAdmission.admits(
				listOf(departureInput(awaits = true, ready = 2760.0)),
				emptyList(),
				TRAIN,
				"S15",
				"S-Vrs-3"
			)

		assertThat(refusal, name = "refusal").isNotNull()
		assertThat(refusal!!.denial.code, name = "code").isEqualTo(DenialCode.TRAIN_DWELLING)
		assertThat(refusal.denial.code.denialClass, name = "class").isEqualTo(DenialClass.WAIT)
		assertThat(refusal.denial.detail, name = "detail").contains("until second 2760")
		assertThat(
			RouteRequestAdmission.admits(listOf(departureInput(awaits = false)), emptyList(), TRAIN, "S15", "S-Vrs-3"),
			name = "ready train"
		).isNull()
	}

	private companion object {
		const val TRAIN = "Train #12"
	}
}
