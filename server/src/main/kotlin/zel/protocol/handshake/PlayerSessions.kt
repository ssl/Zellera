package zel.protocol.handshake

import org.slf4j.Logger
import org.slf4j.LoggerFactory
import zel.core.threading.GameThreads
import zel.ext.ExtensionBus
import zel.ext.ServerEvent
import zel.game.OpeningHours
import zel.game.OpeningHoursAccess
import zel.game.players.DeviceReading
import zel.game.players.Player
import zel.game.players.Players
import zel.game.players.TicketLogin
import zel.net.clients.ClientConnection
import zel.net.clients.ClientConnections
import zel.net.server.proxy.ClientAddress
import zel.protocol.generated.LoginFailedGameClosedOut
import zel.protocol.generated.LoginFailedGameClosedOutCodec
import zel.protocol.outgoing.handshake.DisconnectReason
import zel.security.Suspicion
import zel.security.SuspicionLog

/** A newer login of the player replaces the older. */
class PlayerSessions(
    private val clients: ClientConnections,
    private val players: Players,
    private val access: OpeningHoursAccess,
    private val threading: GameThreads? = null,
    private val openingHours: OpeningHours = OpeningHours(),
    private val crowd: LoginCrowd = LoginCrowd(null),
    private val suspicions: SuspicionLog = SuspicionLog.None,
) {
    fun start(
        client: ClientConnection,
        ticket: String,
        afterHandOver: () -> Unit,
    ): Player? {
        val login = players.logIn(ticket, client.device, ClientAddress.of(client.channel))
        if (login is TicketLogin.Replacing) {
            handOver(client, login, afterHandOver)
            return null
        }
        if (login !is TicketLogin.Admitted) {
            if (login is TicketLogin.Refused) turnAway(client, login) else log.warn(UNKNOWN_TICKET)
            clients.failedTickets.record(ClientAddress.of(client.channel))
            clients.close(client)
            return null
        }
        val player = login.player
        if (crowded(client, player.profile.id, login.device)) {
            login.release()
            return null
        }
        try {
            player.device = login.device
            clients.claim(player.profile.id, client)?.takeIf { it !== client }?.let { older ->
                log.info("Player {} logs in again; the older session is closed", player.profile.id)
                clients.disconnect(older, DisconnectReason.CONCURRENT_LOGIN)
            }
            if (!enter(client, player)) return null
        } finally {
            login.release()
        }
        login.device?.let { players.loggedInFrom(player, it) }
        ExtensionBus.event(ServerEvent.LoggedIn(player.profile.id))
        return player
    }

    private fun handOver(
        client: ClientConnection,
        login: TicketLogin.Replacing,
        then: () -> Unit,
    ) {
        if (crowded(client, login.playerId, login.device)) return
        log.info("Player {} logs in again; the older session is closed first", login.playerId)
        client.holdPacketsUntilLogout(login.older, LOGOUT_WAIT_MILLIS, then)
        clients.disconnect(login.older, DisconnectReason.CONCURRENT_LOGIN)
        login.older.close()
    }

    private fun crowded(
        client: ClientConnection,
        playerId: Int,
        device: DeviceReading?,
    ): Boolean {
        val from = ClientAddress.of(client.channel)
        if (!crowd.refuses(playerId, device, from, players.all)) return false
        log.info("login of player {} from {} turned away: too many players online from there", playerId, from)
        clients.close(client)
        return true
    }

    /** Names the pieces that differ, never what they hold. */
    private fun turnAway(
        client: ClientConnection,
        refused: TicketLogin.Refused,
    ) {
        val differing = refused.differing
        val pieces = if (differing.isEmpty()) "" else differing.joinToString(prefix = " (", postfix = ")")
        val from = ClientAddress.of(client.channel)
        log.info("login from {} turned away: {}{}", from, refused.reason, pieces)
        if (refused.reason == TicketLogin.Reason.TICKET_ADDRESS) {
            suspicions.record(refused.playerId, from, client.device?.usable("id"), Suspicion.TICKET_ADDRESS)
        }
    }

    @Suppress("TooGenericExceptionCaught") // any failure closes the connection
    private fun enter(
        client: ClientConnection,
        player: Player,
    ): Boolean =
        try {
            player.client = client
            client.player = player
            when {
                !player.connect() -> {
                    refuse(client)
                }

                !openingHours.isOpen && !access.letsThrough(player.profile.rank.id) -> {
                    client.send(
                        LoginFailedGameClosedOutCodec,
                        LoginFailedGameClosedOut(openingHours.openHour, openingHours.openMinute),
                    )
                    refuse(client)
                }

                else -> {
                    // a machine fingerprint that arrived before the ticket lets machine bans target this player
                    client.machineId.takeIf { it.isNotEmpty() }?.let { player.profile.machineId = it }
                    threading?.run(player)
                    players.register(player)
                    true
                }
            }
        } catch (e: Exception) {
            log.error("Login of player {} failed", player.profile.id, e)
            refuse(client)
        }

    private fun refuse(client: ClientConnection): Boolean {
        clients.close(client)
        return false
    }

    private companion object {
        val log: Logger = LoggerFactory.getLogger(PlayerSessions::class.java)
        const val LOGOUT_WAIT_MILLIS = 10_000L
        const val UNKNOWN_TICKET = "Login with an unknown ticket; connection closed"
    }
}
