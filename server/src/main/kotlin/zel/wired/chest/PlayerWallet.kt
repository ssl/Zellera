package zel.wired.chest

interface PlayerWallet {
    fun payUpgrade(
        playerId: Int,
        rowId: Int,
        chest: ChestRecord,
        cost: Int,
        creditsShown: () -> Unit,
    ): Boolean
}
