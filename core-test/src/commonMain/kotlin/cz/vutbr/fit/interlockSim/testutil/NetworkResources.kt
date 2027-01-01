/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator
 *
 * Bedrich Hovorka
 */
package cz.vutbr.fit.interlockSim.testutil

import cz.vutbr.fit.interlockSim.BuiltinNetworks
import cz.vutbr.fit.interlockSim.util.Resources

/**
 * Canonical XML network definitions shared across test fixtures.
 *
 * Source of truth is the fixture files under
 * `core-test/src/commonMain/resources/cz/vutbr/fit/interlockSim/xml/fixtures/`.
 * No XML string literals live in this file — both JVM (classpath) and
 * linuxX64 (filesystem) load the same content via [Resources.read].
 */
object NetworkResources {
	private fun fixture(name: String): String =
		Resources.read("cz/vutbr/fit/interlockSim/xml/fixtures/$name")

	/** Shunting loop — delegates to [BuiltinNetworks.VYHYBNA_XML] (production asset). */
	val VYHYBNA_XML: String get() = BuiltinNetworks.VYHYBNA_XML

	/**
	 * [VYHYBNA_XML] with an entry block at InOut A of [lengthMetres] instead of 100 m (Issue #1976): a train on it
	 * moves for a long time, and a train bound for A waits behind it as long.
	 */
	fun vyhybnaWithEntryBlockA(lengthMetres: Double): String {
		val block = Regex("""(<SimpleTrackBlock fromX="11" fromY="8"[^>]*length=")[0-9.]+""")
		check(block.containsMatchIn(VYHYBNA_XML)) { "vyhybna.xml has no entry block at A any more" }
		return block.replace(VYHYBNA_XML) { "${it.groupValues[1]}$lengthMetres" }
	}

	/** [VYHYBNA_XML] with the entry blocks at both InOuts [lengthMetres] long instead of 100 m (Issue #1977). */
	fun vyhybnaWithEntryBlocks(lengthMetres: Double): String {
		val block = Regex("""(<SimpleTrackBlock fromX="30" fromY="8"[^>]*length=")[0-9.]+""")
		val withA = vyhybnaWithEntryBlockA(lengthMetres)
		check(block.containsMatchIn(withA)) { "vyhybna.xml has no entry block at B any more" }
		return block.replace(withA) { "${it.groupValues[1]}$lengthMetres" }
	}

	/** Two-node linear track connecting InOut A and InOut B. */
	val LINEAR_TRACK_XML: String by lazy { fixture("linear-track.xml") }

	/** Minimal two-InOut network without any track blocks. */
	val MINIMAL_NETWORK_XML: String by lazy { fixture("minimal-network.xml") }

	/** Network with a single InOut element (used for InOut validation tests). */
	val SINGLE_INOUT_XML: String by lazy { fixture("single-inout.xml") }

	/** Empty network with no InOut elements (used for validation error tests). */
	val ZERO_INOUTS_XML: String by lazy { fixture("zero-inouts.xml") }

	/** Network with a simple right-diverging switch. */
	val SWITCH_BASIC_XML: String by lazy { fixture("switch-basic.xml") }

	/** Network with a switch flanked by a semaphore and an InOut on each side (no platform track). */
	val SWITCH_BETWEEN_SEMAPHORES_XML: String by lazy { fixture("switch-between-semaphores.xml") }

	/** Network with a horizontal semaphore. */
	val SEMAPHORE_BASIC_XML: String by lazy { fixture("semaphore-basic.xml") }

	/** Two parallel tracks with independent InOut pairs. */
	val TWO_TRACKS_PARALLEL_XML: String by lazy { fixture("two-tracks-parallel.xml") }

	/** Small grid with two InOut elements (used for grid/cell tests). */
	val EMPTY_GRID_XML: String by lazy { fixture("empty-grid.xml") }

	/** Legacy network with unnamed semaphores/switches and no track blocks (cell-only graph). */
	val LEGACY_NETWORK_NO_NAMES_XML: String by lazy { fixture("legacy-network-no-names.xml") }

	/** Station-scale Praha hlavní nádraží network (117 blocks, 50 switches, 11 InOuts). */
	val PRAHA_HLAVNI_NADRAZI_XML: String by lazy { fixture("praha-hlavni-nadrazi.xml") }

	/**
	 * The Praha Station variant ShuntingLoop can carry (Issue #1366) — delegates to
	 * [BuiltinNetworks.PRAHA_HLAVNI_NADRAZI_STATION_XML] (production asset).
	 */
	val PRAHA_HLAVNI_NADRAZI_STATION_XML: String get() = BuiltinNetworks.PRAHA_HLAVNI_NADRAZI_STATION_XML

	/** Červený Újezd station network — delegates to [BuiltinNetworks.CERVENY_UJEZD_XML] (production asset). */
	val CERVENY_UJEZD_XML: String get() = BuiltinNetworks.CERVENY_UJEZD_XML

	/**
	 * Vyhybna with an automatic block section on the open line (signals facing the same way) and a
	 * two-block-deep throat; only its two real station tracks count (Issue #1192).
	 */
	val STATION_THROAT_AND_AUTOMATIC_BLOCK_XML: String by lazy {
		fixture("station-throat-and-automatic-block.xml")
	}

	/** Vyhybna whose signal next to InOut A faces away from an incoming train (Issue #1192). */
	val STATION_HOME_SIGNAL_FACING_AWAY_XML: String by lazy { fixture("station-home-signal-facing-away.xml") }

	/** The same station with the misdirected signal left nameless in the XML (Issue #1272). */
	val STATION_UNNAMED_HOME_SIGNAL_XML: String by lazy { fixture("station-unnamed-home-signal.xml") }

	/**
	 * Three-switch loop whose only walk from the entry `S` to the west semaphore `T` revisits `w1`
	 * and `w0` — the offer the navigator refuses, pinned by the Issue #1390 review round.
	 */
	val SWITCH_LOOP_UNDRIVABLE_TARGET_XML: String by lazy { fixture("switch-loop-undrivable-target.xml") }

	/**
	 * The ring of Issue #1986: vyhybna with one signal-free closing track between two new switches —
	 * a target of the waiter at `doB1` is reachable round the ring (a forward route, the only kind of
	 * route that backs its wait) and over a rear route that backs nothing. Read by the
	 * LoopStallDeferralForwardRouteTest of `:core` jvmTest.
	 */
	val FORWARD_ROUTE_RING_XML: String by lazy { fixture("forward-route-ring.xml") }
}
