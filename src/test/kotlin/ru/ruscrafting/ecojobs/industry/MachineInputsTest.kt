package ru.ruscrafting.ecojobs.industry

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import java.util.UUID
import org.bukkit.NamespacedKey

class MachineInputsTest : StringSpec({
    val player = UUID.randomUUID()
    val other = UUID.randomUUID()
    val recipe = Any()

    fun MachineInputCycle<String>.load() {
        begin(player, 0, "4 iron", arrayOf(null), busy = false)
        consume(0, "4 iron")
        confirm(player, 0, "4 iron", recipe)
    }

    fun MachineInputCycle<String>.emit(finished: Any? = recipe): UUID? {
        val reason = Any()
        finishing(finished, reason, 0)
        return produced(reason, 0)
    }

    fun MachineInputCycle<String>.firstIngredient() {
        begin(player, 1, "2 copper", arrayOf(null, null, null), busy = false)
        confirm(player, 1, "2 copper", null)
    }

    "only reviewed pipe recipes outside the closed block and melt cycle qualify" {
        for (material in listOf("copper", "bronze", "iron", "steel", "tin", "unknown")) {
            creditPipeRecipe(NamespacedKey("pylon", "fluid_pipe_$material")) shouldBe false
        }
        creditPipeRecipe(NamespacedKey("another", "fluid_pipe_wood")) shouldBe false
        creditPipeRecipe(NamespacedKey("pylon", "fluid_pipe_wood")) shouldBe true
        creditPipeRecipe(NamespacedKey("pylon", "fluid_pipe_igneous_composite")) shouldBe true
    }

    "leaving the job, session or world voids only the relevant worker’s outstanding operation" {
        val cycle = MachineInputCycle<String>(alloy = false)
        cycle.load()
        cycle.forget(other)
        cycle.emit() shouldBe player
        cycle.load()
        cycle.forget(player)
        cycle.emit() shouldBe null
        cycle.load()
        val emission = Any()
        cycle.finishing(recipe, emission, 1)
        cycle.forget(player)
        cycle.produced(emission, 1) shouldBe null
        val alloy = MachineInputCycle<String>(alloy = true)
        alloy.firstIngredient()
        alloy.forget(player)
        alloy.begin(player, 0, "tin", arrayOf(null, "2 copper", null), busy = false)
        alloy.consume(0, "tin")
        alloy.consume(1, "2 copper")
        alloy.confirm(player, 0, "tin", recipe)
        alloy.emit() shouldBe null
    }

    "nested machine deduction pays the loading player once despite an automatic restart before output post" {
        val cycle = MachineInputCycle<String>(alloy = false)
        cycle.load()
        val emission = Any()
        cycle.finishing(recipe, emission, 1)
        cycle.consume(0, "3 iron")
        cycle.produced(emission, 1) shouldBe player
        cycle.produced(emission, 1) shouldBe null
        cycle.emit() shouldBe null
    }

    "old input, loading a busy machine or a later automatic deduction cannot claim output" {
        val cycle = MachineInputCycle<String>(alloy = false)
        cycle.begin(player, 0, "4 iron", arrayOf("3 iron"), busy = false)
        cycle.consume(0, "4 iron")
        cycle.confirm(player, 0, "4 iron", recipe)
        cycle.emit() shouldBe null
        cycle.begin(player, 0, "4 iron", arrayOf(null), busy = true)
        cycle.consume(0, "4 iron")
        cycle.confirm(player, 0, "4 iron", recipe)
        cycle.emit() shouldBe null
        cycle.begin(player, 0, "4 iron", arrayOf(null), busy = false)
        cycle.confirm(player, 0, "4 iron", null)
        cycle.consume(0, "4 iron")
        cycle.emit() shouldBe null
    }

    "a cancelled deposit, a missing or different deduction and a missing start earn nothing" {
        val cycle = MachineInputCycle<String>(alloy = false)
        cycle.begin(player, 0, "4 iron", arrayOf(null), busy = false)
        cycle.consume(0, "4 iron")
        cycle.emit() shouldBe null
        for (previous in listOf(null, "4 gold", "3 iron")) {
            cycle.begin(player, 0, "4 iron", arrayOf(null), busy = false)
            if (previous != null) cycle.consume(0, previous)
            cycle.confirm(player, 0, "4 iron", recipe)
            cycle.emit() shouldBe null
        }
        cycle.begin(player, 0, "4 iron", arrayOf(null), busy = false)
        cycle.consume(0, "4 iron")
        cycle.confirm(player, 0, "4 iron", null)
        cycle.emit() shouldBe null
    }

    "a different player post or a pipe changing the input invalidates the deposit" {
        val cycle = MachineInputCycle<String>(alloy = false)
        cycle.begin(player, 0, "4 iron", arrayOf(null), busy = false)
        cycle.consume(0, "4 iron")
        cycle.confirm(other, 0, "4 iron", recipe)
        cycle.emit() shouldBe null
        cycle.begin(player, 0, "4 iron", arrayOf(null), busy = false)
        cycle.discardInputs()
        cycle.consume(0, "4 iron")
        cycle.confirm(player, 0, "4 iron", recipe)
        cycle.emit() shouldBe null
    }

    "an output pre alone, a different recipe, slot or update cannot pay" {
        val cycle = MachineInputCycle<String>(alloy = false)
        cycle.load()
        cycle.finishing(recipe, Any(), 0)
        cycle.emit() shouldBe null
        cycle.load()
        cycle.emit(Any()) shouldBe null
        cycle.load()
        val reason = Any()
        cycle.finishing(recipe, reason, 0)
        cycle.produced(reason, 1) shouldBe null
        cycle.load()
        cycle.finishing(recipe, reason, 0)
        cycle.produced(Any(), 0) shouldBe null
    }

    "separate clicks can top up copper either before or after tin without accepting foreign stock" {
        for (tinFirst in listOf(true, false)) for (actor in listOf(player, other)) {
            val cycle = MachineInputCycle<String>(alloy = true)
            val contents = arrayOfNulls<String>(2)
            fun insert(who: UUID, slot: Int, stack: String, start: Boolean) {
                cycle.begin(who, slot, stack, contents, busy = false)
                contents[slot] = stack
                if (start) {
                    cycle.consume(0, "2 copper")
                    cycle.consume(1, "tin")
                }
                cycle.confirm(who, slot, stack, recipe.takeIf { start })
            }
            insert(player, 0, "1 copper", false)
            if (tinFirst) insert(player, 1, "tin", false)
            insert(actor, 0, "2 copper", tinFirst)
            if (!tinFirst) insert(player, 1, "tin", true)
            cycle.emit() shouldBe player.takeIf { actor == player }
            cycle.emit() shouldBe null
        }
    }

    "a manually stacked single input pays once, but a top-up after automation cannot claim it" {
        for (intact in listOf(true, false)) {
            val cycle = MachineInputCycle<String>(alloy = false)
            cycle.begin(player, 0, "1 iron", arrayOf(null), busy = false)
            cycle.confirm(player, 0, "1 iron", null)
            if (!intact) cycle.discardInputs()
            cycle.begin(player, 0, "2 iron", arrayOf("1 iron"), busy = false)
            cycle.consume(0, "2 iron")
            cycle.confirm(player, 0, "2 iron", recipe)
            cycle.emit() shouldBe player.takeIf { intact }
            cycle.emit() shouldBe null
        }
    }

    "two alloy components may be consumed in either order before the recipe starts" {
        for (tinFirst in listOf(true, false)) {
            val cycle = MachineInputCycle<String>(alloy = true)
            cycle.firstIngredient()
            cycle.begin(player, 2, "tin", arrayOf(null, "2 copper", null), busy = false)
            if (tinFirst) cycle.consume(2, "tin")
            cycle.consume(1, "2 copper")
            if (!tinFirst) cycle.consume(2, "tin")
            cycle.confirm(player, 2, "tin", recipe)
            cycle.emit() shouldBe player
            cycle.emit() shouldBe null
        }
    }

    "alloy must consume both of the same player's intact contributions" {
        for (actor in listOf(player, other)) {
            val cycle = MachineInputCycle<String>(alloy = true)
            cycle.firstIngredient()
            cycle.begin(actor, 2, "tin", arrayOf(null, "2 copper", null), busy = false)
            if (actor == other) cycle.consume(1, "2 copper")
            cycle.consume(2, "tin")
            cycle.confirm(actor, 2, "tin", recipe)
            cycle.emit() shouldBe null
        }
        val cycle = MachineInputCycle<String>(alloy = true)
        cycle.firstIngredient()
        cycle.begin(player, 2, "tin", arrayOf(null, "3 copper", null), busy = false)
        cycle.consume(1, "2 copper")
        cycle.consume(2, "tin")
        cycle.confirm(player, 2, "tin", recipe)
        cycle.emit() shouldBe null
    }
})
