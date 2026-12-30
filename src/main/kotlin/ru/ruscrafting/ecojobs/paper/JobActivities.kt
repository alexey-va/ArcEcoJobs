package ru.ruscrafting.ecojobs.paper

import org.bukkit.GameMode
import org.bukkit.entity.Item
import org.bukkit.entity.Player
import org.bukkit.event.EventHandler
import org.bukkit.event.EventPriority
import org.bukkit.event.HandlerList
import org.bukkit.event.Listener
import org.bukkit.event.player.PlayerFishEvent
import java.util.UUID

/** Both fishing paths and all manual work completions run on the server thread. */
internal class JobActivities(
    private val eligible: (Player, String) -> Boolean,
    private val dispatch: (Player, String, Double) -> Unit,
    private val nanoTime: () -> Long = System::nanoTime,
    private val reportFailure: (String, Exception) -> Unit = { _, failure -> throw failure },
) : Listener, AutoCloseable {
    private val hooks = linkedSetOf<UUID>()
    private val batches = linkedMapOf<UUID, Long>()
    private var closed = false
    private val lastFailures = mutableMapOf<String, Long>()

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    fun onFish(event: PlayerFishEvent) {
        // ArcFishing cancels this event at HIGHEST. Its mini-game reports the item grant separately.
        if (event.isCancelled || event.state != PlayerFishEvent.State.CAUGHT_FISH || event.caught !is Item) return
        caught(event.player, event.hook.uniqueId, event.expToDrop)
    }

    fun caught(player: Player, hookId: UUID, experience: Int) {
        // Claim before calling other plugins. A partial failure must never replay a payout.
        if (closed || !hooks.add(hookId)) return
        if (hooks.size > MAX_RECORDS) hooks.remove(hooks.first())
        if (experience <= 0 || !canWork(player, FISHERMAN)) return
        award(player, FISH_TRIGGER, experience.toDouble())
    }

    fun canOperate(player: Player): Boolean =
        !closed && player.gameMode == GameMode.SURVIVAL && canWork(player, MACHINIST)

    fun produced(player: Player) {
        if (!canOperate(player)) return
        val now = nanoTime()
        // Insertion order is chronological. Keep the cooldown through a rapid reconnect.
        val entries = batches.entries.iterator()
        while (entries.hasNext() && now - entries.next().value >= BATCH_NANOS) entries.remove()
        if (batches.size >= MAX_RECORDS || batches.putIfAbsent(player.uniqueId, now) != null) return
        award(player, PYLON_TRIGGER, 1.0)
    }

    // InvUI runs post-update callbacks inline. A failing economy plugin must not abort the
    // machine's own output handler. Never retry a trigger that may already have paid.
    private fun award(player: Player, trigger: String, amount: Double) {
        try {
            dispatch(player, trigger, amount)
        } catch (failure: Exception) {
            val now = nanoTime()
            val last = lastFailures[trigger]
            if (last == null || now - last >= 60_000_000_000L) {
                lastFailures[trigger] = now
                reportFailure(trigger, failure)
            }
        }
    }

    private fun canWork(player: Player, job: String): Boolean =
        player.isOnline && !player.isDead && !player.hasMetadata("NPC") &&
            (player.gameMode == GameMode.SURVIVAL || player.gameMode == GameMode.ADVENTURE) &&
            !player.world.name.startsWith("arcevents", ignoreCase = true) && eligible(player, job)

    override fun close() {
        closed = true
        HandlerList.unregisterAll(this)
        hooks.clear()
        batches.clear()
    }

    companion object {
        const val FISHERMAN = "fisherman"
        const val MACHINIST = "machinist"
        const val FISH_TRIGGER = "arcecojobs_fish_caught"
        const val PYLON_TRIGGER = "arcecojobs_pylon_work"
        private const val BATCH_NANOS = 3_000_000_000L
        private const val MAX_RECORDS = 4096
    }
}
