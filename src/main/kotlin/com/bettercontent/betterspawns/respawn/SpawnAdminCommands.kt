package com.bettercontent.betterspawns.respawn

import com.bettercontent.betterspawns.ClassSelectorScope
import com.bettercontent.betterspawns.embark.SelectionDataRepository
import com.bettercontent.betterspawns.integration.OnboardingIntegration
import com.bettercontent.betterspawns.network.ClassSelectorNetwork
import com.bettercontent.betterspawns.network.RequestOpenMenuPacket
import com.bettercontent.betterspawns.network.SelectionNoticePacket
import com.bettercontent.betterspawns.network.SyncClassesPacket
import com.mojang.brigadier.context.CommandContext
import com.mojang.brigadier.exceptions.SimpleCommandExceptionType
import net.minecraft.commands.CommandSourceStack
import net.minecraft.commands.Commands.argument
import net.minecraft.commands.Commands.literal
import net.minecraft.commands.arguments.EntityArgument
import net.minecraft.commands.arguments.coordinates.BlockPosArgument
import net.minecraft.core.BlockPos
import net.minecraft.core.Direction
import net.minecraft.network.chat.Component
import net.minecraft.server.level.ServerLevel
import net.minecraft.server.level.ServerPlayer
import net.minecraft.world.item.ItemStack
import net.minecraft.world.level.block.Blocks
import net.minecraftforge.network.PacketDistributor

internal object SpawnAdminCommands {
    private val service = PersonalRespawnService
    private const val HELP = """/better_spawns (operator, online players)
status <player> | getspawn <player> | tp <player> (send player home)
setspawn <player> <x> <y> <z> (feet, command dimension; replaces floor)
scout <player> (start reselection) | marker repair <player>
recovery list <player> | recovery restore <player> (empty slots only)
open <targets> | resetrespawn <targets> | reload | help"""

    fun root() = literal("better_spawns").requires { it.hasPermission(2) }
        .executes { it.source.reply(HELP) }
        .then(literal("help").executes { it.source.reply(HELP) })
        .then(playerCommand("status") { player ->
            val tag = player.persistentData
            "spawn=${service.getRespawnPoint(player)?.location() ?: "unset"}, " +
                "onboarded=${OnboardingIntegration.hasCompletedOnboarding(player)}, " +
                "reselecting=${service.isReselectingSpawn(player)}, spectator=${player.isSpectator}, " +
                "scoutRequested=${tag.getBoolean(RecoveryCustody.REQUESTED)}, " +
                "custodyFailed=${tag.getBoolean(RecoveryCustody.FAILED)}\n${listRecovery(player)}"
        })
        .then(playerCommand("getspawn") { point(it).location() })
        .then(playerCommand("tp", ::teleport))
        .then(literal("setspawn").then(argument("player", EntityArgument.player())
            .then(argument("pos", BlockPosArgument.blockPos()).executes(::setSpawn))))
        .then(playerCommand("scout") { player ->
            requireReady(player)
            if (!service.isReselectingSpawn(player) && !service.beginSpawnReselection(player))
                fail("Cannot switch player to spectator; spawn unchanged.")
            ClassSelectorNetwork.CHANNEL.send(PacketDistributor.PLAYER.with { player }, RequestOpenMenuPacket(true))
            "Opened spawn reselection. Inventory unchanged."
        })
        .then(literal("marker").then(playerCommand("repair", ::repair)))
        .then(literal("recovery").then(playerCommand("list", ::listRecovery))
            .then(playerCommand("restore", ::restore)))
        .then(literal("reload").executes { ctx ->
            val server = ctx.source.server
            val selection = try { SelectionDataRepository.load(server) }
                catch (e: Exception) { fail("Selection reload failed: ${e.message}") }
            val sync = SyncClassesPacket.fromSelectionData(ClassSelectorScope.isActiveIn(server), selection)
            server.playerList.players.forEach { player ->
                ClassSelectorNetwork.CHANNEL.send(PacketDistributor.PLAYER.with { player }, sync)
            }
            ctx.source.reply("Reloaded Scout Your Spawn selection data: ${selection.mode}.")
        })

    private fun playerCommand(name: String, action: (ServerPlayer) -> String) = literal(name)
        .then(argument("player", EntityArgument.player()).executes { ctx ->
            val player = EntityArgument.getPlayer(ctx, "player")
            ctx.source.reply("${player.scoreboardName}: ${action(player)}")
        })

    private fun CommandSourceStack.reply(text: String): Int {
        sendSuccess({ Component.literal(text) }, false)
        return 1
    }

    private fun fail(message: String): Nothing = throw SimpleCommandExceptionType(Component.literal(message)).create()
    private fun point(player: ServerPlayer) = service.getRespawnPoint(player) ?: fail("No assigned spawn.")
    private fun PersonalRespawnPoint.location() = "$dim $x $y $z"
    private fun PersonalRespawnPoint.feet() = BlockPos(x, y, z)
    private fun requireReady(player: ServerPlayer) {
        if (!player.isAlive || !OnboardingIntegration.hasCompletedOnboarding(player))
            fail("Player must be alive and have completed onboarding.")
    }

