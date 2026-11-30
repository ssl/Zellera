package zel.wired.chest

import org.slf4j.Logger
import org.slf4j.LoggerFactory
import zel.core.Configuration
import zel.core.rules.rules
import zel.db.first
import zel.db.write
import zel.game.achievements.GameEvents
import zel.game.earnings.WiredCreditEarnings
import zel.game.economy.BalanceChange
import zel.game.economy.EconomyLedger
import zel.game.economy.LedgerEntry
import zel.game.items.Item
import zel.game.items.ItemServices
import zel.game.items.Items
import zel.game.items.OwnedFurni
import zel.game.items.ProductKind
import zel.game.players.Player
import zel.game.players.WalletWrites
import zel.game.players.inventory.FurniStash
import zel.net.clients.ClientConnections
import zel.protocol.generated.ActivityPointNotificationOut
import zel.protocol.generated.ActivityPointNotificationOutCodec
import zel.protocol.generated.FurniListAddOrUpdateOut
import zel.protocol.generated.FurniListAddOrUpdateOutCodec
import zel.protocol.generated.FurniListInvalidateOut
import zel.protocol.generated.FurniListInvalidateOutCodec
import zel.protocol.generated.OutgoingCodec
import zel.protocol.generated.UnseenItemsOut
import zel.protocol.generated.UnseenItemsOutCodec
import zel.protocol.outgoing.inventory.InventoryFurni
import zel.protocol.outgoing.users.UserCredits
import zel.room.RoomScope
import zel.wired.store.WiredWriter
import zel.wired.timing.RoomPoster
import java.sql.Connection
import java.sql.SQLException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

