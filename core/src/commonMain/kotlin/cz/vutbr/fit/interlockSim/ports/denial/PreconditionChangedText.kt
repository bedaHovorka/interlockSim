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

import cz.vutbr.fit.interlockSim.objects.cells.RailSwitch

/**
 * The detail texts of a `PRECONDITION_CHANGED` refusal at commit (Issue #1465; Issue #1639): one builder for the
 * kernel's re-check of a planned route (`PreconditionRecheck`) and for the port's resolution of a precondition's
 * names (`RoutePreconditionResolver`). Every detail is [detail]: the tick prefix and one of the tails below.
 *
 * The V1 dispatcher reads the whole detail. A V2 outcome line drops the prefix ([tailOf]) to stay within its token
 * caps (ADR part 2 §2.3); a line names no tick anyway, as a stale refusal does not.
 *
 * @since Issue #1639
 */
object PreconditionChangedText {
	private val PREFIX = Regex("""^Precondition changed between tick -?\d+ and tick -?\d+: """)

	/** The whole detail: the plan's snapshot tick [n], the drain tick [d] and [tail], what changed. */
	fun detail(
		n: Long,
		d: Long,
		tail: String
	): String = "Precondition changed between tick $n and tick $d: $tail"

	/** The tail of [detail], without the tick prefix; any other text as it is. */
	fun tailOf(detail: String): String = detail.replaceFirst(PREFIX, "")

	/** The kernel's origin check: the route's start is no longer next to [trainId]. */
	fun originNotContiguous(
		fromName: String,
		trainId: String
	): String = "route origin '$fromName' is no longer contiguous with train '$trainId'"

	/** A reroute's replacement needs [sectionId], which the approach lock of the released route still keeps. */
	fun approachLock(sectionId: String): String = "section $sectionId stays in the approach lock of the released route"

	/** [sectionId] is held by train [holder]. */
	fun sectionHeld(
		sectionId: String,
		holder: String?
	): String = "section $sectionId is held by train '$holder'"

	/** [switchName] is claimed by train [owner] in [held]; the route needs [required]. */
	fun switchClaimed(
		switchName: String,
		owner: String?,
		held: RailSwitch.Conf,
		required: RailSwitch.Conf
	): String = "switch $switchName is claimed by train '$owner' in $held; the route needs $required"

	/** [switchName] is locked in [held]; the route needs [required]. */
	fun switchLocked(
		switchName: String,
		held: RailSwitch.Conf,
		required: RailSwitch.Conf
	): String = "switch $switchName is locked in $held; the route needs $required"

	/** The planned sections of [routeKey] (`null`: a through route) are no live route from [fromName] to [toName]. */
	fun notARoute(
		routeKey: String?,
		fromName: String,
		toName: String
	): String = "planned route ${routeKey ?: "(through route)"} is not a route from '$fromName' to '$toName'"

	/** The precondition's origin [preconditionFrom] is not the request's origin [requestFrom]. */
	fun originDiffers(
		preconditionFrom: String,
		requestFrom: String
	): String = "precondition origin '$preconditionFrom' differs from the request origin '$requestFrom'"

	/** No block has the section id [sectionId]. */
	fun unknownSection(sectionId: String): String = "section id $sectionId is unknown"

	/** No switch has the name [switchName]. */
	fun unknownSwitch(switchName: String): String = "switch $switchName is unknown"
}
