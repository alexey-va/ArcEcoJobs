package ru.ruscrafting.ecojobs.boost

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import net.kyori.adventure.text.format.TextDecoration
import net.kyori.adventure.text.minimessage.MiniMessage
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer
import org.bukkit.Material
import org.bukkit.NamespacedKey
import org.bukkit.persistence.PersistentDataType
import org.mockbukkit.mockbukkit.plugin.PluginMock
import ru.arc.paper.testing.MockBukkitTestRuntime
import ru.ruscrafting.ecojobs.config.AddonSettings
import ru.ruscrafting.ecojobs.config.BoosterItemDefinition
import ru.ruscrafting.ecojobs.config.BoosterPreset
import ru.ruscrafting.ecojobs.config.BoosterRegistry
import ru.ruscrafting.ecojobs.config.GuiItems
import ru.ruscrafting.ecojobs.config.JobsLocale
import ru.ruscrafting.ecojobs.config.ShopCurrency
import ru.ruscrafting.ecojobs.domain.BoostType
import ru.ruscrafting.ecojobs.domain.VoucherPayload
import ru.ruscrafting.ecojobs.domain.VoucherSigner
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.time.Duration
import java.util.Locale

class VoucherServiceTest : StringSpec({
    val project = java.nio.file.Path.of(System.getProperty("arcecojobs.projectDir"))
    val dataFolder = Files.createTempDirectory("arcecojobs-voucher-test-")
    lateinit var service: VoucherService
    lateinit var preset: BoosterPreset
    lateinit var paper: MockBukkitTestRuntime
    lateinit var plugin: PluginMock
    val signingKey = ByteArray(32) { it.toByte() }
    val plain = PlainTextComponentSerializer.plainText()
    val mini = MiniMessage.miniMessage()

    fun registry(): BoosterRegistry {
        val resources = project.resolve("src/main/resources")
        val settings = AddonSettings.load(resources.resolve("config.yml").toFile())
        return BoosterRegistry.load(resources.resolve("boosters.yml").toFile(), settings, setOf("miner"))
    }

    beforeTest {
        paper = MockBukkitTestRuntime.open()
        plugin = paper.createSimplePlugin("ArcEcoJobs")
        Files.createDirectories(dataFolder.resolve("lang"))
        for (language in listOf("ru", "en")) {
            Files.copy(
                project.resolve("src/main/resources/lang/$language.yml"),
                dataFolder.resolve("lang/$language.yml"),
                StandardCopyOption.REPLACE_EXISTING,
            )
        }
        val settings = AddonSettings(
            defaultLocale = "ru",
            useClientLocale = true,
            interceptEcoJobsRoot = true,
            leaderboardCache = Duration.ofSeconds(30),
            leaderboardEntriesPerPage = 10,
            boostCacheMillis = 1_000,
            minimumMultiplierBasisPoints = 101,
            maximumMultiplierBasisPoints = 1_000,
            maximumBoostDuration = Duration.ofDays(60),
            maximumStackedBoostDuration = Duration.ofDays(365),
            requireMoneyPlaceholder = true,
            guiItems = GuiItems.vanilla(),
        )
        val locale = JobsLocale(dataFolder.toFile()) { settings }.also(JobsLocale::validate)
        service = VoucherService(
            plugin = plugin,
            locale = locale,
            settings = { settings },
            validJobIds = { setOf("miner") },
            jobNames = { net.kyori.adventure.text.Component.text("Шахтёр") },
            signingKey = signingKey,
        )
        preset = BoosterPreset(
            id = "workday",
            enabled = true,
            type = BoostType.ALL,
            multiplierBasisPoints = 150,
            duration = Duration.ofHours(1),
            jobs = setOf("miner"),
            item = BoosterItemDefinition(
                material = Material.PAPER,
                customModelData = 730,
                itemModel = null,
                nameKey = "booster.workday.name",
                loreKey = "booster.common.lore",
                glint = true,
                unbreakable = false,
                flags = emptySet(),
                persistentData = mapOf("ruscrafting:source" to "arcjobs-test"),
            ),
        )
        paper.addPlayer("VoucherQA").setLocale(Locale.forLanguageTag("ru-RU"))
    }

    afterTest {
        paper.close()
    }

    afterSpec {
        dataFolder.toFile().deleteRecursively()
    }

    "both the longest combined voucher and retired single-effect vouchers keep their signed terms" {
        val player = paper.server.getPlayer("VoucherQA")!!
        val registry = registry()
        for (id in listOf("all-15-60d", "profit-shift", "focused-xp")) {
            val offer = registry.get(id)!!
            val inspected = service.inspect(service.create(offer, player)).shouldBeInstanceOf<VoucherInspection.Valid>()
            inspected.payload.presetId shouldBe id
            inspected.payload.durationSeconds shouldBe offer.duration.seconds
            inspected.payload.multiplierBasisPoints shouldBe offer.multiplierBasisPoints
            inspected.payload.type shouldBe offer.type
            inspected.payload.jobs shouldBe setOf("all")
        }
    }

    "created voucher preserves configured item metadata and signed payload" {
        val player = paper.server.getPlayer("VoucherQA")!!
        val item = service.create(preset, player)
        val valid = service.inspect(item).shouldBeInstanceOf<VoucherInspection.Valid>()

        item.type shouldBe Material.PAPER
        item.itemMeta.customModelData shouldBe 730
        item.itemMeta.maxStackSize shouldBe 1
        item.itemMeta.persistentDataContainer.get(
            NamespacedKey.fromString("ruscrafting:source")!!,
            PersistentDataType.STRING,
        ) shouldBe "arcjobs-test"
        valid.payload.type shouldBe BoostType.ALL
        valid.payload.signatureVersion shouldBe VoucherPayload.CURRENT_SIGNATURE_VERSION
        valid.payload.legacyRecipientId shouldBe null
        item.itemMeta.persistentDataContainer.has(
            NamespacedKey(plugin, "voucher_recipient"),
            PersistentDataType.STRING,
        ) shouldBe false
        valid.payload.multiplierBasisPoints shouldBe 150
        valid.payload.durationSeconds shouldBe 3_600
        valid.payload.jobs shouldBe setOf("miner")
    }

    "only the three mastery constellations promise skill XP in either language" {
        val player = paper.server.getPlayer("VoucherQA")!!
        val english = paper.addPlayer("VoucherEN").also { it.setLocale(Locale.ENGLISH) }
        val mastery = mapOf("xp-20-3d" to "3 дня", "xp-20-7d" to "7 дней", "xp-20-14d" to "14 дней")
        for (offer in registry().values()) {
            val item = service.create(offer, player)
            val lore = item.itemMeta.lore().orEmpty().map(plain::serialize)
            val enLore = service.create(offer, english).itemMeta.lore().orEmpty().map(plain::serialize)
            val expected = mastery[offer.id]
            lore.any { "навык" in it } shouldBe (expected != null)
            enLore.any { "skill" in it } shouldBe (expected != null)
            if (expected != null) {
                plain.serialize(item.itemMeta.displayName()!!) shouldBe "Созвездие мастерства · $expected"
                lore[1] shouldBe "\uE5AD ×2 опыт профессий и навыков"
                enLore[1] shouldBe "\uE5AD ×2 job and skill XP"
            } else if (offer.type == BoostType.XP) {
                lore[1] shouldBe "\uE5AD ×2 опыт профессий"
                enLore[1] shouldBe "\uE5AD ×2 job XP"
            }
            if (!offer.shopVisible) {
                lore.size shouldBe 7
                lore[2] shouldBe "\uE521 Время идёт и вне игры"
                lore[3] shouldBe "\uE502 До активации можно передать"
                lore.last() shouldBe "Складывается только время"
            }
        }
    }

    "targeted vouchers show the signed duration and profession instead of the default mastery effect" {
        val player = paper.server.getPlayer("VoucherQA")!!
        val item = service.create(registry().get("xp-20-3d")!!, player, VoucherOverrides(
            duration = Duration.ofMinutes(30),
            jobs = setOf("miner"),
        ))
        plain.serialize(item.itemMeta.displayName()!!) shouldBe "Созвездие мастерства · 30 мин"
        val lore = item.itemMeta.lore().orEmpty().map(plain::serialize)
        lore[1] shouldBe "\uE5AD ×2 опыт профессий"
        lore[2] shouldBe "Только Шахтёр"
        lore.none { "навык" in it } shouldBe true
    }

    "shop and owned vouchers keep structured lore and distinct controls with a fallback" {
        val player = paper.server.getPlayer("VoucherQA")!!
        for (currency in ShopCurrency.entries) {
            val priced = preset.copy(price = ru.ruscrafting.ecojobs.config.BoosterPrice(currency, java.math.BigDecimal("1500")))
            for (shopPreview in listOf(false, true)) {
                val item = service.create(priced, player, shopPreview = shopPreview)
                service.inspect(item).shouldBeInstanceOf<VoucherInspection.Valid>()
                val lore = item.itemMeta.lore().orEmpty()
                val lines = lore.map(plain::serialize)
                lines.first() shouldBe ""
                lines[1] shouldBe "\uE503 ×1.5 доход и опыт профессий"
                lines[2] shouldBe "Только Шахтёр"
                lines[lines.lastIndex - 2] shouldBe ""
                val control = mini.serialize(lore[lore.lastIndex - 1])
                control.contains(if (shopPreview) "arc.ui.control.lmb" else "arc.ui.control.rmb") shouldBe true
                control.contains(if (shopPreview) "\uE53B" else "\uE53C") shouldBe true
                control.contains(if (shopPreview) "ЛКМ" else "ПКМ") shouldBe true
                lines.any { it.contains("Цена:") } shouldBe shopPreview
                lines.any { it.contains("1500💰") } shouldBe (shopPreview && currency == ShopCurrency.MONEY)
                lines.any { it.contains("1500") } shouldBe (shopPreview && currency == ShopCurrency.TOKENS)
                lines.none { '<' in it } shouldBe true
                item.itemMeta.displayName()!!.decoration(TextDecoration.ITALIC) shouldBe TextDecoration.State.FALSE
                lore.forEach { it.decoration(TextDecoration.ITALIC) shouldBe TextDecoration.State.FALSE }
                val output = project.resolve("build/boost-lore-snapshots")
                Files.createDirectories(output)
                val yaml = org.bukkit.configuration.file.YamlConfiguration()
                yaml.set("name", mini.serialize(item.itemMeta.displayName()!!))
                yaml.set("lore", lore.map(mini::serialize))
                yaml.save(output.resolve("${currency.name.lowercase()}-${if (shopPreview) "shop" else "owned"}.yml").toFile())
            }
        }
    }

    "changing a signed field makes a voucher invalid" {
        val player = paper.server.getPlayer("VoucherQA")!!
        val item = service.create(preset, player)
        item.editMeta { meta ->
            meta.persistentDataContainer.set(
                NamespacedKey(plugin, "voucher_duration_seconds"),
                PersistentDataType.LONG,
                7_200,
            )
        }

        service.inspect(item).shouldBeInstanceOf<VoucherInspection.Invalid>()
    }

    "owner-bound v2 vouchers remain valid but changing their signed legacy recipient is rejected" {
        val player = paper.server.getPlayer("VoucherQA")!!
        val item = service.create(preset, player)
        val current = service.inspect(item).shouldBeInstanceOf<VoucherInspection.Valid>().payload
        val legacyRecipient = java.util.UUID.randomUUID()
        val v2 = current.copy(
            signatureVersion = VoucherPayload.OWNER_BOUND_SIGNATURE_VERSION,
            legacyRecipientId = legacyRecipient,
        )
        item.editMeta { meta ->
            val pdc = meta.persistentDataContainer
            pdc.set(NamespacedKey(plugin, "voucher_version"), PersistentDataType.STRING, v2.signatureVersion)
            pdc.set(NamespacedKey(plugin, "voucher_recipient"), PersistentDataType.STRING, legacyRecipient.toString())
            pdc.set(NamespacedKey(plugin, "voucher_signature"), PersistentDataType.BYTE_ARRAY, VoucherSigner(signingKey).sign(v2))
        }

        service.inspect(item).shouldBeInstanceOf<VoucherInspection.Valid>()
        item.editMeta { meta ->
            meta.persistentDataContainer.set(
                NamespacedKey(plugin, "voucher_recipient"),
                PersistentDataType.STRING,
                java.util.UUID.randomUUID().toString(),
            )
        }
        service.inspect(item).shouldBeInstanceOf<VoucherInspection.Invalid>()
    }

    "signed v1 bearer vouchers remain redeemable through the global ledger" {
        val player = paper.server.getPlayer("VoucherQA")!!
        val item = service.create(preset, player)
        val current = service.inspect(item).shouldBeInstanceOf<VoucherInspection.Valid>().payload
        val v1 = current.copy(signatureVersion = VoucherPayload.LEGACY_SIGNATURE_VERSION)
        item.editMeta { meta ->
            val pdc = meta.persistentDataContainer
            pdc.set(NamespacedKey(plugin, "voucher_version"), PersistentDataType.STRING, v1.signatureVersion)
            pdc.set(NamespacedKey(plugin, "voucher_signature"), PersistentDataType.BYTE_ARRAY, VoucherSigner(signingKey).sign(v1))
        }

        service.inspect(item).shouldBeInstanceOf<VoucherInspection.Valid>().payload.signatureVersion shouldBe
            VoucherPayload.LEGACY_SIGNATURE_VERSION
    }

    "each issued voucher has a unique replay identity" {
        val player = paper.server.getPlayer("VoucherQA")!!
        val first = service.inspect(service.create(preset, player)).shouldBeInstanceOf<VoucherInspection.Valid>()
        val second = service.inspect(service.create(preset, player)).shouldBeInstanceOf<VoucherInspection.Valid>()

        (first.payload.voucherId == second.payload.voucherId) shouldBe false
    }
})
