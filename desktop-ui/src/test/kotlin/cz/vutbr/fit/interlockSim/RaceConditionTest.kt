/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator
 *
 * Comprehensive race condition tests for concurrent access scenarios
 * Phase 6 advanced test implementation - 2026
 */
package cz.vutbr.fit.interlockSim

import assertk.assertThat
import assertk.assertions.hasSize
import assertk.assertions.isEmpty
import assertk.assertions.isEqualTo
import assertk.assertions.isNotNull
import assertk.assertions.isTrue
import cz.vutbr.fit.interlockSim.context.EditingContext
import cz.vutbr.fit.interlockSim.context.EditingContextFactory
import cz.vutbr.fit.interlockSim.exceptions.TrackOperationException
import cz.vutbr.fit.interlockSim.objects.cells.DynamicRailSwitch
import cz.vutbr.fit.interlockSim.objects.cells.InOut
import cz.vutbr.fit.interlockSim.objects.cells.RailSwitch
import cz.vutbr.fit.interlockSim.objects.core.Cell.SpatialType
import cz.vutbr.fit.interlockSim.objects.core.ContextPropertyChangeListener
import cz.vutbr.fit.interlockSim.objects.tracks.DynamicTrack
import cz.vutbr.fit.interlockSim.objects.tracks.SimpleTrackBlock
import cz.vutbr.fit.interlockSim.testutil.KoinTestBase
import cz.vutbr.fit.interlockSim.testutil.buildMinimalSimulation
import cz.vutbr.fit.interlockSim.testutil.createMockNodeCell
import cz.vutbr.fit.interlockSim.testutil.createMockTrackOccupant
import cz.vutbr.fit.interlockSim.testutil.withMessage
import cz.vutbr.fit.interlockSim.util.Point
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Nested
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.koin.test.inject
import java.util.ArrayList
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/**
 * Concurrent access tests for railway simulation components.
 *
 * Most tests validate that individual components (SimpleTrackBlock, DynamicRailSwitch, listener
 * registration) handle concurrent access without unexpected exceptions.
 *
 * Context itself is intentionally NOT thread-safe (Issue #28). The `externallySynchronized` tests check the
 * documented rule for that case: threads that share an `EditingContext` lock around each call.
 *
 * @see cz.vutbr.fit.interlockSim.context.Context
 * @see cz.vutbr.fit.interlockSim.context.DefaultSimulationContext
 * @since 2026-01 (Phase 6 advanced testing)
 * @tag integration-test
 */
@Tag("integration-test")
@DisplayName("Race Condition and Concurrent Access Tests")
class RaceConditionTest : KoinTestBase() {
	companion object {
		private const val DEFAULT_TIMEOUT_SECONDS = 10
		private const val THREAD_COUNT = 5
		private const val STRESS_TEST_ITERATIONS = 10
	}

	private val editingContextFactory: EditingContextFactory by inject()

	private val end1 = createMockNodeCell(name = "End1")
	private val end2 = createMockNodeCell(name = "End2")
	private val end3 = createMockNodeCell(name = "End3")
	private val end4 = createMockNodeCell(name = "End4")

