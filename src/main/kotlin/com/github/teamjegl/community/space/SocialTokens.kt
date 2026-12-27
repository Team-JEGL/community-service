package com.github.teamjegl.community.space

import com.nimbusds.jose.JWSAlgorithm
import com.nimbusds.jose.JWSHeader
import com.nimbusds.jose.crypto.RSASSASigner
import com.nimbusds.jose.jwk.RSAKey
import com.nimbusds.jwt.JWTClaimsSet
import com.nimbusds.jwt.SignedJWT
import org.springframework.beans.factory.annotation.Value
import org.springframework.stereotype.Component
import tools.jackson.databind.json.JsonMapper
import java.net.URLEncoder
import java.net.http.HttpRequest
import java.time.Clock
import java.time.Instant
import java.util.Date
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit

/**
 * Service tokens for social-service, issued by auth-service with client_credentials and private_key_jwt.
 * Only one token request runs at a time. Callers share its result, and an expired token is never reused.
 */
@Component
class SocialTokens(
    private val http: SocialHttp,
    private val mapper: JsonMapper,
    @Value("\${community.social.token-url:}") private val tokenUrl: String,
    @Value("\${community.social.client-id:svc-community}") private val clientId: String,
    @Value("\${community.social.client-secret:}") private val clientSecret: String,
    private val clock: Clock = Clock.systemUTC(),
) {
    class Token(
        val value: String,
        val refreshAt: Instant,
    )

    private val lock = Any()
    private var cached: Token? = null
    private var pending: CompletableFuture<Token>? = null

    /** Drops [token] unless a newer one has already replaced it. */
    fun reject(token: Token) =
        synchronized(lock) {
            if (cached === token) cached = null
        }

    fun current(deadline: Long): Token {
        val issuing =
            synchronized(lock) {
                cached?.takeIf { clock.instant() < it.refreshAt }?.let { return it }
                pending ?: CompletableFuture<Token>().also {
                    pending = it
                    Thread.startVirtualThread { complete(it) }
                }
            }
        return issuing.get(deadline - System.nanoTime(), TimeUnit.NANOSECONDS)
    }

    /** Runs apart from the callers, so one caller giving up does not fail the others. */
    private fun complete(issuing: CompletableFuture<Token>) {
        val result = runCatching { issue(System.nanoTime() + SocialHttp.timeout.toNanos()) }
        synchronized(lock) {
            cached = result.getOrNull()
            pending = null
        }
        result.fold(issuing::complete, issuing::completeExceptionally)
    }

    private fun issue(deadline: Long): Token {
        val uri = http.tokenEndpoint(tokenUrl)
        if (clientId.isBlank() || clientSecret.isBlank()) throw SocialConfigurationException()
        val now = clock.instant()
        val form =
            mapOf(
                "grant_type" to "client_credentials",
                "scope" to SCOPE,
                "client_id" to clientId,
                "client_assertion_type" to "urn:ietf:params:oauth:client-assertion-type:jwt-bearer",
                "client_assertion" to assertion(now),
            ).entries.joinToString("&") { (name, value) -> "$name=${URLEncoder.encode(value, Charsets.UTF_8)}" }
        val request =
            HttpRequest
                .newBuilder(uri)
                .header("Accept", "application/json")
                .header("Content-Type", "application/x-www-form-urlencoded")
                .POST(HttpRequest.BodyPublishers.ofString(form))
        val root = mapper.readTree(http.send(request, deadline))
        require(root.required("token_type").stringValue().equals("Bearer", ignoreCase = true))
        require(!root.has("scope") || root.required("scope").stringValue() == SCOPE)
        val value = root.required("access_token").stringValue()
        require(bearer.matches(value))
        val expiry = root.required("expires_in")
        require(expiry.isIntegralNumber && expiry.canConvertToLong() && expiry.longValue() > 0)
        val seconds = expiry.longValue()
        return Token(value, now.plusSeconds(seconds - minOf(60L, seconds / 2)))
    }

    private fun assertion(now: Instant): String {
        val key = RSAKey.parse(clientSecret)
        if (key.keyID.isNullOrBlank()) throw SocialConfigurationException()
        val claims =
            JWTClaimsSet
                .Builder()
                .issuer(clientId)
                .subject(clientId)
                .audience(tokenUrl)
                .issueTime(Date.from(now))
                .expirationTime(Date.from(now.plusSeconds(60)))
                .jwtID(UUID.randomUUID().toString())
                .build()
        val header = JWSHeader.Builder(JWSAlgorithm.RS256).keyID(key.keyID).build()
        return SignedJWT(header, claims).apply { sign(RSASSASigner(key)) }.serialize()
    }

    private companion object {
        const val SCOPE = "social.relationship.internal:read"
        val bearer = Regex("[A-Za-z0-9._~+/-]+=*")
    }
}
