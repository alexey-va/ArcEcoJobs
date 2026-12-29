package ru.ruscrafting.ecojobs.boost

import net.luckperms.api.LuckPerms
import net.luckperms.api.model.user.User
import net.luckperms.api.node.Node
import net.luckperms.api.node.NodeType
import net.luckperms.api.node.matcher.NodeMatcher
import org.bukkit.entity.Player
import org.bukkit.plugin.java.JavaPlugin
import ru.arc.onetime.OneTimeUseAbandonResult
import ru.arc.onetime.OneTimeUseClaim
import ru.arc.onetime.OneTimeUseClaimRequest
import ru.arc.onetime.OneTimeUseClaimResult
import ru.arc.onetime.OneTimeUseCommitResult
import ru.arc.onetime.OneTimeUseFingerprint
import ru.arc.onetime.OneTimeUseIdentity
import ru.arc.onetime.OneTimeUseLedger
import ru.arc.onetime.OneTimeUseReleaseResult
import ru.arc.onetime.UnavailableOneTimeUseLedger
import ru.ruscrafting.ecojobs.config.AddonSettings
import ru.ruscrafting.ecojobs.domain.BoostApplicationDecision
import ru.ruscrafting.ecojobs.domain.BoostInstance
import ru.ruscrafting.ecojobs.domain.BoostNodeCodec
import ru.ruscrafting.ecojobs.domain.BoostStacking
import ru.ruscrafting.ecojobs.domain.BoostType
import ru.ruscrafting.ecojobs.domain.Multipliers
import ru.ruscrafting.ecojobs.domain.VoucherPayload
import ru.ruscrafting.ecojobs.domain.hasMasteryTerms
import java.time.Duration
import java.time.Instant
import java.util.ArrayDeque
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.logging.Level

enum class GrantResult {
    GRANTED,
    ALREADY_USED,
    BUSY,
    TYPE_CONFLICT,
    EFFECT_CONFLICT,
    STACK_LIMIT,
    FAILED,
}

data class GrantOutcome(
    val result: GrantResult,
    val remaining: Duration? = null,
)

internal fun interface BoostNodeFactory {
    fun create(permission: String, expiry: Instant?): Node
}

internal fun interface UsedVoucherLookup {
    fun isUsed(permission: String): CompletableFuture<Boolean>
}

private object LuckPermsBoostNodeFactory : BoostNodeFactory {
    override fun create(permission: String, expiry: Instant?): Node = Node.builder(permission).apply {
        if (expiry != null) expiry(expiry)
    }.build()
}

private class LuckPermsUsedVoucherLookup(private val luckPerms: LuckPerms) : UsedVoucherLookup {
    override fun isUsed(permission: String) = luckPerms.userManager
        .searchAll(NodeMatcher.key(permission))
        .thenApply { matches -> matches.values.flatten().any { it.value && it.key == permission } }
}

