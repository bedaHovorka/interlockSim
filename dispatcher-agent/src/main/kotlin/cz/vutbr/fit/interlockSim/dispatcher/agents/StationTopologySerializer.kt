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

import cz.vutbr.fit.interlockSim.context.SimulationEnvironment
import cz.vutbr.fit.interlockSim.lang.vocab.BlockId
import cz.vutbr.fit.interlockSim.lang.vocab.SignalId
import cz.vutbr.fit.interlockSim.lang.vocab.SwitchId
import cz.vutbr.fit.interlockSim.objects.cells.DynamicInOut
import cz.vutbr.fit.interlockSim.objects.cells.DynamicRailSemaphore
import cz.vutbr.fit.interlockSim.objects.cells.DynamicRailSwitch
import cz.vutbr.fit.interlockSim.objects.tracks.DynamicTrackBlock
import cz.vutbr.fit.interlockSim.objects.tracks.TrackBlock
import cz.vutbr.fit.interlockSim.sim.Station
import cz.vutbr.fit.interlockSim.util.BlockIdentity
import cz.vutbr.fit.interlockSim.util.cellsOfType
import io.github.oshai.kotlinlogging.KotlinLogging

private val logger = KotlinLogging.logger {}

/**
 * Static description of one switch (výhybka, turnout) in the controlled area.
 *
 * @property id   Compact switch identifier, e.g. `V7`.
 * @property type Switch [cz.vutbr.fit.interlockSim.objects.cells.RailSwitch.Type] name, e.g.
 *   `SIMPLE_LEFT_TRUE`.
 */
data class SwitchDescriptor(
	val id: SwitchId,
	val type: String
)

/**
 * A topologically valid route between two entry/exit points, referenced purely by ID.
 *
 * @property from   Origin InOut name (entry/exit point).
 * @property to     Destination InOut name.
 * @property blocks Ordered, de-duplicated block sections the route traverses ([BlockId]s).
 */
data class RouteDescriptor(
	val from: String,
	val to: String,
	val blocks: List<BlockId>
)

/**
 * One hop of an [EntryJourney]: a `request_route` from [from] to [to].
 */
data class JourneyHop(
	val from: String,
	val to: String
)

/**
 * One real journey through the station, taken from its structure (Issue #1301): a train enters at
 * [entry], its [homeSignal] reserves to [nextSignal], and [nextSignal] reserves on to [destination],
 * the train's own exit.
 *
 * Every hop target is a candidate the interlocking offers from that hop's origin
 * ([cz.vutbr.fit.interlockSim.context.navigation.ReservationTargetQuery.findReservationTargetCandidates],
 * the same source a cycle message's NEXT SECTION line is built from), so the example never teaches a
 * target that faces against the train or needs an illegal switch position. The second hop starts at
 * [nextSignal] by construction — the type has no separate field for it.
 *
 * @property entry The InOut the train entered at. Named as the entry only, never as a route origin:
 *   entry is by train approval.
 * @property homeSignal The entry block's home signal, the origin of the first hop.
 * @property nextSignal The first signal the home signal reserves to, or `null` on a one-signal
 *   station whose home signal reserves straight to the exit.
 * @property destination The exit InOut [nextSignal] (or, without it, [homeSignal]) reserves to, or
 *   `null` when [nextSignal] offers no exit; then only the first hop is rendered.
 */
data class EntryJourney(
	val entry: String,
	val homeSignal: SignalId,
	val nextSignal: SignalId?,
	val destination: String?
) {
	init {
		require(nextSignal != null || destination != null) {
			"An entry journey needs a next signal or a destination after home signal ${homeSignal.name}"
		}
	}

	/** The `request_route` hops of this journey, in journey order; the second starts where the first ends. */
	val hops: List<JourneyHop>
		get() =
			when {
				nextSignal == null -> listOf(JourneyHop(homeSignal.name, requireNotNull(destination)))
				destination == null -> listOf(JourneyHop(homeSignal.name, nextSignal.name))
				else -> listOf(JourneyHop(homeSignal.name, nextSignal.name), JourneyHop(nextSignal.name, destination))
			}
}

