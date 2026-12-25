/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator - Test Suite
 *
 * Bedrich Hovorka
 */
package cz.vutbr.fit.interlockSim.dispatcher.trial

import cz.vutbr.fit.interlockSim.BuiltinNetworks
import cz.vutbr.fit.interlockSim.ExampleNames
import cz.vutbr.fit.interlockSim.context.DefaultSimulationContext
import cz.vutbr.fit.interlockSim.context.EditingContext
import cz.vutbr.fit.interlockSim.sim.DefaultSimulationProcessFactory
import cz.vutbr.fit.interlockSim.sim.ShuntingLoop
import cz.vutbr.fit.interlockSim.testutil.TestFixtures
import cz.vutbr.fit.interlockSim.util.Util
import cz.vutbr.fit.interlockSim.xml.XMLContextFactory

/**
 * The network and traffic a [V2TrialRun] runs (Issues #1630 and #1631): the example a corpus is drawn from, its
 * context and its `ShuntingLoop`. All three are low-traffic loops and none is a #1489 example (the freeze rule of
 * #1593). The corpus script takes the station's own admitted-train cap (the `cap` of [CorpusScript]): 4 on
 * `cervenyUjezdAI` and on the Praha traffic, 2 on the vyhybna station (see the entries' KDoc).
 */
enum class TrialNetwork(
	/** The example whose cycle messages the corpus holds (`CorpusEntry.example`). */
	val example: String,
	/** The script id of the corpus drawn from this network. */
	val scriptId: String,
	/** How often (ticks) the corpus script tries a hold ([CorpusScript]). */
	val holdEvery: Long = CorpusScript.HOLD_EVERY,
	/** The most trains the corpus script keeps admitted ([CorpusScript]); the station's cap by default. */
	val admitCap: Int = Int.MAX_VALUE,
	/** Whether the corpus script retries an ambiguous `set_route` with the first `via` it was offered. */
	val learnVia: Boolean = false,
	/** Whether the corpus script also sets the held train's NEXT SECTION, so its route waits unentered. */
	val routeHeldTrain: Boolean = false,
	/** The traffic seeds the corpus is drawn from, in order. */
	val corpusSeeds: List<Long> = listOf(0L),
	/**
	 * Whether every V2 tool has [V2TrialCorpus.PER_TOOL] target states here. `false` on a small station: the corpus
	 * then holds the states it has, and a tool with fewer than the trial count is "not applicable on this station" in
	 * the acceptance result (Issue #1737), never dropped silently.
	 */
	val fullCorpus: Boolean = true
) {
	/**
	 * `cerveny_ujezd.xml`, the corpus of #1630; traffic seeds 0 and 1, since seed 0 alone gives fewer than 20
	 * `approve_train` states (Issue #1815). The script tries a hold every 8 ticks: since Issue #1833 the driver starts
	 * a cycle later after an acting one, and the default period gives only 14 `release_hold` states (owner ruling
	 * R119).
	 */
	CERVENY_UJEZD(
		ExampleNames.CERVENY_UJEZD_AI,
		CorpusScript.SCRIPT_ID,
		holdEvery = 8L,
		corpusSeeds = listOf(0L, 1L)
	) {
		override fun newContext(): DefaultSimulationContext = TestFixtures.newCervenyUjezdSimulationContext()

		override fun loop(
			context: DefaultSimulationContext,
			endTime: Long,
			seed: Long
		): ShuntingLoop = ShuntingLoop(context, endTime, seed = seed)
	},

	/**
	 * `vyhybna.xml` of `shuntingLoopAI` with generator seed 0 (Issue #1737): the small station of the qwen2.5 cell. Its
	 * traffic is the example's own (`LoopTraffic.DEFAULT`, the station's cap of 2); a tool with fewer than 20 states
	 * is not applicable here.
	 */
	SHUNTING_LOOP_AI(ExampleNames.SHUNTING_LOOP_AI, "vyhybna-v2-corpus-1", fullCorpus = false) {
		override fun newContext(): DefaultSimulationContext = TestFixtures.newShuntingSimulationContext()

		override fun loop(
			context: DefaultSimulationContext,
			endTime: Long,
			seed: Long
		): ShuntingLoop = ShuntingLoop(context, endTime, seed = seed)
	},

	/**
	 * The low traffic of `prahaHlavniNadraziAI` (the example's `prahaTraffic`: cap 4, 8 trains, switch-legal pairs only;
	 * traffic seeds 0 to 2, since one seed's 8 trains give fewer than 20 `reroute` states), the Praha corpus of #1631 item 2. Its settings mirror `ExampleRegistry.prahaTraffic` (`:desktop-ui`,
	 * out of this module's reach).
	 */
	PRAHA_LOW_TRAFFIC(
		ExampleNames.PRAHA_HLAVNI_NADRAZI_AI,
		"prahaLow-v2-corpus-1",
		10L,
		3,
		true,
		true,
		listOf(0L, 1L, 2L)
	) {
		override fun newContext(): DefaultSimulationContext =
			BuiltinNetworks.PRAHA_HLAVNI_NADRAZI_STATION_XML.byteInputStream().use { xml ->
				Util.assertInstanceOf<EditingContext>(XMLContextFactory().createContext(xml)).use { editing ->
					DefaultSimulationContext.fromEditingContext(editing, DefaultSimulationProcessFactory())
				}
			}

		override fun loop(
			context: DefaultSimulationContext,
			endTime: Long,
			seed: Long
		): ShuntingLoop =
			ShuntingLoop(
				context,
				endTime,
				maxConcurrentTrains = PRAHA_MAX_CONCURRENT_TRAINS,
				seed = seed,
				maxTrains = PRAHA_MAX_TRAINS,
				switchLegalPairsOnly = true
			)
	};

	/** A fresh simulation context of the network, without Koin's context factory; the caller closes it. */
	abstract fun newContext(): DefaultSimulationContext

	/** The run's main process on [context] until [endTime], with the traffic (generator) [seed]. */
	abstract fun loop(
		context: DefaultSimulationContext,
		endTime: Long,
		seed: Long
	): ShuntingLoop

	companion object {
		/** `ExampleRegistry.PRAHA_MAX_CONCURRENT_TRAINS`. */
		const val PRAHA_MAX_CONCURRENT_TRAINS: Int = 4

		/** `ExampleRegistry.PRAHA_MAX_TRAINS`. */
		const val PRAHA_MAX_TRAINS: Int = 8

		/** The network of the corpus drawn from [example]. */
		fun of(example: String): TrialNetwork =
			entries.firstOrNull { it.example == example } ?: error("No trial network for the example '$example'")
	}
}
