package zel.room.unit.pet

import org.slf4j.Logger
import org.slf4j.LoggerFactory
import zel.db.Params
import zel.db.Sql
import zel.db.allOrNothing
import zel.db.orFallback
import zel.db.write
import zel.game.pets.Pet
import zel.game.pets.PetRows
import zel.room.map.Point
import java.sql.Connection
import java.sql.ResultSet
import javax.sql.DataSource

class PetStore(
    private val dataSource: DataSource,
) {
    private val sql = Sql(dataSource)

    data class Stored(
        val pet: Pet,
        val tile: Point,
        val direction: Int,
    )

    /** What a save writes, copied under the room lock. */
    data class Row(
        val id: Int,
        val roomId: Int,
        val experience: Int,
        val energy: Int,
        val respect: Int,
        val x: Int,
        val y: Int,
        val z: Double,
        val direction: Int,
        val thirst: Int,
        val happiness: Int,
    )

    data class PlantClock(
        val id: Int,
        val created: Int,
        val deathAt: Int,
    )

    data class PlantBreedFlags(
        val id: Int,
        val breedable: Boolean,
        val allowsBreeding: Boolean,
    )

    data class HorseLook(
        val id: Int,
        val palette: Int,
        val hairStyle: Int,
        val hairColor: Int,
        val saddle: Boolean,
        val anyoneRides: Boolean,
        val saddleDefinitionId: Int,
    )

    data class RoomSwitches(
        val allowOtherPets: Boolean,
        val muteAllPets: Boolean,
    )

    fun loadRoom(
        roomId: Int,
        build: (ResultSet) -> Pet?,
    ): List<Stored> =
        log.orFallback("loading the pets of room $roomId", emptyList()) {
            sql
                .select(ROOM_SQL, roomId)
                .rows { set ->
                    build(set)?.let { Stored(it, Point(set.getInt("x"), set.getInt("y")), set.getInt("direction")) }
                }.filterNotNull()
        }

    fun switches(roomId: Int): RoomSwitches =
        log.orFallback("reading the pet switches of room $roomId", NO_SWITCHES) {
            sql.select(SWITCHES_SQL, roomId).first { RoomSwitches(it.getBoolean(1), it.getBoolean(2)) } ?: NO_SWITCHES
        }

    fun place(
        row: Row,
        ownerId: Int,
    ): Boolean =
        log.orFallback("placing pet ${row.id}", false) {
            sql.write(PLACE_SQL) {
                bindRow(row)
                int(ownerId)
            } == 1
        }

    fun inventoryOf(id: Int): Int? =
        log.orFallback("reading where pet $id is", null) {
            sql.select(INVENTORY_SQL, id).first { it.getInt(1) }
        }

    fun roomOf(id: Int): Int? =
        log.orFallback("reading the room of pet $id", null) {
            sql.select(ROOM_OF_SQL, id).first { it.getInt(1) }
        }

    fun save(
        row: Row,
        inRoom: Int,
    ) {
        log.orFallback("saving pet ${row.id}", Unit) {
            sql.write(UPDATE_IN_ROOM_SQL) {
                bindRow(row)
                int(inRoom)
            }
        }
    }

    fun saveAll(
        rows: Collection<Row>,
        inRoom: Int,
    ) {
        if (rows.isEmpty()) return
        log.orFallback("saving ${rows.size} pets", Unit) {
            sql.writeEach(UPDATE_IN_ROOM_SQL, rows) {
                bindRow(it)
                int(inRoom)
            }
        }
    }

    fun savePlant(
        clock: PlantClock,
        inRoom: Int,
    ) {
        log.orFallback("saving plant ${clock.id}", Unit) {
            sql.write(PLANT_SQL) {
                int(clock.created)
                intOrNull(clock.deathAt)
                int(clock.id)
                int(inRoom)
            }
        }
    }

    fun allowBreeding(
        id: Int,
        allows: Boolean,
        inRoom: Int,
    ) {
        log.orFallback("saving the breeding switch of plant $id", Unit) {
            sql.write(ALLOW_BREEDING_SQL) {
                boolean(allows)
                int(id)
                int(inRoom)
            }
        }
    }

    fun rebreed(
        id: Int,
        inRoom: Int,
    ): Boolean =
        log.orFallback("making plant $id breedable", false) {
            sql.write(REBREED_SQL) {
                int(id)
                int(inRoom)
            } == 1
        }

    fun <T : Any> breed(
        first: Int,
        second: Int,
        inRoom: Int,
        payout: (Connection) -> T?,
    ): T? =
        log.orFallback("breeding plants $first and $second", null) {
            dataSource.connection.use { connection ->
                connection.allOrNothing {
                    val bred =
                        connection.write(BREED_SQL) {
                            int(first)
                            int(second)
                            int(inRoom)
                        } == 2
                    if (bred) payout(connection) else null
                }
            }
        }

    fun breedFlags(id: Int): PlantBreedFlags? =
        log.orFallback("reading the breeding flags of plant $id", null) {
            sql.select(BREED_FLAGS_SQL, id).first { PlantBreedFlags(id, it.getBoolean(1), it.getBoolean(2)) }
        }

    fun groom(
        look: HorseLook,
        inRoom: Int,
    ) {
        log.orFallback("grooming horse ${look.id}", Unit) {
            dataSource.connection.use { connection ->
                connection.allOrNothing {
                    connection.write(COAT_SQL) {
                        int(look.palette)
                        int(look.id)
                        int(inRoom)
                    }
                    ensureHorse(connection, look.id, inRoom)
                    connection.write(MANE_SQL) {
                        int(look.hairStyle)
                        int(look.hairColor)
                        int(look.id)
                        int(inRoom)
                    }
                }
            }
        }
    }

    fun letRiders(
        id: Int,
        open: Boolean,
        inRoom: Int,
    ) {
        log.orFallback("saving the riders of horse $id", Unit) {
            dataSource.connection.use { connection ->
                connection.allOrNothing {
                    ensureHorse(connection, id, inRoom)
                    connection.write(RIDERS_SQL) {
                        boolean(open)
                        int(id)
                        int(inRoom)
                    }
                }
            }
        }
    }

    fun saddle(
        id: Int,
        ownerId: Int,
        saddleDefinitionId: Int,
        inRoom: Int,
    ): Boolean =
        log.orFallback("saddling horse $id", false) {
            dataSource.connection.use { connection ->
                connection.allOrNothing {
                    ensureHorse(connection, id, inRoom)
                    val saddled =
                        connection.write(SADDLE_ON_SQL) {
                            int(saddleDefinitionId)
                            int(id)
                            int(inRoom)
                            int(ownerId)
                        } == 1
                    saddled.takeIf { it }
                } ?: false
            }
        }

    fun <T : Any> unsaddle(
        id: Int,
        ownerId: Int,
        saddleDefinitionId: Int,
        inRoom: Int,
        payout: (Connection) -> T?,
    ): T? =
        log.orFallback("unsaddling horse $id", null) {
            dataSource.connection.use { connection ->
                connection.allOrNothing {
                    val cleared =
                        connection.write(SADDLE_OFF_SQL) {
                            int(id)
                            int(inRoom)
                            int(ownerId)
                            int(saddleDefinitionId)
                        } == 1
                    if (cleared) payout(connection) else null
                }
            }
        }

    fun saddleOf(id: Int): Int? =
        log.orFallback("reading the saddle of horse $id", null) {
            sql.select(SADDLE_OF_SQL, id).first { it.getInt(1) } ?: 0
        }

    fun <T : Any> create(make: (Connection) -> T?): T? =
        log.orFallback("creating a furni", null) {
            dataSource.connection.use { connection -> connection.allOrNothing { make(connection) } }
        }

    private fun ensureHorse(
        connection: Connection,
        id: Int,
        inRoom: Int,
    ) {
        connection.write(ENSURE_HORSE_SQL) {
            int(id)
            int(inRoom)
        }
    }

    /** False when it was not theirs. */
    fun deleteFurni(
        rowId: Int,
        ownerId: Int,
    ): Boolean =
        log.orFallback("deleting spent furni $rowId", false) {
            dataSource.connection.use { connection ->
                connection.allOrNothing {
                    val deleted =
                        connection.write(DELETE_FURNI_SQL) {
                            int(rowId)
                            intOrNull(ownerId)
                        } == 1
                    if (deleted) connection.write(DELETE_BUILD_PASS_SQL) { int(rowId) }
                    deleted.takeIf { it }
                } ?: false
            }
        }

    data class NestSpend(
        val deleted: Boolean,
        val baby: Pet?,
    )

    fun spendNest(
        rowId: Int,
        ownerId: Int,
        saveBaby: (Connection) -> Pet?,
    ): NestSpend =
        log.orFallback("spending nest furni $rowId", NestSpend(false, null)) {
            dataSource.connection.use { connection ->
                connection.allOrNothing {
                    val deleted =
                        connection.write(DELETE_FURNI_SQL) {
                            int(rowId)
                            intOrNull(ownerId)
                        } == 1
                    if (!deleted) {
                        null
                    } else {
                        connection.write(DELETE_BUILD_PASS_SQL) { int(rowId) }
                        NestSpend(true, saveBaby(connection))
                    }
                } ?: NestSpend(false, null)
            }
        }

    fun markDead(
        id: Int,
        inRoom: Int,
    ): Boolean =
        log.orFallback("saving the death of plant $id", false) {
            sql.write(DEAD_SQL) {
                int(id)
                int(inRoom)
            } > 0
        }

    fun delete(id: Int): Boolean = log.orFallback("deleting pet $id", false) { sql.write(DELETE_SQL, id) == 1 }

    private fun Params.bindRow(row: Row) {
        intOrNull(row.roomId)
        int(row.x)
        int(row.y)
        double(row.z)
        int(row.direction)
        int(row.experience)
        int(row.energy)
        int(row.happiness)
        int(row.thirst)
        int(row.respect)
        int(row.id)
    }

    private companion object {
        val log: Logger = LoggerFactory.getLogger(PetStore::class.java)
        val NO_SWITCHES = RoomSwitches(allowOtherPets = false, muteAllPets = false)

        const val ROOM_SQL = PetRows.SELECT + " WHERE pets.room_id = ? ORDER BY pets.id"
        const val SWITCHES_SQL = "SELECT pets_allowed, pets_muted FROM rooms WHERE id = ? LIMIT 1"
        const val UPDATE_SQL =
            "UPDATE pets SET room_id = ?, x = ?, y = ?, z = ?, direction = ?, experience = ?, energy = ?, " +
                "happiness = ?, thirst = ?, respect = ? WHERE id = ?"
        const val UPDATE_IN_ROOM_SQL = "$UPDATE_SQL AND room_id = ?"
        const val PLACE_SQL = "$UPDATE_SQL AND player_id = ? AND room_id IS NULL"
        const val INVENTORY_SQL = "SELECT player_id FROM pets WHERE id = ? AND room_id IS NULL LIMIT 1"
        const val ROOM_OF_SQL = "SELECT room_id FROM pets WHERE id = ? AND room_id IS NOT NULL LIMIT 1"
        const val PLANT_SQL =
            "UPDATE pets JOIN monster_plants ON monster_plants.pet_id = pets.id " +
                "SET pets.born_at = ?, monster_plants.dies_at = ?, monster_plants.is_dead = FALSE " +
                "WHERE pets.id = ? AND pets.room_id = ?"
        const val DEAD_SQL =
            "UPDATE monster_plants JOIN pets ON pets.id = monster_plants.pet_id SET monster_plants.is_dead = TRUE " +
                "WHERE monster_plants.pet_id = ? AND pets.room_id = ? AND monster_plants.is_dead = FALSE"
        const val PLANT_IN_ROOM_SQL = "UPDATE monster_plants JOIN pets ON pets.id = monster_plants.pet_id SET"
        const val ALLOW_BREEDING_SQL =
            "$PLANT_IN_ROOM_SQL monster_plants.allow_breeding = ? WHERE monster_plants.pet_id = ? AND pets.room_id = ?"
        const val REBREED_SQL =
            "$PLANT_IN_ROOM_SQL monster_plants.breedable = TRUE WHERE monster_plants.pet_id = ? AND pets.room_id = ? " +
                "AND monster_plants.breedable = FALSE"
        const val BREED_SQL =
            "$PLANT_IN_ROOM_SQL monster_plants.breedable = FALSE, monster_plants.allow_breeding = FALSE " +
                "WHERE monster_plants.pet_id IN (?, ?) AND pets.room_id = ? AND monster_plants.breedable = TRUE"
        const val BREED_FLAGS_SQL = "SELECT breedable, allow_breeding FROM monster_plants WHERE pet_id = ? LIMIT 1"
        const val COAT_SQL = "UPDATE pets SET race = ? WHERE id = ? AND room_id = ?"
        const val ENSURE_HORSE_SQL =
            "INSERT IGNORE INTO horses (pet_id) SELECT id FROM pets WHERE id = ? AND room_id = ?"
        const val HORSE_IN_ROOM_SQL = "UPDATE horses JOIN pets ON pets.id = horses.pet_id SET"
        const val MANE_SQL =
            "$HORSE_IN_ROOM_SQL horses.mane_style = ?, horses.mane_tint = ? WHERE horses.pet_id = ? AND pets.room_id = ?"
        const val RIDERS_SQL =
            "$HORSE_IN_ROOM_SQL horses.open_to_riders = ? WHERE horses.pet_id = ? AND pets.room_id = ?"
        const val SADDLE_ON_SQL =
            "$HORSE_IN_ROOM_SQL horses.saddle_definition_id = ? WHERE horses.pet_id = ? AND pets.room_id = ? " +
                "AND pets.player_id = ? AND horses.saddle_definition_id IS NULL"
        const val SADDLE_OFF_SQL =
            "$HORSE_IN_ROOM_SQL horses.saddle_definition_id = NULL WHERE horses.pet_id = ? AND pets.room_id = ? " +
                "AND pets.player_id = ? AND horses.saddle_definition_id = ?"
        const val SADDLE_OF_SQL = "SELECT saddle_definition_id FROM horses WHERE pet_id = ? LIMIT 1"
        const val DELETE_FURNI_SQL = "DELETE FROM furni WHERE id = ? AND player_id <=> ? LIMIT 1"
        const val DELETE_SQL = "DELETE FROM pets WHERE id = ? LIMIT 1"
        const val DELETE_BUILD_PASS_SQL = "DELETE FROM build_pass_furni WHERE furni_id = ?"
    }
}