/**
 * Where the worked `request_route` examples of the STATION TOPOLOGY block come from (Issue #1301).
 *
 * The serializer never sees [PromptVariant]; [KoogAgentFactory.workedExampleSourceOf] maps a variant
 * to its source, so the topology block stays variant-independent except for this one parameter.
 */
enum class WorkedExampleSource(
	/**
	 * Whether the source renders [StationTopology.entryJourney], which the wiring must prepare before
	 * the run ([PreparedEntryJourney]) and the factory must then read.
	 */
	val needsEntryJourney: Boolean
) {
	/** The examples every variant rendered before Issue #1301: the first names of each list, byte for byte. */
	ALPHABETICAL(needsEntryJourney = false),

	/** One real journey of the station ([StationTopology.entryJourney]); never an alphabetical guess. */
	STRUCTURAL(needsEntryJourney = true)
}

/**
 * Immutable, static snapshot of a controlled area's topology.
 *
 * Carries only the *static* structure — entry/exit points, signals, switches, block sections,
 * and topologically valid routes — using compact identifiers ([SignalId], [SwitchId],
 * [BlockId]). It intentionally omits all *dynamic* state (occupancy, reservations, pending
 * requests, signal aspects): those are reported per turn by the perception tools, which reference
 * elements by the same IDs used here.
 *
 * @property entryJourney The station's structural worked example (Issue #1301), or `null` when no
 *   InOut qualifies or the structure could not be derived; read only by
 *   [WorkedExampleSource.STRUCTURAL].
 * @see StationTopologySerializer
 */
data class StationTopology(
	val inOuts: List<String>,
	val signals: List<SignalId>,
	val switches: List<SwitchDescriptor>,
	val blocks: List<BlockId>,
	val routes: List<RouteDescriptor>,
	val entryJourney: EntryJourney? = null
)

/**
 * Serializes a controlled area's **static** topology into the smallest sufficient form for the
 * DISPATCHER agent's system prompt.
 *
 * ## Purpose
 *
 * The station's static structure (blocks, switches, signals, valid routes) never changes during a
 * simulation run, so it is loaded into the LLM context **once, at agent construction**, rather than
 * re-transmitted every turn. Per-turn tool calls (`blockOccupancy`, `pendingRequests`,
 * `switchState`, …) then report only *dynamic* state and reference topology purely by ID.
 *
 * All identifiers use the compact vocabulary ([SignalId], [SwitchId], [BlockId]). Block IDs are
 * derived with [BlockIdentity.stableBlockId], the same helper the perception port uses, so the IDs
 * in the once-loaded topology match the IDs the agent receives from per-turn dynamic queries.
 *
 * ## Scope
 *
 * One dispatcher per (small) controlled area — for the near-term `vyhybna.xml` / `praha.xml`
 * scenarios, exactly one dispatcher instance. No multi-dispatcher / inter-station hand-off is in
 * scope.
 *
 * @see StationTopology
 */
object StationTopologySerializer {
	/**
	 * Upper bound on routes emitted per ordered InOut pair, to keep the prompt compact for larger
	 * networks. Small stations (e.g. `vyhybna.xml`) stay well under this cap.
	 */
	private const val MAX_ROUTES_PER_PAIR = 16

	/**
	 * The "Routes" section, bounded by the part budget [PromptPart.ROUTES] of the run's [PromptBudget] (Issues #1155,
	 * #1633): about 3,000 tokens on V1, measured by the profile's calibrated count ([PromptBudget.tokensOf]). It is an
	 * approximate budget, not an exact bound: the closing "more routes not shown" note is appended only after the
	 * budget check, so its own tokens are not counted (they count under [PromptPart.STATION_TOPOLOGY]).
	 *
	 * The route list is path context only — every route request the model makes is copied from a
	 * NEXT SECTION line of the cycle message — yet it is the one section that grows with the station:
	 * unbounded, Praha hlavní nádraží's 216 routes cost about 28,700 Qwen2.5 tokens, almost twice the
	 * whole 16,384-token context window ([cz.vutbr.fit.interlockSim.dispatcher.executor.OllamaExecutorConfig.contextWindowTokens]),
	 * and Ollama trims an over-long prompt silently instead of rejecting it. vyhybna (4 routes) and
	 * Červený Újezd (32 routes) stay far below this budget and render every route, unchanged.
	 *
	 * @property lines The route lines shown, each starting with a line break.
	 * @property closing The closing note when routes were left out, else empty.
	 */
	data class RouteSection(
		val lines: String,
		val closing: String
	)

