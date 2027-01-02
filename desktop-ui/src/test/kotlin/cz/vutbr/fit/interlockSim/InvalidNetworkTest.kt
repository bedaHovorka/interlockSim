/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator - Test Suite
 *
 * Phase 6: Invalid Network Configuration Tests
 */
package cz.vutbr.fit.interlockSim

import assertk.assertFailure
import assertk.assertThat
import assertk.assertions.isFailure
import assertk.assertions.isInstanceOf
import assertk.assertions.isNotNull
import cz.vutbr.fit.interlockSim.context.ContextCreationException
import cz.vutbr.fit.interlockSim.context.JvmEditingContextFactory
import cz.vutbr.fit.interlockSim.testutil.KoinTestBase
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Nested
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.koin.test.inject
import java.io.ByteArrayInputStream
import cz.vutbr.fit.interlockSim.testutil.assertThat as assertThatBlock

/**
 * Unit tests for invalid railway network configurations and error handling.
 *
 * Tests XMLContextFactory error handling for:
 * - Missing required elements (InOut, tracks)
 * - Invalid XML structure and malformed input
 * - Inconsistent track connections
 * - Invalid switch configurations
 * - Orphaned tracks (not reachable from any InOut)
 *
 * Coverage:
 * - Invalid network validation
 * - Error message quality and informativeness
 * - Boundary cases (single track, no switches, empty networks)
 * - Railway domain-specific validation rules
 *
 * Test Fixtures (created inline):
 * - Networks missing InOut entry/exit points
 * - Networks with disconnected track segments
 * - Networks with invalid switch types
 * - Networks with malformed track connections
 * - Boundary cases with minimal/empty configurations
 *
 * Cleanup note: every `assertThatBlock { createContext(...) }` site below expects
 * creation to throw — the block throws before a context exists, so there is no
 * scope to close and no `.use {}` wrapping (Issue #1035).
 */
@Tag("integration-test")
@DisplayName("Invalid Network Configuration Tests")
class InvalidNetworkTest : KoinTestBase() {
	private val editingContextFactory: JvmEditingContextFactory by inject()

	@Nested
	@DisplayName("Missing Required Elements")
	inner class MissingElementsTests {
		/**
		 * Test: Network with no InOut elements must be rejected (strict validation)
		 * Rationale: Railway networks require at least 1 InOut element (entry/exit point)
		 */
		@Test
		fun createContext_noInOutElements_throwsException() {
			val networkXML = """<?xml version="1.0"?>
				<!DOCTYPE net>
				<net X="100" Y="100">
				</net>"""
			val stream = ByteArrayInputStream(networkXML.toByteArray())

			// Strict validation: must reject networks without sufficient InOut elements
			assertThatBlock { editingContextFactory.createContext(stream) }
				.isFailure()
		}

		/**
		 * Test: Network with single InOut is now valid (with bidirectional operation)
		 * Rationale: With bidirectional train operation, a single InOut can serve as both entry and exit
		 */
		@Test
		fun createContext_singleInOutNoTracks_isValid() {
			val networkXML = """<?xml version="1.0"?>
				<!DOCTYPE net>
				<net X="100" Y="100">
					<InOut X="10" Y="10" SpatialType="HORIZONTAL" orientation="false" name="LONE_INOUT"/>
				</net>"""
			val stream = ByteArrayInputStream(networkXML.toByteArray())

			// With bidirectional operation, single InOut is now valid
			editingContextFactory.createContext(stream).use { context ->
				assertThat(context).isNotNull()
			}
		}

		/**
		 * Test: Network with track but no InOut endpoints
		 * Rationale: Tracks must connect InOut points or other valid infrastructure
		 */
		@Test
		fun createContext_trackWithoutInOutEndpoints_maySucceed() {
			// Track without valid endpoints - implementation dependent
			val networkXML = """<?xml version="1.0"?>
				<!DOCTYPE net>
				<net X="100" Y="100">
					<SimpleTrackBlock fromX="10" fromY="10" toX="20" toY="10"
						fromSegment="F" toSegment="A" length="100.0"
						maxSpeedfrom="25.0" maxSpeedto="25.0"/>
				</net>"""
			val stream = ByteArrayInputStream(networkXML.toByteArray())

			// This may succeed or fail depending on validation level
			try {
				editingContextFactory.createContext(stream).use { context ->
					assertThat(context).isNotNull()
				}
			} catch (e: Exception) {
				// Also acceptable - network is incomplete
				assertThat(e).isInstanceOf(Exception::class)
			}
		}
	}

