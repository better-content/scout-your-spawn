package com.goodcontent.scoutyourspawn

import com.goodcontent.scoutyourspawn.kit.KitApplicator
import com.goodcontent.scoutyourspawn.integration.OnboardingIntegration
import com.goodcontent.scoutyourspawn.integration.DoorBridgeAvailability
import com.goodcontent.scoutyourspawn.respawn.RecoveryCustody
import com.goodcontent.scoutyourspawn.integration.OnboardingVisibilitySync
import com.goodcontent.scoutyourspawn.embark.SelectionDataRepository
import com.goodcontent.scoutyourspawn.network.ClassSelectorNetwork
import com.goodcontent.scoutyourspawn.network.SyncClassesPacket
import com.goodcontent.scoutyourspawn.respawn.PersonalRespawnService
import com.goodcontent.scoutyourspawn.respawn.RespawnMarker
import net.minecraftforge.fml.javafmlmod.FMLJavaModLoadingContext
import net.minecraft.server.level.ServerPlayer
import net.minecraftforge.event.OnDatapackSyncEvent
import net.minecraftforge.event.entity.player.PlayerEvent
import net.minecraftforge.event.entity.player.PlayerEvent.PlayerLoggedInEvent
import net.minecraftforge.event.server.ServerAboutToStartEvent
import net.minecraftforge.eventbus.api.SubscribeEvent
import net.minecraftforge.fml.common.Mod
import net.minecraftforge.network.PacketDistributor

@Mod(ClassSelectorMod.MOD_ID)
class ClassSelectorMod {
    init {
        RespawnMarker.register(FMLJavaModLoadingContext.get().modEventBus)
        com.goodcontent.scoutyourspawn.respawn.RecoveryCache.register(FMLJavaModLoadingContext.get().modEventBus)
        if (com.goodcontent.scoutyourspawn.integration.DoorBridgeAvailability.available())
            com.goodcontent.scoutyourspawn.respawn.DeathScoutIntegration.register()
        ClassSelectorNetwork.register()
    }

    companion object {
        const val MOD_ID = "scout_your_spawn"
    }
}

@Mod.EventBusSubscriber(modid = ClassSelectorMod.MOD_ID)
object ServerEvents {
    @JvmStatic
    @SubscribeEvent
    fun onServerAboutToStart(event: ServerAboutToStartEvent) {
        // Fail fast during initial startup if active selection config syntax is invalid.
        SelectionDataRepository.load(event.server)
    }

    @JvmStatic
    @SubscribeEvent
    fun onDatapackSync(event: OnDatapackSyncEvent) {
        val selectionData = SelectionDataRepository.load(event.playerList.server)
        val activeInWorld = ClassSelectorScope.isActiveIn(event.playerList.server)

        if (event.player != null) {
            ClassSelectorNetwork.CHANNEL.send(
                PacketDistributor.PLAYER.with { event.player },
                SyncClassesPacket.fromSelectionData(activeInWorld, selectionData)
            )
            return
        }

        event.playerList.players.forEach { online ->
            ClassSelectorNetwork.CHANNEL.send(
                PacketDistributor.PLAYER.with { online },
                SyncClassesPacket.fromSelectionData(activeInWorld, selectionData)
            )
        }
    }

    @JvmStatic
    @SubscribeEvent
    fun onPlayerJoin(event: PlayerLoggedInEvent) {
        val player = event.entity as? ServerPlayer ?: return
        val selectionData = SelectionDataRepository.getOrLoad()
        val activeInWorld = ClassSelectorScope.isActiveIn(player.server)
        ClassSelectorNetwork.CHANNEL.send(
            PacketDistributor.PLAYER.with { player },
            SyncClassesPacket.fromSelectionData(activeInWorld, selectionData)
        )
        OnboardingVisibilitySync.sync(player.server)

        if (!activeInWorld) {
            return
        }

        if (!OnboardingIntegration.hasCompletedOnboarding(player)) {
            // An unfinished first scout rejoins in spectator mode at its saved position.
            val arriving = !player.isSpectator
            if (PersonalRespawnService.enterSpectator(player)) {
                PersonalRespawnService.openScouting(player, arrival = arriving)
            }
            return
        }

        if (RecoveryCustody.watching(player)) {
            if (DoorBridgeAvailability.available()) return // Door's login handler resumes the episode.
            player.persistentData.remove(RecoveryCustody.WATCH)
        }
        if (PersonalRespawnService.isReselectingSpawn(player)) {
            if (PersonalRespawnService.enterSpectator(player)) {
                PersonalRespawnService.openScouting(player, arrival = false)
            }
        } else {
            PersonalRespawnService.releasePlayerFromSpectator(player)
        }
    }

    @JvmStatic
    @SubscribeEvent
    fun onClone(event: PlayerEvent.Clone) {
        if (!event.isWasDeath) return
        val original = event.original as? ServerPlayer ?: return
        val cloned = event.entity as? ServerPlayer ?: return
        val selected = original.persistentData.getString(KitApplicator.SELECTED_CLASS_TAG)
        if (selected.isNotBlank()) {
            cloned.persistentData.putString(KitApplicator.SELECTED_CLASS_TAG, selected)
        }
        PersonalRespawnService.copyRespawnPoint(original, cloned)
        OnboardingIntegration.copyPersistentState(original, cloned)
        PersonalRespawnService.scheduleRespawnProtection(cloned)
    }

    @JvmStatic
    @SubscribeEvent
    fun onPlayerLogout(event: PlayerEvent.PlayerLoggedOutEvent) {
        val player = event.entity as? ServerPlayer ?: return
        OnboardingVisibilitySync.sync(player.server)
    }
}