	/**
	 * Stand-in for the train-name argument in the worked examples.
	 *
	 * Deliberately shaped so it cannot be mistaken for, or copied as, a real train id: it is
	 * unquoted and angle-bracketed, unlike every genuine name in this prompt, which is quoted.
	 * See [appendWorkedExample] for why a concrete placeholder name here deadlocked a whole run.
	 */
	private const val TRAIN_NAME_PLACEHOLDER = "<exact train id from this cycle's message>"

	/** Shared `request_route` argument fragments emitted by every worked example (Issue #936 / Sonar S1192). */
	private const val FROM_ENDPOINT_ARG = ", fromEndpointName=\""
	private const val TO_ENDPOINT_ARG = "\", toEndpointName=\""

	/**
	 * Extracts the static [StationTopology] from a live simulation environment.
	 *
	 * Reads only static structure (grid cells and graph edges) and the purely topological route
	 * finder, so it is safe to call at agent-construction time. It makes no routing call and leaves
	 * [StationTopology.entryJourney] empty.
	 */
	fun describe(env: SimulationEnvironment): StationTopology {
		val grid = env.getRailWayNetGrid()

		// Only InOuts with a usable name are listed and used as route endpoints, so a route never
		// references an entry/exit point the prompt omitted.
		val namedInOuts: List<DynamicInOut> = env.getInOuts().toList().filter { it.name.isNotBlank() }
		val inOutNames = namedInOuts.map { it.name }.distinct().sorted()

		val signals =
			grid
				.cellsOfType<DynamicRailSemaphore>()
				.map { it.name }
				.filter { it.isNotBlank() }
				.distinct()
				.sorted()
				.map { SignalId(it) }

		val switches =
			grid
				.cellsOfType<DynamicRailSwitch>()
				.filter { it.name.isNotBlank() }
				.map { SwitchDescriptor(SwitchId(it.name), it.type.name) }
				.distinctBy { it.id.name }
				.sortedBy { it.id.name }

		val blocks =
			env
				.getGraph()
				.values()
				.filterIsInstance<DynamicTrackBlock>()
				.map { BlockId(BlockIdentity.stableBlockId(it)) }
				.distinctBy { it.name }
				.sortedBy { it.name }

		return StationTopology(
			inOuts = inOutNames,
			signals = signals,
			switches = switches,
			blocks = blocks,
			routes = describeRoutes(env, namedInOuts)
		)
	}

	/**
	 * Derives the [Station], or `null` with one WARN line when the network cannot be derived — the
	 * structural example is optional, the rest of the topology is not.
	 */
	internal fun stationOrNull(env: SimulationEnvironment): Station? =
		runCatching { Station.from(env) }
			.onFailure {
				logger.warn(
					it
				) { "StationTopologySerializer: no station derivation; no structural worked example" }
			}.getOrNull()

