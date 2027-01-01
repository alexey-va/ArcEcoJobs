package ru.ruscrafting.ecojobs.paper

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.mockk.just
import io.mockk.Runs
import ru.arc.paper.menu.PaperDialogScreen
import ru.arc.paper.menu.PaperDialogActionId
import ru.arc.paper.menu.PaperDialogClickContext
import ru.arc.paper.menu.PaperDialogButton
import ru.arc.paper.menu.PaperDialogInputId
import ru.arc.paper.menu.PaperDialogRuntime
import io.papermc.paper.connection.PlayerGameConnection
import io.papermc.paper.dialog.DialogResponseView
import io.papermc.paper.event.player.PlayerCustomClickEvent
import net.kyori.adventure.key.Key
import ru.ruscrafting.ecojobs.earnings.EarningsService
import ru.ruscrafting.ecojobs.earnings.EarningsReport
import ru.ruscrafting.ecojobs.earnings.HourlyEarnings
import ru.ruscrafting.ecojobs.earnings.EarningsTotals
import java.time.ZoneId
import java.time.Instant
import java.math.BigDecimal
import java.util.concurrent.CompletableFuture
import org.bukkit.configuration.file.YamlConfiguration
import net.kyori.adventure.text.minimessage.MiniMessage
import ru.ruscrafting.ecojobs.config.JobsMenuPresentation
import io.mockk.every
import io.mockk.mockk
import io.mockk.spyk
import io.mockk.verify
import com.willfp.ecojobs.jobs.Job
import com.willfp.eco.core.price.ConfiguredPrice
import com.willfp.eco.core.price.Price
import com.willfp.eco.core.price.impl.PriceEconomy
import net.kyori.adventure.text.Component
import net.kyori.adventure.text.TranslatableComponent
import net.kyori.adventure.text.ObjectComponent
import net.kyori.adventure.text.`object`.PlayerHeadObjectContents
import ru.ruscrafting.ecojobs.integration.RankingEntry
import ru.arc.core.BudgetedTaskQueue
import ru.arc.core.LifecycleTaskScope
import ru.arc.core.TestTaskScheduler
import net.kyori.adventure.text.format.TextDecoration
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer
import org.bukkit.Bukkit
import org.bukkit.Material
import org.bukkit.OfflinePlayer
import org.bukkit.event.inventory.ClickType
import org.bukkit.event.inventory.InventoryAction
import org.bukkit.event.inventory.InventoryClickEvent
import org.bukkit.event.inventory.InventoryCloseEvent
import org.bukkit.event.inventory.InventoryDragEvent
import org.bukkit.event.inventory.InventoryType
import org.bukkit.inventory.Inventory
import org.bukkit.inventory.ItemStack
import org.bukkit.plugin.java.JavaPlugin
import org.mockbukkit.mockbukkit.entity.PlayerMock
import org.opentest4j.TestAbortedException
import ru.arc.paper.testing.MockBukkitTestRuntime
import ru.ruscrafting.ecojobs.boost.BoostService
import ru.ruscrafting.ecojobs.boost.VoucherService
import ru.ruscrafting.ecojobs.config.AddonSettings
import ru.ruscrafting.ecojobs.config.BoosterRegistry
import ru.ruscrafting.ecojobs.config.BoosterPrice
import ru.ruscrafting.ecojobs.config.ShopCurrency
import ru.ruscrafting.ecojobs.config.JobsLocale
import ru.ruscrafting.ecojobs.domain.BoostInstance
import ru.ruscrafting.ecojobs.domain.BoostType
import ru.ruscrafting.ecojobs.integration.EcoJobsBridge
import ru.ruscrafting.ecojobs.shop.BoosterShopService
import ru.ruscrafting.ecojobs.shop.PurchaseResult
import ru.ruscrafting.ecojobs.shop.ShopPurchase
import java.nio.file.Files
import java.nio.file.Path
import java.util.Locale

