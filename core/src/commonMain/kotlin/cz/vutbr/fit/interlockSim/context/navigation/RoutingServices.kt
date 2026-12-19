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
 * Groups the routing/navigation services available to the simulation environment.
 *
 * Previously these accessors were flattened directly onto
 * [cz.vutbr.fit.interlockSim.context.SimulationEnvironment], causing it to grow into a
 * kitchen-sink facade (Interface Segregation concern, Issue #153). Segregating the routing
 * accessors behind this focused sub-interface keeps [SimulationEnvironment] cohesive: callers
 * reach routing via the single [SimulationEnvironment.getRoutingServices] accessor.
 *
 * ## Services
 *
 * - [getTopologyNavigator] - Static topology navigation (no dynamic-state dependency)
 * - [getPathReservationService] - Atomic path reservation with train ownership tracking
 * - [getReservationTargetQuery] - Read-only next-target candidate query (reservation capability, Issue #970)
 * - [getReservationExpiry] - Kernel-side reservation expiry trigger (Issue #1174)
 * - [getContentionQuery] - Read-only view of the open contentions and blocked time (Issue #1305)
 * - [getExpiryTotalsQuery] - Read-only view of the reservation expiry's own totals (Issue #1360)
 * - [getRouteRenewalStep] - The route renewal step, read for its run figures (Issue #1589)
 * - [getTrainNavigationService] - Train-specific navigation over RESERVED paths only
 *
 * @see cz.vutbr.fit.interlockSim.context.SimulationEnvironment.getRoutingServices
 * @since Issue #651 (routing accessor segregation)
 */
interface RoutingServices {
	/**
	 * Get topology navigator for pure topology navigation (no state dependencies).
	 *
	 * The TopologyNavigator provides static graph traversal without any dependency on
	 * dynamic state (block reservations, occupancy, etc.). Use this for finding the next
	 * track section based purely on network topology.
	 *
	 * ## Use Cases
	 *
	 * - InOutWorker finding initial track section from InOut
	 * - Network validation and connectivity analysis
	 * - Editor features requiring topology queries
	 *
	 * @return TopologyNavigator instance for this simulation context
	 * @see TopologyNavigator
	 * @since Issue #296 Phase 5 (InOutWorker dependency)
	 */
	fun getTopologyNavigator(): TopologyNavigator

	/**
	 * Get path reservation service for dispatcher/interlocking path reservation.
	 *
	 * The PathReservationService provides atomic path reservation with train ownership
	 * tracking. Used by dispatchers and interlocking logic to reserve paths before
	 * trains enter the network.
	 *
	 * ## Use Cases
	 *
	 * - InOutWorker reserves path for incoming train
	 * - Interlocking reserves continuation path when train approaches semaphore
	 * - Dispatcher pre-reserves paths for scheduled trains
	 *
	 * @return PathReservationService instance for this simulation context
	 * @see PathReservationService
	 * @since Issue #296 (ShuntingLoop refactoring)
	 */
	fun getPathReservationService(): PathReservationService

	/**
	 * Get the read-only reservation-target capability for dispatcher target choice.
	 *
	 * [ReservationTargetQuery] is deliberately **not** a superinterface of
	 * [PathReservationService]: adding an abstract method to it would force every
	 * implementer to grow the candidate-query machinery, so the capability is exposed
	 * here instead (Issue #970 review). Implementations serve both interfaces from the
	 * same instance.
	 *
	 * @return ReservationTargetQuery instance for this simulation context
	 * @see ReservationTargetQuery
	 * @since Issue #970
	 */
	fun getReservationTargetQuery(): ReservationTargetQuery

	/**
	 * Get the kernel-side reservation expiry trigger (Issue #1174) alone, for a caller that must not
	 * hold the whole [PathReservationService] -- `ShuntingLoop`, which deliberately holds no
	 * reservation handle (Issue #1152). Served by the same instance as [getPathReservationService],
	 * whose superinterface it is, so an implementation need not override it.
	 *
	 * @return the ReservationExpiry of this simulation context's reservation service
	 * @see ReservationExpiry
	 * @since Issue #1174
	 */
	fun getReservationExpiry(): ReservationExpiry = getPathReservationService()

	/**
	 * Get the read-only contention view (Issue #1305, Goal 6 SP7) alone, for a reader that must not
	 * hold the whole [PathReservationService] -- the metrics service, which only records and never
	 * chooses a route (the single-entry discipline of Issue #1152). Served by the same instance as
	 * [getPathReservationService], whose superinterface it is, so an implementation need not override it.
	 *
	 * @return the ContentionQuery of this simulation context's reservation service
	 * @see ContentionQuery
	 * @since Issue #1305 (Goal 6 SP7)
	 */
	fun getContentionQuery(): ContentionQuery = getPathReservationService()

	/**
	 * Get the read-only view of the reservation expiry's own totals (Issue #1360) alone, for the run-end
	 * metrics, which must not hold the whole [PathReservationService] (Issue #1152). Served by the same
	 * instance as [getPathReservationService], whose superinterface it is, so an implementation need not
	 * override it.
	 *
	 * @return the ExpiryTotalsQuery of this simulation context's reservation service
	 * @see ExpiryTotalsQuery
	 * @since Issue #1360
	 */
	fun getExpiryTotalsQuery(): ExpiryTotalsQuery = getPathReservationService()

	/**
	 * Get the route renewal step (Issue #1589) alone, for the run-end metrics, which read only its renewal figures
	 * ([RouteRenewalStep.routeRenewalTotals]) and must not hold the whole [PathReservationService] (Issue #1152).
	 * Served by the same instance as [getPathReservationService], whose superinterface it is.
	 *
	 * @return the RouteRenewalStep of this simulation context's reservation service
	 * @since Issue #1589
	 */
	fun getRouteRenewalStep(): RouteRenewalStep = getPathReservationService()

	/**
	 * Get the held-signal marks (Issue #1484) alone, for the train-lifecycle port and the proceed writers outside
	 * the kernel (the actuator, the legacy path set-up). Served by the same instance as [getPathReservationService],
	 * whose ledger holds the marks, so an implementation need not override it. A reservation service that keeps no
	 * marks (a test double) gets [HeldSignalMarks.NONE], which gates nothing, as `DefaultNetworkActuatorPort` does.
	 *
	 * @return the HeldSignalMarks of this simulation context's reservation service
	 * @see HeldSignalMarks
	 * @since Issue #1484
	 */
	fun getHeldSignalMarks(): HeldSignalMarks = getPathReservationService() as? HeldSignalMarks ?: HeldSignalMarks.NONE

	/**
	 * Get the expiry deadline of a train's holding (Issue #1249): when the kernel reservation expiry acts on it. Served
	 * by the same instance as [getPathReservationService]; a reservation service without a kernel expiry (a test
	 * double) gets [ExpiryDeadlineQuery.NONE], which reports no running clock.
	 *
	 * @return the ExpiryDeadlineQuery of this simulation context's reservation service
	 * @since Issue #1249
	 */
	fun getExpiryDeadlineQuery(): ExpiryDeadlineQuery =
		getPathReservationService() as? ExpiryDeadlineQuery ?: ExpiryDeadlineQuery.NONE

	/**
	 * Get the expiry clocks seam (Issue #1484): the per-context [ExpiryClocks] that a live hold freezes and a
	 * renewal restarts. The same instance the context's reservation expiry reads.
	 *
	 * @return the ExpiryClocks of this simulation context
	 * @since Issue #1484
	 */
	fun getExpiryClocks(): ExpiryClocks

	/**
	 * Get train navigation service for train-specific path following.
	 *
	 * The TrainNavigationService provides train-specific path navigation that validates
	 * block ownership. It only returns paths through blocks RESERVED for the specific train.
	 *
	 * ## Use Cases
	 *
	 * - Train requests path to next semaphore (only through owned blocks)
	 * - Train waits when blocks are reserved for different train
	 * - Train resumes when path becomes available
	 *
	 * @return TrainNavigationService instance for this simulation context
	 * @see TrainNavigationService
	 * @since Issue #295 (Phase 3 of Issue #292)
	 */
	fun getTrainNavigationService(): TrainNavigationService
}
