package ru.ruscrafting.ecojobs.paper

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import org.bukkit.GameMode
import org.bukkit.entity.FishHook
import org.bukkit.entity.Item
import org.bukkit.entity.Player
import org.bukkit.event.player.PlayerFishEvent
import java.util.UUID

class JobActivitiesTest : StringSpec({
    "only a granted custom catch pays after cancellation and a native catch uses the same hook receipt" {
        val player = worker()
        val hooks = listOf(UUID.randomUUID(), UUID.randomUUID())
        val receipts = mutableListOf<Double>()
        val jobs = JobActivities({ _, job -> job == "fisherman" }, { _, id, value ->
            id shouldBe "arcecojobs_fish_caught"
            receipts += value
        })
        fun caught(index: Int, xp: Int, cancelled: Boolean) {
            val hook = mockk<FishHook>()
            every { hook.uniqueId } returns hooks[index]
            val event = mockk<PlayerFishEvent>()
            every { event.player } returns player
            every { event.isCancelled } returns cancelled
            every { event.state } returns PlayerFishEvent.State.CAUGHT_FISH
            every { event.caught } returns mockk<Item>()
            every { event.hook } returns hook
            every { event.expToDrop } returns xp
            jobs.onFish(event)
        }
        caught(0, 3, true)
        receipts shouldBe emptyList()
        jobs.caught(player, hooks[0], 3)
        jobs.caught(player, hooks[0], 3)
        caught(1, 6, false)
        jobs.caught(player, hooks[1], 6)
        jobs.caught(player, UUID.randomUUID(), 0)
        jobs.caught(player, UUID.randomUUID(), -1)
        receipts shouldBe listOf(3.0, 6.0)
    }

    "one three-second budget covers craft, machinery, and fast reconnects independently per player" {
        var time = 72L
        val player = worker()
        val other = worker()
        val awards = mutableListOf<UUID>()
        val jobs = JobActivities({ _, job -> job == "machinist" }, { who, id, value ->
            id shouldBe "arcecojobs_pylon_work"
            value shouldBe 1.0
            awards += who.uniqueId
        }, { time })
        jobs.produced(player)
        jobs.produced(player)
        jobs.produced(other)
        time += 2_999_999_999L
        val reconnected = worker(player.uniqueId)
        jobs.produced(reconnected)
        awards shouldBe listOf(player.uniqueId, other.uniqueId)
        time++
        jobs.produced(reconnected)
        awards shouldBe listOf(player.uniqueId, other.uniqueId, player.uniqueId)
    }

    "inactive, AFK, creative, spectator, NPC, disconnected, dead and event-world work cannot pay" {
        var allowed = false
        var count = 0
        val jobs = JobActivities({ _, _ -> allowed }, { _, _, _ -> count++ })
        fun attempt(p: Player) {
            jobs.caught(p, UUID.randomUUID(), 2)
            jobs.produced(p)
        }
        val denied = worker()
        attempt(denied)
        allowed = true
        attempt(worker().apply { every { gameMode } returns GameMode.CREATIVE })
        attempt(worker().apply { every { gameMode } returns GameMode.SPECTATOR })
        attempt(worker().apply { every { hasMetadata("NPC") } returns true })
        attempt(worker().apply { every { isOnline } returns false })
        attempt(worker().apply { every { isDead } returns true })
        attempt(worker().apply { every { world.name } returns "arcevents_fishing_archipelago_v2" })
        count shouldBe 0
        attempt(denied)
        count shouldBe 2
        attempt(worker().apply { every { gameMode } returns GameMode.ADVENTURE })
        count shouldBe 3
        jobs.close()
        attempt(worker())
        count shouldBe 3
    }

    "a callback error cannot replay the same catch or completed batch" {
        var calls = 0
        val failures = mutableListOf<String>()
        val job = JobActivities({ _, _ -> true }, { _, _, _ ->
            calls++
            error("already accepted")
        }, { 0L }, { trigger, _ -> failures += trigger })
        val player = worker()
        val hook = UUID.randomUUID()
        repeat(2) {
            job.caught(player, hook, 4)
            job.produced(player)
        }
        calls shouldBe 2
        job.produced(worker())
        calls shouldBe 3
        failures shouldBe listOf("arcecojobs_fish_caught", "arcecojobs_pylon_work")
    }
})

private fun worker(id: UUID = UUID.randomUUID()): Player = mockk<Player> {
    every { uniqueId } returns id
    every { gameMode } returns GameMode.SURVIVAL
    every { isOnline } returns true
    every { isDead } returns false
    every { hasMetadata("NPC") } returns false
    every { world.name } returns "world"
}
