package com.github.teamjegl.community

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import java.util.UUID

class OperationsApiTest : CommunityApiTest() {
    private val owner = newId()
    private val admin = newId()
    private val service = MockIssuer.token("svc-test", "community.access:check", user = false)
    private val operator =
        MockIssuer.token(admin.toString(), "community.space:admin", overrides = mapOf("roles" to listOf("ADMIN")))
    private val headers = mapOf("Authorization" to "Bearer $operator", "Idempotency-Key" to newId().toString())

    private fun decide(
        space: String,
        user: UUID,
        action: String = "SPACE_VIEW",
        type: String = "space",
    ) = call(
        "decideSpaceAccess",
        "POST",
        "/api/v1/access-decisions",
        user,
        """{"spaceRef":{"namespace":"community","type":"$type","id":"$space"},"userId":"$user","action":"$action"}""",
        mapOf("Authorization" to "Bearer $service"),
    )

    @Test
    fun `access decisions use current role and reject group aliases for GLOBAL`() {
        val space = crew(owner)
        val user = member(space)
        assertThat(decide(GLOBAL, user).text("/reasonCode")).isEqualTo("GLOBAL_DEFAULT")
        assertThat(decide(GLOBAL, user, type = "group").text("/reasonCode")).isEqualTo("SPACE_NOT_FOUND")
        assertThat(decide(space.toString(), admin).text("/reasonCode")).isEqualTo("NOT_MEMBER")
        assertThat(decide(space.toString(), user, "SPACE_CLOSE").text("/reasonCode")).isEqualTo("PERMISSION_MISSING")
        assertThat(decide(space.toString(), owner, "SPACE_CLOSE", "group").text("/reasonCode"))
            .isEqualTo("MEMBER_PERMITTED")
        assertThat(call("removeSpaceMember", "DELETE", "/api/v1/spaces/$space/members/$user", owner).status)
            .isEqualTo(204)
        assertThat(decide(space.toString(), user).text("/decision")).isEqualTo("DENY")
    }

    @Test
    fun `admin audit is single redacted correlated and cannot confer membership`() {
        val space = crew(owner)
        val path = "/api/v1/admin/spaces/$space/status-transitions"
        val body = """{"targetStatus":"CLOSED","reason":"private explanation"}"""
        assertThat(call("adminChangeSpaceStatus", "POST", path, owner, body).status).isEqualTo(403)
        assertThat(call("adminChangeSpaceStatus", "POST", path, admin, "{}", headers).status).isEqualTo(400)
        repeat(2) {
            assertThat(call("adminChangeSpaceStatus", "POST", path, admin, body, headers).status).isEqualTo(200)
        }
        val audit =
            db
                .sql("SELECT record::text FROM space_admin_audit WHERE record->'target'->>'id'=?")
                .param(space.toString())
                .query(String::class.java)
                .single()
        val event = events(space).last { it.at("/data/reason").stringValue(null) == "CLOSED_BY_PLATFORM_ADMIN" }
        assertThat(audit)
            .contains(event["id"].stringValue(), admin.toString(), "ACTIVE", "CLOSED")
            .doesNotContain("private explanation")
        assertThat(decide(space.toString(), owner).text("/reasonCode")).isEqualTo("SPACE_INACTIVE")
    }

    @Test
    fun `last seat serializes immediate joins and rejoining increments version`() {
        val policy = """{"joinPolicy":"OPEN","memberLimit":2,"discoveryPolicy":"C1P04_DISCOVERY_A"}"""
        val space = crew(owner, openingBody(policy = policy))
        val path = "/api/v1/spaces/$space"

        fun join(user: UUID) =
            call(
                "createSpaceJoinRequest",
                "POST",
                "$path/join-requests",
                user,
                headers = mapOf("Idempotency-Key" to newId().toString()),
            )
        val users = List(2) { newId() }
        val results =
            users
                .map {
                    java.util.concurrent.CompletableFuture
                        .supplyAsync { join(it) }
                }.map { it.join() }
        assertThat(results.map { it.status }).containsExactlyInAnyOrder(201, 409)
        val user = users[results.indexOfFirst { it.status == 201 }]
        assertThat(call("removeSpaceMember", "DELETE", "$path/members/$user", user).status).isEqualTo(204)
        assertThat(join(user).text("/status")).isEqualTo("APPROVED")
        assertThat(decide(space.toString(), user).body?.get("membershipVersion")?.intValue()).isEqualTo(2)
        events(space)
    }

    @Test
    fun `audit failure rolls back status event and key`() {
        val space = crew(owner)
        val path = "/api/v1/admin/spaces/$space/status-transitions"
        val body = """{"targetStatus":"CLOSED","reason":"moderation"}"""
        val before = events(space)
        db.sql("ALTER TABLE space_admin_audit ADD CONSTRAINT qa_reject CHECK (false) NOT VALID").update()
        try {
            val failed = call("adminChangeSpaceStatus", "POST", path, admin, body, headers, declared = false)
            assertThat(failed.status).isEqualTo(500)
            assertThat(events(space)).isEqualTo(before)
            assertThat(decide(space.toString(), owner).text("/decision")).isEqualTo("ALLOW")
        } finally {
            db.sql("ALTER TABLE space_admin_audit DROP CONSTRAINT qa_reject").update()
        }
        assertThat(call("adminChangeSpaceStatus", "POST", path, admin, body, headers).status).isEqualTo(200)
    }
}
