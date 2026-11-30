package zel.wired.signal

import zel.db.rows
import zel.room.furni.buildpass.BuildPassRowIds
import java.util.concurrent.ConcurrentHashMap
import javax.sql.DataSource

/**
 * A known network answers from memory and refreshes in [background] once a second old, so a repeater sending every
 * tick does not query under its room's lock; only the first send of a link waits for the database.
 */
class JdbcLinkNetworks(
    private val dataSource: DataSource,
    private val background: (Runnable) -> Unit,
    private val clock: () -> Long = System::currentTimeMillis,
) : LinkNetworks {
    private val cache = ConcurrentHashMap<Int, Cached>()
    private val refreshing = ConcurrentHashMap.newKeySet<Int>()

    override fun members(rowId: Int): List<LinkMember> {
        val now = clock()
        val known = cache[rowId] ?: return query(rowId).also { cache[rowId] = Cached(now, it) }
        if (now - known.at >= CACHE_MILLIS && refreshing.add(rowId)) {
            background {
                try {
                    cache[rowId] = Cached(clock(), query(rowId))
                } finally {
                    refreshing.remove(rowId)
                }
            }
        }
        return known.members
    }

    /** After a network edit the next send reads it again. */
    fun forget(rows: Collection<Int>) {
        val gone = rows.toSet()
        cache.entries.removeIf { (id, known) -> id in gone || known.members.any { it.rowId in gone } }
    }

    /** The Link itself is always among them, network or not, so one that hears its own room keeps hearing it. */
    private fun query(rowId: Int): List<LinkMember> =
        dataSource.connection.use { c ->
            c.rows(SQL, { int(rowId) }) {
                LinkMember(
                    it.getInt("link_id"),
                    it.getInt("room_id"),
                    it.getBoolean("hears_own_room"),
                    it.getInt("row_id"),
                )
            }
        }

    private class Cached(
        val at: Long,
        val members: List<LinkMember>,
    )

    private companion object {
        const val CACHE_MILLIS = 1_000L
        const val SQL =
            "SELECT ${BuildPassRowIds.CLIENT_FACING} AS link_id, i.room_id, f.hears_own_room, i.id AS row_id " +
                "FROM wired_link_members s " +
                "JOIN wired_link_members f ON (f.network_id = s.network_id OR f.furni_id = s.furni_id) " +
                "JOIN furni i ON i.id = f.furni_id " +
                "${BuildPassRowIds.JOIN} " +
                "WHERE s.furni_id = ? AND i.room_id IS NOT NULL"
    }
}
