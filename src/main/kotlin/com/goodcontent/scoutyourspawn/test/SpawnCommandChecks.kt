package com.goodcontent.scoutyourspawn.test

import com.goodcontent.scoutyourspawn.integration.OnboardingIntegration
import com.goodcontent.scoutyourspawn.respawn.PersonalRespawnService
import com.goodcontent.scoutyourspawn.respawn.RecoveryRecordData
import com.goodcontent.scoutyourspawn.respawn.RespawnMarker
import com.mojang.authlib.GameProfile
import com.mojang.brigadier.exceptions.CommandSyntaxException
import io.netty.channel.embedded.EmbeddedChannel
import net.minecraft.core.BlockPos
import net.minecraft.core.NonNullList
import net.minecraft.gametest.framework.GameTestHelper
import net.minecraft.nbt.CompoundTag
import net.minecraft.network.Connection
import net.minecraft.network.protocol.PacketFlow
import net.minecraft.server.level.ServerPlayer
import net.minecraft.world.item.ItemStack
import net.minecraft.world.item.Items
import net.minecraft.world.level.GameType
import net.minecraft.world.level.block.Blocks
import java.util.UUID

internal fun verifySpawnCommands(helper: GameTestHelper) {
    val level = helper.level
    val server = level.server
    val source = server.createCommandSourceStack().withLevel(level).withSuppressedOutput()
    val data = RecoveryRecordData.get(server)
    val channels = mutableListOf<EmbeddedChannel>()
    val players = mutableListOf<ServerPlayer>()
    val fixtures = mutableListOf<UUID>()
    fun join(name: String): ServerPlayer {
        val player = ServerPlayer(server, level, GameProfile(UUID.randomUUID(), name))
        val wire = Connection(PacketFlow.SERVERBOUND)
        channels += EmbeddedChannel(wire)
        players += player
        server.playerList.placeNewPlayer(wire, player)
        player.persistentData.putBoolean(OnboardingIntegration.ONBOARDING_COMPLETE_TAG, true)
        player.setGameMode(GameType.SURVIVAL)
        return player
    }
    fun run(command: String, allowed: Boolean = true, permission: Int = 2) {
        try {
            val result = server.commands.dispatcher.execute("scout_your_spawn $command", source.withPermission(permission))
            helper.assertTrue(allowed && result == 1, "Unexpected result $result: $command")
        } catch (e: CommandSyntaxException) {
            helper.assertTrue(!allowed, "$command failed: ${e.message}")
        }
    }
    try {
        val first = join("SpawnAdminA")
        val second = join("SpawnAdminB")
        val feet = BlockPos(3, 3, 3)
        val pos = helper.absolutePos(feet)
        val coords = "${pos.x} ${pos.y} ${pos.z}"
        helper.setBlock(feet.below(), Blocks.STONE)
        helper.setBlock(feet, Blocks.AIR)
        helper.setBlock(feet.above(), Blocks.AIR)
        run("help")
        run("reload")
        run("setspawn SpawnAdminA $coords", false, 1)
        helper.assertTrue(!PersonalRespawnService.hasRespawnPoint(first), "Permission bypass")
        run("setspawn SpawnAdminA $coords")
        run("setspawn SpawnAdminB $coords")
        val shared = PersonalRespawnService.getRespawnPoint(second)
        run("getspawn SpawnAdminA")
        run("tp SpawnAdminA")
        helper.assertTrue(first.blockPosition() == pos, "Teleport must use assigned feet")
        helper.setBlock(feet.below(), Blocks.CHEST)
        run("marker repair SpawnAdminA", false)
        helper.assertBlockPresent(Blocks.CHEST, feet.below())
        helper.setBlock(feet.below(), Blocks.AIR)
        run("marker repair SpawnAdminA")
        helper.assertBlockPresent(RespawnMarker.BLOCK.get(), feet.below())
        run("scout SpawnAdminA")
        helper.assertTrue(first.isSpectator && PersonalRespawnService.isReselectingSpawn(first) &&
            !second.isSpectator && PersonalRespawnService.getRespawnPoint(second) == shared, "Scout crossed players")
        run("setspawn SpawnAdminA $coords")
        helper.assertTrue(!first.isSpectator && !PersonalRespawnService.isReselectingSpawn(first), "Scout still pending")
        fun record(player: ServerPlayer): RecoveryRecordData.Record {
            val id = UUID.randomUUID()
            fixtures += id
            val page = NonNullList.withSize(54, ItemStack.EMPTY)
            page[0] = ItemStack(Items.DIAMOND, 17)
            return RecoveryRecordData.Record(id, player.uuid, level.dimension().location().toString(),
                listOf(pos), listOf(page)).also(data::keep)
        }
        val own = record(first)
        own.inventories.single()[1] = ItemStack(Items.EMERALD, 3)
        val other = record(second)
        val uncertain = record(first)
        uncertain.beginAudit(listOf(RecoveryRecordData.AuditSlot("inventory:0", ItemStack(Items.GOLD_INGOT))), 1L)
        run("status SpawnAdminA")
        run("recovery list SpawnAdminA")
        for (slot in first.inventory.items.indices) first.inventory.items[slot] = ItemStack(Items.STONE)
        run("recovery restore SpawnAdminA", false)
        first.inventory.items[0] = ItemStack.EMPTY
        run("recovery restore SpawnAdminA", false, 1)
        run("recovery restore SpawnAdminA")
        helper.assertTrue(first.inventory.items[0].count == 17 && own.inventories.single()[0].isEmpty &&
            own.inventories.single()[1].count == 3, "Partial restore lost or duplicated gear")
        first.inventory.items[1] = ItemStack.EMPTY
        first.inventory.items[2] = ItemStack.EMPTY
        run("recovery restore SpawnAdminA")
        run("recovery restore SpawnAdminA", false)
        val loaded = RecoveryRecordData.load(data.save(CompoundTag())).records
        helper.assertTrue(loaded.getValue(own.id).empty() && loaded.getValue(other.id).inventories.single()[0].count == 17 &&
            loaded.getValue(uncertain.id).unresolved() && loaded.getValue(uncertain.id).inventories.single()[0].count == 17 &&
            first.inventory.items[1].count == 3 && first.inventory.items[2].isEmpty, "Recovery ownership or save mismatch")
    } finally {
        fixtures.forEach(data.records::remove)
        data.touch()
        players.forEach { server.playerList.remove(it); it.discard() }
        channels.forEach { it.finishAndReleaseAll() }
    }
    helper.succeed()
}
