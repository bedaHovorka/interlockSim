/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator - Test Suite
 */
package cz.vutbr.fit.interlockSim.command.replay

import cz.vutbr.fit.interlockSim.testutil.CommonKoinTestBase
import cz.vutbr.fit.interlockSim.testutil.LaggedReplayRuns
import cz.vutbr.fit.interlockSim.testutil.NetworkResources
import org.junit.jupiter.api.RepeatedTest
import org.junit.jupiter.api.RepetitionInfo
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Timeout
import java.util.concurrent.TimeUnit

/**
 * The 50 repetitions of [ScriptedRecordReplayByteEqualTest] (test (a) of Issue #1482), which runs the same check a
 * few times on the JVM and on linuxX64.
 *
 * @since Issue #1821
 */
@Tag("heavy-test")
class ScriptedRecordReplayByteEqualHeavyTest : CommonKoinTestBase() {
	private val runs =
		LaggedReplayRuns(
			newContext = { loadVyhybnaContext().tracked() },
			networkXml = NetworkResources.VYHYBNA_XML
		)

	@RepeatedTest(50)
	@Timeout(value = 60, unit = TimeUnit.SECONDS)
	fun `a scripted shuntingLoop run replays byte-equal every time`(repetition: RepetitionInfo) =
		runs.assertScriptedRunReplaysByteEqual("repetition ${repetition.currentRepetition}")
}
