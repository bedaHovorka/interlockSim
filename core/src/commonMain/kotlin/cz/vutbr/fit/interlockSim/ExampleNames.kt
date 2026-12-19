/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator
 *
 * Bedrich Hovorka
 */
package cz.vutbr.fit.interlockSim

/**
 * The name strings of the built-in examples, in ONE place.
 *
 * Both registries name these examples — the JVM desktop `ExampleRegistry` (console + GUI maps,
 * `Main` args) and the native `fast-sim` CLI's `NativeExampleRegistry` — and every registry test
 * asserts on them. Before Goal 1B SP3 (Issue #1164 + its PR #1267 review round) the names lived
 * as private constants and were retyped as literals in the tests, so a rename had to be chased
 * through both modules.
 *
 * The names are CLI-facing strings: they are what `example <name>` accepts. A name does not
 * always exist on both platforms — the native `fast-sim` registry accepts the subset it can build
 * without JVM-only wiring, and a constant's KDoc says when the name is JVM only.
 * Adding an example means adding its constant here and registering it in the registries.
 */
object ExampleNames {
	const val SHUNTING_LOOP = "shuntingLoop"
	const val SHUNTING_LOOP_AI = "shuntingLoopAI"
	const val SHUNTING_LOOP_SYNC = "shuntingLoopSync"
	const val MULTI_TRAIN_LOOP = "multiTrainLoop"
	const val THREE_TRAIN_LOOP = "threeTrainLoop"

	/**
	 * The rule-based control arm on the Cerveny Ujezd station (Goal 1B SP3, Issue #1150): the
	 * [SHUNTING_LOOP] wiring on `cerveny_ujezd.xml`. Since Issue #1276 its console arm runs the
	 * dispatcher-agent stack next to its LLM twin [CERVENY_UJEZD_AI]; the native target keeps the
	 * synchronous build, which [CERVENY_UJEZD_SYNC] mirrors on the JVM.
	 */
	const val CERVENY_UJEZD = "cervenyUjezd"

	/** The LLM arm on the Cerveny Ujezd station (Goal 1B SP10.1, Issue #1276); JVM only. */
	const val CERVENY_UJEZD_AI = "cervenyUjezdAI"

	/**
	 * The synchronous parity twin of [CERVENY_UJEZD] on `cerveny_ujezd.xml`, JVM only, like
	 * [SHUNTING_LOOP_SYNC]: the console cervenyUjezd runs the dispatcher-agent stack (Issue #1276),
	 * whose wiring does not exist on the native target, so the cross-platform parity comparison
	 * runs this twin's JVM output against the native cervenyUjezd
	 * (both built with `wireSynchronousDispatcher`).
	 */
	const val CERVENY_UJEZD_SYNC = "cervenyUjezdSync"

	/**
	 * The rule-based control arm on the Praha hlavni nadrazi Station variant (Goal 1B SP10.2,
	 * Issue #1366): the [CERVENY_UJEZD] wiring on `praha-hlavni-nadrazi-station.xml`, with low
	 * traffic. JVM only.
	 */
	const val PRAHA_HLAVNI_NADRAZI = "prahaHlavniNadrazi"

	/** The LLM arm on the Praha hlavni nadrazi Station variant (Issue #1366), twin of [PRAHA_HLAVNI_NADRAZI]; JVM only. */
	const val PRAHA_HLAVNI_NADRAZI_AI = "prahaHlavniNadraziAI"

	/**
	 * The rule-based control arm on the Praha Station variant with the peak timetable (Goal 9B SP13.2, Issue #1590):
	 * the 24 trains of `PrahaPeakTimetable` enter at their planned times under the normal arrival disturbance of the
	 * seed, stand their planned dwell and are steered to their planned station track. JVM only.
	 */
	const val PRAHA_HLAVNI_NADRAZI_PEAK = "prahaHlavniNadraziPeak"

	/**
	 * The LLM arm of [PRAHA_HLAVNI_NADRAZI_PEAK] (Issue #1590); JVM only. R51: no live model drives it before the
	 * #1593 sign-off; no `aiSweep` cell, no `ollama-test`.
	 */
	const val PRAHA_HLAVNI_NADRAZI_PEAK_AI = "prahaHlavniNadraziPeakAI"

	/**
	 * The rule-based control arm on the Praha Station variant with the 16-train level of the peak timetable (Goal 9B
	 * SP13.4, Issue #1643): the [PRAHA_HLAVNI_NADRAZI_PEAK] wiring with the 16 trains of
	 * `PrahaPeakTimetable.Level.LEVEL_16`. Since the owner decision of 2026-12-12 (R12) the thinner timetable and the
	 * exit level of #1593 and #1448. JVM only.
	 */
	const val PRAHA_HLAVNI_NADRAZI_LEVEL_16 = "prahaHlavniNadraziLevel16"

	/**
	 * The LLM arm of [PRAHA_HLAVNI_NADRAZI_LEVEL_16] (Issue #1643); JVM only. R51: no live model drives it before the
	 * #1593 sign-off; not in the GUI map, no `aiSweep` cell, no `ollama-test`.
	 */
	const val PRAHA_HLAVNI_NADRAZI_LEVEL_16_AI = "prahaHlavniNadraziLevel16AI"

	/**
	 * The rule-based control arm of the late-and-bunched range on the 16-train level (Goal 9B SP13.5, Issue #1642):
	 * the [PRAHA_HLAVNI_NADRAZI_LEVEL_16] wiring with `LateAndBunched` of the seed in place of the normal range.
	 * Reported in its own right, never an exit gate (R45): no `ExitPassBars` entry. JVM only.
	 */
	const val PRAHA_HLAVNI_NADRAZI_LEVEL_16_LATE_BUNCHED = "prahaHlavniNadraziLevel16LateBunched"

	/**
	 * The LLM arm of [PRAHA_HLAVNI_NADRAZI_LEVEL_16_LATE_BUNCHED] (Issue #1642; its campaign is Order 10); JVM only.
	 * R51: no live model drives it before the #1593 sign-off; not in the GUI map, no `aiSweep` cell, no `ollama-test`.
	 */
	const val PRAHA_HLAVNI_NADRAZI_LEVEL_16_LATE_BUNCHED_AI = "prahaHlavniNadraziLevel16LateBunchedAI"
}
