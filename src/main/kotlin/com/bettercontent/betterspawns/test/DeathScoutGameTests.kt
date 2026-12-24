package com.bettercontent.betterspawns.test

import com.bettercontent.betterspawns.ClassSelectorMod
import com.bettercontent.betterspawns.integration.OnboardingIntegration
import com.bettercontent.betterspawns.network.ClassSelectorNetwork
import com.bettercontent.betterspawns.network.FinalizeSelectionPacket
import com.bettercontent.betterspawns.network.ScoutRequestPacket
import com.bettercontent.betterspawns.network.ScoutStatusPacket
import com.bettercontent.betterspawns.respawn.PersonalRespawnPoint
import com.bettercontent.betterspawns.respawn.PersonalRespawnService
import com.bettercontent.betterspawns.respawn.RecoveryCache
import com.bettercontent.betterspawns.respawn.RecoveryCustody
import com.bettercontent.betterspawns.respawn.RecoveryRecordData
import com.mojang.authlib.GameProfile
import io.netty.buffer.Unpooled
import io.netty.channel.embedded.EmbeddedChannel
import net.minecraft.core.BlockPos
import net.minecraft.gametest.framework.GameTestGenerator
import net.minecraft.gametest.framework.GameTestHelper
import net.minecraft.gametest.framework.TestFunction
import net.minecraft.network.Connection
import net.minecraft.network.FriendlyByteBuf
import net.minecraft.network.protocol.PacketFlow
import net.minecraft.network.protocol.game.ClientboundCustomPayloadPacket
import net.minecraft.network.protocol.game.ServerboundCustomPayloadPacket
import net.minecraft.network.protocol.game.ServerboundClientCommandPacket
import net.minecraft.server.level.ServerPlayer
import net.minecraft.world.entity.decoration.ArmorStand
import net.minecraft.world.item.ItemStack
import net.minecraft.world.item.Items
import net.minecraft.world.level.GameType
import net.minecraft.world.level.block.Blocks
import net.minecraftforge.fml.ModList
import net.minecraftforge.gametest.GameTestHolder
import net.minecraftforge.network.NetworkDirection
import java.util.UUID

/** Paired server test: real Door finalization and PlayerList replacement, not a client click. */
@GameTestHolder(ClassSelectorMod.MOD_ID)
object DeathScoutGameTests {
    @JvmStatic
    @GameTestGenerator
    fun pairedTests(): List<TestFunction> {
        if (!ModList.get().isLoaded("better_deaths_door")) return emptyList()
        return listOf("immediate", "direct", "fail-closed", "watch-return", "watch-relocate",
            "watch-set-here", "retry", "watch-home").map { scenario ->
            TestFunction("scout-$scenario", "deathscout.$scenario", "better_spawns:betterspawnsgametests.empty",
                160, 0L, true) { request(it, scenario == "fail-closed", scenario == "immediate", scenario) }
        }
    }