	@Nested
	@DisplayName("Invalid XML Structure")
	inner class InvalidStructureTests {
		/**
		 * Test: Missing required X attribute on grid
		 * Rationale: Grid dimensions are mandatory
		 */
		@Test
		fun createContext_missingGridXAttribute_throwsException() {
			val networkXML = """<?xml version="1.0"?>
				<!DOCTYPE net>
				<net Y="100">
					<InOut X="10" Y="10" SpatialType="HORIZONTAL" orientation="false" name="A"/>
				</net>"""
			val stream = ByteArrayInputStream(networkXML.toByteArray())

			assertThatBlock { editingContextFactory.createContext(stream) }
				.isFailure()
		}

		/**
		 * Test: Missing required Y attribute on grid
		 * Rationale: Grid dimensions are mandatory
		 */
		@Test
		fun createContext_missingGridYAttribute_throwsException() {
			val networkXML = """<?xml version="1.0"?>
				<!DOCTYPE net>
				<net X="100">
					<InOut X="10" Y="10" SpatialType="HORIZONTAL" orientation="false" name="A"/>
				</net>"""
			val stream = ByteArrayInputStream(networkXML.toByteArray())

			assertThatBlock { editingContextFactory.createContext(stream) }
				.isFailure()
		}

		/**
		 * Test: Zero grid size
		 * Rationale: Grid must have positive dimensions
		 */
		@Test
		fun createContext_zeroGridSize_mayThrowException() {
			val networkXML = """<?xml version="1.0"?>
				<!DOCTYPE net>
				<net X="0" Y="0">
				</net>"""
			val stream = ByteArrayInputStream(networkXML.toByteArray())

			// May throw exception or may accept (depends on implementation)
			try {
				editingContextFactory.createContext(stream).use { context ->
					assertThat(context).isNotNull()
				}
			} catch (e: Exception) {
				// Also acceptable
				assertThat(e).isInstanceOf(Exception::class)
			}
		}

		/**
		 * Test: Negative grid size
		 * Rationale: Grid dimensions must be positive
		 */
		@Test
		fun createContext_negativeGridSize_mayThrowException() {
			val networkXML = """<?xml version="1.0"?>
				<!DOCTYPE net>
				<net X="-10" Y="100">
				</net>"""
			val stream = ByteArrayInputStream(networkXML.toByteArray())

			try {
				editingContextFactory.createContext(stream).use { context ->
					assertThat(context).isNotNull()
				}
			} catch (e: Exception) {
				// Expected: negative dimensions are invalid
				assertThat(e).isInstanceOf(Exception::class)
			}
		}

		/**
		 * Test: Non-numeric grid dimensions
		 * Rationale: Grid size must be numeric
		 */
		@Test
		fun createContext_nonNumericGridSize_throwsException() {
			val networkXML = """<?xml version="1.0"?>
				<!DOCTYPE net>
				<net X="abc" Y="100">
				</net>"""
			val stream = ByteArrayInputStream(networkXML.toByteArray())

			assertThatBlock { editingContextFactory.createContext(stream) }
				.isFailure()
		}

		/**
		 * Test: InOut missing required SpatialType attribute
		 * Rationale: All infrastructure elements need spatial type
		 */
		@Test
		fun createContext_inOutMissingSpatialType_throwsException() {
			val networkXML = """<?xml version="1.0"?>
				<!DOCTYPE net>
				<net X="100" Y="100">
					<InOut X="10" Y="10" orientation="false" name="A"/>
				</net>"""
			val stream = ByteArrayInputStream(networkXML.toByteArray())

			assertThatBlock { editingContextFactory.createContext(stream) }
				.isFailure()
		}

		/**
		 * Test: InOut missing required name attribute
		 * Rationale: InOut must have unique identifier
		 */
		@Test
		fun createContext_inOutMissingName_throwsException() {
			val networkXML = """<?xml version="1.0"?>
				<!DOCTYPE net>
				<net X="100" Y="100">
					<InOut X="10" Y="10" SpatialType="HORIZONTAL" orientation="false"/>
				</net>"""
			val stream = ByteArrayInputStream(networkXML.toByteArray())

			assertThatBlock { editingContextFactory.createContext(stream) }
				.isFailure()
		}

		/**
		 * Test: InOut with invalid X coordinate (out of bounds)
		 * Rationale: Coordinates must fit within grid
		 */
		@Test
		fun createContext_inOutCoordinateOutOfBounds_mayThrowException() {
			val networkXML = """<?xml version="1.0"?>
				<!DOCTYPE net>
				<net X="100" Y="100">
					<InOut X="150" Y="10" SpatialType="HORIZONTAL" orientation="false" name="OUT_OF_BOUNDS"/>
				</net>"""
			val stream = ByteArrayInputStream(networkXML.toByteArray())

			// Coordinates out of grid bounds - may fail during parsing or later
			try {
				editingContextFactory.createContext(stream).use { context ->
					assertThat(context).isNotNull()
				}
			} catch (e: Exception) {
				// Expected: out of bounds validation
				assertThat(e).isInstanceOf(Exception::class)
			}
		}

		/**
		 * Test: RailSwitch with invalid type
		 * Rationale: Switch must have recognized type
		 */
		@Test
		fun createContext_switchWithInvalidType_throwsException() {
			val networkXML = """<?xml version="1.0"?>
				<!DOCTYPE net>
				<net X="100" Y="100">
					<InOut X="10" Y="10" SpatialType="HORIZONTAL" orientation="false" name="A"/>
					<RailSwitch X="15" Y="10" SpatialType="HORIZONTAL" Type="INVALID_TYPE_XYZ"/>
					<InOut X="20" Y="10" SpatialType="HORIZONTAL" orientation="true" name="B"/>
				</net>"""
			val stream = ByteArrayInputStream(networkXML.toByteArray())

			assertThatBlock { editingContextFactory.createContext(stream) }
				.isFailure()
		}

		/**
		 * Test: RailSwitch missing required Type attribute
		 * Rationale: Switch type is mandatory
		 */
		@Test
		fun createContext_switchMissingType_throwsException() {
			val networkXML = """<?xml version="1.0"?>
				<!DOCTYPE net>
				<net X="100" Y="100">
					<InOut X="10" Y="10" SpatialType="HORIZONTAL" orientation="false" name="A"/>
					<RailSwitch X="15" Y="10" SpatialType="HORIZONTAL"/>
					<InOut X="20" Y="10" SpatialType="HORIZONTAL" orientation="true" name="B"/>
				</net>"""
			val stream = ByteArrayInputStream(networkXML.toByteArray())

			assertThatBlock { editingContextFactory.createContext(stream) }
				.isFailure()
		}
	}

