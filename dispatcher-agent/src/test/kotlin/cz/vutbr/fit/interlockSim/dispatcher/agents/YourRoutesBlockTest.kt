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

import assertk.assertThat
import assertk.assertions.contains
import assertk.assertions.doesNotContain
import assertk.assertions.isEmpty
import assertk.assertions.isEqualTo
import assertk.assertions.isLessThanOrEqualTo
import assertk.assertions.isTrue
import cz.vutbr.fit.interlockSim.dispatcher.agents.YourRoutesFixture.LEAD_SIM_SECONDS
import cz.vutbr.fit.interlockSim.dispatcher.agents.YourRoutesFixture.SIM_TIME
import cz.vutbr.fit.interlockSim.dispatcher.agents.YourRoutesFixture.observation
import cz.vutbr.fit.interlockSim.dispatcher.agents.YourRoutesFixture.render
import cz.vutbr.fit.interlockSim.dispatcher.agents.YourRoutesFixture.route
import cz.vutbr.fit.interlockSim.ports.TrainPositionReading
import cz.vutbr.fit.interlockSim.sim.DispatchObservation
import org.junit.jupiter.api.Test

/**
 * The YOUR ROUTES block of the V2 cycle message (Issue #1249; owner ruling R6: the LLM observation tells the model
 * when a route expires; the block consumes expiry deadlines, not `ReservationExpired` events). One line per live route: route id, owner, from -> to, state
 * (approach / occupied / clear), the age since it was set, its renewals and `expires_in_s`, the owner's expiry
 * deadline (`RouteReading.expiresAtSimTime`) minus the snapshot time; every route of one owner shows the same value.
 * A route of an owner that is neither active nor queued is flagged ORPHAN and shows `expires_in_s=0` (the orphan
 * sweeper releases it at its next step, whatever the kernel's clock says); a route whose `expires_in_s` is inside
 * the model profile's warning lead time is flagged to be renewed or cancelled now. The block is cut to the
 * [PromptPart.YOUR_ROUTES] budget, and the V1 cycle message has no such block.
 */
class YourRoutesBlockTest {
	private fun v2(
		budget: PromptBudget = PromptBudget(ToolSurface.V2),
		lead: Double? = LEAD_SIM_SECONDS,
		sweeperDeadline: (String) -> Double? = { null }
	): (ai.koog.agents.core.agent.AIAgent<String, String>) -> KoogDispatchAgentImpl =
		{
			KoogDispatchAgentImpl(
				it,
				toolSurface = ToolSurface.V2,
				promptBudget = budget,
				yourRoutes = YourRoutesBlock(lead, sweeperDeadline)
			)
		}

	@Test
	fun `the block pins route id, owner, ends, state, age, renewals and expires_in_s, soonest expiry first`() {
		val (prompt, cuts) = render(observation(), v2())

		assertThat(prompt).contains(
			"YOUR ROUTES (id owner: from -> to, state, age since set, renewals, seconds to expiry; the expiry clock " +
				"runs per train, none: no clock runs; the owner is shown for information only: renew_route or " +
				"cancel_route a route by its id before its expires_in_s reaches 0; EXPIRES SOON: do it this cycle; " +
				"ORPHAN: no train needs the route):\n" +
				"- R6 Train 9: S3 -> C, clear, age 90 s, renewed 0, expires_in_s=0, EXPIRES SOON, ORPHAN\n" +
				"- R5 Train 2: A -> S1, approach, age 50 s, renewed 0, expires_in_s=30, EXPIRES SOON\n" +
				"- R3 Train 1: S1 -> S2, occupied, age 30 s, renewed 0, expires_in_s=60\n" +
				"- R4 Train 1: S2 -> B, approach, age 20 s, renewed 2, expires_in_s=60\n"
		)
		assertThat(cuts.cutParts).isEmpty()
	}

	@Test
	fun `every route of one owner shows that owner's expires_in_s`() {
		val (prompt, _) = render(observation(), v2())

		val train1 = prompt.lines().filter { it.startsWith("- R") && it.contains(" Train 1: ") }
		assertThat(train1.map { it.substringAfter("expires_in_s=") }.toSet()).isEqualTo(setOf("60"))
	}

	@Test
	fun `the block comes after the train lists and before the closing line`() {
		val (prompt, _) = render(observation(), v2())

		val lines = prompt.trimEnd().lines()
		val header = lines.indexOfFirst { it.startsWith("YOUR ROUTES") }
		assertThat(header > lines.indexOfFirst { it.startsWith("- Train 2 (queued)") }, name = "after the trains").isTrue()
		assertThat(lines.last()).isEqualTo(
			"When your actions for this tick are done, finish with one short plain-text sentence and no further tool calls."
		)
	}

	@Test
	fun `no lead time from the profile flags no route`() {
		val (prompt, _) = render(observation(), v2(lead = null))

		assertThat(prompt).contains("expires_in_s=30\n")
		assertThat(prompt).doesNotContain(", EXPIRES SOON")
	}

