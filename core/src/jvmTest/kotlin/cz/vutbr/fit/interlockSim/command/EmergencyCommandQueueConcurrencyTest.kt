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
import assertk.assertions.isEmpty
import assertk.assertions.isFalse
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.test.assertFailsWith

/**
 * The post tick P of the emergency queue under concurrency (the #1450 ruling, KTL finding 1): `post` reads the
 * published tick inside the lock the drain takes, so a post the drain of tick t takes has P ∈ {t − 1, t}: D − P ≤ 1
 * holds exactly. A simulated simulation thread publishes tick t and then drains, step after step, while several
 * poster threads post as fast as they can.
 *
 * The drain loop ends on a condition, not on thread start timing (#1648): it runs at least [STEPS] ticks and until
 * at least [MIN_DRAINED_POSTS] posts are drained, so the stamp check always covers real posts even when the poster
 * threads start late under load. The interruption and cleanup contract lives in [runDrainLoop].
 */
@Timeout(60, unit = TimeUnit.SECONDS)
class EmergencyCommandQueueConcurrencyTest {
	@Volatile
	private var published = 0L

	@Test
	fun `every post drained at tick t was stamped t - 1 or t`() {
		val queue = EmergencyCommandQueue { published }
		val stop = AtomicBoolean(false)
		val posters = startPosters(queue, stop)
		val violations = mutableListOf<String>()

		runDrainLoop(queue, posters, stop, violations)

		assertThat(violations).isEmpty()
	}

	@Test
	fun `the drain loop exits on interruption and stops the posters`() {
		val queue = EmergencyCommandQueue { published }
		val stop = AtomicBoolean(false)
		val posters = startPosters(queue, stop)

		// Pre-interrupting pins the guard the #1649 review thread asked for: the loop answers the interrupt at once
		// and the `finally` reaches the posters' shutdown.
		Thread.currentThread().interrupt()
		assertFailsWith<IllegalStateException> { runDrainLoop(queue, posters, stop) }
		posters.forEach { poster ->
			assertThat(poster.isAlive, name = "poster stopped by the finally").isFalse()
		}
	}

	/**
	 * Publishes tick t and drains on the simulation thread, for at least [STEPS] ticks and until at least
	 * [MIN_DRAINED_POSTS] posts are drained, and records every stamp violation in [violations].
	 *
	 * An interruption of the test thread (what the class `@Timeout` sends) ends the loop with an
	 * [IllegalStateException]: the loop would otherwise ignore the interrupt and spin past the timeout with the
	 * posters alive. The `finally` stops [posters] through [stop], joins them and takes a last drain, whichever
	 * way the loop ends.
	 */
	private fun runDrainLoop(
		queue: EmergencyCommandQueue,
		posters: List<Thread>,
		stop: AtomicBoolean,
		violations: MutableList<String> = mutableListOf()
	) {
		try {
			var drainedPosts = 0
			var t = 0L
			while (t < STEPS || drainedPosts < MIN_DRAINED_POSTS) {
				if (Thread.interrupted()) {
					throw IllegalStateException(
						"drain loop interrupted at tick $t with $drainedPosts of $MIN_DRAINED_POSTS posts drained"
					)
				}
				t++
				published = t
				queue.drain().forEach { post ->
					drainedPosts++
					if (t - post.postedTick !in 0L..1L) violations += "P=${post.postedTick} drained at $t"
				}
			}
		} finally {
			stop.set(true)
			posters.forEach { it.join(10_000) }
			queue.drain()
		}
	}

	/** Starts [POSTERS] threads that post emergency cancels as fast as they can until [stop] turns true. */
	private fun startPosters(
		queue: EmergencyCommandQueue,
		stop: AtomicBoolean
	): List<Thread> =
		List(POSTERS) { p ->
			Thread({
				var n = 0L
				while (!stop.get()) {
					queue.post(LowLevelCommand.EmergencyCancel("R$p-${n++}", ActionAuthor.LLM, 0L))
				}
			}, "poster-$p").also { it.start() }
		}

	private companion object {
		const val POSTERS = 4
		const val STEPS = 20_000L
		const val MIN_DRAINED_POSTS = 1_000
	}
}
