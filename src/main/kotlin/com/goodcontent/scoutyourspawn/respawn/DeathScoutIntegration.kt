package com.goodcontent.scoutyourspawn.respawn

import com.goodcontent.deathsdoor.RevivalManager
import com.goodcontent.deathsdoor.DeathSpectator
import com.goodcontent.scoutyourspawn.network.ScoutRequestPacket.Action
import net.minecraft.world.phys.Vec3
import com.goodcontent.deathsdoor.api.event.InjuryEvent
import com.goodcontent.scoutyourspawn.integration.DoorBridgeAvailability
import com.goodcontent.scoutyourspawn.network.ClassSelectorNetwork
import com.goodcontent.scoutyourspawn.network.ScoutStatusPacket
import com.mojang.logging.LogUtils
import net.minecraft.network.chat.Component
import net.minecraft.network.protocol.game.ServerboundClientCommandPacket
import net.minecraft.server.level.ServerPlayer
import net.minecraft.world.damagesource.DamageTypes
import net.minecraft.world.entity.player.Player
import net.minecraft.world.level.GameType
import net.minecraftforge.event.entity.living.LivingAttackEvent
import net.minecraftforge.common.MinecraftForge
import net.minecraftforge.event.TickEvent
import net.minecraftforge.event.entity.player.PlayerEvent
import net.minecraftforge.eventbus.api.EventPriority
import net.minecraftforge.eventbus.api.SubscribeEvent
import net.minecraftforge.network.PacketDistributor
import java.util.UUID

/** Repair a snap back to the native respawn, never pull a freely flying watcher back. */
internal fun watchSnappedHome(homeDistanceSquared: Double, impactDistanceSquared: Double): Boolean =
    homeDistanceSquared <= 4.0 && impactDistanceSquared > 16.0

/** Never grant flight based on a packet or saved marker alone. */
internal fun restoreWatchFlight(player: Player) {
    if (!player.isSpectator || !player.isAlive) return
    val abilities = player.abilities
    if (abilities.flying && abilities.mayfly && abilities.invulnerable) return
    GameType.SPECTATOR.updatePlayerAbilities(abilities)
    if (player is ServerPlayer) player.onUpdateAbilities()
}

/** Loaded only with Better Death's Door; it owns no native death/drop interception. */
object DeathScoutIntegration {
    private val log = LogUtils.getLogger()

    fun register() {
        // An installed older Door may lack the bridge; leave native deaths unchanged.
        if (DoorBridgeAvailability.available()) MinecraftForge.EVENT_BUS.register(this)
    }

    @SubscribeEvent
    fun finalDeath(event: InjuryEvent.FinalDeath) {
        val player = event.entity as? ServerPlayer ?: return
        // Offer Scout before vanilla opens the death screen. The request runs on the
        // server thread after the synchronous death/drop callbacks have returned.
        if (!RecoveryCustody.eligible(player) || player.isSpectator ||
            com.goodcontent.deathsdoor.records.LifeRecords.inArena(player)) return
        DeathSpectator.clear(player)
        RecoveryCustody.beginEpisode(player)
        DeathSpectator.capture(player, event.source())
        if (player.connection != null) sendEligibility(player)
    }

    @SubscribeEvent
    fun tick(event: TickEvent.ServerTickEvent) {
        if (event.phase != TickEvent.Phase.END) return
        val refreshOffers = event.server.tickCount % 20 == 0
        for (player in event.server.playerList.players) {
            if (RecoveryCustody.watching(player)) {
                val tag = player.persistentData
                if (!tag.hasUUID(RecoveryCustody.EPISODE)) {
                    DeathSpectator.clear(player)
                } else if (!player.isSpectator || !player.isAlive) {
                    // Respect external mode changes, but close the same episode on both sides.
                    finishWatch(player, tag.getUUID(RecoveryCustody.EPISODE))
                } else {
                    ensureFreeCamera(player)
                }
            }
            if (refreshOffers) sendEligibility(player)
        }
    }

    @SubscribeEvent(priority = EventPriority.HIGHEST)
    fun protectWatcher(event: LivingAttackEvent) {
        val player = event.entity as? ServerPlayer ?: return
        if (player.isSpectator && RecoveryCustody.watching(player) && player.isAlive &&
            !event.source.`is`(DamageTypes.GENERIC_KILL)) event.isCanceled = true
    }