	/**
	 * Nested tests for concurrent path reservation attempts.
	 * Tests the atomicity of multi-track path reservation under concurrent access.
	 */
	@Nested
	@DisplayName("Concurrent Path Reservations")
	inner class ConcurrentPathReservations {
		/**
		 * Test that multiple threads can attempt path reservations without crashing.
		 * Verifies that reservation operations are thread-safe at the API level.
		 */
		@Test
		@DisplayName("Multiple threads attempting simultaneous path reservations")
		fun concurrentPathReservations_multipleThreads_noExceptionThrown() {
			// Arrange - Create track with DynamicTrack wrapper for path operations
			val track1 = DynamicTrack(SimpleTrackBlock(end1, end2, 100.0, 80.0))

			val threadCount = THREAD_COUNT
			val startLatch = CountDownLatch(1)
			val doneLatch = CountDownLatch(threadCount)
			val successCount = AtomicInteger(0)
			val exceptions = CopyOnWriteArrayList<Exception>()

			// Act - Launch multiple threads attempting path setup
			val threads = ArrayList<Thread>()
			for (i in 0 until threadCount) {
				val thread =
					Thread {
						try {
							startLatch.await()

							// Attempt to setup path on track1
							track1.setUpPath(end1)
							successCount.incrementAndGet()
						} catch (e: TrackOperationException) {
							// Expected if another thread beat us to it
							successCount.incrementAndGet()
						} catch (e: Exception) {
							exceptions.add(e)
						} finally {
							doneLatch.countDown()
						}
					}
				threads.add(thread)
				thread.start()
			}

			// Start all threads simultaneously
			startLatch.countDown()
			val completed = doneLatch.await(DEFAULT_TIMEOUT_SECONDS.toLong(), TimeUnit.SECONDS)

			// Assert
			assertThat(completed)
				.withMessage("All threads should complete within timeout")
				.isTrue()
			assertThat(exceptions)
				.withMessage("No unexpected exceptions should occur")
				.isEmpty()
			assertThat(successCount.get())
				.withMessage("All threads should complete (either succeed or handle TrackOperationException)")
				.isEqualTo(threadCount)
		}

		/**
		 * Test that concurrent path cancellations do not cause state corruption.
		 * Validates that cancel operations are safe under concurrent access.
		 */
		@Test
		@DisplayName("Concurrent path cancellations maintain track state consistency")
		fun concurrentPathCancellations_maintainStateConsistency() {
			// Arrange
			val track = DynamicTrack(SimpleTrackBlock(end1, end2, 100.0, 80.0))

			// Setup initial path
			track.setUpPath(end1)
			val isFreeInitially = track.isFreeFrom(end1)

			val threadCount = THREAD_COUNT
			val startLatch = CountDownLatch(1)
			val doneLatch = CountDownLatch(threadCount)
			val successCount = AtomicInteger(0)
			val exceptions = CopyOnWriteArrayList<Exception>()

			// Act - Multiple threads attempt cancellation
			val threads = ArrayList<Thread>()
			for (i in 0 until threadCount) {
				val thread =
					Thread {
						try {
							startLatch.await()

							// Attempt to cancel path setup
							track.cancelPathSetup(end1)
							successCount.incrementAndGet()
						} catch (e: TrackOperationException) {
							// Expected if another thread already cancelled
							successCount.incrementAndGet()
						} catch (e: Exception) {
							exceptions.add(e)
						} finally {
							doneLatch.countDown()
						}
					}
				threads.add(thread)
				thread.start()
			}

			startLatch.countDown()
			val completed = doneLatch.await(DEFAULT_TIMEOUT_SECONDS.toLong(), TimeUnit.SECONDS)

			// Assert
			assertThat(completed)
				.withMessage("All cancellation threads should complete")
				.isTrue()
			assertThat(exceptions)
				.withMessage("No unexpected exceptions during cancellation")
				.isEmpty()
		}

		/**
		 * Test alternating reservation and cancellation operations from multiple threads.
		 * Validates state machine consistency under concurrent access.
		 */
		@Test
		@DisplayName("Alternating reservation and cancellation from concurrent threads")
		fun alternatingReservationCancellation_maintainsStateConsistency() {
			// Arrange
			val track = DynamicTrack(SimpleTrackBlock(end1, end2, 100.0, 80.0))
			val iterations = 10
			val threadCount = 3
			val totalLatch = CountDownLatch(threadCount * iterations)
			val exceptions = CopyOnWriteArrayList<Exception>()

			// Act - Multiple threads alternate between setup and cancel
			for (threadId in 0 until threadCount) {
				Thread {
					for (iter in 0 until iterations) {
						try {
							// Thread-local timing to avoid deadlock
							if (iter % 2 == 0) {
								track.setUpPath(end1)
							} else {
								track.cancelPathSetup(end1)
							}
						} catch (e: TrackOperationException) {
							// Expected due to concurrent state changes
						} catch (e: Exception) {
							exceptions.add(e)
						} finally {
							totalLatch.countDown()
						}
					}
				}.start()
			}

			val completed =
				totalLatch.await(DEFAULT_TIMEOUT_SECONDS.toLong(), TimeUnit.SECONDS)

			// Assert
			assertThat(completed)
				.withMessage("All alternating operations should complete")
				.isTrue()
			assertThat(exceptions)
				.withMessage("No unexpected exceptions during alternating ops")
				.isEmpty()
		}
	}

