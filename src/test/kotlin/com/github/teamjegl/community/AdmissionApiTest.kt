package com.github.teamjegl.community

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import java.time.Duration
import java.time.Instant
import java.util.UUID
import java.util.concurrent.CompletableFuture

class AdmissionApiTest : CommunityApiTest() {
    private val owner = newId()
    private val user = newId()
    private val mine = "/api/v1/me/space-invitations"

    @org.springframework.beans.factory.annotation.Autowired
    private lateinit var profiles: com.github.teamjegl.community.space.ProfileProjection

    @org.junit.jupiter.api.BeforeEach
    fun profile() {
        val payload = """{"source":"/user-service","subject":"profile/$user","type":"user.profile.created.v1",
        "partitionkey":"$user","data":{"userId":"$user"}}"""
        val event =
            org.apache.kafka.clients.consumer
                .ConsumerRecord("user.profile.events", 0, 0L, user.toString(), payload)
        repeat(2) { profiles.consume(event) }
    }

    private fun key() = mapOf("Idempotency-Key" to newId().toString())

    private fun invite(
        space: UUID,
        who: UUID = user,
    ) = call(
        "createSpaceInvitation",
        "POST",
        "/api/v1/spaces/$space/invitations",
        owner,
        """{"inviteeId":"$who","message":"welcome"}""",
        key(),
    )

    private fun apply(
        space: UUID,
        who: UUID = user,
    ) = call("createSpaceJoinRequest", "POST", "/api/v1/spaces/$space/join-requests", who, headers = key())

    @Test
    fun `review is atomic and hidden for blocked and unverified applicants`() {
        val space = crew(owner)
        val path = "/api/v1/spaces/$space/join-requests"
        val row = apply(space)
        val id = row.text("/joinRequestId")
        assertThat(row.status).isEqualTo(201)
        assertThat(apply(space).text("/joinRequestId")).isEqualTo(id)

        fun approve() = call("approveSpaceJoinRequest", "POST", "$path/$id/approval", owner)

        fun list() = call("listSpaceJoinRequests", "GET", "$path?limit=1", owner)
        assertThat(call("listSpaceJoinRequests", "GET", path, member(space)).status).isEqualTo(403)
        MockSocial.modes[user] = "block"
        assertThat(approve().status).isEqualTo(404)
        assertThat(list().body?.get("items")?.size()).isZero()
        MockSocial.modes[user] = "missing"
        assertThat(approve().status).isEqualTo(503)
        MockSocial.modes.remove(user)
        assertThat(list().text("/items/0/status")).isEqualTo("PENDING")
        assertThat(approve().text("/decidedBy/executedBy/id")).isEqualTo(owner.toString())
        assertThat(approve().status).isEqualTo(200)
        assertThat(events(space).count { it.at("/data/joinRequestId").stringValue(null) == id }).isOne()
        assertThat(apply(space).status).isEqualTo(409)
    }

    @Test
    fun `invite failures expiry duplicate and simultaneous acceptance`() {
        val space = crew(owner)
        MockSocial.modes[owner] = "fail"
        assertThat(invite(space).status).isEqualTo(503)
        MockSocial.modes[owner] = "block"
        assertThat(invite(space).status).isEqualTo(404)
        MockSocial.modes.remove(owner)
        val first = invite(space)
        assertThat(first.status).isEqualTo(201)
        assertThat(
            Duration.between(Instant.parse(first.text("/createdAt")), Instant.parse(first.text("/expiresAt"))),
        ).isEqualTo(Duration.ofDays(7))
        assertThat(invite(space).status).isEqualTo(200)
        val old = UUID.fromString(first.text("/invitationId"))
        db.sql("UPDATE space_admission SET expires_at=now() WHERE id=?").param(old).update()

        fun accept(id: UUID) = call("acceptSpaceInvitation", "POST", "$mine/$id/acceptance", user)
        assertThat(accept(old).status).isEqualTo(409)
        val revoke = "/api/v1/spaces/$space/invitations/$old"
        assertThat(call("declineSpaceInvitation", "DELETE", "$mine/$old", user, declared = false).status).isEqualTo(409)
        assertThat(call("revokeSpaceInvitation", "DELETE", revoke, owner, declared = false).status).isEqualTo(409)
        assertThat(call("listMySpaceInvitations", "GET", "$mine?status=EXPIRED", user).text("/items/0/status"))
            .isEqualTo("EXPIRED")
        val id = UUID.fromString(invite(space).text("/invitationId"))
        MockSocial.modes[user] = "wrong"
        assertThat(accept(id).status).isEqualTo(503)
        MockSocial.modes[user] = "block"
        assertThat(accept(id).status).isEqualTo(404)
        assertThat(call("listMySpaceInvitations", "GET", mine, user).body?.get("items")?.size()).isZero()
        MockSocial.modes.remove(user)
        val results = List(2) { CompletableFuture.supplyAsync { accept(id) } }.map { it.join() }
        assertThat(results.map { it.status }).containsOnly(200)
        assertThat(results.first().body).isEqualTo(results.last().body)
        assertThat(events(space).count { it.at("/data/invitationId").stringValue(null) == id.toString() }).isEqualTo(2)
    }