	@Test
	fun `no live route renders no block`() {
		val (prompt, _) = render(observation(routes = emptyList()), v2())

		assertThat(prompt).doesNotContain("YOUR ROUTES")
	}

	@Test
	fun `a cut keeps the soonest-expiring routes, says the hidden ones still expire and records the cut`() {
		// Route Rn of train n expires (31 - n) s from now, so the routes with the highest ids expire soonest.
		val many =
			(1..30).map {
				route("R$it", "Train $it", "S$it", "S${it + 1}", "s-$it", false, 90.0, 0, SIM_TIME + 31 - it)
			}
		// Every owner runs, so no route is an orphan's (released at the next step, shown as 0).
		val running =
			observation(routes = many).let { base ->
				base.copy(
					snapshot =
						base.snapshot.copy(
							trainPositions = (1..30).map { TrainPositionReading("Train $it", 0.0, 0.0, 0.0, null) }
						)
				)
			}
		val (prompt, cuts) = render(running, v2(PromptBudget(ToolSurface.V2, tokenFactor = CUT_FACTOR)))

		val routeLines = prompt.lines().filter { it.startsWith("- R") }
		assertThat(routeLines.size in 1..29, name = "some route lines are kept, some left out").isTrue()
		assertThat(prompt).contains(
			"… ${30 - routeLines.size} more routes not shown (they still expire; the soonest are listed above)"
		)
		assertThat(routeLines.map { it.substringBefore(" Train") })
			.isEqualTo((30 downTo 31 - routeLines.size).map { "- R$it" })
		// The 30 running trains overflow their own list at this factor too; this test pins the routes' cut.
		assertThat(cuts.cutParts).contains(PromptPart.YOUR_ROUTES)
	}

	@Test
	fun `a cut block stays within the YOUR_ROUTES budget with its header counted`() {
		val budget = PromptBudget(ToolSurface.V2, tokenFactor = CUT_FACTOR)

		val (block, cuts) = renderBlock(runningObservation(30), budget)

		assertThat(cuts.cutParts).contains(PromptPart.YOUR_ROUTES)
		assertThat(block.lines().count { it.startsWith("- R") } > 0, name = "some route lines are kept").isTrue()
		assertThat(budget.tokensOf(block), name = "block tokens")
			.isLessThanOrEqualTo(budget.budgetOf(PromptPart.YOUR_ROUTES))
	}

	@Test
	fun `an uncut block stays within the YOUR_ROUTES budget`() {
		val budget = PromptBudget(ToolSurface.V2)

		val (block, cuts) = renderBlock(observation(), budget)

		assertThat(cuts.cutParts).isEmpty()
		assertThat(budget.tokensOf(block), name = "block tokens")
			.isLessThanOrEqualTo(budget.budgetOf(PromptPart.YOUR_ROUTES))
	}

	@Test
	fun `route lines that fit alone are cut when the header takes the block over its budget`() {
		val running = runningObservation(10)
		val (whole, _) = renderBlock(running, PromptBudget(ToolSurface.V2))
		val routeLines = whole.lines().filter { it.startsWith("- R") }
		// A factor at which the route lines alone take just under the budget, so the header cannot fit beside them.
		val factor =
			(PromptBudget.budgetOf(ToolSurface.V2, PromptPart.YOUR_ROUTES) - 1.0) /
				PromptTokenEstimate.of(routeLines.joinToString("\n"))
		val budget = PromptBudget(ToolSurface.V2, tokenFactor = factor)
		assertThat(budget.tokensOf(routeLines.joinToString("\n")), name = "route lines alone")
			.isLessThanOrEqualTo(budget.budgetOf(PromptPart.YOUR_ROUTES))

		val (block, cuts) = renderBlock(running, budget)

		assertThat(cuts.cutParts).contains(PromptPart.YOUR_ROUTES)
		assertThat(budget.tokensOf(block), name = "block tokens")
			.isLessThanOrEqualTo(budget.budgetOf(PromptPart.YOUR_ROUTES))
	}

	@Test
	fun `equal expiries keep route id order and routes without a clock come last`() {
		val routes =
			listOf(
				route("R12", "Train 1", "S1", "S2", "s-a", false, 90.0, 0, null),
				route("R10", "Train 1", "S2", "S3", "s-b", false, 90.0, 0, SIM_TIME + 20),
				route("R2", "Train 2", "A", "S1", "s-c", false, 90.0, 0, SIM_TIME + 20),
				route("R7", "Train 9", "S3", "C", "s-d", false, 90.0, 0, SIM_TIME + 5)
			)
		val (prompt, _) = render(observation(routes = routes), v2())

		assertThat(prompt.lines().filter { it.startsWith("- R") }.map { it.substringBefore(" Train") })
			.isEqualTo(listOf("- R7", "- R2", "- R10", "- R12"))
	}

	@Test
	fun `a sweeper deadline earlier than the kernel's is shown on every route of that owner`() {
		val (prompt, _) = render(observation(), v2(sweeperDeadline = { if (it == "Train 1") SIM_TIME + 12.5 else null }))

		val train1 = prompt.lines().filter { it.startsWith("- R") && it.contains(" Train 1: ") }
		assertThat(train1.map { it.substringAfter("expires_in_s=") }.toSet()).isEqualTo(setOf("12, EXPIRES SOON"))
	}

