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
import assertk.assertions.isEqualTo
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * The post tick P of the emergency queue under concurrency (the #1450 ruling, KTL finding 1): `post` reads the
 * published tick inside the lock the drain takes, so a post the drain of tick t takes has P ∈ {t − 1, t}: D − P ≤ 1
 * holds exactly. A simulated simulation thread publishes tick t and then drains, step after step, while several
 * poster threads post as fast as they can.
 *
 * The drain loop ends on a condition, not on thread start timing (#1648): it runs at least [STEPS] ticks and until
 * at least [MIN_DRAINED_POSTS] posts are drained, so the stamp check always covers real posts even when the poster
 * threads start late under load. The class `@Timeout` is the deadlock guard.
 */
@Timeout(60, unit = TimeUnit.SECONDS)
class EmergencyCommandQueueConcurrencyTest {
	@Volatile
	private var published = 0L

	@Test
	fun `every post drained at tick t was stamped t - 1 or t`() {
		val queue = EmergencyCommandQueue { published }
		val stop = AtomicBoolean(false)
		val posters =
			List(POSTERS) { p ->
				Thread({
					var n = 0L
					while (!stop.get()) {
						queue.post(LowLevelCommand.EmergencyCancel("R$p-${n++}", ActionAuthor.LLM, 0L))
					}
				}, "poster-$p").also { it.start() }
			}
		val violations = mutableListOf<String>()
		var drainedPosts = 0
		var t = 0L
		while (t < STEPS || drainedPosts < MIN_DRAINED_POSTS) {
			t++
			published = t
			queue.drain().forEach { post ->
				drainedPosts++
				if (t - post.postedTick !in 0L..1L) violations += "P=${post.postedTick} drained at $t"
			}
		}
		stop.set(true)
		posters.forEach { it.join(10_000) }
		queue.drain()

		assertThat(violations).isEmpty()
		assertThat(drainedPosts >= MIN_DRAINED_POSTS, name = "posts drained").isEqualTo(true)
	}

	private companion object {
		const val POSTERS = 4
		const val STEPS = 20_000L
		const val MIN_DRAINED_POSTS = 1_000
	}
}
