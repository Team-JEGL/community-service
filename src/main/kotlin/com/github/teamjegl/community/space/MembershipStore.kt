package com.github.teamjegl.community.space

import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.stereotype.Repository
import java.sql.ResultSet
import java.time.Instant
import java.util.UUID

@Repository
class MembershipStore(
    private val jdbc: JdbcClient,
    private val spaces: SpaceStore,
) {
    fun find(
        spaceId: UUID,
        userId: UUID,
    ): Membership? =
        jdbc
            .sql(
                """
                SELECT m.*, s.policy_version FROM space_membership m JOIN community_space s USING (space_id)
                WHERE m.space_id = :spaceId AND m.user_id = :userId AND m.ended_at IS NULL
                """.trimIndent(),
            ).param("spaceId", spaceId)
            .param("userId", userId)
            .query { row, _ -> membership(row) }
            .optional()
            .orElse(null)

    /** Members of a space, first joined first. */
    fun members(
        spaceId: UUID,
        page: PageRequest,
    ): Page<Membership> {
        val rows =
            jdbc
                .sql(
                    """
                    SELECT m.*, s.policy_version FROM space_membership m JOIN community_space s USING (space_id)
                    WHERE m.space_id = :spaceId AND m.ended_at IS NULL
                      AND (CAST(:at AS timestamptz) IS NULL OR (m.joined_at, m.user_id) > (:at, :id))
                    ORDER BY m.joined_at, m.user_id
                    LIMIT :limit
                    """.trimIndent(),
                ).param("spaceId", spaceId)
                .param("at", page.after?.at?.utc())
                .param("id", page.after?.id)
                .param("limit", page.limit + 1)
                .query { row, _ -> membership(row) }
                .list()
        return page.page(rows) { PagePosition(it.joinedAt, it.userId) }
    }

    /** Spaces of a user, last joined first. */
    fun spacesOf(
        userId: UUID,
        type: SpaceType?,
        page: PageRequest,
    ): Page<MySpace> {
        val rows =
            jdbc
                .sql(
                    """
                    SELECT $SPACE_COLUMNS, m.user_id, m.role, m.joined_via, m.joined_at, m.membership_version
                    FROM space_membership m JOIN community_space s ON s.space_id = m.space_id
                    WHERE m.user_id = :userId AND m.ended_at IS NULL
                      AND (CAST(:type AS text) IS NULL OR s.type = :type)
                      AND (CAST(:at AS timestamptz) IS NULL OR (m.joined_at, m.space_id) < (:at, :id))
                    ORDER BY m.joined_at DESC, m.space_id DESC
                    LIMIT :limit
                    """.trimIndent(),
                ).param("userId", userId)
                .param("type", type?.name)
                .param("at", page.after?.at?.utc())
                .param("id", page.after?.id)
                .param("limit", page.limit + 1)
                .query { row, _ -> MySpace(spaces.record(row).space, membership(row)) }
                .list()
        return page.page(rows) { PagePosition(it.membership.joinedAt, it.space.spaceId) }
    }

    fun insert(member: Membership) {
        jdbc
            .sql(
                """
                INSERT INTO space_membership (space_id, user_id, role, joined_via, joined_at, membership_version)
                VALUES (:spaceId, :userId, :role, :joinedVia, :joinedAt, :version)
                ON CONFLICT (space_id,user_id) DO UPDATE SET role=excluded.role, joined_via=excluded.joined_via,
                    joined_at=excluded.joined_at, membership_version=excluded.membership_version, ended_at=NULL
                WHERE space_membership.ended_at IS NOT NULL
                """.trimIndent(),
            ).param("spaceId", member.spaceId)
            .param("userId", member.userId)
            .param("role", member.role.name)
            .param("joinedVia", member.joinedVia.name)
            .param("joinedAt", member.joinedAt.utc())
            .param("version", member.membershipVersion)
            .update()
    }

    fun changeRole(
        member: Membership,
        role: SpaceRole,
    ): Membership {
        val changed = member.copy(role = role, membershipVersion = member.membershipVersion + 1)
        jdbc
            .sql(
                """
                UPDATE space_membership SET role = :role, membership_version = :version
                WHERE space_id = :spaceId AND user_id = :userId
                """.trimIndent(),
            ).param("spaceId", member.spaceId)
            .param("userId", member.userId)
            .param("role", role.name)
            .param("version", changed.membershipVersion)
            .update()
        return changed
    }

    fun end(
        member: Membership,
        at: Instant,
    ) {
        jdbc
            .sql("UPDATE space_membership SET ended_at = :at WHERE space_id = :spaceId AND user_id = :userId")
            .param("spaceId", member.spaceId)
            .param("userId", member.userId)
            .param("at", at.utc())
            .update()
    }

    private fun membership(row: ResultSet) =
        Membership(
            spaceId = row.uuid("space_id"),
            userId = row.uuid("user_id"),
            role = SpaceRole.valueOf(row.getString("role")),
            joinedVia = JoinedVia.valueOf(row.getString("joined_via")),
            joinedAt = checkNotNull(row.instant("joined_at")),
            membershipVersion = row.getInt("membership_version"),
            policyVersion = row.getInt("policy_version"),
        )
}
