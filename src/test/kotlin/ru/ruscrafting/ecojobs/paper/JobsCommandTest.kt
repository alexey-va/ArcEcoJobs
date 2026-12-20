package ru.ruscrafting.ecojobs.paper

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.mockk.Called
import io.mockk.Runs
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.verify
import net.kyori.adventure.text.Component
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer
import org.bukkit.command.BlockCommandSender
import org.bukkit.command.Command
import org.bukkit.command.CommandSender
import org.bukkit.command.ConsoleCommandSender
import org.bukkit.command.RemoteConsoleCommandSender
import org.bukkit.entity.Player
import ru.arc.onetime.OneTimeUseLedger
import ru.arc.onetime.UnavailableOneTimeUseLedger
import ru.arc.paper.testing.MockBukkitTestRuntime
import ru.ruscrafting.ecojobs.boost.BoostService
import ru.ruscrafting.ecojobs.boost.VoucherService
import ru.ruscrafting.ecojobs.config.AddonSettings
import ru.ruscrafting.ecojobs.config.BoosterRegistry
import ru.ruscrafting.ecojobs.config.JobsLocale
import ru.ruscrafting.ecojobs.exploration.UnavailableDiscoveryLedger
import ru.ruscrafting.ecojobs.integration.EcoJobsBridge
import java.nio.file.Path