class JobsMenuMockBukkitTest : StringSpec({
    "visible worker counts read each online profile once and reflect changes on the next page render" {
        MockBukkitTestRuntime.open().use { paper ->
            requireSupportedMockBukkit {
                menuHarness(paper).use { h ->
                    val miner = mockk<Job>()
                    val farmer = mockk<Job>()
                    val other = paper.addPlayer("FarmerQA")
                    val visible = listOf(farmer, miner)
                    var otherJobs = listOf(farmer, miner, miner)
                    var reads = 0
                    every { h.ecoJobs.activeJobs(any()) } answers {
                        reads++
                        if (firstArg<OfflinePlayer>().uniqueId == other.uniqueId) otherJobs else listOf(miner)
                    }

                    h.ecoJobs.onlineWorkerCounts(emptyList()).size shouldBe 0
                    reads shouldBe 0
                    h.ecoJobs.onlineWorkerCounts(visible).toList() shouldBe listOf(1, 2)
                    reads shouldBe 2
                    otherJobs = emptyList()
                    h.ecoJobs.onlineWorkerCounts(visible).toList() shouldBe listOf(0, 1)
                    reads shouldBe 4
                }
            }
        }
    }

    "main menu renders a complete localized inventory and navigates through real Paper events" {
        MockBukkitTestRuntime.open().use { paper ->
            requireSupportedMockBukkit {
                menuHarness(paper).use { harness ->
                    harness.player.openInventory(Bukkit.createInventory(null, 9, Component.text("Other menu")))
                    harness.menu.open(harness.player)

                    val rootView = harness.player.openInventory
                    val root = rootView.topInventory
                    plain(rootView.title()) shouldBe "Работы"
                    rootView.title().color()?.value() shouldBe 0x20252b
                    root.size shouldBe 54
                    root.contents.all { it != null } shouldBe true
                    root.getItem(4)?.type shouldBe Material.PLAYER_HEAD
                    root.getItem(20)?.type shouldBe Material.CRAFTING_TABLE
                    root.getItem(22)?.type shouldBe Material.WRITABLE_BOOK
                    root.getItem(24)?.type shouldBe Material.GOLDEN_HELMET
                    root.getItem(30)?.type shouldBe Material.EXPERIENCE_BOTTLE
                    root.getItem(32)?.type shouldBe Material.KNOWLEDGE_BOOK
                    root.getItem(harness.layouts.slot(JobsView.Main, "back"))?.type shouldBe Material.BLUE_STAINED_GLASS_PANE
                    root.getItem(49)?.type shouldBe Material.GRAY_STAINED_GLASS_PANE
                    root.assertNamedSurfacesAreNonItalic()

                    val unsafeSwap = clickTop(
                        paper,
                        harness.player,
                        20,
                        ClickType.NUMBER_KEY,
                        InventoryAction.HOTBAR_SWAP,
                    )
                    unsafeSwap.isCancelled shouldBe true
                    paper.performTicks(1)
                    harness.player.openInventory.topInventory shouldBe root

                    val catalogClick = clickTop(paper, harness.player, 20)
                    catalogClick.isCancelled shouldBe true
                    harness.player.openInventory.topInventory shouldBe root

                    paper.performTicks(1)

                    val catalogView = harness.player.openInventory
                    plain(catalogView.title()) shouldBe "Каталог профессий"
                    catalogView.topInventory.getItem(22)?.type shouldBe Material.GRAY_DYE
                    catalogView.topInventory.getItem(45)?.type shouldBe Material.BLUE_STAINED_GLASS_PANE
                    catalogView.topInventory.assertNamedSurfacesAreNonItalic()

                    clickTop(paper, harness.player, 45).isCancelled shouldBe true
                    paper.performTicks(1)
                    plain(harness.player.openInventory.title()) shouldBe "Работы"
                }
            }
        }
    }

    "menu owns top, bottom-shift and drag interactions without cancelling unrelated inventories" {
        MockBukkitTestRuntime.open().use { paper ->
            requireSupportedMockBukkit {
                menuHarness(paper).use { harness ->
                    harness.menu.open(harness.player)

                    clickTop(paper, harness.player, 0).isCancelled shouldBe true
                    val shiftClick = clickTop(
                        paper,
                        harness.player,
                        harness.player.openInventory.topInventory.size,
                        ClickType.SHIFT_LEFT,
                        InventoryAction.MOVE_TO_OTHER_INVENTORY,
                    )
                    shiftClick.isShiftClick shouldBe true
                    shiftClick.isCancelled shouldBe true
                    paper.callEvent(
                        InventoryDragEvent(
                            harness.player.openInventory,
                            ItemStack(Material.DIAMOND),
                            ItemStack(Material.AIR),
                            true,
                            mapOf(0 to ItemStack(Material.DIAMOND)),
                        ),
                    ).isCancelled shouldBe true

                    val unrelated = Bukkit.createInventory(null, 9, Component.text("Unrelated"))
                    requireNotNull(harness.player.openInventory(unrelated))
                    clickTop(paper, harness.player, 0).isCancelled shouldBe false
                    paper.callEvent(
                        InventoryDragEvent(
                            harness.player.openInventory,
                            ItemStack(Material.DIAMOND),
                            ItemStack(Material.AIR),
                            true,
                            mapOf(0 to ItemStack(Material.DIAMOND)),
                        ),
                    ).isCancelled shouldBe false
                }
            }
        }
    }

    "admin entry is rendered and routed only while the player holds the permission" {
        MockBukkitTestRuntime.open().use { paper ->
            requireSupportedMockBukkit {
                menuHarness(paper).use { harness ->
                    harness.menu.open(harness.player)
                    harness.player.openInventory.topInventory.getItem(49)?.type shouldBe Material.GRAY_STAINED_GLASS_PANE

                    harness.player.isOp = true
                    harness.menu.open(harness.player)
                    harness.player.openInventory.topInventory.getItem(49)?.type shouldBe Material.COMMAND_BLOCK

                    clickTop(paper, harness.player, 49).isCancelled shouldBe true
                    paper.performTicks(1)

                    plain(harness.player.openInventory.title()) shouldBe "Управление работами"
                    harness.player.openInventory.topInventory.getItem(36)?.type shouldBe Material.BLUE_STAINED_GLASS_PANE
                    harness.player.openInventory.topInventory.assertNamedSurfacesAreNonItalic()
                }
            }
        }
    }

    "unavailable job control is inert and never calls the join API" {
        MockBukkitTestRuntime.open().use { paper ->
            requireSupportedMockBukkit {
                menuHarness(paper).use { harness ->
                    val job = mockk<Job> {
                        every { id } returns "miner"
                        every { maxLevel } returns 100
                        every { joinPrice } returns ConfiguredPrice.FREE
                        every { leavePrice } returns ConfiguredPrice.FREE
                        every { resetsOnQuit } returns false
                        every { getIcon(harness.player) } returns ItemStack(Material.IRON_PICKAXE)
                    }
                    every { harness.ecoJobs.job("miner") } returns job
                    every { harness.ecoJobs.name(job) } returns Component.text("Шахтёр")
                    every { harness.ecoJobs.description(job) } returns Component.text("Добывает руду")
                    every { harness.ecoJobs.active(harness.player, job) } returns false
                    every { harness.ecoJobs.has(harness.player, job) } returns false
                    every { harness.ecoJobs.canJoin(harness.player, job) } returns false
                    every { harness.ecoJobs.level(harness.player, job) } returns 1
                    every { harness.ecoJobs.xp(harness.player, job) } returns 0.0
                    every { harness.ecoJobs.requiredXp(harness.player, job) } returns "100"
                    every { harness.ecoJobs.progress(harness.player, job) } returns 0.0
                    every { harness.ecoJobs.rank(harness.player, job) } returns null

                    harness.menu.open(harness.player, JobsView.JobCard("miner", JobsView.Main))
                    harness.player.openInventory.topInventory.getItem(40)?.type shouldBe Material.GRAY_DYE

                    clickTop(paper, harness.player, 40).isCancelled shouldBe true
                    paper.performTicks(1)

                    verify(exactly = 0) { harness.ecoJobs.join(harness.player, job) }
                    harness.player.openInventory.topInventory.getItem(40)?.type shouldBe Material.GRAY_DYE
                }
            }
        }
    }

    "guild board opens a profession directly, keeps locked jobs inspectable and refreshes the selected job" {
        MockBukkitTestRuntime.open().use { paper ->
            val screens = mutableListOf<PaperDialogScreen>()
            val earnings = mockk<EarningsService> {
                every { report(any(), any()) } answers { CompletableFuture<EarningsReport>() }
            }
            menuHarness(paper, JobsMenuPresentation.DIALOG, earnings, shopEnabled = true,
                languageFolder = operatorLocales("classic")) { _, screen -> screens += screen }.use { h ->
                val jobs = guildJobs(h)
                every { h.ecoJobs.jobs() } returns jobs
                jobs.forEach { every { h.ecoJobs.canJoin(h.player, it) } returns true }
                h.openParent()
                screens.last().buttons.single().onClick.handle(mockk(relaxed = true))
                val board = screens.last()
                caption(board.exitButton!!.label) shouldBe "Назад"
                board.columns shouldBe 3
                board.buttons.take(12).map { caption(it.label) } shouldBe listOf(
                    "Пчеловод", "Фермер", "Рыбак", "Лесоруб", "Шахтер", "Охотник",
                    "Кузнец", "Переплавщик", "Заводчанин", "Строитель", "Зачарователь", "Исследователь",
                )
                board.buttons.drop(12).map { it.id.value } shouldBe
                    listOf("leaderboard", "boosts", "shop", "help", "fill_services_16", "fill_services_17")
                board.buttons.take(12).map { buttonIcon(it.label) }.distinct().size shouldBe 12
                buttonIcon(board.buttons[3].label) shouldBe Character.toString(0x10A024)
                buttonIcon(board.buttons[8].label) shouldBe Character.toString(0xF9069)
                buttonIcon(board.buttons[6].label) shouldBe Character.toString(0x10A025)
                board.assertMainGrid()
                board.body.joinToString { plain(it.text) }.contains("0 из 3") shouldBe true
                repeat(professions.size) { position ->
                    val tile = screens.last().buttons[position]
                    val expected = professions.indexOfFirst { it.second == caption(tile.label) }
                    tile.id.value shouldBe "job_$expected"
                    tile.onClick.handle(mockk(relaxed = true))
                    screens.last().id shouldBe "ecojobs.job"
                    val card = screens.last()
                    plain(card.title).filter(Char::isLetter) shouldBe professions[expected].second
                    card.columns shouldBe 2
                    card.buttons.map { it.width }.distinct() shouldBe listOf(143)
                    card.assertMainGrid()
                    card.buttons.none { caption(it.label).contains("…") } shouldBe true
                    val choose = card.buttons.first()
                    choose.id.value shouldBe "action"
                    buttonIcon(choose.label) shouldBe buttonIcon(tile.label)
                    caption(choose.label) shouldBe "Выбрать профессию"
                    val actions = card.buttons.filterNot { it.id.value.startsWith("fill_") }
                    actions.map { it.id.value } shouldBe listOf("action", "earnings", "scale", "leaderboard", "boosts")
                    actions.map { buttonIcon(it.label) }.distinct().size shouldBe actions.size
                    caption(actions[1].label) shouldBe "Заработок ›"
                    plain(actions[1].tooltip).contains("автоматически") shouldBe true
                    verify { h.ecoJobs.job(professions[expected].first) }
                    screens.last().exitButton!!.onClick.handle(mockk(relaxed = true))
                }
                screens.last().buttons[4].onClick.handle(mockk(relaxed = true))
                screens.last().id shouldBe "ecojobs.job"
                verify(exactly = 0) { h.ecoJobs.join(any(), any()) }
                every { h.ecoJobs.active(h.player, jobs[8]) } returns true
                every { h.ecoJobs.activeJobs(h.player) } returns listOf(jobs[8])
                every { h.ecoJobs.has(h.player, jobs[3]) } returns false
                screens.last().exitButton!!.onClick.handle(mockk(relaxed = true))
                val refreshed = screens.last()
                refreshed.id shouldBe "ecojobs.main"
                refreshed.columns shouldBe 3
                refreshed.assertMainGrid()
                caption(refreshed.buttons[12].label) shouldBe "Мои работы"
                caption(refreshed.buttons[4].label) shouldBe "✔ Шахтер"
                caption(refreshed.buttons[11].label) shouldBe "× Исследователь"
                plain(refreshed.buttons[11].tooltip).contains("[Недоступно] Исследователь") shouldBe true
                refreshed.buttons[11].onClick.handle(mockk(relaxed = true))
                screens.last().buttons.none { it.id.value == "action" } shouldBe true
                verify(exactly = 0) { h.ecoJobs.join(any(), any()) }

                val custom = "Старший мастер сборочного цеха"
                every { h.ecoJobs.name(jobs[0]) } returns Component.text(custom)
                every { h.ecoJobs.description(jobs[0]) } returns Component.text("Собирайте детали в цехе.")
                every { h.ecoJobs.has(h.player, jobs[3]) } returns true
                every { h.ecoJobs.has(h.player, jobs[0]) } returns false
                h.menu.openRoot(h.player)
                val extended = screens.last()
                extended.assertMainGrid()
                caption(extended.buttons.first().label).startsWith("× ") shouldBe true
                caption(extended.buttons.first().label).endsWith("…") shouldBe true
                plain(extended.buttons.first().tooltip).contains(custom) shouldBe true
            }
        }
    }

    "guild board starts service actions on a new row and returns to the visited menu" {
        MockBukkitTestRuntime.open().use { paper ->
            val screens = mutableListOf<PaperDialogScreen>()
            menuHarness(paper, JobsMenuPresentation.DIALOG, useClientLocale = true,
                languageFolder = operatorLocales("classic_survival")) { _, screen -> screens += screen }.use { h ->
                val jobs = guildJobs(h)
                every { h.ecoJobs.jobs() } returns jobs
                h.openParent()
                repeat(3) {
                    screens.last().buttons.single().onClick.handle(mockk(relaxed = true))
                    val root = screens.last()
                    root.assertMainGrid()
                    root.buttons.drop(12).map { it.id.value } shouldBe
                        listOf("leaderboard", "boosts", "help")
                    val exit = requireNotNull(root.exitButton)
                    caption(exit.label) shouldBe "Назад"
                    exit.closeDialogBeforeAction shouldBe false
                    exit.onClick.handle(mockk(relaxed = true))
                    screens.last().id shouldBe "test.parent"
                }
                verify(exactly = 0) { h.player.closeDialog() }
                h.player.setLocale(Locale.US)
                h.player.addAttachment(h.plugin, "arcecojobs.admin", true)
                every { h.ecoJobs.jobs() } returns jobs.take(10)
                h.menu.openRoot(h.player)
                val complete = screens.last()
                complete.assertMainGrid()
                complete.buttons.count { !it.id.value.startsWith("fill_") } shouldBe 14
                complete.buttons[15].id.value shouldBe "admin"
                caption(complete.exitButton!!.label) shouldBe "Close"
            }
        }
    }

    "native dialogs navigate, show details, invalidate stale buttons and keep inventory as an explicit fallback" {
        MockBukkitTestRuntime.open().use { paper ->
            val screens = mutableListOf<PaperDialogScreen>()
            menuHarness(paper, JobsMenuPresentation.DIALOG) { _, screen -> screens += screen }.use { h ->
                h.menu.openRoot(h.player)
                val root = screens.last()
                root.id shouldBe "ecojobs.main"
                plain(root.externalTitle) shouldBe "Работы"
                root.externalTitle.color()?.value() shouldBe 0xffb277
                root.assertMainGrid()
                root.buttons.map { it.id.value } shouldBe listOf("catalog", "leaderboard", "boosts", "help")
                root.exitButton shouldNotBe null
                root.canCloseWithEscape shouldBe true
                (h.player.openInventory.topInventory?.type == InventoryType.CHEST) shouldBe false
                root.body.joinToString { plain(it.text) }.contains("0 из 3") shouldBe true
                fun click(screen: PaperDialogScreen, id: String) {
                    (screen.buttons + listOfNotNull(screen.exitButton)).single { it.id.value == id }
                        .onClick.handle(mockk<PaperDialogClickContext>(relaxed = true))
                    paper.performTicks(1)
                }
                click(root, "catalog")
                screens.last().id shouldBe "ecojobs.catalog"
                screens.last().body.joinToString { plain(it.text) }.contains("Список профессий пока пуст") shouldBe true
                val count = screens.size
                click(root, "boosts")
                screens.size shouldBe count
                click(screens.last(), "back")
                click(screens.last(), "help")
                screens.last().id shouldBe "ecojobs.help"
                screens.last().buttons.isEmpty() shouldBe true
                screens.last().body.joinToString { plain(it.text) }.contains("/arcjobs boost list") shouldBe true
                val old = screens.last()
                paper.callEvent(org.bukkit.event.player.PlayerQuitEvent(h.player, Component.empty()))
                click(old, "back")
                screens.last() shouldBe old
                h.menu.openRoot(h.player, JobsMenuPresentation.INVENTORY)
                plain(h.player.openInventory.title()) shouldBe "Работы"
                clickTop(paper, h.player, h.layouts.slot(JobsView.Main, "catalog"))
                paper.performTicks(1)
                plain(h.player.openInventory.title()) shouldBe "Каталог профессий"
                h.menu.openRoot(h.player)
                screens.last().id shouldBe "ecojobs.main"
                (h.player.openInventory.topInventory?.type == InventoryType.CHEST) shouldBe false
                screens.forEach { screen ->
                    (listOf(screen.title) + screen.body.map { it.text } + screen.buttons.flatMap { listOf(it.label, it.tooltip) })
                        .forEach { it.assertNoExplicitItalicChildren() }
                }
            }
        }
    }

    "automatic root footer honors Close while declared child Back follows native history" {
        MockBukkitTestRuntime.open().use { paper ->
            val screens = mutableListOf<PaperDialogScreen>()
            // Missing metadata and every value except explicit "close" resolve to Back.
            var back = true
            menuHarness(paper, JobsMenuPresentation.DIALOG, escapeBack = { back }) { _, screen -> screens += screen }.use { h ->
                val job = mockJob(h)
                every { h.ecoJobs.jobs() } returns listOf(job)
                h.menu.openRoot(h.player)
                // Core supplies the root footer; explicit child footers remain Back.
                screens.last().exitButton shouldNotBe null
                screens.last().buttons.any { it.id.value == "back" } shouldBe false
                fun click(id: String) {
                    val screen = screens.last()
                    (screen.buttons + listOfNotNull(screen.exitButton)).single { it.id.value == id }
                        .onClick.handle(mockk(relaxed = true))
                    paper.performTicks(1)
                }
                click("job_0")
                click("scale")
                click("next")
                click("info_content_0")
                screens.last().exitButton?.id?.value shouldBe "detail_back"
                click("detail_back")
                screens.last().buttons.any { it.id.value == "previous" } shouldBe true
                click("back")
                screens.last().id shouldBe "ecojobs.job"
                click("back")
                screens.last().id shouldBe "ecojobs.main"
                verify(exactly = 0) { h.player.closeInventory() }
                back = false
                click("job_0")
                click("back")
                screens.last().exitButton?.id?.value shouldBe "close"
                screens.last().buttons.any { it.id.value == "back" } shouldBe false
                screens.all { it.canCloseWithEscape && it.exitButton != null } shouldBe true
                screens.forEach { screen ->
                    if (screen.id == "ecojobs.main") {
                        screen.buttons.chunked(screen.columns).map { row -> row.map { it.width } }.distinct() shouldBe
                            listOf(listOf(96, 100, 100))
                    } else {
                        screen.buttons.map { it.width }.distinct().size.coerceAtLeast(1) shouldBe 1
                    }
                    screen.exitButton!!.width shouldBe 200
                }
                val last = screens.last()
                click("close")
                last.exitButton!!.onClick.handle(mockk(relaxed = true))
                screens.last() shouldBe last
            }
        }
    }

    "the guild opens personal boosts directly, including for staff, while a named target remains administrative" {
        MockBukkitTestRuntime.open().use { paper ->
            val screens = mutableListOf<PaperDialogScreen>()
            menuHarness(paper, JobsMenuPresentation.DIALOG) { _, screen -> screens += screen }.use { h ->
                val settings = AddonSettings.load(h.dataFolder.resolve("config.yml").toFile())
                val locale = JobsLocale(h.dataFolder.toFile()) { settings }
                val command = JobsCommand({ settings }, locale, h.ecoJobs, h.boosts, { h.boosters }, h.vouchers, h.menu,
                    { CompletableFuture.completedFuture(Result.success(Unit)) })
                h.menu.installAdminActions(command::executeAdmin)
                fun run(vararg args: String) = command.onCommand(h.player, mockk(relaxed = true), "arcjobs", args)
                run("boost", "list")
                screens.single().id shouldBe "ecojobs.boosts"
                (screens.last().exitButton!!.label as TranslatableComponent).key() shouldBe "mco.notification.dismiss"
                screens.last().buttons.isEmpty() shouldBe true
                val empty = screens.last().body.joinToString { plain(it.text) }
                empty.contains("Пока нет активных усилений") shouldBe true
                empty.contains("ПКМ") shouldBe true
                empty.contains("1×") shouldBe false
                run("boost", "list", "Other")
                screens.size shouldBe 1
                verify(exactly = 0) { h.boosts.loadActive(any(), any()) }
                h.player.addAttachment(h.plugin, "arcecojobs.admin.boost", true)
                val active = BoostInstance(java.util.UUID.randomUUID(), BoostType.XP, 200, setOf("all"), Instant.now().plusSeconds(3600))
                every { h.boosts.active(h.player) } returns listOf(active)
                run("BOOST", "LIST")
                screens.last().id shouldBe "ecojobs.boosts"
                screens.last().buttons.isEmpty() shouldBe true
                val details = screens.last().body.joinToString { plain(it.text) }
                listOf("Опыт", "2×", "Все профессии", "ещё", "вне игры").all(details::contains) shouldBe true
                run("boost", "list", "Other")
                screens.last().id shouldBe "ecojobs.admin.list"
                screens.last().inputs.single().initial shouldBe "Other"
            }
        }
    }

    "guild shop shows both sections and blocks unaffordable, cancelled and stale purchases" {
        MockBukkitTestRuntime.open().use { paper ->
            val screens = mutableListOf<PaperDialogScreen>()
            val shop = mockk<BoosterShopService>()
            val result = CompletableFuture<PurchaseResult>()
            every { shop.buy(any(), any(), any()) } returns result
            var tokens = 630
            every { shop.paidVouchers(any()) } returns emptyList()
            every { shop.canAfford(any(), any()) } answers {
                val price = secondArg<BoosterPrice>()
                price.amount <= BigDecimal(if (price.currency == ShopCurrency.MONEY) 5000 else tokens)
            }
            menuHarness(paper, JobsMenuPresentation.DIALOG, shopEnabled = true, shop = shop, useClientLocale = true) { _, screen ->
                screens += screen
            }.use { h ->
                val settings = AddonSettings.load(h.dataFolder.resolve("config.yml").toFile()).let { it.copy(shop = it.shop.copy(enabled = true)) }
                val locale = JobsLocale(h.dataFolder.toFile()) { settings }
                val project = Path.of(System.getProperty("arcecojobs.projectDir"))
                val registry = BoosterRegistry.load(project.resolve("src/main/resources/boosters.yml").toFile(), settings, setOf("miner"))
                every { h.boosters.values() } returns registry.values()
                every { h.boosters.get(any()) } answers { registry.get(firstArg()) }
                val command = JobsCommand({ settings }, locale, h.ecoJobs, h.boosts, { h.boosters }, h.vouchers, h.menu,
                    { CompletableFuture.completedFuture(Result.success(Unit)) }, shop)
                fun click(id: String) {
                    val screen = screens.last()
                    (screen.buttons + listOfNotNull(screen.exitButton)).single { it.id.value == id }.onClick.handle(mockk(relaxed = true))
                }
                command.onCommand(h.player, mockk(relaxed = true), "arcjobs", arrayOf("shop"))
                val catalog = screens.single()
                catalog.id shouldBe "ecojobs.shop"
                (catalog.exitButton!!.label as TranslatableComponent).key() shouldBe "mco.notification.dismiss"
                catalog.columns shouldBe 3
                catalog.buttons.size shouldBe 12
                catalog.buttons.map { it.width }.distinct() shouldBe listOf(JobsShopLayout.WIDTH)
                plain(catalog.buttons[1].label).contains("Монеты · Буст 1.25×") shouldBe true
                plain(catalog.buttons[7].label).contains("Жетоны · Буст 1.5×") shouldBe true
                catalog.body.any { "/vote" in plain(it.text) } shouldBe true
                val offers = catalog.buttons.filter { it.id.value.startsWith("content_") }
                offers.size shouldBe 6
                offers.zip(listOf(5000, 30000, 120000, 320, 630, 1140)).forEachIndexed { index, (offer, price) ->
                    val glyph = if (index < 3) "💰" else ""
                    plain(offer.label).contains("$price$glyph") shouldBe true
                    offer.label.textDescendants().single { glyph in it.content() }.color()?.value() shouldBe 0xffffff
                    val affordable = index in listOf(0, 3, 4)
                    offer.label.textDescendants().single { it.content() == price.toString() }.color()?.value() shouldBe
                        if (affordable) 0xf4d87a else 0xff6b61
                    plain(offer.tooltip).contains("Недостаточно") shouldBe !affordable
                    plain(offer.label).contains("›") shouldBe affordable
                }
                click("content_1")
                screens.last().id shouldBe "ecojobs.shop"
                click("content_5")
                screens.last().id shouldBe "ecojobs.shop"
                verify(exactly = 0) { shop.buy(any(), any(), any()) }
                tokens = 1140
                repeat(3) {
                    click("content_5")
                    val confirmation = screens.last()
                    confirmation.id shouldBe "ecojobs.shop-confirm"
                    val body = confirmation.body.joinToString { plain(it.text) }
                    listOf("Буст", "1.5×", "60д", "1140", "жетоны", "Все профессии", "ПКМ").all(body::contains) shouldBe true
                    plain(confirmation.buttons.single().label) shouldBe "Купить за 1140"
                    click("cancel")
                    screens.last().id shouldBe "ecojobs.shop"
                    (screens.last().exitButton!!.label as TranslatableComponent).key() shouldBe "mco.notification.dismiss"
                    plain(screens.last().title) shouldBe "Лавка усилений"
                    confirmation.buttons.single().onClick.handle(mockk(relaxed = true))
                }
                click("content_0")
                val original = registry.get("all-125-1d")!!
                every { h.boosters.get(original.id) } returns original.copy(price = original.price!!.copy(amount = BigDecimal("1600")))
                click("confirm")
                screens.last().id shouldBe "ecojobs.shop"
                verify(exactly = 0) { shop.buy(any(), any(), any()) }
                every { h.boosters.get(original.id) } returns original
                click("content_0")
                val pay = screens.last().buttons.single()
                plain(pay.label) shouldBe "Купить за 5000💰"
                val buyerId = h.player.uniqueId
                repeat(2) { pay.onClick.handle(mockk(relaxed = true)) }
                verify(exactly = 1) { shop.buy(buyerId, original, any()) }
                screens.last().buttons.isEmpty() shouldBe true
                result.complete(PurchaseResult.InsufficientFunds)
                paper.performTicks(2)
                screens.last().id shouldBe "ecojobs.shop"
                screens.last().body.joinToString { plain(it.text) }.contains("Недостаточно") shouldBe true
                h.player.setLocale(Locale.ENGLISH)
                h.menu.openRoot(h.player)
                click("shop")
                click("content_3")
                plain(screens.last().buttons.single().label) shouldBe "Buy for 320"
                click("cancel")
                click("back")
                screens.last().id shouldBe "ecojobs.main"
                verify(exactly = 1) { shop.buy(any(), any(), any()) }
                verify(exactly = 0) { h.vouchers.create(any(), h.player, shopPreview = true, previewPrice = any()) }

                h.player.setLocale(Locale.forLanguageTag("ru-RU"))
                val paid = mockk<ShopPurchase> {
                    every { presetId } returns "profit-shift"
                    every { price } returns BoosterPrice(ShopCurrency.MONEY, BigDecimal("3500"))
                }
                every { shop.paidVouchers(buyerId) } returns listOf(paid)
                h.menu.openShop(h.player)
                screens.last().columns shouldBe 3
                screens.last().buttons.size shouldBe 16
                val claim = screens.last().buttons.single { it.id.value == "content_6" }
                plain(claim.label).contains("Забрать талон") shouldBe true
                plain(claim.tooltip).contains("Уже оплачено") shouldBe true
                click("content_6")
                verify(exactly = 1) { shop.buy(buyerId, match { it.id == "profit-shift" && !it.shopVisible }, any()) }

                every { shop.paidVouchers(buyerId) } returns emptyList()
                every { h.boosters.values() } returns registry.values().filterNot { it.id == original.id }
                h.menu.openShop(h.player)
                screens.last().columns shouldBe 1
                screens.last().buttons.map { it.id.value } shouldBe listOf(
                    "section_money_1", "content_0", "content_1", "section_tokens_1", "content_2", "content_3", "content_4",
                )
            }
        }
    }

    "admin status uses the active preset count and localized shop state in both languages" {
        val languageFolder = System.getProperty("ruscrafting.opsRoot")?.let(Path::of)?.resolve("classic/plugins/ArcEcoJobs/lang")
        MockBukkitTestRuntime.open().use { paper ->
            menuHarness(paper, useClientLocale = true, languageFolder = languageFolder).use { h ->
                every { h.boosters.size } returns 18
                h.player.setLocale(Locale.forLanguageTag("ru"))
                plain(h.menu.adminStatus(h.player)) shouldBe "Наборов усилителей 18 · Магазин закрыт"
                h.player.setLocale(Locale.forLanguageTag("en"))
                plain(h.menu.adminStatus(h.player)) shouldBe "Booster presets 18 · Shop closed"
                verify(exactly = 0) { h.boosters.values() }
            }
        }
    }

    "Spawn operator locales and bundled dialog fallbacks show the same offer through to confirmation" {
        val source = System.getProperty("ruscrafting.opsRoot")?.let(Path::of)?.resolve("classic/plugins/ArcEcoJobs")
            ?: throw TestAbortedException("RusCrafting ops checkout is not configured")
        MockBukkitTestRuntime.open().use { paper ->
            val screens = mutableListOf<PaperDialogScreen>()
            val shop = mockk<BoosterShopService> {
                every { paidVouchers(any()) } returns emptyList()
                every { canAfford(any(), any()) } returns true
            }
            menuHarness(paper, JobsMenuPresentation.DIALOG, shopEnabled = true, shop = shop, useClientLocale = true,
                languageFolder = source.resolve("lang")) { _, screen -> screens += screen }.use { h ->
                val settings = AddonSettings.load(source.resolve("config.yml").toFile())
                val registry = BoosterRegistry.load(source.resolve("boosters.yml").toFile(), settings, setOf("miner"))
                every { h.boosters.values() } returns registry.values()
                every { h.boosters.get(any()) } answers { registry.get(firstArg()) }
                val job = mockJob(h)
                every { h.ecoJobs.jobs() } returns listOf(job)
                fun click(id: String) = screens.last().buttons.single { it.id.value == id }.onClick.handle(mockk(relaxed = true))
                for (language in listOf("ru", "en")) {
                    h.player.setLocale(Locale.forLanguageTag(language))
                    h.menu.openBoosts(h.player)
                    screens.last().id shouldBe "ecojobs.boosts"
                    h.menu.openRoot(h.player)
                    screens.last().buttons.any { it.id.value == "job_0" } shouldBe true
                    click("shop")
                    val offer = plain(screens.last().buttons.single { it.id.value == "content_3" }.label)
                    val amount = Regex("""[0-9]+""").find(offer)!!.value
                    click("content_3")
                    screens.last().id shouldBe "ecojobs.shop-confirm"
                    plain(screens.last().buttons.single().label).contains(amount) shouldBe true
                    val terms = screens.last().body.joinToString { plain(it.text) }
                    terms.contains(amount) shouldBe true
                    terms.contains(if (language == "ru") "жетоны" else "tokens") shouldBe true
                }
            }
        }
    }

    "inventory Escape closes direct shop entry and returns nested shop history including page" {
        MockBukkitTestRuntime.open().use { paper ->
            menuHarness(paper, JobsMenuPresentation.INVENTORY, escapeBack = { true }).use { h ->
                val project = Path.of(System.getProperty("arcecojobs.projectDir"))
                val registry = BoosterRegistry.load(
                    project.resolve("src/main/resources/boosters.yml").toFile(),
                    AddonSettings.load(project.resolve("src/main/resources/config.yml").toFile()),
                    setOf("miner"),
                )
                val preset = registry.values().first()
                val offers = List(29) { preset }
                every { h.boosters.values() } returns offers
                every { h.boosters.get(preset.id) } returns preset
                every { h.vouchers.create(any(), h.player, shopPreview = true, previewPrice = any()) } returns ItemStack(Material.PAPER)

                h.menu.openShop(h.player)
                h.menu.open(h.player, JobsView.Shop(2, JobsView.Main))
                h.menu.open(h.player, JobsView.ShopConfirm(preset, JobsView.Shop(2, JobsView.Main)))
                h.player.closeInventory(InventoryCloseEvent.Reason.PLAYER)
                paper.performTicks(1)
                h.player.openInventory.topInventory.getItem(h.layouts.slot(JobsView.Shop(2, JobsView.Main), "previous")) shouldNotBe null
                plain(h.player.openInventory.title()) shouldBe "Лавка усилений"
                h.player.closeInventory(InventoryCloseEvent.Reason.PLAYER)
                paper.performTicks(1)
                runCatching { plain(h.player.openInventory.title()) }.getOrNull() shouldNotBe "Работы"

                // A new screen opened before the deferred return runs owns the next tick.
                h.menu.open(h.player, JobsView.ShopConfirm(preset, JobsView.Shop(2, JobsView.Main)))
                h.player.closeInventory(InventoryCloseEvent.Reason.PLAYER)
                h.menu.open(h.player, JobsView.Main)
                paper.performTicks(1)
                plain(h.player.openInventory.title()) shouldBe "Работы"

                h.menu.open(h.player, JobsView.ShopConfirm(preset, JobsView.Shop(2, JobsView.Main)))
                h.player.closeInventory(InventoryCloseEvent.Reason.PLUGIN)
                paper.performTicks(1)
                runCatching { plain(h.player.openInventory.title()) }.getOrNull() shouldNotBe "Лавка усилений"

                h.menu.open(h.player, JobsView.ShopConfirm(preset, JobsView.Shop(2, JobsView.Main)))
                h.player.closeInventory(InventoryCloseEvent.Reason.DISCONNECT)
                paper.performTicks(1)
                runCatching { plain(h.player.openInventory.title()) }.getOrNull() shouldNotBe "Лавка усилений"
            }
        }
    }

    "dialog join is consumed once and leaving still requires confirmation with cancellation" {
        MockBukkitTestRuntime.open().use { paper ->
            val screens = mutableListOf<PaperDialogScreen>()
            menuHarness(paper, JobsMenuPresentation.DIALOG) { _, screen -> screens += screen }.use { h ->
                val job = mockJob(h)
                every { h.ecoJobs.jobs() } returns listOf(job)
                var active = false
                every { h.ecoJobs.active(h.player, job) } answers { active }
                every { h.ecoJobs.canJoin(h.player, job) } returns true
                every { h.ecoJobs.join(h.player, job) } answers { active = true; true }
                every { h.ecoJobs.leave(h.player, job) } answers { active = false; true }
                fun click(id: String, twice: Boolean = false) {
                    val button = (screens.last().buttons + listOfNotNull(screens.last().exitButton)).single { it.id.value == id }
                    button.onClick.handle(mockk(relaxed = true))
                    if (twice) button.onClick.handle(mockk(relaxed = true))
                    paper.performTicks(1)
                }
                h.menu.openRoot(h.player)
                click("job_0")
                screens.last().id shouldBe "ecojobs.job"
                screens.last().buttons.first().id.value shouldBe "action"
                click("action", twice = true)
                verify(exactly = 1) { h.ecoJobs.join(h.player, job) }
                screens.last().buttons.last().id.value shouldBe "action"
                caption(screens.last().buttons.last().label) shouldBe "Покинуть профессию"
                screens.last().assertMainGrid()
                click("action")
                screens.last().id shouldBe "ecojobs.leave"
                screens.last().body.joinToString { plain(it.text) }.contains("Шахтёр") shouldBe true
                click("cancel")
                verify(exactly = 0) { h.ecoJobs.leave(h.player, job) }
                click("action")
                click("confirm", twice = true)
                verify(exactly = 1) { h.ecoJobs.leave(h.player, job) }
                screens.last().id shouldBe "ecojobs.job"
                every { h.ecoJobs.canJoin(h.player, job) } returns false
                h.menu.open(h.player, JobsView.JobCard("miner", JobsView.Main))
                screens.last().buttons.none { it.id.value == "action" } shouldBe true
                click("scale")
                screens.last().id shouldBe "ecojobs.levels"
                click("info_content_0")
                screens.last().id shouldBe "ecojobs.levels.detail"
                click("detail_back")
                caption(screens.last().buttons.single { it.id.value == "next" }.label).trim('‹', '›', ' ') shouldBe "Следующая"
                click("next")
                caption(screens.last().buttons.single { it.id.value == "previous" }.label).trim('‹', '›', ' ') shouldBe "Предыдущая"
            }
        }
    }

    "inventory job cards resolve legacy XP values alongside the current experience line" {
        MockBukkitTestRuntime.open().use { paper ->
            menuHarness(paper).use { h ->
                val job = mockJob(h)
                val translations = h.locale.prepare(h.dataFolder.toFile())
                listOf(translations.russian, translations.english).forEach {
                    it.set("menu.job.overview-lore", listOf("<xp> / <required> (<progress>%)", "<experience>"))
                }
                h.locale.install(translations)
                every { h.ecoJobs.xp(h.player, job) } returns 42.5
                every { h.ecoJobs.progress(h.player, job) } returns 0.425
                fun overview(): List<String> {
                    h.menu.open(h.player, JobsView.JobCard("miner", JobsView.Main))
                    return requireNotNull(h.player.openInventory.topInventory.getItem(13)?.lore()).map(::plain)
                }
                overview() shouldBe listOf("42,5 / 100 (42,5%)", "Опыт 42,5 / 100 (42,5%)")
                val maximum = job.maxLevel
                every { h.ecoJobs.level(h.player, job) } returns maximum
                overview() shouldBe listOf("42,5 / Максимальный уровень (100%)", "Максимальный уровень")
                verify(exactly = 2) { h.ecoJobs.xp(h.player, job) }
                verify(exactly = 1) { h.ecoJobs.requiredXp(h.player, job) }
                verify(exactly = 1) { h.ecoJobs.progress(h.player, job) }
                verify(exactly = 0) { job.getExpForLevel(maximum + 1) }
            }
        }
    }

    "job cards show provider fees and retained progress before joining in both languages" {
        MockBukkitTestRuntime.open().use { paper ->
            val screens = mutableListOf<PaperDialogScreen>()
            menuHarness(paper, JobsMenuPresentation.DIALOG, useClientLocale = true) { _, screen -> screens += screen }.use { h ->
                val job = mockJob(h)
                every { h.ecoJobs.canJoin(h.player, job) } returns true
                val card = JobsView.JobCard("miner", JobsView.Main)
                h.beginDialog()
                listOf("ru-RU", "en-US").forEach { language ->
                    h.player.setLocale(Locale.forLanguageTag(language))
                    h.menu.open(h.player, card)
                    val body = screens.last().body.joinToString { plain(it.text) }
                    if (language == "ru-RU") {
                        body.contains("Вступление бесплатно") shouldBe true
                        body.contains("Выход бесплатно") shouldBe true
                        body.contains("уровень и опыт сохранятся") shouldBe true
                    } else {
                        body.contains("Join free") shouldBe true
                        body.contains("Leave free") shouldBe true
                        body.contains("level and XP will be kept") shouldBe true
                    }
                    listOf("EcoJobs", "LuckPerms", "PlaceholderAPI").none(body::contains) shouldBe true
                    screens.last().buttons.first().id.value shouldBe "action"
                }
                h.player.setLocale(Locale.forLanguageTag("ru-RU"))
                every { job.joinPrice } returns coinPrice({ 125.5 })
                every { job.leavePrice } returns coinPrice({ 25.0 })
                every { job.resetsOnQuit } returns true
                h.menu.open(h.player, card)
                val body = screens.last().body.joinToString { plain(it.text) }
                body.contains("Вступление 125.5💰") shouldBe true
                body.contains("Выход 25💰") shouldBe true
                body.contains("уровень и опыт будут сброшены") shouldBe true
                val glyphs = screens.last().body.flatMap { it.text.textDescendants() }
                    .filter { "💰" in it.content() }
                glyphs.isNotEmpty() shouldBe true
                glyphs.all { it.color()?.value() == 0xffffff } shouldBe true
                verify(exactly = 0) { h.ecoJobs.join(any(), any()) }
                verify(exactly = 0) { h.ecoJobs.leave(any(), any()) }
            }
        }
    }

    "join restrictions distinguish locked jobs full slots and unaffordable fees" {
        MockBukkitTestRuntime.open().use { paper ->
            val screens = mutableListOf<PaperDialogScreen>()
            menuHarness(paper, JobsMenuPresentation.DIALOG) { _, screen -> screens += screen }.use { h ->
                val job = mockJob(h)
                every { h.ecoJobs.jobs() } returns listOf(job)
                every { h.ecoJobs.canJoin(h.player, job) } returns true
                every { h.ecoJobs.has(h.player, job) } returns false
                h.openDialog(JobsView.Catalog(false, 1, JobsView.Main))
                // A locked catalog entry still opens its information; it cannot join the job.
                screens.last().buttons.single { it.id.value == "content_0" }.onClick.handle(mockk(relaxed = true))
                screens.last().id shouldBe "ecojobs.job"
                screens.last().body.joinToString { plain(it.text) }.contains("профессия ещё не открыта") shouldBe true
                screens.last().body.single().width shouldBe 300
                screens.last().assertMainGrid()
                screens.last().buttons.none { it.id.value == "action" } shouldBe true

                every { h.ecoJobs.has(h.player, job) } returns true
                every { h.ecoJobs.activeJobs(h.player) } returns List(3) { job }
                h.menu.open(h.player, JobsView.JobCard("miner", JobsView.Main))
                screens.last().body.joinToString { plain(it.text) }.contains("Заняты все места: 3/3") shouldBe true
                screens.last().buttons.none { it.id.value == "action" } shouldBe true

                every { h.ecoJobs.activeJobs(h.player) } returns emptyList()
                every { job.joinPrice } returns coinPrice({ 40.0 }, { false })
                h.menu.open(h.player, JobsView.JobCard("miner", JobsView.Main))
                screens.last().body.joinToString { plain(it.text) }.contains("Недостаточно монет. Для действия нужно: 40💰") shouldBe true
                screens.last().buttons.none { it.id.value == "action" } shouldBe true
                verify(exactly = 0) { h.ecoJobs.join(any(), any()) }
            }
        }
    }

    "membership actions recheck affordability and changed terms before native mutation" {
        MockBukkitTestRuntime.open().use { paper ->
            val screens = mutableListOf<PaperDialogScreen>()
            menuHarness(paper, JobsMenuPresentation.DIALOG) { _, screen -> screens += screen }.use { h ->
                val job = mockJob(h)
                var active = false
                var affordable = true
                var joinFee = 10.0
                var leaveFee = 0.0
                var reset = false
                every { h.ecoJobs.active(h.player, job) } answers { active }
                every { h.ecoJobs.canJoin(h.player, job) } returns true
                every { job.joinPrice } returns coinPrice({ joinFee }, { affordable })
                every { job.leavePrice } returns coinPrice({ leaveFee }, { affordable })
                every { job.resetsOnQuit } answers { reset }
                every { h.ecoJobs.join(h.player, job) } answers { active = true; true }
                every { h.ecoJobs.leave(h.player, job) } answers { active = false; true }
                fun click(id: String) {
                    screens.last().buttons.single { it.id.value == id }.onClick.handle(mockk(relaxed = true))
                }
                val card = JobsView.JobCard("miner", JobsView.Main)
                h.openDialog(card)
                joinFee = 20.0
                click("action")
                verify(exactly = 0) { h.ecoJobs.join(any(), any()) }
                screens.last().body.joinToString { plain(it.text) }.contains("Вступление 20💰") shouldBe true
                affordable = false
                click("action")
                verify(exactly = 0) { h.ecoJobs.join(any(), any()) }
                screens.last().buttons.none { it.id.value == "action" } shouldBe true
                affordable = true
                h.menu.open(h.player, card)
                caption(screens.last().buttons.first().label) shouldBe "Условия вступления"
                click("action")
                screens.last().id shouldBe "ecojobs.join-confirm"
                plain(screens.last().buttons.single().label).contains("20💰") shouldBe true
                verify(exactly = 0) { h.ecoJobs.join(any(), any()) }
                joinFee = 25.0
                click("confirm")
                verify(exactly = 0) { h.ecoJobs.join(any(), any()) }
                plain(screens.last().buttons.single().label).contains("25💰") shouldBe true
                click("confirm")
                verify(exactly = 1) { h.ecoJobs.join(h.player, job) }
                click("action")
                screens.last().body.joinToString { plain(it.text) }.contains("уровень и опыт сохранятся") shouldBe true
                leaveFee = 30.0
                reset = true
                click("confirm")
                verify(exactly = 0) { h.ecoJobs.leave(any(), any()) }
                val revised = screens.last().body.joinToString { plain(it.text) }
                revised.contains("Выход: 30💰") shouldBe true
                revised.contains("уровень и опыт будут сброшены") shouldBe true
                affordable = false
                click("confirm")
                verify(exactly = 0) { h.ecoJobs.leave(any(), any()) }
                screens.last().buttons.none { it.id.value == "confirm" } shouldBe true
                screens.last().body.joinToString { plain(it.text) }.contains("Недостаточно монет") shouldBe true
                affordable = true
                h.menu.open(h.player, JobsView.LeaveConfirm("miner", card))
                click("confirm")
                verify(exactly = 1) { h.ecoJobs.leave(h.player, job) }
            }
        }
    }

    "custom job prices preserve the provider display as safe components" {
        MockBukkitTestRuntime.open().use { paper ->
            val screens = mutableListOf<PaperDialogScreen>()
            menuHarness(paper, JobsMenuPresentation.DIALOG) { _, screen -> screens += screen }.use { h ->
                val job = mockJob(h)
                val native = mockk<Price>()
                val price = mockk<ConfiguredPrice> {
                    every { this@mockk.price } returns native
                    every { identifier } returns "custom:crystals"
                    every { getValue(h.player) } returns 3.0
                    every { getDisplay(h.player) } returns "&b3 crystals <red>"
                    every { canAfford(h.player) } returns false
                }
                every { job.joinPrice } returns price
                every { h.ecoJobs.canJoin(h.player, job) } returns true
                h.openDialog(JobsView.JobCard("miner", JobsView.Main))
                val body = screens.last().body.joinToString { plain(it.text) }
                body.contains("Вступление 3 crystals <red>") shouldBe true
                body.contains("Недостаточно средств или предметов") shouldBe true
                body.contains("бесплатно") shouldBe true // The independent leave price remains free.
                screens.last().buttons.none { it.id.value == "action" } shouldBe true
                verify(exactly = 0) { h.ecoJobs.join(any(), any()) }
            }
        }
    }

    "rankings show heads and scores inline, keep the same visit across pages and return to the selector" {
        MockBukkitTestRuntime.open().use { paper ->
            val screens = mutableListOf<PaperDialogScreen>()
            menuHarness(paper, JobsMenuPresentation.DIALOG, languageFolder = operatorLocales("classic")) { _, screen -> screens += screen }.use { h ->
                fun click(id: String) {
                    screens.last().buttons.single { it.id.value == id }.onClick.handle(mockk(relaxed = true))
                }
                val rankings = (1..10).map { index ->
                    if (index == 3) RankingEntry(h.player.uniqueId, h.player.name, 98, 102.5)
                    else RankingEntry(java.util.UUID.randomUUID(), if (index == 1) "LongPlayerName99" else "Player$index", 101 - index, 100.0)
                }
                every { h.ecoJobs.rankings(null) } returns rankings
                every { h.ecoJobs.rank(h.player, null) } returns 3
                h.menu.openRoot(h.player)
                click("leaderboard")
                repeat(3) {
                    click("global")
                    val board = screens.last()
                    board.buttons.map { it.id.value } shouldBe listOf("next")
                    board.body.first().text.heads().map { it.id() } shouldBe rankings.take(8).map { it.uuid }
                    board.body.first().text.textDescendants().any { it.font() == Key.key("arc:dialog_panel_navy") } shouldBe true
                    board.body.first().text.textDescendants().all { it.insertion() == null } shouldBe true
                    caption(board.body.first().text).contains("LongPlayerName99") shouldBe true
                    plain(board.body.last().text).contains("Ваше место #3") shouldBe true
                    click("next")
                    screens.last().body.first().text.heads().map { it.id() } shouldBe rankings.takeLast(2).map { it.uuid }
                    caption(screens.last().body.first().text).contains("#9") shouldBe true
                    screens.last().exitButton!!.onClick.handle(mockk(relaxed = true))
                    screens.last().id shouldBe "ecojobs.leaderboard-selector"
                }
                screens.last().exitButton!!.onClick.handle(mockk(relaxed = true))
                screens.last().id shouldBe "ecojobs.main"
                verify(exactly = 0) { h.player.closeDialog() }
                verify(exactly = 0) { h.ecoJobs.captureLeaderboardPlayers(any()) }
            }
        }
    }

    "inventory rankings update actual skulls in place and keep the self card for an empty table" {
        MockBukkitTestRuntime.open().use { paper ->
            menuHarness(paper).use { h ->
                val scheduler = TestTaskScheduler()
                LifecycleTaskScope(scheduler).use { scope ->
                    BudgetedTaskQueue(scope).use { queue ->
                        every { h.ecoJobs.rankings(null) } returns emptyList()
                        h.menu.open(h.player, JobsView.Leaderboard(null, 1, JobsView.Main))
                        val inventory = h.player.openInventory.topInventory
                        inventory.getItem(49)?.type shouldBe Material.NAME_TAG
                        val score = RankingEntry(java.util.UUID.randomUUID(), "Builder", 20, 85.0)
                        every { h.ecoJobs.rankings(null) } returns listOf(score)
                        h.menu.refreshLeaderboards(queue)
                        scheduler.tick(2)
                        paper.performTicks(2)
                        (h.player.openInventory.topInventory === inventory) shouldBe true
                        val item = requireNotNull(inventory.getItem(10))
                        item.type shouldBe Material.PLAYER_HEAD
                        (item.itemMeta as org.bukkit.inventory.meta.SkullMeta).playerProfile?.id shouldBe score.uuid
                        inventory.assertNamedSurfacesAreNonItalic()
                        verify(exactly = 0) { h.ecoJobs.captureLeaderboardPlayers(any()) }
                    }
                }
            }
        }
    }

    "open ranking visits progress from warming to failed to current without replacing an unchanged or dismissed page" {
        MockBukkitTestRuntime.open().use { paper ->
            val screens = mutableListOf<PaperDialogScreen>()
            menuHarness(paper, JobsMenuPresentation.DIALOG) { _, screen -> screens += screen }.use { h ->
                val scheduler = TestTaskScheduler()
                LifecycleTaskScope(scheduler).use { scope ->
                    BudgetedTaskQueue(scope).use { queue ->
                        fun update() {
                            h.menu.refreshLeaderboards(queue)
                            scheduler.tick(2)
                        }
                        val job = mockJob(h)
                        val card = JobsView.JobCard("miner", JobsView.Main)
                        h.openDialog(card)
                        screens.last().buttons.single { it.id.value == "leaderboard" }.onClick.handle(mockk(relaxed = true))
                        plain(screens.last().body.single().text).contains("Готовим первый рейтинг") shouldBe true
                        every { h.ecoJobs.rankingsFailed() } returns true
                        update()
                        plain(screens.last().body.single().text).contains("временно недоступен") shouldBe true
                        every { h.ecoJobs.rankings(job) } returns emptyList()
                        update()
                        plain(screens.last().body.single().text).contains("Рейтинг пока пуст") shouldBe true
                        val score = RankingEntry(java.util.UUID.randomUUID(), "Player", 23, 45.0)
                        every { h.ecoJobs.rankings(job) } returns listOf(score)
                        update()
                        screens.last().body.first().text.heads().single().id() shouldBe score.uuid
                        val before = screens.size
                        update()
                        screens.size shouldBe before
                        h.menu.refreshLeaderboards(queue)
                        screens.last().exitButton!!.onClick.handle(mockk(relaxed = true))
                        scheduler.tick(2)
                        screens.last().id shouldBe "ecojobs.job"
                        verify(exactly = 0) { h.ecoJobs.captureLeaderboardPlayers(any()) }
                    }
                }
            }
        }
    }

    "boosts retain details and preset issuance rechecks permission at click time" {
        MockBukkitTestRuntime.open().use { paper ->
            val screens = mutableListOf<PaperDialogScreen>()
            menuHarness(paper, JobsMenuPresentation.DIALOG) { _, screen -> screens += screen }.use { h ->
                fun click(id: String) {
                    (screens.last().buttons + listOfNotNull(screens.last().exitButton)).single { it.id.value == id }.onClick.handle(mockk(relaxed = true))
                    paper.performTicks(1)
                }
                val boost = ru.ruscrafting.ecojobs.domain.BoostInstance(java.util.UUID.randomUUID(),
                    BoostType.XP, 150, setOf("all"), Instant.now().plusSeconds(3600))
                every { h.boosts.active(h.player) } returns listOf(boost)
                h.openDialog(JobsView.Boosts(null, 1, JobsView.Main))
                screens.last().buttons.isEmpty() shouldBe true
                screens.last().body.joinToString { plain(it.text) }.contains("Все профессии") shouldBe true
                val project = Path.of(System.getProperty("arcecojobs.projectDir"))
                val registry = BoosterRegistry.load(project.resolve("src/main/resources/boosters.yml").toFile(),
                    AddonSettings.load(project.resolve("src/main/resources/config.yml").toFile()), setOf("miner"))
                val preset = registry.values().first()
                every { h.boosters.values() } returns listOf(preset)
                every { h.vouchers.create(preset, h.player) } returns ItemStack(Material.PAPER).apply {
                    editMeta { it.displayName(Component.text("Талон")) }
                }
                h.player.isOp = true
                h.menu.open(h.player, JobsView.Presets(1, JobsView.Main))
                click("content_0")
                h.player.inventory.contents.filterNotNull().filter { it.type == Material.PAPER }.sumOf { it.amount } shouldBe 1
                h.player.isOp = false
                click("content_0")
                h.player.inventory.contents.filterNotNull().filter { it.type == Material.PAPER }.sumOf { it.amount } shouldBe 1
                screens.last().id shouldBe "ecojobs.main"
            }
        }
    }

    "active jobs keep equipped roles and return to the same personal grid" {
        MockBukkitTestRuntime.open().use { paper ->
            val screens = mutableListOf<PaperDialogScreen>()
            menuHarness(paper, JobsMenuPresentation.DIALOG) { _, screen -> screens += screen }.use { h ->
                val jobs = guildJobs(h)
                val active = listOf(jobs[3], jobs[4], jobs[8])
                every { h.ecoJobs.jobs() } returns jobs
                every { h.ecoJobs.activeJobs(h.player) } returns active
                every { h.ecoJobs.totalLevel(h.player) } returns 36
                active.forEach { job ->
                    every { h.ecoJobs.active(h.player, job) } returns true
                    every { h.ecoJobs.level(h.player, job) } returns 12
                }
                fun click(id: String) {
                    val screen = screens.last()
                    (screen.buttons + listOfNotNull(screen.exitButton)).single { it.id.value == id }
                        .onClick.handle(mockk(relaxed = true))
                    paper.performTicks(1)
                }
                h.menu.openRoot(h.player)
                val root = screens.last()
                root.assertMainGrid()
                caption(root.buttons[11].label) shouldBe "✔ Исследователь"
                caption(root.buttons[4].label) shouldBe "✔ Шахтер"
                buttonIcon(root.buttons[4].label) shouldBe Character.toString(0x10A017)
                click("active")
                val grid = screens.last()
                grid.assertMainGrid()
                grid.buttons.size shouldBe 4
                grid.buttons.take(3).all { caption(it.label).contains("Ур. 12") } shouldBe true
                caption(grid.buttons.first().label).contains("Исследователь") shouldBe true
                plain(grid.buttons.first().tooltip).contains("Исследователь") shouldBe true
                click("content_2")
                plain(screens.last().externalTitle) shouldBe "Шахтер"
                click("back")
                screens.last().id shouldBe "ecojobs.catalog"
                click("back")
                screens.last().id shouldBe "ecojobs.main"
            }
        }
    }

    "levels show the actual transition and both miner rates and stop at the level cap" {
        MockBukkitTestRuntime.open().use { paper ->
            val screens = mutableListOf<PaperDialogScreen>()
            val reports = mockk<EarningsService> {
                every { report(any(), any()) } returns CompletableFuture.completedFuture(
                    EarningsReport(emptyList(), ZoneId.of("Europe/Moscow")),
                )
            }
            menuHarness(paper, JobsMenuPresentation.DIALOG, reports, useClientLocale = true,
                languageFolder = operatorLocales("classic_survival")) { _, screen -> screens += screen }.use { h ->
                val job = mockJob(h, displayName = "Шахтер")
                every { job.maxLevel } returns 50
                every { job.getExpForLevel(any()) } answers { 100.0 * Math.pow(1.2, firstArg<Int>() - 1.0) }
                every { h.ecoJobs.description(job) } returns h.ecoJobs.legacy("&7Копайте киркой. За руду — двойная плата.")
                every { h.ecoJobs.xp(h.player, job) } returns 42.5
                every { h.ecoJobs.requiredXp(h.player, job) } returns "120"
                every { h.ecoJobs.progress(h.player, job) } returns (42.5 / 120.0)
                every { h.ecoJobs.active(h.player, job) } returns true
                every { h.ecoJobs.jobs() } returns listOf(job)
                every { h.ecoJobs.activeJobs(h.player) } returns listOf(job)
                every { h.ecoJobs.rewards(h.player, job, 1) } returns listOf(
                    h.ecoJobs.legacy("&8• &a2,50&f💰 &7за &e10 &7природных блоков."),
                    h.ecoJobs.legacy("&8• &a+0,25&f💰 &7за каждый блок руды."),
                )
                fun click(id: String) {
                    val screen = screens.last()
                    (screen.buttons + listOfNotNull(screen.exitButton)).single { it.id.value == id }
                        .onClick.handle(mockk(relaxed = true))
                    paper.performTicks(2)
                }
                h.menu.openRoot(h.player)
                click("job_0")
                val overview = plain(screens.last().body.single().text)
                overview.contains("Копайте киркой. За руду — двойная плата.") shouldBe true
                overview.contains("2,50💰 за 10 природных блоков.") shouldBe true
                overview.contains("+0,25💰 за каждый блок руды.") shouldBe true
                click("scale")
                val first = screens.last()
                first.assertMainGrid()
                plain(first.body.single().text).contains("42,5 / 120 опыта") shouldBe true
                plain(first.body.single().text).contains("осталось 77,5 опыта") shouldBe true
                caption(first.buttons[0].label).contains("Сейчас") shouldBe true
                caption(first.buttons[1].label).contains("120 XP") shouldBe true
                click("info_content_0")
                val detail = plain(screens.last().body.single().text)
                detail.contains("2,50💰 за 10 природных блоков.") shouldBe true
                detail.contains("+0,25💰 за каждый блок руды.") shouldBe true
                click("detail_back")
                click("next")
                click("info_content_0")
                click("detail_back")
                caption(screens.last().buttons.first().label).contains("Ур. 9") shouldBe true
                click("back")
                every { h.ecoJobs.level(h.player, job) } returns 50
                every { h.ecoJobs.rewards(h.player, job, 50) } returns emptyList()
                h.menu.open(h.player, JobsView.JobCard("miner", JobsView.Main))
                plain(screens.last().body.single().text).contains("Максимальный уровень") shouldBe true
                click("scale")
                screens.last().assertMainGrid()
                plain(screens.last().body.single().text).contains("Максимальный уровень 50") shouldBe true
                caption(screens.last().buttons[1].label).contains("Сейчас") shouldBe true
                screens.last().buttons.none { it.id.value == "next" } shouldBe true
                click("info_content_1")
                plain(screens.last().body.single().text).contains("Без отдельной награды") shouldBe true
                verify(exactly = 0) { job.getExpForLevel(51) }
                verify(exactly = 0) { h.ecoJobs.join(any(), any()) }
            }
        }
    }

    "a full day pages by local hour and keeps the total and English number format" {
        MockBukkitTestRuntime.open().use { paper ->
            val screens = mutableListOf<PaperDialogScreen>()
            val zone = ZoneId.of("Europe/Moscow")
            val date = java.time.LocalDate.now(zone).minusDays(1)
            val reports = mockk<EarningsService>()
            menuHarness(paper, JobsMenuPresentation.DIALOG, reports, useClientLocale = true) { _, screen ->
                screens += screen
            }.use { h ->
                mockJob(h)
                h.player.setLocale(Locale.US)
                val entries = (0..23).map { hour -> HourlyEarnings(
                    h.player.uniqueId, "miner", date.atTime(hour, 0).atZone(zone).toEpochSecond() / 3600,
                    EarningsTotals(BigDecimal("1234.5"), BigDecimal("20")),
                ) }
                every { reports.report(any(), "miner") } returns CompletableFuture.completedFuture(EarningsReport(entries, zone))
                fun click(id: String) {
                    val screen = screens.last()
                    (screen.buttons + listOfNotNull(screen.exitButton)).single { it.id.value == id }
                        .onClick.handle(mockk(relaxed = true))
                    paper.performTicks(2)
                }
                h.openDialog(JobsView.Earnings("miner", 1, JobsView.Main))
                paper.performTicks(1)
                caption(screens.last().buttons.single().label).contains("29,628💰") shouldBe true
                click("content_0")
                screens.last().assertMainGrid()
                repeat(3) { page ->
                    val body = plain(screens.last().body.single().text)
                    body.contains("29,628💰") shouldBe true
                    body.contains("1,234.5💰") shouldBe true
                    body.contains("%02d:00".format(page * 10)) shouldBe true
                    if (page < 2) click("next")
                }
                plain(screens.last().body.single().text).contains("23:00–00:00") shouldBe true
                click("previous")
                click("back")
                screens.last().id shouldBe "ecojobs.earnings"
                every { reports.report(any(), "miner") } returns CompletableFuture.completedFuture(EarningsReport(emptyList(), zone))
                click("content_0")
                plain(screens.last().body.single().text).contains("No earnings on this day") shouldBe true
            }
        }
    }

    "history pages show only earning days and bind the selected date through the native footer" {
        MockBukkitTestRuntime.open().use { paper ->
            val screens = mutableListOf<PaperDialogScreen>()
            val zone = ZoneId.of("Europe/Moscow")
            val today = java.time.LocalDate.now(zone)
            val reports = mockk<EarningsService>()
            menuHarness(paper, JobsMenuPresentation.DIALOG, reports, useClientLocale = true) { _, screen ->
                screens += screen
            }.use { h ->
                mockJob(h)
                fun day(offset: Int, coins: String, xp: String) = HourlyEarnings(
                    h.player.uniqueId, "miner", today.minusDays(offset.toLong()).atTime(12, 0).atZone(zone).toEpochSecond() / 3600,
                    EarningsTotals(BigDecimal(coins), BigDecimal(xp)),
                )
                val entries = listOf(
                    day(0, "1234.5", "250"), day(1, "35", "423.5"), day(3, "0", "44.5"),
                    day(6, "87.5", "0"), day(13, "20", "12"), day(17, "133", "18"),
                    day(18, "236.55", "532"), day(24, "701", "168"), day(29, "79.25", "11"),
                    day(30, "999999", "0"),
                )
                every { reports.report(any(), "miner") } returns CompletableFuture.completedFuture(EarningsReport(entries, zone))
                fun click(id: String) {
                    val screen = screens.last()
                    (screen.buttons + listOfNotNull(screen.exitButton)).single { it.id.value == id }
                        .onClick.handle(mockk(relaxed = true))
                    paper.performTicks(2)
                }
                h.openDialog(JobsView.JobCard("miner", JobsView.Main))
                paper.performTicks(1)
                click("earnings")
                val first = screens.last()
                first.buttons.map { it.id.value } shouldBe listOf("content_0", "content_1", "content_2", "content_3", "next")
                caption(first.buttons[0].label).contains("1 234,5💰") shouldBe true
                caption(first.buttons[2].label).contains("44,5 опыта") shouldBe true
                caption(first.buttons[3].label).contains("87,5💰") shouldBe true
                first.buttons.forEach { buttonIcon(it.label).codePoints().count() shouldBe 1L }
                click("next")
                click("next")
                screens.last().buttons.map { it.id.value } shouldBe listOf("content_0", "previous")
                click("content_0")
                val lastDate = today.minusDays(29).format(java.time.format.DateTimeFormatter.ofPattern("dd.MM.yyyy"))
                plain(screens.last().externalTitle).contains(lastDate) shouldBe true
                click("back")
                caption(screens.last().buttons.first().label).contains(lastDate) shouldBe true
                click("back")
                screens.last().id shouldBe "ecojobs.job"
                every { reports.report(any(), "miner") } returns CompletableFuture.completedFuture(EarningsReport(emptyList(), zone))
                click("earnings")
                screens.last().buttons.isEmpty() shouldBe true
                plain(screens.last().body.single().text).contains("начислений нет") shouldBe true
            }
        }
    }

    "earnings dialogs load days and hours but never revive closed or superseded visits" {
        MockBukkitTestRuntime.open().use { paper ->
            val screens = mutableListOf<PaperDialogScreen>()
            val requests = mutableListOf<CompletableFuture<EarningsReport>>()
            val service = mockk<EarningsService> {
                every { report(any(), any()) } answers {
                    CompletableFuture<EarningsReport>().also { requests += it }
                }
            }
            menuHarness(paper, JobsMenuPresentation.DIALOG, service) { _, screen -> screens += screen }.use { h ->
                mockJob(h)
                val view = JobsView.Earnings("miner", 1, JobsView.Main)
                val report = EarningsReport(listOf(HourlyEarnings(h.player.uniqueId, "miner",
                    Instant.now().epochSecond / 3600, EarningsTotals(BigDecimal("1234.5"), BigDecimal("250")))),
                    ZoneId.of("Europe/Moscow"))
                fun click(id: String) {
                    (screens.last().buttons + listOfNotNull(screens.last().exitButton)).single { it.id.value == id }.onClick.handle(mockk(relaxed = true))
                    paper.performTicks(1)
                }
                h.openDialog(view)
                screens.last().id shouldBe "ecojobs.earnings"
                paper.callEvent(org.bukkit.event.player.PlayerQuitEvent(h.player, Component.empty()))
                val closedCount = screens.size
                requests.last().complete(report)
                paper.performTicks(1)
                screens.size shouldBe closedCount
                h.openDialog(view)
                val old = requests.last()
                h.menu.open(h.player, view)
                val current = requests.last()
                val reopenCount = screens.size
                old.complete(report)
                paper.performTicks(1)
                screens.size shouldBe reopenCount
                current.complete(report)
                paper.performTicks(1)
                screens.last().buttons.any { it.id.value == "content_0" } shouldBe true
                screens.last().body.joinToString { plain(it.text) }.contains("1 234,5") shouldBe true
                click("content_0")
                screens.last().id shouldBe "ecojobs.earnings-hours"
                requests.last().complete(report)
                paper.performTicks(1)
                screens.last().buttons.isEmpty() shouldBe true
                val hourly = plain(screens.last().body.single().text)
                hourly.contains("1 234,5💰") shouldBe true
                hourly.contains("250 опыта") shouldBe true
                hourly.contains("МСК") shouldBe true
                click("back")
                requests.last().completeExceptionally(IllegalStateException("unavailable"))
                paper.performTicks(1)
                screens.last().body.joinToString { plain(it.text) }.contains("недоступ") shouldBe true
                val directEntryCount = screens.size
                click("back")
                // A direct entry has no visited Main ancestor; its final Back ends the flow.
                screens.size shouldBe directEntryCount
                verify(exactly = 1) { h.player.closeDialog() }
            }
        }
    }

    "failed dialog actions rearm navigation and revoked admin access cannot open presets" {
        MockBukkitTestRuntime.open().use { paper ->
            val screens = mutableListOf<PaperDialogScreen>()
            menuHarness(paper, JobsMenuPresentation.DIALOG) { _, screen -> screens += screen }.use { h ->
                val job = mockJob(h)
                every { h.ecoJobs.jobs() } returns listOf(job)
                every { h.ecoJobs.canJoin(h.player, job) } returns true
                every { h.ecoJobs.join(h.player, job) } returns false
                fun click(id: String) {
                    (screens.last().buttons + listOfNotNull(screens.last().exitButton)).single { it.id.value == id }.onClick.handle(mockk(relaxed = true))
                    paper.performTicks(1)
                }
                h.menu.openRoot(h.player)
                click("job_0")
                val before = screens.last()
                before.buttons.single { it.id.value == "action" }.onClick.handle(mockk(relaxed = true))
                paper.performTicks(1)
                (screens.last() === before) shouldBe false
                click("back")
                screens.last().id shouldBe "ecojobs.main"
                h.player.isOp = true
                h.menu.openRoot(h.player)
                click("admin")
                val admin = screens.last()
                h.player.isOp = false
                admin.buttons.single { it.id.value == "presets" }.onClick.handle(mockk(relaxed = true))
                paper.performTicks(1)
                screens.last().id shouldBe "ecojobs.main"
            }
        }
    }
    "admin forms share command validation, require confirmation and consume mutations once" {
        MockBukkitTestRuntime.open().use { paper ->
            val screens = mutableListOf<PaperDialogScreen>()
            menuHarness(paper, JobsMenuPresentation.DIALOG, escapeBack = { true }) { _, screen -> screens += screen }.use { h ->
                listOf("boost", "booster", "reload", "diagnose").forEach { h.player.addAttachment(h.plugin, "arcecojobs.admin.$it", true) }
                val settings = AddonSettings.load(h.dataFolder.resolve("config.yml").toFile())
                val locale = JobsLocale(h.dataFolder.toFile()) { settings }
                var reloads = 0
                val command = JobsCommand({ settings }, locale, h.ecoJobs, h.boosts, { h.boosters }, h.vouchers, h.menu, { reloads++; java.util.concurrent.CompletableFuture.completedFuture(Result.success(Unit)) })
                h.menu.installAdminActions(command::executeAdmin)
                fun click(id: String, values: Map<String, String> = emptyMap()) {
                    val screen = screens.last()
                    val context = mockk<PaperDialogClickContext> {
                        every { text(any()) } answers { values[firstArg<String>()] }
                    }
                    (screen.buttons + listOfNotNull(screen.exitButton)).single { it.id.value == id }.onClick.handle(context)
                    paper.performTicks(1)
                }
                h.menu.openRoot(h.player, JobsMenuPresentation.DIALOG)
                click("admin")
                screens.last().id shouldBe "ecojobs.admin.root"
                command.onCommand(h.player, mockk(), "ajobs", arrayOf("AdMin")) shouldBe true
                screens.last().id shouldBe "ecojobs.admin.root"
                val overview = screens.last().body.joinToString { plain(it.text) }
                overview.contains("Наборов усилителей 0") shouldBe true
                overview.contains("Магазин закрыт") shouldBe true
                command.onCommand(h.player, mockk(), "arcjobs", arrayOf("help")) shouldBe true
                screens.last().buttons.map { it.id.value }.containsAll(listOf("presets", "give", "hand", "list", "grant", "revoke", "diagnose", "reload")) shouldBe true
                screens.last().exitButton shouldNotBe null
                click("grant")
                screens.last().inputs.size shouldBe 5
                val values = mapOf("player" to h.player.name, "duration" to "2h", "multiplier" to "1.5", "type" to "ALL", "jobs" to "all")
                click("review", values)
                screens.last().id shouldBe "ecojobs.admin.result.grant"
                screens.last().buttons.single().id.value shouldBe "confirm"
                verify(exactly = 0) { h.boosts.grantDetailed(any(), any(), any(), any(), any(), any()) }
                click("back")
                screens.last().inputs.associate { it.id.value to it.initial } shouldBe values
                click("review", values + ("duration" to "invalid"))
                click("confirm")
                screens.last().id shouldBe "ecojobs.admin.result.grant"
                screens.last().body.joinToString { plain(it.text) }.contains("Некорректный срок") shouldBe true
                verify(exactly = 0) { h.boosts.grantDetailed(any(), any(), any(), any(), any(), any()) }
                click("back")
                screens.last().id shouldBe "ecojobs.admin.grant"
                every { h.boosts.grantDetailed(any(), any(), any(), any(), any(), any()) } answers {
                    lastArg<(ru.ruscrafting.ecojobs.boost.GrantOutcome) -> Unit>().invoke(
                        ru.ruscrafting.ecojobs.boost.GrantOutcome(ru.ruscrafting.ecojobs.boost.GrantResult.GRANTED, java.time.Duration.ofHours(2)))
                }
                val playerId = h.player.uniqueId
                repeat(3) { cycle ->
                    click("review", values)
                    val confirm = screens.last().buttons.single { it.id.value == "confirm" }
                    confirm.onClick.handle(mockk(relaxed = true))
                    confirm.onClick.handle(mockk(relaxed = true))
                    verify(exactly = cycle + 1) { h.boosts.grantDetailed(playerId, BoostType.ALL, 150, java.time.Duration.ofHours(2), setOf("all"), any()) }
                    screens.last().body.joinToString { plain(it.text) }.contains("выдано усиление") shouldBe true
                    click("back")
                    screens.last().id shouldBe "ecojobs.admin.grant"
                    screens.last().inputs.associate { it.id.value to it.initial } shouldBe values
                }
                click("back")
                screens.last().id shouldBe "ecojobs.admin.root"
                h.menu.openAdminCommand(h.player, listOf("reload"))
                reloads shouldBe 0
                click("confirm")
                reloads shouldBe 1
                screens.last().id shouldBe "ecojobs.admin.result.reload"
                h.menu.openAdminCommand(h.player, listOf("admin"))
                click("give")
                click("continue", mapOf("player" to h.player.name, "preset" to "workday", "amount" to "2"))
                screens.last().id shouldBe "ecojobs.admin.give_options"
                click("continue", mapOf("duration" to "1h", "multiplier" to "2", "type" to "XP", "jobs" to "all"))
                screens.last().id shouldBe "ecojobs.admin.result.give_options"
                screens.last().buttons.single().id.value shouldBe "confirm"
                click("back")
                screens.last().inputs.single { it.id.value == "duration" }.initial shouldBe "1h"
                val registry = BoosterRegistry.load(Path.of(System.getProperty("arcecojobs.projectDir"), "src/main/resources/boosters.yml").toFile(), settings, setOf("miner"))
                val preset = registry.values().first()
                every { h.boosters.get(preset.id) } returns preset
                every { h.boosters.values() } returns listOf(preset)
                every { h.vouchers.create(preset, h.player, any()) } returns ItemStack(Material.PAPER)
                h.menu.openAdminCommand(h.player, listOf("booster", "give", h.player.name, preset.id, "2", "--invalid", "1h"))
                screens.last().body.joinToString { plain(it.text) }.contains("Неизвестная команда") shouldBe true
                verify(exactly = 0) { h.vouchers.create(any(), any(), any()) }
                h.menu.openAdminCommand(h.player, listOf("booster", "give", h.player.name, preset.id, "2", "--duration", "1h", "--type", "XP"))
                click("continue", mapOf("player" to h.player.name, "preset" to preset.id, "amount" to "2"))
                screens.last().inputs.single { it.id.value == "duration" }.initial shouldBe "1h"
                click("continue", mapOf("duration" to "1h", "type" to "XP"))
                val voucherConfirm = screens.last().buttons.single { it.id.value == "confirm" }
                voucherConfirm.onClick.handle(mockk(relaxed = true))
                voucherConfirm.onClick.handle(mockk(relaxed = true))
                h.player.inventory.contents.filterNotNull().filter { it.type == Material.PAPER }.sumOf { it.amount } shouldBe 2
                verify(exactly = 2) { h.vouchers.create(preset, any(), ru.ruscrafting.ecojobs.boost.VoucherOverrides(java.time.Duration.ofHours(1), null, BoostType.XP, null)) }
                h.menu.openAdminCommand(h.player, listOf("booster", "inspect", preset.id))
                screens.last().id shouldBe "ecojobs.admin.result.presets"
                h.menu.openAdminCommand(h.player, listOf("boost", "revoke", h.player.name, "all"))
                click("review", mapOf("player" to h.player.name, "instance" to "all"))
                h.player.addAttachment(h.plugin, "arcecojobs.admin.boost", false)
                click("revoke_confirm")
                screens.last().id shouldBe "ecojobs.admin.denied"
                verify(exactly = 0) { h.boosts.revoke(any(), any(), any()) }
                screens.forEach { screen -> screen.buttons.map { it.width }.distinct().size.coerceAtLeast(1) shouldBe 1 }
                verify(exactly = 0) { h.player.sendMessage(any<Component>()) }
                verify(exactly = 0) { h.player.closeInventory() }
            }
        }
    }

    "native lifecycle refreshes parents and dismiss invalidates pending earnings" {
        MockBukkitTestRuntime.open().use { paper ->
            val screens = mutableListOf<PaperDialogScreen>()
            val reopeners = mutableMapOf<String, (() -> Unit)?>()
            val dismissals = mutableMapOf<String, () -> Unit>()
            val policies = mutableListOf<Boolean>()
            val pending = CompletableFuture<EarningsReport>()
            val earnings = mockk<EarningsService> { every { report(any(), any()) } returns pending }
            var close = false
            menuHarness(paper, JobsMenuPresentation.DIALOG, earnings, escapeBack = { !close },
                lifecycle = { screen, reopen, dismiss, policy ->
                    reopeners[screen.id] = reopen; dismissals[screen.id] = dismiss; policies += policy
                }) { _, screen -> screens += screen }.use { h ->
                h.menu.openRoot(h.player)
                val restoreRoot = requireNotNull(reopeners["ecojobs.main"])
                screens.last().buttons.single { it.id.value == "catalog" }.onClick.handle(mockk(relaxed = true))
                // Navigation remains inside Core's callback: no scheduler tick is needed.
                screens.last().id shouldBe "ecojobs.catalog"
                dismissals.getValue("ecojobs.catalog")()
                every { h.ecoJobs.totalLevel(h.player) } returns 47
                restoreRoot()
                screens.last().id shouldBe "ecojobs.main"
                screens.last().body.joinToString { plain(it.text) }.contains("47") shouldBe true
                mockJob(h)
                h.menu.open(h.player, JobsView.Earnings("miner", 1, JobsView.Main))
                dismissals.getValue("ecojobs.earnings")()
                val count = screens.size
                pending.complete(EarningsReport(emptyList(), ZoneId.of("Europe/Moscow")))
                paper.performTicks(1)
                screens.size shouldBe count
                policies.all { !it } shouldBe true
                close = true
                h.menu.openRoot(h.player)
                policies.last() shouldBe true
                screens.last().buttons.single { it.id.value == "catalog" }.onClick.handle(mockk(relaxed = true))
                policies.last() shouldBe false
            }
        }
    }

    "admin async results cannot reopen after Escape or a player menu command" {
        MockBukkitTestRuntime.open().use { paper ->
            val screens = mutableListOf<PaperDialogScreen>()
            menuHarness(paper, JobsMenuPresentation.DIALOG, escapeBack = { false }) { _, screen -> screens += screen }.use { h ->
                h.player.addAttachment(h.plugin, "arcecojobs.admin.boost", true)
                val settings = AddonSettings.load(h.dataFolder.resolve("config.yml").toFile())
                val locale = JobsLocale(h.dataFolder.toFile()) { settings }
                val command = JobsCommand({ settings }, locale, h.ecoJobs, h.boosts, { h.boosters }, h.vouchers, h.menu, { java.util.concurrent.CompletableFuture.completedFuture(Result.success(Unit)) })
                val replies = mutableListOf<(List<ru.ruscrafting.ecojobs.domain.BoostInstance>?, Throwable?) -> Unit>()
                every { h.boosts.loadActive(any(), any()) } answers { replies += lastArg<(List<ru.ruscrafting.ecojobs.domain.BoostInstance>?, Throwable?) -> Unit>() }
                h.menu.installAdminActions(command::executeAdmin)
                fun list() {
                    h.menu.openAdminCommand(h.player, listOf("boost", "list"))
                    val context = mockk<PaperDialogClickContext> { every { text(any()) } returns h.player.name }
                    screens.last().buttons.single { it.id.value == "show" }.onClick.handle(context)
                    screens.last().id shouldBe "ecojobs.admin.result.list"
                }
                list()
                screens.last().exitButton!!.id.value shouldBe "back"
                screens.last().exitButton!!.closeDialogBeforeAction shouldBe false
                screens.last().exitButton!!.onClick.handle(mockk(relaxed = true))
                val closed = screens.size
                replies.last()(emptyList(), null)
                screens.size shouldBe closed
                list()
                h.menu.openRoot(h.player, JobsMenuPresentation.DIALOG)
                val replaced = screens.size
                replies.last()(emptyList(), null)
                screens.size shouldBe replaced
                screens.last().id shouldBe "ecojobs.main"
                h.player.addAttachment(h.plugin, "arcecojobs.admin.boost", false)
                h.menu.openAdminCommand(h.player, listOf("admin"))
                screens.last().id shouldBe "ecojobs.admin.denied"
            }
        }
    }

})

