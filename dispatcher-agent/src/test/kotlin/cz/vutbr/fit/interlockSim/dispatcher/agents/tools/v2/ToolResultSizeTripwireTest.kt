/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator
 *
 * Bedrich Hovorka
 */
package cz.vutbr.fit.interlockSim.dispatcher.agents.tools.v2

import assertk.assertThat
import assertk.assertions.contains
import assertk.assertions.isGreaterThan
import assertk.assertions.isLessThanOrEqualTo
import assertk.assertions.isNotEmpty
import assertk.assertions.startsWith
import cz.vutbr.fit.interlockSim.command.ActionAuthor
import cz.vutbr.fit.interlockSim.command.CommandCommit
import cz.vutbr.fit.interlockSim.command.CommitResult
import cz.vutbr.fit.interlockSim.command.HighLevelCommand
import cz.vutbr.fit.interlockSim.command.LowLevelBatch
import cz.vutbr.fit.interlockSim.command.LowLevelCommand
import cz.vutbr.fit.interlockSim.command.LowLevelCommandQueue
import cz.vutbr.fit.interlockSim.command.LowLevelDrain
import cz.vutbr.fit.interlockSim.command.translate.CommandTranslator
import cz.vutbr.fit.interlockSim.context.navigation.buildRouteTable
import cz.vutbr.fit.interlockSim.dispatcher.CommandCorrelationMap
import cz.vutbr.fit.interlockSim.dispatcher.CommandId
import cz.vutbr.fit.interlockSim.dispatcher.ParentOutcomeTally
import cz.vutbr.fit.interlockSim.dispatcher.agents.CommandOutcomeText
import cz.vutbr.fit.interlockSim.dispatcher.agents.PromptTokenEstimate
import cz.vutbr.fit.interlockSim.dispatcher.agents.SinkHolder
import cz.vutbr.fit.interlockSim.dispatcher.agents.ToolResult
import cz.vutbr.fit.interlockSim.dispatcher.agents.tools.ApproveTrainTool
import cz.vutbr.fit.interlockSim.dispatcher.changedBy
import cz.vutbr.fit.interlockSim.dispatcher.emergencyOutcomeOf
import cz.vutbr.fit.interlockSim.dispatcher.observation.AppliedOutcome
import cz.vutbr.fit.interlockSim.dispatcher.routing.RoutedDecision
import cz.vutbr.fit.interlockSim.dispatcher.testutil.DispatcherKoinTestBase
import cz.vutbr.fit.interlockSim.dispatcher.testutil.loadNetworkContext
import cz.vutbr.fit.interlockSim.objects.cells.RailSwitch
import cz.vutbr.fit.interlockSim.ports.DispatchLoopSensorPort
import cz.vutbr.fit.interlockSim.ports.DispatchLoopSnapshot
import cz.vutbr.fit.interlockSim.ports.NO_HOLD_TO_RELEASE
import cz.vutbr.fit.interlockSim.ports.NetworkPerceptionPort
import cz.vutbr.fit.interlockSim.ports.RouteLookup
import cz.vutbr.fit.interlockSim.ports.RouteReading
import cz.vutbr.fit.interlockSim.ports.RouteRelease
import cz.vutbr.fit.interlockSim.ports.RouteRequestResult
import cz.vutbr.fit.interlockSim.ports.RouteTable
import cz.vutbr.fit.interlockSim.ports.RouteTableEntry
import cz.vutbr.fit.interlockSim.ports.SimulationSnapshot
import cz.vutbr.fit.interlockSim.ports.TimetableReading
import cz.vutbr.fit.interlockSim.ports.TrainPerceptionReading
import cz.vutbr.fit.interlockSim.ports.TrainPositionReading
import cz.vutbr.fit.interlockSim.ports.denial.ConflictElement
import cz.vutbr.fit.interlockSim.ports.denial.ConflictKind
import cz.vutbr.fit.interlockSim.ports.denial.Denial
import cz.vutbr.fit.interlockSim.ports.denial.DenialCode
import cz.vutbr.fit.interlockSim.ports.denial.PreconditionChangedText
import cz.vutbr.fit.interlockSim.sim.QueuedTrainObservation
import cz.vutbr.fit.interlockSim.testutil.NetworkResources
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Test

