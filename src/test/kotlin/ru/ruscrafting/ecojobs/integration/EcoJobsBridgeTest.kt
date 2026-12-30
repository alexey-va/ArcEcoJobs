package ru.ruscrafting.ecojobs.integration

import com.willfp.eco.core.data.PlayerProfile
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FreeSpec
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import org.bukkit.Bukkit
import org.bukkit.OfflinePlayer
import ru.arc.core.BoundedAsyncExecutor
import ru.arc.core.BudgetedTaskQueue
import ru.arc.core.LifecycleTaskScope
import ru.arc.core.TestTaskScheduler
import ru.arc.paper.player.PaperOfflinePlayerData
import ru.arc.paper.testing.MockBukkitTestRuntime
import java.io.DataOutputStream
import java.nio.file.Files
import java.nio.file.Path
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.zip.GZIPOutputStream

class EcoJobsBridgeTest : FreeSpec({
    "one unreadable profile preserves all its previous jobs while its neighbor progresses" {
        MockBukkitTestRuntime.open().use { paper ->
            val plugin = paper.createSimplePlugin("EcoJobsRankingTest")
            val jobs = listOf("miner", "farmer").map { EcoJobsBridge.JobKeys(it, mockk(), mockk()) }
            val players = listOf("Anna", "Boris", "New").map { EcoJobsBridge.PlayerRef(UUID.randomUUID(), it) }
            val profiles = players.mapIndexed { index, player ->
                player.uuid to mockk<PlayerProfile> {
                    every { read(jobs[0].level) } returns if (index == 2) 1 else 3
                    every { read(jobs[0].xp) } returns if (index == 2) 0.0 else 20.0
                    every { read(jobs[1].level) } returns if (index == 0) 4 else 1
                    every { read(jobs[1].xp) } returns if (index == 0) 7.5 else 0.0
                }
            }.toMap()
            val bridge = EcoJobsBridge(plugin, mockk(), mockk(), mockk()) { error("No menu settings") }
            fun scan(old: Rankings? = null) = bridge.buildRankings(jobs, players, { true }, old, profiles::getValue)
            val first = scan()
            first.getValue(null).entries.map { it.level to it.xp } shouldBe listOf(7 to 27.5, 3 to 20.0)
            first.getValue("farmer").entries.single().name shouldBe "Anna"
            every { profiles.getValue(players[0].uuid).read(jobs[0].level) } returns 55
            every { profiles.getValue(players[0].uuid).read(jobs[1].xp) } throws IllegalStateException()
            every { profiles.getValue(players[1].uuid).read(jobs[0].level) } returns 10
            val second = scan(first)
            second.getValue("miner").entries.map { it.level } shouldBe listOf(10, 3)
            second.getValue(null).entries.map { it.level } shouldBe listOf(10, 7)
            shouldThrow<IllegalStateException> {
                bridge.buildRankings(jobs, players, { true }, second) { error("storage unavailable") }
            }
            bridge.shutdown()
        }
    }

    "leaderboard inventory keeps saved UUIDs and prefers native cached names before worker fallback" {
        MockBukkitTestRuntime.open().use { paper ->
            val plugin = paper.createSimplePlugin("EcoJobsPopulationTest")
            val online = paper.addPlayer("OnlineName")
            val directory = Files.createTempDirectory("ecojobs-population")
            val cached = UUID.randomUUID()
            val persisted = UUID.randomUUID()
            val corrupt = UUID.randomUUID()
            writePersistedName(directory, cached, "OldSavedName")
            writePersistedName(directory, persisted, "SavedName")
            Files.write(directory.resolve("$corrupt.dat"), byteArrayOf(1, 2, 3))
            var nativeReads = 0
            listOf(cached to "CachedName", persisted to null, corrupt to null).forEach { (id, name) ->
                val profile = paper.server.createProfileExact(id, name)
                paper.server.playerList.addOfflinePlayer(mockk<OfflinePlayer> {
                    every { uniqueId } returns id
                    every { playerProfile } answers {
                        Bukkit.isPrimaryThread() shouldBe true
                        nativeReads++
                        profile
                    }
                    every { getName() } throws AssertionError("Cold OfflinePlayer.name must not be used")
                })
            }
            val scheduler = TestTaskScheduler()
            val tasks = LifecycleTaskScope(scheduler)
            val work = BudgetedTaskQueue(tasks, maximumSteps = 1)
            val worker = BoundedAsyncExecutor("ecojobs-population-test")
            val bridge = EcoJobsBridge(plugin, work, worker, PaperOfflinePlayerData(directory)) { error("No settings needed for population capture") }
            val entered = CountDownLatch(1)
            val release = CountDownLatch(1)
            worker.submit { entered.countDown(); check(release.await(5, TimeUnit.SECONDS)) }
            try {
                entered.await(5, TimeUnit.SECONDS) shouldBe true
                val captured = bridge.captureLeaderboardPlayers()
                scheduler.tick(5)
                captured.isDone shouldBe false
                nativeReads shouldBe 0
                release.countDown()
                val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
                while (!captured.isDone && System.nanoTime() < deadline) {
                    val before = nativeReads
                    scheduler.tick()
                    (nativeReads - before <= 1) shouldBe true
                    Thread.sleep(1)
                }
                captured.get(5, TimeUnit.SECONDS).associate { it.uuid to it.name } shouldBe mapOf(
                    online.uniqueId to "OnlineName", cached to "CachedName", persisted to "SavedName", corrupt to corrupt.toString().take(8),
                )
                nativeReads shouldBe 3
            } finally {
                release.countDown()
                bridge.shutdown()
                work.close()
                tasks.close()
                worker.closeAsync().get(5, TimeUnit.SECONDS)
                directory.toFile().deleteRecursively()
            }
        }
    }
})

private fun writePersistedName(directory: Path, id: UUID, name: String) {
    DataOutputStream(GZIPOutputStream(Files.newOutputStream(directory.resolve("$id.dat")))).use { out ->
        out.writeByte(10); out.writeUTF("")
        out.writeByte(10); out.writeUTF("bukkit")
        out.writeByte(8); out.writeUTF("lastKnownName"); out.writeUTF(name)
        out.writeByte(0); out.writeByte(0)
    }
}