	/**
	 * Renders the topology into a compact, ID-only text block suitable for a system prompt.
	 *
	 * ## Anti-hallucination formatting
	 *
	 * A live `shuntingLoopAI` run showed the LLM hallucinating endpoint names by confusing them
	 * with visually similar Block IDs (e.g. `"kA"` vs InOut `"A"`) — a real trap in networks like
	 * `vyhybna.xml` where Block IDs are literally `"k" + <InOut name>`. Three changes address this
	 * directly, rather than relying solely on the general instruction in the system prompt:
	 * 1. The anti-hallucination warning is repeated here, at the point of use, naming the specific
	 *    confusable pattern instead of only appearing once, upstream, in the system prompt. The pair
	 *    it names is this network's own ([confusableBlockExample]); until Issue #1155 it was
	 *    vyhybna's `"kA"` vs `"A"` on every station.
	 * 2. Each name in the InOuts/Signals/Blocks lists is quoted ([joinQuoted]) so the model has an
	 *    unambiguous boundary for "copy this exact string," instead of relying on comma-splitting.
	 * 3. A worked example using this network's own (and specifically confusable, if any) names is
	 *    appended, giving the model something to pattern-match against instead of only an abstract
	 *    rule.
	 *
	 * ## Endpoint vocabulary must match [cz.vutbr.fit.interlockSim.dispatcher.agents.KoogAgentFactory]'s
	 * ## `validEndpointNames`
	 *
	 * The first cut of the formatting above labelled *only* the InOuts as valid `request_route`
	 * names. That was wrong and actively harmful: `KoogAgentFactory` builds the accepted set as
	 * **InOuts ∪ Signals**, the system prompt and both `request_route` parameter descriptions say
	 * "InOuts or Signals", and `PathReservationService` accepts any [DynamicPathSeparator] — so
	 * semaphores are first-class endpoints. Advertising two of eight legal names left the model
	 * only whole-loop end-to-end routes, instead of the section-by-section semaphore hops
	 * `RuleBasedEmissionStrategy` emitted (removed by Issue #1620), which massively over-reserved blocks and produced a
	 * `ReservationConflict` flood with no train getting through. The two lists are therefore now
	 * rendered under one shared "valid request_route endpoint names" heading, still labelled by
	 * kind, and the worked example shows a signal-to-signal hop alongside the end-to-end route.
	 */
	fun toPromptText(
		topology: StationTopology,
		examples: WorkedExampleSource = WorkedExampleSource.ALPHABETICAL,
		promptBudget: PromptBudget = PromptBudget(ToolSurface.V1)
	): String {
		val sb = StringBuilder()
		sb.append("=== STATION TOPOLOGY (static) ===\n")
		sb.append("Copy names character-for-character from the lists below. A Block ID that looks ")
		val confusable =
			confusableBlockExample(
				inOuts = topology.inOuts,
				blocks = topology.blocks.map { it.name },
				endpointNames = (topology.inOuts + topology.signals.map { it.name }).toSet()
			)
		sb.append("similar to an InOut name")
		if (confusable?.inOut != null) {
			sb
				.append(" (e.g. \"")
				.append(confusable.block)
				.append("\" vs InOut \"")
				.append(confusable.inOut)
				.append("\")")
		}
		sb.append(" is still NOT a valid request_route argument.\n")
		sb.append("Valid request_route endpoint names — BOTH lists below are accepted:\n")
		sb.append("  InOuts (entry/exit): ").append(joinQuoted(topology.inOuts)).append('\n')
		sb.append("  Signals (section boundaries): ").append(joinQuoted(topology.signals.map { it.name })).append('\n')
		sb
			.append("Switches: ")
			.append(joinOrNone(topology.switches.map { "${it.id.name}[${it.type}]" }))
			.append('\n')
		sb
			.append("Blocks (path context only — never valid as a request_route endpoint): ")
			.append(joinQuoted(topology.blocks.map { it.name }))
			.append('\n')
		// Note the per-pair cap so the agent cannot mistake a capped list for an exhaustive one.
		sb.append(
			"Routes (path context only; block IDs shown are NOT valid request_route arguments; " +
				"at most $MAX_ROUTES_PER_PAIR shown per ordered InOut pair; more may exist):"
		)
		if (topology.routes.isEmpty()) {
			sb.append(" none")
		} else {
			routeSection(topology.routes, promptBudget).let { sb.append(it.lines).append(it.closing) }
		}
		sb.append(workedExamplesText(topology, examples))
		return sb.toString()
	}

