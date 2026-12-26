/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator - Test Suite
 *
 * Bedrich Hovorka
 */
package cz.vutbr.fit.interlockSim.dispatcher.planner

import assertk.all
import assertk.assertThat
import assertk.assertions.isEmpty
import assertk.assertions.isEqualTo
import assertk.assertions.isGreaterThan
import assertk.assertions.isNotEmpty
import assertk.assertions.isNotNull
import assertk.assertions.isNull
import assertk.assertions.prop
import cz.vutbr.fit.interlockSim.ExampleNames
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import org.junit.jupiter.params.provider.ValueSource
import java.lang.reflect.Modifier

/**
 * The per-example exit bar table (Issue #1315): which example gets which bar, how an LLM twin
 * inherits its control arm's bar, and that an unknown name gets none.
 *
 * @since Issue #1315 (Goal 6)
 */
class ExitPassBarsTest {
	@ParameterizedTest(name = "{0} -> {1}")
	@CsvSource(
		"${ExampleNames.SHUNTING_LOOP}, 6",
		"${ExampleNames.SHUNTING_LOOP_AI}, 6",
		"${ExampleNames.SHUNTING_LOOP_SYNC}, 7",
		"${ExampleNames.CERVENY_UJEZD}, 10",
		"${ExampleNames.CERVENY_UJEZD_AI}, 10",
		"${ExampleNames.CERVENY_UJEZD_SYNC}, 8",
		"${ExampleNames.PRAHA_HLAVNI_NADRAZI}, 4",
		"${ExampleNames.PRAHA_HLAVNI_NADRAZI_AI}, 4",
		"${ExampleNames.PRAHA_HLAVNI_NADRAZI_LEVEL_16}, 8",
		"${ExampleNames.PRAHA_HLAVNI_NADRAZI_LEVEL_16_AI}, 8",
		"${ExampleNames.MULTI_TRAIN_LOOP}, 2",
		"${ExampleNames.THREE_TRAIN_LOOP}, 2"
	)
	fun `each sweepable example has its measured bar`(
		example: String,
		bar: Long
	) {
		assertThat(ExitPassBars.barFor(example)).isEqualTo(bar)
	}

	@ParameterizedTest(name = "{0} uses the bar of {1}")
	@CsvSource(
		"${ExampleNames.SHUNTING_LOOP_AI}, ${ExampleNames.SHUNTING_LOOP}",
		"${ExampleNames.CERVENY_UJEZD_AI}, ${ExampleNames.CERVENY_UJEZD}",
		"${ExampleNames.PRAHA_HLAVNI_NADRAZI_AI}, ${ExampleNames.PRAHA_HLAVNI_NADRAZI}",
		"${ExampleNames.PRAHA_HLAVNI_NADRAZI_LEVEL_16_AI}, ${ExampleNames.PRAHA_HLAVNI_NADRAZI_LEVEL_16}"
	)
	fun `an LLM example uses the bar and the source of its control-arm twin`(
		llmExample: String,
		controlArm: String
	) {
		assertThat(ExitPassBars.entryFor(llmExample)).isEqualTo(ExitPassBars.entryFor(controlArm))
	}

	@Test
	fun `a file without an example keeps the vyhybna bar of issue 895`() {
		assertThat(ExitPassBars.barFor(null)).isEqualTo(RunReportAggregator.MIN_TRAINS_EXITED)
		assertThat(RunReportAggregator.MIN_TRAINS_EXITED).isEqualTo(6L)
	}

	/** A blank example is no example, as in the sweep cell key (Issue #1333): its row reads `(unnamed)`. */
	@ParameterizedTest
	@ValueSource(strings = ["", " ", "\t"])
	fun `a blank example reads as unnamed and keeps the vyhybna bar`(example: String) {
		assertThat(ExitPassBars.barFor(example)).isEqualTo(RunReportAggregator.MIN_TRAINS_EXITED)
	}

	@ParameterizedTest
	@ValueSource(strings = ["vyhybna.xml", "cerveny_ujezd.xml", "noSuchExample"])
	fun `an unknown example name has no bar`(example: String) {
		assertThat(ExitPassBars.barFor(example)).isNull()
	}