private val professions = listOf(
    "beekeeper" to "Пчеловод", "builder" to "Строитель", "enchanter" to "Зачарователь",
    "explorer" to "Исследователь", "farmer" to "Фермер", "fisherman" to "Рыбак", "lumberjack" to "Лесоруб",
    "machinist" to "Заводчанин", "miner" to "Шахтер", "slayer" to "Охотник", "smelter" to "Переплавщик", "toolsmith" to "Кузнец",
)

private fun operatorLocales(node: String) = System.getProperty("ruscrafting.opsRoot")
    ?.let(Path::of)?.resolve("$node/plugins/ArcEcoJobs/lang")

private fun guildJobs(h: JobsMenuHarness) = professions.map { (id, name) ->
    mockJob(h, id, name).also { job ->
        every { job.maxLevel } returns 50
        val description = when (id) {
            "explorer" -> "Открывайте новые чанки раньше других."
            "fisherman" -> "Ловите рыбу удочкой. В мини-игре вытащите рыбу и оставьте для неё место в сумке."
            "machinist" -> "Делайте детали вручную на станках и верстаке Pylon на Выживании."
            else -> null
        }
        if (description != null) every { h.ecoJobs.description(job) } returns Component.text(description)
    }
}

private fun mockJob(h: JobsMenuHarness, jobId: String = "miner", displayName: String = "Шахтёр"): Job {
    val job = mockk<Job> {
        every { id } returns jobId
        every { maxLevel } returns 100
        every { joinPrice } returns ConfiguredPrice.FREE
        every { leavePrice } returns ConfiguredPrice.FREE
        every { resetsOnQuit } returns false
        every { getIcon(h.player) } returns ItemStack(Material.IRON_PICKAXE)
        every { getExpForLevel(any()) } returns 100.0
    }
    every { h.ecoJobs.job(jobId) } returns job
    every { h.ecoJobs.name(job) } returns Component.text(displayName)
    every { h.ecoJobs.description(job) } returns Component.text("Добывает руду")
    every { h.ecoJobs.active(h.player, job) } returns false
    every { h.ecoJobs.has(h.player, job) } returns true
    every { h.ecoJobs.canJoin(h.player, job) } returns false
    every { h.ecoJobs.level(h.player, job) } returns 1
    every { h.ecoJobs.xp(h.player, job) } returns 0.0
    every { h.ecoJobs.requiredXp(h.player, job) } returns "100"
    every { h.ecoJobs.progress(h.player, job) } returns 0.0
    every { h.ecoJobs.rank(h.player, job) } returns null
    every { h.ecoJobs.rewards(h.player, job, any()) } returns listOf(Component.text("Награда за уровень"))
    return job
}

