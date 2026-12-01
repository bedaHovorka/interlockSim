/* Brno University of Technology
 * Faculty of Information Technology
 *
 * BSc Thesis  2006/2007
 *
 * Railway Interlocking Simulator
 *
 * Bedrich Hovorka
 */
package cz.vutbr.fit.interlockSim.ports.denial

/**
 * Which permanent impossibility a `GEOMETRICALLY_IMPOSSIBLE` refusal hit (#1463 Q4). The classes are
 * described on `PathReservationService.ReservationResult.GeometricallyImpossible`. The kernel may import
 * this enum, and nothing else from this package (#1464 ruling R4.1).
 *
 * @since Issue #1464
 */
enum class GeometricReason {
	/** The route origin is not an oriented separator (a switch). */
	NON_ORIENTED_ORIGIN,

	/** The route end is not an oriented separator (a switch). */
	NON_ORIENTED_END,

	/** The START semaphore faces away from the direction of travel (Step 1.4 or the committer's G4). */
	REAR_FACING_START,

	/** The END semaphore faces away from the direction of travel (G8). */
	REAR_FACING_END,

	/** A switch of the candidate cannot be set to the position the route needs. */
	UNCONFIGURABLE_SWITCH
}
