package com.bettercontent.betterspawns.test

import com.bettercontent.betterspawns.ClassSelectorMod
import com.bettercontent.betterspawns.integration.OnboardingIntegration
import com.bettercontent.betterspawns.network.ClassSelectorNetwork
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
import net.minecraft.server.level.ServerPlayer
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
        return listOf("direct", "retry").map { scenario ->
            TestFunction("scout-$scenario", "deathscout.$scenario", "better_spawns:betterspawnsgametests.empty",
                160, 0L, true) { request(it, scenario == "retry") }
        }
    }

    private fun request(helper: GameTestHelper, transientFailure: Boolean) {
        val level = helper.level
        val players = level.server.playerList
        val id = UUID.randomUUID()
        val player = ServerPlayer(level.server, level, GameProfile(id, "ScoutFixture"))
        val wire = Connection(PacketFlow.SERVERBOUND)
        val channel = EmbeddedChannel(wire)
        fun cleanup() {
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
        step(110) {
            // Supply a retained item after the native drop path, not a second copy of a drop.
            player.inventory.setItem(0, ItemStack(Items.DIAMOND, 17))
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
            val request = ClassSelectorNetwork.CHANNEL.toVanillaPacket(ScoutRequestPacket(episode), NetworkDirection.PLAY_TO_SERVER)
            player.connection.handleCustomPayload(request as ServerboundCustomPayloadPacket)
        }
        if (transientFailure) step(115) {
            helper.assertTrue(players.getPlayer(id) === player && player.inventory.getItem(0).count == 17 &&
                !player.persistentData.getBoolean(RecoveryCustody.REQUESTED), "No transfer or respawn before recovery")
            player.persistentData.getCompound(RecoveryCustody.SCOUT_ORIGIN).putString("dimension", point.dim)
        }
        step(if (transientFailure) 135 else 115) {
            val next = checkNotNull(players.getPlayer(id))
            helper.assertTrue(next !== player && player.connection.player === next && next.isAlive,
                "Scout must replace the dead player on the same connection")
            helper.assertTrue(next.isSpectator && PersonalRespawnService.isReselectingSpawn(next),
                "Scout must enter spawn reselection, not ordinary Survival")
            val record = RecoveryRecordData.get(level.server).records.values.single { it.owner == id }
            val shell = level.getBlockEntity(record.pages.single()) as? RecoveryCache.CacheEntity
            helper.assertTrue(shell?.recoveryId == record.id && shell.getItem(0).count == 17 &&
                next.inventory.items.none { it.`is`(Items.DIAMOND) }, "Only the recovery cache may retain the gear")
            cleanup()
            helper.succeed()
        }
    }
}