    @Test
    fun `terminal requests and invitations cannot create memberships`() {
        val space = crew(owner)
        val path = "/api/v1/spaces/$space"
        for (actor in listOf(user, owner)) {
            val request = apply(space).text("/joinRequestId")
            val url = "$path/join-requests/$request"
            assertThat(call("closeSpaceJoinRequest", "DELETE", url, actor).status).isEqualTo(204)
            assertThat(call("approveSpaceJoinRequest", "POST", "$url/approval", owner).status).isEqualTo(409)
        }
        val id = invite(space).text("/invitationId")
        assertThat(call("declineSpaceInvitation", "DELETE", "$mine/$id", owner).status).isEqualTo(404)
        assertThat(call("declineSpaceInvitation", "DELETE", "$mine/$id", user).status).isEqualTo(204)
        val next = invite(space).text("/invitationId")
        assertThat(call("revokeSpaceInvitation", "DELETE", "$path/invitations/$next", owner).status).isEqualTo(204)
        assertThat(call("listSpaceInvitations", "GET", "$path/invitations", owner).text("/items/0/status"))
            .isEqualTo("REVOKED")
        assertThat(call("acceptSpaceInvitation", "POST", "$mine/$next/acceptance", user).status).isEqualTo(409)
    }

    @Test
    fun `six malformed UUID responses match the declared BadRequest schema`() {
        val path = "/api/v1/spaces/$GLOBAL"
        val routes =
            listOf(
                Triple("createSpaceJoinRequest", "POST", "/api/v1/spaces/bad/join-requests"),
                Triple("closeSpaceJoinRequest", "DELETE", "$path/join-requests/bad"),
                Triple("approveSpaceJoinRequest", "POST", "$path/join-requests/bad/approval"),
                Triple("revokeSpaceInvitation", "DELETE", "$path/invitations/bad"),
                Triple("declineSpaceInvitation", "DELETE", "$mine/bad"),
                Triple("acceptSpaceInvitation", "POST", "$mine/bad/acceptance"),
            )
        routes.forEach { (operation, method, url) ->
            val result = call(operation, method, url, user, headers = key())
            assertThat(result.status).isEqualTo(400)
            assertThat(result.code).isEqualTo("VALIDATION_FAILED")
        }
    }

    @Test
    fun `blocked rows do not supply the cursor or hasNext`() {
        val space = crew(owner)
        val path = "/api/v1/spaces/$space/join-requests?limit=1"
        val hidden = newId()
        apply(space, hidden)
        apply(space)
        MockSocial.modes[hidden] = "block"
        val page = call("listSpaceJoinRequests", "GET", path, owner)
        assertThat(page.text("/items/0/userId")).isEqualTo(user.toString())
        assertThat(page.body?.get("hasNext")?.booleanValue()).isFalse()
        assertThat(page.body?.get("nextCursor")?.isNull).isTrue()
        MockSocial.modes.remove(hidden)
        val cursor = call("listSpaceJoinRequests", "GET", path, owner).text("/nextCursor")
        val second = call("listSpaceJoinRequests", "GET", "$path&cursor=$cursor", owner)
        assertThat(second.text("/items/0/userId")).isEqualTo(hidden.toString())
    }

    @Test
    fun `body stall is bounded after HTTP headers`() {
        val space = crew(owner)
        MockSocial.modes[owner] = "stall"
        val started = System.nanoTime()
        assertThat(invite(space).status).isEqualTo(503)
        assertThat(Duration.ofNanos(System.nanoTime() - started)).isLessThan(Duration.ofSeconds(4))
        MockSocial.modes.remove(owner)
        assertThat(invite(space).status).isEqualTo(201)
    }

    @Test
    fun `approval and acceptance cannot both create membership`() {
        val space = crew(owner)
        val request = apply(space).text("/joinRequestId")
        val invitation = invite(space).text("/invitationId")
        val url = "/api/v1/spaces/$space/join-requests/$request/approval"
        val review = CompletableFuture.supplyAsync { call("approveSpaceJoinRequest", "POST", url, owner) }
        val acceptance = call("acceptSpaceInvitation", "POST", "$mine/$invitation/acceptance", user)
        assertThat(listOf(review.join().status, acceptance.status)).containsExactlyInAnyOrder(200, 409)
        assertThat(events(space).count { it["type"].stringValue().endsWith("member-joined.v1") }).isEqualTo(2)
    }

    @Test
    fun `revocation cannot undo a committed acceptance`() {
        val space = crew(owner)
        val id = invite(space).text("/invitationId")
        val url = "/api/v1/spaces/$space/invitations"
        val revoke = CompletableFuture.supplyAsync { call("revokeSpaceInvitation", "DELETE", "$url/$id", owner) }
        val acceptance = call("acceptSpaceInvitation", "POST", "$mine/$id/acceptance", user)
        assertThat(revoke.join().status).isEqualTo(204)
        assertThat(acceptance.status).isIn(200, 409)
        val expected = if (acceptance.status == 200) "ACCEPTED" else "REVOKED"
        assertThat(call("listSpaceInvitations", "GET", url, owner).text("/items/0/status")).isEqualTo(expected)
    }
}