    private fun checkSite(level: ServerLevel, feet: BlockPos) {
        if (!level.isInWorldBounds(feet.below()) || !level.isInWorldBounds(feet.above()) ||
            !level.worldBorder.isWithinBounds(feet) || !level.hasChunkAt(feet))
            fail("Site must be loaded and within world bounds.")
    }

    private fun setSpawn(ctx: CommandContext<CommandSourceStack>): Int {
        val player = EntityArgument.getPlayer(ctx, "player")
        requireReady(player)
        val level = ctx.source.level
        val feet = BlockPosArgument.getLoadedBlockPos(ctx, "pos")
        checkSite(level, feet)
        val floor = feet.below()
        val base = level.getBlockState(floor)
        if (!level.isEmptyBlock(feet) || !level.isEmptyBlock(feet.above()) ||
            !base.isFaceSturdy(level, floor, Direction.UP) || base.hasBlockEntity() ||
            (!base.`is`(RespawnMarker.BLOCK.get()) && base.getDestroySpeed(level, floor) < 0f))
            fail("Need clear feet and head over a solid, replaceable floor or existing marker.")
        val point = PersonalRespawnPoint(level.dimension().location().toString(), feet.x, feet.y, feet.z)
        val site = PreparedRespawnPoint(point, false, false)
        val scouting = service.isReselectingSpawn(player)
        if (scouting) service.completeSpawnReselection(player, site)
        else service.commitPreparedRespawnPoint(player, site)
        OnboardingIntegration.recordStartingSite(player, OnboardingIntegration.buildSpawnId(point))
        if (scouting) {
            service.releasePlayerFromSpectator(player)
            ClassSelectorNetwork.CHANNEL.send(PacketDistributor.PLAYER.with { player },
                SelectionNoticePacket("An operator assigned your spawn: ${point.location()}", false, true))
            if (player.isSpectator) fail("Spawn assigned, but game mode change was blocked. Player is still in spectator.")
        }
        return ctx.source.reply("${player.scoreboardName}: assigned ${point.location()}.")
    }

    private fun repair(player: ServerPlayer): String {
        val point = point(player)
        val level = service.resolveLevel(player.server, point.dim) ?: fail("Unknown spawn dimension.")
        val floor = point.feet().below()
        checkSite(level, point.feet())
        val state = level.getBlockState(floor)
        if (state.`is`(RespawnMarker.BLOCK.get())) return "Marker already present."
        if (!state.isAir && !state.`is`(Blocks.CRYING_OBSIDIAN)) fail("Marker site occupied; no blocks changed.")
        if (!level.setBlockAndUpdate(floor, RespawnMarker.BLOCK.get().defaultBlockState())) fail("Marker repair failed.")
        return "Repaired marker below ${point.location()}."
    }

    private fun teleport(player: ServerPlayer): String {
        requireReady(player)
        val point = point(player)
        val level = service.resolveLevel(player.server, point.dim) ?: fail("Unknown spawn dimension.")
        var feet = point.feet()
        checkSite(level, feet)
        val cache = level.getBlockState(feet).`is`(RecoveryCache.BLOCK.get())
        if (cache) feet = feet.above()
        if (!level.isInWorldBounds(feet.above()) || !level.isEmptyBlock(feet) || !level.isEmptyBlock(feet.above()) ||
            (!cache && !level.getBlockState(feet.below()).`is`(RespawnMarker.BLOCK.get())))
            fail("Unsafe landing; repair or reassign the spawn first.")
        player.teleportTo(level, feet.x + 0.5, feet.y.toDouble(), feet.z + 0.5, player.yRot, player.xRot)
        return "Teleported to ${level.dimension().location()} ${feet.toShortString()}."
    }

    private fun listRecovery(player: ServerPlayer): String = RecoveryRecordData.get(player.server).records.values
        .filter { it.owner == player.uuid && (!it.empty() || it.unresolved()) }
        .joinToString("\n") { record ->
            val positions = record.pages.distinct().joinToString("; ") { it.toShortString() }
            val stacks = record.inventories.sumOf { page -> page.count { !it.isEmpty } }
            "${record.dimension} $positions: $stacks stacks" + if (record.unresolved()) " (manual review)" else ""
        }.ifEmpty { "No recovery records." }

    private fun restore(player: ServerPlayer): String {
        requireReady(player)
        if (player.isSpectator || service.isReselectingSpawn(player)) fail("Finish scouting before restoring gear.")
        val data = RecoveryRecordData.get(player.server)
        val items = player.inventory.items
        val free = items.indices.filter { items[it].isEmpty }.iterator()
        var moved = 0
        var remaining = 0
        // Only authoritative public slots, never audit snapshots. Move whole stacks on the server thread.
        for (record in data.records.values) {
            if (record.owner != player.uuid || record.unresolved()) continue
            for (page in record.inventories) for (slot in page.indices) {
                val stack = page[slot]
                if (stack.isEmpty) continue
                if (!free.hasNext()) { remaining++; continue }
                page[slot] = ItemStack.EMPTY
                items[free.next()] = stack
                moved++
            }
        }
        if (moved == 0) fail(if (remaining > 0) "No empty inventory slots." else "No verified stacks to restore.")
        data.touch()
        player.inventory.setChanged()
        player.containerMenu.broadcastChanges()
        return "Restored $moved stacks; $remaining verified stacks remain in recovery."
    }
}
