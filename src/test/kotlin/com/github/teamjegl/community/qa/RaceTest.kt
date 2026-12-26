package com.github.teamjegl.community.qa

import com.github.teamjegl.community.space.SpaceRole
import com.github.teamjegl.community.space.SpaceSchedule
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.RepeatedTest
import org.springframework.beans.factory.annotation.Autowired
import java.time.Instant
import java.util.UUID

class RaceTest : QaApiTest() {
    @Autowired
    private lateinit var schedule: SpaceSchedule

    @RepeatedTest(3)
    fun `promotion excludes admin removal`() {
        val admin = member(id, SpaceRole.ADMIN)
        val user = target
        val (deleted, promoted) = race({ remove(admin).status }, { role().status })
        val roles =
            db
                .sql("SELECT role FROM space_membership WHERE space_id = ? AND user_id = ? AND ended_at IS NULL")
                .params(id, user)
                .query(String::class.java)
                .list()
        if (deleted == 204) {
            assertThat(promoted).isEqualTo(404)
            assertThat(roles).isEmpty()
        } else {
            assertThat(deleted).isEqualTo(403)
            assertThat(promoted).isEqualTo(200)
            assertThat(roles).containsExactly("ADMIN")
        }
        assertThat(events(id)).hasSize(5)
    }

    @RepeatedTest(3)
    fun `transfer excludes departure`() = transfer(target)

    @RepeatedTest(3)
    fun `transfer excludes expulsion`() = transfer(member(id, SpaceRole.ADMIN))

    private fun transfer(actor: UUID) {
        val user = target
        val (deleted, promoted) = race({ remove(actor).status }, { role("OWNER").status })
        if (deleted == 204) {
            assertThat(promoted).isEqualTo(404)
        } else {
            assertThat(deleted).isEqualTo(if (actor == user) 409 else 403)
            assertThat(promoted).isEqualTo(200)
        }
        val expected = if (deleted == 204) owner else user
        val sql =
            """
            SELECT owner_id, user_id FROM community_space JOIN space_membership USING (space_id)
            WHERE space_id = ? AND role = 'OWNER' AND ended_at IS NULL
            """.trimIndent()
        val pair =
            db
                .sql(sql)
                .param(id)
                .query { row, _ -> row.getObject(1) to row.getObject(2) }
                .single()
        assertThat(pair).isEqualTo(expected to expected)
    }

    @RepeatedTest(3)
    fun `only one policy update matches the original tag`() {
        val before = call("getSpacePolicy", "GET", "/api/v1/spaces/$id/policy", owner)
        val patch = { policy(mapOf("If-Match" to requireNotNull(before.etag))).status }
        assertThat(race(patch, patch)).containsExactlyInAnyOrder(200, 412)
        val after = call("getSpacePolicy", "GET", "/api/v1/spaces/$id/policy", owner)
        assertThat(after.body!!["policyVersion"].intValue()).isEqualTo(before.body!!["policyVersion"].intValue() + 1)
        assertThat(events(id).count { it["type"].stringValue() == "community.policy.updated.v1" }).isOne()
    }

    @RepeatedTest(3)
    fun `distinct keys close once`() {
        val space = id
        assertThat(race({ close(space).status }, { close(space).status })).containsExactlyInAnyOrder(200, 409)
        assertThat(events(space)).hasSize(5)
        assertThat(events(space).last().at("/data/reason").stringValue()).isEqualTo("CLOSED_BY_SPACE_MANAGER")
    }

    @RepeatedTest(3)
    fun `schedule workers and manager transition once`() {
        val start = Instant.now().plusSeconds(60)
        val end = start.plusSeconds(60)
        val times = """"temporary":true,"scheduledStartAt":"$start","scheduledEndAt":"$end","""
        val space = crew(owner, openingBody(extra = times))
        race({ schedule.advance(start) }, { schedule.advance(start) })
        val results = race({ schedule.advance(end) }, { schedule.advance(end) }, { close(space).status })
        val reasons = events(space).mapNotNull { it.at("/data/reason").stringValue(null) }
        val closed = if (results.last() == 200) "CLOSED_BY_SPACE_MANAGER" else "SCHEDULE_ENDED"
        assertThat(results.last()).isIn(200, 409)
        assertThat(reasons).containsExactly("OPENING_COMPLETED", "SCHEDULE_STARTED", closed)
        assertThat(call("getSpace", "GET", "/api/v1/spaces/$space", owner).text("/status")).isEqualTo("CLOSED")
    }
}
