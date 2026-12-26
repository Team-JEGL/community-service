package com.github.teamjegl.community.space

import com.github.teamjegl.common.core.UuidV7Generator
import com.github.teamjegl.community.CommunitySettings
import com.github.teamjegl.community.event.CommunityEvents
import com.github.teamjegl.community.event.CommunityOutbox
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.stereotype.Repository
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.time.Instant
import java.util.UUID

/**
 * Opens a CREW below GLOBAL by PERMISSION (OPENING_FLOW O2). All steps share one transaction, so an opening is either
 * completed or leaves nothing behind. The other opening paths belong to phase 2.
 */
@Service
@Transactional
class OpeningService(
    private val settings: CommunitySettings,
    private val openings: OpeningStore,
    private val spaces: SpaceStore,
    private val memberships: MembershipStore,
    private val transitions: StatusTransitions,
    private val idempotency: Idempotency,
    private val outbox: CommunityOutbox,
) {
    private val ids = UuidV7Generator()

    fun open(
        key: RequestKey,
        request: OpeningRequest,
    ): SpaceOpening =
        idempotency.once(key, request, SpaceOpening::class.java) {
            requirePhaseOne(request)
            val now = currentTime()
            requireValidSchedule(request.scheduledStartAt, request.scheduledEndAt, now)
            spaces.lockOpenings(key.userId)
            if (spaces.countOpenCrews(key.userId) >= settings.crew.maxOpenPerUser) throw spaceLimitExceeded()
            create(key.userId, request, now)
        }

    @Transactional(readOnly = true)
    fun get(
        openingId: UUID,
        userId: UUID,
    ): SpaceOpening {
        val opening = openings.find(openingId)
        return opening?.takeIf { it.requestedBy.executedBy.id == userId } ?: throw openingNotFound()
    }

    /** The answer does not depend on whether the parent exists, so it reveals nothing about other spaces. */
    private fun requirePhaseOne(request: OpeningRequest) {
        if (request.method != OpeningMethod.PERMISSION || request.type == SpaceType.CHANNEL) {
            throw openingMethodNotAllowed()
        }
        if (request.type == SpaceType.TEAM || request.parentId != settings.globalSpaceId) throw policyPending()
    }

    private fun create(
        userId: UUID,
        request: OpeningRequest,
        now: Instant,
    ): SpaceOpening {
        val requester = ActorContext.user(userId)
        val draft = draft(userId, request, now)
        val limit = request.memberLimit
        val policy =
            SpacePolicy(
                spaceId = draft.spaceId,
                policyVersion = draft.policyVersion,
                joinPolicy = request.joinPolicy,
                memberLimit = if (limit.given) limit.value else settings.space.memberLimit.default,
                discoveryPolicy = request.discoveryPolicy,
                updatedAt = now,
                updatedBy = requester,
            )
        val opening =
            SpaceOpening(
                openingId = ids.next(),
                spaceId = draft.spaceId,
                type = draft.type,
                method = request.method,
                status = "COMPLETED",
                requestedBy = requester,
                createdAt = now,
                settledAt = now,
            )
        check(spaces.insert(draft, policy)) { "A new space ID already exists" }
        val created = outbox.append(CommunityEvents.spaceCreated(draft, policy, opening.openingId, requester))

        val founder =
            Membership(
                draft.spaceId,
                userId,
                SpaceRole.OWNER,
                JoinedVia.FOUNDER,
                joinedAt = now,
                membershipVersion = 1,
                draft.policyVersion,
            )
        memberships.insert(founder)
        outbox.append(CommunityEvents.founderJoined(draft, founder), created)

        val scheduled = request.scheduledStartAt?.isAfter(now) == true
        val system = ActorContext.system(settings.systemPrincipalId)
        transitions.move(
            draft,
            if (scheduled) SpaceStatus.SCHEDULED else SpaceStatus.ACTIVE,
            StatusCause(StatusReason.OPENING_COMPLETED, system),
            now,
            created,
        )
        openings.insert(opening)
        outbox.append(CommunityEvents.openingSettled(opening), created)
        return opening
    }

    private fun draft(
        userId: UUID,
        request: OpeningRequest,
        now: Instant,
    ) = CommunitySpace(
        spaceId = ids.next(),
        type = request.type,
        parentId = request.parentId,
        rootChannelId = null,
        ownerRef = PrincipalRef(PrincipalType.USER, userId),
        status = SpaceStatus.DRAFT,
        policyVersion = 1,
        name = request.name,
        description = request.description,
        temporary = request.temporary,
        scheduledStartAt = request.scheduledStartAt,
        scheduledEndAt = request.scheduledEndAt,
        memberCount = 1,
        createdAt = now,
        updatedAt = now,
    )
}

@Repository
class OpeningStore(
    private val jdbc: JdbcClient,
) {
    fun insert(opening: SpaceOpening) {
        jdbc
            .sql(
                """
                INSERT INTO space_opening (
                    opening_id, space_id, type, method, status, requested_by, created_at, settled_at
                ) VALUES (:id, :spaceId, :type, :method, :status, :requestedBy, :createdAt, :settledAt)
                """.trimIndent(),
            ).param("id", opening.openingId)
            .param("spaceId", opening.spaceId)
            .param("type", opening.type.name)
            .param("method", opening.method.name)
            .param("status", opening.status)
            .param("requestedBy", opening.requestedBy.executedBy.id)
            .param("createdAt", opening.createdAt.utc())
            .param("settledAt", opening.settledAt.utc())
            .update()
    }

    fun find(openingId: UUID): SpaceOpening? =
        jdbc
            .sql("SELECT * FROM space_opening WHERE opening_id = :id")
            .param("id", openingId)
            .query { row, _ ->
                SpaceOpening(
                    openingId = row.uuid("opening_id"),
                    spaceId = row.uuid("space_id"),
                    type = SpaceType.valueOf(row.getString("type")),
                    method = OpeningMethod.valueOf(row.getString("method")),
                    status = row.getString("status"),
                    requestedBy = ActorContext.user(row.uuid("requested_by")),
                    createdAt = checkNotNull(row.instant("created_at")),
                    settledAt = checkNotNull(row.instant("settled_at")),
                )
            }.optional()
            .orElse(null)
}