/**
 * The length of every V2 tool result and outcome line on the station with the longest names (Issues #1588, #1639;
 * ADR part 2 §2.3 with the amendment of 2026-12-14), measured with [PromptTokenEstimate.of]: a success at most 25
 * tokens, a refusal body at most 35 with one to three alternatives when the row has any, a call header at most 30, a
 * granted line at most 55 and a refused line at most 65 (the call header included).
 *
 * The refusals are the translator's own: every `set_route` and `reroute` from every signal of
 * `praha-hlavni-nadrazi-station.xml` (the train standing there, with a held route) to every name of the station,
 * without `via`, with the longest key alias and with the longest full route key as `via`; every `hold_train` with
 * every name as `clear_of` (`S_60_20` among them), and the `hold_train`, `reroute`, `cancel_route` and
 * `renew_route` rows of unknown, unadmitted, entered and exited trains and routes. Worst-case names: trains
 * `Train #9999` and `Train #9994`, route ids `R9999`. The measured maxima are recorded in the #1639 PR body.
 *
 * An echoed argument over 8 tokens is cut to at most 6 tokens and `…` ([CommandOutcomeText.echo], amendment 2): a
 * character cut does not bound tokens, because the estimate counts every digit and punctuation mark (a 15-character
 * section id is 13 tokens), and with the 24-character cut the call header measured 43 and the refused line 71.
 */
class ToolResultSizeTripwireTest : DispatcherKoinTestBase() {
	private lateinit var table: RouteTable
	private lateinit var signals: List<String>
	private lateinit var names: List<String>
	private lateinit var longestAlias: String
	private lateinit var longestKey: String

	private fun buildPraha() {
		loadNetworkContext(NetworkResources.PRAHA_HLAVNI_NADRAZI_STATION_XML).use { context ->
			table = buildRouteTable(context)
		}
		val entries = table.routes.values.flatMap { (it as? RouteLookup.Found)?.routes.orEmpty() }
		signals = entries.map { it.fromName }.distinct()
		names =
			(
				entries.flatMap { listOfNotNull(it.fromName, it.toName, it.stationTrackName) + it.sectionIds } +
					table.throughRoutes.keys.flatMap { listOf(it.fromName, it.toName) }
			).distinct()
		longestAlias = table.keyAliases.values.maxBy { it.length }
		longestKey = table.keyAliases.keys.maxBy { it.length }
	}

	private fun snapshot(standingAt: String): DispatchLoopSnapshot {
		val perception =
			TrainPerceptionReading(
				trainId = TRAIN,
				signalAheadName = standingAt,
				signalAheadAspect = null,
				distanceToSignalAheadMetres = 0.0,
				currentSpeedLimitMps = 0.0,
				velocity = 0.0,
				acceleration = 0.0,
				totalDistance = 0.0,
				frontSectionName = "front",
				destinationInOutName =
					table.throughRoutes.keys
						.first()
						.toName,
				scheduledArrivalTime = 0.0,
				isDwelling = false
			)
		val held = RouteReading(ROUTE, TRAIN, standingAt, names.maxBy { it.length }, listOf("x"), entered = false)
		val exited = RouteReading(EXITED_ROUTE, "Train #9998", standingAt, standingAt, listOf("y"), entered = false)
		val entered = RouteReading(ENTERED_ROUTE, OTHER_TRAIN, standingAt, standingAt, listOf("x"), entered = true)
		return DispatchLoopSnapshot(
			queuedTrains = listOf(QueuedTrainObservation("Train #9997", "A", "B")),
			innerBlockInputs = emptyList(),
			outerBlockInputs = emptyList(),
			tick = 7L,
			snapshot =
				SimulationSnapshot(
					simTime = 14.0,
					semaphores = emptyList(),
					blocks = emptyList(),
					trainPositions = emptyList(),
					timetables =
						listOf(
							TimetableReading(TRAIN, "A", perception.destinationInOutName, 0.0, 0.0),
							TimetableReading(OTHER_TRAIN, "A", perception.destinationInOutName, 0.0, 0.0)
						),
					trainPerceptions = listOf(perception, perception.copy(trainId = OTHER_TRAIN)),
					routes = listOf(held, exited, entered)
				)
		)
	}

