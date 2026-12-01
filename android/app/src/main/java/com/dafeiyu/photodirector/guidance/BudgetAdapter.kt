package com.dafeiyu.photodirector.guidance

/**
 * B11 / F04-K01: Truly immutable 5D resource value object using primitive Long fields.
 * Cannot be cast to MutableList or mutated in-place on JVM.
 */
data class Resource5D(
    val observations: Long,
    val distanceMm: Long,
    val durationMs: Long,
    val subjectActions: Long,
    val cloudCalls: Long,
) {
    init {
        require(
            observations >= 0L && distanceMm >= 0L && durationMs >= 0L &&
                subjectActions >= 0L && cloudCalls >= 0L
        ) { "All 5D resource values must be nonnegative" }
    }

    operator fun get(index: Int): Long = when (index) {
        0 -> observations
        1 -> distanceMm
        2 -> durationMs
        3 -> subjectActions
        4 -> cloudCalls
        else -> throw IndexOutOfBoundsException("Resource5D index out of bounds: $index")
    }

    fun toLongArray(): LongArray =
        longArrayOf(observations, distanceMm, durationMs, subjectActions, cloudCalls)

    companion object {
        val ZERO = Resource5D(0L, 0L, 0L, 0L, 0L)

        fun fromLongArray(arr: LongArray): Resource5D {
            require(arr.size == 5) { "Expected 5D resource array" }
            return Resource5D(arr[0], arr[1], arr[2], arr[3], arr[4])
        }
    }
}

enum class ReservationState {
    RESERVED,
    IN_FLIGHT,
    CANCEL_PENDING,
    SETTLED,
    CANCELLED,
}

data class BudgetReservation(
    val reservationId: String,
    val stepId: String,
    val actionKind: String,
    val cost: Resource5D,
    val epoch: Int,
    val intentId: String,
    val state: ReservationState = ReservationState.RESERVED,
    val started: Boolean = false,
)