	/**
	 * The worked examples [toPromptText] ends with (Issue #1637): a prompt part of its own, so the part budget can
	 * measure it apart from the topology lists before it. Empty when the topology has fewer than two InOuts.
	 */
	internal fun workedExamplesText(
		topology: StationTopology,
		examples: WorkedExampleSource = WorkedExampleSource.ALPHABETICAL
	): String {
		val sb = StringBuilder()
		when (examples) {
			WorkedExampleSource.ALPHABETICAL -> appendWorkedExample(sb, topology)
			WorkedExampleSource.STRUCTURAL -> appendStructuralWorkedExample(sb, topology)
		}
		return sb.toString()
	}

	/**
	 * Appends worked `request_route` examples using this network's own endpoint names — and, when
	 * available, a real Block ID to contrast against — so the model has a concrete pattern to
	 * match instead of only the abstract anti-hallucination rule. No-op when the topology doesn't
	 * have at least two InOuts to build an example from (e.g. an empty test topology).
	 *
	 * ## The train-name slot must never contain a copyable name
	 *
	 * The first cut of this example wrote a literal placeholder train name (`"T1"`) into the
	 * `trainName` argument. Because this text lives in the *system* prompt it is present on every
	 * cycle, and the model duly copied it: `request_route(trainName="T1", …)` reached
	 * `reservePath("T1", …)` — `RequestRouteTool` validated only the endpoints, and `ActionValidator`
	 * (which owns `UNKNOWN_TRAIN`) is not on the live wiring path — reserving real blocks for a
	 * train that does not exist. Nothing could release them: no `Train` is named `"T1"`, so the
	 * tail-clearing release never fires; `ShuntingLoop` has no orphan-reservation sweeper; and
	 * `CancelRouteTool` rejects the id precisely because no such train is active. One copied
	 * placeholder therefore deadlocked an entire run.
	 *
	 * Train names are dynamic and unknowable here — this text is rendered once at agent
	 * construction — so the slot is now an explicit, syntactically non-copyable placeholder that
	 * points at the per-cycle message ([cz.vutbr.fit.interlockSim.dispatcher.agents.KoogDispatchAgentImpl]
	 * renders both the queued and the active train lists there). Do not reintroduce a concrete
	 * name here, however illustrative.
	 */
	private fun appendWorkedExample(
		sb: StringBuilder,
		topology: StationTopology
	) {
		if (topology.inOuts.size < 2) return
		val exampleFrom = topology.inOuts[0]
		val exampleTo = topology.inOuts[1]
		val entryTarget = topology.signals.firstOrNull()?.name
		if (entryTarget == null) {
			appendFullSpanExample(sb, exampleFrom, exampleTo)
		} else {
			appendEntryRouteExample(sb, exampleFrom, exampleTo, exampleFrom, entryTarget)
		}
		appendSectionHopExample(sb, topology)
		appendWrongBlockWarning(sb, topology)
	}

	/**
	 * The [WorkedExampleSource.STRUCTURAL] worked examples (Issue #1301): the same sentences as
	 * [appendWorkedExample], with the names of one real journey ([StationTopology.entryJourney]) —
	 * the entry route from the home signal, then its continuation to the train's own destination.
	 *
	 * Rare shapes: a network without Signals keeps the whole-network example; a signalled network
	 * without a journey renders only the rule sentence, never a guessed name. Like
	 * [appendWorkedExample], nothing is rendered with fewer than two InOuts.
	 */
	private fun appendStructuralWorkedExample(
		sb: StringBuilder,
		topology: StationTopology
	) {
		if (topology.inOuts.size < 2) return
		val journey = topology.entryJourney
		when {
			topology.signals.isEmpty() -> appendFullSpanExample(sb, topology.inOuts[0], topology.inOuts[1])
			journey == null -> appendRuleOnly(sb)
			else -> appendJourneyExample(sb, journey)
		}
		appendWrongBlockWarning(sb, topology)
	}

