package com.goodcontent.scoutyourspawn.client

import com.goodcontent.scoutyourspawn.ClassSelectorMod
import com.goodcontent.scoutyourspawn.respawn.RecoveryCache
import net.minecraftforge.client.event.RegisterColorHandlersEvent
import com.goodcontent.scoutyourspawn.embark.SelectionMode
import com.goodcontent.scoutyourspawn.integration.DoorBridgeAvailability
import com.goodcontent.hudnotifications.PersistentNotices
import com.goodcontent.hudnotifications.NoticeTheme
import com.mojang.blaze3d.platform.InputConstants
import net.minecraft.client.KeyMapping
import net.minecraft.client.Minecraft
import net.minecraft.client.gui.screens.Screen
import net.minecraft.network.chat.Component
import net.minecraftforge.api.distmarker.Dist
import net.minecraftforge.client.event.RegisterKeyMappingsEvent
import net.minecraftforge.client.event.RenderGuiEvent
import net.minecraftforge.event.TickEvent
import net.minecraftforge.eventbus.api.SubscribeEvent
import net.minecraftforge.fml.common.Mod
import org.lwjgl.glfw.GLFW

@Mod.EventBusSubscriber(modid = ClassSelectorMod.MOD_ID, value = [Dist.CLIENT], bus = Mod.EventBusSubscriber.Bus.MOD)
object ClientModEvents {
    @JvmStatic
    @SubscribeEvent
    fun registerCacheTint(event: RegisterColorHandlersEvent.Block) {
        event.register({ _, _, _, _ -> 0x52EADD }, RecoveryCache.BLOCK.get())
    }

    val openClassMenuKey: KeyMapping = KeyMapping(
        "key.scout_your_spawn.open_menu",
        InputConstants.Type.KEYSYM,
        GLFW.GLFW_KEY_K,
        "key.categories.scout_your_spawn"
    )
    @JvmStatic
    @SubscribeEvent
    fun registerKeys(event: RegisterKeyMappingsEvent) {
        event.register(openClassMenuKey)
    }
}

@Mod.EventBusSubscriber(modid = ClassSelectorMod.MOD_ID, value = [Dist.CLIENT])
object ClientForgeEvents {
    private const val INSTRUCTION_BACKGROUND = 0xB80A0D12.toInt()
    private var waitingForKeyRelease = false

    internal fun onScoutOpened(arrival: Boolean) {
        // The same key starts scouting and confirms a site. Discard the opening press,
        // including any repeats queued while the server was handling the transition.
        val key = ClientModEvents.openClassMenuKey
        while (key.consumeClick()) Unit
        waitingForKeyRelease = key.isDown
        ScoutArrival.reset(arrival)
    }

    @JvmStatic
    @SubscribeEvent
    fun onClientTick(event: TickEvent.ClientTickEvent) {
        if (event.phase != TickEvent.Phase.END) return
        val mc = Minecraft.getInstance()
        val player = mc.player
        DoorBridgeAvailability.registerClient()

        if (player == null) {
            DoorBridgeAvailability.disconnectedClient()
            ScoutTargets.clear()
            OnboardingPlayerVisibility.clear(mc)
            ClassSelectionState.reset()
            ScoutArrival.reset()
            return
        }

        OnboardingPlayerVisibility.tick(mc)
        ScoutArrival.tick(mc)
        if (ClassSelectionState.noticeTicksRemaining > 0) {
            ClassSelectionState.noticeTicksRemaining--
            if (ClassSelectionState.noticeTicksRemaining == 0) ClassSelectionState.noticeText = null
        }

        val key = ClientModEvents.openClassMenuKey
        if (waitingForKeyRelease) {
            while (key.consumeClick()) Unit
            waitingForKeyRelease = key.isDown
        } else if (ClassSelectionState.activeInCurrentWorld && ClassSelectionState.selectionRequired && key.consumeClick()) {
            if (Screen.hasShiftDown()) {
                when (ClassSelectionState.selectionMode) {
                    SelectionMode.NONE -> ClientOnboardingActions.submitSpawnOnly(mc)
                    SelectionMode.CLASS -> ClassSelectionState.lockedClassId?.let(ClientOnboardingActions::submitClassSelection)
                    SelectionMode.EMBARK_POINTS -> ClientOnboardingActions.submitEmbarkSelection(ClassSelectionState.selectedEmbarkPurchases())
                    SelectionMode.PROGRESSION -> Unit
                }
            } else if (ClassSelectionState.selectionMode == SelectionMode.NONE) {
                ClassSelectionState.showNotice("Press Shift+${ClientModEvents.openClassMenuKey.translatedKeyMessage.string} here to set your spawn and begin.")
            } else if (ClassSelectionState.hasSelectionOptions()) {
                openSelectionScreen(mc)
            } else {
                ClassSelectionState.showNotice("Starting options are still syncing.")
            }
        }

        if (ClassSelectionState.promptOpen && mc.screen == null) {
            ClassSelectionState.promptOpen = false
            if (ClassSelectionState.selectionMode != SelectionMode.NONE && ClassSelectionState.hasSelectionOptions()) {
                openSelectionScreen(mc)
            }
        }
    }