    private fun request(helper: GameTestHelper, transientFailure: Boolean, immediate: Boolean, scenario: String) {
        val watch = scenario.startsWith("watch-") || scenario == "retry"
        val confirmSite = scenario in setOf("watch-set-here", "retry", "watch-home")
        val level = helper.level
        val players = level.server.playerList
        val id = UUID.randomUUID()
        val player = ServerPlayer(level.server, level, GameProfile(id, "ScoutFixture"))
        val wire = Connection(PacketFlow.SERVERBOUND)
        val channel = EmbeddedChannel(wire)
        var cameraTarget: ArmorStand? = null
        fun cleanup() {
            cameraTarget?.discard()
            players.getPlayer(id)?.let { players.remove(it); it.discard() }
            channel.finishAndReleaseAll()
        }
        fun step(tick: Long, action: () -> Unit) = helper.runAtTickTime(tick) {
            try { action() } catch (failure: Throwable) { cleanup(); throw failure }
        }
        players.placeNewPlayer(wire, player)
        val feet = BlockPos(3, 3, 3)
        val pos = helper.absolutePos(feet)
        helper.setBlock(feet.below(), Blocks.STONE)
        helper.setBlock(feet, Blocks.AIR)
        helper.setBlock(feet.above(), Blocks.AIR)
        val point = PersonalRespawnPoint(level.dimension().location().toString(), pos.x, pos.y, pos.z)
        val destination = pos.east(2)
        val chosen = point.copy(x = destination.x)
        PersonalRespawnService.setRespawnPoint(player, point)
        OnboardingIntegration.finalizeOnboarding(player, "spawn_only", OnboardingIntegration.buildSpawnId(point))
        player.setGameMode(GameType.SURVIVAL)
        player.setNoGravity(true)
        player.setPos(pos.x + 0.5, pos.y + 20.0, pos.z + 0.5)
        step(65) {
            player.invulnerableTime = 0
            player.hurt(player.damageSources().fellOutOfWorld(), 1000f)
            helper.assertTrue(player.isDeadOrDying && player.persistentData.hasUUID(RecoveryCustody.EPISODE),
                "Final death must arm Scout")
        }
        val clickTick = if (immediate) 66L else 110L
        step(clickTick) {
            // Supply a retained item after the native drop path, not a second copy of a drop.
            if (!watch) player.inventory.setItem(0, ItemStack(Items.DIAMOND, 17))
            val tag = player.persistentData
            val episode = tag.getUUID(RecoveryCustody.EPISODE)
            val expected = FriendlyByteBuf(Unpooled.buffer())
            try {
                ClassSelectorNetwork.CHANNEL.encodeMessage(ScoutStatusPacket(episode, true, false), expected)
                val advertised = channel.outboundMessages().filterIsInstance<ClientboundCustomPayloadPacket>().any { packet ->
                    if (packet.identifier.namespace != ClassSelectorMod.MOD_ID) return@any false
                    val data = packet.data
                    try { data == expected } finally { data.release() }
                }
                helper.assertTrue(advertised, "The dead client must receive an enabled Scout offer")
            } finally { expected.release() }
            // Temporarily make the origin unresolvable. Restore it after the first attempt,
            // with no second client request and no change to the player's saved spawn.
            if (transientFailure) tag.getCompound(RecoveryCustody.SCOUT_ORIGIN).putString("dimension", "missing:dimension")
            val first = if (watch) ScoutRequestPacket.Action.WATCH else ScoutRequestPacket.Action.RELOCATE
            val request = ClassSelectorNetwork.CHANNEL.toVanillaPacket(ScoutRequestPacket(episode, first), NetworkDirection.PLAY_TO_SERVER)
            player.connection.handleCustomPayload(request as ServerboundCustomPayloadPacket)
        }
        if (transientFailure) step(115) {
            helper.assertTrue(players.getPlayer(id) === player && player.inventory.getItem(0).count == 17 &&
                !player.persistentData.getBoolean(RecoveryCustody.REQUESTED), "No transfer or respawn before recovery")
            player.persistentData.getCompound(RecoveryCustody.SCOUT_ORIGIN).putString("dimension", point.dim)
        }
        if (watch) step(clickTick + 1) {
            val watcher = checkNotNull(players.getPlayer(id))
            helper.assertTrue(watcher.isSpectator && watcher.abilities.flying && watcher.abilities.invulnerable,
                "Watch must start with spectator abilities")
            // Vanilla redirects a spectator's attack into a camera attachment. Simulate a
            // follow-up combat click and a stale abilities write before the next server tick.
            val target = ArmorStand(level, watcher.x, watcher.y, watcher.z)
            cameraTarget = target
            level.addFreshEntity(target)
            watcher.attack(target)
            helper.assertTrue(watcher.camera === target, "Fixture must exercise vanilla spectator camera attachment")
            watcher.abilities.flying = false
            watcher.abilities.mayfly = false
            watcher.abilities.invulnerable = false
            val health = watcher.health
            helper.assertTrue(!watcher.hurt(watcher.damageSources().fellOutOfWorld(), 2f) && watcher.health == health,
                "Even damage bypassing normal invulnerability must not hit the death spectator")
        }
        if (watch) step(clickTick + 2) {
            val next = checkNotNull(players.getPlayer(id))
            helper.assertTrue(next !== player && next.isSpectator && RecoveryCustody.watching(next) &&
                !PersonalRespawnService.isReselectingSpawn(next) && PersonalRespawnService.getRespawnPoint(next) == point &&
                next.y > pos.y + 10 && RecoveryRecordData.get(level.server).records.values.none { it.owner == id },
                "Watch must enter at death without relocation or a cache")
            helper.assertTrue(next.camera === next && next.abilities.flying && next.abilities.mayfly &&
                next.abilities.invulnerable, "Watch must recover free flight and the player's own camera")
            // Source fixture has no Configurable Death. Supply the slot it would have restored on clone.
            next.inventory.setItem(0, ItemStack(Items.DIAMOND, 17))
            val episode = next.persistentData.getUUID(RecoveryCustody.EPISODE)
            val choice = when {
                scenario == "watch-return" -> ScoutRequestPacket.Action.RETURN
                else -> ScoutRequestPacket.Action.RELOCATE
            }
            fun send(packet: ScoutRequestPacket) {
                val wirePacket = ClassSelectorNetwork.CHANNEL.toVanillaPacket(packet, NetworkDirection.PLAY_TO_SERVER)
                next.connection.handleCustomPayload(wirePacket as ServerboundCustomPayloadPacket)
            }
            send(ScoutRequestPacket(UUID.randomUUID(), ScoutRequestPacket.Action.RELOCATE))
            helper.assertTrue(next.inventory.getItem(0).count == 17 && RecoveryCustody.watching(next), "Stale action changed watch")
            if (confirmSite) {
                // Prepare the landing column when the watcher arrives, not before the death delay.
                level.setBlockAndUpdate(destination.below(), Blocks.STONE.defaultBlockState())
                for (height in 0..2) level.setBlockAndUpdate(destination.above(height), Blocks.AIR.defaultBlockState())
                val watched = if (scenario == "retry") pos else destination
                next.setPos(watched.x + .5, watched.y + 1.5, watched.z + .5)
                val camera = next.position()
                send(ScoutRequestPacket(episode, ScoutRequestPacket.Action.SET_HERE))
                helper.assertTrue(RecoveryCustody.watching(next) && next.position() == camera &&
                    next.inventory.getItem(0).count == 17 && PersonalRespawnService.getRespawnPoint(next) == point &&
                    level.getBlockEntity(pos) == null && RecoveryRecordData.get(level.server).records.values.none { it.owner == id },
                    "Retired direct landing must preserve watch, old spawn and inventory without creating a cache")
                next.setPos(destination.x + .5, destination.y + 1.5, destination.z + .5)
            }
            send(ScoutRequestPacket(episode, choice))
            send(ScoutRequestPacket(episode, choice))
            if (scenario == "watch-set-here") {
                // A delayed Return from the same episode cannot cancel an accepted relocation.
                send(ScoutRequestPacket(episode, ScoutRequestPacket.Action.RETURN))
            }
        }
        if (transientFailure) step(135) {
            val tag = player.persistentData
            helper.assertTrue(players.getPlayer(id) === player && player.isDeadOrDying &&
                tag.getBoolean(RecoveryCustody.FAILED) && !tag.getBoolean(RecoveryCustody.REQUESTED) &&
                !tag.getBoolean(RecoveryCustody.READY) && !PersonalRespawnService.isReselectingSpawn(player),
                "Restoring the origin must not automatically retry relocation")
            val stack = player.inventory.getItem(0)
            helper.assertTrue(stack.`is`(Items.DIAMOND) && stack.count == 17 &&
                PersonalRespawnService.getRespawnPoint(player) == point &&
                RecoveryRecordData.get(level.server).records.values.none { it.owner == id } &&
                level.getBlockEntity(pos) !is RecoveryCache.CacheEntity,
                "Failed relocation must leave gear and spawn untouched without a cache")
            player.connection.handleClientCommand(ServerboundClientCommandPacket(
                ServerboundClientCommandPacket.Action.PERFORM_RESPAWN))
        }
        step(if (transientFailure) 140 else clickTick + 5) {
            val next = checkNotNull(players.getPlayer(id))
            helper.assertTrue(next !== player && player.connection.player === next && next.isAlive,
                "Respawn must replace the dead player on the same connection")
            if (transientFailure) {
                helper.assertTrue(!next.isSpectator && !PersonalRespawnService.isReselectingSpawn(next) &&
                    next.blockPosition() == pos && PersonalRespawnService.getRespawnPoint(next) == point &&
                    RecoveryRecordData.get(level.server).records.values.none { it.owner == id },
                    "Ordinary respawn must remain available at the old spawn after relocation fails")
                cleanup()
                helper.succeed()
                return@step
            }
            if (watch) helper.assertTrue(!RecoveryCustody.watching(next), "Choice must retire death spectator")
            if (scenario == "watch-return") {
                helper.assertTrue(!next.isSpectator && !next.abilities.flying && !next.abilities.invulnerable &&
                    next.inventory.getItem(0).count == 17 &&
                    next.blockPosition() == pos && RecoveryRecordData.get(level.server).records.values.none { it.owner == id },
                    "Return must keep the slot and land at the saved spawn without creating a cache")
                cleanup()
                helper.succeed()
                return@step
            }
            helper.assertTrue(next.isSpectator && PersonalRespawnService.isReselectingSpawn(next),
                "Scout must enter spawn reselection, not ordinary Survival")
            val record = RecoveryRecordData.get(level.server).records.values.single { it.owner == id }
            val shell = level.getBlockEntity(record.pages.single()) as? RecoveryCache.CacheEntity
            helper.assertTrue(shell?.recoveryId == record.id && shell.getItem(0).count == 17 &&
                next.inventory.items.none { it.`is`(Items.DIAMOND) }, "Only the recovery cache may retain the gear")
            if (confirmSite) {
                helper.assertTrue(next.blockPosition() == pos.above() && record.pages.single() == pos &&
                    !PersonalRespawnService.hasRespawnPoint(next), "Scouting must start over the home cache, not at the watch camera")
                fun confirm() {
                    val packet = FinalizeSelectionPacket.spawnOnly(point.dim, next.blockX, next.blockY, next.blockZ)
                    next.connection.handleCustomPayload(ClassSelectorNetwork.CHANNEL.toVanillaPacket(packet,
                        NetworkDirection.PLAY_TO_SERVER) as ServerboundCustomPayloadPacket)
                }
                if (scenario == "watch-home") {
                    confirm()
                    helper.assertTrue(next.isSpectator && PersonalRespawnService.isReselectingSpawn(next) &&
                        shell?.getItem(0)?.count == 17, "Confirming on the cache must leave scouting and custody intact")
                }
                next.setPos(destination.x + .5, destination.y + 1.5, destination.z + .5)
                if (scenario == "retry") {
                    level.setBlockAndUpdate(destination.below(), Blocks.BEDROCK.defaultBlockState())
                    confirm()
                    helper.assertTrue(next.isSpectator && PersonalRespawnService.isReselectingSpawn(next) &&
                        !PersonalRespawnService.hasRespawnPoint(next) && level.getBlockState(destination.below()).`is`(Blocks.BEDROCK) &&
                        shell?.getItem(0)?.count == 17 && next.inventory.items.none { it.`is`(Items.DIAMOND) },
                        "Rejected site must leave the terrain and home cache intact for an explicit retry")
                    level.setBlockAndUpdate(destination.below(), Blocks.STONE.defaultBlockState())
                }
                confirm()
                helper.assertTrue(next.gameMode.gameModeForPlayer == GameType.SURVIVAL && !next.abilities.flying &&
                    !PersonalRespawnService.isReselectingSpawn(next) && next.blockPosition() == destination &&
                    next.respawnPosition == destination && PersonalRespawnService.getRespawnPoint(next) == chosen &&
                    OnboardingIntegration.getStartingSite(next) == OnboardingIntegration.buildSpawnId(chosen) &&
                    shell?.getItem(0)?.count == 17 && next.inventory.items.none { it.`is`(Items.DIAMOND) },
                    "Expected survival at $destination with cached gear; got ${next.blockPosition()}, " +
                        "spawn=${next.respawnPosition}, ground=${level.getBlockState(destination.below())}, " +
                        "feet=${level.getBlockState(destination)}, head=${level.getBlockState(destination.above())}")
            }
            cleanup()
            helper.succeed()
        }
    }
}
