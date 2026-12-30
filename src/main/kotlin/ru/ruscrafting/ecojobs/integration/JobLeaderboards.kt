package ru.ruscrafting.ecojobs.integration

import ru.arc.core.LifecycleTaskScope
import ru.arc.core.ScheduledTask
import ru.arc.core.whenCompleteSync
import java.time.Duration
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.logging.Logger

data class HeadTexture(val value: String, val signature: String?)
data class RankingEntry(val uuid: UUID, val name: String, val level: Int, val xp: Double, val texture: HeadTexture? = null)

/** Constructed on the ranking worker. Menu reads never sort, search the full list or load a profile. */
internal class JobRanking(rows: List<RankingEntry>) {
    val entries = rows.sortedWith(compareByDescending<RankingEntry> { it.level }
        .thenByDescending { it.xp }.thenBy { it.name.lowercase() }.thenBy { it.uuid })
    private val ranks = buildMap { this@JobRanking.entries.forEachIndexed { index, entry -> put(entry.uuid, index + 1) } }
    fun rank(id: UUID): Int? = ranks[id]
    fun entry(id: UUID): RankingEntry? = rank(id)?.let { entries[it - 1] }
}

internal typealias Rankings = Map<String?, JobRanking>

/** Main-thread publication. A reload supersedes pending work without queuing a second population scan. */
internal class JobLeaderboards(
    private val logger: Logger,
    private val load: (current: () -> Boolean, previous: Rankings?) -> CompletableFuture<Rankings>,
) : AutoCloseable {
    private var timer: ScheduledTask? = null
    @Volatile private var generation: Any? = null
    private var running = false
    private var onChange: () -> Unit = {}
    private var snapshot: Rankings? = null
    var failed = false
        private set

    operator fun get(jobId: String?) = snapshot?.get(jobId)

    fun start(scope: LifecycleTaskScope, interval: Duration, changed: () -> Unit) {
        timer?.cancel()
        generation = Any()
        onChange = changed
        val period = interval.seconds * 20L
        timer = scope.runTimer(period, period) { refresh(scope) }
        refresh(scope)
    }

    private fun refresh(scope: LifecycleTaskScope) {
        val expected = generation ?: return
        if (running) return
        running = true
        val token = scope.token()
        val future = try {
            load({ generation === expected }, snapshot)
        } catch (failure: Exception) {
            CompletableFuture.failedFuture(failure)
        }
        future.whenCompleteSync(scope, token) { built, failure ->
            running = false
            if (generation !== expected) {
                refresh(scope)
                return@whenCompleteSync
            }
            if (failure != null) {
                if (!failed) {
                    logger.warning("Job rankings refresh failed (${(failure.cause ?: failure).javaClass.simpleName}), retaining the last completed snapshot")
                    failed = true
                    if (snapshot == null) onChange()
                }
                return@whenCompleteSync
            }
            if (failed) logger.info("Job rankings refresh recovered")
            failed = false
            snapshot = checkNotNull(built)
            onChange()
        }
    }

    override fun close() {
        generation = null
        timer?.cancel()
        timer = null
        onChange = {}
        snapshot = null
    }
}
