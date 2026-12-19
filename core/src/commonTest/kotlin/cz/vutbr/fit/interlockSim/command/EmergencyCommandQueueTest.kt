/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator
 *
 * Bedrich Hovorka
 */
package cz.vutbr.fit.interlockSim.command

import assertk.assertThat
import assertk.assertions.containsExactly
import assertk.assertions.isEmpty
import assertk.assertions.isEqualTo
import kotlin.test.Test

/**
 * The emergency queue of #1484 (command-model ADR part 1 §4, part 2 §2.6; the #1450 ruling): `post` stamps the post
 * tick P from the published tick under the queue's lock, the drain takes every post in posting order, and the
 * queue counts the posts of each cycle (the `TIMEOUT_WITH_EMERGENCY` classifier reads it).
 */
class EmergencyCommandQueueTest {
	private var published = 7L
	private val queue = EmergencyCommandQueue { published }

	private fun cancel(route: String) = LowLevelCommand.EmergencyCancel(route, ActionAuthor.LLM, 0L)

	@Test
	fun `post stamps P from the published tick and the drain returns the posts in posting order`() {
		queue.post(cancel("R1"), EmergencyCycle(cycleId = 3L, observedTick = 5L, snapshotTick = 6L))
		published = 8L
		queue.post(LowLevelCommand.EmergencyHold("T1", ActionAuthor.EMERGENCY_SYSTEM, 0L))

		val drained = queue.drain()

		assertThat(drained.map { it.postedTick }).containsExactly(7L, 8L)
		assertThat(drained.map { it.command }).containsExactly(
			cancel("R1"),
			LowLevelCommand.EmergencyHold("T1", ActionAuthor.EMERGENCY_SYSTEM, 0L)
		)
		assertThat(drained.first().cycle).isEqualTo(EmergencyCycle(3L, 5L, 6L))
		assertThat(drained.last().cycle, name = "a system post has no cycle").isEqualTo(null)
		assertThat(queue.drain(), name = "drained once").isEmpty()
	}

	@Test
	fun `the accepted posts are counted per author and kept after the drain and replayed ones are not`() {
		queue.post(cancel("R1"), EmergencyCycle(3L, 5L, 5L))
		queue.post(cancel("R2"), EmergencyCycle(3L, 5L, 5L))
		queue.post(LowLevelCommand.EmergencyHold("T1", ActionAuthor.EMERGENCY_SYSTEM, 0L))
		queue.replayPost(cancel("R3"), EmergencyCycle(4L, 6L, 6L))
		queue.drain()

		assertThat(queue.acceptedPostsBy(ActionAuthor.LLM)).isEqualTo(2L)
		assertThat(queue.acceptedPostsBy(ActionAuthor.EMERGENCY_SYSTEM)).isEqualTo(1L)
		assertThat(queue.acceptedPostsBy(ActionAuthor.OPERATOR)).isEqualTo(0L)
	}

	@Test
	fun `pendingPosts counts the queued posts and drops to zero after the drain`() {
		assertThat(queue.pendingPosts(), name = "an empty queue").isEqualTo(0)
		queue.post(cancel("R1"), EmergencyCycle(3L, 5L, 5L))
		published = 8L
		queue.post(LowLevelCommand.EmergencyHold("T1", ActionAuthor.EMERGENCY_SYSTEM, 0L))

		assertThat(queue.pendingPosts()).isEqualTo(2)

		queue.drain()

		assertThat(queue.pendingPosts(), name = "after the drain").isEqualTo(0)
	}

	@Test
	fun `a replay post takes a non-restricting command and stamps its post tick like any post`() {
		val release = LowLevelCommand.ReleaseHold("T2", ActionAuthor.LLM, 0L)
		queue.replayPost(release, EmergencyCycle(4L, 6L, 6L))
		published = 8L
		queue.post(cancel("R1"), EmergencyCycle(3L, 5L, 5L))

		val drained = queue.drain()

		assertThat(drained.map { it.command }).containsExactly(release, cancel("R1"))
		assertThat(drained.map { it.postedTick }).containsExactly(7L, 8L)
	}

	/** Issue #1624 (ruling D5): the lock-free published count of the "+E n" dock figure, beside the lock. */
	@Test
	fun `waitingPosts publishes the pending posts after posts and replay posts and the drain`() {
		assertThat(queue.waitingPosts, name = "an empty queue").isEqualTo(0)
		queue.post(cancel("R1"), EmergencyCycle(3L, 5L, 5L))
		queue.replayPost(cancel("R2"), EmergencyCycle(4L, 6L, 6L))

		assertThat(queue.waitingPosts).isEqualTo(queue.pendingPosts())
		assertThat(queue.waitingPosts).isEqualTo(2)

		queue.drain()

		assertThat(queue.waitingPosts, name = "after the drain").isEqualTo(0)
	}
}