	@Test
	fun `the kernel deadline is shown when it is earlier or the sweeper has none`() {
		val (prompt, _) = render(observation(), v2(sweeperDeadline = { if (it == "Train 2") SIM_TIME + 50 else null }))

		assertThat(prompt).contains("- R5 Train 2: A -> S1, approach, age 50 s, renewed 0, expires_in_s=30, EXPIRES SOON")
		assertThat(prompt).contains("- R3 Train 1: S1 -> S2, occupied, age 30 s, renewed 0, expires_in_s=60\n")
	}

	@Test
	fun `a sweeper deadline alone is shown when the kernel runs no clock, and none when neither does`() {
		val noKernelClock = observation(routes = listOf(route("R3", "Train 1", "S1", "S2", "s-a", true, 70.0, 0, null)))
		val (shown, _) = render(noKernelClock, v2(sweeperDeadline = { if (it == "Train 1") SIM_TIME + 40 else null }))
		val (none, _) = render(noKernelClock, v2())

		assertThat(shown).contains("- R3 Train 1: S1 -> S2, occupied, age 30 s, renewed 0, expires_in_s=40, EXPIRES SOON\n")
		assertThat(none).contains("- R3 Train 1: S1 -> S2, occupied, age 30 s, renewed 0, expires_in_s=none\n")
	}

	@Test
	fun `an orphan's routes show expires_in_s=0 because the sweeper releases them at its next step`() {
		val orphan = listOf(route("R6", "Train 9", "S3", "C", "s-d", true, 10.0, 0, SIM_TIME + 500))
		val (flagged, _) =
			render(observation(routes = orphan), v2(sweeperDeadline = { if (it == "Train 9") SIM_TIME + 400 else null }))
		val (noLead, _) = render(observation(routes = orphan), v2(lead = null))

		assertThat(flagged)
			.contains("- R6 Train 9: S3 -> C, clear, age 90 s, renewed 0, expires_in_s=0, EXPIRES SOON, ORPHAN\n")
		assertThat(noLead).contains("- R6 Train 9: S3 -> C, clear, age 90 s, renewed 0, expires_in_s=0, ORPHAN\n")
	}

	@Test
	fun `the V1 cycle message stays byte-equal and has no YOUR ROUTES block`() {
		val (prompt, cuts) =
			render(observation()) {
				KoogDispatchAgentImpl(
					it,
					toolSurface = ToolSurface.V1,
					promptBudget = PromptBudget(ToolSurface.V1),
					yourRoutes = YourRoutesBlock(LEAD_SIM_SECONDS)
				)
			}

		// Captured from the cycle message before Issue #1249 (base a087c2ba) on the same fixture.
		assertThat(prompt).isEqualTo(
			"Dispatch cycle at simTime=100.0.\n" +
				"Active (approved) trains right now: 1 / 2\n" +
				"- Train 1 (active) -> no section ahead is reservable this cycle — make no route request for this " +
				"train; it waits.\n" +
				"Queued (unapproved) trains: 1\n" +
				"- Train 2 (queued) -> needs approve_train only — its first route is offered on a later cycle, once " +
				"it is running.\n" +
				"The two lists above are the complete set of trains you may name this cycle; pass a trainId/trainName " +
				"exactly as written there, never one you inferred. Switch and signal aspects change as a side effect " +
				"of requesting and canceling routes — there is no tool to set them directly.\n" +
				"Reminder: a granted route reservation alone does not move a train — call approve_train(trainId) for " +
				"each queued train above once you want it to depart.\n" +
				"When your actions for this tick are done, finish with one short plain-text sentence and no further " +
				"tool calls.\n"
		)
		assertThat(cuts.cutParts).isEmpty()
	}

	/** [count] routes, route Rn of the running train n expiring (31 - n) s from now; no route is an orphan's. */
	private fun runningObservation(count: Int) =
		observation(
			routes =
				(1..count).map {
					route("R$it", "Train $it", "S$it", "S${it + 1}", "s-$it", false, 90.0, 0, SIM_TIME + 31 - it)
				}
		).let { base ->
			base.copy(
				snapshot =
					base.snapshot.copy(
						trainPositions = (1..count).map { TrainPositionReading("Train $it", 0.0, 0.0, 0.0, null) }
					)
			)
		}

	/** The YOUR ROUTES block alone, rendered for [observation] within [budget], with the cuts it recorded. */
	private fun renderBlock(
		observation: DispatchObservation,
		budget: PromptBudget
	): Pair<String, CyclePromptCuts> {
		val cuts = CyclePromptCuts()
		return YourRoutesBlock(LEAD_SIM_SECONDS).render(observation, budget, cuts) to cuts
	}

	private companion object {
		/** A factor that leaves room for the header and a few route lines only. */
		const val CUT_FACTOR: Double = 4.0
	}
}