	private fun commands(): List<HighLevelCommand> =
		names.flatMap { target ->
			listOf(
				HighLevelCommand.SetRoute(TRAIN, target),
				HighLevelCommand.SetRoute(TRAIN, target, longestAlias),
				HighLevelCommand.SetRoute(TRAIN, target, longestKey),
				HighLevelCommand.Reroute(TRAIN, target),
				HighLevelCommand.Reroute(TRAIN, target, longestAlias),
				HighLevelCommand.Reroute(TRAIN, target, longestKey),
				HighLevelCommand.HoldTrain(TRAIN, OTHER_TRAIN, target),
				HighLevelCommand.HoldTrain(OTHER_TRAIN, TRAIN, target)
			)
		} +
			listOf(
				HighLevelCommand.SetRoute("Train #9996", names.first()),
				HighLevelCommand.CancelRoute("R9990"),
				HighLevelCommand.RenewRoute("R9990"),
				HighLevelCommand.RenewRoute(EXITED_ROUTE),
				HighLevelCommand.CancelRoute(ENTERED_ROUTE),
				HighLevelCommand.HoldTrain(TRAIN, TRAIN, names.first()),
				HighLevelCommand.HoldTrain("Train #9997", TRAIN, names.first()),
				HighLevelCommand.HoldTrain(TRAIN, "Train #9995", names.first()),
				HighLevelCommand.HoldTrain(TRAIN, OTHER_TRAIN, "Nowhere #9999"),
				HighLevelCommand.Reroute("Train #9996", names.first()),
				HighLevelCommand.Reroute(OTHER_TRAIN, names.first())
			)

	@Test
	fun `every V2 result and outcome line stays within its cap`() {
		buildPraha()
		val refusals = mutableListOf<Pair<HighLevelCommand, Denial>>()
		for (signal in signals) {
			val snapshot = snapshot(signal)
			for (command in commands()) {
				CommandTranslator.preCheck(snapshot, table, command)?.let { refusals += command to it.denial }
			}
		}
		assertThat(refusals).isNotEmpty()
		val bodies = refusals.map { (command, denial) -> Triple(command, denial, CommandOutcomeText.refusal(denial)) }
		bodies.forEach { (_, denial, body) ->
			val shown = body.substringAfter("; try: ", "").split(", ").filter { it.isNotEmpty() }
			assertThat(shown.size, name = "alternatives of $body").isLessThanOrEqualTo(3)
			if (denial.alternatives.isNotEmpty()) assertThat(shown, name = "alternatives of $body").isNotEmpty()
		}
		val maxBody = bodies.maxBy { PromptTokenEstimate.of(it.third) }.third
		val calls = refusals.map { checkNotNull(CommandOutcomeText.callOf(it.first)) }
		val maxCall = calls.maxBy { PromptTokenEstimate.of(it) }
		val maxRefused =
			bodies.map { (command, _, body) -> "${CommandOutcomeText.callOf(command)}: $body" }.maxBy {
				PromptTokenEstimate.of(it)
			}
		val grantedCall = "set_route($TRAIN, ${CommandOutcomeText.echo(names.maxBy { it.length })}, via $longestAlias)"
		val granted =
			"$grantedCall: " +
				CommandOutcomeText.of(
					AppliedOutcome.CommandOutcome(
						grantedCall,
						applied = true,
						denial = null,
						routeId = ROUTE,
						id = CommandId(1L),
						tickIndex = 1L
					)
				)
		// Issue #1639 row (b): the emergency results are successes too.
		val successTokens = listOf(ACCEPTED, EMERGENCY_POSTED, EMERGENCY_ENTERED).maxOf { PromptTokenEstimate.of(it) }
		val longest = names.maxBy { PromptTokenEstimate.of(it) }
		// A route ends at a signal or an exit: the break and the stop are the longest route targets of the station.
		val longestSignal =
			table.routes.values
				.flatMap { (it as? RouteLookup.Found)?.routes.orEmpty() }
				.map { it.toName }
				.maxBy { PromptTokenEstimate.of(it) }
		val chainCall = "reroute($TRAIN, ${CommandOutcomeText.echo(longestSignal)}, via $longestAlias)"
		// Issue #1639 review: a broken chain also names what still changed, here a reroute's release and two routes.
		val brokenChain =
			"$chainCall: " +
				CommandOutcomeText.ofParent(
					AppliedOutcome.ParentOutcome(
						commandType = "reroute",
						trainId = TRAIN,
						applied = false,
						denial = RouteRequestResult.Conflict(longest, OTHER_TRAIN).denial,
						stillChanged =
							listOf(
								"routes $ROUTE, $EXITED_ROUTE, $ENTERED_ROUTE released",
								"2 routes set, $longestSignal -> $longestSignal"
							),
						id = CommandId(2L),
						tickIndex = 1L,
						call = chainCall,
						firstRefusedTo = longestSignal,
						standsAt = longestSignal
					)
				)
		println(
			"ToolResultSizeTripwireTest: success $successTokens, refusal body ${PromptTokenEstimate.of(maxBody)} " +
				"($maxBody), call header ${PromptTokenEstimate.of(maxCall)} ($maxCall), refused line " +
				"${PromptTokenEstimate.of(maxRefused)} ($maxRefused), granted line ${PromptTokenEstimate.of(granted)} " +
				"($granted), longest key alias '$longestAlias', ${refusals.size} refusals"
		)

		assertThat(successTokens, name = "tool success").isLessThanOrEqualTo(SUCCESS_TOKENS)
		assertThat(PromptTokenEstimate.of(maxBody), name = "refusal body").isLessThanOrEqualTo(MAX_REFUSAL_TOKENS)
		assertThat(PromptTokenEstimate.of(maxCall), name = "call header").isLessThanOrEqualTo(MAX_CALL_HEADER_TOKENS)
		assertThat(PromptTokenEstimate.of(maxRefused), name = "refused line").isLessThanOrEqualTo(MAX_REFUSED_LINE_TOKENS)
		assertThat(PromptTokenEstimate.of(granted), name = "granted line").isLessThanOrEqualTo(MAX_GRANTED_LINE_TOKENS)
		println("ToolResultSizeTripwireTest: broken-chain line ${PromptTokenEstimate.of(brokenChain)} ($brokenChain)")
		assertThat(
			PromptTokenEstimate.of(brokenChain),
			name = "broken-chain line"
		).isLessThanOrEqualTo(MAX_REFUSED_LINE_TOKENS)
	}

