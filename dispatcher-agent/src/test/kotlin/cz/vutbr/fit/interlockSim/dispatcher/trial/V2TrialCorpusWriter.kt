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
 * written once, committed with its sha256, and never rewritten after the first live trial.
 *
 * ```
 * INTERLOCKSIM_V2_CORPUS_WRITE=$PWD/dispatcher-agent/src/test/resources/cz/vutbr/fit/interlockSim/dispatcher/trial/v2-trial-corpus.tsv \
 *   ./gradlew :dispatcher-agent:test --tests '*V2TrialCorpusWriter' --rerun
 * ```
 */
@EnabledIfEnvironmentVariable(named = V2TrialCorpusWriter.ENV, matches = ".+")
class V2TrialCorpusWriter : DispatcherKoinTestBase() {
	@Test
	fun `write the corpus`() {
		val cycles = V2TrialCorpus.rebuild { it.tracked() }
		val file = File(checkNotNull(System.getenv(ENV)))
		file.parentFile.mkdirs()
		file.writeText(V2TrialCorpus.render(V2TrialCorpus.select(cycles)))
		println("V2TrialCorpusWriter: ${cycles.size} cycles; legal tools per cycle: " + cycles.map { it.legalTools.size })
	}

	companion object {
		const val ENV: String = "INTERLOCKSIM_V2_CORPUS_WRITE"
	}
}
