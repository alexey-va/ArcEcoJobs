package ru.ruscrafting.ecojobs.industry

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import org.bukkit.Material
import ru.arc.core.ScheduledTask
import java.util.UUID

class ManualMachinesTest : StringSpec({
    val operator = UUID.randomUUID()
    val other = UUID.randomUUID()

    "both manual drills emit two blocks down and hydraulic drops use the centre even at a cell edge" {
        manualDrillOutletY(70) shouldBe 68
        manualDrillOutletY(-12) shouldBe -14
        for (dy in listOf(-0.25, 0.0, 0.24999)) {
            manualDropY(68.5 + dy - 0.125, 0.25) shouldBe manualDrillOutletY(70)
            manualDropY(71.25 + dy - 0.125, 0.25) shouldBe 71
            manualDropY(-13.5 + dy - 0.125, 0.25) shouldBe manualDrillOutletY(-12)
        }
    }

    "a hydraulic deposit requires a started recipe and loses attribution on removal or leaving" {
        val test = ManualRunTest()
        var processing = false
        fun feed() = test.work.inspectStart("saw", operator, 11) {
            if (processing) test.work.watch("saw", operator, 31, "above") { it == "planks" && !processing }
        }
        feed()
        test.work.drop("above", "planks", false)
        test.timers.last().run()
        test.work.expectsDrops shouldBe false
        processing = true
        feed()
        test.work.cancel("saw")
        test.timers.last().run()
        feed()
        test.work.forget(operator)
        test.timers.last().run()
        test.work.expectsDrops shouldBe false
        feed()
        test.timers.last().run()
        test.work.drop("above", "planks", false)
        test.paid.size shouldBe 0
        processing = false
        test.work.drop("above", "planks", false)
        test.work.drop("above", "planks", false)
        test.paid shouldBe listOf(operator to "saw")
    }

    "a replacement or an extra stack is not consumption, and a crucible needs the exact fluid increase" {
        consumedFromLoad(4, 3, true) shouldBe 1
        consumedFromLoad(4, 3, false) shouldBe 0
        consumedFromLoad(4, 4, true) shouldBe 0
        consumedFromLoad(4, 5, true) shouldBe 0
        consumedFromLoad(1, 0, false) shouldBe 1
        matchesCrucibleYield(0, 100.0, 100.0) shouldBe false
        matchesCrucibleYield(3, 100.0, 300.0) shouldBe true
        matchesCrucibleYield(3, 100.0, 100.0) shouldBe false
        matchesCrucibleYield(1, 1_000.0, 1_000.0) shouldBe false
    }

    "ordinary tools and Rebar items can mix, vanilla transfers cannot earn for refilling a pot" {
        for (type in listOf(Material.BUCKET, Material.WATER_BUCKET, Material.LAVA_BUCKET, Material.GLASS_BOTTLE)) {
            mixingTransfer(type, rebarItem = false, waterPotion = false) shouldBe true
        }
        mixingTransfer(Material.POTION, rebarItem = false, waterPotion = true) shouldBe true
        mixingTransfer(Material.POTION, rebarItem = false, waterPotion = false) shouldBe false
        mixingTransfer(Material.STICK, rebarItem = false, waterPotion = false) shouldBe false
        mixingTransfer(Material.GLASS_BOTTLE, rebarItem = true, waterPotion = false) shouldBe false
    }

    "grinding pays once for an actual matching output after the machine has stopped" {
        val test = ManualRunTest()
        var processing = true
        test.work.watch("mill", operator, 60, "mill") { !processing && it == "dust" }
        test.work.drop("mill", "dust", cancelled = false)
        processing = false
        test.work.drop("nearby", "dust", cancelled = false)
        test.work.drop("mill", "stone", cancelled = false)
        test.paid.size shouldBe 0
        test.work.drop("mill", "dust", cancelled = false)
        test.work.drop("mill", "dust", cancelled = false)
        test.timers.single().isCancelled shouldBe true
        test.timers.single().run()
        test.paid shouldBe listOf(operator to "mill")
        test.work.expectsDrops shouldBe false
    }

    "cancelled ingot spawn, taking the bloom back and cooling timeout leave no reusable claim" {
        val test = ManualRunTest()
        fun strike() = test.work.watch("anvil", operator, 2400, "above") { it == "iron" }
        strike()
        test.work.drop("above", "iron", cancelled = true)
        test.work.drop("above", "iron", cancelled = false)
        strike()
        test.work.cancel("anvil")
        test.work.drop("above", "iron", cancelled = false)
        strike()
        test.timers.last().run()
        test.work.drop("above", "iron", cancelled = false)
        test.paid.size shouldBe 0
    }

    "the press timer only checks stored output and cannot pay a failed or superseded cycle" {
        val test = ManualRunTest()
        var oil = 0
        fun press(player: UUID) = test.work.watch("press", player, 31) { oil >= 25 }
        press(operator)
        test.timers.single().run()
        test.paid.size shouldBe 0
        press(operator)
        val stale = test.timers.last()
        press(other)
        oil = 25
        stale.run()
        test.paid.size shouldBe 0
        test.timers.last().run()
        test.timers.last().run()
        test.paid shouldBe listOf(other to "press")
    }

    "an early pickup credits the operator only once and a mere interaction cannot complete a drop" {
        val test = ManualRunTest()
        var product = false
        test.work.watch("altar", operator, 101) { product }
        test.work.watch("drill", other, 600, "below") { true }
        test.work.expectsDrop("nearby") shouldBe false
        test.work.expectsDrop("below") shouldBe true
        test.work.checkStored("altar")
        test.work.checkStored("drill")
        test.paid.size shouldBe 0
        product = true
        test.work.checkStored("altar")
        test.work.checkStored("altar")
        test.timers.first().run()
        test.paid shouldBe listOf(operator to "altar")
        test.work.drop("below", "ore", cancelled = false)
        test.paid.last() shouldBe (other to "drill")
    }

    "leaving invalidates that player only, and shutdown suppresses all late callbacks" {
        val test = ManualRunTest()
        test.work.watch("press", operator, 31) { true }
        test.work.watch("anvil", operator, 2400, "above") { true }
        test.work.watch("mill", other, 100, "mill") { true }
        test.work.forget(operator)
        test.work.drop("above", "iron", cancelled = false)
        test.work.drop("mill", "dust", cancelled = false)
        test.work.watch("drill", other, 600, "below") { true }
        test.work.watch("altar", other, 120) { true }
        test.work.clear()
        test.timers.forEach { it.run() }
        test.work.drop("below", "ore", cancelled = false)
        test.paid shouldBe listOf(other to "mill")
        test.work.expectsDrops shouldBe false
    }

    "overlapping physical outlets are ambiguous and cannot pay either player" {
        val test = ManualRunTest()
        test.work.watch("drill", operator, 600, "shared") { true }
        test.work.watch("anvil", other, 2400, "shared") { true }
        test.work.drop("shared", "iron", cancelled = false)
        test.paid.size shouldBe 0
    }

    "an inactive scheduler leaves no unbounded pending drop" {
        val work = ManualMachinesWork<String, String>({ _, _ -> null }) { _, _ -> error("no reward") }
        work.watch("mill", operator, 100, "mill") { true }
        work.expectsDrops shouldBe false
    }
})

private class ManualRunTest {
    val paid = mutableListOf<Pair<UUID, String>>()
    val timers = mutableListOf<Timer>()
    val work = ManualMachinesWork<String, String>(
        { ticks, action -> Timer(ticks, action).also(timers::add) },
        { id, key -> paid += id to key },
    )

    // Deliberately allow invoking a cancelled timer to exercise stale work after reload or replacement.
    class Timer(val ticks: Long, val run: () -> Unit) : ScheduledTask {
        override val id = 0
        override var isCancelled = false
        override fun cancel() { isCancelled = true }
    }
}