    @SubscribeEvent
    fun login(event: PlayerEvent.PlayerLoggedInEvent) {
        val player = event.entity as? ServerPlayer ?: return
        if (RecoveryCustody.watching(player)) {
            if (player.isAlive && player.persistentData.hasUUID(RecoveryCustody.EPISODE) &&
                RecoveryCustody.previousSpawn(player) != null && RecoveryCustody.eligible(player) &&
                PersonalRespawnService.enterSpectator(player)) {
                sendWatch(player)
                return
            }
            DeathSpectator.clear(player)
        }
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
        if (RecoveryCustody.watching(old) && !old.isSpectator) {
            RecoveryCustody.copyWatchEpisode(old, next)
            return
        }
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
        val location = player.persistentData.getString(RecoveryCustody.LOCATION)
        if (location.isNotEmpty()) player.sendSystemMessage(Component.literal("Public recovery cache: $location"))
        player.persistentData.remove(RecoveryCustody.LOCATION)
    }

    private fun sendEligibility(player: ServerPlayer) {
        if (!RevivalManager.isFinalized(player) || !RecoveryCustody.eligible(player) ||
            !player.persistentData.hasUUID(RecoveryCustody.EPISODE) ||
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

    private fun finishWatch(player: ServerPlayer, episode: UUID) {
        DeathSpectator.clear(player)
        player.persistentData.remove(RecoveryCustody.EPISODE)
        player.persistentData.remove(RecoveryCustody.SCOUT_ORIGIN)
        ClassSelectorNetwork.CHANNEL.send(PacketDistributor.PLAYER.with { player }, ScoutStatusPacket(episode, false, false))
    }

    private fun nativeRespawn(player: ServerPlayer, episode: UUID) {
        try {
            player.connection.handleClientCommand(ServerboundClientCommandPacket(
                ServerboundClientCommandPacket.Action.PERFORM_RESPAWN))
        } catch (failure: Exception) {
            log.warn("Native respawn failed for episode $episode", failure)
        }
    }

    private fun ensureFreeCamera(player: ServerPlayer) {
        // A combat click crossing respawn can attach vanilla's spectator camera
        // to the attacker. Death watch is free flight, not entity POV.
        if (player.camera !== player) player.setCamera(player)
        restoreWatchFlight(player)
    }

    private fun sendWatch(player: ServerPlayer, impulse: Vec3 = Vec3.ZERO, error: String = "") {
        val tag = player.persistentData
        ensureFreeCamera(player)
        ClassSelectorNetwork.CHANNEL.send(PacketDistributor.PLAYER.with { player }, ScoutStatusPacket(
            tag.getUUID(RecoveryCustody.EPISODE), !tag.getBoolean(RecoveryCustody.FAILED), false,
            error, tag.getString(RecoveryCustody.LOCATION), true, impulse))
    }

    // Keep native death/clone callbacks authoritative. Only Shift+K invokes custody,
    // and it reads the exact retained slots on the replacement, never an inventory copy.
    private fun watch(old: ServerPlayer, episode: UUID) {
        val connection = old.connection ?: return
        val tag = old.persistentData
        if (tag.getBoolean(RecoveryCustody.READY) || tag.getBoolean(RecoveryCustody.FAILED) ||
            tag.getBoolean(RecoveryCustody.REQUESTED) || RecoveryCustody.watching(old)) return
        val start = System.nanoTime()
        tag.putBoolean(RecoveryCustody.WATCH, true)
        try {
            nativeRespawn(old, episode)
        } finally {
            tag.remove(RecoveryCustody.WATCH)
        }
        val respawned = System.nanoTime()
        val next = connection.player
        if (next === old) {
            reject(old, episode, "Spectating unavailable. Use Respawn.")
            return
        }
        val home = next.position()
        val homeLevel = next.serverLevel()
        val impulse = if (RecoveryCustody.watching(next) && PersonalRespawnService.enterSpectator(next))
            DeathSpectator.enter(old, next) else null
        if (impulse == null) {
            finishWatch(next, episode)
            if (next.isSpectator) PersonalRespawnService.releasePlayerFromSpectator(next)
            else PersonalRespawnService.handleRespawn(next)
            return
        }
        // Native respawn first sends the personal spawn. Finish moving the connection and
        // its chunk tracking to the impact before the watch HUD releases the held frame.
        if (next.serverLevel() === homeLevel && next.position().distanceToSqr(home) > 16.0) {
            val impact = next.position()
            next.connection.resetPosition()
            homeLevel.chunkSource.move(next)
            RespawnTaskScheduler.schedule(next.server, 1) { server ->
                // One authoritative resync after the replacement tick. K, Shift+K, a new
                // episode, a dimension change or reconnect must invalidate this task.
                val current = server.playerList.getPlayer(next.uuid) ?: return@schedule
                if (current !== next || current.serverLevel() !== homeLevel || !current.isAlive ||
                    !current.isSpectator || !RecoveryCustody.watching(current) ||
                    !current.persistentData.hasUUID(RecoveryCustody.EPISODE) ||
                    current.persistentData.getUUID(RecoveryCustody.EPISODE) != episode) return@schedule
                val target = if (watchSnappedHome(current.position().distanceToSqr(home),
                        current.position().distanceToSqr(impact))) impact else current.position()
                current.connection.teleport(target.x, target.y, target.z, current.yRot, current.xRot)
                current.connection.resetPosition()
            }
        }
        sendWatch(next, impulse)
        val end = System.nanoTime()
        if (end - start >= 100_000_000L) {
            log.warn("Slow death spectator transition: native respawn={}ms, spectator entry={}ms",
                (respawned - start) / 1_000_000L, (end - respawned) / 1_000_000L)
        }
    }

    fun request(player: ServerPlayer, episode: UUID, action: Action = Action.RELOCATE) {
        if (!DoorBridgeAvailability.available()) return
        val tag = player.persistentData
        val watching = RecoveryCustody.watching(player) && player.isSpectator && player.isAlive
        if ((!watching && (!RevivalManager.isFinalized(player) || !player.isDeadOrDying)) ||
            !RecoveryCustody.eligible(player) ||
            RecoveryCustody.previousSpawn(player) == null ||
            !tag.hasUUID(RecoveryCustody.EPISODE) || tag.getUUID(RecoveryCustody.EPISODE) != episode) {
            reject(player, episode, "Scout request expired; normal Respawn remains available.", false)
            return
        }
        if (action == Action.WATCH) {
            if (watching) sendWatch(player) else watch(player, episode)
            return
        }
        if (action == Action.RETURN) {
            if (!watching) return
            if (!PersonalRespawnService.releasePlayerFromSpectator(player)) {
                sendWatch(player, error = "Could not return safely. Retry or contact an operator.")
                return
            }
            finishWatch(player, episode)
            return
        }
        // Never use the watch camera as a landing site or debit gear for a retired action.
        if (action != Action.RELOCATE) {
            reject(player, episode, "Scout from home to choose a new spawn.")
            return
        }
        if (tag.getBoolean(RecoveryCustody.REQUESTED)) return // one request per episode
        if (tag.getBoolean(RecoveryCustody.FAILED)) {
            reject(player, episode, "Scout custody failed; normal Respawn remains available. See recovery location in chat.", false)
            return
        }
        val custody = runCatching { RecoveryCustody.secureForScout(player) }
            .onFailure { log.warn("Scout recovery check failed for episode $episode", it) }
        if (custody.getOrNull() == null) {
            if (tag.getBoolean(RecoveryCustody.FAILED)) {
                val location = tag.getString(RecoveryCustody.LOCATION)
                if (location.isNotEmpty()) player.sendSystemMessage(Component.literal(
                    "Scout stopped safely. Any items already moved are in the public cache: $location"))
                reject(player, episode, "Scout custody failed closed; normal Respawn remains available.", false)
            } else {
                tag.putBoolean(RecoveryCustody.FAILED, true)
                reject(player, episode, "Scout couldn't secure the old spawn cache. Use Respawn.", false)
            }
            return
        }
        if (watching) {
            beginScout(player)
            if (!PersonalRespawnService.isReselectingSpawn(player)) {
                sendWatch(player, error = "Relocation unavailable. Check chat for your cache location.")
                return
            }
            finishWatch(player, episode)
            return
        }
        val connection = player.connection ?: run {
            reject(player, episode, "Connection unavailable; recovery remains at the old spawn.")
            return
        }
        tag.putBoolean(RecoveryCustody.REQUESTED, true)
        ClassSelectorNetwork.CHANNEL.send(PacketDistributor.PLAYER.with { player }, ScoutStatusPacket(episode, true, true))
        nativeRespawn(player, episode)
        // Native respawn is synchronous but can also return without replacing the player.
        // Don't leave both buttons locked. READY keeps a retry from taking the gear twice.
        if (connection.player === player) {
            tag.remove(RecoveryCustody.REQUESTED)
            reject(player, episode, "Scout couldn't respawn you. Retry or use Respawn.")
        }
    }

    private fun reject(player: ServerPlayer, episode: UUID, message: String, available: Boolean = true) {
        if (RecoveryCustody.watching(player) && player.isSpectator && player.isAlive) {
            sendWatch(player, error = message)
            return
        }
        ClassSelectorNetwork.CHANNEL.send(PacketDistributor.PLAYER.with { player },
            ScoutStatusPacket(episode, available, false, message,
                location = player.persistentData.getString(RecoveryCustody.LOCATION)))
    }
}
