/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator
 *
 * Bedrich Hovorka
 */
package cz.vutbr.fit.interlockSim.dispatcher

import assertk.assertThat
import cz.vutbr.fit.interlockSim.command.HighLevelCommand
import cz.vutbr.fit.interlockSim.testutil.coversEverySealedSubclassOf
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test

/**
 * JVM tripwire (Issue #969, converted for Issue #1634): the table of [CommandWireNamesTest] names every
 * [HighLevelCommand] subtype, so a new command fails the build until its wire names are pinned.
 */
@DisplayName("The command wire-name table covers every HighLevelCommand subtype (#969, #1634)")
class CommandWireNamesCoverageTest {
	@Test
	@DisplayName("the CommandWireNamesTest table has one row per sealed HighLevelCommand subtype")
	fun tableCoversEverySealedSubtype() {
		assertThat(CommandWireNamesTest().samples()).coversEverySealedSubclassOf(HighLevelCommand::class)
	}
}
