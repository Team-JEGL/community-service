package com.github.teamjegl.community

import com.networknt.schema.SchemaRegistry
import com.networknt.schema.SpecificationVersion
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import java.io.File
import java.util.UUID

class AdmissionRegressionTest : CommunityApiTest() {
    private val owner = newId()
    private val user = newId()
    private val mine = "/api/v1/me/space-invitations"

    @org.junit.jupiter.api.BeforeEach
    fun profile() {
        db.sql("INSERT INTO community_profile VALUES (?)").param(user).update()
    }

    private fun key() = mapOf("Idempotency-Key" to newId().toString())

    private fun apply(
        space: UUID,
        who: UUID = user,
    ) = call("createSpaceJoinRequest", "POST", "/api/v1/spaces/$space/join-requests", who, headers = key())

    private fun invite(
        space: UUID,
        who: UUID = user,
        msg: String = "hi",
    ) = call(
        "createSpaceInvitation",
        "POST",
        "/api/v1/spaces/$space/invitations",
        owner,
        "{\"inviteeId\":\"$who\",\"message\":\"$msg\"}",
        key(),
        declared = false,
    )

    private fun close(space: UUID) =
        call(
            "changeSpaceStatus",
            "POST",
            "/api/v1/spaces/$space/status-transitions",
            owner,
            """{"targetStatus":"CLOSED"}""",
            key(),
        )

    private fun leave(
        space: UUID,
        by: UUID,
    ) = call("removeSpaceMember", "DELETE", "/api/v1/spaces/$space/members/$user", by)

    @Test
    fun `audit record matches admin-audit schema`() {
        val space = crew(owner)
        val t =
            MockIssuer.token(newId().toString(), "community.space:admin", overrides = mapOf("roles" to listOf("ADMIN")))
        val r =
            call(
                "adminChangeSpaceStatus",
                "POST",
                "/api/v1/admin/spaces/$space/status-transitions",
                newId(),
                """{"targetStatus":"CLOSED","reason":"x"}""",
                key() + ("Authorization" to "Bearer $t"),
            )
        assertThat(r.status).isEqualTo(200)
        val rec =
            db
                .sql("SELECT record::text FROM space_admin_audit WHERE record->'target'->>'id'=?")
                .param(space.toString())
                .query(String::class.java)
                .single()
        val json =
            com.fasterxml.jackson.databind
                .ObjectMapper()
        val schema =
            SchemaRegistry
                .withDefaultDialect(
                    SpecificationVersion.DRAFT_2020_12,
                ).getSchema(json.readTree(File("src/test/resources/admin-audit-record.schema.json")))
        assertThat(schema.validate(json.readTree(rec)).map { it.toString() }).describedAs(rec).isEmpty()
    }

    @Test
    fun `cancelled request has null decidedBy`() {
        val space = crew(owner)
        val id = apply(space).text("/joinRequestId")
        call("closeSpaceJoinRequest", "DELETE", "/api/v1/spaces/$space/join-requests/$id", user)
        val row = call("listSpaceJoinRequests", "GET", "/api/v1/spaces/$space/join-requests", owner)
        assertThat(row.text("/items/0/status")).isEqualTo("CANCELLED")
        assertThat(row.body!!.at("/items/0/decidedBy").isNull).describedAs(row.body.toString()).isTrue()
    }

    @Test
    fun `null memberLimit still applies server maximum`() {
        val policy = """{"joinPolicy":"OPEN","memberLimit":null,"discoveryPolicy":"C1P04_DISCOVERY_A"}"""
        val space = crew(owner, openingBody(policy = policy))
        repeat(MAX_MEMBERS - 1) { member(space) }
        assertThat(apply(space).status).isEqualTo(409)
    }

    @Test
    fun `unknown invitee is 404`() {
        val r = invite(crew(owner), newId())
        assertThat(r.status).isEqualTo(404)
    }

    @Test
    fun `writes to closed space are 409 for its manager`() {
        val space = crew(owner)
        val inv = invite(space).text("/invitationId")
        val request = apply(space, newId()).text("/joinRequestId")
        close(space)
        val revoke = call("revokeSpaceInvitation", "DELETE", "/api/v1/spaces/$space/invitations/$inv", owner)
        val reject = call("closeSpaceJoinRequest", "DELETE", "/api/v1/spaces/$space/join-requests/$request", owner)
        val i = invite(space, newId())
        assertThat(listOf(i, revoke, reject).map { it.status to it.code })
            .containsOnly(409 to "COMMUNITY_SPACE_STATUS_CONFLICT")
    }

    @Test
    fun `NUL message is not 500`() {
        assertThat(invite(crew(owner), msg = "a\\u0000b").status).isEqualTo(400)
    }

    @Test
    fun `stale invitation cannot readmit a removed member`() {
        val policy = """{"joinPolicy":"OPEN","memberLimit":30,"discoveryPolicy":"C1P04_DISCOVERY_A"}"""
        val space = crew(owner, openingBody(policy = policy))
        val inv = invite(space).text("/invitationId")
        assertThat(apply(space).status).isEqualTo(201)
        assertThat(leave(space, owner).status).isEqualTo(204)
        assertThat(call("acceptSpaceInvitation", "POST", "$mine/$inv/acceptance", user).status).isEqualTo(409)
    }

    @Test
    fun `request left pending after invitation cannot readmit a user who left`() {
        val space = crew(owner)
        val req = apply(space).text("/joinRequestId")
        val inv = invite(space).text("/invitationId")
        assertThat(call("acceptSpaceInvitation", "POST", "$mine/$inv/acceptance", user).status).isEqualTo(200)
        assertThat(leave(space, user).status).isEqualTo(204)
        val r = call("approveSpaceJoinRequest", "POST", "/api/v1/spaces/$space/join-requests/$req/approval", owner)
        assertThat(r.status).describedAs(r.body.toString()).isEqualTo(409)
    }
}
