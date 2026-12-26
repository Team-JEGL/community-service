package com.github.teamjegl.community

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import java.net.http.HttpResponse
import java.time.Instant

class SecurityApiTest : CommunityApiTest() {
    private val user = newId().toString()
    private val read = "community.space:read"

    @Test
    fun `health is public and nothing else is`() {
        assertThat(send("GET", "/actuator/health/readiness", null, emptyMap()).statusCode()).isEqualTo(200)
        assertThat(send("GET", "/actuator/health", null, emptyMap()).body()).doesNotContain("components")
        val response = send("GET", "/api/v1/me/spaces", null, emptyMap())
        assertThat(response.statusCode()).isEqualTo(401)
        assertThat(response.headers().firstValue("WWW-Authenticate")).contains("Bearer")
        assertThat(OpenApiContract.errors("listMySpaces", 401, response.body())).isEmpty()
        assertThat(send("GET", "/actuator/env", null, emptyMap()).statusCode()).isEqualTo(401)
    }

    @Test
    fun `invalid tokens are rejected`() {
        val now = Instant.now().epochSecond
        val tokens =
            listOf(
                "garbage",
                MockIssuer.token(user, read, wrongSignature = true),
                MockIssuer.token(user, read, overrides = mapOf("aud" to "social-service")),
                MockIssuer.token(user, read, overrides = mapOf("iss" to "https://other.invalid")),
                MockIssuer.token(user, read, overrides = mapOf("iat" to now - 700, "exp" to now - 100)),
                MockIssuer.token(user, read, overrides = mapOf("exp" to now + 3600)),
                MockIssuer.token(user, read, overrides = mapOf("jti" to "")),
            )
        assertThat(tokens.map { mySpaces(it).statusCode() }).containsOnly(401)
        assertThat(mySpaces(MockIssuer.token(user, read)).statusCode()).isEqualTo(200)
    }

    @Test
    fun `each method needs its own scope`() {
        val readOnly = MockIssuer.token(user, read)
        val writeOnly = MockIssuer.token(user, "community.space:write")
        val denied = send("POST", "/api/v1/space-openings", openingBody(), json(readOnly))
        assertThat(denied.statusCode()).isEqualTo(403)
        assertThat(denied.body()).contains("AUTH_INSUFFICIENT_SCOPE")
        assertThat(denied.headers().firstValue("WWW-Authenticate").orElse("")).contains("community.space:write")
        assertThat(mySpaces(writeOnly).statusCode()).isEqualTo(403)
    }

    @Test
    fun `service and admin scopes open nothing in C1`() {
        val id = crew(newId())
        val scopes = "$read community.membership:read community.access:check community.space:admin"
        val service = MockIssuer.token("svc-challenge", scopes, user = false)
        val admin = MockIssuer.token(user, scopes)
        assertThat(mySpaces(service).statusCode()).isEqualTo(403)
        val membership = "/api/v1/spaces/$id/members/$user"
        assertThat(send("GET", membership, null, json(service)).statusCode()).isEqualTo(403)
        assertThat(send("GET", "/api/v1/spaces/$id", null, json(admin)).statusCode()).isEqualTo(404)
    }

    @Test
    fun `paths of C2 and phase 2 stay closed`() {
        val token = MockIssuer.token(user, "$read community.space:write community.access:check community.space:admin")
        val paths =
            listOf(
                "GET" to "/api/v1/spaces/$GLOBAL/children",
                "GET" to "/api/v1/spaces/$GLOBAL/external-bindings",
                "POST" to "/api/v1/spaces/$GLOBAL/join-requests",
                "POST" to "/api/v1/spaces/$GLOBAL/invitations",
                "GET" to "/api/v1/me/space-invitations",
                "POST" to "/api/v1/access-decisions",
                "POST" to "/api/v1/admin/spaces/$GLOBAL/status-transitions",
            )
        assertThat(paths.map { (method, path) -> send(method, path, "{}", json(token)).statusCode() }).containsOnly(403)
    }

    @Test
    fun `transport errors use the problem format`() {
        val token = MockIssuer.token(user, "$read community.space:write")
        val wrongType = send("PATCH", "/api/v1/spaces/$GLOBAL", "{}", json(token))
        assertThat(wrongType.statusCode()).isEqualTo(415)
        assertThat(wrongType.body()).contains("UNSUPPORTED_MEDIA_TYPE")
        val badId = send("GET", "/api/v1/spaces/1", null, json(token) + ("traceparent" to TRACEPARENT))
        assertThat(badId.statusCode()).isEqualTo(400)
        assertThat(badId.body()).contains(TRACEPARENT.substring(3, 35))
    }

    private fun mySpaces(token: String): HttpResponse<String> = send("GET", "/api/v1/me/spaces", null, json(token))

    private fun json(token: String) = mapOf("Authorization" to "Bearer $token", "Content-Type" to "application/json")

    private companion object {
        const val TRACEPARENT = "00-4bf92f3577b34da6a3ce929d0e0e4736-00f067aa0ba902b7-01"
    }
}