	/**
	 * The drain-time refusals (Issue #1639, KTL review B5): the kernel's re-check and the port's name resolution
	 * ([PreconditionChangedText], every tail on every Praha section, switch, route key and signal), the replacement
	 * of a reroute the real [LowLevelDrain] does not carry out, the `release_hold` refusal of the hold port and a
	 * reroute parent whose release kept the longest Praha route in the approach lock. Each is measured as the line
	 * the model reads: the worst-case call header, the body, and for a reroute the released routes (a chain of three,
	 * the longest one named id by id).
	 */
	@Test
	fun `every drain-time V2 refusal and parent line stays within its cap`() {
		buildPraha()
		val entries = table.routes.values.flatMap { (it as? RouteLookup.Found)?.routes.orEmpty() }
		val longestName = names.maxBy { it.length }
		val longestSignal = signals.maxBy { it.length }
		val text = PreconditionChangedText
		val tails =
			entries.flatMap { it.sectionIds }.distinct().flatMap {
				listOf(text.approachLock(it), text.sectionHeld(it, OTHER_TRAIN), text.unknownSection(it))
			} +
				entries.flatMap { it.switchSettings }.distinctBy { it.switchName }.flatMap {
					val other = RailSwitch.Conf.entries.first { conf -> conf != it.conf }
					listOf(
						text.switchClaimed(it.switchName, OTHER_TRAIN, other, it.conf),
						text.switchLocked(it.switchName, other, it.conf),
						text.unknownSwitch(it.switchName)
					)
				} +
				table.keyAliases.keys.map { text.notARoute(it, longestName, longestName) } +
				text.notARoute(null, longestName, longestName) +
				signals.flatMap { listOf(text.originNotContiguous(it, TRAIN), text.originDiffers(it, longestSignal)) }
		val denials =
			tails.map {
				Denial.PreconditionChanged(
					DenialCode.PRECONDITION_CHANGED,
					text.detail(DRAIN_N, DRAIN_D, it),
					conflictAt = ConflictElement(ConflictKind.SECTION, "x"),
					n = DRAIN_N,
					d = DRAIN_D
				)
			} + notCarriedDenials() + Denial.Plain(DenialCode.NO_ROUTE_HELD, NO_HOLD_TO_RELEASE)
		val setCall = checkNotNull(CommandOutcomeText.callOf(HighLevelCommand.SetRoute(TRAIN, longestName, longestAlias)))
		val rerouteCall =
			checkNotNull(CommandOutcomeText.callOf(HighLevelCommand.Reroute(TRAIN, longestName, longestAlias)))
		val releaseHoldCall = checkNotNull(CommandOutcomeText.callOf(HighLevelCommand.ReleaseHold(TRAIN)))
		val longestRoute = entries.maxBy { PromptTokenEstimate.of(it.sectionIds.joinToString(", ")) }
		val keptRelease =
			checkNotNull(
				changedBy(
					LowLevelCommand.ReleaseRoute(ROUTE, ActionAuthor.LLM, 0L),
					CommitResult.RouteReleased(
						RouteRelease(
							anyReleased = true,
							longestRoute.sectionIds,
							chainRouteIds = listOf(ROUTE, EXITED_ROUTE, ENTERED_ROUTE)
						)
					)
				)
			)
		val routeSet =
			checkNotNull(
				changedBy(
					LowLevelCommand.SetRoute(
						train = TRAIN,
						fromName = longestSignal,
						toName = entries.maxBy { it.toName.length }.toName,
						routeKey = longestKey,
						precondition = null,
						countsBlockTransition = false,
						author = ActionAuthor.LLM,
						parentSeq = 0L
					),
					CommitResult.RouteRequested(RouteRequestResult.Reserved(TRAIN, 1))
				)
			)
		val bodies = denials.map { CommandOutcomeText.refusal(it) }
		val refusedLines =
			denials.flatMap { denial ->
				listOf(
					"$setCall: ${CommandOutcomeText.of(commandOutcome(setCall, denial))}",
					"$releaseHoldCall: ${CommandOutcomeText.of(commandOutcome(releaseHoldCall, denial))}",
					"$rerouteCall: ${CommandOutcomeText.ofParent(parentOutcome(rerouteCall, denial, listOf(keptRelease)))}"
				)
			}
		val grantedParent =
			"$rerouteCall: ${CommandOutcomeText.ofParent(parentOutcome(rerouteCall, null, listOf(keptRelease, routeSet)))}"
		val maxBody = bodies.maxBy { PromptTokenEstimate.of(it) }
		val maxRefused = refusedLines.maxBy { PromptTokenEstimate.of(it) }
		println(
			"ToolResultSizeTripwireTest (drain time): refusal body ${PromptTokenEstimate.of(maxBody)} ($maxBody), " +
				"refused line ${PromptTokenEstimate.of(maxRefused)} ($maxRefused), granted reroute line " +
				"${PromptTokenEstimate.of(grantedParent)} ($grantedParent), ${denials.size} refusals"
		)

		assertThat(PromptTokenEstimate.of(maxBody), name = "drain-time refusal body")
			.isLessThanOrEqualTo(MAX_REFUSAL_TOKENS)
		assertThat(PromptTokenEstimate.of(maxRefused), name = "drain-time refused line")
			.isLessThanOrEqualTo(MAX_REFUSED_LINE_TOKENS)
		assertThat(PromptTokenEstimate.of(grantedParent), name = "granted reroute line")
			.isLessThanOrEqualTo(MAX_GRANTED_LINE_TOKENS)
	}