    @JvmStatic
    @SubscribeEvent
    fun contributeGuidance(event: PersistentNotices) {
        val state = ClassSelectionState
        if (!state.activeInCurrentWorld || !state.selectionRequired) return
        val key = ClientModEvents.openClassMenuKey.translatedKeyMessage
        fun action(id: String, binding: Component) {
            event.put(PersistentNotices.Side.LEFT, "scout_your_spawn:$id", PersistentNotices.Row(
                Component.translatable("hud.scout_your_spawn.$id"), binding, NoticeTheme.SPAWN))
        }
        val begin = Component.translatable("hud.scout_your_spawn.shift", key)
        when (state.selectionMode) {
            SelectionMode.NONE -> action("begin_here", begin)
            SelectionMode.CLASS -> {
                action("class_site", key)
                if (state.lockedRespawn != null && state.lockedClassId != null) action("begin", begin)
            }
            SelectionMode.EMBARK_POINTS -> {
                action("supplies_site", key)
                if (state.lockedRespawn != null && state.embarkItems.any { (state.embarkPurchases[it.id] ?: 0) > 0 }) {
                    action("begin", begin)
                }
            }
            SelectionMode.PROGRESSION -> return
        }
    }

    @JvmStatic
    @SubscribeEvent
    fun onRenderGui(event: RenderGuiEvent.Post) {
        val mc = Minecraft.getInstance()
        if (mc.options.hideGui || mc.player == null || mc.screen != null) return
        ScoutTargets.draw(mc, event.guiGraphics, event.window.guiScaledWidth, event.window.guiScaledHeight)
        val notice = ClassSelectionState.noticeText?.let { Component.literal(it) } ?: return
        val font = mc.font
        val maxWidth = (event.window.guiScaledWidth - 24).coerceIn(1, 320)
        val lines = font.split(notice, maxWidth)
        val boxWidth = lines.maxOfOrNull(font::width) ?: return
        val x = 8
        val y = 8
        event.guiGraphics.fill(x - 4, y - 4, x + boxWidth + 4, y + lines.size * 10 + 4, INSTRUCTION_BACKGROUND)
        lines.forEachIndexed { index, line ->
            event.guiGraphics.drawString(font, line, x, y + index * 10, 0xD58A8A)
        }
    }

    private fun openSelectionScreen(mc: Minecraft) {
        when (ClassSelectionState.selectionMode) {
            SelectionMode.NONE -> {}
            SelectionMode.CLASS -> mc.setScreen(ClassSelectionScreen(ClassSelectionState.kits))
            SelectionMode.EMBARK_POINTS -> mc.setScreen(
                EmbarkSelectionScreen(ClassSelectionState.embarkItems, ClassSelectionState.pointQuota)
            )
            SelectionMode.PROGRESSION -> {}
        }
    }
}