	private fun appendJourneyExample(
		sb: StringBuilder,
		journey: EntryJourney
	) {
		val firstHop = journey.hops.first()
		appendEntryRouteExample(sb, journey.entry, journey.destination, firstHop.from, firstHop.to)
		val continuation = journey.hops.getOrNull(1) ?: return
		sb
			.append(" EXAMPLE (next section — the same train continues; one section holds fewer blocks): ")
			.append("request_route(trainName=")
			.append(TRAIN_NAME_PLACEHOLDER)
			.append(FROM_ENDPOINT_ARG)
			.append(continuation.from)
			.append(TO_ENDPOINT_ARG)
			.append(continuation.to)
			.append("\"), where \"")
			.append(continuation.to)
			.append("\" is that train's own destination.")
	}

	/** The structural fallback when no InOut qualifies: the rule, with no example names at all. */
	private fun appendRuleOnly(sb: StringBuilder) {
		sb
			.append("\n\nRULE. Never invent a train name: use an id copied from the \"Queued\" or \"Active\" ")
			.append("train list in this cycle's message. A route reserves ONE section at a time, never the whole ")
			.append("station: request each train's next section from its NEXT SECTION line. A route whose two ")
			.append("endpoints are BOTH entry/exit points is refused.")
	}

	/**
	 * The closing warning of every worked example: a real Block ID is not an endpoint.
	 */
	private fun appendWrongBlockWarning(
		sb: StringBuilder,
		topology: StationTopology
	) {
		// Never a name that is also a valid endpoint: on Červený Újezd a block next to an unnamed
		// switch takes its signal's name, and calling that a Block ID contradicted the Signals list.
		val endpointNames = topology.inOuts.toSet() + topology.signals.map { it.name }
		val exampleWrongBlock = topology.blocks.firstOrNull { it.name !in endpointNames }
		if (exampleWrongBlock != null) {
			sb
				.append(" Do NOT pass \"")
				.append(exampleWrongBlock.name)
				.append("\" as an endpoint — it is a Block ID, which names a piece of track, not a route endpoint.")
		}
	}

	/**
	 * The primary worked example: the **entry route**, from the train's entry InOut to the first
	 * Signal beyond it (Issue #936).
	 *
	 * The example used to route InOut→InOut, spanning the station in one reservation. That is the
	 * shape the model copied — measured at roughly two calls per run — and granting one froze the
	 * train's stored path so every later hop-wise request was refused as non-contiguous, costing
	 * 3-4 of 5 journeys per run. It is now rejected outright
	 * ([cz.vutbr.fit.interlockSim.dispatcher.RejectionCode.ROUTE_SPANS_ENTRY_TO_EXIT]), so teaching
	 * it here would only buy a guaranteed rejection every cycle.
	 *
	 * The destination is still named, because the model must know where the train is heading; what
	 * changed is that the example reserves the first section toward it rather than the whole way.
	 */
	private fun appendEntryRouteExample(
		sb: StringBuilder,
		entryName: String,
		destination: String?,
		originName: String,
		entryTarget: String
	) {
		sb
			.append("\n\nEXAMPLE (entry route). Never invent a train name: use an id copied from ")
			.append("the \"Queued\" or \"Active\" train list in this cycle's message, shown here as ")
			.append(TRAIN_NAME_PLACEHOLDER)
			.append(". A route reserves ONE section at a time, never the whole station: to start a ")
			.append("train that entered at \"")
			.append(entryName)
		if (destination != null) {
			sb.append("\" and is bound for \"").append(destination)
		}
		sb
			.append("\", call request_route(trainName=")
			.append(TRAIN_NAME_PLACEHOLDER)
			.append(FROM_ENDPOINT_ARG)
			.append(originName)
			.append(TO_ENDPOINT_ARG)
			.append(entryTarget)
			.append("\"), then keep reserving forward section by section as it advances. A route ")
			.append("whose two endpoints are BOTH entry/exit points is refused.")
	}

