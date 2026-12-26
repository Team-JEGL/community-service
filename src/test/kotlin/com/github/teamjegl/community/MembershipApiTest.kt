package com.github.teamjegl.community

import com.github.teamjegl.community.space.SpaceRole.ADMIN
import com.github.teamjegl.community.space.SpaceRole.MEMBER
import com.github.teamjegl.community.space.SpaceRole.OWNER
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import java.util.Base64
import java.util.UUID
import java.util.concurrent.Callable
import java.util.concurrent.Executors

class MembershipApiTest : CommunityApiTest() {
    @Test
    fun `removing a member with a malformed user UUID returns a validation error`() {
        val owner = newId()
        val id = crew(owner)
        val response = call("removeSpaceMember", "DELETE", "/api/v1/spaces/$id/members/not-a-uuid", owner)
        assertThat(response.status).isEqualTo(400)
        assertThat(response.code).isEqualTo("VALIDATION_FAILED")
    }

    @Test
    fun `members see roles and each other`() {
        val owner = newId()
        val id = crew(owner)
        val member = member(id)
        val roles = call("listSpaceRoles", "GET", "/api/v1/spaces/$id/roles", member)
        assertThat(roles.body!!["items"].values().map { it["roleKey"].stringValue() })
            .containsExactly("OWNER", "ADMIN", "MEMBER")

        val seen = call("getSpaceMembership", "GET", "/api/v1/spaces/$id/members/$owner", member)
        assertThat(seen.text("/role")).isEqualTo("OWNER")
        assertThat(seen.body!!["permissions"]).hasSize(15)
        val missing = call("getSpaceMembership", "GET", "/api/v1/spaces/$id/members/${newId()}", member)
        assertThat(missing.code).isEqualTo("COMMUNITY_MEMBERSHIP_NOT_FOUND")
    }

    @Test
    fun `member pages run from the first to the last join`() {
        val owner = newId()
        val id = crew(owner)
        val expected = listOf(owner) + List(4) { member(id) }
        // Equal join times fall back to the user ID.
        db.sql("UPDATE space_membership SET joined_at = now() WHERE space_id = :id").param("id", id).update()

        val seen = mutableListOf<String?>()
        var cursor: String? = null
        do {
            val suffix = cursor?.let { "&cursor=$it" }.orEmpty()
            val page = call("listSpaceMembers", "GET", "/api/v1/spaces/$id/members?limit=2$suffix", owner)
            seen += page.body!!["items"].values().map { it["userId"].stringValue() }
            cursor = page.text("/nextCursor")
            assertThat(page.body["hasNext"].booleanValue()).isEqualTo(cursor != null)
        } while (cursor != null)
        assertThat(seen).containsExactlyElementsOf(expected.map(UUID::toString).sorted())
    }

    @Test
    fun `my spaces lists the newest membership first and filters by type`() {
        val user = newId()
        val first = crew(user)
        val channel = channel(user)
        val last = crew(user)

        fun list(query: String) = call("listMySpaces", "GET", "/api/v1/me/spaces$query", user)

        fun ids(response: ApiResponse) = response.body!!["items"].values().map { it.at("/space/spaceId").stringValue() }
        assertThat(ids(list(""))).containsExactly("$last", "$channel", "$first")
        assertThat(ids(list("?type=CREW"))).containsExactly("$last", "$first")
        val page = list("?limit=1")
        assertThat(ids(list("?limit=5&cursor=${page.text("/nextCursor")}"))).containsExactly("$channel", "$first")
        val beyondDatabase = "+300000-01-01T00:00:00Z/$first".toByteArray()
        listOf("bad", Base64.getUrlEncoder().withoutPadding().encodeToString(beyondDatabase)).forEach {
            assertThat(list("?cursor=$it").code).describedAs(it).isEqualTo("PAGINATION_CURSOR_INVALID")
        }
        listOf("?limit=0", "?limit=101", "?limit=x", "?type=CLUB").forEach {
            assertThat(list(it).code).describedAs(it).isEqualTo("VALIDATION_FAILED")
        }
    }

    @Test
    fun `an admin promotes members but changes nobody else`() {
        val owner = newId()
        val id = crew(owner)
        val admin = member(id, ADMIN)
        val otherAdmin = member(id, ADMIN)
        val member = member(id)

        val denied =
            listOf(
                changeRole(id, admin, otherAdmin, "MEMBER"),
                changeRole(id, admin, owner, "MEMBER"),
                changeRole(id, admin, member, "OWNER"),
                changeRole(id, admin, member, "MEMBER"),
                changeRole(id, admin, admin, "MEMBER"),
                changeRole(id, member, member, "ADMIN"),
                changeRole(id, owner, owner, "OWNER"),
                remove(id, admin, otherAdmin),
                remove(id, admin, owner),
                remove(id, member, admin),
            )
        assertThat(denied.map { it.code }).containsOnly("COMMUNITY_PERMISSION_DENIED")

        val promoted = changeRole(id, admin, member, "ADMIN")
        assertThat(promoted.body!!["membershipVersion"].intValue()).isEqualTo(2)
        val event = events(id).last()
        assertThat(event.at("/data/changedBy/principal/type").stringValue()).isEqualTo("GROUP")
        assertThat(event.at("/data/changedBy/authority/role").stringValue()).isEqualTo("ADMIN")
        assertThat(changeRole(id, admin, newId(), "ADMIN").code).isEqualTo("COMMUNITY_MEMBERSHIP_NOT_FOUND")
        assertThat(changeRole(id, admin, member, "BOSS").code).isEqualTo("VALIDATION_FAILED")
    }

