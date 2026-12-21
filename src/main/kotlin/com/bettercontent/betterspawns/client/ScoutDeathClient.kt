package com.bettercontent.betterspawns.client

import com.bettercontent.betterdeathsdoor.client.DeathRecapOverlay
import com.bettercontent.betterdeathsdoor.client.DeathSpectatorHud
import net.minecraft.client.gui.screens.Screen
import net.minecraftforge.event.TickEvent
import com.bettercontent.betterdeathsdoor.client.ScoutDeathAction
import com.bettercontent.betterspawns.network.ClassSelectorNetwork
import com.bettercontent.betterspawns.network.ScoutRequestPacket
import com.bettercontent.betterspawns.network.ScoutStatusPacket
import com.bettercontent.betterspawns.respawn.restoreWatchFlight
import net.minecraft.world.level.GameType
import net.minecraft.client.Minecraft
import net.minecraft.client.gui.screens.DeathScreen
import net.minecraft.network.chat.Component
import net.minecraftforge.client.event.ClientPlayerNetworkEvent
import net.minecraftforge.common.MinecraftForge
import net.minecraftforge.eventbus.api.EventPriority
import java.util.UUID

/** An eligibility broadcast isn't a response to the player's click. */
internal class ScoutRequestState(private val nanoTime: () -> Long = System::nanoTime) {
    private var requestedAt = 0L
    var status: ScoutStatusPacket? = null
        private set

    fun receive(packet: ScoutStatusPacket) {
        val current = status
        if (current != null) {
            if (current.episode != packet.episode) return
            if (packet.available && !packet.pending && packet.error.isEmpty()) {
                if (current.error.isNotEmpty()) return // keep the rejection until retry
                if (current.pending) {
                    // A queued offer can cross the click. Only a continuing server offer,
                    // never a local timeout alone, can release an unanswered request.
                    if (nanoTime() - requestedAt < 5_000_000_000L) return
                    status = packet.copy(error = "Scout didn't finish. Retry or use Respawn.")
                    return
                }
            }
        }
        status = packet
    }

    fun begin(): UUID? {
        val current = status ?: return null
        if (!current.available || current.pending) return null
        requestedAt = nanoTime()
        status = current.copy(pending = true, error = "")
        return current.episode
    }
}

/** Optional Door UI provider. Its server status is the only source of availability. */
object ScoutDeathClient : ScoutDeathAction {
    private var registered = false
    private var requestState = ScoutRequestState()
    private val closed = LinkedHashSet<UUID>()
    private var entering: UUID? = null
    private var watch: ScoutStatusPacket? = null
    private var releaseKey = false
    private var awaitingChoice = false

    fun register() {
        if (registered) return
        DeathRecapOverlay.registerScoutAction(this)
        // The death screen can be temporarily replaced (e.g. the quit confirmation).
        // Retire the episode on actual player replacement, not on a screen change.
        MinecraftForge.EVENT_BUS.addListener(EventPriority.NORMAL, false, ClientPlayerNetworkEvent.Clone::class.java) {
            if (entering == null && watch == null) retireEpisode()
        }
        MinecraftForge.EVENT_BUS.addListener(EventPriority.NORMAL, false, ClientPlayerNetworkEvent.LoggingOut::class.java) {
            disconnected()
        }
        MinecraftForge.EVENT_BUS.addListener(EventPriority.NORMAL, false, TickEvent.ClientTickEvent::class.java, ::tick)
        registered = true
    }