	/**
	 * Fallback worked example for a network with no Signals at all, where an InOut-to-InOut route is
	 * the only thing anyone could express and is therefore still legal (Issue #936 — the rejection
	 * rule is likewise inert on such a network). No production station looks like this; it exists so
	 * degenerate test fixtures still get a usable example.
	 */
	private fun appendFullSpanExample(
		sb: StringBuilder,
		exampleFrom: String,
		exampleTo: String
	) {
		sb
			.append("\n\nEXAMPLE (whole-network route — this network has no Signals to stop at). ")
			.append("Never invent a train name: use an id copied from the \"Queued\" or \"Active\" ")
			.append("train list in this cycle's message, shown here as ")
			.append(TRAIN_NAME_PLACEHOLDER)
			.append(". To route that train from \"")
			.append(exampleFrom)
			.append("\" to \"")
			.append(exampleTo)
			.append("\", call request_route(trainName=")
			.append(TRAIN_NAME_PLACEHOLDER)
			.append(FROM_ENDPOINT_ARG)
			.append(exampleFrom)
			.append(TO_ENDPOINT_ARG)
			.append(exampleTo)
			.append("\").")
	}

	/**
	 * Appends a second example routing between two *signals*, so the model sees that a route need
	 * not span the whole network from InOut to InOut. Reserving one section at a time is what the
	 * rule-based dispatcher does
	 * (`RuleBasedDispatcher`'s hop-level `ReservePath`) and it holds far fewer
	 * blocks per train, which is what keeps concurrent trains from conflicting. No-op when the
	 * network has fewer than two signals.
	 */
	private fun appendSectionHopExample(
		sb: StringBuilder,
		topology: StationTopology
	) {
		if (topology.signals.size < 2) return
		sb
			.append(" EXAMPLE (single section — the legal inter-signal shape, which holds fewer blocks): ")
			.append("request_route(trainName=")
			.append(TRAIN_NAME_PLACEHOLDER)
			.append(FROM_ENDPOINT_ARG)
			.append(topology.signals[0].name)
			.append(TO_ENDPOINT_ARG)
			.append(topology.signals[1].name)
			.append("\").")
	}

	/**
	 * Convenience: [describe] then [toPromptText].
	 */
	fun serialize(env: SimulationEnvironment): String = toPromptText(describe(env))

	private fun describeRoutes(
		env: SimulationEnvironment,
		inOuts: List<DynamicInOut>
	): List<RouteDescriptor> {
		val routeFinder = env.getRouteFinder()
		val result = mutableListOf<RouteDescriptor>()
		for (from in inOuts) {
			for (to in inOuts) {
				// Structural equality (DynamicInOut.equals compares staticRef) so a self-pair is
				// skipped even when the wrapping layer returns distinct wrappers around the same
				// static InOut.
				if (from == to) continue
				val routes =
					runCatching {
						routeFinder.findRoutes(from.staticRef, to.staticRef, env, maxRoutes = MAX_ROUTES_PER_PAIR)
					}.getOrDefault(emptyList())
				for (route in routes) {
					result.add(
						RouteDescriptor(
							from = from.name,
							to = to.name,
							blocks = routeBlockIds(route.segments.map { it.getTrackBlock() })
						)
					)
				}
			}
		}
		return result
	}

	/**
	 * Maps an ordered list of blocks to their [BlockId]s, collapsing consecutive duplicates (a
	 * block spans several track sections, which would otherwise repeat the same id).
	 */
	private fun routeBlockIds(blocks: List<TrackBlock>): List<BlockId> {
		val ids = mutableListOf<BlockId>()
		for (block in blocks) {
			val id = BlockId(blockLabel(block))
			if (ids.lastOrNull() != id) ids.add(id)
		}
		return ids
	}

	private fun blockLabel(block: TrackBlock): String =
		when (block) {
			is DynamicTrackBlock -> BlockIdentity.stableBlockId(block)
			else -> block.name?.takeIf { it.isNotBlank() } ?: "unknown"
		}

	/**
	 * A Block ID to warn about, paired with the InOut name it is easiest to confuse with (Issue #1155).
	 *
	 * @property block A name from the Blocks list that is not itself a valid endpoint name.
	 * @property inOut The InOut name [block] resembles, or `null` when no block resembles one.
	 */
	internal data class ConfusableBlock(
		val block: String,
		val inOut: String?
	)

