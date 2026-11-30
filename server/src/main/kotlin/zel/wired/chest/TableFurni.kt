package zel.wired.chest

import zel.room.RoomScope

interface TableFurni {
    fun offered(
        playerId: Int,
        itemId: Int,
    ): OfferedFurni?

    fun take(
        playerId: Int,
        itemId: Int,
    ): Boolean

    fun putBack(
        playerId: Int,
        itemIds: List<Int>,
    )

    fun refreshInventory(playerId: Int)

    fun settle(
        roomId: Int,
        settlement: ChestSettlement,
        settled: (RoomScope, ChestSettlement.Outcome) -> Unit,
    )
}