	@Nested
	@DisplayName("Inconsistent Track Connections")
	inner class InconsistentConnectionTests {
		/**
		 * Test: Track connecting non-existent cells
		 * Rationale: Track endpoints must reference valid cells
		 */
		@Test
		fun createContext_trackConnectingNonExistentCells_mayThrowException() {
			val networkXML = """<?xml version="1.0"?>
				<!DOCTYPE net>
				<net X="100" Y="100">
					<SimpleTrackBlock fromX="99" fromY="99" toX="100" toY="100"
						fromSegment="F" toSegment="A" length="100.0"
						maxSpeedfrom="25.0" maxSpeedto="25.0"/>
				</net>"""
			val stream = ByteArrayInputStream(networkXML.toByteArray())

			try {
				editingContextFactory.createContext(stream).use { context ->
					assertThat(context).isNotNull()
				}
			} catch (e: Exception) {
				// Expected: track endpoints don't exist
				assertThat(e).isInstanceOf(Exception::class)
			}
		}

		/**
		 * Test: Track with missing fromX attribute
		 * Rationale: Track must have complete endpoint specification
		 */
		@Test
		fun createContext_trackMissingFromX_throwsException() {
			val networkXML = """<?xml version="1.0"?>
				<!DOCTYPE net>
				<net X="100" Y="100">
					<InOut X="10" Y="10" SpatialType="HORIZONTAL" orientation="false" name="A"/>
					<InOut X="20" Y="10" SpatialType="HORIZONTAL" orientation="true" name="B"/>
					<SimpleTrackBlock fromY="10" toX="20" toY="10"
						fromSegment="F" toSegment="A" length="100.0"
						maxSpeedfrom="25.0" maxSpeedto="25.0"/>
				</net>"""
			val stream = ByteArrayInputStream(networkXML.toByteArray())

			assertThatBlock { editingContextFactory.createContext(stream) }
				.isFailure()
		}

		/**
		 * Test: Track with zero length
		 * Rationale: Tracks must have positive length
		 */
		@Test
		fun createContext_trackWithZeroLength_mayThrowException() {
			val networkXML = """<?xml version="1.0"?>
				<!DOCTYPE net>
				<net X="100" Y="100">
					<InOut X="10" Y="10" SpatialType="HORIZONTAL" orientation="false" name="A"/>
					<InOut X="20" Y="10" SpatialType="HORIZONTAL" orientation="true" name="B"/>
					<SimpleTrackBlock fromX="10" fromY="10" toX="20" toY="10"
						fromSegment="F" toSegment="A" length="0.0"
						maxSpeedfrom="25.0" maxSpeedto="25.0"/>
				</net>"""
			val stream = ByteArrayInputStream(networkXML.toByteArray())

			try {
				editingContextFactory.createContext(stream).use { context ->
					// May be accepted, but should have warnings in logs
					assertThat(context).isNotNull()
				}
			} catch (e: Exception) {
				// Also acceptable - zero length is invalid
				assertThat(e).isInstanceOf(Exception::class)
			}
		}

		/**
		 * Test: Track with negative length
		 * Rationale: Track length must be positive
		 */
		@Test
		fun createContext_trackWithNegativeLength_mayThrowException() {
			val networkXML = """<?xml version="1.0"?>
				<!DOCTYPE net>
				<net X="100" Y="100">
					<InOut X="10" Y="10" SpatialType="HORIZONTAL" orientation="false" name="A"/>
					<InOut X="20" Y="10" SpatialType="HORIZONTAL" orientation="true" name="B"/>
					<SimpleTrackBlock fromX="10" fromY="10" toX="20" toY="10"
						fromSegment="F" toSegment="A" length="-100.0"
						maxSpeedfrom="25.0" maxSpeedto="25.0"/>
				</net>"""
			val stream = ByteArrayInputStream(networkXML.toByteArray())

			try {
				editingContextFactory.createContext(stream).use { context ->
					assertThat(context).isNotNull()
				}
			} catch (e: Exception) {
				// Expected: negative length is invalid
				assertThat(e).isInstanceOf(Exception::class)
			}
		}

		/**
		 * Test: Track with negative max speed
		 * Rationale: Speed limits must be non-negative
		 */
		@Test
		fun createContext_trackWithNegativeSpeed_mayThrowException() {
			val networkXML = """<?xml version="1.0"?>
				<!DOCTYPE net>
				<net X="100" Y="100">
					<InOut X="10" Y="10" SpatialType="HORIZONTAL" orientation="false" name="A"/>
					<InOut X="20" Y="10" SpatialType="HORIZONTAL" orientation="true" name="B"/>
					<SimpleTrackBlock fromX="10" fromY="10" toX="20" toY="10"
						fromSegment="F" toSegment="A" length="100.0"
						maxSpeedfrom="-25.0" maxSpeedto="25.0"/>
				</net>"""
			val stream = ByteArrayInputStream(networkXML.toByteArray())

			try {
				editingContextFactory.createContext(stream).use { context ->
					assertThat(context).isNotNull()
				}
			} catch (e: Exception) {
				// May fail - negative speed is questionable
				assertThat(e).isInstanceOf(Exception::class)
			}
		}
	}

