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

import cz.vutbr.fit.interlockSim.dispatcher.testutil.DispatcherKoinTestBase
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import java.io.File

/**
 * Writes the V2 trial corpus (Issue #1630) to the file named by [ENV]; skipped unless it is set. The corpus is
 * committed with its sha256 and regenerated only when a reviewed prompt starts a new measurement series; earlier
 * live results stay tied to the corpus they ran on.
 *
 * ```
 * INTERLOCKSIM_V2_CORPUS_WRITE=$PWD/dispatcher-agent/src/test/resources/cz/vutbr/fit/interlockSim/dispatcher/trial/v2-trial-corpus.tsv \
 *   ./gradlew :dispatcher-agent:test --tests '*V2TrialCorpusWriter' --rerun
 * ```
 *
 * [ENV_NETWORK] names the [TrialNetwork] (default `CERVENY_UJEZD`); the Praha low-traffic corpus of Issue #1631 is
 * written with `INTERLOCKSIM_V2_CORPUS_NETWORK=PRAHA_LOW_TRAFFIC` to `v2-trial-corpus-praha.tsv`; the vyhybna corpus of
 * Issue #1737 with `INTERLOCKSIM_V2_CORPUS_NETWORK=SHUNTING_LOOP_AI` to `v2-trial-corpus-vyhybna.tsv`.
 */
@EnabledIfEnvironmentVariable(named = V2TrialCorpusWriter.ENV, matches = ".+")
class V2TrialCorpusWriter : DispatcherKoinTestBase() {
	@Test
	fun `write the corpus`() {
		val network =
			System.getenv(ENV_NETWORK)?.takeIf { it.isNotBlank() }?.let(TrialNetwork::valueOf)
				?: TrialNetwork.CERVENY_UJEZD
		val cycles = V2TrialCorpus.rebuildAll(network) { it.tracked() }
		val file = File(checkNotNull(System.getenv(ENV)))
		file.parentFile.mkdirs()
		println(
			"V2TrialCorpusWriter: cycles where each tool is legal: " +
				V2TrialCorpus.TOOLS.associateWith { tool -> cycles.count { tool in it.legalTools } }
		)
		file.writeText(V2TrialCorpus.render(V2TrialCorpus.select(cycles, network)))
		println("V2TrialCorpusWriter: ${cycles.size} cycles; legal tools per cycle: " + cycles.map { it.legalTools.size })
	}

	companion object {
		const val ENV: String = "INTERLOCKSIM_V2_CORPUS_WRITE"

		/** Names the network of the corpus (Issue #1631). */
		const val ENV_NETWORK: String = "INTERLOCKSIM_V2_CORPUS_NETWORK"
	}
}
