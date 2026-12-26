package com.github.teamjegl.community

import com.github.teamjegl.community.space.SpaceRole
import com.github.teamjegl.community.space.SpaceSchedule
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import org.springframework.beans.factory.annotation.Autowired
import java.time.Instant
import java.util.UUID

class SpaceApiTest : CommunityApiTest() {
    @Autowired
    private lateinit var schedule: SpaceSchedule

    @Test
    fun `spaces of others look exactly like missing ones`() {
        val outsider = newId()
        val responses =
            listOf(crew(newId()), channel(newId()), newId()).flatMap { id ->
                listOf(
                    get("getSpace", id, outsider),
                    get("getSpacePolicy", id, outsider, "/policy"),
                    get("listSpaceRoles", id, outsider, "/roles"),
                    get("listSpaceMembers", id, outsider, "/members"),
                    get("getSpaceMembership", id, outsider, "/members/$outsider"),
                    rename(id, outsider),
                    patchPolicy(id, outsider),
                    transition(id, outsider, "CLOSED"),
                )
            }
        assertThat(responses.map { it.status }).containsOnly(404)
        assertThat(responses.map { it.code }).containsOnly("COMMUNITY_SPACE_NOT_FOUND")
        assertThat(responses.map { it.text("/type") }.toSet()).hasSize(1)
    }

    @Test
    fun `only the owner changes the space its policy and its status`() {
        val owner = newId()
        val id = crew(owner)
        val others = listOf(member(id, SpaceRole.ADMIN), member(id))
        others.forEach { user ->
            assertThat(get("getSpace", id, user).status).isEqualTo(200)
            assertThat(get("getSpacePolicy", id, user, "/policy").status).isEqualTo(200)
            val denied = listOf(rename(id, user), patchPolicy(id, user), transition(id, user, "CLOSED"))
            assertThat(denied.map { it.status }).containsOnly(403)
            assertThat(denied.map { it.code }).containsOnly("COMMUNITY_PERMISSION_DENIED")
        }
        assertThat(rename(id, owner).status).isEqualTo(200)
        assertThat(patchPolicy(id, owner).status).isEqualTo(200)
        assertThat(transition(id, owner, "CLOSED").status).isEqualTo(200)
    }

    @Test
    fun `everyone sees GLOBAL but nobody manages it`() {
        val user = newId()
        val global = UUID.fromString(GLOBAL)
        val space = get("getSpace", global, user)
        assertThat(space.status).isEqualTo(200)
        assertThat(space.body!!["memberCount"].isNull).isTrue()
        val denied =
            listOf(
                get("listSpaceMembers", global, user, "/members"),
                get("getSpacePolicy", global, user, "/policy"),
                rename(global, user),
                patchPolicy(global, user),
                call("removeSpaceMember", "DELETE", "/api/v1/spaces/$global/members/$user", user),
            )
        assertThat(denied.map { it.status }).containsOnly(403)
        assertThat(transition(global, user, "CLOSED").code).isEqualTo("COMMUNITY_SPACE_STATUS_CONFLICT")
    }

    @Test
    fun `a merge patch changes only the given fields and honours If-Match`() {
        val owner = newId()
        val id = crew(owner, openingBody(extra = """"description":"Saturdays","""))
        val etag = checkNotNull(get("getSpace", id, owner).etag)

        val renamed = rename(id, owner, """{"name":"Hikers"}""", etag)
        assertThat(renamed.text("/name")).isEqualTo("Hikers")
        assertThat(renamed.text("/description")).isEqualTo("Saturdays")
        val stale = rename(id, owner, """{"description":null}""", etag)
        assertThat(stale.status).isEqualTo(412)
        assertThat(rename(id, owner, """{"description":null}""", "*").body!!["description"].isNull).isTrue()

        val current = get("getSpace", id, owner)
        assertThat(rename(id, owner, """{"name":"Hikers"}""").body).isEqualTo(current.body)
        assertThat(get("getSpace", id, owner).etag).isEqualTo(current.etag)
    }

    @Test
    fun `the space ETag follows policy and member changes`() {
        val owner = newId()
        val id = crew(owner)
        val member = member(id)

        fun etag() = checkNotNull(get("getSpace", id, owner).etag)
        val before = etag()
        assertThat(patchPolicy(id, owner).status).isEqualTo(200)
        val afterPolicy = etag()
        call("removeSpaceMember", "DELETE", "/api/v1/spaces/$id/members/$member", owner)
        assertThat(listOf(before, afterPolicy, etag())).doesNotHaveDuplicates()
        assertThat(rename(id, owner, ifMatch = afterPolicy).status).isEqualTo(412)
        assertThat(rename(id, owner, ifMatch = etag()).status).isEqualTo(200)
    }