private fun coinPrice(value: () -> Double, affordable: () -> Boolean = { true }): ConfiguredPrice =
    ConfiguredPrice(mockk<PriceEconomy> {
        every { getValue(any(), 1.0) } answers { value() }
        every { canAfford(any(), 1.0) } answers { affordable() }
        every { identifier } returns "eco:economy"
    }, "")

private fun Component.heads(): List<PlayerHeadObjectContents> =
    listOfNotNull((this as? ObjectComponent)?.contents() as? PlayerHeadObjectContents) + children().flatMap { it.heads() }

private fun Component.textDescendants(): List<net.kyori.adventure.text.TextComponent> =
    listOfNotNull(this as? net.kyori.adventure.text.TextComponent) + children().flatMap { it.textDescendants() }

private fun caption(component: Component) = component.textDescendants()
    .filter { it.font() == null || it.font() == Key.key("minecraft:default") }.joinToString("") { it.content() }

private fun buttonIcon(component: Component) = component.textDescendants()
    .filter { it.font() == Key.key("arc:dialog_button_icons") }.joinToString("") { it.content() }

private fun PaperDialogScreen.assertMainGrid() {
    (buttons.size % columns) shouldBe 0
    buttons.chunked(columns).forEach { row ->
        (row.sumOf { it.width } + 2 * (columns - 1) + 20 <= 320) shouldBe true
    }
    (buttons + requireNotNull(exitButton)).forEach {
        if (it.id.value.startsWith("fill_")) {
            val index = buttons.indexOf(it)
            val art = when {
                columns == 2 -> 0xF9091
                index % 3 == 1 -> null
                buttons[index - 1].id.value.startsWith("fill_") -> 0xF9090
                else -> 0xF9092
            }
            if (art == null) it.label shouldBe Component.empty()
            else plain(it.label).contains(Character.toString(art)) shouldBe true
            it.tooltip shouldBe Component.empty()
        } else {
            val icons = buttonIcon(it.label).codePoints().count()
            val title = caption(it.label)
            if (icons == 0L && it.id.value.startsWith("job_")) {
                (title.startsWith("✔ ") || title.startsWith("× ")) shouldBe true
            } else icons shouldBe 1L
            title.isNotBlank() shouldBe true
        }
    }
}

