package zel.wired.variable

import zel.room.Room
import zel.room.RoomScope
import zel.wired.timing.RoomPoster
import java.util.concurrent.ConcurrentHashMap

class SharedReach(
    private val poster: RoomPoster,
    private val heardBack: (scope: RoomScope, sourceBoxId: Int, Collection<VariableChange>) -> Unit = { _, _, _ -> },
    private val clock: () -> Long = System::currentTimeMillis,
    private val heard: (scope: RoomScope, sourceRoomId: Int, sourceBoxId: Int, Collection<VariableChange>) -> Unit,
) {
    private data class Source(
        val roomId: Int,
        val boxId: Int,
    )

    private data class Notice(
        val roomId: Int,
        val source: Source,
        val back: Boolean = false,
    )

    private class Waiting(
        var postedAt: Long,
    ) {
        val changes = LinkedHashMap<Holder, VariableChange>()
    }

    private val loaded = ConcurrentHashMap.newKeySet<Int>()

    private val references = ConcurrentHashMap<Room, ConcurrentHashMap<Int, Source>>()

    private val referrers = ConcurrentHashMap<Source, MutableSet<Room>>()

    private val notices = ConcurrentHashMap<Notice, Waiting>()

    fun refer(
        room: Room,
        boxId: Int,
        token: SharedToken?,
    ) {
        val source = token?.let { Source(it.roomId, it.boxId) }
        val boxes =
            if (source == null) references[room] ?: return else references.computeIfAbsent(room) { ConcurrentHashMap() }
        val before = if (source == null) boxes.remove(boxId) else boxes.put(boxId, source)
        if (before == source) return
        if (before != null && before !in boxes.values) unrefer(before, room)
        if (source == null) return
        referrers.compute(source) { _, rooms -> (rooms ?: ConcurrentHashMap.newKeySet()).apply { add(room) } }
    }

    fun load(room: Room) {
        notices.keys.removeIf { it.roomId == room.info.id }
        loaded += room.info.id
    }

    fun unload(room: Room) {
        loaded -= room.info.id
        references.remove(room)?.let { boxes -> boxes.values.toSet().forEach { unrefer(it, room) } }
        notices.keys.removeIf { it.roomId == room.info.id }
    }

    fun changed(
        sourceRoomId: Int,
        change: VariableChange,
    ) {
        val source = Source(sourceRoomId, change.boxId)
        val reached = referrers[source].orEmpty().mapTo(HashSet()) { it.info.id } - sourceRoomId
        reached.forEach { roomId -> notice(Notice(roomId, source), change) }
    }

    fun toSource(
        sourceRoomId: Int,
        change: VariableChange,
    ) = notice(Notice(sourceRoomId, Source(sourceRoomId, change.boxId), back = true), change)

    private fun unrefer(
        source: Source,
        room: Room,
    ) {
        referrers.computeIfPresent(source) { _, rooms -> rooms.apply { remove(room) }.ifEmpty { null } }
    }

    private fun notice(
        notice: Notice,
        change: VariableChange,
    ) {
        if (notice.roomId !in loaded) return
        val now = clock()
        var post = false
        notices.compute(notice) { _, held ->
            val waiting = held ?: Waiting(now).also { post = true }
            if (now - waiting.postedAt >= STUCK_AFTER_MILLIS) {
                waiting.postedAt = now
                post = true
            }
            waiting.changes.merge(change.holder, change, ::merged)
            waiting
        }
        if (post && !poster.post(notice.roomId, 0) { scope -> drain(scope, notice) }) notices.remove(notice)
    }

    private fun drain(
        scope: RoomScope,
        notice: Notice,
    ) {
        val changes = notices.remove(notice)?.changes?.values ?: return
        if (notice.back) {
            heardBack(scope, notice.source.boxId, changes)
        } else {
            heard(scope, notice.source.roomId, notice.source.boxId, changes)
        }
    }

    private fun merged(
        earlier: VariableChange,
        later: VariableChange,
    ): VariableChange {
        val type =
            when {
                earlier.type == ChangeType.CREATED && later.type != ChangeType.DELETED -> ChangeType.CREATED
                earlier.type == ChangeType.DELETED && later.type == ChangeType.CREATED -> ChangeType.VALUE_CHANGED
                else -> later.type
            }
        return later.copy(type = type, oldValue = earlier.oldValue)
    }

    private companion object {
        const val STUCK_AFTER_MILLIS = 2_000L
    }
}
