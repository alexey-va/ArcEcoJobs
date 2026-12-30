package ru.ruscrafting.ecojobs.industry

import java.util.UUID
import org.bukkit.NamespacedKey

// A metal block makes 18 pipes that melt to exactly one block again (18 × 72 mB).
internal fun creditPipeRecipe(key: NamespacedKey): Boolean = key.namespace == "pylon" &&
    (key.key == "fluid_pipe_wood" || key.key == "fluid_pipe_igneous_composite")

/** One observed input inventory. Each item snapshot includes its original amount and metadata. */
internal class MachineInputCycle<T : Any>(alloy: Boolean) {
    private data class Deposit<T>(val player: UUID, val slot: Int, val item: T)
    private data class Batch(val player: UUID, val recipe: Any)
    private data class Output(val player: UUID, val reason: Any, val slot: Int)

    private val deposits = mutableMapOf<Int, Deposit<T>>()
    private val required = if (alloy) 2 else 1
    private var pending: Deposit<T>? = null
    private val consumed = mutableSetOf<Int>()
    private var running: Batch? = null
    private var output: Output? = null

    fun begin(player: UUID, slot: Int, item: T, contents: Array<out T?>, busy: Boolean) {
        if (busy) return discardInputs()
        running = null
        if (contents.all { it == null }) {
            discardInputs()
        } else {
            // The same operator may split a stack across several clicks, even after adding
            // the other alloy ingredient. Every occupied slot must still match our last post.
            if (pending != null || contents.count { it != null } != deposits.size ||
                deposits.values.any { it.player != player || contents.getOrNull(it.slot) != it.item } ||
                (slot !in deposits && deposits.size >= required)
            ) return discardInputs()
        }
        pending = Deposit(player, slot, item)
    }

    // Pylon consumes inputs inside its earlier post-handler, before InvUI delivers our player post.
    fun consume(slot: Int, previous: T?) {
        running = null
        val deposit = pending ?: return discardInputs()
        val expected = if (slot == deposit.slot) deposit else deposits[slot]
        if (expected == null || expected.slot != slot || expected.item != previous || !consumed.add(slot)) {
            discardInputs()
        }
    }

    fun confirm(player: UUID, slot: Int, item: T?, recipe: Any?) {
        val deposit = pending ?: return
        if (deposit.player != player || slot != deposit.slot || item != deposit.item) return discardInputs()
        if (recipe == null && consumed.isEmpty()) {
            deposits[slot] = deposit
            pending = null
            return
        }
        if (recipe != null && consumed.size == required) running = Batch(player, recipe)
        discardInputs()
    }

    /** Work belongs to one continuous session, including both inputs to an alloy. */
    fun forget(player: UUID) {
        if (deposits.values.any { it.player == player } || pending?.player == player) discardInputs()
        if (running?.player == player) running = null
        if (output?.player == player) output = null
    }

    fun discardInputs() {
        pending = null
        deposits.clear()
        consumed.clear()
    }

    // Rebar stops the recipe before emission. Pylon can start another one from leftovers inside
    // the output post-handler, so reserve the finished batch at pre and pay only on matching post.
    fun finishing(recipe: Any?, reason: Any, slot: Int) {
        val batch = running
        running = null
        output = if (batch != null && batch.recipe === recipe) Output(batch.player, reason, slot) else null
    }

    fun produced(reason: Any, slot: Int): UUID? {
        val result = output ?: return null
        output = null
        return result.player.takeIf { reason === result.reason && slot == result.slot }
    }
}