private class JobsMenuHarness(
    val plugin: JavaPlugin,
    val player: PlayerMock,
    val menu: JobsMenu,
    val locale: JobsLocale,
    val ecoJobs: EcoJobsBridge,
    val layouts: JobsMenuLayouts,
    val boosts: BoostService,
    val boosters: BoosterRegistry,
    val vouchers: VoucherService,
    val dataFolder: Path,
    val bridgeTasks: ru.arc.core.LifecycleTaskScope,
    val bridgeNative: ru.arc.core.BudgetedTaskQueue,
    val bridgeWorker: ru.arc.core.BoundedAsyncExecutor,
    private val dialogDisplay: JobsDialogDisplay?,
) : AutoCloseable {
    fun beginDialog() = checkNotNull(dialogDisplay).beginFlow(player)

    fun openParent() {
        beginDialog()
        checkNotNull(dialogDisplay).show(player, PaperDialogScreen(Component.text("Parent"), id = "test.parent",
            buttons = listOf(PaperDialogButton(PaperDialogActionId.of("jobs"), Component.text("Jobs")) {
                menu.openRoot(player)
            })))
    }

    fun openDialog(view: JobsView) {
        beginDialog()
        menu.open(player, view)
    }

    override fun close() {
        menu.close()
        ecoJobs.shutdown()
        bridgeNative.close()
        bridgeTasks.close()
        bridgeWorker.closeAsync().get(5, java.util.concurrent.TimeUnit.SECONDS)
        dataFolder.toFile().deleteRecursively()
    }
}

