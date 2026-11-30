package zel.room.unit.pet

import zel.game.items.Item
import zel.game.pets.HorsePet
import zel.game.players.Player
import zel.protocol.generated.PetFigureUpdateOut
import zel.protocol.generated.PetFigureUpdateOutCodec
import zel.room.RoomScope
import zel.room.RoomWrites
import zel.room.tick.Audience
import zel.room.tick.Lane
import zel.room.unit.pet.PetStore.HorseLook

class HorseCare(
    private val pets: RoomPets,
    private val store: PetStore,
    private val writes: RoomWrites,
    private val inRoom: (Int, (RoomScope) -> Unit) -> Unit,
) {
    fun use(
        scope: RoomScope,
        playerId: Int,
        petId: Int,
        item: Item,
    ): (() -> Unit)? {
        val (placed, horse) = ownHorse(scope, petId, playerId) ?: return null
        val before = lookOf(horse)
        val look = HorseGrooming.groomed(before, item.params, item.id) ?: return null
        return {
            restyle(scope, placed, horse, look)
            if (look.saddle && !before.saddle) saddle(scope, horse, playerId, item) else groom(scope, look)
        }
    }

    fun showRiding(
        scope: RoomScope,
        placed: RoomPet,
    ) {
        val horse = placed.pet as? HorsePet ?: return
        showFigure(scope, placed, horse, lookOf(horse))
    }

    fun removeSaddle(
        scope: RoomScope,
        player: Player,
        petId: Int,
    ) {
        val (placed, horse) = ownHorse(scope, petId, player.profile.id) ?: return
        val look = lookOf(horse).takeIf { it.saddle } ?: return
        val saddle = pets.host.saddle(look.saddleDefinitionId) ?: return
        restyle(scope, placed, horse, look.copy(saddle = false))
        val playerId = player.profile.id
        val roomId = scope.room.info.id
        writes.write(
            roomId,
            Runnable {
                val paid =
                    store.unsaddle(horse.id, playerId, look.saddleDefinitionId, roomId) { connection ->
                        pets.host.newFurni(connection, playerId, saddle)
                    }
                if (paid != null) player.inventory.furni.deliver(paid) else resync(roomId, horse)
            },
        )
    }

    fun letRiders(
        scope: RoomScope,
        horse: HorsePet,
    ) {
        val roomId = scope.room.info.id
        val open = horse.openToRiders
        writes.write(roomId, Runnable { store.letRiders(horse.id, open, roomId) })
    }

    private fun groom(
        scope: RoomScope,
        look: HorseLook,
    ) {
        val roomId = scope.room.info.id
        writes.write(roomId, Runnable { store.groom(look, roomId) })
    }

    private fun saddle(
        scope: RoomScope,
        horse: HorsePet,
        playerId: Int,
        item: Item,
    ) {
        val roomId = scope.room.info.id
        writes.write(
            roomId,
            Runnable {
                if (store.saddle(horse.id, playerId, item.id, roomId)) return@Runnable
                store
                    .create { connection -> pets.host.newFurni(connection, playerId, item) }
                    ?.let { refund -> pets.host.player(playerId)?.let { it.inventory.furni.deliver(refund) } }
                resync(roomId, horse)
            },
        )
    }

    private fun resync(
        roomId: Int,
        horse: HorsePet,
    ) {
        val stored = store.saddleOf(horse.id) ?: return
        inRoom(roomId) { scope ->
            horse.saddled = stored > 0
            if (stored > 0) horse.saddleDefinitionId = stored
            pets.byId(scope, horse.id)?.takeIf { it.pet === horse }?.let { showFigure(scope, it, horse, lookOf(horse)) }
        }
    }

    private fun ownHorse(
        scope: RoomScope,
        petId: Int,
        ownerId: Int,
    ): Pair<RoomPet, HorsePet>? {
        val placed = pets.byId(scope, petId) ?: return null
        val horse = placed.pet as? HorsePet ?: return null
        return if (horse.userId == ownerId) placed to horse else null
    }

    private fun lookOf(horse: HorsePet) =
        HorseLook(
            id = horse.id,
            palette = horse.race,
            hairStyle = horse.mane.style,
            hairColor = horse.mane.tint,
            saddle = horse.saddled,
            anyoneRides = horse.openToRiders,
            saddleDefinitionId = horse.saddleDefinitionId,
        )

    private fun restyle(
        scope: RoomScope,
        placed: RoomPet,
        horse: HorsePet,
        look: HorseLook,
    ) {
        horse.race = look.palette
        horse.mane = HorsePet.Mane(look.hairStyle, look.hairColor)
        horse.saddled = look.saddle
        horse.saddleDefinitionId = look.saddleDefinitionId
        showFigure(scope, placed, horse, look)
    }

    private fun showFigure(
        scope: RoomScope,
        placed: RoomPet,
        horse: HorsePet,
        look: HorseLook,
    ) {
        val hair = listOf(MANE, TAIL).map { PetFigureUpdateOut.List1Item(it, look.hairStyle, look.hairColor) }
        val saddle =
            if (look.saddle) listOf(PetFigureUpdateOut.List1Item(SADDLE, horse.saddleFigurePart, 0)) else emptyList()
        val figure =
            PetFigureUpdateOut(
                int1 = placed.unitIndex,
                int2 = look.id,
                int3 = horse.kind?.type ?: -1,
                int4 = look.palette,
                string1 = horse.figureColor,
                int5 = HorsePet.breedOfCoat(look.palette),
                list1 = hair + saddle,
                boolean1 = look.saddle,
                boolean2 = placed.rider != null,
            )
        scope.out.send(Lane.Now, Audience.Room, PetFigureUpdateOutCodec, figure)
    }

    private companion object {
        const val MANE = 2
        const val TAIL = 3
        const val SADDLE = 4
    }
}