class JobsCommandTest : StringSpec({
    val ecoJobs = mockk<EcoJobsBridge> {
        every { jobs() } returns emptyList()
    }
    val handler = JobsCommand(
        settings = { mockk<AddonSettings>() },
        locale = mockk<JobsLocale>(),
        ecoJobs = ecoJobs,
        boosts = mockk<BoostService>(),
        boosters = { mockk<BoosterRegistry>() },
        vouchers = mockk<VoucherService>(),
        menu = mockk<JobsMenu>(),
        reload = { java.util.concurrent.CompletableFuture.completedFuture(Result.success(Unit)) },
    )
    val command = mockk<Command>()

    "debug is console-only before menu routing and distinguishes startup from loaded storage" {
        MockBukkitTestRuntime.open().use {
            val root = Path.of(System.getProperty("arcecojobs.projectDir")).resolve("src/main/resources")
            val config = AddonSettings.load(root.resolve("config.yml").toFile()).let {
                it.copy(useClientLocale = false, redemptionStorage = it.redemptionStorage.copy(enabled = true, password = "test-private"))
            }
            val texts = JobsLocale(root.toFile()) { config }
            val menu = mockk<JobsMenu>()
            val ledger = mockk<OneTimeUseLedger> {
                every { available } returns true
                every { activeClaims } returns 3
            }
            var ready = false
            var snapshots = 0
            val jobs = JobsCommand(
                settings = { config }, locale = texts, ecoJobs = mockk(), boosts = mockk(), boosters = { error("Unexpected catalog lookup") },
                vouchers = mockk(), menu = menu, reload = { error("Unexpected reload") },
                debugSnapshot = {
                    snapshots++
                    jobsDebugLine(
                        "1.2.3", config, if (ready) 12 else null, if (ready) 6 else null, true, false,
                        if (ready) ledger else UnavailableOneTimeUseLedger, UnavailableDiscoveryLedger, null,
                        2, null, null, "builder_context_denials=4",
                    )
                },
            )
            val player = mockk<Player>(relaxed = true)
            val op = mockk<Player>(relaxed = true)
            for (sender in listOf(player, op, mockk<RemoteConsoleCommandSender>(), mockk<BlockCommandSender>())) {
                every { sender.hasPermission(any<String>()) } returns (sender !== player)
                if (sender is Player) every { sender.isOnline } returns true
                val messages = jobMessages(sender)
                jobs.onCommand(sender, command, "ajobs", arrayOf("DeBuG"))
                jobs.onCommand(sender, command, "arcjobs", arrayOf("debug", "extra"))
                jobs.onCommand(sender, command, "ajobs", arrayOf("admin", "debug"))
                if (sender !== op) jobs.onCommand(sender, command, "arcjobs", arrayOf("admin"))
                messages.plain() shouldContain "Недостаточно прав"
                messages.plain().lowercase() shouldNotContain "debug"
                jobs.onTabComplete(sender, command, "arcjobs", arrayOf("deb")) shouldBe emptyList()
                jobs.onTabComplete(sender, command, "ajobs", arrayOf("debug", "")) shouldBe emptyList()
                jobs.onTabComplete(sender, command, "ajobs", arrayOf("admin", "")) shouldBe emptyList()
                jobs.onTabComplete(sender, command, "ajobs", arrayOf("ad")) shouldBe if (sender === op) listOf("admin") else emptyList()
            }
            verify { menu wasNot Called }
            snapshots shouldBe 0
            val console = mockk<ConsoleCommandSender>()
            every { console.hasPermission(any<String>()) } returns false
            every { console.hasPermission("arcecojobs.admin.booster") } returns true
            val messages = jobMessages(console)
            jobs.onTabComplete(console, command, "arcjobs", arrayOf("de")) shouldBe listOf("debug")
            jobs.onTabComplete(console, command, "ajobs", arrayOf("debug", "")) shouldBe emptyList()
            jobs.onCommand(console, command, "arcjobs", arrayOf("debug"))
            messages.plain() shouldContain "ARCECOJOBS_DEBUG version=1.2.3 ready=false phase=waiting_for_ecojobs"
            messages.plain() shouldContain "voucher_claims=-"
            ready = true
            messages.clear()
            repeat(2) { jobs.onCommand(console, command, "ajobs", arrayOf("DEBUG")) }
            messages.plain() shouldContain "ready=true"
            messages.plain() shouldContain "jobs_validated=12"
            messages.plain() shouldContain "voucher_claims=3"
            messages.plain() shouldContain "boost_queues=2"
            messages.plain() shouldContain "earnings_pending_buckets=-"
            messages.plain() shouldContain "builder_context_denials=4"
            messages.plain() shouldNotContain "test-private"
            jobs.onCommand(console, command, "arcjobs", arrayOf("debug", "reload"))
            snapshots shouldBe 3
            verify { menu wasNot Called }
            every { menu.adminStatus(console) } returns Component.text("Магазин открыт")
            messages.clear()
            jobs.onCommand(console, command, "ajobs", arrayOf("ADMIN"))
            messages.plain() shouldContain "Магазин открыт"
            messages.plain() shouldContain "/arcjobs boosters"
            messages.plain() shouldNotContain "/arcjobs reload"
            messages.plain().lowercase() shouldNotContain "debug"
        }
    }

    "ordinary players are offered only the read-only boost command" {
        val sender = mockk<Player> {
            every { hasPermission(any<String>()) } returns false
        }

        handler.onTabComplete(sender, command, "arcjobs", arrayOf("boost", "")) shouldBe listOf("list")
    }

    "boost administrators receive contextual grant values" {
        val sender = mockk<CommandSender> {
            every { hasPermission("arcecojobs.admin.booster") } returns false
            every { hasPermission("arcecojobs.admin.boost") } returns true
        }

        handler.onTabComplete(sender, command, "arcjobs", arrayOf("boost", "grant", "Player", "")) shouldBe
            listOf("30m", "1h", "1d")
        handler.onTabComplete(sender, command, "arcjobs", arrayOf("boost", "grant", "Player", "1h", "")) shouldBe
            listOf("1.25", "1.5", "2")
        handler.onTabComplete(sender, command, "arcjobs", arrayOf("boost", "grant", "Player", "1h", "2", "")) shouldBe
            listOf("ALL", "XP", "MONEY")
        handler.onTabComplete(sender, command, "arcjobs", arrayOf("boost", "grant", "Player", "1h", "2", "ALL", "")) shouldBe
            listOf("all")
    }

    "booster override completion does not suggest an option twice" {
        val sender = mockk<Player> {
            every { isOnline } returns true
            every { hasPermission(any<String>()) } returns false
            every { hasPermission("arcecojobs.admin.booster") } returns true
            every { hasPermission("arcecojobs.use") } returns true
        }

        handler.onTabComplete(sender, command, "arcjobs", arrayOf("")) shouldBe
            listOf("help", "boost", "dialog", "inventory", "admin", "boosters", "booster")

        handler.onTabComplete(
            sender,
            command,
            "arcjobs",
            arrayOf("booster", "give", "Player", "workday", "1", "--duration", "1h", ""),
        ) shouldBe listOf("--multiplier", "--type", "--jobs")

        handler.onTabComplete(sender, command, "arcjobs", arrayOf("booster", "give", "Player", "workday", "--duration", "1")) shouldBe
            listOf("1h", "1d")
        handler.onTabComplete(sender, command, "arcjobs", arrayOf("booster", "give", "Player", "workday", "1", "--du")) shouldBe
            listOf("--duration")
        listOf(
            arrayOf("boosters", ""),
            arrayOf("booster", "unknown", ""),
            arrayOf("booster", "give", "Player", "workday", "bad-amount", ""),
            arrayOf("booster", "give", "Player", "workday", "1", "--unknown", ""),
            arrayOf("boost", "grant", "Player", "1h", "2", "ALL", "all", ""),
            arrayOf("reload", ""),
        ).forEach { handler.onTabComplete(sender, command, "arcjobs", it) shouldBe emptyList() }
    }

    "console and denied players see only commands they can execute" {
        val console = mockk<CommandSender> { every { hasPermission(any<String>()) } returns false }
        handler.onTabComplete(console, command, "arcjobs", arrayOf("")) shouldBe listOf("help")
        handler.onTabComplete(console, command, "arcjobs", arrayOf("boost", "")) shouldBe emptyList()
        val player = mockk<Player> {
            every { isOnline } returns true
            every { hasPermission(any<String>()) } returns false
        }
        handler.onTabComplete(player, command, "arcjobs", arrayOf("")) shouldBe listOf("help", "boost")
        handler.onTabComplete(player, command, "arcjobs", arrayOf("booster", "give", "")) shouldBe emptyList()
    }
})

private fun jobMessages(sender: CommandSender) = mutableListOf<Component>().also { messages ->
    every { sender.sendMessage(capture<Component>(messages)) } just Runs
}

private fun List<Component>.plain() = joinToString("\n", transform = PlainTextComponentSerializer.plainText()::serialize)