private fun menuHarness(
    paper: MockBukkitTestRuntime,
    presentation: JobsMenuPresentation = JobsMenuPresentation.INVENTORY,
    earnings: EarningsService? = null,
    escapeBack: () -> Boolean = { true },
    useClientLocale: Boolean = false,
    shopEnabled: Boolean = false,
    shop: BoosterShopService? = null,
    languageFolder: Path? = null,
    lifecycle: ((PaperDialogScreen, (() -> Unit)?, () -> Unit, Boolean) -> Unit)? = null,
    display: ((PlayerMock, PaperDialogScreen) -> Unit)? = null,
): JobsMenuHarness {
    val plugin = paper.createSimplePlugin("ArcEcoJobsMenuTest")
    val player = spyk(paper.addPlayer("MenuQA"))
    every { player.closeDialog() } just Runs
    player.addAttachment(plugin, "arcecojobs.use", true)
    player.setLocale(Locale.forLanguageTag("ru-RU"))
    val project = Path.of(System.getProperty("arcecojobs.projectDir"))
    val dataFolder = Files.createTempDirectory("arcecojobs-menu-")
    val langFolder = Files.createDirectories(dataFolder.resolve("lang"))
    listOf("ru", "en").forEach { language ->
        Files.copy(
            (languageFolder ?: project.resolve("src/main/resources/lang")).resolve("$language.yml"),
            langFolder.resolve("$language.yml"),
        )
    }
    Files.copy(project.resolve("src/main/resources/config.yml"), dataFolder.resolve("config.yml"))
    val settings = AddonSettings.load(dataFolder.resolve("config.yml").toFile()).let {
        it.copy(menuPresentation = presentation, useClientLocale = useClientLocale, earnings = it.earnings.copy(enabled = earnings != null),
            shop = it.shop.copy(enabled = shopEnabled))
    }
    val layouts = JobsMenuLayouts(dataFolder)
    val locale = JobsLocale(dataFolder.toFile()) { settings }.also(JobsLocale::validate)
    val bridgeTasks = ru.arc.core.LifecycleTaskScope(ru.arc.core.TestTaskScheduler())
    val bridgeNative = ru.arc.core.BudgetedTaskQueue(bridgeTasks)
    val bridgeWorker = ru.arc.core.BoundedAsyncExecutor("ecojobs-menu-leaderboard-test")
    val ecoJobs = spyk(EcoJobsBridge(plugin, bridgeNative, bridgeWorker,
        ru.arc.paper.player.PaperOfflinePlayerData(dataFolder.resolve("playerdata"))) { settings }) {
        every { activeJobs(player) } returns emptyList()
        every { limit(player) } returns 3
        every { totalLevel(player) } returns 0
        every { jobs() } returns emptyList()
        every { moneyIntegrationProblems(false) } returns emptyList()
    }
    val boosts = mockk<BoostService> {
        every { active(player) } returns emptyList()
        every { multiplier(player, any(), any<BoostType>()) } returns 1.0
    }
    val boosters = mockk<BoosterRegistry> {
        every { values() } returns emptyList()
        every { size } returns 0
    }
    val vouchers = mockk<VoucherService>(relaxed = true)
    val dialogDisplay = display?.let { CapturingJobsDialogDisplay(plugin, lifecycle, it) }
    val menu = JobsMenu(
        plugin = plugin,
        settings = { settings },
        locale = locale,
        ecoJobs = ecoJobs,
        boosts = boosts,
        boosters = { boosters },
        vouchers = vouchers,
        earnings = { earnings },
        reload = { java.util.concurrent.CompletableFuture.completedFuture(Result.success(Unit)) },
        layouts = layouts,
        escapeGoesBack = { escapeBack() },
        dialogDisplay = dialogDisplay,
        shop = shop,
    )
    plugin.server.pluginManager.registerEvents(
        JobsListener({ settings }, locale, menu, boosts, vouchers),
        plugin,
    )
    return JobsMenuHarness(plugin, player, menu, locale, ecoJobs, layouts, boosts, boosters, vouchers, dataFolder,
        bridgeTasks, bridgeNative, bridgeWorker, dialogDisplay)
}