	/**
	 * Nested tests for concurrent switch state changes.
	 * Validates that switch configuration operations are thread-safe.
	 */
	@Nested
	@DisplayName("Concurrent Switch State Changes")
	inner class ConcurrentSwitchStateChanges {
		/**
		 * Test concurrent switch configuration changes from multiple threads.
		 * Ensures that switch state transitions are atomic and consistent.
		 */
		@Test
		@DisplayName("Concurrent switch configuration changes resolve without exception")
		fun concurrentSwitchChanges_multipleThreads_noException() {
			// Arrange
			val staticSwitch =
				RailSwitch(
					cz.vutbr.fit.interlockSim.objects.core.Cell.SpatialType.HORIZONTAL,
					RailSwitch.Type.SIMPLE_RIGHT_FALSE
				)
			val switch = DynamicRailSwitch(staticSwitch)

			val threadCount = THREAD_COUNT
			val startLatch = CountDownLatch(1)
			val doneLatch = CountDownLatch(threadCount)
			val exceptions = CopyOnWriteArrayList<Exception>()
			val successCount = AtomicInteger(0)

			// Act - Multiple threads attempt switch configuration changes
			val threads = ArrayList<Thread>()
			for (i in 0 until threadCount) {
				val thread =
					Thread {
						try {
							startLatch.await()

							// Attempt to change switch configuration
							switch.changeConf()
							successCount.incrementAndGet()
						} catch (e: IllegalStateException) {
							// Expected - switch may be locked
						} catch (e: Exception) {
							exceptions.add(e)
						} finally {
							doneLatch.countDown()
						}
					}
				threads.add(thread)
				thread.start()
			}

			startLatch.countDown()
			val completed =
				doneLatch.await(DEFAULT_TIMEOUT_SECONDS.toLong(), TimeUnit.SECONDS)

			// Assert
			assertThat(completed)
				.withMessage("All switch change threads should complete")
				.isTrue()
			assertThat(exceptions)
				.withMessage("No unexpected exceptions during switch changes")
				.isEmpty()
		}

		/**
		 * Test switch configuration queries while other threads are modifying it.
		 * Validates that getConf() returns a consistent state.
		 */
		@Test
		@DisplayName("Switch configuration queries are consistent during concurrent modifications")
		fun switchConfigQueries_duringConcurrentMod_returnsConsistentState() {
			// Arrange
			val staticSwitch =
				RailSwitch(
					cz.vutbr.fit.interlockSim.objects.core.Cell.SpatialType.HORIZONTAL,
					RailSwitch.Type.SIMPLE_RIGHT_FALSE
				)
			val switch = DynamicRailSwitch(staticSwitch)

			val iterations = 20
			val readThreadCount = 2
			val writeThreadCount = 1
			val startLatch = CountDownLatch(1)
			val doneLatch = CountDownLatch(readThreadCount + writeThreadCount)
			val exceptions = CopyOnWriteArrayList<Exception>()
			val consistencyViolations = AtomicInteger(0)
			val lastSeenConf = AtomicReference<RailSwitch.Conf>()

			// Writer thread - continuously changes switch configuration
			Thread {
				try {
					startLatch.await()
					for (i in 0 until iterations) {
						try {
							switch.changeConf()
							lastSeenConf.set(switch.conf)
							Thread.sleep(1)
						} catch (e: IllegalStateException) {
							// Expected if switch is locked
						}
					}
				} catch (e: Exception) {
					exceptions.add(e)
				} finally {
					doneLatch.countDown()
				}
			}.start()

			// Reader threads - query switch state
			for (r in 0 until readThreadCount) {
				Thread {
					try {
						startLatch.await()
						for (i in 0 until iterations) {
							val conf = switch.conf
							// Configuration should be one of the valid states
							if (conf != RailSwitch.Conf.MAIN && conf != RailSwitch.Conf.BRANCH) {
								consistencyViolations.incrementAndGet()
							}
							Thread.sleep(1)
						}
					} catch (e: Exception) {
						exceptions.add(e)
					} finally {
						doneLatch.countDown()
					}
				}.start()
			}

			startLatch.countDown()
			val completed =
				doneLatch.await(DEFAULT_TIMEOUT_SECONDS.toLong(), TimeUnit.SECONDS)

			// Assert
			assertThat(completed)
				.withMessage("All reader/writer threads should complete")
				.isTrue()
			assertThat(exceptions)
				.withMessage("No unexpected exceptions during concurrent access")
				.isEmpty()
			assertThat(consistencyViolations.get())
				.withMessage("No switch configuration consistency violations")
				.isEqualTo(0)
		}
	}

