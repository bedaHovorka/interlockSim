/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator
 *
 * Bedrich Hovorka
 */
package cz.vutbr.fit.interlockSim.dispatcher.agents

import ai.koog.agents.core.agent.AIAgent
import cz.vutbr.fit.interlockSim.objects.core.TrackFacility
import cz.vutbr.fit.interlockSim.ports.BlockOccupancyReading
import cz.vutbr.fit.interlockSim.ports.RouteReading
import cz.vutbr.fit.interlockSim.ports.SimulationSnapshot
import cz.vutbr.fit.interlockSim.ports.TrainPositionReading
import cz.vutbr.fit.interlockSim.sim.DispatchObservation
import cz.vutbr.fit.interlockSim.sim.QueuedTrainObservation
import io.mockk.coEvery
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext

/**
 * The fixture snapshot of the YOUR ROUTES tests (Issue #1249), at simulated second 100: the active `Train 1` holds
 * R3 (entered, it stands on it) and R4 (renewed twice, not entered); the queued `Train 2` holds its entry route R5,
 * 30 s from its expiry; R6 belongs to `Train 9`, which is neither active nor queued, and no expiry clock runs on it.
 */
internal object YourRoutesFixture {
	const val SIM_TIME: Double = 100.0

	/** The fixture's lead time: R5 (30 s left) is inside it, the routes of `Train 1` (60 s left) are not. */
	const val LEAD_SIM_SECONDS: Double = 45.0

	val routes: List<RouteReading> =
		listOf(
			route("R3", "Train 1", "S1", "S2", "s-a", entered = true, setAt = 70.0, renewals = 0, expiresAt = 160.0),
			route("R4", "Train 1", "S2", "B", "s-b", entered = false, setAt = 80.0, renewals = 2, expiresAt = 160.0),
			route("R5", "Train 2", "A", "S1", "s-c", entered = false, setAt = 50.0, renewals = 0, expiresAt = 130.0),
			route("R6", "Train 9", "S3", "C", "s-d", entered = true, setAt = 10.0, renewals = 0, expiresAt = null)
		)

	/** The fixture observation; [routes] replaces the routes of the snapshot (default: the four above). */
	fun observation(routes: List<RouteReading> = this.routes): DispatchObservation =
		DispatchObservation(
			snapshot =
				SimulationSnapshot.EMPTY.copy(
					simTime = SIM_TIME,
					blocks =
						listOf(
							BlockOccupancyReading("k1", TrackFacility.State.OCCUPIED, "Train 1", "s-a"),
							BlockOccupancyReading("k2", TrackFacility.State.RESERVED, null, "s-b"),
							BlockOccupancyReading("k3", TrackFacility.State.RESERVED, null, "s-c"),
							BlockOccupancyReading("k4", TrackFacility.State.RESERVED, null, "s-d")
						),
					trainPositions =
						listOf(
							TrainPositionReading(
								trainId = "Train 1",
								velocity = 5.0,
								acceleration = 0.0,
								totalDistance = 0.0,
								frontSectionName = null
							)
						),
					routes = routes
				),
			unapprovedTrains =
				listOf(QueuedTrainObservation(trainId = "Train 2", destinationInOutName = "B", entryInOutName = "A")),
			innerBlockInputs = emptyList(),
			outerBlockInputs = emptyList()
		)

	fun route(
		id: String,
		owner: String,
		from: String,
		to: String,
		section: String,
		entered: Boolean,
		setAt: Double,
		renewals: Int,
		expiresAt: Double?
	): RouteReading =
		RouteReading(
			routeId = id,
			trainId = owner,
			fromName = from,
			toName = to,
			sectionIds = listOf(section),
			entered = entered,
			setAtSimTime = setAt,
			renewals = renewals,
			expiresAtSimTime = expiresAt
		)

	/** Renders one cycle message of [agentOf]'s agent for [observation] under a fresh [CyclePromptCuts]. */
	fun render(
		observation: DispatchObservation,
		agentOf: (AIAgent<String, String>) -> KoogDispatchAgentImpl
	): Pair<String, CyclePromptCuts> {
		val aiAgent = mockk<AIAgent<String, String>>()
		val prompts = mutableListOf<String>()
		coEvery { aiAgent.run(any(), null) } answers {
			prompts.add(firstArg())
			"done"
		}
		val agent = agentOf(aiAgent)
		val cuts = CyclePromptCuts()
		runBlocking { withContext(cuts) { agent.decideAsync(observation) } }
		return prompts.single() to cuts
	}
}