/** Keep Core's real footer, history and single-use sessions while capturing native presentation. */
private class CapturingJobsDialogDisplay(
    private val plugin: JavaPlugin,
    private val lifecycle: ((PaperDialogScreen, (() -> Unit)?, () -> Unit, Boolean) -> Unit)?,
    private val display: (PlayerMock, PaperDialogScreen) -> Unit,
) : JobsDialogDisplay {
    private lateinit var runtime: PaperDialogRuntime

    init {
        val presenter: (org.bukkit.entity.Player, PaperDialogScreen, Any) -> Unit = { player, screen, registration ->
            val nonce = registration.javaClass.getMethod("getNonce").invoke(registration) as String
            fun route(button: PaperDialogButton) = button.copy(onClick = { context ->
                val connection = mockk<PlayerGameConnection> { every { this@mockk.player } returns player }
                val response = mockk<DialogResponseView> {
                    every { getText(any()) } answers { context.text(PaperDialogInputId.of(firstArg<String>())) }
                    every { getFloat(any()) } returns null
                }
                runtime.onCustomClick(mockk<PlayerCustomClickEvent> {
                    every { commonConnection } returns connection
                    every { identifier } returns Key.key("${plugin.name.lowercase(Locale.ROOT)}:dialog/$nonce/${button.id.value}")
                    every { dialogResponseView } returns response
                })
            })
            captureDialog(screen)
            display(player as PlayerMock, screen.copy(
                buttons = screen.buttons.map(::route),
                exitButton = screen.exitButton?.let(::route),
            ))
        }
        val constructor = PaperDialogRuntime::class.java.getDeclaredConstructor(
            org.bukkit.plugin.Plugin::class.java, Function3::class.java,
        ).apply { isAccessible = true }
        runtime = constructor.newInstance(plugin, presenter) as PaperDialogRuntime
    }

    override fun show(player: org.bukkit.entity.Player, screen: PaperDialogScreen) = runtime.openInFlow(player, screen)
    override fun show(player: org.bukkit.entity.Player, screen: PaperDialogScreen, reopen: (() -> Unit)?, onDismiss: () -> Unit, closeOnEscape: Boolean) {
        lifecycle?.invoke(screen, reopen, onDismiss, closeOnEscape)
        runtime.openInFlow(player, screen, reopen, onDismiss, closeOnEscape)
    }
    override fun beginFlow(player: org.bukkit.entity.Player) = runtime.beginFlow(player)
    override fun willReturnAfterShow(player: org.bukkit.entity.Player, screen: PaperDialogScreen) =
        runtime.willReturnAfterShow(player, screen, false)
    override fun close(player: org.bukkit.entity.Player) = runtime.close(player)
    override fun close() = runtime.close()
}