	/**
	 * The granted line of a multi-route `set_route` (Issue #1639 acceptance): the longest route-table chain of Praha
	 * (the most routes a `set_route` plans, at most [CHAIN_ROUTES], each starting where the one before it ends, never
	 * on past an exit; the longest line among them), every route granted, through the real [ParentOutcomeTally].
	 */
	@Test
	fun `the granted line of the longest Praha route chain stays within the granted-line cap`() {
		buildPraha()
		val entries = table.routes.values.flatMap { (it as? RouteLookup.Found)?.routes.orEmpty() }
		val exits =
			table.throughRoutes.keys
				.flatMap { listOf(it.fromName, it.toName) }
				.toSet()
		val chains = mutableListOf<List<RouteTableEntry>>()

		fun extend(chain: List<RouteTableEntry>) {
			chains += chain
			val last = chain.last()
			if (chain.size == CHAIN_ROUTES || last.toName in exits) return
			val visited = chain.map { it.fromName }.toSet() + last.toName
			entries.filter { it.fromName == last.toName && it.toName !in visited }.forEach { extend(chain + it) }
		}
		entries.forEach { extend(listOf(it)) }
		val most = chains.maxOf { it.size }
		val lines = chains.filter { it.size == most }.map(::grantedChainLine)
		val longest = lines.maxBy { PromptTokenEstimate.of(it) }
		println("ToolResultSizeTripwireTest: longest chain ($most routes) line ${PromptTokenEstimate.of(longest)} ($longest)")

		// Praha's longest chain is 3 routes (2026-12-18); a chain of one route is no chain.
		assertThat(most, name = "routes of the longest chain").isGreaterThan(1)
		assertThat(PromptTokenEstimate.of(longest), name = "granted chain line").isLessThanOrEqualTo(MAX_GRANTED_LINE_TOKENS)
	}