@Suppress("LongParameterList") // the server services a chest reaches
class GameChests(
    private val clients: ClientConnections,
    private val config: Configuration,
    private val store: ChestStore,
    private val writer: WiredWriter,
    private val items: () -> ItemServices?,
    private val earnings: () -> WiredCreditEarnings?,
    private val progress: (Int, String, Int) -> Unit,
    private val poster: RoomPoster,
    private val filterText: (Int, String) -> String = { _, text -> text },
    private val later: (playerId: Int, job: Runnable) -> Unit = { _, job -> job.run() },
) : ChestHost {
    private class OnTable(
        val item: OwnedFurni,
        val from: FurniStash,
    )

    private val onTables = ConcurrentHashMap<Int, OnTable>()
    private val turns = AtomicLong()
    private val queuedUpTo = ConcurrentHashMap<Int, Long>()
    private val failedUpTo = ConcurrentHashMap<Int, Long>()
    private val stale = ConcurrentHashMap.newKeySet<Int>()

    override fun isOnline(playerId: Int): Boolean = clients.onlinePlayer(playerId) != null

    override fun name(playerId: Int): String =
        clients
            .onlinePlayer(playerId)
            ?.profile
            ?.name
            .orEmpty()

    override fun announceEarning(
        playerId: Int,
        category: Int,
    ) {
        earnings()?.announce(playerId, category)
    }

    override fun mayTrade(playerId: Int): Boolean =
        rules.trading &&
            (
                clients
                    .onlinePlayer(playerId)
                    ?.stats
                    ?.standing
                    ?.mayTrade() ?: store.mayTrade(playerId)
            )

    override fun offered(
        playerId: Int,
        itemId: Int,
    ): OfferedFurni? {
        val item = inventory(playerId)?.get(itemId) ?: return null
        val base = item.definition
        val entry = InventoryFurni.entry(item)
        return OfferedFurni(
            id = item.id,
            definitionId = base.id,
            spriteId = base.spriteId,
            wall = base.type == ProductKind.WALL_FURNI,
            name = base.name,
            state = item.state,
            limitedTotal = item.editionSize,
            limitedNumber = item.editionNumber,
            tradable = base.canTrade,
            stuff = entry.stuffData,
            category = entry.category,
            extra = entry.floorExtra ?: 0,
        )
    }

    override fun take(
        playerId: Int,
        itemId: Int,
    ): Boolean {
        val inventory = inventory(playerId) ?: return false
        val item = inventory.takeOut(itemId) ?: return false
        onTables[item.id] = OnTable(item, inventory)
        return true
    }

    override fun putBack(
        playerId: Int,
        itemIds: List<Int>,
    ) {
        val inventory = inventory(playerId)
        itemIds.forEach { id -> onTables.remove(id)?.takeIf { it.from === inventory }?.let { inventory?.put(it.item) } }
    }

    override fun refreshInventory(playerId: Int) = send(playerId, FurniListInvalidateOutCodec, FurniListInvalidateOut)

    override fun settle(
        roomId: Int,
        settlement: ChestSettlement,
        settled: (RoomScope, ChestSettlement.Outcome) -> Unit,
    ) {
        val chestIds = settlement.chests.map { it.rowId }.distinct()
        val turn = turns.incrementAndGet()
        chestIds.forEach { queuedUpTo.merge(it, turn, ::maxOf) }
        writer.write(
            roomId,
            Runnable {
                val afterFailure = chestIds.any { (failedUpTo[it] ?: 0) >= turn }
                val written = if (afterFailure) null else written(settlement)
                if (written == null) {
                    chestIds.forEach { id -> queuedUpTo[id]?.let { last -> failedUpTo.merge(id, last, ::maxOf) } }
                    stale += chestIds
                    putBackPaid(settlement)
                } else {
                    parked(settlement)
                    deliver(written.created)
                    paidOut(settlement, written.purses)
                }
                val behind = chestIds.filter { it in stale }
                val drained = chestIds.filter { id -> drained(id, turn) }
                val stored = stored(behind.filter { it in drained })
                poster.post(roomId, 0) { scope ->
                    val current = stored.filterKeys { queuedUpTo[it] == null }
                    stale -= current.keys
                    settled(scope, ChestSettlement.Outcome(written != null, current))
                }
            },
        )
    }

    private fun drained(
        chestId: Int,
        turn: Long,
    ): Boolean {
        val last = queuedUpTo.remove(chestId, turn)
        if (last) failedUpTo.remove(chestId)
        return last
    }

    private fun stored(chestIds: List<Int>): Map<Int, ChestSettlement.Stored> =
        try {
            chestIds.associateWith { id ->
                store.chest(id)?.let { ChestSettlement.Stored(it.credits, it.furni) }
                    ?: ChestSettlement.Stored(0, emptyList())
            }
        } catch (e: SQLException) {
            log.error("stored contents of chests {} could not be read", chestIds, e)
            emptyMap()
        }

    /** Holds the online receivers' wallets lowest id first; null, logged, on failure. */
    @Suppress("TooGenericExceptionCaught") // whatever stops the write, nothing of the move stands
    private fun written(settlement: ChestSettlement): ChestSettlement.Written<OwnedFurni>? {
        val wallets =
            settlement.payouts
                .filter { it.category == WiredCreditEarnings.PURSE }
                .map { it.playerId }
                .distinct()
                .sorted()
                .mapNotNull(clients::onlinePlayer)
        return try {
            underWallets(wallets) {
                store.settle(settlement, ::newFurni).also { written ->
                    wallets.forEach { player ->
                        written.purses[player.profile.id]?.let {
                            WalletWrites.publish(player, EconomyLedger.CREDITS, it)
                        }
                    }
                }
            }
        } catch (e: Exception) {
            log.error("chest move of transactions {} could not be saved", settlement.rows.map { it.id }, e)
            null
        }
    }

    private fun <T> underWallets(
        players: List<Player>,
        work: () -> T,
    ): T =
        if (players.isEmpty()) {
            work()
        } else {
            WalletWrites.locked(players.first()) { underWallets(players.drop(1), work) }
        }

    private fun putBackPaid(settlement: ChestSettlement) {
        if (settlement.paid.isEmpty()) return
        putBack(settlement.payerId, settlement.paid)
        refreshInventory(settlement.payerId)
    }

    private fun parked(settlement: ChestSettlement) {
        val inventory = inventory(settlement.payerId)
        val elsewhere = settlement.paid.mapNotNull(onTables::remove).filter { it.from !== inventory }
        if (inventory == null || elsewhere.isEmpty()) return
        elsewhere.forEach { inventory.remove(it.item.id) }
        refreshInventory(settlement.payerId)
    }

    private fun paidOut(
        settlement: ChestSettlement,
        purses: Map<Int, Int>,
    ) {
        purses.keys.forEach { playerId ->
            clients.onlinePlayer(playerId)?.let { player -> player.client?.send(UserCredits(player)) }
        }
        settlement.payouts
            .filter { it.category != WiredCreditEarnings.PURSE && !it.announced }
            .forEach { earnings()?.announce(it.playerId, it.category) }
    }

    private fun newFurni(
        connection: Connection,
        playerId: Int,
        stored: StoredFurni,
    ): OwnedFurni? {
        val manager = items()?.items() ?: return null
        if (stored.furniId > 0) {
            return kept(connection, manager, playerId, stored.furniId)
                ?: throw SQLException("furni ${stored.furniId} taken from a chest is no longer the chest's")
        }
        return manager.newFurni(
            connection,
            playerId,
            manager.getItem(stored.definitionId),
            stored.limitedTotal,
            stored.limitedNumber,
            stored.state,
        )
    }

    private fun kept(
        connection: Connection,
        manager: Items,
        playerId: Int,
        furniId: Int,
    ): OwnedFurni? {
        val claimed =
            connection.write(CLAIM_KEPT) {
                int(playerId)
                int(furniId)
            } == 1
        return if (claimed) connection.first(KEPT_ROW, { int(furniId) }, manager::readFurni) else null
    }

    private fun deliver(created: List<Pair<Int, OwnedFurni>>) {
        created.groupBy({ it.first }, { it.second }).forEach { (playerId, furni) ->
            val inventory = inventory(playerId) ?: return@forEach
            inventory.putAll(furni)
            val entries = furni.map(::entry)
            send(playerId, FurniListAddOrUpdateOutCodec, FurniListAddOrUpdateOut(entries))
            val seen = UnseenItemsOut.CategoriesItem(UNSEEN_FURNI, entries.map { it.stripId })
            send(playerId, UnseenItemsOutCodec, UnseenItemsOut(listOf(seen)))
        }
    }

    private fun entry(item: OwnedFurni): FurniListAddOrUpdateOut.ItemsItem {
        val e = InventoryFurni.entry(item)
        return FurniListAddOrUpdateOut.ItemsItem(
            stripId = e.stripId,
            type = e.type,
            itemId = e.itemId,
            spriteId = e.spriteId,
            category = e.category,
            stuffData = e.stuffData,
            recyclable = e.recyclable,
            tradable = e.tradable,
            groupable = e.groupable,
            sellable = e.sellable,
            secondsToExpiration = InventoryFurni.NEVER_EXPIRES,
            rentPeriodStarted = false,
            roomId = NOT_IN_ROOM,
            floorExtras =
                e.floorExtra?.let { FurniListAddOrUpdateOut.ItemsItem.FloorExtras.Then("", it) }
                    ?: FurniListAddOrUpdateOut.ItemsItem.FloorExtras.Else,
        )
    }

    override fun progress(
        playerId: Int,
        achievement: String,
        amount: Int,
    ) = progress.invoke(playerId, achievement, amount)

    override fun furniChestsInUse(
        playerId: Int,
        count: Int,
    ) {
        val player = clients.onlinePlayer(playerId) ?: return
        val achievements = player.services.game.achievements ?: return
        later(playerId) {
            for (achievement in achievements.forEvent(GameEvents.CHEST_ORGANIZED)) {
                val shown = maxOf(0, player.stats.progressOf(achievement))
                if (count > shown) achievements.progress(player, achievement, count - shown)
            }
        }
    }

    override fun definition(
        wall: Boolean,
        spriteId: Int,
    ): Item? {
        val type = if (wall) ProductKind.WALL_FURNI else ProductKind.FLOOR_FURNI
        return items()
            ?.items()
            ?.getItems()
            ?.values
            ?.firstOrNull { it.spriteId == spriteId && it.type == type }
    }

    override fun spriteOf(baseId: Int): Int = items()?.items()?.getItem(baseId)?.spriteId ?: baseId

    override fun isWall(baseId: Int): Boolean = items()?.items()?.getItem(baseId)?.type == ProductKind.WALL_FURNI

    override fun payUpgrade(
        playerId: Int,
        rowId: Int,
        chest: ChestRecord,
        cost: Int,
        creditsShown: () -> Unit,
    ): Boolean {
        val player = clients.onlinePlayer(playerId) ?: return false
        return WalletWrites.locked(player) {
            val profile = player.profile
            if (profile.credits < cost || profile.balance(EconomyLedger.PREMIUM) < cost) return@locked false
            val debits =
                listOf(EconomyLedger.CREDITS, EconomyLedger.PREMIUM).map { currency ->
                    LedgerEntry(LedgerEntry.newKey("chest-upgrade:$playerId"), playerId, currency, -cost, UPGRADE_CAUSE)
                }
            val (credits, premium) = upgraded(rowId, chest, debits) ?: return@locked false
            WalletWrites.publish(player, EconomyLedger.CREDITS, credits.after)
            player.client?.send(UserCredits(player))
            creditsShown()
            WalletWrites.publish(player, EconomyLedger.PREMIUM, premium.after)
            val points = ActivityPointNotificationOut(premium.after, premium.amount, EconomyLedger.PREMIUM)
            player.client?.send(ActivityPointNotificationOutCodec, points)
            true
        }
    }

    private fun upgraded(
        rowId: Int,
        chest: ChestRecord,
        debits: List<LedgerEntry>,
    ): List<BalanceChange>? =
        try {
            store.upgrade(rowId, chest, debits)
        } catch (e: SQLException) {
            log.error("upgrade of chest {} could not be saved", rowId, e)
            null
        }

    override fun <T> send(
        playerId: Int,
        codec: OutgoingCodec<T>,
        message: T,
    ) {
        clients.onlinePlayer(playerId)?.client?.send(codec, message)
    }

    override fun filtered(
        playerId: Int,
        text: String,
    ): String = filterText(playerId, text)

    override fun starterTexts(): Pair<String, String> =
        config.getValue(STARTER_NAME, "") to config.getValue(STARTER_DESCRIPTION, "")

    private fun inventory(playerId: Int): FurniStash? {
        val player = clients.onlinePlayer(playerId) ?: return null
        return try {
            player.inventory.furni
        } catch (notLoaded: IllegalStateException) {
            log.warn("chest furni of player {} skip an inventory that is not loaded", playerId, notLoaded)
            null
        }
    }

    private companion object {
        val log: Logger = LoggerFactory.getLogger(GameChests::class.java)
        const val NOT_IN_ROOM = -1
        const val UNSEEN_FURNI = 1
        const val UPGRADE_CAUSE = "wired.chest.upgrade"
        const val STARTER_NAME = "wired.chest.starter.name"
        const val STARTER_DESCRIPTION = "wired.chest.starter.description"
        const val CLAIM_KEPT =
            "UPDATE furni SET player_id = ? WHERE id = ? AND player_id IS NULL AND room_id IS NULL" +
                " AND NOT EXISTS (SELECT 1 FROM marketplace_listings l WHERE l.furni_id = furni.id AND l.state <> 2)"
        const val KEPT_ROW = "SELECT * FROM furni WHERE id = ?"
    }
}
