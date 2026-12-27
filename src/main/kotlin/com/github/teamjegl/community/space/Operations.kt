package com.github.teamjegl.community.space

import com.github.teamjegl.common.core.UuidV7Generator
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Isolation
import org.springframework.transaction.annotation.Transactional
import tools.jackson.databind.json.JsonMapper
import java.util.UUID

data class DecisionQuery(
    val user: UUID,
    val space: UUID,
    val group: Boolean,
    val action: Permission,
)

fun decision(
    reason: String,
    space: CommunitySpace? = null,
    member: Membership? = null,
) = mapOf(
    "decision" to if (space == null) "DENY" else "ALLOW",
    "reasonCode" to reason,
    "spaceId" to space?.spaceId,
    "spaceType" to space?.type,
    "rootChannelId" to space?.rootChannelId,
    "membershipVersion" to member?.membershipVersion,
    "policyVersion" to space?.policyVersion,
    "evaluatedAt" to currentTime(),
)

@Service
class AccessDecisions(
    private val spaces: SpaceStore,
    private val members: MembershipStore,
) {
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    fun decide(query: DecisionQuery): Map<String, Any?> {
        val space = spaces.find(query.space)?.space
        val member = space?.let { members.find(query.space, query.user) }
        return when {
            space == null || (query.group && space.type !in setOf(SpaceType.CREW, SpaceType.TEAM)) -> {
                decision("SPACE_NOT_FOUND")
            }

            !space.status.open -> {
                decision("SPACE_INACTIVE")
            }

            space.type == SpaceType.GLOBAL && query.action == Permission.SPACE_VIEW -> {
                decision("GLOBAL_DEFAULT", space)
            }

            space.type == SpaceType.GLOBAL -> {
                decision("PERMISSION_MISSING")
            }

            member == null -> {
                decision("NOT_MEMBER")
            }

            query.action !in member.permissions -> {
                decision("PERMISSION_MISSING")
            }

            else -> {
                decision("MEMBER_PERMITTED", space, member)
            }
        }
    }
}

@Service
class AdminOperations(
    private val spaces: SpaceStore,
    private val transitions: StatusTransitions,
    private val keys: Idempotency,
    private val jdbc: JdbcClient,
    private val mapper: JsonMapper,
) {
    private val ids = UuidV7Generator()

    @Transactional
    fun change(
        id: UUID,
        key: RequestKey,
        target: SpaceStatus,
        reason: String,
    ): CommunitySpace =
        keys.once(key, listOf(id, target, reason), CommunitySpace::class.java) {
            val requestId = ids.next()
            spaces.lock(id)
            val space = spaces.find(id)?.space ?: throw spaceNotFound()
            val close = target == SpaceStatus.CLOSED
            ensure(
                space.type != SpaceType.GLOBAL &&
                    (if (close) space.status.open else space.status == SpaceStatus.CLOSED),
            ) { statusConflict() }
            val code = if (close) StatusReason.CLOSED_BY_PLATFORM_ADMIN else StatusReason.ARCHIVED_BY_PLATFORM_ADMIN
            val actor = ActorContext.user(key.userId)
            val now = currentTime()
            val event = transitions.move(space, target, StatusCause(code, actor), now)
            val audit =
                mapOf(
                    "actor" to actor.executedBy,
                    "action" to "SPACE_STATUS_CHANGED",
                    "target" to mapOf("namespace" to "community", "type" to "space", "id" to id),
                    "reason" to code,
                    "time" to now.truncatedTo(java.time.temporal.ChronoUnit.MILLIS),
                    "before" to mapOf("state" to "SPACE_${space.status}"),
                    "after" to mapOf("state" to "SPACE_$target"),
                    "requestId" to requestId,
                    "correlationid" to event,
                )
            jdbc
                .sql("INSERT INTO space_admin_audit VALUES (?,?::jsonb)")
                .params(requestId, mapper.writeValueAsString(audit))
                .update()
            space.copy(status = target, updatedAt = now)
        }
}
