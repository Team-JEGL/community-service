package com.github.teamjegl.community.space

import org.springframework.beans.factory.annotation.Value
import org.springframework.stereotype.Component
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

/** Messages stay empty: only the status or the exception type may reach the logs. */
class SocialStatusException(
    val status: Int,
) : RuntimeException()

class SocialConfigurationException : RuntimeException()

/** HTTP calls to social-service and to the token endpoint. Redirects are never followed. */
@Component
class SocialHttp(
    @Value("\${community.social.http-hosts:}") private val httpHosts: List<String>,
) {
    private val client =
        HttpClient
            .newBuilder()
            .connectTimeout(timeout)
            .followRedirects(HttpClient.Redirect.NEVER)
            .build()

    init {
        require(httpHosts.all(hostName::matches)) {
            "community.social.http-hosts must list exact host names without scheme, port or wildcard"
        }
    }

    /** Plain HTTP is limited to 127.0.0.1 and the hosts listed for social-service. */
    fun socialEndpoint(
        base: String,
        path: String,
    ): URI = endpoint(base.trimEnd('/') + path, httpHosts)

    /** The host list does not apply here, because it was approved for the social-service address only. */
    fun tokenEndpoint(url: String): URI = endpoint(url, emptyList())

    private fun endpoint(
        url: String,
        plainHosts: List<String>,
    ): URI {
        val uri = runCatching { URI.create(url) }.getOrNull() ?: throw SocialConfigurationException()
        val secure = uri.scheme == "https" || (uri.scheme == "http" && (uri.host == LOOPBACK || uri.host in plainHosts))
        val plain = uri.rawUserInfo == null && uri.rawQuery == null && uri.rawFragment == null
        if (uri.host == null || !secure || !plain) throw SocialConfigurationException()
        return uri
    }

    /** Applies [deadline] to the whole exchange, including the response body. */
    fun send(
        request: HttpRequest.Builder,
        deadline: Long,
    ): ByteArray {
        val remaining = Duration.ofNanos(deadline - System.nanoTime())
        if (!remaining.isPositive) throw TimeoutException()
        val handler = HttpResponse.BodyHandlers.limiting(HttpResponse.BodyHandlers.ofByteArray(), MAX_RESPONSE_BYTES)
        val future = client.sendAsync(request.timeout(remaining).build(), handler)
        val response =
            try {
                future.get(remaining.toNanos(), TimeUnit.NANOSECONDS)
            } finally {
                if (!future.isDone) future.cancel(true)
            }
        val ok = 200
        if (response.statusCode() != ok) throw SocialStatusException(response.statusCode())
        return response.body()
    }

    companion object {
        val timeout: Duration = Duration.ofSeconds(2)
        private const val LOOPBACK = "127.0.0.1"
        private const val MAX_RESPONSE_BYTES = 65536L
        private val hostName = Regex("[A-Za-z0-9]([A-Za-z0-9.-]*[A-Za-z0-9])?")
    }
}