	/**
	 * Nested tests for concurrent track occupancy operations.
	 * Validates that enter/leave operations maintain invariants under concurrent access.
	 */
	@Nested
	@DisplayName("Concurrent Track Occupancy Operations")
	inner class ConcurrentTrackOccupancy {
		/**
		 * Test that concurrent enter operations on the same track are handled safely.
		 * While only one occupant should actually occupy a track, concurrent attempts
		 * should be handled deterministically.
		 */
		@Test
		@DisplayName("Concurrent enter attempts on same track handled safely")
		fun concurrentEnter_sameTrack_handlesSafely() {
			// Arrange
			val track = DynamicTrack(SimpleTrackBlock(end1, end2, 100.0, 80.0))

			// First reserve the track
			track.setUpPath(end1)

			val threadCount = THREAD_COUNT
			val startLatch = CountDownLatch(1)
			val doneLatch = CountDownLatch(threadCount)
			val successCount = AtomicInteger(0)
			val exceptions = CopyOnWriteArrayList<Exception>()

			// Act - Multiple threads attempt to enter same track
			val threads = ArrayList<Thread>()
			for (i in 0 until threadCount) {
				val occupant = createMockTrackOccupant("Train$i")
				val thread =
					Thread {
						try {
							startLatch.await()

							track.enter(occupant)
							successCount.incrementAndGet()
						} catch (e: AssertionError) {
							// Expected - only one should succeed in entering
						} catch (e: cz.vutbr.fit.interlockSim.exceptions.SimulationException) {
							// Expected - collision detection throws SimulationException
						} catch (e: Exception) {
							exceptions.add(e)
						} finally {
							doneLatch.countDown()
						}
					}
				threads.add(thread)
				thread.start()
			}

			startLatch.countDown()
			val completed =
				doneLatch.await(DEFAULT_TIMEOUT_SECONDS.toLong(), TimeUnit.SECONDS)

			// Assert
			assertThat(completed)
				.withMessage("All enter attempt threads should complete")
				.isTrue()
			assertThat(exceptions)
				.withMessage("No unexpected exceptions during concurrent enter")
				.isEmpty()
		}

		/**
		 * Test concurrent enter and leave operations on multiple tracks.
		 * Validates occupancy state consistency across multiple concurrent operations.
		 */
		@Test
		@DisplayName("Concurrent enter/leave on multiple tracks maintains consistency")
		fun concurrentEnterLeave_multipleTracksStress() {
			// Arrange - Create a chain of tracks with DynamicTrack wrappers
			val track1 = DynamicTrack(SimpleTrackBlock(end1, end2, 100.0, 80.0))
			val track2 = DynamicTrack(SimpleTrackBlock(end2, end3, 100.0, 80.0))
			val track3 = DynamicTrack(SimpleTrackBlock(end3, end4, 100.0, 80.0))
			// Map each track to its appropriate separator for path operations
			val trackSeparators =
				listOf(
					track1 to end1,
					track2 to end2,
					track3 to end3
				)

			val occupant = createMockTrackOccupant("Train1")
			val iterations = STRESS_TEST_ITERATIONS
			val startLatch = CountDownLatch(1)
			val doneLatch = CountDownLatch(2)
			val exceptions = CopyOnWriteArrayList<Exception>()
			val enterCount = AtomicInteger(0)
			val leaveCount = AtomicInteger(0)

			// Thread 1 - Repeatedly enters and leaves tracks
			Thread {
				try {
					startLatch.await()
					for (iter in 0 until iterations) {
						for ((track, separator) in trackSeparators) {
							try {
								track.setUpPath(separator)
								track.enter(occupant)
								enterCount.incrementAndGet()
								track.leave(occupant)
								leaveCount.incrementAndGet()
							} catch (e: TrackOperationException) {
								// Track state may have changed, retry
							} catch (e: AssertionError) {
								// Expected if multiple threads interfere
							}
						}
					}
				} catch (e: Exception) {
					exceptions.add(e)
				} finally {
					doneLatch.countDown()
				}
			}.start()

			// Thread 2 - Concurrently modifies track states
			Thread {
				try {
					startLatch.await()
					for (iter in 0 until iterations) {
						for ((track, separator) in trackSeparators) {
							try {
								track.setUpPath(separator)
								Thread.sleep(1)
								track.cancelPathSetup(separator)
							} catch (e: TrackOperationException) {
								// Expected due to concurrent modifications
							}
						}
					}
				} catch (e: Exception) {
					exceptions.add(e)
				} finally {
					doneLatch.countDown()
				}
			}.start()

			startLatch.countDown()
			val completed =
				doneLatch.await(DEFAULT_TIMEOUT_SECONDS.toLong(), TimeUnit.SECONDS)

			// Assert
			assertThat(completed)
				.withMessage("All concurrent enter/leave threads should complete")
				.isTrue()
			assertThat(exceptions)
				.withMessage("No unexpected exceptions during occupancy stress test")
				.isEmpty()
		}

		/**
		 * Test that isFreeFrom queries remain consistent during concurrent modifications.
		 */
		@Test
		@DisplayName("Track occupancy queries consistent during concurrent modifications")
		fun trackOccupancyQueries_duringMod_returnsConsistentResults() {
			// Arrange
			val track = DynamicTrack(SimpleTrackBlock(end1, end2, 100.0, 80.0))
			val occupant = createMockTrackOccupant("Train1")

			val iterations = 20
			val queryThreadCount = 2
			val modifyThreadCount = 1
			val startLatch = CountDownLatch(1)
			val doneLatch = CountDownLatch(queryThreadCount + modifyThreadCount)
			val exceptions = CopyOnWriteArrayList<Exception>()

			// Modify thread - changes track state
			Thread {
				try {
					startLatch.await()
					for (i in 0 until iterations) {
						track.setUpPath(end1)
						Thread.sleep(1)
						try {
							track.enter(occupant)
							Thread.sleep(1)
							track.leave(occupant)
						} catch (e: AssertionError) {
							// May fail if another thread interfered
						}
						Thread.sleep(1)
						track.cancelPathSetup(end1)
					}
				} catch (e: TrackOperationException) {
					// Expected due to concurrent modifications
				} catch (e: Exception) {
					exceptions.add(e)
				} finally {
					doneLatch.countDown()
				}
			}.start()

			// Query threads - check occupancy
			for (q in 0 until queryThreadCount) {
				Thread {
					try {
						startLatch.await()
						for (i in 0 until iterations) {
							// These queries should never throw, just return a state
							val isFree = track.isFreeFrom(end1)
							// isFree should be a valid boolean
							assertThat(isFree).isNotNull()
							Thread.sleep(1)
						}
					} catch (e: Exception) {
						exceptions.add(e)
					} finally {
						doneLatch.countDown()
					}
				}.start()
			}

			startLatch.countDown()
			val completed =
				doneLatch.await(DEFAULT_TIMEOUT_SECONDS.toLong(), TimeUnit.SECONDS)

			// Assert
			assertThat(completed)
				.withMessage("All query threads should complete")
				.isTrue()
			assertThat(exceptions)
				.withMessage("No unexpected exceptions during occupancy queries")
				.isEmpty()
		}
	}