	/** The line the model reads for [chain], every route granted: the call header, then [CommandOutcomeText.ofParent]. */
	private fun grantedChainLine(chain: List<RouteTableEntry>): String {
		val command = HighLevelCommand.SetRoute(TRAIN, chain.last().toName)
		val parent =
			RoutedDecision(command, CommandCorrelationMap.CommandAndTick(CommandId(1L), 0L, ActionAuthor.LLM, ""))
		val tally = ParentOutcomeTally()
		val report =
			chain
				.mapIndexed { index, entry ->
					val child =
						LowLevelCommand.SetRoute(
							train = TRAIN,
							fromName = entry.fromName,
							toName = entry.toName,
							routeKey = entry.routeKey,
							precondition = null,
							countsBlockTransition = false,
							author = ActionAuthor.LLM,
							parentSeq = 0L,
							afterSetRouteOf = chain.getOrNull(index - 1)?.routeKey
						)
					tally.gateOpen(parent, chain.size) { true }
					tally.note(
						parent,
						chain.size,
						CommandCommit(1L, 1L, 1L, 2L, child, CommitResult.RouteRequested(RouteRequestResult.Reserved(TRAIN, 1)))
					)
				}.last()
		val call = checkNotNull(CommandOutcomeText.callOf(command))
		return "$call: " +
			CommandOutcomeText.ofParent(
				AppliedOutcome.ParentOutcome(
					commandType = "set_route",
					trainId = TRAIN,
					applied = true,
					denial = null,
					stillChanged = checkNotNull(report).stillChanged,
					id = CommandId(1L),
					tickIndex = 1L,
					call = call,
					standsAt = report.standsAt
				)
			)
	}

	/**
	 * The lines of the typed denial as the LLM reads it (Issue #1630), on Praha's longest names: the three ends of a
	 * `cancel_route` (a refused release names the longest switch it cannot cut at), a `NO_ROUTE_EXISTS` refusal with
	 * the facing-signal hint between the longest signals, a stale row and an operator reject.
	 */
	@Test
	fun `the typed-denial lines of issue 1630 stay within their caps`() {
		buildPraha()
		val entries = table.routes.values.flatMap { (it as? RouteLookup.Found)?.routes.orEmpty() }
		val longestSwitch = entries.flatMap { it.switchSettings }.maxBy { it.switchName.length }.switchName
		val longestSignal = signals.maxBy { PromptTokenEstimate.of(it) }
		val longestName = names.maxBy { PromptTokenEstimate.of(it) }
		val cancelCall = checkNotNull(CommandOutcomeText.callOf(HighLevelCommand.CancelRoute("R9999")))
		val setCall = checkNotNull(CommandOutcomeText.callOf(HighLevelCommand.SetRoute(TRAIN, longestName, longestAlias)))
		val refusedRelease =
			Denial.Plain(
				DenialCode.RELEASE_REFUSED,
				"Route release of '$TRAIN' refused (at $longestSwitch)",
				conflictAt = ConflictElement(ConflictKind.SWITCH, longestSwitch)
			)
		val noRoute =
			RouteRequestResult
				.NoRouteExists(
					longestSignal,
					longestName,
					Denial.Plain(
						DenialCode.NO_ROUTE_EXISTS,
						"No path exists: $longestSignal → $longestName",
						alternatives = signals.sortedByDescending { PromptTokenEstimate.of(it) }.take(4)
					)
				).denial

		fun release(
			end: AppliedOutcome.ReleaseEnd,
			denial: Denial?
		) = "$cancelCall: " +
			CommandOutcomeText.of(
				AppliedOutcome.CommandOutcome(
					cancelCall,
					denial == null,
					denial,
					id = CommandId(1L),
					tickIndex = 1L,
					releaseEnd = end
				)
			)
		val refusedLines =
			listOf(
				release(AppliedOutcome.ReleaseEnd.REFUSED, refusedRelease),
				"$setCall: ${CommandOutcomeText.of(commandOutcome(setCall, noRoute))}",
				"$setCall: ${CommandOutcomeText.of(commandOutcome(setCall, LowLevelDrain.staleDenial(DRAIN_N - 9L, DRAIN_D)))}"
			)
		val grantedLines =
			listOf(
				release(AppliedOutcome.ReleaseEnd.RELEASED, null),
				release(AppliedOutcome.ReleaseEnd.DEFERRED, null),
				CommandOutcomeText.lineOf(AppliedOutcome.OperatorRejected(setCall, CommandId(2L), 1L))
			)
		val bodies = listOf(refusedLines[0].substringAfter(": "), CommandOutcomeText.refusal(noRoute))
		println(
			"ToolResultSizeTripwireTest (#1630): ${(refusedLines + grantedLines).map { PromptTokenEstimate.of(it) to it }}"
		)

		assertThat(refusedLines[0]).contains("refused (nothing changed)")
		assertThat(refusedLines[1]).contains("no switch-legal route")
		assertThat(refusedLines[1]).contains("facing signal")
		bodies.forEach {
			assertThat(PromptTokenEstimate.of(it), name = "refusal body $it").isLessThanOrEqualTo(MAX_REFUSAL_TOKENS)
		}
		refusedLines.forEach {
			assertThat(PromptTokenEstimate.of(it), name = "refused line $it").isLessThanOrEqualTo(MAX_REFUSED_LINE_TOKENS)
		}
		grantedLines.forEach {
			assertThat(PromptTokenEstimate.of(it), name = "line $it").isLessThanOrEqualTo(MAX_GRANTED_LINE_TOKENS)
		}
	}

