package ru.ruscrafting.ecojobs.paper

import net.kyori.adventure.text.Component
import org.bukkit.Bukkit
import org.bukkit.OfflinePlayer
import org.bukkit.command.Command
import org.bukkit.command.CommandExecutor
import org.bukkit.command.CommandSender
import org.bukkit.command.ConsoleCommandSender
import org.bukkit.command.RemoteConsoleCommandSender
import org.bukkit.command.TabCompleter
import org.bukkit.entity.Player
import ru.ruscrafting.ecojobs.boost.BoostService
import ru.ruscrafting.ecojobs.boost.GrantResult
import ru.ruscrafting.ecojobs.boost.VoucherInspection
import ru.ruscrafting.ecojobs.boost.VoucherOverrides
import ru.ruscrafting.ecojobs.boost.VoucherService
import ru.ruscrafting.ecojobs.config.AddonSettings
import ru.ruscrafting.ecojobs.config.BoosterPreset
import ru.ruscrafting.ecojobs.config.BoosterRegistry
import ru.ruscrafting.ecojobs.config.JobsMenuPresentation
import ru.ruscrafting.ecojobs.config.JobsLocale
import ru.ruscrafting.ecojobs.domain.BoostInstance
import ru.ruscrafting.ecojobs.domain.BoostType
import ru.ruscrafting.ecojobs.domain.DurationParser
import ru.ruscrafting.ecojobs.domain.Multipliers
import ru.ruscrafting.ecojobs.integration.EcoJobsBridge
import java.time.Duration
import ru.ruscrafting.ecojobs.shop.BoosterShopService