	@ParameterizedTest
	@ValueSource(
		strings = [
			ExampleNames.SHUNTING_LOOP, ExampleNames.SHUNTING_LOOP_SYNC, ExampleNames.CERVENY_UJEZD,
			ExampleNames.CERVENY_UJEZD_SYNC, ExampleNames.PRAHA_HLAVNI_NADRAZI, ExampleNames.MULTI_TRAIN_LOOP,
			ExampleNames.THREE_TRAIN_LOOP
		]
	)
	fun `every bar carries its control-arm source at the 600 s horizon`(example: String) {
		assertThat(ExitPassBars.entryFor(example)).isNotNull().prop(ExitPassBar::source).all {
			prop(ExitBarSource::horizonSeconds).isEqualTo(ExitPassBars.CONTROL_ARM_HORIZON_SECONDS)
			prop(ExitBarSource::runCount).isGreaterThan(0)
			prop(ExitBarSource::provenance).isNotEmpty()
			prop(ExitBarSource::rawFigures).isNotEmpty()
		}
	}

	/**
	 * The entry of the 16-train level (Issue #1643; #1593 open point "The entry of the 16-train level comes with that
	 * level's leaf"): measured at its own horizon of 5400 s, not the 600 s of the low-traffic campaigns, on the control
	 * arm's CI golden runs. Since the owner decision of 2026-12-12 (R12) it is the exit bar the #1593 campaign uses.
	 */
	@Test
	fun `the 16-train level carries its control-arm source at its own horizon`() {
		assertThat(ExitPassBars.entryFor(ExampleNames.PRAHA_HLAVNI_NADRAZI_LEVEL_16)).isNotNull().all {
			prop(ExitPassBar::bar).isEqualTo(8L)
			prop(ExitPassBar::source).all {
				prop(ExitBarSource::horizonSeconds).isEqualTo(5400)
				prop(ExitBarSource::runCount).isEqualTo(11)
				prop(ExitBarSource::provenance).isNotEmpty()
				prop(ExitBarSource::rawFigures).isNotEmpty()
			}
		}
	}

	/** Issue #1642 (R45): the late-and-bunched arm is reported, never the exit gate, so neither twin has an entry. */
	@Test
	fun `the late-and-bunched pair has no exit bar`() {
		assertThat(ExitPassBars.entryFor(ExampleNames.PRAHA_HLAVNI_NADRAZI_LEVEL_16_LATE_BUNCHED)).isNull()
		assertThat(ExitPassBars.entryFor(ExampleNames.PRAHA_HLAVNI_NADRAZI_LEVEL_16_LATE_BUNCHED_AI)).isNull()
	}

	/**
	 * Tripwire (Issue #1315 review): a new example constant must get a measured bar here or be
	 * listed in [EXCLUDED_FROM_EXIT_BARS] on purpose, so it cannot fall into "not measured" silently.
	 */
	@Test
	fun `every ExampleNames constant has an exit bar or is excluded on purpose`() {
		val names =
			ExampleNames::class.java.declaredFields
				.filter { Modifier.isStatic(it.modifiers) && it.type == String::class.java }
				.map { it.get(null) as String }
		assertThat(names.size, "constants found").isGreaterThan(0)

		val missing = names.filter { ExitPassBars.entryFor(it) == null && it !in EXCLUDED_FROM_EXIT_BARS }
		assertThat(missing, "examples without a bar").isEmpty()
	}

	private companion object {
		/**
		 * Example names that deliberately have no exit bar: the Praha peak pair (Issue #1590). Since the owner
		 * decision of 2026-12-12 (R12) the peak does not fit the control arm, and the exit level of #1593 is the
		 * 16-train level of Issue #1643, which has its bar. The late-and-bunched pair of the 16-train level (Issue
		 * #1642): owner ruling R45, the arm is reported in its own right and is never the exit gate.
		 */
		val EXCLUDED_FROM_EXIT_BARS: Set<String> =
			setOf(
				ExampleNames.PRAHA_HLAVNI_NADRAZI_PEAK,
				ExampleNames.PRAHA_HLAVNI_NADRAZI_PEAK_AI,
				ExampleNames.PRAHA_HLAVNI_NADRAZI_LEVEL_16_LATE_BUNCHED,
				ExampleNames.PRAHA_HLAVNI_NADRAZI_LEVEL_16_LATE_BUNCHED_AI
			)
	}
}