	/**
	 * The outcome lines of an emergency `cancel_route` at its drain (Issue #1728; ADR part 2 §2.6), on Praha's longest
	 * names: the four ends of rows E2 and E3 (the entered route names the longest signal) and the kernel's refusals of
	 * rows E1 and E4, each through the real [emergencyOutcomeOf], within the granted or refused line cap.
	 */
	@Test
	fun `the emergency cancel outcome lines stay within their caps`() {
		buildPraha()
		val longestSignal = signals.maxBy { PromptTokenEstimate.of(it) }
		val call = checkNotNull(CommandOutcomeText.callOf(HighLevelCommand.CancelRoute(LONG_ROUTE, emergency = true)))
		val refusedHalf = Denial.Plain(DenialCode.RELEASE_REFUSED, "refused")

		fun line(result: CommitResult) =
			"$call: " + CommandOutcomeText.of(emergencyOutcomeOf(call, result, CommandId(1L), 1L))

		fun refused(detail: String) = CommitResult.Refused(Denial.Plain(DenialCode.DROPPED_INVALID, detail))

		val grantedLines =
			listOf(
				line(CommitResult.RouteReleased(RouteRelease(true, emptyList()))),
				line(CommitResult.RouteReleased(RouteRelease(true, listOf("k1")))),
				line(CommitResult.RouteReleased(RouteRelease(false, emptyList(), refused = refusedHalf))),
				line(CommitResult.EmergencyStopped(longestSignal, refusedHalf))
			)
		val refusedLines =
			listOf(
				line(refused("Route $LONG_ROUTE is not live; nothing changed")),
				line(refused("No signal left ahead of train $TRAIN; nothing changed"))
			)
		val measured = (grantedLines + refusedLines).map { PromptTokenEstimate.of(it) to it }
		println("ToolResultSizeTripwireTest (#1728): $measured")

		assertThat(grantedLines.last()).contains(CommandOutcomeText.echo(longestSignal))
		assertThat(refusedLines.first()).contains("REFUSED (DROPPED_INVALID, NEVER)")
		grantedLines.forEach {
			assertThat(PromptTokenEstimate.of(it), name = "line $it").isLessThanOrEqualTo(MAX_GRANTED_LINE_TOKENS)
		}
		refusedLines.forEach {
			assertThat(PromptTokenEstimate.of(it), name = "refused line $it").isLessThanOrEqualTo(MAX_REFUSED_LINE_TOKENS)
		}
	}

