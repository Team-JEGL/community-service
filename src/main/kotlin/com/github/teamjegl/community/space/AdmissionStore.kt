package com.github.teamjegl.community.space

import com.github.teamjegl.common.core.UuidV7Generator
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.stereotype.Repository
import tools.jackson.databind.json.JsonMapper
import java.time.Instant
import java.util.UUID

enum class RequestStatus { PENDING, APPROVED, CANCELLED, REJECTED }

enum class InviteStatus { PENDING, ACCEPTED, DECLINED, REVOKED, EXPIRED }

data class Admission(
    val id: UUID,
    val spaceId: UUID,
    val userId: UUID,
    val createdAt: Instant,
    val expiresAt: Instant? = null,
    val actor: ActorContext? = null,
    val message: String? = null,
    val status: String = "PENDING",
    val respondedAt: Instant? = null,
    val acceptance: Membership? = null,
) {
    fun request() =
        mapOf(
            "joinRequestId" to id,
            "spaceId" to spaceId,
            "userId" to userId,
            "createdAt" to createdAt,
            "status" to status,
            "decidedAt" to respondedAt,
            "decidedBy" to actor,
        )

    fun invitation() =
        mapOf(
            "invitationId" to id,
            "spaceId" to spaceId,
            "inviteeId" to userId,
            "createdAt" to createdAt,
            "status" to status,
            "respondedAt" to respondedAt,
            "issuedBy" to actor,
            "message" to message,
            "kind" to "SPACE_INVITATION",
            "expiresAt" to expiresAt,
        )

    fun position() = PagePosition(createdAt, id)

    fun expired() = status == "PENDING" && expiresAt != null && expiresAt <= currentTime()
}

@Repository
class AdmissionStore(
    private val transactions: org.springframework.transaction.support.TransactionTemplate,
    private val jdbc: JdbcClient,
    private val mapper: JsonMapper,
) {
    private val ids = UuidV7Generator()

    fun <T : Any> atomic(action: () -> T): T = requireNotNull(transactions.execute { action() })

    fun next() = ids.next()

    fun save(a: Admission): Admission {
        jdbc
            .sql(
                """
                INSERT INTO space_admission(id,space_id,user_id,kind,status,created_at,expires_at,
responded_at,actor,message,acceptance)
                VALUES (?,?,?,?,?,?,?,?,?::jsonb,?,?::jsonb)
                ON CONFLICT(id) DO UPDATE SET status=excluded.status, responded_at=excluded.responded_at,
                actor=excluded.actor, acceptance=excluded.acceptance
                """.trimIndent(),
            ).params(
                listOf(
                    a.id,
                    a.spaceId,
                    a.userId,
                    if (a.expiresAt == null) "REQUEST" else "INVITATION",
                    a.status,
                    a.createdAt.utc(),
                    a.expiresAt?.utc(),
                    a.respondedAt?.utc(),
                    a.actor?.let(mapper::writeValueAsString),
                    a.message,
                    a.acceptance?.let(mapper::writeValueAsString),
                ),
            ).update()
        return a
    }

    fun known(user: UUID) =
        jdbc
            .sql("SELECT EXISTS (SELECT 1 FROM community_profile WHERE user_id=?)")
            .param(user)
            .query(Boolean::class.java)
            .single()

    /** Joining consumes the other pending path too, so it cannot be reused after removal. */
    fun closeAlternatives(
        row: Admission,
        at: Instant,
    ) {
        jdbc
            .sql(
                """
                UPDATE space_admission SET status = CASE
                    WHEN kind='REQUEST' THEN 'CANCELLED'
                    WHEN expires_at <= ? THEN 'EXPIRED'
                    ELSE 'REVOKED' END,
                    responded_at = CASE WHEN expires_at <= ? THEN NULL ELSE ? END
                WHERE space_id=? AND user_id=? AND id<>? AND status='PENDING'
                """.trimIndent(),
            ).params(at.utc(), at.utc(), at.utc(), row.spaceId, row.userId, row.id)
            .update()
    }

    fun version(
        space: UUID,
        user: UUID,
    ) = jdbc
        .sql("SELECT coalesce(max(membership_version),0)+1 FROM space_membership WHERE space_id=? AND user_id=?")
        .params(space, user)
        .query(Int::class.java)
        .single()

    fun find(
        id: UUID,
        invite: Boolean,
    ) = rows(invite, id = id).firstOrNull()

    fun pending(
        space: UUID,
        user: UUID,
        invite: Boolean,
    ): Admission? {
        val row = rows(invite, space, user, status = "PENDING").firstOrNull() ?: return null
        return if (row.expired()) {
            save(row.copy(status = "EXPIRED"))
            null
        } else {
            row
        }
    }

    fun rows(
        invite: Boolean,
        space: UUID? = null,
        user: UUID? = null,
        id: UUID? = null,
        after: PagePosition? = null,
        status: String? = null,
    ): List<Admission> =
        jdbc
            .sql(
                """
                SELECT * FROM space_admission WHERE kind=?
                AND (?::uuid IS NULL OR space_id=?) AND (?::uuid IS NULL OR user_id=?)
                AND (?::uuid IS NULL OR id=?) AND (?::timestamptz IS NULL OR (created_at,id)<(?,?))
                AND (?::text IS NULL OR CASE WHEN NOT ? AND status='PENDING' AND expires_at<=now()
                    THEN 'EXPIRED' ELSE status END = ?)
                ORDER BY created_at DESC,id DESC LIMIT 100
                """.trimIndent(),
            ).params(
                listOf(
                    if (invite) "INVITATION" else "REQUEST",
                    space,
                    space,
                    user,
                    user,
                    id,
                    id,
                    after?.at?.utc(),
                    after?.at?.utc(),
                    after?.id,
                    status,
                    // The pending lookup also needs expired rows to retire the unique slot.
                    space != null && user != null,
                    status,
                ),
            ).query { r, _ ->
                Admission(
                    r.uuid("id"),
                    r.uuid("space_id"),
                    r.uuid("user_id"),
                    requireNotNull(r.instant("created_at")),
                    r.instant("expires_at"),
                    r.getString("actor")?.let { mapper.readValue(it, ActorContext::class.java) },
                    r.getString("message"),
                    r.getString("status"),
                    r.instant("responded_at"),
                    r.getString("acceptance")?.let { mapper.readValue(it, Membership::class.java) },
                )
            }.list()
}
