/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator
 *
 * Bedrich Hovorka
 */
package cz.vutbr.fit.interlockSim.context.navigation

/**
 * The expiry deadline of a train's holding (Issue #1249): the simulated second at which the kernel reservation
 * expiry ([DefaultReservationExpiry], rows C1 and C2 of the command-model ADR §1b.2) acts on it when nothing else
 * happens. The clocks are per train (traffic-simulation-expert ruling on #1589, 2026-12-08), so every live route of
 * one owner has the same deadline. The YOUR ROUTES block of the V2 cycle message shows it as `expires_in_s`.
 *
 * - **C1**, an un-entered holding (the train stands on none of its blocks): its newest block registration plus the
 *   TTL, counted from the train's clock floor (a renewal or the end of a hold) at the earliest.
 * - **C2**, a train standing on part of its holding with an un-entered tail: the start of its stall clock plus the
 *   TTL, as the last loop tick saw it.
 *
 * `null` when no expiry clock runs: a hold is live on the train, it holds nothing, its stall clock has not started,
 * or it stands on a block it does not hold. This query is the kernel's clocks C1 and C2 only: the orphan sweeper's
 * clocks (C4, C5) live in `:dispatcher-agent`, and the YOUR ROUTES block shows the earlier of this deadline and the
 * sweeper's (agent-architect ruling D3 on #1249).
 *
 * A pure query: reading it changes no clock. Simulation thread only, like the expiry.
 *
 * @since Issue #1249
 */
fun interface ExpiryDeadlineQuery {
	/** The simulated second at which the kernel expiry acts on [trainId]'s holding, or `null` when no clock runs. */
	fun expiresAt(trainId: String): Double?

	companion object {
		/** No clock runs for any train: the reading of a reservation service without a kernel expiry. */
		val NONE: ExpiryDeadlineQuery = ExpiryDeadlineQuery { null }
	}
}
