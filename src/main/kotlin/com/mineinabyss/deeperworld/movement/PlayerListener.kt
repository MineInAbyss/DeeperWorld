package com.mineinabyss.deeperworld.movement

import com.mineinabyss.deeperworld.deeperWorld
import com.mineinabyss.deeperworld.player.canMoveSections
import com.mineinabyss.deeperworld.sections.inSectionTransition
import com.mineinabyss.deeperworld.sections.section
import com.mineinabyss.idofront.location.up
import com.mineinabyss.idofront.messaging.error
import org.bukkit.GameMode.CREATIVE
import org.bukkit.event.EventHandler
import org.bukkit.event.Listener
import org.bukkit.event.player.PlayerTeleportEvent
import org.bukkit.event.player.PlayerTeleportEvent.TeleportCause.ENDER_PEARL
import org.bukkit.event.player.PlayerQuitEvent
import org.bukkit.event.vehicle.VehicleEnterEvent
import org.bukkit.event.vehicle.VehicleExitEvent

class PlayerListener : Listener {
    @EventHandler
    fun PlayerTeleportEvent.onPlayerTeleport() {
        if (player.gameMode == CREATIVE || !player.canMoveSections) return
        if (cause != ENDER_PEARL && cause != PlayerTeleportEvent.TeleportCause.CONSUMABLE_EFFECT) return
        if (from.world !in deeperWorld.config.worlds) return

        val toSection = to.section
        if (toSection != null && toSection == from.section && !to.inSectionTransition) return

        player.error("Teleportation is disabled between Layers and Sections.")
        isCancelled = true
    }

    @EventHandler
    fun PlayerQuitEvent.onQuit() {
        deeperWorld.players.removePlayer(player)
    }

    @EventHandler
    fun VehicleEnterEvent.onEnterVehicle() {
        if (vehicle.world !in deeperWorld.config.worlds) return
        if (vehicle.location.up(1).section != null) return
        entered.error("The Abyss prevents you from mounting here...")
        isCancelled = true
    }

    @EventHandler
    fun VehicleExitEvent.onExitVehicle() {
        if (vehicle.world !in deeperWorld.config.worlds) return
        if (vehicle.location.up(1).section != null) return
        exited.error("The Abyss prevents you from dismounting here...")
        isCancelled = true
    }
}
