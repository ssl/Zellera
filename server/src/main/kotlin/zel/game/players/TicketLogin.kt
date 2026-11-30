package zel.game.players

import zel.net.clients.ClientConnection

sealed interface TicketLogin {
    /** [device] is the reading the check passed; null with the check off. */
    class Admitted(
        val player: Player,
        val device: DeviceReading? = null,
        val release: () -> Unit = {},
    ) : TicketLogin

    class Replacing(
        val playerId: Int,
        val device: DeviceReading?,
        val older: ClientConnection,
    ) : TicketLogin

    /** No live ticket like it, or its player could not be loaded. */
    data object Unknown : TicketLogin

    /** The device check turned it away; [differing] names the pieces that are not the same. */
    class Refused(
        val reason: Reason,
        val differing: List<String> = emptyList(),
        val playerId: Int? = null,
    ) : TicketLogin

    enum class Reason {
        NO_DEVICE,
        DEVICE_MISMATCH,
        TICKET_ADDRESS,
    }
}