private fun clickTop(
    paper: MockBukkitTestRuntime,
    player: PlayerMock,
    rawSlot: Int,
    click: ClickType = ClickType.LEFT,
    action: InventoryAction = if (rawSlot < player.openInventory.topInventory.size) {
        InventoryAction.PICKUP_ALL
    } else {
        InventoryAction.MOVE_TO_OTHER_INVENTORY
    },
): InventoryClickEvent = paper.callEvent(
    InventoryClickEvent(
        player.openInventory,
        InventoryType.SlotType.CONTAINER,
        rawSlot,
        click,
        action,
    ),
)

private fun Inventory.assertNamedSurfacesAreNonItalic() {
    contents.filterNotNull().forEach { item ->
        val meta = item.itemMeta
        val name = meta.displayName()
        if (name != null && plain(name).isNotEmpty()) {
            name.decoration(TextDecoration.ITALIC) shouldBe TextDecoration.State.FALSE
            name.assertNoExplicitItalicChildren()
        }
        meta.lore().orEmpty().forEach { line ->
            line.decoration(TextDecoration.ITALIC) shouldBe TextDecoration.State.FALSE
            line.assertNoExplicitItalicChildren()
        }
    }
}

private fun Component.assertNoExplicitItalicChildren() {
    children().forEach { child ->
        child.decoration(TextDecoration.ITALIC) shouldNotBe TextDecoration.State.TRUE
        child.assertNoExplicitItalicChildren()
    }
}

private fun plain(component: Component): String = PlainTextComponentSerializer.plainText().serialize(component)

/** Export actual composed Paper screens for the canonical Minecraft surface renderer. */
private fun captureDialog(screen: PaperDialogScreen) {
    if (screen.body.isEmpty()) return
    val root = Path.of(System.getProperty("arcecojobs.projectDir"), "build/dialog-snapshots")
    Files.createDirectories(root)
    val yaml = YamlConfiguration()
    val mini = MiniMessage.miniMessage()
    yaml.set("name", mini.serialize(screen.title))
    yaml.set("external_title", mini.serialize(screen.externalTitle))
    yaml.set("columns", screen.columns)
    // MiniMessage cannot serialize Adventure objects. Only the offline export gets the pack's
    // generic player icon (9px advance minus 1px). Assertions inspect the live screen above.
    fun preview(node: Component): Component = if ((node as? ObjectComponent)?.contents() is PlayerHeadObjectContents) {
        Component.text(Character.toString(0x10A000) + Character.toString(0xFA200))
            .font(Key.key("arc:dialog_field_icons")).color(net.kyori.adventure.text.format.NamedTextColor.WHITE)
    } else node.children(node.children().map(::preview))
    screen.body.forEachIndexed { i, body ->
        yaml.set("body.row_$i.text", mini.serialize(if (screen.id == "ecojobs.leaderboard") preview(body.text) else body.text))
        yaml.set("body.row_$i.width", body.width)
    }
    screen.inputs.forEach { field ->
        yaml.set("inputs.${field.id.value}.label", mini.serialize(field.label))
        yaml.set("inputs.${field.id.value}.initial", field.initial)
        yaml.set("inputs.${field.id.value}.width", field.width)
    }
    screen.buttons.forEach { button ->
        yaml.set("buttons.${button.id.value}.text", mini.serialize(button.label))
        yaml.set("buttons.${button.id.value}.tooltip", mini.serialize(button.tooltip))
        yaml.set("buttons.${button.id.value}.width", button.width)
    }
    screen.exitButton?.let { button ->
        yaml.set("exit.text", mini.serialize(button.label))
        yaml.set("exit.tooltip", mini.serialize(button.tooltip))
        yaml.set("exit.width", button.width)
    }
    val number = Files.list(root).use { it.count() }
    yaml.save(root.resolve("$number-${screen.id}.yml").toFile())
}
