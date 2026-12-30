package ru.ruscrafting.ecojobs.industry

import ru.arc.core.ScheduledTask
import java.util.UUID

/** One confirmed manual start can consume exactly one machine result. All calls are on the server thread. */
internal class ManualMachinesWork<K : Any, T : Any>(
    private val later: (Long, () -> Unit) -> ScheduledTask?,
    private val completed: (UUID, K) -> Unit,
) {
    private inner class Run(val key: K, val player: UUID, val output: K?, val matches: (T?) -> Boolean) {
        var timer: ScheduledTask? = null
    }

    private val running = mutableMapOf<K, Run>()
    private val drops = mutableMapOf<K, Run>()
    val expectsDrops: Boolean get() = drops.isNotEmpty()
    fun expectsDrop(at: K): Boolean = at in drops

    fun watch(key: K, player: UUID, ticks: Long, output: K? = null, matches: (T?) -> Boolean) {
        schedule(Run(key, player, output, matches), ticks) {
            // A timer can verify a stored result. It cannot replace a missing physical drop.
            if (output == null && matches(null)) completed(player, key)
        }
    }

    /** Some machines only choose a recipe on their next tick. A deposit alone never earns credit. */
    fun inspectStart(key: K, player: UUID, ticks: Long, inspect: () -> Unit) {
        schedule(Run(key, player, null) { false }, ticks, inspect)
    }

    private fun schedule(run: Run, ticks: Long, onTimer: () -> Unit) {
        val key = run.key
        val output = run.output
        cancel(key)
        if (ticks <= 0L) return
        if (output != null) {
            // Two machines dropping in the same cell cannot safely share an attribution.
            drops[output]?.let {
                cancel(it.key)
                return
            }
        }
        running[key] = run
        if (output != null) drops[output] = run
        run.timer = later(ticks) {
            if (running[key] !== run) return@later
            run.timer = null
            cancel(key)
            onTimer()
        }
        if (run.timer == null && running[key] === run) cancel(key)
    }

    fun drop(at: K, item: T, cancelled: Boolean) {
        val run = drops[at] ?: return
        if (!run.matches(item)) return
        cancel(run.key)
        if (!cancelled) completed(run.player, run.key)
    }

    // A player can take the new product in the tick between Pylon finishing and our delayed check.
    fun checkStored(key: K) {
        val run = running[key] ?: return
        if (run.output != null || !run.matches(null)) return
        cancel(key)
        completed(run.player, key)
    }

    fun cancel(key: K) {
        val run = running.remove(key) ?: return
        if (run.output != null) drops.remove(run.output)
        run.timer?.cancel()
    }

    fun forget(player: UUID) {
        running.values.filter { it.player == player }.forEach { cancel(it.key) }
    }

    fun clear() {
        running.keys.toList().forEach(::cancel)
    }
}
