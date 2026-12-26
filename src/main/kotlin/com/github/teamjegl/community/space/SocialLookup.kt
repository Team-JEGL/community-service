package com.github.teamjegl.community.space

import org.springframework.beans.factory.annotation.Value
import org.springframework.stereotype.Component
import tools.jackson.databind.json.JsonMapper
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration
import java.util.UUID

@Component
class SocialLookup(
    private val mapper: JsonMapper,
    @Value("\${community.social.base-url:}") private val base: String,
    @Value("\${community.social.token:}") private val token: String,
) {
    private val timeout = Duration.ofSeconds(2)
    private val client = HttpClient.newBuilder().connectTimeout(timeout).build()

    fun verify(
        viewer: UUID,
        target: UUID,
        missing: CommunityFailure,
    ) {
        val visible = lookup(viewer, listOf(target)) ?: throw CommunityFailure(503, "DEPENDENCY_UNAVAILABLE")
        if (target !in visible) throw missing
    }

    fun deadline() = System.nanoTime() + timeout.toNanos()

    fun visible(
        viewer: UUID,
        targets: List<UUID>,
        deadline: Long,
    ): Set<UUID>? = if (targets.isEmpty()) emptySet() else lookup(viewer, targets.distinct(), deadline)?.toSet()

    private fun send(
        request: HttpRequest,
        deadline: Long,
    ): HttpResponse<ByteArray> {
        val maxBytes = 65536L
        val handler = HttpResponse.BodyHandlers.limiting(HttpResponse.BodyHandlers.ofByteArray(), maxBytes)
        val future = client.sendAsync(request, handler)
        return try {
            future.get(deadline - System.nanoTime(), java.util.concurrent.TimeUnit.NANOSECONDS)
        } finally {
            if (!future.isDone) future.cancel(true)
        }
    }

    private fun lookup(
        viewer: UUID,
        targets: List<UUID>,
        deadline: Long = deadline(),
    ): List<UUID>? =
        runCatching {
            require(token.isNotBlank() && base.isNotBlank())
            val uri = URI.create("$base/api/v1/internal/relationships/lookup")
            require(uri.scheme == "https" || (uri.scheme == "http" && uri.host == "127.0.0.1"))
            val body = mapper.writeValueAsBytes(mapOf("viewerId" to viewer, "authorIds" to targets))
            val request =
                HttpRequest
                    .newBuilder(uri)
                    .timeout(Duration.ofNanos(deadline - System.nanoTime()))
                    .header("Authorization", "Bearer $token")
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofByteArray(body))
                    .build()
            val response = send(request, deadline)
            val ok = 200
            require(response.statusCode() == ok)
            val items = mapper.readTree(response.body()).required("items")
            require(items.isArray && items.size() == targets.size)
            targets.filterIndexed { index, id ->
                val item = items[index]
                require(
                    item.required("authorId").stringValue() == id.toString() &&
                        item.required("following").isBoolean,
                )
                val blocked = item.required("blocked")
                require(blocked.isBoolean)
                !blocked.booleanValue()
            }
        }.getOrNull()
}