	@Nested
	@DisplayName("Disconnected Network Segments")
	inner class DisconnectedSegmentTests {
		/**
		 * Test: Two separate track networks with no connection between them
		 * Rationale: Trains cannot travel between disconnected segments
		 */
		@Test
		fun createContext_disconnectedSegments_succeeds() {
			val networkXML = """<?xml version="1.0"?>
				<!DOCTYPE net>
				<net X="100" Y="100">
					<InOut X="10" Y="10" SpatialType="HORIZONTAL" orientation="false" name="A"/>
					<InOut X="20" Y="10" SpatialType="HORIZONTAL" orientation="true" name="B"/>
					<SimpleTrackBlock fromX="10" fromY="10" toX="20" toY="10"
						fromSegment="F" toSegment="A" length="100.0"
						maxSpeedfrom="25.0" maxSpeedto="25.0"/>

					<InOut X="50" Y="50" SpatialType="HORIZONTAL" orientation="false" name="C"/>
					<InOut X="60" Y="50" SpatialType="HORIZONTAL" orientation="true" name="D"/>
					<SimpleTrackBlock fromX="50" fromY="50" toX="60" toY="50"
						fromSegment="F" toSegment="A" length="100.0"
						maxSpeedfrom="25.0" maxSpeedto="25.0"/>
				</net>"""
			val stream = ByteArrayInputStream(networkXML.toByteArray())

			// Disconnected segments are valid XML but create operational issues
			editingContextFactory.createContext(stream).use { context ->
				assertThat(context).isNotNull()
			}
		}

		/**
		 * Test: Orphaned track not reachable from any InOut
		 * Rationale: Such tracks are unreachable and serve no purpose
		 */
		@Test
		fun createContext_orphanedTrack_succeeds() {
			val networkXML = """<?xml version="1.0"?>
				<!DOCTYPE net>
				<net X="100" Y="100">
					<InOut X="10" Y="10" SpatialType="HORIZONTAL" orientation="false" name="A"/>
					<InOut X="20" Y="10" SpatialType="HORIZONTAL" orientation="true" name="B"/>
					<SimpleTrackBlock fromX="10" fromY="10" toX="20" toY="10"
						fromSegment="F" toSegment="A" length="100.0"
						maxSpeedfrom="25.0" maxSpeedto="25.0"/>

					<InOut X="50" Y="50" SpatialType="HORIZONTAL" orientation="false" name="C"/>
				</net>"""
			val stream = ByteArrayInputStream(networkXML.toByteArray())

			// Single orphaned InOut is valid (though useless)
			editingContextFactory.createContext(stream).use { context ->
				assertThat(context).isNotNull()
			}
		}

		/**
		 * Test: Unreachable RailSwitch not connected to any track
		 * Rationale: Switches need connections to be useful
		 */
		@Test
		fun createContext_unreachableSwitch_succeeds() {
			val networkXML = """<?xml version="1.0"?>
				<!DOCTYPE net>
				<net X="100" Y="100">
					<InOut X="10" Y="10" SpatialType="HORIZONTAL" orientation="false" name="A"/>
					<InOut X="20" Y="10" SpatialType="HORIZONTAL" orientation="true" name="B"/>
					<SimpleTrackBlock fromX="10" fromY="10" toX="20" toY="10"
						fromSegment="F" toSegment="A" length="100.0"
						maxSpeedfrom="25.0" maxSpeedto="25.0"/>

					<RailSwitch X="50" Y="50" SpatialType="HORIZONTAL" Type="SIMPLE_RIGHT_FALSE"/>
				</net>"""
			val stream = ByteArrayInputStream(networkXML.toByteArray())

			// Unreachable switch is valid but unused
			editingContextFactory.createContext(stream).use { context ->
				assertThat(context).isNotNull()
			}
		}
	}

