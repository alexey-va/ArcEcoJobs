package ru.ruscrafting.ecojobs.integration

import com.willfp.eco.core.Eco
import com.willfp.eco.core.data.PlayerProfile
import com.willfp.eco.core.data.keys.PersistentDataKey
import com.willfp.ecojobs.api.activeJobs
import com.willfp.ecojobs.api.canJoinJob
import com.willfp.ecojobs.api.getJobLevel
import com.willfp.ecojobs.api.getJobProgress
import com.willfp.ecojobs.api.getJobXP
import com.willfp.ecojobs.api.getJobXPRequired
import com.willfp.ecojobs.api.hasJob
import com.willfp.ecojobs.api.hasJobActive
import com.willfp.ecojobs.api.jobLimit
import com.willfp.ecojobs.api.joinJob
import com.willfp.ecojobs.api.leaveJob
import com.willfp.ecojobs.jobs.Job
import com.willfp.ecojobs.jobs.Jobs
import com.willfp.eco.core.price.ConfiguredPrice
import com.willfp.eco.core.price.impl.PriceEconomy
import com.willfp.eco.core.price.impl.PriceFree
import net.kyori.adventure.text.Component
import net.kyori.adventure.text.JoinConfiguration
import net.kyori.adventure.text.serializer.legacy.LegacyComponentSerializer
import org.bukkit.Bukkit
import org.bukkit.OfflinePlayer
import org.bukkit.entity.Player
import org.bukkit.plugin.java.JavaPlugin
import ru.arc.core.BoundedAsyncExecutor
import ru.arc.core.BudgetedTaskQueue
import ru.arc.core.LifecycleTaskScope
import ru.arc.paper.player.PaperOfflinePlayerData
import ru.ruscrafting.ecojobs.config.AddonSettings
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CancellationException

enum class JobJoinBlock { LOCKED, FULL, PRICE, UNAVAILABLE }

data class JobCost(
    val value: Double,
    val identifier: String,
    val coins: Boolean,
    val free: Boolean,
    val display: Component,
    val affordable: Boolean,
) {
    fun sameTerms(other: JobCost): Boolean = copy(affordable = other.affordable) == other
}

data class JobMembership(
    val active: Boolean,
    val usedSlots: Int,
    val limit: Int,
    val joinCost: JobCost,
    val leaveCost: JobCost,
    val resetsProgress: Boolean,
    val joinBlock: JobJoinBlock?,
) {
    val canJoin: Boolean get() = !active && joinBlock == null
}

