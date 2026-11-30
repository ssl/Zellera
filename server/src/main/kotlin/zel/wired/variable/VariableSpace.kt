package zel.wired.variable

import zel.wired.firing.HeldValue

/** Touched only under the room's lock, a shared box's map excepted. */
class VariableSpace(
    stored: StoredValues,
    val startedAt: Long = 0,
) {
    private val users = stored.users.mapValuesTo(HashMap()) { HashMap(it.value) }

    private val furni = stored.furni.mapValuesTo(HashMap()) { HashMap(it.value) }

    private val rooms = HashMap(stored.rooms)

    val homes = HashMap<Int, ValueHome>()

    val internalFlags = HashMap<String, MutableSet<Holder>>()

    val players = HashMap<Int, Holder>()

    val icons = HashMap<Int, Pair<Int, Long>>()

    val flights = HashMap<Int, ProjectileFlights.Flight>()

    fun furniGone(furniId: Int) {
        val holder = Holder.Furni(furniId)
        homes.values.forEach { it.values.remove(holder) }
        internalFlags.values.forEach { it.remove(holder) }
        furni.values.forEach { it.remove(furniId) }
        flights.remove(furniId)
    }

    fun boxGone(boxId: Int) {
        homes.remove(boxId)
        users.remove(boxId)
        furni.remove(boxId)
        rooms.remove(boxId)
    }

    fun loaded(
        boxId: Int,
        target: Int,
    ): Map<Holder, HeldValue> =
        when (target) {
            VariableTarget.USER -> users[boxId].orEmpty().mapKeys { Holder.Player(it.key) }
            VariableTarget.FURNI -> furni[boxId].orEmpty().mapKeys { Holder.Furni(it.key) }
            VariableTarget.GLOBAL -> rooms[boxId]?.let { mapOf<Holder, HeldValue>(Holder.Room to it) }.orEmpty()
            else -> emptyMap()
        }
}