    @Test
    fun `names follow the contract pattern`() {
        val owner = newId()
        val id = crew(owner)
        assertThat(rename(id, owner, """{"name":"A\tB"}""").text("/name")).isEqualTo("A\tB")
        listOf("A\\nB", "A\\u2028B", "A\\u0000B", " A").forEach {
            assertThat(rename(id, owner, """{"name":"$it"}""").code).describedAs(it).isEqualTo("VALIDATION_FAILED")
        }
    }

    @Test
    fun `archiving without a note keeps the closing note`() {
        val owner = newId()
        val id = crew(owner)
        transition(id, owner, "CLOSED")
        assertThat(transition(id, owner, "ARCHIVED", note = null).status).isEqualTo(200)
        val note =
            db.sql("SELECT status_note FROM community_space WHERE space_id = :id").param("id", id)
        assertThat(note.query(String::class.java).single()).isEqualTo("done")
    }

    @ParameterizedTest
    @ValueSource(
        strings = ["{}", """{"name":null}""", """{"type":"TEAM"}""", """{"scheduledEndAt":"2020-01-01T00:00:00Z"}"""],
    )
    fun `invalid space patches are rejected`(body: String) {
        val owner = newId()
        assertThat(rename(crew(owner), owner, body).code).isEqualTo("VALIDATION_FAILED")
    }

    @Test
    fun `a start time can move only before the space starts`() {
        val owner = newId()
        val start = Instant.now().plusSeconds(3600)
        val scheduled = crew(owner, openingBody(extra = """"scheduledStartAt":"$start","""))
        val later = """{"scheduledStartAt":"${start.plusSeconds(60)}"}"""
        assertThat(rename(scheduled, owner, later).status).isEqualTo(200)
        assertThat(rename(scheduled, owner, """{"scheduledStartAt":null}""").status).isEqualTo(400)
        assertThat(rename(crew(owner), owner, later).code).isEqualTo("COMMUNITY_SPACE_STATUS_CONFLICT")
    }

    @Test
    fun `a policy change raises the version and names the changed fields`() {
        val owner = newId()
        val id = crew(owner)
        val before = get("getSpacePolicy", id, owner, "/policy")
        assertThat(before.etag).isEqualTo("\"1\"")
        val body = """{"joinPolicy":"OPEN","memberLimit":null,"retentionPolicy":null}"""
        val updated = patchPolicy(id, owner, body, before.etag)
        assertThat(updated.body!!["policyVersion"].intValue()).isEqualTo(2)
        assertThat(updated.text("/updatedBy/authority/role")).isEqualTo("OWNER")
        assertThat(get("getSpacePolicy", id, owner, "/policy").body).isEqualTo(updated.body)
        assertThat(patchPolicy(id, owner, body, before.etag).status).isEqualTo(412)

        // Repeating the same values is not a change.
        assertThat(patchPolicy(id, owner, body).body).isEqualTo(updated.body)
        val event = events(id).filter { it["type"].stringValue() == "community.policy.updated.v1" }.single()
        assertThat(event.at("/data/changedFields").values().map { it.stringValue() })
            .containsExactly("joinPolicy", "memberLimit")
    }

    @ParameterizedTest
    @ValueSource(
        strings = [
            "{}",
            """{"memberLimit":51}""",
            """{"memberLimit":1.5}""",
            """{"joinPolicy":null}""",
            """{"retentionPolicy":"KEEP_FOREVER"}""",
            """{"parentMembershipRule":"REQUIRED"}""",
            """{"defaultPublication":{"visibility":"PUBLIC","audienceKind":"GLOBAL"}}""",
        ],
    )
    fun `invalid and undecided policy values are rejected`(body: String) {
        val owner = newId()
        val id = crew(owner)
        assertThat(patchPolicy(id, owner, body).code).isEqualTo("VALIDATION_FAILED")
        assertThat(get("getSpacePolicy", id, owner, "/policy").body!!["policyVersion"].intValue()).isEqualTo(1)
    }

    @Test
    fun `a member limit below the member count keeps the members`() {
        val owner = newId()
        val id = crew(owner)
        repeat(2) { member(id) }
        assertThat(patchPolicy(id, owner, """{"memberLimit":1}""").status).isEqualTo(200)
        assertThat(get("getSpace", id, owner).body!!["memberCount"].intValue()).isEqualTo(3)
    }