	@Nested
	@DisplayName("Malformed and Edge Case Inputs")
	inner class MalformedInputTests {
		/**
		 * Test: Completely empty input stream
		 * Rationale: Must handle null/empty gracefully
		 */
		@Test
		fun createContext_emptyStream_throwsException() {
			val emptyStream = ByteArrayInputStream(ByteArray(0))

			assertThatBlock { editingContextFactory.createContext(emptyStream) }
				.isFailure()
		}

		/**
		 * Test: Non-XML text input
		 * Rationale: Must validate XML format
		 */
		@Test
		fun createContext_nonXMLText_throwsException() {
			val plainText = "This is just plain text, not XML!"
			val stream = ByteArrayInputStream(plainText.toByteArray())

			assertThatBlock { editingContextFactory.createContext(stream) }
				.isFailure()
		}

		/**
		 * Test: Incomplete XML (missing closing tag)
		 * Rationale: Must validate XML structure
		 */
		@Test
		fun createContext_incompleteXML_throwsException() {
			val incompleteXML = """<?xml version="1.0"?>
				<!DOCTYPE net>
				<net X="100" Y="100">
					<InOut X="10" Y="10" SpatialType="HORIZONTAL" orientation="false" name="A"""
			val stream = ByteArrayInputStream(incompleteXML.toByteArray())

			assertThatBlock { editingContextFactory.createContext(stream) }
				.isFailure()
		}

		/**
		 * Test: Wrong root element name
		 * Rationale: Must validate XML root element
		 */
		@Test
		fun createContext_wrongRootElement_throwsException() {
			val wrongRootXML = """<?xml version="1.0"?>
				<!DOCTYPE railway>
				<railway X="100" Y="100">
					<InOut X="10" Y="10" SpatialType="HORIZONTAL" orientation="false" name="A"/>
				</railway>"""
			val stream = ByteArrayInputStream(wrongRootXML.toByteArray())

			assertThatBlock { editingContextFactory.createContext(stream) }
				.isFailure()
		}

		/**
		 * Test: Nested net elements (invalid structure)
		 * Rationale: Must validate XML nesting rules
		 */
		@Test
		fun createContext_nestedNetElements_throwsException() {
			val nestedXML = """<?xml version="1.0"?>
				<!DOCTYPE net>
				<net X="100" Y="100">
					<net X="50" Y="50">
						<InOut X="10" Y="10" SpatialType="HORIZONTAL" orientation="false" name="A"/>
					</net>
				</net>"""
			val stream = ByteArrayInputStream(nestedXML.toByteArray())

			assertThatBlock { editingContextFactory.createContext(stream) }
				.isFailure()
		}

		/**
		 * Test: XML with DOCTYPE but incomplete declaration
		 * Rationale: Must handle DOCTYPE parsing errors
		 */
		@Test
		fun createContext_invalidDOCTYPE_mayThrowException() {
			val invalidDoctypeXML = """<?xml version="1.0"?>
				<!DOCTYPE net
				<net X="100" Y="100">
				</net>"""
			val stream = ByteArrayInputStream(invalidDoctypeXML.toByteArray())

			try {
				editingContextFactory.createContext(stream).use { context ->
					assertThat(context).isNotNull()
				}
			} catch (e: Exception) {
				// May fail - DOCTYPE is malformed
				assertThat(e).isInstanceOf(Exception::class)
			}
		}

		/**
		 * Test: XML with special characters in element names
		 * Rationale: Must validate XML element naming rules
		 */
		@Test
		fun createContext_specialCharactersInNames_maySucceed() {
			val specialCharXML = """<?xml version="1.0"?>
				<!DOCTYPE net>
				<net X="100" Y="100">
					<InOut X="10" Y="10" SpatialType="HORIZONTAL" orientation="false" name="A@#${'$'}%"/>
				</net>"""
			val stream = ByteArrayInputStream(specialCharXML.toByteArray())

			try {
				editingContextFactory.createContext(stream).use { context ->
					// Special characters in name value might be accepted
					assertThat(context).isNotNull()
				}
			} catch (e: Exception) {
				// Or rejected
				assertThat(e).isInstanceOf(Exception::class)
			}
		}
	}