class JobsCommand(
    private val settings: () -> AddonSettings,
    private val locale: JobsLocale,
    private val ecoJobs: EcoJobsBridge,
    private val boosts: BoostService,
    private val boosters: () -> BoosterRegistry,
    private val vouchers: VoucherService,
    private val menu: JobsMenu,
    private val reload: () -> java.util.concurrent.CompletableFuture<Result<Unit>>,
    private val shop: BoosterShopService? = null,
    private val guardSummary: () -> String = { "unavailable" },
    private val debugSnapshot: () -> String? = { null },
) : CommandExecutor, TabCompleter {
    override fun onCommand(sender: CommandSender, command: Command, label: String, args: Array<out String>): Boolean {
        if (args.firstOrNull().equals("debug", true)) return debug(sender, args, locale, debugSnapshot)
        if (args.firstOrNull().equals("admin", true)) {
            when {
                !canAdmin(sender) -> sender.sendMessage(locale.render("message.no-permission", sender))
                args.size != 1 -> sender.sendMessage(locale.render("message.unknown-subcommand", sender))
                sender is Player && menu.openAdminCommand(sender, args.toList()) -> return true
                else -> {
                    sender.sendMessage(menu.adminStatus(sender))
                    ADMIN_HINTS.filter { sender.hasPermission("arcecojobs.admin.$it") }.take(3)
                        .forEach { sender.sendMessage(locale.render("command.hint-$it", sender)) }
                }
            }
            return true
        }
        // The guild's personal list is also the normal entry point for staff.
        // An explicit player argument still goes through the administrative route.
        if (sender is Player && args.size == 2 && args[0].equals("boost", true) && args[1].equals("list", true) &&
            sender.hasPermission("arcecojobs.use")) {
            menu.openBoosts(sender)
            return true
        }
        if (sender is Player && menu.openAdminCommand(sender, args.toList())) return true
        return Invocation(sender, sender::sendMessage).run(args)
    }

    /** Dialogs and chat share the same authorization, validation and operations. */
    internal fun executeAdmin(sender: Player, args: List<String>, result: (List<Component>) -> Unit) {
        val messages = mutableListOf<Component>()
        Invocation(sender, messages::add) { result(messages.toList()) }.run(args.toTypedArray())
    }

    private inner class Invocation(
        private val sender: CommandSender,
        private val emit: (Component) -> Unit,
        private val completed: () -> Unit = {},
    ) {
        private var pending = false
        private var finished = false

        fun run(args: Array<out String>): Boolean {
            val result = dispatch(args)
            if (!pending) finish()
            return result
        }

        private fun finish() {
            if (finished) return
            finished = true
            completed()
        }

        private fun dispatch(args: Array<out String>): Boolean {
            if (args.isEmpty()) return open(sender)
            return when (args[0].lowercase()) {
                "inventory" -> open(sender, JobsMenuPresentation.INVENTORY)
                "dialog" -> open(sender, JobsMenuPresentation.DIALOG)
                "shop" -> openShop(sender)
                "help" -> help(sender)
                "reload" -> reload(sender)
                "boosters" -> boosterList(sender)
                "booster" -> booster(sender, args.drop(1))
                "boost" -> boost(sender, args.drop(1))
                "diagnose" -> diagnose(sender)
                else -> message(sender, "message.unknown-subcommand")
            }
        }

        private fun openShop(sender: CommandSender): Boolean {
            if (sender !is Player) return message(sender, "message.player-only")
            if (!sender.hasPermission("arcecojobs.use")) return message(sender, "message.no-permission")
            if (shop == null || !settings().shop.enabled) return message(sender, "message.shop-disabled")
            menu.openShop(sender)
            return true
        }

        private fun open(sender: CommandSender, presentation: JobsMenuPresentation = settings().menuPresentation): Boolean {
            if (sender !is Player) return message(sender, "message.player-only")
            if (!sender.hasPermission("arcecojobs.use")) return message(sender, "message.no-permission")
            menu.openRoot(sender, presentation)
            return true
        }

        private fun help(sender: CommandSender): Boolean {
            locale.lines("command.help", sender).forEach(emit)
            if (sender.hasPermission("arcecojobs.admin")) locale.lines("command.admin-help", sender).forEach(emit)
            return true
        }

        private fun reload(sender: CommandSender): Boolean {
            if (!sender.hasPermission("arcecojobs.admin.reload")) return message(sender, "message.no-permission")
            pending = true
            reload().thenAccept { result ->
                result.fold(
                    onSuccess = { message(sender, "message.reload-ok") },
                    onFailure = { message(sender, "message.reload-failed", mapOf("reason" to text(it.message ?: "unknown"))) },
                )
                finish()
            }
            return true
        }

        private fun boosterList(sender: CommandSender): Boolean {
            if (!sender.hasPermission("arcecojobs.admin.booster")) return message(sender, "message.no-permission")
            message(sender, "message.boosters-header")
            boosters().values().forEach { preset ->
                message(sender, "message.boosters-entry", presetValues(preset, sender))
            }
            return true
        }

        private fun booster(sender: CommandSender, args: List<String>): Boolean {
            if (!sender.hasPermission("arcecojobs.admin.booster")) return message(sender, "message.no-permission")
            return when (args.firstOrNull()?.lowercase()) {
                "inspect" -> inspectBooster(sender, args.drop(1))
                "give" -> giveBooster(sender, args.drop(1))
                else -> message(sender, "message.unknown-subcommand")
            }
        }

        private fun inspectBooster(sender: CommandSender, args: List<String>): Boolean {
            val id = args.firstOrNull() ?: return message(sender, "message.unknown-subcommand")
            if (id.equals("hand", true)) {
                if (sender !is Player) return message(sender, "message.player-only")
                return when (val inspection = vouchers.inspect(sender.inventory.itemInMainHand)) {
                    is VoucherInspection.Valid -> message(sender, "message.inspect-header", mapOf(
                        "id" to text(inspection.payload.presetId),
                        "type" to locale.type(inspection.payload.type, sender, inspection.payload.isMastery),
                        "multiplier" to text(Multipliers.format(inspection.payload.multiplierBasisPoints)),
                        "duration" to text(locale.duration(Duration.ofSeconds(inspection.payload.durationSeconds), sender)),
                        "jobs" to jobsLabel(inspection.payload.jobs, sender),
                    ))
                    else -> message(sender, "message.booster-invalid")
                }
            }
            val preset = boosters().get(id) ?: return message(sender, "message.booster-unknown", mapOf("id" to text(id)))
            return message(sender, "message.inspect-header", mapOf("id" to text(preset.id)) + presetValues(preset, sender))
        }

        private fun giveBooster(sender: CommandSender, args: List<String>): Boolean {
            if (args.size < 2) return message(sender, "message.unknown-subcommand")
            val target = Bukkit.getPlayerExact(args[0]) ?: return message(sender, "message.player-not-found", mapOf("player" to text(args[0])))
            val preset = boosters().get(args[1]) ?: return message(sender, "message.booster-unknown", mapOf("id" to text(args[1])))
            if (!preset.enabled) return message(sender, "message.booster-disabled", mapOf("id" to text(preset.id)))
            var cursor = 2
            val amount = args.getOrNull(cursor)?.takeIf { !it.startsWith("--") }?.toIntOrNull()?.also { cursor++ } ?: 1
            if (amount !in 1..64) return message(sender, "message.invalid-number", mapOf("value" to text(amount)))
            val parsed = parseOverrides(sender, args.drop(cursor)) ?: return true
            if (target.inventory.storageContents.count { it == null || it.type.isAir } < amount) {
                return message(sender, "message.inventory-full")
            }
            repeat(amount) { target.inventory.addItem(vouchers.create(preset, target, parsed)) }
            message(sender, "message.booster-given", mapOf(
                "amount" to text(amount), "id" to text(preset.id), "player" to text(target.name),
            ))
            val received = locale.render("message.booster-received", target, mapOf(
                "amount" to text(amount), "item" to locale.presetName(preset, target),
            ))
            if ((sender as? Player)?.uniqueId == target.uniqueId) emit(received) else target.sendMessage(received)
            return true
        }

        private fun boost(sender: CommandSender, args: List<String>): Boolean = when (args.firstOrNull()?.lowercase()) {
            "list" -> listBoosts(sender, args.drop(1))
            "grant" -> grantBoost(sender, args.drop(1))
            "revoke" -> revokeBoost(sender, args.drop(1))
            else -> message(sender, "message.unknown-subcommand")
        }

        private fun listBoosts(sender: CommandSender, args: List<String>): Boolean {
            val target: OfflinePlayer = if (args.isEmpty()) {
                sender as? Player ?: return message(sender, "message.player-only")
            } else {
                if (!sender.hasPermission("arcecojobs.admin.boost")) return message(sender, "message.no-permission")
                offline(args[0]) ?: return message(sender, "message.player-not-found", mapOf("player" to text(args[0])))
            }
            pending = true
            boosts.loadActive(target.uniqueId) { active, failure ->
                if (failure != null || active == null) {
                    message(sender, "message.booster-save-failed")
                } else if (active.isEmpty()) {
                    message(sender, "message.boost-empty", mapOf("player" to text(target.name ?: target.uniqueId.toString().take(8))))
                } else {
                    message(sender, "message.boost-list-header", mapOf("player" to text(target.name ?: target.uniqueId.toString().take(8))))
                    active.forEach { entry -> message(sender, "message.boost-list-entry", boostValues(entry, sender)) }
                }
                finish()
            }
            return true
        }

        private fun grantBoost(sender: CommandSender, args: List<String>): Boolean {
            if (!sender.hasPermission("arcecojobs.admin.boost")) return message(sender, "message.no-permission")
            if (args.size < 3) return message(sender, "message.unknown-subcommand")
            val target = offline(args[0]) ?: return message(sender, "message.player-not-found", mapOf("player" to text(args[0])))
            val duration = validatedDuration(sender, args[1]) ?: return true
            val multiplier = validatedMultiplier(sender, args[2]) ?: return true
            val type = args.getOrNull(3)?.let(BoostType::parse) ?: BoostType.ALL
            if (args.getOrNull(3) != null && BoostType.parse(args[3]) == null) return message(sender, "message.invalid-type")
            val jobs = parseJobs(sender, args.getOrNull(4) ?: "all") ?: return true
            pending = true
            boosts.grantDetailed(target.uniqueId, type, multiplier, duration, jobs) { outcome ->
                val playerName = text(target.name ?: args[0])
                when (outcome.result) {
                    GrantResult.GRANTED -> message(sender, "message.boost-granted", mapOf(
                        "player" to playerName,
                        "multiplier" to text(Multipliers.format(multiplier)),
                        "duration" to text(locale.duration(outcome.remaining ?: duration, sender)),
                    ))
                    GrantResult.TYPE_CONFLICT, GrantResult.EFFECT_CONFLICT -> message(
                        sender,
                        "message.boost-conflict",
                        mapOf(
                            "player" to playerName,
                            "duration" to text(locale.duration(outcome.remaining ?: Duration.ZERO, sender)),
                        ),
                    )
                    GrantResult.STACK_LIMIT -> message(
                        sender,
                        "message.boost-stack-limit",
                        mapOf("player" to playerName),
                    )
                    GrantResult.ALREADY_USED, GrantResult.BUSY, GrantResult.FAILED ->
                        message(sender, "message.booster-save-failed")
                }
                finish()
            }
            return true
        }

        private fun revokeBoost(sender: CommandSender, args: List<String>): Boolean {
            if (!sender.hasPermission("arcecojobs.admin.boost")) return message(sender, "message.no-permission")
            if (args.size < 2) return message(sender, "message.unknown-subcommand")
            val target = offline(args[0]) ?: return message(sender, "message.player-not-found", mapOf("player" to text(args[0])))
            pending = true
            boosts.revoke(target.uniqueId, args[1]) { count, failure ->
                if (failure != null || count == null) message(sender, "message.booster-save-failed")
                else message(sender, "message.boost-revoked", mapOf("count" to text(count)))
                finish()
            }
            return true
        }

        private fun diagnose(sender: CommandSender): Boolean {
            if (!sender.hasPermission("arcecojobs.admin.diagnose")) return message(sender, "message.no-permission")
            message(sender, "message.diagnose-antifarm", mapOf("status" to text(guardSummary())))
            val problems = ecoJobs.moneyIntegrationProblems()
            return if (problems.isEmpty()) message(sender, "message.diagnose-ok", mapOf(
                "jobs" to text(ecoJobs.jobs().size), "money" to text("OK"),
            )) else message(sender, "message.diagnose-problems", mapOf("problems" to text(problems.joinToString(", "))))
        }

        private fun parseOverrides(sender: CommandSender, args: List<String>): VoucherOverrides? {
            var duration: Duration? = null
            var multiplier: Int? = null
            var type: BoostType? = null
            var jobs: Set<String>? = null
            var index = 0
            while (index < args.size) {
                val key = args[index]
                val value = args.getOrNull(index + 1) ?: run {
                    message(sender, "message.unknown-subcommand")
                    return null
                }
                when (key.lowercase()) {
                    "--duration" -> duration = validatedDuration(sender, value) ?: return null
                    "--multiplier" -> multiplier = validatedMultiplier(sender, value) ?: return null
                    "--type" -> type = BoostType.parse(value) ?: run {
                        message(sender, "message.invalid-type")
                        return null
                    }
                    "--jobs" -> jobs = parseJobs(sender, value) ?: return null
                    else -> {
                        message(sender, "message.unknown-subcommand")
                        return null
                    }
                }
                index += 2
            }
            return VoucherOverrides(duration, multiplier, type, jobs)
        }

        private fun validatedDuration(sender: CommandSender, raw: String): Duration? {
            val duration = DurationParser.parse(raw)
            if (duration == null || duration > settings().maximumBoostDuration) {
                message(sender, "message.invalid-duration", mapOf("value" to text(raw)))
                return null
            }
            return duration
        }

        private fun validatedMultiplier(sender: CommandSender, raw: String): Int? {
            val parsed = raw.toDoubleOrNull()?.takeIf(Double::isFinite)?.let(Multipliers::toBasisPoints)
            if (parsed == null || parsed !in settings().minimumMultiplierBasisPoints..settings().maximumMultiplierBasisPoints) {
                message(sender, "message.invalid-number", mapOf("value" to text(raw)))
                return null
            }
            return parsed
        }

        private fun parseJobs(sender: CommandSender, raw: String): Set<String>? {
            val jobs = raw.split(',').map { it.lowercase() }.toSet()
            val valid = ecoJobs.jobs().map { it.id }.toSet()
            if (jobs.isEmpty() || ("all" !in jobs && !valid.containsAll(jobs)) || ("all" in jobs && jobs.size > 1)) {
                message(sender, "message.invalid-jobs", mapOf("jobs" to text(jobs.filter { it !in valid && it != "all" }.joinToString(", "))))
                return null
            }
            return jobs
        }

        private fun presetValues(preset: BoosterPreset, sender: CommandSender): Map<String, Component> = mapOf(
            "id" to text(preset.id),
            "type" to locale.type(preset.type, sender, preset.isMastery),
            "multiplier" to text(Multipliers.format(preset.multiplierBasisPoints)),
            "duration" to text(locale.duration(preset.duration, sender)),
            "jobs" to jobsLabel(preset.jobs, sender),
        )

        private fun boostValues(boost: BoostInstance, sender: CommandSender): Map<String, Component> = mapOf(
            "instance" to text(boost.instanceId.toString().take(8)),
            "type" to locale.type(boost.type, sender, boost.isMastery),
            "multiplier" to text(Multipliers.format(boost.multiplierBasisPoints)),
            "duration" to text(locale.duration(Duration.between(java.time.Instant.now(), boost.expiresAt).coerceAtLeast(Duration.ZERO), sender)),
            "jobs" to jobsLabel(boost.jobs, sender),
        )

        private fun jobsLabel(jobs: Set<String>, sender: CommandSender): Component =
            if ("all" in jobs) locale.allJobs(sender) else ecoJobs.names(jobs)

        private fun offline(name: String): OfflinePlayer? = Bukkit.getOfflinePlayerIfCached(name)
            ?: Bukkit.getPlayerExact(name)

        private fun message(sender: CommandSender, path: String, values: Map<String, Component> = emptyMap()): Boolean {
            emit(locale.render(path, sender, values))
            return true
        }

        private fun text(value: Any?): Component = locale.text(value)
    }

    override fun onTabComplete(sender: CommandSender, command: Command, alias: String, args: Array<out String>): List<String> {
        if (args.firstOrNull().equals("debug", true)) return if (args.size == 1 && localConsole(sender)) listOf("debug") else emptyList()
        val canManageBoosters = sender.hasPermission("arcecojobs.admin.booster")
        val canManageBoosts = sender.hasPermission("arcecojobs.admin.boost")
        val options = when (args.size) {
            1 -> buildList {
                add("help")
                if (sender is Player || canManageBoosts) add("boost")
                if (sender is Player && sender.hasPermission("arcecojobs.use")) {
                    addAll(listOf("dialog", "inventory"))
                    if (shop != null && settings().shop.enabled) add("shop")
                }
                if (canAdmin(sender)) add("admin")
                if (localConsole(sender)) add("debug")
                if (sender.hasPermission("arcecojobs.admin.reload")) add("reload")
                if (canManageBoosters) addAll(listOf("boosters", "booster"))
                if (sender.hasPermission("arcecojobs.admin.diagnose")) add("diagnose")
            }
            2 -> when (args[0].lowercase()) {
                "booster" -> if (canManageBoosters) listOf("inspect", "give") else emptyList()
                "boost" -> (if (sender is Player || canManageBoosts) listOf("list") else emptyList()) +
                    if (canManageBoosts) listOf("grant", "revoke") else emptyList()
                else -> emptyList()
            }
            3 -> when (args[0].lowercase() to args[1].lowercase()) {
                "booster" to "inspect" -> if (canManageBoosters) boosters().values().map { it.id } +
                    (if (sender is Player) listOf("hand") else emptyList()) else emptyList()
                "booster" to "give" -> if (canManageBoosters) onlinePlayers() else emptyList()
                "boost" to "list" -> if (canManageBoosts) onlinePlayers() else emptyList()
                "boost" to "grant", "boost" to "revoke" -> if (canManageBoosts) onlinePlayers() else emptyList()
                else -> emptyList()
            }
            4 -> when (args[0].lowercase() to args[1].lowercase()) {
                "booster" to "give" -> if (canManageBoosters) boosters().values().filter { it.enabled }.map { it.id } else emptyList()
                "boost" to "grant" -> if (canManageBoosts) listOf("30m", "1h", "1d") else emptyList()
                "boost" to "revoke" -> if (canManageBoosts) revokeSuggestions(args[2]) else emptyList()
                else -> emptyList()
            }
            5 -> when (args[0].lowercase() to args[1].lowercase()) {
                "booster" to "give" -> if (canManageBoosters) listOf("1") + unusedOverrideFlags(args) else emptyList()
                "boost" to "grant" -> if (canManageBoosts) listOf("1.25", "1.5", "2") else emptyList()
                else -> emptyList()
            }
            6 -> when (args[0].lowercase() to args[1].lowercase()) {
                "booster" to "give" -> if (canManageBoosters) boosterOverrideSuggestions(args) else emptyList()
                "boost" to "grant" -> if (canManageBoosts) BoostType.entries.map(BoostType::name) else emptyList()
                else -> emptyList()
            }
            7 -> when (args[0].lowercase() to args[1].lowercase()) {
                "booster" to "give" -> if (canManageBoosters) boosterOverrideSuggestions(args) else emptyList()
                "boost" to "grant" -> if (canManageBoosts) jobSuggestions() else emptyList()
                else -> emptyList()
            }
            else -> if (
                canManageBoosters &&
                args.getOrNull(0)?.equals("booster", true) == true &&
                args.getOrNull(1)?.equals("give", true) == true
            ) {
                boosterOverrideSuggestions(args)
            } else emptyList()
        }
        val prefix = args.lastOrNull().orEmpty()
        return options.filter { it.startsWith(prefix, true) }
    }

    private fun boosterOverrideSuggestions(args: Array<out String>): List<String> {
        val preceding = args.drop(4).dropLast(1)
        val overrides = if (preceding.firstOrNull()?.startsWith("--") == false) {
            if (preceding.first().toIntOrNull() !in 1..64) return emptyList()
            preceding.drop(1)
        } else preceding
        if (overrides.indices.step(2).any { overrides[it].lowercase() !in OVERRIDE_FLAGS }) return emptyList()
        if (overrides.size % 2 == 0) return unusedOverrideFlags(args)
        return when (overrides.last().lowercase()) {
            "--duration" -> listOf("30m", "1h", "1d")
            "--multiplier" -> listOf("1.25", "1.5", "2")
            "--type" -> BoostType.entries.map(BoostType::name)
            "--jobs" -> jobSuggestions()
            else -> emptyList()
        }
    }

    private fun unusedOverrideFlags(args: Array<out String>): List<String> {
        val used = args.dropLast(1).map(String::lowercase).toSet()
        return OVERRIDE_FLAGS.filterNot(used::contains)
    }

    private fun jobSuggestions(): List<String> = listOf("all") + ecoJobs.jobs().map { it.id }
    private fun onlinePlayers(): List<String> = Bukkit.getOnlinePlayers().map(Player::getName)
    private fun revokeSuggestions(playerName: String): List<String> = listOf("all") +
        (Bukkit.getPlayerExact(playerName)?.let(boosts::active).orEmpty().map { it.instanceId.toString().take(8) })

    internal companion object {
        private val OVERRIDE_FLAGS = listOf("--duration", "--multiplier", "--type", "--jobs")
        private val ADMIN_HINTS = listOf("diagnose", "booster", "boost", "reload")

        fun localConsole(sender: CommandSender) = sender is ConsoleCommandSender && sender !is RemoteConsoleCommandSender

        fun canAdmin(sender: CommandSender) = localConsole(sender) ||
            (sender is Player && sender.isOnline && JobsAdminMenu.canOpen(sender))

        fun debug(sender: CommandSender, args: Array<out String>, locale: JobsLocale, snapshot: () -> String?): Boolean {
            sender.sendMessage(when {
                !localConsole(sender) -> locale.render("message.no-permission", sender)
                args.size != 1 -> Component.text("/arcjobs debug")
                else -> snapshot()?.let(Component::text) ?: locale.render("message.not-ready", sender)
            })
            return true
        }
    }
}