class BoostService internal constructor(
    private val plugin: JavaPlugin,
    private val luckPerms: LuckPerms,
    private val settings: () -> AddonSettings,
    private val nodeFactory: BoostNodeFactory = LuckPermsBoostNodeFactory,
    private val voucherLedger: OneTimeUseLedger = UnavailableOneTimeUseLedger,
    private val usedVoucherLookup: UsedVoucherLookup = LuckPermsUsedVoucherLookup(luckPerms),
) {
    private data class CacheEntry(val validUntilMillis: Long, val boosts: List<BoostInstance>)
    private data class QueuedMutation(
        val operation: (() -> Unit) -> Unit,
        val onFailure: (Throwable) -> Unit,
    )

    private val cache = ConcurrentHashMap<UUID, CacheEntry>()
    private val mutationLock = Any()
    private val mutationQueues = mutableMapOf<UUID, ArrayDeque<QueuedMutation>>()
    internal fun activeMutationQueues(): Int = synchronized(mutationLock) { mutationQueues.size }

    fun active(player: Player): List<BoostInstance> = active(player.uniqueId)

    fun active(uuid: UUID): List<BoostInstance> {
        val now = System.currentTimeMillis()
        cache[uuid]?.takeIf { it.validUntilMillis > now }?.let { return it.boosts }
        val user = luckPerms.userManager.getUser(uuid) ?: return emptyList()
        return decode(user).also {
            cache[uuid] = cacheEntry(it, now)
        }
    }

    private fun cacheEntry(boosts: List<BoostInstance>, now: Long): CacheEntry {
        val deadline = now + settings().boostCacheMillis
        // Decoded boosts are sorted by expiry. Never keep job XP after the skill permission expires.
        return CacheEntry(minOf(deadline, boosts.firstOrNull()?.expiresAt?.toEpochMilli() ?: deadline), boosts)
    }

    /** Money and XP in hundredths, then both absolute expiry times in epoch milliseconds. */
    internal fun jobBoosts(playerId: UUID, jobId: String): LongArray? {
        val user = luckPerms.userManager.getUser(playerId) ?: return null
        val now = Instant.now()
        val active = decode(user).filter { it.expiresAt > now }
        fun best(type: BoostType) = active.filter { it.applies(jobId, type) }
            .maxWithOrNull(compareBy(BoostInstance::multiplierBasisPoints, BoostInstance::expiresAt))
        val money = best(BoostType.MONEY)
        val xp = best(BoostType.XP)
        return longArrayOf(
            money?.multiplierBasisPoints?.toLong() ?: 100L, xp?.multiplierBasisPoints?.toLong() ?: 100L,
            money?.expiresAt?.toEpochMilli() ?: 0L, xp?.expiresAt?.toEpochMilli() ?: 0L,
        )
    }

    fun multiplier(player: Player, jobId: String, type: BoostType): Double =
        Multipliers.effective(active(player), jobId, type)

    fun redeem(payload: VoucherPayload, player: Player, callback: (GrantResult) -> Unit) {
        redeemDetailed(payload, player) { callback(it.result) }
    }

    fun redeemDetailed(payload: VoucherPayload, player: Player, callback: (GrantOutcome) -> Unit) {
        val request = OneTimeUseClaimRequest(
            identity = OneTimeUseIdentity(
                useId = payload.voucherId,
                fingerprint = OneTimeUseFingerprint.fromBytes(payload.fingerprint()),
            ),
            // The voucher id is also the durable operation id. A retry after
            // restart must recover the exact claim instead of creating a new
            // operation for the same bearer capability.
            claimId = payload.voucherId,
            claimantId = player.uniqueId,
        )
        voucherLedger.claim(request).whenComplete { result, claimFailure ->
            if (claimFailure != null || result == null) {
                logFailure("Could not claim voucher ${payload.voucherId}", claimFailure)
                onMain { callback(GrantOutcome(GrantResult.FAILED)) }
                return@whenComplete
            }
            when (result) {
                OneTimeUseClaimResult.AlreadyConsumed -> onMain { callback(GrantOutcome(GrantResult.ALREADY_USED)) }
                OneTimeUseClaimResult.Busy -> onMain { callback(GrantOutcome(GrantResult.BUSY)) }
                OneTimeUseClaimResult.Missing -> {
                    plugin.logger.severe("Voucher ${payload.voucherId} disappeared from its redemption ledger")
                    onMain { callback(GrantOutcome(GrantResult.FAILED)) }
                }
                OneTimeUseClaimResult.IdentityConflict -> {
                    plugin.logger.severe("Voucher ${payload.voucherId} conflicts with an existing signed redemption identity")
                    onMain { callback(GrantOutcome(GrantResult.FAILED)) }
                }
                is OneTimeUseClaimResult.Acquired -> reconcileAndApply(payload, result.claim, callback)
            }
        }
    }

    fun grant(
        uuid: UUID,
        type: BoostType,
        multiplierBasisPoints: Int,
        duration: Duration,
        jobs: Set<String>,
        callback: (GrantResult) -> Unit,
    ) {
        grantDetailed(uuid, type, multiplierBasisPoints, duration, jobs) { callback(it.result) }
    }

    fun grantDetailed(
        uuid: UUID,
        type: BoostType,
        multiplierBasisPoints: Int,
        duration: Duration,
        jobs: Set<String>,
        callback: (GrantOutcome) -> Unit,
    ) {
        val payload = VoucherPayload(
            presetId = "admin",
            voucherId = UUID.randomUUID(),
            type = type,
            multiplierBasisPoints = multiplierBasisPoints,
            durationSeconds = duration.seconds,
            jobs = jobs,
            issuedAtEpochSecond = Instant.now().epochSecond,
        )
        mutate(uuid, payload, callback)
    }

    private fun reconcileAndApply(
        payload: VoucherPayload,
        claim: OneTimeUseClaim,
        callback: (GrantOutcome) -> Unit,
    ) {
        if (payload.signatureVersion == VoucherPayload.CURRENT_SIGNATURE_VERSION) {
            applyClaim(payload, claim, callback)
            return
        }
        val usedKey = BoostNodeCodec.used(payload.voucherId)
        val lookup = runCatching { usedVoucherLookup.isUsed(usedKey) }.getOrElse {
            logFailure("Could not start legacy voucher reconciliation for ${payload.voucherId}", it)
            failBeforeMutation(claim, callback)
            return
        }
        lookup.orTimeout(LP_OPERATION_TIMEOUT_SECONDS, TimeUnit.SECONDS).whenComplete { previouslyUsed, searchFailure ->
            if (searchFailure != null || previouslyUsed == null) {
                logFailure("Could not reconcile legacy voucher ${payload.voucherId}", searchFailure)
                failBeforeMutation(claim, callback)
                return@whenComplete
            }
            if (previouslyUsed) {
                finishClaim(claim, GrantOutcome(GrantResult.ALREADY_USED), callback)
                return@whenComplete
            }
            applyClaim(payload, claim, callback)
        }
    }

    private fun applyClaim(
        payload: VoucherPayload,
        claim: OneTimeUseClaim,
        callback: (GrantOutcome) -> Unit,
    ) {
        enqueueMutation(
            claim.claimantId,
            onFailure = { failure ->
                logFailure("Could not start serialized voucher mutation ${payload.voucherId}", failure)
                failBeforeMutation(claim, callback)
            },
        ) { done ->
            applyClaimNow(payload, claim) { outcome ->
                done()
                callback(outcome)
            }
        }
    }

    private fun applyClaimNow(
        payload: VoucherPayload,
        claim: OneTimeUseClaim,
        callback: (GrantOutcome) -> Unit,
    ) {
        luckPerms.userManager.loadUser(claim.claimantId)
            .orTimeout(LP_OPERATION_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            .whenComplete { user, loadFailure ->
                if (loadFailure != null || user == null) {
                    logFailure("Could not load voucher redeemer for ${payload.voucherId}", loadFailure)
                    failBeforeMutation(claim, callback)
                    return@whenComplete
                }
                val usedKey = BoostNodeCodec.used(payload.voucherId)
                if (user.getNodes(NodeType.PERMISSION).any { it.value && it.permission == usedKey }) {
                    finishClaim(claim, GrantOutcome(GrantResult.ALREADY_USED), callback)
                    return@whenComplete
                }
                val now = Instant.now()
                val decision = BoostStacking.decide(
                    active = decode(user),
                    payload = payload,
                    now = now,
                    maximumStackedDuration = settings().maximumStackedBoostDuration,
                )
                if (decision !is BoostApplicationDecision.Stack) {
                    rejectBeforeMutation(claim, decision.outcome(), callback)
                    return@whenComplete
                }
                val replacedNodes = nodesForInstances(user, decision.replacedInstanceIds, replaceMastery = payload.isMastery)
                val created = runCatching {
                    val expiry = now.plus(decision.totalRemaining)
                    val marker = nodeFactory.create(usedKey, null)
                    val boostNodes = payload.jobs.map { scope ->
                        nodeFactory.create(
                            BoostNodeCodec.encode(payload.type, payload.multiplierBasisPoints, scope, payload.voucherId),
                            expiry,
                        )
                    }
                    marker to if (payload.isMastery) {
                        boostNodes + nodeFactory.create(BoostNodeCodec.MASTERY_PERMISSION, expiry)
                    } else boostNodes
                }.getOrElse {
                    logFailure("Could not create LuckPerms nodes for voucher ${payload.voucherId}", it)
                    failBeforeMutation(claim, callback)
                    return@whenComplete
                }
                val removed = mutableListOf<Node>()
                replacedNodes.forEach { node ->
                    if (!user.data().remove(node).wasSuccessful()) {
                        restore(user, removed)
                        failBeforeMutation(claim, callback)
                        return@whenComplete
                    }
                    removed += node
                }
                val (marker, boostNodes) = created
                val added = mutableListOf<Node>()
                if (!user.data().add(marker).wasSuccessful()) {
                    restore(user, removed)
                    if (user.getNodes(NodeType.PERMISSION).any { it.value && it.permission == usedKey }) {
                        finishClaim(claim, GrantOutcome(GrantResult.ALREADY_USED), callback)
                    } else {
                        failBeforeMutation(claim, callback)
                    }
                    return@whenComplete
                }
                added += marker
                boostNodes.forEach { node ->
                    if (!user.data().add(node).wasSuccessful()) {
                        if (rollbackMutation(user, added, removed)) {
                            failBeforeMutation(claim, callback)
                        } else {
                            failAfterPossibleMutation(claim, callback)
                        }
                        return@whenComplete
                    }
                    added += node
                }
                val save = runCatching { luckPerms.userManager.saveUser(user) }.getOrElse {
                    rollbackMutation(user, added, removed)
                    logFailure("Could not start LuckPerms save for voucher ${payload.voucherId}", it)
                    failAfterPossibleMutation(claim, callback)
                    return@whenComplete
                }
                save.orTimeout(LP_OPERATION_TIMEOUT_SECONDS, TimeUnit.SECONDS).whenComplete { _, saveFailure ->
                    if (saveFailure != null) {
                        rollbackMutation(user, added, removed)
                        cache.remove(claim.claimantId)
                        logFailure("LuckPerms save failed for voucher ${payload.voucherId}", saveFailure)
                        failAfterPossibleMutation(claim, callback)
                        return@whenComplete
                    }
                    cache.remove(claim.claimantId)
                    finishClaim(
                        claim,
                        GrantOutcome(GrantResult.GRANTED, decision.totalRemaining),
                        callback,
                    )
                }
            }
    }

    private fun failBeforeMutation(claim: OneTimeUseClaim, callback: (GrantOutcome) -> Unit) {
        rejectBeforeMutation(claim, GrantOutcome(GrantResult.FAILED), callback)
    }

    private fun rejectBeforeMutation(
        claim: OneTimeUseClaim,
        outcome: GrantOutcome,
        callback: (GrantOutcome) -> Unit,
    ) {
        if (claim.newlyCreated) {
            voucherLedger.release(claim).whenComplete { result, failure ->
                val closed = result == OneTimeUseReleaseResult.RELEASED || result == OneTimeUseReleaseResult.ALREADY_RELEASED
                completeRejectedClaim(claim, outcome, callback, closed, failure)
            }
        } else {
            voucherLedger.abandon(claim).whenComplete { result, failure ->
                val closed = result == OneTimeUseAbandonResult.RETAINED_FOR_RECOVERY ||
                    result == OneTimeUseAbandonResult.ALREADY_COMMITTED
                completeRejectedClaim(claim, outcome, callback, closed, failure)
            }
        }
    }

    private fun completeRejectedClaim(
        claim: OneTimeUseClaim,
        outcome: GrantOutcome,
        callback: (GrantOutcome) -> Unit,
        closed: Boolean,
        failure: Throwable?,
    ) {
        if (failure != null || !closed) {
            logFailure("Could not close failed voucher claim ${claim.identity.useId}", failure)
        }
        onMain { callback(if (failure == null && closed) outcome else GrantOutcome(GrantResult.FAILED)) }
    }

    private fun failAfterPossibleMutation(claim: OneTimeUseClaim, callback: (GrantOutcome) -> Unit) {
        voucherLedger.abandon(claim).whenComplete { result, failure ->
            val retained = result == OneTimeUseAbandonResult.RETAINED_FOR_RECOVERY ||
                result == OneTimeUseAbandonResult.ALREADY_COMMITTED
            if (failure != null || !retained) {
                logFailure("Could not retain uncertain voucher claim ${claim.identity.useId}", failure)
            }
            onMain { callback(GrantOutcome(GrantResult.FAILED)) }
        }
    }

    private fun finishClaim(
        claim: OneTimeUseClaim,
        outcome: GrantOutcome,
        callback: (GrantOutcome) -> Unit,
    ) {
        voucherLedger.commit(claim).whenComplete { result, failure ->
            val committed = result == OneTimeUseCommitResult.COMMITTED || result == OneTimeUseCommitResult.ALREADY_COMMITTED
            if (failure != null || !committed) {
                logFailure("Could not finalize voucher claim ${claim.identity.useId}", failure)
            }
            onMain {
                callback(if (failure == null && committed) outcome else GrantOutcome(GrantResult.FAILED))
            }
        }
    }

    fun loadActive(uuid: UUID, callback: (List<BoostInstance>?, Throwable?) -> Unit) {
        luckPerms.userManager.loadUser(uuid).whenComplete { user, failure ->
            if (failure != null || user == null) {
                onMain { callback(null, failure ?: IllegalStateException("LuckPerms user was unavailable")) }
            } else {
                val boosts = decode(user)
                cache[uuid] = cacheEntry(boosts, System.currentTimeMillis())
                onMain { callback(boosts, null) }
            }
        }
    }

    fun revoke(uuid: UUID, selector: String, callback: (Int?, Throwable?) -> Unit) {
        enqueueMutation(
            uuid,
            onFailure = { failure -> onMain { callback(null, failure) } },
        ) { done ->
            revokeNow(uuid, selector) { count, failure ->
                done()
                callback(count, failure)
            }
        }
    }

    private fun revokeNow(uuid: UUID, selector: String, callback: (Int?, Throwable?) -> Unit) {
        luckPerms.userManager.loadUser(uuid).whenComplete { user, loadFailure ->
            if (loadFailure != null || user == null) {
                onMain { callback(null, loadFailure ?: IllegalStateException("LuckPerms user was unavailable")) }
                return@whenComplete
            }
            val normalized = selector.lowercase()
            val ids = user.getNodes(NodeType.PERMISSION)
                .mapNotNullTo(linkedSetOf()) { BoostNodeCodec.decode(it.permission)?.instanceId }
            val selectedIds = when {
                normalized == "all" -> ids
                !INSTANCE_SELECTOR.matches(normalized) -> emptySet()
                else -> ids.singleOrNull { it.toString().startsWith(normalized) }?.let(::setOf).orEmpty()
            }
            val nodes = nodesForInstances(user, selectedIds)
            if (nodes.isEmpty()) {
                onMain { callback(0, null) }
                return@whenComplete
            }
            val removed = mutableListOf<Node>()
            for (node in nodes) {
                if (!user.data().remove(node).wasSuccessful()) {
                    restore(user, removed)
                    onMain { callback(null, IllegalStateException("Could not remove complete boost")) }
                    return@whenComplete
                }
                removed += node
            }
            val save = runCatching { luckPerms.userManager.saveUser(user) }.getOrElse { failure ->
                restore(user, removed)
                onMain { callback(null, failure) }
                return@whenComplete
            }
            save.whenComplete { _, saveFailure ->
                if (saveFailure == null) {
                    cache.remove(uuid)
                } else {
                    restore(user, removed)
                }
                onMain { callback(selectedIds.size.takeIf { saveFailure == null }, saveFailure) }
            }
        }
    }

    fun invalidate(uuid: UUID) {
        cache.remove(uuid)
    }

    private fun mutate(
        uuid: UUID,
        payload: VoucherPayload,
        callback: (GrantOutcome) -> Unit,
    ) {
        enqueueMutation(
            uuid,
            onFailure = { onMain { callback(GrantOutcome(GrantResult.FAILED)) } },
        ) { done ->
            mutateNow(uuid, payload) { outcome ->
                done()
                callback(outcome)
            }
        }
    }

    private fun mutateNow(
        uuid: UUID,
        payload: VoucherPayload,
        callback: (GrantOutcome) -> Unit,
    ) {
        luckPerms.userManager.loadUser(uuid).whenComplete { user, loadFailure ->
            if (loadFailure != null || user == null) {
                onMain { callback(GrantOutcome(GrantResult.FAILED)) }
                return@whenComplete
            }
            val now = Instant.now()
            val decision = BoostStacking.decide(
                active = decode(user),
                payload = payload,
                now = now,
                maximumStackedDuration = settings().maximumStackedBoostDuration,
            )
            if (decision !is BoostApplicationDecision.Stack) {
                onMain { callback(decision.outcome()) }
                return@whenComplete
            }
            val replacedNodes = nodesForInstances(user, decision.replacedInstanceIds)
            val boostNodes = runCatching {
                val expiry = now.plus(decision.totalRemaining)
                payload.jobs.map { scope ->
                    nodeFactory.create(
                        BoostNodeCodec.encode(payload.type, payload.multiplierBasisPoints, scope, payload.voucherId),
                        expiry,
                    )
                }
            }.getOrElse {
                onMain { callback(GrantOutcome(GrantResult.FAILED)) }
                return@whenComplete
            }
            val removed = mutableListOf<Node>()
            replacedNodes.forEach { node ->
                if (!user.data().remove(node).wasSuccessful()) {
                    restore(user, removed)
                    onMain { callback(GrantOutcome(GrantResult.FAILED)) }
                    return@whenComplete
                }
                removed += node
            }
            val added = mutableListOf<Node>()
            val save = runCatching {
                boostNodes.forEach { node ->
                    require(user.data().add(node).wasSuccessful()) { "Boost node was not added" }
                    added += node
                }
                luckPerms.userManager.saveUser(user)
            }.getOrElse {
                rollbackMutation(user, added, removed)
                onMain { callback(GrantOutcome(GrantResult.FAILED)) }
                return@whenComplete
            }
            save.whenComplete { _, saveFailure ->
                if (saveFailure != null) {
                    rollbackMutation(user, added, removed)
                }
                cache.remove(uuid)
                onMain {
                    callback(
                        if (saveFailure == null) GrantOutcome(GrantResult.GRANTED, decision.totalRemaining)
                        else GrantOutcome(GrantResult.FAILED),
                    )
                }
            }
        }
    }

    private fun enqueueMutation(
        uuid: UUID,
        onFailure: (Throwable) -> Unit,
        operation: (() -> Unit) -> Unit,
    ) {
        val mutation = QueuedMutation(operation, onFailure)
        val start = synchronized(mutationLock) {
            mutationQueues.getOrPut(uuid, ::ArrayDeque).let { queue ->
                queue.addLast(mutation)
                queue.size == 1
            }
        }
        if (start) runMutation(uuid, mutation)
    }

    private fun runMutation(uuid: UUID, mutation: QueuedMutation) {
        val completed = AtomicBoolean()
        val done = {
            if (completed.compareAndSet(false, true)) completeMutation(uuid)
        }
        runCatching { mutation.operation(done) }.onFailure { failure ->
            if (completed.compareAndSet(false, true)) {
                completeMutation(uuid)
                mutation.onFailure(failure)
            } else {
                logFailure("Serialized boost mutation failed after completion", failure)
            }
        }
    }

    private fun completeMutation(uuid: UUID) {
        val next = synchronized(mutationLock) {
            val queue = mutationQueues[uuid] ?: return
            queue.removeFirst()
            if (queue.isEmpty()) {
                mutationQueues.remove(uuid)
                null
            } else {
                queue.first()
            }
        }
        if (next != null) runMutation(uuid, next)
    }

    private fun BoostApplicationDecision.outcome(): GrantOutcome = when (this) {
        is BoostApplicationDecision.Stack -> GrantOutcome(GrantResult.GRANTED, totalRemaining)
        is BoostApplicationDecision.TypeConflict -> GrantOutcome(GrantResult.TYPE_CONFLICT, remaining)
        is BoostApplicationDecision.EffectConflict -> GrantOutcome(GrantResult.EFFECT_CONFLICT, remaining)
        BoostApplicationDecision.LimitExceeded -> GrantOutcome(GrantResult.STACK_LIMIT)
    }

    // The skill permission is a companion of one XP instance, never a separate grant.
    private fun nodesForInstances(user: User, ids: Set<UUID>, replaceMastery: Boolean = false): List<Node> {
        if (ids.isEmpty() && !replaceMastery) return emptyList()
        val permissions = user.getNodes(NodeType.PERMISSION)
        val selected = permissions.filter { BoostNodeCodec.decode(it.permission)?.instanceId in ids }
        val mastery = permissions.firstOrNull {
            it.permission == BoostNodeCodec.MASTERY_PERMISSION && it.value && it.hasExpiry() && it.contexts.isEmpty
        } ?: return selected
        // The fixed permission key may outlive its expiry in the loaded LuckPerms user.
        if (replaceMastery && mastery.hasExpired()) return selected + mastery
        val paired = selected.any { permission ->
            val job = BoostNodeCodec.decode(permission.permission)
            permission.expiry == mastery.expiry && job != null &&
                hasMasteryTerms(job.type, job.multiplierBasisPoints, setOf(job.scope))
        }
        return if (paired) selected + mastery else selected
    }

    private fun decode(user: User): List<BoostInstance> {
        data class Key(val id: UUID, val type: BoostType, val multiplier: Int, val expiry: Instant)
        val grouped = linkedMapOf<Key, MutableSet<String>>()
        var masteryExpiry: Instant? = null
        user.getNodes(NodeType.PERMISSION).asSequence()
            .filter { it.value && it.hasExpiry() && !it.hasExpired() }
            .forEach { permission ->
                val expiry = permission.expiry ?: return@forEach
                if (permission.permission == BoostNodeCodec.MASTERY_PERMISSION && permission.contexts.isEmpty) masteryExpiry = expiry
                val decoded = BoostNodeCodec.decode(permission.permission) ?: return@forEach
                val key = Key(decoded.instanceId, decoded.type, decoded.multiplierBasisPoints, expiry)
                grouped.getOrPut(key, ::linkedSetOf).add(decoded.scope)
            }
        return grouped.map { (key, scopes) ->
            val mastery = key.expiry == masteryExpiry && hasMasteryTerms(key.type, key.multiplier, scopes)
            BoostInstance(key.id, key.type, key.multiplier, scopes, key.expiry, mastery)
        }.sortedBy(BoostInstance::expiresAt)
    }

    private fun rollback(user: User, nodes: Collection<Node>): Boolean {
        var complete = true
        nodes.forEach { node ->
            runCatching { require(user.data().remove(node).wasSuccessful()) { "node was not present" } }
                .onFailure {
                    complete = false
                    plugin.logger.warning("Could not roll back an unsaved ArcEcoJobs node: ${it.message}")
                }
        }
        return complete
    }

    private fun rollbackMutation(user: User, added: Collection<Node>, removed: Collection<Node>): Boolean =
        rollback(user, added).and(restore(user, removed))

    private fun restore(user: User, nodes: Collection<Node>): Boolean {
        var complete = true
        nodes.forEach { node ->
            runCatching { require(user.data().add(node).wasSuccessful()) { "node was not restored" } }
                .onFailure {
                    complete = false
                    plugin.logger.severe("Could not restore an ArcEcoJobs node after a failed save: ${it.message}")
                }
        }
        return complete
    }

    private fun onMain(block: () -> Unit) {
        if (!plugin.isEnabled) return
        plugin.server.scheduler.runTask(plugin, Runnable(block))
    }

    private fun logFailure(message: String, failure: Throwable?) {
        if (failure == null) plugin.logger.severe(message) else plugin.logger.log(Level.SEVERE, message, failure)
    }

    companion object {
        private const val LP_OPERATION_TIMEOUT_SECONDS = 15L
        private val INSTANCE_SELECTOR = Regex("(?:[0-9a-f]{8}|[0-9a-f]{8}-[0-9a-f]{4}-[1-5][0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12})")
    }
}