    @Test
    fun `an owner demotes admins and repeating a role changes nothing`() {
        val owner = newId()
        val id = crew(owner)
        val admin = member(id, ADMIN)
        assertThat(changeRole(id, owner, admin, "MEMBER").text("/role")).isEqualTo("MEMBER")
        val count = events(id).size
        val repeated = changeRole(id, owner, admin, "MEMBER")
        assertThat(repeated.body!!["membershipVersion"].intValue()).isEqualTo(2)
        assertThat(events(id)).hasSize(count)
    }

    @Test
    fun `ownership moves in one step and only then may the old owner leave`() {
        val owner = newId()
        val id = crew(owner)
        val heir = member(id)
        listOf(remove(id, owner, owner), changeRole(id, owner, owner, "ADMIN")).forEach {
            assertThat(it.status).isEqualTo(409)
            assertThat(it.code).isEqualTo("COMMUNITY_LAST_MANAGER")
        }

        assertThat(changeRole(id, owner, heir, "OWNER").text("/role")).isEqualTo("OWNER")
        val space = call("getSpace", "GET", "/api/v1/spaces/$id", heir)
        assertThat(space.text("/ownerRef/id")).isEqualTo(heir.toString())
        val (stepDown, promotion) = events(id).takeLast(2)
        assertThat(stepDown.at("/data/userId").stringValue()).isEqualTo(owner.toString())
        assertThat(stepDown.at("/data/newRole").stringValue()).isEqualTo("ADMIN")
        assertThat(promotion.at("/data/newRole").stringValue()).isEqualTo("OWNER")
        assertThat(promotion["causationid"]).isEqualTo(stepDown["id"])
        listOf(stepDown, promotion).forEach {
            assertThat(it.at("/data/membershipVersion").intValue()).isEqualTo(2)
            assertThat(it.at("/data/changedBy/authority/role").stringValue()).isEqualTo("OWNER")
        }

        assertThat(remove(id, owner, owner).status).isEqualTo(204)
        val left = events(id).last()
        assertThat(left.at("/data/reason").stringValue()).isEqualTo("LEFT")
        assertThat(left.at("/data/membershipVersion").intValue()).isEqualTo(2)
    }

    @Test
    fun `concurrent transfers leave exactly one owner`() {
        val owner = newId()
        val id = crew(owner)
        val heirs = List(4) { member(id) }
        val results =
            Executors.newFixedThreadPool(heirs.size).use { pool ->
                pool.invokeAll(heirs.map { Callable { changeRole(id, owner, it, "OWNER") } }).map { it.get() }
            }
        assertThat(results.count { it.status == 200 }).isEqualTo(1)
        assertThat(results.filter { it.status != 200 }.map { it.status }).containsOnly(403)
        val owners =
            db
                .sql("SELECT user_id FROM space_membership WHERE space_id = :id AND role = :role")
                .param("id", id)
                .param("role", OWNER.name)
                .query(UUID::class.java)
                .list()
        assertThat(owners).hasSize(1).isSubsetOf(heirs)
    }

    @Test
    fun `a removed member loses access at once`() {
        val owner = newId()
        val id = crew(owner)
        val admin = member(id, ADMIN)
        val member = member(id, MEMBER)
        assertThat(remove(id, admin, member).status).isEqualTo(204)
        val event = events(id).last()
        assertThat(event.at("/data/reason").stringValue()).isEqualTo("REMOVED")
        assertThat(event.at("/data/removedBy/executedBy/id").stringValue()).isEqualTo(admin.toString())

        val count = events(id).size
        assertThat(remove(id, admin, member).status).isEqualTo(204)
        assertThat(events(id)).hasSize(count)
        assertThat(call("getSpace", "GET", "/api/v1/spaces/$id", member).status).isEqualTo(404)
        assertThat(remove(id, member, member).status).isEqualTo(404)
        assertThat(call("listMySpaces", "GET", "/api/v1/me/spaces", member).body!!["items"]).isEmpty()
        assertThat(remove(id, owner, admin).status).isEqualTo(204)
        assertThat(call("getSpace", "GET", "/api/v1/spaces/$id", owner).body!!["memberCount"].intValue()).isEqualTo(1)
    }

    @Test
    fun `a channel role holder acts as a user with the channel authority`() {
        val owner = newId()
        val id = channel(owner)
        changeRole(id, owner, member(id), "ADMIN")
        val changedBy = events(id).last().at("/data/changedBy")
        assertThat(changedBy.at("/principal/type").stringValue()).isEqualTo("USER")
        assertThat(changedBy.at("/authority/spaceId").stringValue()).isEqualTo(id.toString())
    }

    private fun changeRole(
        id: UUID,
        user: UUID,
        target: UUID,
        role: String,
    ) = call("changeSpaceMemberRole", "PATCH", "/api/v1/spaces/$id/members/$target", user, """{"role":"$role"}""")

    private fun remove(
        id: UUID,
        user: UUID,
        target: UUID,
    ) = call("removeSpaceMember", "DELETE", "/api/v1/spaces/$id/members/$target", user)
}
