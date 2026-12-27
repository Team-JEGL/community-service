package com.github.teamjegl.community.space

import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.stereotype.Repository
import tools.jackson.databind.json.JsonMapper
import java.sql.ResultSet
import java.time.Instant
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.util.UUID

/** Column list for [SpaceStore.record]. GLOBAL has no membership rows, so its member count is null. */
internal const val SPACE_COLUMNS = """
    s.*, CASE WHEN s.type <> 'GLOBAL' THEN
        (SELECT count(*) FROM space_membership c WHERE c.space_id = s.space_id AND c.ended_at IS NULL)
    END AS member_count
"""

internal fun Instant.utc(): OffsetDateTime = atOffset(ZoneOffset.UTC)

internal fun ResultSet.uuid(column: String): UUID = getObject(column, UUID::class.java)

internal fun ResultSet.instant(column: String): Instant? = getObject(column, OffsetDateTime::class.java)?.toInstant()

@Repository
class SpaceStore(
    settings: com.github.teamjegl.community.CommunitySettings,
    private val jdbc: JdbcClient,
    private val mapper: JsonMapper,
) {
    val globalId = settings.globalSpaceId
    val maxMembers = settings.space.memberLimit.max
    val invitationTtl = settings.invitation.ttl

    /**
     * Serializes all writes of one space. Read the space again after this call to see earlier writes.
     * NO KEY keeps foreign key checks free, so a lock on GLOBAL does not hold up openings below it.
     */
    fun lock(spaceId: UUID) {
        jdbc
            .sql("SELECT space_id FROM community_space WHERE space_id = :id FOR NO KEY UPDATE")
            .param("id", spaceId)
            .query(UUID::class.java)
            .optional()
    }

    /** Serializes the openings of one user, so that concurrent requests cannot pass the crew limit together. */
    fun lockOpenings(userId: UUID) {
        jdbc
            .sql("SELECT pg_advisory_xact_lock(hashtextextended(:key, 0))")
            .param("key", "space-opening/$userId")
            .query { _, _ -> Unit }
            .single()
    }

    fun find(spaceId: UUID): SpaceRecord? =
        jdbc
            .sql("SELECT $SPACE_COLUMNS FROM community_space s WHERE s.space_id = :id")
            .param("id", spaceId)
            .query { row, _ -> record(row) }
            .optional()
            .orElse(null)

    fun countOpenCrews(ownerId: UUID): Int =
        jdbc
            .sql(
                """
                SELECT count(*) FROM community_space
                WHERE owner_id = :ownerId AND type = 'CREW' AND status NOT IN ('CLOSED', 'ARCHIVED')
                """.trimIndent(),
            ).param("ownerId", ownerId)
            .query(Int::class.javaObjectType)
            .single()

    /** Returns false when another GLOBAL space or the same ID already exists. */
    fun insert(
        space: CommunitySpace,
        policy: SpacePolicy,
    ): Boolean =
        jdbc
            .sql(
                """
                INSERT INTO community_space (
                    space_id, type, parent_id, root_channel_id, owner_id, status, name, description, temporary,
                    scheduled_start_at, scheduled_end_at, policy_version, join_policy, member_limit, discovery_policy,
                    policy_updated_by, policy_updated_at, created_at, updated_at
                ) VALUES (
                    :id, :type, :parentId, :rootChannelId, :ownerId, :status, :name, :description, :temporary,
                    :startAt, :endAt, :policyVersion, :joinPolicy, :memberLimit, :discoveryPolicy,
                    :policyUpdatedBy, :policyUpdatedAt, :createdAt, :updatedAt
                ) ON CONFLICT DO NOTHING
                """.trimIndent(),
            ).param("id", space.spaceId)
            .param("type", space.type.name)
            .param("parentId", space.parentId)
            .param("rootChannelId", space.rootChannelId)
            .param("ownerId", space.ownerRef.id)
            .param("status", space.status.name)
            .param("name", space.name)
            .param("description", space.description)
            .param("temporary", space.temporary)
            .param("startAt", space.scheduledStartAt?.utc())
            .param("endAt", space.scheduledEndAt?.utc())
            .param("policyVersion", policy.policyVersion)
            .param("joinPolicy", policy.joinPolicy.name)
            .param("memberLimit", policy.memberLimit)
            .param("discoveryPolicy", policy.discoveryPolicy)
            .param("policyUpdatedBy", mapper.writeValueAsString(policy.updatedBy))
            .param("policyUpdatedAt", policy.updatedAt.utc())
            .param("createdAt", space.createdAt.utc())
            .param("updatedAt", space.updatedAt.utc())
            .update() == 1

    fun updateDetails(space: CommunitySpace) {
        jdbc
            .sql(
                """
                UPDATE community_space
                SET name = :name, description = :description, scheduled_start_at = :startAt,
                    scheduled_end_at = :endAt, updated_at = :updatedAt, version = version + 1
                WHERE space_id = :id
                """.trimIndent(),
            ).param("id", space.spaceId)
            .param("name", space.name)
            .param("description", space.description)
            .param("startAt", space.scheduledStartAt?.utc())
            .param("endAt", space.scheduledEndAt?.utc())
            .param("updatedAt", space.updatedAt.utc())
            .update()
    }

    /** Keeps the last note when [note] is null, so archiving does not erase why a space was closed. */
    fun updateStatus(
        spaceId: UUID,
        status: SpaceStatus,
        note: String?,
        at: Instant,
    ) {
        jdbc
            .sql(
                """
                UPDATE community_space
                SET status = :status, status_note = COALESCE(:note, status_note), updated_at = :at, version = version + 1
                WHERE space_id = :id
                """.trimIndent(),
            ).param("id", spaceId)
            .param("status", status.name)
            .param("note", note)
            .param("at", at.utc())
            .update()
    }

    fun updateOwner(
        spaceId: UUID,
        ownerId: UUID,
        at: Instant,
    ) {
        jdbc
            .sql(
                """
                UPDATE community_space SET owner_id = :ownerId, updated_at = :at, version = version + 1
                WHERE space_id = :id
                """.trimIndent(),
            ).param("id", spaceId)
            .param("ownerId", ownerId)
            .param("at", at.utc())
            .update()
    }

    fun updatePolicy(policy: SpacePolicy) {
        jdbc
            .sql(
                """
                UPDATE community_space
                SET policy_version = :version, join_policy = :joinPolicy, member_limit = :memberLimit,
                    discovery_policy = :discoveryPolicy, policy_updated_by = :updatedBy, policy_updated_at = :updatedAt
                WHERE space_id = :id
                """.trimIndent(),
            ).param("id", policy.spaceId)
            .param("version", policy.policyVersion)
            .param("joinPolicy", policy.joinPolicy.name)
            .param("memberLimit", policy.memberLimit)
            .param("discoveryPolicy", policy.discoveryPolicy)
            .param("updatedBy", mapper.writeValueAsString(policy.updatedBy))
            .param("updatedAt", policy.updatedAt.utc())
            .update()
    }

    /** Locks spaces whose start or end time has come, skipping those that another worker or request holds. */
    fun lockDue(
        now: Instant,
        limit: Int,
    ): List<UUID> =
        jdbc
            .sql(
                """
                SELECT space_id FROM community_space
                WHERE (status = 'SCHEDULED' AND scheduled_start_at <= :now)
                   OR (temporary AND status IN ('SCHEDULED', 'ACTIVE') AND scheduled_end_at <= :now)
                ORDER BY space_id
                LIMIT :limit FOR NO KEY UPDATE SKIP LOCKED
                """.trimIndent(),
            ).param("now", now.utc())
            .param("limit", limit)
            .query { row, _ -> row.uuid("space_id") }
            .list()

    internal fun record(row: ResultSet): SpaceRecord {
        val spaceId = row.uuid("space_id")
        val type = SpaceType.valueOf(row.getString("type"))
        val policyVersion = row.getInt("policy_version")
        val owner = if (type == SpaceType.GLOBAL) PrincipalType.SYSTEM else PrincipalType.USER
        val space =
            CommunitySpace(
                spaceId = spaceId,
                type = type,
                parentId = row.getObject("parent_id", UUID::class.java),
                rootChannelId = row.getObject("root_channel_id", UUID::class.java),
                ownerRef = PrincipalRef(owner, row.uuid("owner_id")),
                status = SpaceStatus.valueOf(row.getString("status")),
                policyVersion = policyVersion,
                name = row.getString("name"),
                description = row.getString("description"),
                temporary = row.getBoolean("temporary"),
                scheduledStartAt = row.instant("scheduled_start_at"),
                scheduledEndAt = row.instant("scheduled_end_at"),
                memberCount = row.intOrNull("member_count"),
                createdAt = checkNotNull(row.instant("created_at")),
                updatedAt = checkNotNull(row.instant("updated_at")),
            )
        val policy =
            SpacePolicy(
                spaceId = spaceId,
                policyVersion = policyVersion,
                joinPolicy = JoinPolicy.valueOf(row.getString("join_policy")),
                memberLimit = row.intOrNull("member_limit"),
                discoveryPolicy = row.getString("discovery_policy"),
                updatedAt = checkNotNull(row.instant("policy_updated_at")),
                updatedBy = mapper.readValue(row.getString("policy_updated_by"), ActorContext::class.java),
            )
        return SpaceRecord(space, policy, row.getLong("version"))
    }

    private fun ResultSet.intOrNull(column: String): Int? = getInt(column).takeUnless { wasNull() }
}
