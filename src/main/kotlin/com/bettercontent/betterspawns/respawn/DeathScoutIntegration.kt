package com.bettercontent.betterspawns.respawn

import com.bettercontent.betterdeathsdoor.RevivalManager
import com.bettercontent.betterdeathsdoor.api.event.InjuryEvent
import com.bettercontent.betterspawns.integration.DoorBridgeAvailability
import com.bettercontent.betterspawns.network.ClassSelectorNetwork
import com.bettercontent.betterspawns.network.RequestOpenMenuPacket
import com.bettercontent.betterspawns.network.ScoutStatusPacket
import com.mojang.logging.LogUtils
import net.minecraft.network.chat.Component
import net.minecraft.network.protocol.game.ServerboundClientCommandPacket
import net.minecraft.server.level.ServerPlayer
import net.minecraftforge.common.MinecraftForge
import net.minecraftforge.event.TickEvent
import net.minecraftforge.event.entity.player.PlayerEvent
import net.minecraftforge.eventbus.api.EventPriority
import net.minecraftforge.eventbus.api.SubscribeEvent
import net.minecraftforge.network.PacketDistributor
import java.util.UUID
import java.util.WeakHashMap

/** Loaded only with Better Death's Door; it owns no native death/drop interception. */
object DeathScoutIntegration {
    private val log = LogUtils.getLogger()
    private data class Retry(val episode: UUID, val due: Long, val remaining: Int)
    // Only the original dead player may retry. No persisted intent or transfer to a clone.
    private val retries = WeakHashMap<ServerPlayer, Retry>()

    fun register() {
        // An installed older Door may lack the bridge; leave native deaths unchanged.
        if (DoorBridgeAvailability.available()) MinecraftForge.EVENT_BUS.register(this)
    }

    @SubscribeEvent
    fun finalDeath(event: InjuryEvent.FinalDeath) {
        val player = event.entity as? ServerPlayer ?: return
        // Door publishes this before vanilla death drops: record ONLY the episode and location.
        RecoveryCustody.beginEpisode(player)
    }

    @SubscribeEvent
    fun tick(event: TickEvent.ServerTickEvent) {
        if (event.phase != TickEvent.Phase.END) return
        val advertise = event.server.tickCount % 20 == 0
        if (!advertise && retries.isEmpty()) return
        val now = event.server.overworld().gameTime
        // A successful attempt replaces an entry in PlayerList during this loop.
        for (player in event.server.playerList.players.toList()) {
            val retry = retries[player]
            if (retry == null) {
                if (advertise && RevivalManager.isFinalized(player)) sendEligibility(player)
            } else if (now >= retry.due) {
                retries.remove(player)
                if (player.connection.isAcceptingMessages && player.connection.player === player &&
                    player.persistentData.hasUUID(RecoveryCustody.EPISODE) &&
                    player.persistentData.getUUID(RecoveryCustody.EPISODE) == retry.episode) {
                    attempt(player, retry.episode, retry.remaining)
                }
            }
        }
    }

    @SubscribeEvent
    fun logout(event: PlayerEvent.PlayerLoggedOutEvent) {
        val player = event.entity as? ServerPlayer ?: return
        retries.remove(player)
    }

    @SubscribeEvent
    fun login(event: PlayerEvent.PlayerLoggedInEvent) {
        val player = event.entity as? ServerPlayer ?: return
        if (player.persistentData.getBoolean(RecoveryCustody.REQUESTED)) {
            if (player.isDeadOrDying) player.persistentData.remove(RecoveryCustody.REQUESTED)
            else beginScout(player) // disconnect after native respawn, before the scout transition
        }
        sendEligibility(player)
    }

    @SubscribeEvent
    fun clone(event: PlayerEvent.Clone) {
        if (!event.isWasDeath) return
        val old = event.original as? ServerPlayer ?: return
        val next = event.entity as? ServerPlayer ?: return
        if (old.persistentData.getBoolean(RecoveryCustody.REQUESTED)) {
            next.persistentData.putBoolean(RecoveryCustody.REQUESTED, true)
            val location = old.persistentData.getString(RecoveryCustody.LOCATION)
            if (location.isNotEmpty()) next.persistentData.putString(RecoveryCustody.LOCATION, location)
            if (old.persistentData.contains(RecoveryCustody.SCOUT_ORIGIN, 10))
                next.persistentData.put(RecoveryCustody.SCOUT_ORIGIN,
                    old.persistentData.getCompound(RecoveryCustody.SCOUT_ORIGIN).copy())
        }
        // Ordinary respawn gets no old episode, death coordinates or custody flag.
    }

    @SubscribeEvent(priority = EventPriority.HIGHEST)
    fun respawn(event: PlayerEvent.PlayerRespawnEvent) {
        val player = event.entity as? ServerPlayer ?: return
        if (player.persistentData.getBoolean(RecoveryCustody.REQUESTED)) beginScout(player)
    }

    private fun beginScout(player: ServerPlayer) {
        // PersonalRespawnService remains the sole authority for committing the new spawn.
        val previous = RecoveryCustody.previousSpawn(player)
        if (previous == null || !PersonalRespawnService.beginSpawnReselection(player, previous)) {
            // Do not clear the personal respawn if the pending transition lost its origin.
            player.persistentData.remove(RecoveryCustody.REQUESTED)
            val location = player.persistentData.getString(RecoveryCustody.LOCATION)
            player.sendSystemMessage(Component.literal(
                "Scout could not start; normal Respawn remains active. Recovery cache: $location"))
            return
        }
        player.persistentData.remove(RecoveryCustody.REQUESTED)
        player.persistentData.remove(RecoveryCustody.SCOUT_ORIGIN)
        ClassSelectorNetwork.CHANNEL.send(PacketDistributor.PLAYER.with { player }, RequestOpenMenuPacket(true))
        val location = player.persistentData.getString(RecoveryCustody.LOCATION)
        if (location.isNotEmpty()) player.sendSystemMessage(Component.literal("Public recovery cache: $location"))
        player.persistentData.remove(RecoveryCustody.LOCATION)
    }