    @Test
    fun `a closed space shows only itself and refuses writes`() {
        val owner = newId()
        val id = crew(owner)
        val member = member(id)
        val key = newId()
        val closed = transition(id, owner, "CLOSED", key)
        assertThat(closed.text("/status")).isEqualTo("CLOSED")
        assertThat(transition(id, owner, "CLOSED", key).body).isEqualTo(closed.body)
        assertThat(transition(id, owner, "ARCHIVED", key).status).isEqualTo(422)
        assertThat(transition(id, owner, "CLOSED").code).isEqualTo("COMMUNITY_SPACE_STATUS_CONFLICT")

        listOf(owner, member).forEach { user ->
            assertThat(get("getSpace", id, user).text("/status")).isEqualTo("CLOSED")
            val hidden =
                listOf(
                    get("listSpaceMembers", id, user, "/members"),
                    get("getSpaceMembership", id, user, "/members/$user"),
                    get("getSpacePolicy", id, user, "/policy"),
                    get("listSpaceRoles", id, user, "/roles"),
                )
            assertThat(hidden.map { it.status }).containsOnly(404)
            val writes =
                listOf(
                    rename(id, user),
                    // The contract's error table names this 409, although the operation does not list it.
                    patchPolicy(id, user, declared = false),
                    call("removeSpaceMember", "DELETE", "/api/v1/spaces/$id/members/$member", user),
                    changeRole(id, user, member),
                )
            assertThat(writes.map { it.code }).containsOnly("COMMUNITY_SPACE_STATUS_CONFLICT")
        }

        assertThat(transition(id, member, "ARCHIVED").status).isEqualTo(403)
        assertThat(transition(id, owner, "ARCHIVED").text("/status")).isEqualTo("ARCHIVED")
        assertThat(transition(id, owner, "ARCHIVED").status).isEqualTo(409)
        val reasons = events(id).mapNotNull { it.at("/data/reason").stringValue(null) }
        assertThat(reasons)
            .containsExactly("OPENING_COMPLETED", "CLOSED_BY_SPACE_MANAGER", "ARCHIVED_BY_SPACE_MANAGER")
    }

    @Test
    fun `an active space cannot be archived and status requests are validated`() {
        val owner = newId()
        val id = crew(owner)
        assertThat(transition(id, owner, "ARCHIVED").code).isEqualTo("COMMUNITY_SPACE_STATUS_CONFLICT")
        assertThat(transition(id, owner, "ACTIVE").status).isEqualTo(400)
    }

    @Test
    fun `the schedule starts spaces and ends temporary ones`() {
        val owner = newId()
        val start = Instant.now().plusSeconds(3600)
        val end = start.plusSeconds(3600)
        val times = """"scheduledStartAt":"$start","scheduledEndAt":"$end","""
        val permanent = crew(owner, openingBody(extra = times))
        val temporary = crew(owner, openingBody(extra = """"temporary":true,$times"""))
        val missed = crew(owner, openingBody(extra = """"temporary":true,$times"""))
        db
            .sql("UPDATE community_space SET scheduled_start_at = now(), scheduled_end_at = :end WHERE space_id = :id")
            .param("id", missed)
            .param("end", start.minusSeconds(60).atOffset(java.time.ZoneOffset.UTC))
            .update()

        fun status(id: UUID) = get("getSpace", id, owner).text("/status")
        schedule.advance(start.minusSeconds(1))
        assertThat(listOf(permanent, temporary).map(::status)).containsOnly("SCHEDULED")
        schedule.advance(start)
        assertThat(listOf(permanent, temporary).map(::status)).containsOnly("ACTIVE")
        // The end passed before the start was processed.
        assertThat(status(missed)).isEqualTo("CLOSED")
        schedule.advance(end)
        assertThat(status(permanent)).isEqualTo("ACTIVE")
        assertThat(status(temporary)).isEqualTo("CLOSED")
        assertThat(events(temporary).takeLast(2).map { it.at("/data/reason").stringValue() })
            .containsExactly("SCHEDULE_STARTED", "SCHEDULE_ENDED")
        assertThat(schedule.advance(end)).isZero()
    }

    private fun get(
        operationId: String,
        id: UUID,
        user: UUID,
        suffix: String = "",
    ) = call(operationId, "GET", "/api/v1/spaces/$id$suffix", user)

    private fun rename(
        id: UUID,
        user: UUID,
        body: String = """{"name":"Renamed"}""",
        ifMatch: String? = null,
    ) = call("updateSpace", "PATCH", "/api/v1/spaces/$id", user, body, ifMatch(ifMatch))

    private fun patchPolicy(
        id: UUID,
        user: UUID,
        body: String = """{"joinPolicy":"OPEN"}""",
        ifMatch: String? = null,
        declared: Boolean = true,
    ) = call("updateSpacePolicy", "PATCH", "/api/v1/spaces/$id/policy", user, body, ifMatch(ifMatch), declared)

    private fun ifMatch(value: String?) = value?.let { mapOf("If-Match" to it) }.orEmpty()

    private fun transition(
        id: UUID,
        user: UUID,
        target: String,
        key: UUID = newId(),
        note: String? = "done",
    ) = call(
        "changeSpaceStatus",
        "POST",
        "/api/v1/spaces/$id/status-transitions",
        user,
        note?.let { """{"targetStatus":"$target","note":"$it"}""" } ?: """{"targetStatus":"$target"}""",
        mapOf("Idempotency-Key" to key.toString()),
    )

    private fun changeRole(
        id: UUID,
        user: UUID,
        target: UUID,
    ) = call("changeSpaceMemberRole", "PATCH", "/api/v1/spaces/$id/members/$target", user, """{"role":"ADMIN"}""")
}
