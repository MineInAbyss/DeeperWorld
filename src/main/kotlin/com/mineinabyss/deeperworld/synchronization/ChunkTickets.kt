package com.mineinabyss.deeperworld.synchronization

import org.bukkit.Bukkit
import org.bukkit.Location
import org.bukkit.World
import org.bukkit.plugin.Plugin
import java.util.UUID

data class ChunkRef(val worldId: UUID, val x: Int, val z: Int) {
    val world: World? get() = Bukkit.getWorld(worldId)

    constructor(location: Location) : this(location.world.uid, location.blockX shr 4, location.blockZ shr 4)
}

/**
 * Bukkit keeps a single ticket per plugin and chunk, so without counting one owner releasing would drop the chunk for every other owner
 */
class ChunkTickets(private val plugin: Plugin) {
    private val owners = mutableMapOf<ChunkRef, MutableSet<Any>>()
    private val chunksByOwner = mutableMapOf<Any, MutableSet<ChunkRef>>()

    fun acquire(chunk: ChunkRef, owner: Any) {
        val chunkOwners = owners.getOrPut(chunk) { mutableSetOf() }
        val isFirst = chunkOwners.isEmpty()
        // The load below completes on the spot for a chunk still in memory, so the owner has to be known before it
        chunkOwners += owner
        chunksByOwner.getOrPut(owner) { mutableSetOf() } += chunk
        if (!isFirst) return

        val world = chunk.world ?: return

        // addPluginChunkTicket loads synchronously, so load first and skip the ticket if every owner left meanwhile
        world.getChunkAtAsync(chunk.x, chunk.z).thenAccept {
            if (owners[chunk]?.isNotEmpty() == true) world.addPluginChunkTicket(chunk.x, chunk.z, plugin)
        }
    }

    fun releaseAll(owner: Any) {
        chunksByOwner.remove(owner)?.forEach { chunk ->
            val chunkOwners = owners[chunk] ?: return@forEach

            chunkOwners -= owner
            if (chunkOwners.isNotEmpty()) return@forEach

            owners -= chunk
            chunk.world?.removePluginChunkTicket(chunk.x, chunk.z, plugin)
        }
    }
}