	/**
	 * The V2 `approve_train` refusals (Issue #1723), through the real tool on worst-case train names (a long queue of
	 * six-token ids, the id of an active train): the typed line stays within the refusal cap, so the tool no longer
	 * answers a refusal with the V1 prose of 76 tokens (the one interface defect of the Order 8 R47 run).
	 */
	@Test
	fun `the approve_train refusals stay within the refusal cap`() {
		val queued = (9_970..9_979).map { "Train #$it" }
		val observations = queued.map { QueuedTrainObservation(it, "B", "A") }
		val sensor =
			mockk<DispatchLoopSensorPort> {
				every { getQueuedTrains() } returns observations
			}
		val perception =
			mockk<NetworkPerceptionPort> {
				every { snapshot() } returns
					SimulationSnapshot.EMPTY.copy(trainPositions = listOf(TrainPositionReading(TRAIN, 0.0, 0.0, 0.0, null)))
			}
		val tool = ApproveTrainTool(SinkHolder(), sensor, perception, typedRefusals = true)
		val lines =
			listOf(TRAIN, "Train #9980").map { id ->
				(runBlocking { tool.execute(mapOf("trainId" to id)) } as ToolResult.Error).message
			}
		println("ToolResultSizeTripwireTest (approve_train): ${lines.map { PromptTokenEstimate.of(it) to it }}")

		lines.forEach {
			assertThat(it).startsWith("REFUSED (")
			assertThat(PromptTokenEstimate.of(it), name = "approve_train refusal $it").isLessThanOrEqualTo(MAX_REFUSAL_TOKENS)
		}
	}

	/** The `NOT CARRIED` denials of the real [LowLevelDrain]: a refused cancellation and none before the set half. */
	private fun notCarriedDenials(): List<Denial> {
		val replacement =
			LowLevelCommand.SetRoute(
				train = TRAIN,
				fromName = "S",
				toName = "T",
				routeKey = longestKey,
				precondition = null,
				countsBlockTransition = false,
				afterReleaseOf = ROUTE,
				author = ActionAuthor.LLM,
				parentSeq = 1L
			)
		val refusedRelease =
			CommitResult.RouteReleased(
				RouteRelease(false, emptyList(), refused = Denial.Plain(DenialCode.RELEASE_REFUSED, "refused"))
			)
		return listOf(listOf(LowLevelCommand.ReleaseRoute(ROUTE, ActionAuthor.LLM, 0L), replacement), listOf(replacement))
			.map { commands ->
				val queue = LowLevelCommandQueue()
				queue.post(LowLevelBatch(1L, DRAIN_N, DRAIN_N, commands))
				val commits = LowLevelDrain(queue, { _, _, _ -> refusedRelease }).drainAt(DRAIN_N)
				(commits.last().result as CommitResult.NotCarried).denial
			}
	}

	private fun commandOutcome(
		call: String,
		denial: Denial
	) = AppliedOutcome.CommandOutcome(call, applied = false, denial = denial, id = CommandId(1L), tickIndex = 1L)

	private fun parentOutcome(
		call: String,
		denial: Denial?,
		stillChanged: List<String>
	) = AppliedOutcome.ParentOutcome(
		commandType = "Reroute",
		trainId = TRAIN,
		applied = denial == null,
		denial = denial,
		stillChanged = stillChanged,
		id = CommandId(1L),
		tickIndex = 1L,
		call = call
	)

	private companion object {
		/** A realistic late snapshot and drain tick of a long Praha run: five digits each. */
		const val DRAIN_N = 99_998L
		const val DRAIN_D = 99_999L

		/** The most routes a multi-route `set_route` plans (`MAX_CHAIN_ROUTES` of the translator, Issue #1639). */
		const val CHAIN_ROUTES = 4

		const val TRAIN = "Train #9999"
		const val ROUTE = "R9999"

		/** The longest route id of a long Praha run (Issue #1728). */
		const val LONG_ROUTE = "R99999"
		const val EXITED_ROUTE = "R9998"
		const val ENTERED_ROUTE = "R9997"
		const val OTHER_TRAIN = "Train #9994"

		/** ADR part 2 §2.3: a success is at most 25 tokens. */
		const val SUCCESS_TOKENS = 25

		/** ADR part 2 §2.3 (amendment of 2026-12-14): a refusal body is at most 35 tokens; never raised. */
		const val MAX_REFUSAL_TOKENS = 35

		/** ADR part 2 §2.3: the echoed call header is at most 30 tokens (an argument over 24 characters is cut). */
		const val MAX_CALL_HEADER_TOKENS = 30

		/** ADR part 2 §2.3: a granted outcome line, call header included, is at most 55 tokens. */
		const val MAX_GRANTED_LINE_TOKENS = 55

		/** ADR part 2 §2.3: a refused outcome line, call header included, is at most 65 tokens. */
		const val MAX_REFUSED_LINE_TOKENS = 65
	}
}