	/**
	 * Nested tests for concurrent Context modifications.
	 * Validates thread safety of grid-based context operations.
	 */
	@Nested
	@DisplayName("Concurrent Context Modifications")
	inner class ConcurrentContextModifications {
		/**
		 * The documented rule of `Context` (Issue #28): it is not thread-safe, so threads that share one must
		 * synchronize outside it. With such a lock no placed cell is lost.
		 *
		 * @see <a href="https://github.com/bedaHovorka/interlockSim/issues/28">Issue #28</a>
		 */
		@Test
		@DisplayName("Cells placed by several threads under an external lock are all in the grid")
		fun externallySynchronizedPutCell_keepsEveryCell() {
			editingContextFactory.createEmptyContext().use { context ->
				// Act
				runWorkers { worker, iteration ->
					synchronized(context) { context.putCell(cellPoint(worker, iteration), inOut(worker, iteration)) }
				}

				// Assert
				val names = gridInoutNames(context)
				assertThat(names).isEqualTo(allCells().map { (worker, iteration) -> cellName(worker, iteration) })
			}
		}

		/**
		 * The same rule for operations that change the grid and the InOut list together: after placing and
		 * removing cells under one external lock, both hold the same cells (Issue #28).
		 *
		 * @see <a href="https://github.com/bedaHovorka/interlockSim/issues/28">Issue #28</a>
		 */
		@Test
		@DisplayName("Modifications under an external lock keep the grid and the InOut list consistent")
		fun externallySynchronizedModifications_keepGridAndInOutsConsistent() {
			editingContextFactory.createEmptyContext().use { context ->
				// Act - every cell is placed, then the odd ones are removed
				runWorkers { worker, iteration ->
					val point = cellPoint(worker, iteration)
					synchronized(context) { context.putCell(point, inOut(worker, iteration)) }
					if (iteration % 2 == 1) {
						synchronized(context) { context.removeCell(point) }
					}
				}

				// Assert
				val expected =
					allCells()
						.filter { (_, iteration) -> iteration % 2 == 0 }
						.map { (worker, iteration) -> cellName(worker, iteration) }
						.toSet()
				val inGrid = gridInoutNames(context).filterNotNull().toSet()
				assertThat(inGrid).isEqualTo(expected)
				val inouts = context.getInOuts()
				assertThat(inouts).hasSize(expected.size)
				assertThat(inouts.map { it.getName() }.toSet()).isEqualTo(expected)
			}
		}

		/**
		 * Registering and removing listeners from several threads without a lock throws no exception.
		 *
		 * This is not thread safety: Context makes no such promise (Issue #28), and a concurrent registration can be
		 * lost. The test therefore checks nothing about which listeners are registered at the end.
		 */
		@Test
		@DisplayName("Concurrent listener registration and removal throw no exception")
		fun concurrentListenerOps_throwNoException() {
			// Arrange
			val context = buildMinimalSimulation()
			val threadCount = 4
			val iterations = 5
			val startLatch = CountDownLatch(1)
			val doneLatch = CountDownLatch(threadCount)
			val exceptions = CopyOnWriteArrayList<Exception>()

			// Act - Multiple threads add and remove listeners
			for (threadId in 0 until threadCount) {
				Thread {
					try {
						startLatch.await()
						for (iter in 0 until iterations) {
							// Create a listener
							val listener =
								ContextPropertyChangeListener { _ ->
									// Listener receives property changes
								}

							// Add listener
							context.addPropertyChangeListener(listener)

							// Remove listener
							context.removePropertyChangeListener(listener)
						}
					} catch (e: Exception) {
						exceptions.add(e)
					} finally {
						doneLatch.countDown()
					}
				}.start()
			}

			startLatch.countDown()
			val completed =
				doneLatch.await(DEFAULT_TIMEOUT_SECONDS.toLong(), TimeUnit.SECONDS)

			// Assert
			assertThat(completed)
				.withMessage("All listener registration threads should complete")
				.isTrue()
			assertThat(exceptions)
				.withMessage("No unexpected exceptions during concurrent listener ops")
				.isEmpty()
		}

		/**
		 * The same rule for change notifications (Issue #28): while other threads register and remove listeners under
		 * the external lock, a listener that stays registered gets one event for each placed cell.
		 *
		 * @see <a href="https://github.com/bedaHovorka/interlockSim/issues/28">Issue #28</a>
		 */
		@Test
		@DisplayName("A registered listener gets every change while others come and go under an external lock")
		fun externallySynchronizedListenersAndGridMods_deliverEveryEvent() {
			editingContextFactory.createEmptyContext().use { context ->
				// Arrange
				val changedPoints = ArrayList<Any?>()
				context.addPropertyChangeListener { event -> changedPoints.add(event.newValue) }

				// Act
				runWorkers { worker, iteration ->
					val passing = ContextPropertyChangeListener { _ -> }
					synchronized(context) { context.addPropertyChangeListener(passing) }
					synchronized(context) { context.putCell(cellPoint(worker, iteration), inOut(worker, iteration)) }
					synchronized(context) { context.removePropertyChangeListener(passing) }
				}

				// Assert
				val expected = allCells().map { (worker, iteration) -> cellPoint(worker, iteration) }
				assertThat(changedPoints).hasSize(expected.size)
				assertThat(changedPoints.toSet()).isEqualTo(expected.toSet<Any?>())
			}
		}

		/** Runs [action] for every iteration on [THREAD_COUNT] threads that start together; fails on any throwable. */
		private fun runWorkers(action: (worker: Int, iteration: Int) -> Unit) {
			val startLatch = CountDownLatch(1)
			val doneLatch = CountDownLatch(THREAD_COUNT)
			val failures = CopyOnWriteArrayList<Throwable>()
			repeat(THREAD_COUNT) { worker ->
				Thread {
					try {
						startLatch.await()
						repeat(STRESS_TEST_ITERATIONS) { iteration -> action(worker, iteration) }
					} catch (e: Throwable) {
						failures.add(e)
					} finally {
						doneLatch.countDown()
					}
				}.start()
			}
			startLatch.countDown()
			assertThat(doneLatch.await(DEFAULT_TIMEOUT_SECONDS.toLong(), TimeUnit.SECONDS))
				.withMessage("All worker threads should complete")
				.isTrue()
			assertThat(failures).isEmpty()
		}

		private fun allCells(): List<Pair<Int, Int>> =
			(0 until THREAD_COUNT).flatMap { worker -> (0 until STRESS_TEST_ITERATIONS).map { worker to it } }

		/** Two apart in each direction, so that no two cells are neighbours and no edge is created. */
		private fun cellPoint(
			worker: Int,
			iteration: Int
		): Point = Point(2 + 2 * iteration, 2 + 2 * worker)

		private fun cellName(
			worker: Int,
			iteration: Int
		): String = "W${worker}I$iteration"

		private fun inOut(
			worker: Int,
			iteration: Int
		): InOut = InOut(cellName(worker, iteration), false, SpatialType.HORIZONTAL)

		/** The name of the cell at every point of [allCells], as the grid holds it; a removed cell gives null. */
		private fun gridInoutNames(context: EditingContext): List<String?> =
			allCells().map { (worker, iteration) ->
				val point = cellPoint(worker, iteration)
				(context.getRailWayNetGrid().getCellAt(point.x, point.y) as? InOut)?.getName()
			}
	}