class EcoJobsBridge(
    private val plugin: JavaPlugin,
    private val nativeWork: BudgetedTaskQueue,
    private val worker: BoundedAsyncExecutor,
    private val offlineData: PaperOfflinePlayerData,
    private val settings: () -> AddonSettings,
) {
    internal data class JobKeys(val id: String, val level: PersistentDataKey<Int>, val xp: PersistentDataKey<Double>)
    internal data class PlayerRef(val uuid: UUID, val name: String, val texture: HeadTexture? = null)

    private val legacyAmpersand = LegacyComponentSerializer.legacyAmpersand()
    private val legacySection = LegacyComponentSerializer.legacySection()
    private val leaderboards = JobLeaderboards(plugin.logger, ::loadLeaderboards)
    private var huntFilterJob: Job? = null
    private var huntFilters = emptyList<com.willfp.libreforge.filters.FilterList>()
    @Volatile private var closed = false

    fun jobs(): List<Job> = Jobs.values().sortedBy(Job::id)
    fun job(id: String?): Job? = Jobs.getByID(id?.lowercase())
    fun activeJobs(player: OfflinePlayer): Collection<Job> = player.activeJobs
    fun level(player: OfflinePlayer, job: Job): Int = player.getJobLevel(job)
    fun xp(player: OfflinePlayer, job: Job): Double = player.getJobXP(job)
    fun requiredXp(player: OfflinePlayer, job: Job): String = player.getJobXPRequired(job)
    fun progress(player: OfflinePlayer, job: Job): Double = player.getJobProgress(job)
    fun limit(player: Player): Int = player.jobLimit
    fun has(player: OfflinePlayer, job: Job): Boolean = player.hasJob(job)
    fun active(player: OfflinePlayer, job: Job): Boolean = player.hasJobActive(job)
    fun canJoin(player: Player, job: Job): Boolean = player.canJoinJob(job)

    fun membership(player: Player, job: Job): JobMembership {
        val active = active(player, job)
        val used = activeJobs(player).size
        val limit = limit(player)
        val joinCost = cost(player, job.joinPrice)
        return JobMembership(active, used, limit, joinCost, cost(player, job.leavePrice), job.resetsOnQuit, when {
            active -> null
            !has(player, job) -> JobJoinBlock.LOCKED
            used >= limit -> JobJoinBlock.FULL
            !joinCost.affordable -> JobJoinBlock.PRICE
            !canJoin(player, job) -> JobJoinBlock.UNAVAILABLE
            else -> null
        })
    }

    internal fun cost(player: Player, price: ConfiguredPrice): JobCost {
        val value = price.getValue(player)
        val coins = price.price is PriceEconomy
        val free = price.price is PriceFree || coins && value == 0.0
        return JobCost(value, price.identifier, coins, free,
            if (coins || free) Component.empty() else legacy(price.getDisplay(player)), price.canAfford(player))
    }
    fun totalLevel(player: OfflinePlayer): Int = jobs().sumOf { job ->
        if (participates(player, job)) level(player, job) else 0
    }

    fun join(player: Player, job: Job): Boolean {
        if (!canJoin(player, job)) return false
        player.joinJob(job)
        return active(player, job)
    }

    fun leave(player: Player, job: Job): Boolean {
        if (!active(player, job)) return false
        player.leaveJob(job)
        return !active(player, job)
    }

    fun onlineWorkerCounts(jobs: List<Job>): IntArray {
        val counts = IntArray(jobs.size)
        if (jobs.isEmpty()) return counts
        for (player in Bukkit.getOnlinePlayers()) {
            // hasJobActive uses activeJobs.contains, but builds the entire list on every call.
            val active = activeJobs(player)
            for (index in jobs.indices) {
                if (jobs[index] in active) counts[index]++
            }
        }
        return counts
    }

    fun name(job: Job): Component = legacy(job.name)
    fun description(job: Job): Component = legacy(job.description)
    fun names(jobIds: Set<String>): Component = Component.join(
        JoinConfiguration.separator(Component.text(", ")),
        jobIds.sorted().map { id -> job(id)?.let(::name) ?: Component.text(id) },
    )
    fun legacy(raw: String): Component = if ('§' in raw) legacySection.deserialize(raw) else legacyAmpersand.deserialize(raw)

    fun rewards(player: Player, job: Job, level: Int): List<Component> =
        job.injectPlaceholdersInto(listOf("%rewards%"), player, level)
            .filter(String::isNotBlank)
            .map(::legacy)

    fun rankings(job: Job?): List<RankingEntry>? = leaderboards[job?.id]?.entries
    fun rank(player: OfflinePlayer, job: Job?): Int? = leaderboards[job?.id]?.rank(player.uniqueId)
    fun rankingsFailed(): Boolean = leaderboards.failed
    fun startLeaderboards(scope: LifecycleTaskScope, changed: () -> Unit) =
        leaderboards.start(scope, settings().leaderboardCache, changed)

    private fun loadLeaderboards(current: () -> Boolean, previous: Rankings?): CompletableFuture<Rankings> {
        val keys = jobs().map { JobKeys(it.id, it.levelKey, it.xpKey) }
        check(keys.isNotEmpty()) { "EcoJobs has no jobs ready" }
        return captureLeaderboardPlayers(current).thenCompose { players ->
            worker.submit { buildRankings(keys, players, current, previous, Eco.get()::loadPlayerProfile) }
        }
    }

    internal fun captureLeaderboardPlayers(current: () -> Boolean = { !closed }): CompletableFuture<List<PlayerRef>> {
        val online = linkedMapOf<UUID, String>()
        val players = Bukkit.getOnlinePlayers().iterator()
        return nativeWork.submit(current) {
            if (!players.hasNext()) true else {
                val player = players.next()
                online[player.uniqueId] = player.name
                false
            }
        }.thenCompose { worker.submit { offlineData.listPlayerIds() + online.keys } }
            .thenCompose { ids -> nativeWork.call(current) {
                val pending = ids.iterator()
                val cachedNames = linkedMapOf<UUID, String>()
                val textures = mutableMapOf<UUID, HeadTexture>()
                nativeWork.submit(current) {
                    if (!pending.hasNext()) true else {
                        val id = pending.next()
                        // Local profile only. Never complete a profile or resolve an offline name on this thread.
                        val profile = Bukkit.getOfflinePlayer(id).playerProfile
                        profile.name?.takeIf(String::isNotEmpty)?.let { cachedNames[id] = it }
                        profile.properties.firstOrNull { it.name == "textures" }?.let {
                            textures[id] = HeadTexture(it.value, it.signature)
                        }
                        false
                    }
                }.thenCompose { worker.submit {
                    val persisted = mutableMapOf<UUID, String?>()
                    var failures = 0
                    ids.asSequence().filter { it !in cachedNames && it !in online }.chunked(128).forEach { batch ->
                        if (!current()) throw CancellationException()
                        val names = offlineData.names(batch)
                        failures += names.failures.size
                        persisted.putAll(names.names)
                    }
                    if (failures != 0) plugin.logger.warning("Could not read $failures saved names, using short UUIDs for the leaderboard")
                    ids.map { id -> PlayerRef(id, online[id] ?: cachedNames[id] ?: persisted[id] ?: id.toString().take(8), textures[id]) }
                } }
            }.thenCompose { it } }
    }

    fun moneyIntegrationProblems(requireEarningsMarker: Boolean = settings().earnings.enabled): List<String> = jobs().mapNotNull { job ->
        val multiplier = "%arcecojobs_boost_${job.id}_money_multiplier%"
        val marker = "%arcecojobs_earnings_${job.id}_money_marker%"
        val effects = job.config.getSubsections("effects").filter { it.getString("id") == "give_money" }
        val integrated = effects.isNotEmpty() && effects.all { effect ->
            val amount = effect.getString("args.amount")
            multiplier in amount && (!requireEarningsMarker || marker in amount)
        }
        if (integrated) null else job.id
    }

    /** Reuse native spawner/entity/custom-entity filters; never count targets the job rejects. */
    fun payableHunt(data: com.willfp.libreforge.triggers.TriggerData): Boolean {
        val slayer = job("slayer") ?: return false
        ensureHuntFilters(slayer)
        return huntFilters.any { it.isMet(data) }
    }

    /** Compile the existing hunt filters while the delayed EcoJobs bootstrap is already on the server thread. */
    fun prepareHuntFilters() {
        job("slayer")?.let(::ensureHuntFilters)
    }

    fun rewardGuardIntegrationProblems(): List<String> = jobs().mapNotNull { job ->
        val guard = "%arcecojobs_work_${job.id}_allowed%"
        val actions = job.config.getSubsections("xp-gain-methods") +
            job.config.getSubsections("effects").filter { it.getString("id") == "give_money" }
        job.id.takeUnless { actions.isNotEmpty() && actions.all { guard == it.getString("filters.is_expression_true") } }
    }

    fun shutdown() {
        closed = true
        leaderboards.close()
    }

    internal fun buildRankings(
        jobs: List<JobKeys>, players: List<PlayerRef>, current: () -> Boolean, previous: Rankings?,
        loadProfile: (UUID) -> PlayerProfile,
    ): Rankings {
        val byJob = jobs.associate { it.id to mutableListOf<RankingEntry>() }
        val global = mutableListOf<RankingEntry>()
        var failures = 0
        players.forEach { player ->
            if (!current()) throw CancellationException()
            // Read a whole profile before appending any row. One failed job must not skew its total.
            val scores = try {
                val profile = loadProfile(player.uuid)
                jobs.map { job ->
                    val level = profile.read(job.level)
                    val xp = profile.read(job.xp)
                    if (level > 1 || xp > 0.0) RankingEntry(player.uuid, player.name, level, xp, player.texture) else null
                }
            } catch (failure: Exception) {
                if (failure is CancellationException || failure is InterruptedException) throw failure
                failures++
                jobs.map { previous?.get(it.id)?.entry(player.uuid) }
            }
            var totalLevel = 0
            var totalXp = 0.0
            scores.forEachIndexed { index, score ->
                if (score != null) {
                    byJob.getValue(jobs[index].id) += score
                    totalLevel += score.level
                    totalXp += score.xp
                }
            }
            if (totalLevel != 0 || totalXp != 0.0) {
                global += RankingEntry(player.uuid, player.name, totalLevel, totalXp, player.texture)
            }
        }
        check(players.isEmpty() || failures < players.size) { "All Eco profile reads failed" }
        if (failures > 0) plugin.logger.warning("Job rankings reused the last available scores for $failures unreadable profiles")
        return buildMap {
            byJob.forEach { (id, entries) -> put(id, JobRanking(entries)) }
            put(null, JobRanking(global))
        }
    }

    private fun participates(player: OfflinePlayer, job: Job): Boolean =
        active(player, job) || level(player, job) > 1 || xp(player, job) > 0.0

    private fun ensureHuntFilters(slayer: Job) {
        if (huntFilterJob === slayer) return
        val context = com.willfp.libreforge.ViolationContext(
            Bukkit.getPluginManager().getPlugin("EcoJobs") as com.willfp.eco.core.EcoPlugin,
            "ArcEcoJobs hunting eligibility",
        )
        val actions = slayer.config.getSubsections("xp-gain-methods") +
            slayer.config.getSubsections("effects").filter { it.getString("id") == "give_money" }
        val compiled = actions.map { action ->
            com.willfp.libreforge.filters.FilterList(
                com.willfp.libreforge.filters.Filters.compile(action.getSubsection("filters"), context)
                    .filterNot { it.filter.id == "is_expression_true" },
            )
        }
        huntFilters = compiled
        huntFilterJob = slayer
    }
}
