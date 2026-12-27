package com.github.teamjegl.community

import com.github.teamjegl.common.core.UuidV7Generator
import com.github.teamjegl.community.space.SpaceRole
import org.assertj.core.api.Assertions.assertThat
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.web.server.LocalServerPort
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import org.testcontainers.postgresql.PostgreSQLContainer
import org.testcontainers.utility.DockerImageName
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration
import java.util.UUID

/** One PostgreSQL container for the whole test JVM. */
object TestDatabase {
    // Same image as the infrastructure repository's compose.data.yaml.
    private val image =
        DockerImageName
            .parse("postgres:19.0@sha256:4ea94de574c17f0372722806c949757050fbb1cd7648410fe45d6bba275cc00e")
            .asCompatibleSubstituteFor("postgres")

    val postgres: PostgreSQLContainer by lazy { PostgreSQLContainer(image).apply { start() } }
}

data class ApiResponse(
    val status: Int,
    val body: JsonNode?,
    val etag: String?,
    val location: String?,
) {
    fun text(pointer: String): String? = body?.at(pointer)?.stringValue(null)

    val code: String? get() = text("/code")
}

/** Runs the application over HTTP. Every response is checked against the OpenAPI contract. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
abstract class CommunityApiTest {
    @Autowired
    protected lateinit var db: JdbcClient

    @Autowired
    private lateinit var mapper: JsonMapper

    @LocalServerPort
    protected var port: Int = 0

    protected fun newId(): UUID = ids.next()

    @Suppress("LongParameterList")
    protected fun call(
        operationId: String,
        method: String,
        path: String,
        user: UUID,
        body: String? = null,
        headers: Map<String, String> = emptyMap(),
        declared: Boolean = true,
    ): ApiResponse {
        val token = MockIssuer.token(user.toString(), "community.space:read community.space:write")
        val contentType =
            if (method == "PATCH" && "/members/" !in path) "application/merge-patch+json" else "application/json"
        val all = mapOf("Authorization" to "Bearer $token", "Content-Type" to contentType) + headers
        val response = send(method, path, body, all)
        if (declared) {
            assertThat(OpenApiContract.errors(operationId, response.statusCode(), response.body()))
                .describedAs("$operationId ${response.statusCode()} ${response.body()}")
                .isEmpty()
        }
        return ApiResponse(
            response.statusCode(),
            response.body().takeIf { it.isNotEmpty() }?.let(mapper::readTree),
            response.headers().firstValue("ETag").orElse(null),
            response.headers().firstValue("Location").orElse(null),
        )
    }

    protected fun send(
        method: String,
        path: String,
        body: String?,
        headers: Map<String, String>,
    ): HttpResponse<String> {
        val publisher = body?.let(HttpRequest.BodyPublishers::ofString) ?: HttpRequest.BodyPublishers.noBody()
        val request = HttpRequest.newBuilder(URI("http://127.0.0.1:$port$path")).timeout(Duration.ofSeconds(20))
        headers.forEach(request::header)
        return client.send(request.method(method, publisher).build(), HttpResponse.BodyHandlers.ofString())
    }

    protected fun open(
        user: UUID,
        body: String = openingBody(),
        key: UUID = newId(),
    ) = call(
        "requestSpaceOpening",
        "POST",
        "/api/v1/space-openings",
        user,
        body,
        mapOf("Idempotency-Key" to key.toString()),
    )

    /** Opens a CREW and returns its ID. */
    protected fun crew(
        owner: UUID,
        body: String = openingBody(),
    ): UUID {
        val opening = open(owner, body)
        assertThat(opening.status).isEqualTo(201)
        return UUID.fromString(opening.text("/spaceId"))
    }

    /** Joining belongs to C2, so tests add members in the database. */
    protected fun member(
        spaceId: UUID,
        role: SpaceRole = SpaceRole.MEMBER,
        user: UUID = newId(),
    ): UUID {
        db
            .sql(
                """
                INSERT INTO space_membership (space_id, user_id, role, joined_via, joined_at)
                VALUES (:spaceId, :user, :role, 'JOIN_REQUEST', now())
                """.trimIndent(),
            ).param("spaceId", spaceId)
            .param("user", user)
            .param("role", role.name)
            .update()
        return user
    }

    /** Channels only open in phase 2. The contract tests seed them. */
    protected fun channel(owner: UUID): UUID {
        val id = newId()
        db
            .sql(
                """
                INSERT INTO community_space (
                    space_id, type, parent_id, root_channel_id, owner_id, status, name, temporary, join_policy,
                    discovery_policy, policy_updated_by, policy_updated_at, created_at, updated_at
                ) SELECT :id, 'CHANNEL', :parent, :id, :owner, 'ACTIVE', 'Channel', false, 'INVITATION_ONLY',
                         'C1P04_DISCOVERY_A', policy_updated_by, now(), now(), now()
                FROM community_space WHERE type = 'GLOBAL'
                """.trimIndent(),
            ).param("id", id)
            .param("parent", UUID.fromString(GLOBAL))
            .param("owner", owner)
            .update()
        member(id, SpaceRole.OWNER, owner)
        return id
    }

    /** Outbox events of a space in publication order, each checked against its contract. */
    protected fun events(spaceId: UUID): List<JsonNode> =
        db
            .sql("SELECT topic, payload FROM community_outbox WHERE partition_key = :id ORDER BY sequence_number")
            .param("id", spaceId)
            .query { row, _ -> row.getString("topic") to row.getString("payload") }
            .list()
            .map { (topic, payload) ->
                val event = mapper.readTree(payload)
                val type = event["type"].stringValue()
                assertThat(EventContract.errors(type, payload)).describedAs(payload).isEmpty()
                assertThat(topic).isEqualTo(EventContract.schema(type).path("x-topic").asText())
                event
            }

    protected fun openingBody(
        type: String = "CREW",
        parent: String = GLOBAL,
        method: String = "PERMISSION",
        extra: String = "",
        policy: String = DEFAULT_POLICY,
    ) = """{"type":"$type","parentId":"$parent","name":"Weekend hikers","method":"$method",$extra
        "initialPolicy":$policy}"""

    companion object {
        const val GLOBAL = "01a22161-fe80-7000-8000-00000000f000"
        const val SYSTEM = "01a22161-fe80-7000-8000-000000005e01"
        const val MAX_CREWS = 3
        const val MAX_MEMBERS = 50
        const val DEFAULT_MEMBERS = 20
        private const val DEFAULT_POLICY =
            """{"joinPolicy":"APPROVAL_REQUIRED","memberLimit":30,"discoveryPolicy":"C1P04_DISCOVERY_A"}"""
        private val client = HttpClient.newHttpClient()
        private val ids = UuidV7Generator()

        @JvmStatic
        @DynamicPropertySource
        fun properties(registry: DynamicPropertyRegistry) {
            registry.add("spring.datasource.url") { TestDatabase.postgres.jdbcUrl }
            registry.add("spring.datasource.username") { TestDatabase.postgres.username }
            registry.add("spring.datasource.password") { TestDatabase.postgres.password }
            registry.add("community.security.issuer", MockIssuer::issuer)
            registry.add("community.security.jwk-set-uri", MockIssuer::jwks)
            registry.add("community.kafka.enabled") { false }
            registry.add("community.social.base-url") { MockSocial.url }
            registry.add("community.social.token-url") { "${MockSocial.url}/oauth2/token" }
            registry.add("community.social.client-secret") { MockSocial.clientSecret }
            registry.add("community.schedule.enabled") { false }
            registry.add("community.global-space-id") { GLOBAL }
            registry.add("community.system-principal-id") { SYSTEM }
            registry.add("community.crew.max-open-per-user") { MAX_CREWS }
            registry.add("community.space.member-limit.max") { MAX_MEMBERS }
            registry.add("community.space.member-limit.default") { DEFAULT_MEMBERS }
        }
    }
}
