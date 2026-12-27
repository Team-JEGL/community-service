package com.github.teamjegl.community.space

import org.slf4j.LoggerFactory
import org.springframework.beans.factory.annotation.Value
import org.springframework.stereotype.Component
import tools.jackson.databind.json.JsonMapper
import java.net.http.HttpRequest
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit

@Component
class SocialLookup(
    private val mapper: JsonMapper,
    private val http: SocialHttp,
    private val tokens: SocialTokens,
    @Value("\${community.social.base-url:}") private val base: String,
) {
    private val failures = SocialFailureLog()

    fun verify(
        viewer: UUID,
        target: UUID,
        missing: CommunityFailure,
    ) {
        val visible = lookup(viewer, listOf(target)) ?: throw CommunityFailure(503, "DEPENDENCY_UNAVAILABLE")
        if (target !in visible) throw missing
    }

    fun deadline() = System.nanoTime() + SocialHttp.timeout.toNanos()

    fun visible(
        viewer: UUID,
        targets: List<UUID>,
        deadline: Long,
    ): Set<UUID>? = if (targets.isEmpty()) emptySet() else lookup(viewer, targets.distinct(), deadline)?.toSet()

    private fun lookup(
        viewer: UUID,
        targets: List<UUID>,
        deadline: Long = deadline(),
    ): List<UUID>? {
        var stage = "lookup"
        return runCatching {
            val uri = http.socialEndpoint(base, "/api/v1/internal/relationships/lookup")
            val body = mapper.writeValueAsBytes(mapOf("viewerId" to viewer, "authorIds" to targets))
            val request =
                HttpRequest
                    .newBuilder(uri)
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofByteArray(body))
            val response =
                authorized(deadline, { stage = it }) { token ->
                    http.send(request.setHeader("Authorization", "Bearer $token"), deadline)
                }
            unblocked(response, targets)
        }.onFailure {
            if (it is InterruptedException) Thread.currentThread().interrupt()
            failures.record(stage, it)
        }.getOrNull()
    }

    /** A 401 discards the token. The call is repeated once with a new one, within the same deadline. */
    private fun authorized(
        deadline: Long,
        enter: (String) -> Unit,
        call: (String) -> ByteArray,
    ): ByteArray {
        var retry = true
        while (true) {
            enter("token")
            val token = tokens.current(deadline)
            enter("lookup")
            try {
                return call(token.value)
            } catch (failure: SocialStatusException) {
                if (failure.status != 401) throw failure
                tokens.reject(token)
                if (!retry) throw failure
                retry = false
            }
        }
    }

    private fun unblocked(
        response: ByteArray,
        targets: List<UUID>,
    ): List<UUID> {
        val items = mapper.readTree(response).required("items")
        require(items.isArray && items.size() == targets.size)
        return targets.filterIndexed { index, id ->
            val item = items[index]
            require(
                item.required("authorId").stringValue() == id.toString() &&
                    item.required("following").isBoolean,
            )
            val blocked = item.required("blocked")
            require(blocked.isBoolean)
            !blocked.booleanValue()
        }
    }
}

/**
 * Logs the status or exception type only, because messages can contain tokens, user IDs or response bodies.
 * Each kind of failure is logged at most once a minute with the number of failures left out since then.
 */
internal class SocialFailureLog(
    private val nanoTime: () -> Long = System::nanoTime,
) {
    private class Entry(
        val loggedAt: Long,
        val suppressed: Int,
    )

    private val logger = LoggerFactory.getLogger(SocialLookup::class.java)
    private val entries = ConcurrentHashMap<String, Entry>()

    fun record(
        stage: String,
        failure: Throwable,
    ) {
        val cause = generateSequence(failure) { (it as? ExecutionException)?.cause }.last()
        val reason = if (cause is SocialStatusException) "HTTP ${cause.status}" else cause.javaClass.simpleName
        val now = nanoTime()
        entries.compute("$stage $reason") { _, last ->
            if (last != null && now - last.loggedAt < interval) {
                Entry(last.loggedAt, last.suppressed + 1)
            } else {
                logger.warn("Social {} failed: {} (suppressed={})", stage, reason, last?.suppressed ?: 0)
                Entry(now, 0)
            }
        }
    }

    private companion object {
        val interval = TimeUnit.MINUTES.toNanos(1)
    }
}
