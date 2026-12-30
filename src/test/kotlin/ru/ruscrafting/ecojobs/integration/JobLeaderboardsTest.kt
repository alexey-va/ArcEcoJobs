package ru.ruscrafting.ecojobs.integration

import io.kotest.core.spec.style.FreeSpec
import io.kotest.matchers.shouldBe
import ru.arc.core.LifecycleTaskScope
import ru.arc.core.TestTaskScheduler
import java.time.Duration
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.logging.Logger

class JobLeaderboardsTest : FreeSpec({
    "level, then XP and name order share a precomputed rank index" {
        val entries = listOf("Mira", "Boris", "Anya", "Dara").mapIndexed { i, name ->
            RankingEntry(UUID.randomUUID(), name, if (i == 3) 2 else 1, if (i == 0) 10.0 else 20.0)
        }
        val table = JobRanking(entries)
        table.entries.map { it.name } shouldBe listOf("Dara", "Anya", "Boris", "Mira")
        table.rank(entries.first().uuid) shouldBe 4
        table.entry(entries.last().uuid) shouldBe entries.last()
        table.entry(UUID.randomUUID()) shouldBe null
    }

    "the first build and five-minute timer are independent of menu reads, never overlap and retain the last good result" {
        val scheduler = TestTaskScheduler()
        LifecycleTaskScope(scheduler).use { scope ->
            val builds = mutableListOf<CompletableFuture<Rankings>>()
            val changes = mutableListOf<Boolean>()
            JobLeaderboards(Logger.getAnonymousLogger()) { _, _ ->
                CompletableFuture<Rankings>().also { builds += it }
            }.use { boards ->
                boards.start(scope, Duration.ofMinutes(5)) { changes += boards.failed }
                repeat(100) { boards[null] shouldBe null }
                builds.size shouldBe 1
                builds.first().completeExceptionally(IllegalStateException())
                scheduler.executeImmediate()
                boards.failed shouldBe true
                changes shouldBe listOf(true)
                scheduler.tick(5999)
                builds.size shouldBe 1
                scheduler.tick()
                builds.size shouldBe 2
                val old = JobRanking(emptyList())
                builds.last().complete(mapOf(null to old))
                scheduler.executeImmediate()
                boards[null] shouldBe old
                boards.failed shouldBe false
                scheduler.tick(6000)
                repeat(100) { boards[null] shouldBe old }
                scheduler.tick(6000)
                builds.size shouldBe 3
                builds.last().completeExceptionally(IllegalStateException())
                scheduler.executeImmediate()
                boards[null] shouldBe old
                boards.failed shouldBe true
                changes shouldBe listOf(true, false)
                scheduler.tick(6000)
                val new = JobRanking(emptyList())
                builds.last().complete(mapOf(null to new))
                scheduler.executeImmediate()
                boards[null] shouldBe new
                changes shouldBe listOf(true, false, false)
            }
            scheduler.timerCount() shouldBe 0
        }
    }

    "a reload fences an accepted build, coalesces replacements and a late shutdown completion is inert" {
        val scheduler = TestTaskScheduler()
        LifecycleTaskScope(scheduler).use { scope ->
            val accepted = mutableListOf<Pair<() -> Boolean, CompletableFuture<Rankings>>>()
            val boards = JobLeaderboards(Logger.getAnonymousLogger()) { current, _ ->
                CompletableFuture<Rankings>().also { accepted += current to it }
            }
            var notifications = 0
            repeat(3) { boards.start(scope, Duration.ofSeconds(30)) { notifications++ } }
            scheduler.timerCount() shouldBe 1
            accepted.size shouldBe 1
            accepted.single().first() shouldBe false
            accepted.single().second.complete(mapOf(null to JobRanking(emptyList())))
            scheduler.executeImmediate()
            notifications shouldBe 0
            boards[null] shouldBe null
            accepted.size shouldBe 2
            accepted.last().first() shouldBe true
            boards.close()
            accepted.last().first() shouldBe false
            accepted.last().second.complete(mapOf(null to JobRanking(emptyList())))
            scheduler.tick(600)
            boards[null] shouldBe null
            notifications shouldBe 0
            accepted.size shouldBe 2
            scheduler.timerCount() shouldBe 0
        }
    }
})
