/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator
 *
 * Test for Track-to-Dynamic mapping functionality
 * Phase 1: Track Wrapper Infrastructure
 */
package cz.vutbr.fit.interlockSim.context

import assertk.assertFailure
import assertk.assertThat
import assertk.assertions.isEqualTo
import assertk.assertions.isGreaterThan
import assertk.assertions.isInstanceOf
import assertk.assertions.isNotNull
import assertk.assertions.isSameInstanceAs
import cz.vutbr.fit.interlockSim.objects.core.TrackFacility
import cz.vutbr.fit.interlockSim.testutil.KoinTestBase
import cz.vutbr.fit.interlockSim.testutil.TestFixtures
import cz.vutbr.fit.interlockSim.testutil.prepareShuntingLoop
import cz.vutbr.fit.interlockSim.testutil.withMessage
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Nested
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.koin.test.inject

/**
 * Tests for Track-to-Dynamic mapping in SimulationContext
 *
 * Validates:
 * - All tracks in the railway network graph get DynamicTrack wrappers during initialization
 * - toDynamic() method returns appropriate wrapper for any track in the context
 * - toDynamic() throws exception for tracks not in the context (no lazy creation)
 * - Consistent behavior with path separator wrapping (Issue #214)
 */
@DisplayName("Track-to-Dynamic Mapping")
class TrackDynamicMappingTest : KoinTestBase() {
	private val factory: SimulationContextFactory by inject()

	private fun loadVyhybnaStream() = TestFixtures.loadShuntingXml()

	@Nested
	@DisplayName("Unit Tests - Track Mapping")
	inner class TrackMappingUnitTests {
		/**
		 * Validates that empty context has no tracks in graph
		 */
		@Test
		@DisplayName("empty context has no tracks in graph")
		fun emptyContext_hasNoTracks() {
			// Arrange
			val context = factory.createEmptyContext()

			// Act - get the graph
			val graph = context.getGraph()

			// Assert - empty context should have no tracks
			assertThat(graph.size())
				.withMessage("Empty context should have no tracks in graph")
				.isEqualTo(0)
		}

		/**
		 * Validates that toDynamic() throws exception for tracks not wrapped during initialization
		 * (Issue #214: Tracks are wrapped eagerly, not lazily)
		 */
		@Test
		@DisplayName("toDynamic throws exception for unmapped track")
		fun toDynamic_unmappedTrack_throwsException() {
			// Arrange
			val context = factory.createEmptyContext()
			val contextWithTracks = loadVyhybnaStream().use { factory.createContext(it) } as DefaultSimulationContext

			// Get a track from the context with tracks
			val graph = contextWithTracks.getGraph()
			val trackFacility = graph.values().first() as TrackFacility

			// Act & Assert - calling toDynamic on different context should throw
			// (tracks are no longer created lazily)
			assertFailure {
				context.toDynamic(trackFacility)
			}.isInstanceOf<IllegalStateException>()
		}
	}

	@Nested
	@DisplayName("Integration Tests - vyhybna.xml")
	@Tag("integration-test")
	inner class VyhybnaIntegrationTests {
		/**
		 * Integration test: Load vyhybna.xml and verify track mapping works with eager creation
		 *
		 * Validates that toDynamic returns wrappers for all tracks after initialization.
		 * (Issue #214: Tracks are wrapped eagerly during initializeDynamicMapping)
		 *
		 * Railway context: vyhybna.xml is a test network with switches and multiple track segments
		 */
		@Test
		@DisplayName("vyhybna.xml - track mapping with eager creation")
		fun vyhybnaXml_trackMappingEagerCreation() {
			// Arrange - Load vyhybna.xml configuration
			val context = loadVyhybnaStream().use { factory.createContext(it) } as DefaultSimulationContext

			// Initialize dynamic mapping (normally called by run())
			context.initializeDynamicMapping()

			// Assert - Graph should have tracks and all should have wrappers after initialization
			val graph = context.getGraph()
			var totalTracks = 0

			for (trackBlock in graph.values()) {
				totalTracks++
				val trackFacility = trackBlock as TrackFacility

				// toDynamic should return existing wrapper (no lazy creation)
				val dynamicTrack1 = context.toDynamic(trackFacility)
				val dynamicTrack2 = context.toDynamic(trackFacility)

				assertThat(dynamicTrack1)
					.withMessage("toDynamic should return wrapper for track")
					.isNotNull()
				assertThat(dynamicTrack2)
					.withMessage("toDynamic should return same wrapper instance")
					.isSameInstanceAs(dynamicTrack1)
			}

			// Verify we have tracks
			assertThat(totalTracks)
				.withMessage("vyhybna.xml should have multiple track segments")
				.isGreaterThan(0)
		}

		/**
		 * Integration test: Verify graph contains multiple tracks
		 */
		@Test
		@DisplayName("vyhybna.xml - graph contains multiple track blocks")
		fun vyhybnaXml_graphHasMultipleTracks() {
			// Arrange
			val context = loadVyhybnaStream().use { factory.createContext(it) } as DefaultSimulationContext

			// Act
			val graph = context.getGraph()

			// Assert - vyhybna.xml should have multiple track segments
			assertThat(graph.size())
				.withMessage("vyhybna.xml should have at least 5 track segments")
				.isGreaterThan(4)
		}

		/**
		 * The factory maps the tracks eagerly and run() maps again: run() must keep the wrappers that a caller
		 * may already hold, one per track block. A second wrapper would split the state of one block.
		 */
		@Test
		@DisplayName("run() keeps the DynamicTrack of every graph block")
		fun run_keepsTrackMappings() {
			// Arrange - the shortest shunting loop run passes the initialization of run()
			val context = loadVyhybnaStream().use { factory.createContext(it).tracked() } as DefaultSimulationContext
			prepareShuntingLoop(context, 1L)
			val trackBlocks = context.getGraph().values().toList()
			assertThat(trackBlocks.size)
				.withMessage("vyhybna.xml should have track blocks")
				.isGreaterThan(0)
			val wrappersBefore = trackBlocks.map { context.toDynamic(it as TrackFacility) }

			// Act
			context.run()

			// Assert
			trackBlocks.zip(wrappersBefore).forEach { (trackBlock, wrapperBefore) ->
				val wrapperAfter = context.toDynamic(trackBlock as TrackFacility)
				assertThat(wrapperAfter).isSameInstanceAs(wrapperBefore)
				assertThat(wrapperAfter.staticRef).isSameInstanceAs(trackBlock.staticRef)
			}
		}
	}
}