    fun receive(packet: ScoutStatusPacket) {
        val mc = Minecraft.getInstance()
        // FinalDeath can send the offer before vanilla sends the death screen and health.
        if (mc.player == null || mc.level == null ||
            mc.level!!.levelData.isHardcore || packet.episode in closed) return
        if (packet.watching) {
            if (watch != null && watch?.episode != packet.episode) return
            if (watch == null) {
                DeathSpectatorHud.start(ClientModEvents.openClassMenuKey.translatedKeyMessage.string, packet.impulse)
            }
            watch = packet
            entering = null
            awaitingChoice = false
            releaseKey = true
            return
        }
        if (watch?.episode == packet.episode || (entering == packet.episode && !packet.available && packet.error.isEmpty())) {
            entering = null
            watch = null
            DeathSpectatorHud.stop()
            retireEpisode()
            return
        }
        if (entering == packet.episode && packet.error.isNotEmpty()) {
            entering = null
            DeathSpectatorHud.stop()
        }
        requestState.receive(packet)
    }

    private fun tick(event: TickEvent.ClientTickEvent) {
        if (event.phase != TickEvent.Phase.END) return
        val mc = Minecraft.getInstance()
        val player = mc.player ?: return
        val active = watch
        if (active == null) {
            val screen = mc.screen as? DeathScreen ?: return
            val offer = requestState.status ?: return
            if (entering != null || !player.isDeadOrDying || offer.error.isNotEmpty() || offer.location.isNotEmpty() ||
                ClientModEvents.openClassMenuKey.isUnbound) return
            val id = requestState.begin() ?: return
            entering = id
            DeathSpectatorHud.prepare(screen)
            ClassSelectorNetwork.CHANNEL.sendToServer(ScoutRequestPacket(id, ScoutRequestPacket.Action.WATCH))
            return
        }
        val key = ClientModEvents.openClassMenuKey
        var clicked = false
        while (key.consumeClick()) clicked = true
        // The watch ack, replacement player, game mode and health can settle on different
        // ticks. Don't retire a live server episode or close a real death screen early.
        if (!player.isAlive || !player.isSpectator || mc.gameMode?.playerMode != GameType.SPECTATOR) {
            releaseKey = true
            return
        }
        if (mc.screen is DeathScreen) mc.setScreen(null)
        if (mc.cameraEntity !== player) mc.cameraEntity = player
        restoreWatchFlight(player)
        DeathSpectatorHud.tick(active.available, if (awaitingChoice) "Waiting for server…" else active.error)
        if (releaseKey || mc.screen != null || awaitingChoice) {
            releaseKey = key.isDown
            return
        }
        if (!clicked) return
        val relocate = Screen.hasShiftDown()
        if (relocate && !active.available) return
        awaitingChoice = true
        val action = if (relocate) ScoutRequestPacket.Action.RELOCATE else ScoutRequestPacket.Action.RETURN
        ClassSelectorNetwork.CHANNEL.sendToServer(ScoutRequestPacket(active.episode, action))
    }

    fun disconnected() {
        entering = null
        watch = null
        DeathSpectatorHud.stop()
        requestState = ScoutRequestState()
        closed.clear()
    }

    override fun state(screen: DeathScreen): ScoutDeathAction.State {
        val mc = Minecraft.getInstance()
        if (mc.screen !== screen || mc.player == null || mc.level?.levelData?.isHardcore != false) {
            return ScoutDeathAction.State.hidden()
        }
        val status = requestState.status ?: return ScoutDeathAction.State.hidden()
        val error = when {
            status.error.isNotBlank() -> Component.literal(status.error)
            status.location.isNotBlank() -> Component.literal("Your recovery cache: ${status.location}")
            else -> null
        }
        return ScoutDeathAction.State(status.available, status.pending, error)
    }

    override fun request(screen: DeathScreen) {
        if (!state(screen).available()) return
        val current = requestState.begin() ?: return
        ClassSelectorNetwork.CHANNEL.sendToServer(ScoutRequestPacket(current))
    }

    override fun close(screen: DeathScreen) {
        if (entering == null && watch == null && Minecraft.getInstance().player?.isDeadOrDying != true) retireEpisode()
    }

    private fun retireEpisode() {
        requestState.status?.episode?.let {
            closed += it
            if (closed.size > 64) closed.remove(closed.first())
        }
        requestState = ScoutRequestState()
    }
}