class BudgetAdapter(
    initialBudget: LongArray,
    intentId: String,
    epoch: Int = 0,
) {
    private val initial: Resource5D = Resource5D.fromLongArray(initialBudget)
    private val settled: LongArray = LongArray(5)
    private val reservations = LinkedHashMap<String, BudgetReservation>()
    private val seenReservationIds = HashSet<String>()

    var intentId: String = intentId
        private set
    var epoch: Int = epoch
        private set
    var captureAttempted: Boolean = false
        private set
    var finalCaptureCommitted: Boolean = false
        private set
    var reconciliationRequired: Boolean = false
        private set

    fun activeReservations(): List<BudgetReservation> = reservations.values.toList()

    fun reservedTotal(): LongArray {
        val total = LongArray(5)
        for (r in reservations.values) {
            for (i in 0..4) total[i] += r.cost[i]
        }
        return total
    }

    fun overspendDeficit(): LongArray =
        LongArray(5) { i -> (settled[i] - initial[i]).coerceAtLeast(0L) }

    fun remaining(): LongArray {
        val res = reservedTotal()
        return LongArray(5) { i -> ((initial[i] - settled[i]).coerceAtLeast(0L) - res[i]).coerceAtLeast(0L) }
    }

    fun reserve(reservationId: String, stepId: String, actionKind: String, cost: LongArray): BudgetReservation {
        check(!reconciliationRequired) { "Budget reconciliation required before new reservations" }
        require(reservationId.isNotBlank() && !seenReservationIds.contains(reservationId)) {
            "Duplicate, reused, or blank reservationId"
        }
        require(actionKind == "OBSERVE" || actionKind == "CAPTURE") { "Unsupported actionKind" }
        val immutableCost = Resource5D.fromLongArray(cost)
        if (actionKind == "CAPTURE") {
            require(!finalCaptureCommitted && !captureAttempted) {
                "Final capture already attempted or committed in this round"
            }
            require(reservations.values.none { it.actionKind == "CAPTURE" }) {
                "A final capture reservation is already pending"
            }
        }
        val rem = remaining()
        require((0..4).all { i -> immutableCost[i] <= rem[i] }) { "Insufficient remaining budget" }
        val r = BudgetReservation(
            reservationId, stepId, actionKind, immutableCost, epoch, intentId,
            ReservationState.RESERVED, started = false,
        )
        reservations[reservationId] = r
        seenReservationIds.add(reservationId)
        return r
    }

    fun markInFlight(reservationId: String): BudgetReservation {
        val r = reservations[reservationId] ?: throw IllegalArgumentException("Unknown reservationId")
        require(r.state == ReservationState.RESERVED) { "Can only mark RESERVED as IN_FLIGHT" }
        val updated = r.copy(state = ReservationState.IN_FLIGHT, started = true)
        reservations[reservationId] = updated
        return updated
    }

    fun markCancelPending(reservationId: String): BudgetReservation {
        val r = reservations[reservationId] ?: throw IllegalArgumentException("Unknown reservationId")
        if (r.state == ReservationState.CANCEL_PENDING) return r
        require(r.state == ReservationState.IN_FLIGHT) { "Can only mark IN_FLIGHT as CANCEL_PENDING" }
        val updated = r.copy(state = ReservationState.CANCEL_PENDING)
        reservations[reservationId] = updated
        return updated
    }

    fun settle(reservationId: String, actualCost: LongArray? = null, succeeded: Boolean): LongArray {
        val r = reservations[reservationId] ?: throw IllegalArgumentException("Unknown reservationId")
        require(!r.started || actualCost != null) { "Started reservations require confirmed actual spend" }
        val spent = if (actualCost != null) Resource5D.fromLongArray(actualCost) else r.cost

        val otherReserved = LongArray(5)
        for ((id, other) in reservations) {
            if (id != reservationId) {
                for (i in 0..4) otherReserved[i] += other.cost[i]
            }
        }
        val newSettled = LongArray(5) { i -> Math.addExact(settled[i], spent[i]) }
        val conflict = (0..4).any { i -> newSettled[i] > initial[i] - otherReserved[i] }

        reservations.remove(reservationId)
        for (i in 0..4) settled[i] = newSettled[i]
        if (r.actionKind == "CAPTURE") {
            captureAttempted = true
            if (succeeded) finalCaptureCommitted = true
        }
        if (conflict) {
            reconciliationRequired = true
            for ((id, other) in reservations.entries.toList()) {
                if (other.state != ReservationState.CANCEL_PENDING) {
                    reservations[id] = other.copy(state = ReservationState.CANCEL_PENDING)
                }
            }
        }
        return remaining()
    }

    fun cancel(reservationId: String, confirmedZeroSpend: Boolean = false): LongArray {
        val r = reservations[reservationId] ?: throw IllegalArgumentException("Unknown reservationId")
        check(r.state != ReservationState.IN_FLIGHT) {
            "Cannot cancel IN_FLIGHT reservation without settlement"
        }
        check(!(r.state == ReservationState.CANCEL_PENDING && r.started && !confirmedZeroSpend)) {
            "Cannot delete started CANCEL_PENDING reservation without explicit confirmedZeroSpend receipt"
        }
        reservations.remove(reservationId)
        return remaining()
    }

    fun invalidateEpoch(newIntentId: String? = null, newEpoch: Int? = null): Int {
        val targetEpoch = if (newEpoch != null) {
            require(newEpoch >= epoch) { "Epoch cannot regress" }
            newEpoch
        } else {
            epoch + 1
        }
        var affected = 0
        for ((id, r) in reservations.entries.toList()) {
            when (r.state) {
                ReservationState.RESERVED -> {
                    reservations.remove(id)
                    affected += 1
                }
                ReservationState.IN_FLIGHT -> {
                    reservations[id] = r.copy(state = ReservationState.CANCEL_PENDING)
                    affected += 1
                }
                ReservationState.CANCEL_PENDING -> Unit
                else -> Unit
            }
        }
        if (newIntentId != null) intentId = newIntentId
        epoch = targetEpoch
        return affected
    }
}