	/**
	 * Picks the Block ID the anti-hallucination warnings name, from this network's own lists — the
	 * warnings used to carry vyhybna's literal `"kA"` (Issue #1155).
	 *
	 * A block whose name ends with an InOut name is the confusable pattern: `Station` names every
	 * entry/exit block `k` + InOut name (`kA` for InOut `A`, `kN-Bypass` for `N-Bypass`). The pair with
	 * the fewest extra characters wins, ties broken by InOut name and then block name, so vyhybna still
	 * renders `"kA"` vs InOut `"A"`. A block that is also a valid endpoint name (on Červený Újezd a
	 * block next to an unnamed switch takes its signal's name) is never offered as the wrong example.
	 * Without any resembling block the first remaining block is returned with no InOut; without any
	 * block at all the result is `null`.
	 */
	internal fun confusableBlockExample(
		inOuts: Collection<String>,
		blocks: Collection<String>,
		endpointNames: Set<String>
	): ConfusableBlock? {
		val candidates = blocks.filter { it !in endpointNames }.distinct().sorted()
		val pair =
			inOuts
				.distinct()
				.sorted()
				.flatMap { inOut ->
					candidates
						.filter { it != inOut && it.endsWith(inOut) }
						.map { ConfusableBlock(it, inOut) }
				}.minByOrNull { it.block.length - requireNotNull(it.inOut).length }
		return pair ?: candidates.firstOrNull()?.let { ConfusableBlock(it, null) }
	}

	/**
	 * The route lines, bounded by the [PromptPart.ROUTES] budget of [promptBudget] (Issues #1155, #1633).
	 *
	 * When every route fits, the lines come in their original order, byte for byte as before
	 * the budget existed. Otherwise every ordered InOut pair gets its first route before any pair gets
	 * its second (a stable sort on the route's index within its pair), lines are kept while they
	 * fit, and one closing line states how many routes were left out and where the requests come from.
	 *
	 * That makes the budget approximate rather than exact: the closing line is appended after the
	 * budget check, so its own tokens (roughly 30) are not counted in [PromptPart.ROUTES].
	 */
	internal fun routeSection(
		routes: List<RouteDescriptor>,
		promptBudget: PromptBudget
	): RouteSection {
		val limit = promptBudget.budgetOf(PromptPart.ROUTES)
		val lines = routes.map { routeLine(it) }
		if (promptBudget.tokensOf(lines.joinToString("")) <= limit) return RouteSection(lines.joinToString(""), "")
		val rankInPair = mutableMapOf<Pair<String, String>, Int>()
		val ranked =
			routes
				.map { route ->
					val key = route.from to route.to
					val rank = rankInPair.getOrDefault(key, 0)
					rankInPair[key] = rank + 1
					rank to routeLine(route)
				}.sortedBy { it.first }
				.map { it.second }
		val shown = StringBuilder()
		var spent = 0
		var count = 0
		for (line in ranked) {
			val cost = promptBudget.tokensOf(line)
			if (spent + cost > limit) break
			shown.append(line)
			spent += cost
			count++
		}
		val closing =
			"\n  (" + (routes.size - count) + " more routes not shown, to keep this prompt within its token budget. " +
				"Every route request a train needs is named on its NEXT SECTION line in the cycle message.)"
		return RouteSection(shown.toString(), closing)
	}

	private fun routeLine(route: RouteDescriptor): String =
		"\n  " + route.from + "->" + route.to + ": " + joinOrNone(route.blocks.map { it.name })

	private fun joinOrNone(items: List<String>): String = if (items.isEmpty()) "none" else items.joinToString(", ")

	/**
	 * Like [joinOrNone] but quotes each name so the model has an unambiguous "copy exactly this"
	 * boundary instead of relying on comma-splitting prose.
	 */
	private fun joinQuoted(items: List<String>): String =
		if (items.isEmpty()) "none" else items.joinToString(", ") { "\"$it\"" }
}
