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

    fun visible(
        viewer: UUID,
        targets: List<UUID>,
    ) = targets
        .distinct()
        .chunked(100)
        .flatMap { lookup(viewer, it).orEmpty() }
        .toSet()

    private fun lookup(
        viewer: UUID,
        targets: List<UUID>,
    ): List<UUID>? =
        runCatching {
            require(token.isNotBlank() && base.isNotBlank())
            val uri = URI.create("$base/api/v1/internal/relationships/lookup")
            require(uri.scheme == "https" || (uri.scheme == "http" && uri.host == "127.0.0.1"))
            val body = mapper.writeValueAsBytes(mapOf("viewerId" to viewer, "authorIds" to targets))
            val request =
                HttpRequest
                    .newBuilder(uri)
                    .timeout(timeout)
                    .header("Authorization", "Bearer $token")
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofByteArray(body))
                    .build()
            val response = client.send(request, HttpResponse.BodyHandlers.ofByteArray())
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