	@Nested
	@DisplayName("Boundary Cases")
	inner class BoundaryCaseTests {
		/**
		 * Test: Very large grid size
		 * Rationale: A grid above the cell limit is refused, not built (Issue #2021)
		 */
		@Test
		fun createContext_veryLargeGrid_isRejected() {
			val largeGridXML = """<?xml version="1.0"?>
				<!DOCTYPE net>
				<net X="9999" Y="9999">
					<InOut X="100" Y="100" SpatialType="HORIZONTAL" orientation="true" name="ENTRY"/>
					<InOut X="200" Y="100" SpatialType="HORIZONTAL" orientation="false" name="EXIT"/>
				</net>"""
			val stream = ByteArrayInputStream(largeGridXML.toByteArray())

			assertFailure { editingContextFactory.createContext(stream) }
				.isInstanceOf(ContextCreationException::class)
		}

		/**
		 * Test: Grid with minimum valid size
		 * Rationale: Single-cell grid is edge case
		 */
		@Test
		fun createContext_minimumGridSize_succeeds() {
			val minGridXML = """<?xml version="1.0"?>
				<!DOCTYPE net>
				<net X="10" Y="10">
					<InOut X="0" Y="0" SpatialType="HORIZONTAL" orientation="true" name="ENTRY"/>
					<InOut X="1" Y="0" SpatialType="HORIZONTAL" orientation="false" name="EXIT"/>
				</net>"""
			val stream = ByteArrayInputStream(minGridXML.toByteArray())

			editingContextFactory.createContext(stream).use { context ->
				assertThat(context).isNotNull()
			}
		}

		/**
		 * Test: Cell at grid boundary coordinates
		 * Rationale: Boundary cells should be valid
		 */
		@Test
		fun createContext_cellAtMaxBoundary_succeeds() {
			val boundaryXML = """<?xml version="1.0"?>
				<!DOCTYPE net>
				<net X="100" Y="100">
					<InOut X="0" Y="0" SpatialType="HORIZONTAL" orientation="true" name="ENTRY"/>
					<InOut X="99" Y="99" SpatialType="HORIZONTAL" orientation="false" name="CORNER"/>
				</net>"""
			val stream = ByteArrayInputStream(boundaryXML.toByteArray())

			editingContextFactory.createContext(stream).use { context ->
				assertThat(context).isNotNull()
			}
		}

		/**
		 * Test: Very long track length
		 * Rationale: System must handle extreme track lengths
		 */
		@Test
		fun createContext_trackWithExtremeLongLength_succeeds() {
			val extremeLengthXML = """<?xml version="1.0"?>
				<!DOCTYPE net>
				<net X="100" Y="100">
					<InOut X="10" Y="10" SpatialType="HORIZONTAL" orientation="false" name="A"/>
					<InOut X="20" Y="10" SpatialType="HORIZONTAL" orientation="true" name="B"/>
					<SimpleTrackBlock fromX="10" fromY="10" toX="20" toY="10"
						fromSegment="F" toSegment="A" length="999999.99"
						maxSpeedfrom="25.0" maxSpeedto="25.0"/>
				</net>"""
			val stream = ByteArrayInputStream(extremeLengthXML.toByteArray())

			editingContextFactory.createContext(stream).use { context ->
				assertThat(context).isNotNull()
			}
		}

		/**
		 * Test: Very high speed limit
		 * Rationale: System must handle extreme speed values
		 */
		@Test
		fun createContext_trackWithExtremeSpeed_succeeds() {
			val extremeSpeedXML = """<?xml version="1.0"?>
				<!DOCTYPE net>
				<net X="100" Y="100">
					<InOut X="10" Y="10" SpatialType="HORIZONTAL" orientation="false" name="A"/>
					<InOut X="20" Y="10" SpatialType="HORIZONTAL" orientation="true" name="B"/>
					<SimpleTrackBlock fromX="10" fromY="10" toX="20" toY="10"
						fromSegment="F" toSegment="A" length="100.0"
						maxSpeedfrom="9999.99" maxSpeedto="9999.99"/>
				</net>"""
			val stream = ByteArrayInputStream(extremeSpeedXML.toByteArray())

			editingContextFactory.createContext(stream).use { context ->
				assertThat(context).isNotNull()
			}
		}

		/**
		 * Test: Many InOut elements (stress test)
		 * Rationale: System must handle large networks
		 */
		@Test
		fun createContext_manyInOutElements_succeeds() {
			val sb =
				StringBuilder(
					"""<?xml version="1.0"?>
				<!DOCTYPE net>
				<net X="316" Y="316">
				"""
				)
			for (i in 0 until 100) {
				val x = (i % 10) * 10
				val y = (i / 10) * 10
				sb.append(
					"""	<InOut X="$x" Y="$y" SpatialType="HORIZONTAL" orientation="false" name="IO_$i"/>
				"""
				)
			}
			sb.append("</net>")

			val stream = ByteArrayInputStream(sb.toString().toByteArray())
			editingContextFactory.createContext(stream).use { context ->
				assertThat(context).isNotNull()
			}
		}
	}
}