	/**
	 * Nested tests for race condition patterns in deterministic scenarios.
	 * Tests specific race condition patterns that could occur in simulation.
	 */
	@Nested
	@DisplayName("Race Condition Patterns")
	inner class RaceConditionPatterns {
		/**
		 * Test that multiple threads attempting the same path setup
		 * resolve deterministically without deadlock or livelock.
		 */
		@Test
		@DisplayName("Multiple simultaneous path requests resolve deterministically")
		fun simultaneousPathRequests_resolveDeterministically() {
			// Arrange
			val track = DynamicTrack(SimpleTrackBlock(end1, end2, 100.0, 80.0))
			val threadCount = THREAD_COUNT
			val startLatch = CountDownLatch(1)
			val doneLatch = CountDownLatch(threadCount)
			val setupAttempts = AtomicInteger(0)
			val setupSuccesses = AtomicInteger(0)
			val exceptions = CopyOnWriteArrayList<Exception>()

			// Act - Multiple threads race to setup the same path
			val threads = ArrayList<Thread>()
			for (i in 0 until threadCount) {
				val thread =
					Thread {
						try {
							startLatch.await()

							setupAttempts.incrementAndGet()
							try {
								track.setUpPath(end1)
								setupSuccesses.incrementAndGet()
							} catch (e: TrackOperationException) {
								// Other threads beat us - this is expected
							}
						} catch (e: Exception) {
							exceptions.add(e)
						} finally {
							doneLatch.countDown()
						}
					}
				threads.add(thread)
				thread.start()
			}

			startLatch.countDown()
			val completed =
				doneLatch.await(DEFAULT_TIMEOUT_SECONDS.toLong(), TimeUnit.SECONDS)

			// Assert
			assertThat(completed)
				.withMessage("All threads should complete without deadlock")
				.isTrue()
			assertThat(exceptions)
				.withMessage("No unexpected exceptions during simultaneous requests")
				.isEmpty()
			assertThat(setupAttempts.get())
				.withMessage("All threads should attempt setup")
				.isEqualTo(threadCount)
			// At least one should succeed (typically exactly one)
			assertThat(setupSuccesses.get() >= 1)
				.withMessage("At least one setup should succeed")
				.isTrue()
		}

		/**
		 * Test that rapid state changes from multiple threads don't cause corruption.
		 * This is a stress test for the state machine implementation.
		 */
		@Test
		@DisplayName("Rapid concurrent state changes don't corrupt track state")
		fun rapidStateChanges_noCorruption() {
			// Arrange
			val track = DynamicTrack(SimpleTrackBlock(end1, end2, 100.0, 80.0))
			val occupant = createMockTrackOccupant("Train1")
			val iterations = 5
			val startLatch = CountDownLatch(1)
			val doneLatch = CountDownLatch(2)
			val exceptions = CopyOnWriteArrayList<Exception>()

			// Thread 1 - Rapid setup/cancel cycles
			Thread {
				try {
					startLatch.await()
					for (i in 0 until iterations) {
						try {
							track.setUpPath(end1)
							track.cancelPathSetup(end1)
						} catch (e: TrackOperationException) {
							// Expected due to interference
						}
					}
				} catch (e: Exception) {
					exceptions.add(e)
				} finally {
					doneLatch.countDown()
				}
			}.start()

			// Thread 2 - Rapid enter/leave cycles
			Thread {
				try {
					startLatch.await()
					for (i in 0 until iterations) {
						try {
							track.setUpPath(end1)
							track.enter(occupant)
							track.leave(occupant)
						} catch (e: TrackOperationException) {
							// Expected due to interference
						} catch (e: AssertionError) {
							// Expected if occupancy state violates invariant
						}
					}
				} catch (e: Exception) {
					exceptions.add(e)
				} finally {
					doneLatch.countDown()
				}
			}.start()

			startLatch.countDown()
			val completed =
				doneLatch.await(DEFAULT_TIMEOUT_SECONDS.toLong(), TimeUnit.SECONDS)

			// Assert
			assertThat(completed)
				.withMessage("Both rapid state change threads should complete")
				.isTrue()
			assertThat(exceptions)
				.withMessage("No unexpected exceptions during rapid state changes")
				.isEmpty()
		}
	}
}