    private fun sendEligibility(player: ServerPlayer) {
        if (!RevivalManager.isFinalized(player) || !RecoveryCustody.eligible(player) ||
            !player.isDeadOrDying || !RecoveryCustody.nativeDeathSettled(player) ||
            RecoveryCustody.previousSpawn(player) == null) return
        val tag = player.persistentData
        if (tag.getBoolean(RecoveryCustody.REQUESTED) || tag.getBoolean(RecoveryCustody.FAILED)) return
        val recovery = RecoveryRecordData.get(player.server)
        if (tag.hasUUID(RecoveryCustody.RECOVERY) &&
            tag.getUUID(RecoveryCustody.RECOVERY) !in recovery.records &&
            tag.getUUID(RecoveryCustody.RECOVERY) !in recovery.emptied) return
        ClassSelectorNetwork.CHANNEL.send(PacketDistributor.PLAYER.with { player },
            ScoutStatusPacket(tag.getUUID(RecoveryCustody.EPISODE), true, false,
                location = tag.getString(RecoveryCustody.LOCATION)))
    }

    fun request(player: ServerPlayer, episode: UUID) {
        if (retries[player]?.episode == episode) return
        attempt(player, episode, 2)
    }

    private fun attempt(player: ServerPlayer, episode: UUID, retriesLeft: Int) {
        val tag = player.persistentData
        if (!RevivalManager.isFinalized(player) || !player.isDeadOrDying ||
            !RecoveryCustody.eligible(player) || !RecoveryCustody.nativeDeathSettled(player) ||
            RecoveryCustody.previousSpawn(player) == null ||
            !tag.hasUUID(RecoveryCustody.EPISODE) || tag.getUUID(RecoveryCustody.EPISODE) != episode) {
            reject(player, episode, "Scout request expired; normal Respawn remains available.", false)
            return
        }
        if (tag.getBoolean(RecoveryCustody.REQUESTED)) return // one request per episode
        if (tag.getBoolean(RecoveryCustody.FAILED)) {
            reject(player, episode, "Scout custody failed; normal Respawn remains available. See recovery location in chat.", false)
            return
        }
        // A client can retry placement, but at most once every 20 server ticks per episode.
        val now = player.server.overworld().gameTime
        val last = tag.getLong(RecoveryCustody.LAST_ATTEMPT)
        if (tag.contains(RecoveryCustody.LAST_ATTEMPT) && now >= last && now - last < 20) {
            reject(player, episode, "Please wait before retrying Scout; normal Respawn remains available.")
            return
        }
        tag.putLong(RecoveryCustody.LAST_ATTEMPT, now)
        val custody = runCatching { RecoveryCustody.secureForScout(player) }
            .onFailure { log.warn("Scout recovery check failed for episode $episode", it) }
        if (custody.getOrNull() == null) {
            if (tag.getBoolean(RecoveryCustody.FAILED)) {
                val location = tag.getString(RecoveryCustody.LOCATION)
                if (location.isNotEmpty()) player.sendSystemMessage(Component.literal(
                    "Scout stopped safely. Any items already moved are in the public cache: $location"))
                reject(player, episode, "Scout custody failed closed; normal Respawn remains available.", false)
            } else if (retriesLeft > 0 && !tag.getBoolean(RecoveryCustody.READY) &&
                !tag.hasUUID(RecoveryCustody.RECOVERY)) {
                // Retry only before any debit. REQUESTED is reserved for a verified transfer,
                // so a disconnect or an ordinary respawn cannot inherit queued work.
                retries[player] = Retry(episode, now + 20, retriesLeft - 1)
                ClassSelectorNetwork.CHANNEL.send(PacketDistributor.PLAYER.with { player },
                    ScoutStatusPacket(episode, true, true))
            } else {
                reject(player, episode, if (custody.isFailure) "Scout recovery check failed. See server log."
                    else "Scout couldn't secure a recovery cache. Retry or use Respawn.")
            }
            return
        }
        val connection = player.connection ?: run {
            reject(player, episode, "Connection unavailable; recovery remains at the death site.")
            return
        }
        tag.putBoolean(RecoveryCustody.REQUESTED, true)
        ClassSelectorNetwork.CHANNEL.send(PacketDistributor.PLAYER.with { player }, ScoutStatusPacket(episode, true, true))
        try {
            // This is the native client-command path. It assigns the returned replacement to
            // ServerGamePacketListenerImpl.player and fires Clone/Respawn through PlayerList.
            connection.handleClientCommand(ServerboundClientCommandPacket(
                ServerboundClientCommandPacket.Action.PERFORM_RESPAWN))
        } catch (failure: Exception) {
            log.warn("Native respawn failed during Scout for episode $episode", failure)
        }
        // Native respawn is synchronous but can also return without replacing the player.
        // Don't leave both buttons locked. READY keeps a retry from taking the gear twice.
        if (connection.player === player) {
            tag.remove(RecoveryCustody.REQUESTED)
            reject(player, episode, "Scout couldn't respawn you. Retry or use Respawn.")
        }
    }

    private fun reject(player: ServerPlayer, episode: UUID, message: String, available: Boolean = true) {
        ClassSelectorNetwork.CHANNEL.send(PacketDistributor.PLAYER.with { player },
            ScoutStatusPacket(episode, available, false, message,
                location = player.persistentData.getString(RecoveryCustody.LOCATION)))
    }
}
