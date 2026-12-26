package com.github.teamjegl.community.space

import com.github.teamjegl.community.event.CommunityEvents
import com.github.teamjegl.community.event.CommunityOutbox
import org.springframework.stereotype.Component
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.UUID

/** PostgreSQL stores microseconds, so events and responses must not carry more. */
internal fun currentTime(): Instant = Instant.now().truncatedTo(ChronoUnit.MICROS)

object ETags {
    /** Covers everything in the view that can change: policy and member changes leave the space version alone. */
    fun of(record: SpaceRecord) = "\"${record.version}-${record.space.policyVersion}-${record.space.memberCount ?: 0}\""

    fun of(policy: SpacePolicy) = "\"${policy.policyVersion}\""

    /** RFC 9110 If-Match: `*` or a list of entity tags. Weak tags never match. */
    fun require(
        ifMatch: String?,
        current: String,
    ) {
        if (ifMatch == null) return
        if (ifMatch.split(',').map(String::trim).none { it == "*" || it == current }) throw preconditionFailed()
    }
}

/** Moves a space to its next status and records the event. The caller checks that the move is allowed. */
@Component
class StatusTransitions(
    private val spaces: SpaceStore,
    private val outbox: CommunityOutbox,
) {
    fun move(
        space: CommunitySpace,
        target: SpaceStatus,
        cause: StatusCause,
        at: Instant,
        firstEvent: UUID? = null,
    ): UUID {
        spaces.updateStatus(space.spaceId, target, cause.note, at)
        return outbox.append(CommunityEvents.statusChanged(space, target, cause, at), firstEvent)
    }
}

data class StatusCause(
    val reason: StatusReason,
    val changedBy: ActorContext,
    val note: String? = null,
)

@Service
@Transactional
class SpaceService(
    private val access: SpaceAccess,
    private val spaces: SpaceStore,
    private val transitions: StatusTransitions,
    private val idempotency: Idempotency,
    private val outbox: CommunityOutbox,
) {
    @Transactional(readOnly = true)
    fun get(
        spaceId: UUID,
        userId: UUID,
    ): SpaceRecord = access.visible(spaceId, userId).record

    @Transactional(readOnly = true)
    fun policy(
        spaceId: UUID,
        userId: UUID,
    ): SpacePolicy = access.read(spaceId, userId, Permission.SPACE_VIEW).record.policy

    @Transactional(readOnly = true)
    fun roles(
        spaceId: UUID,
        userId: UUID,
    ): SpaceRoleList {
        val space = access.read(spaceId, userId, Permission.SPACE_VIEW).space
        return SpaceRoleList(
            spaceId,
            space.policyVersion,
            SpaceRole.entries.map { RolePermissions(it, it.permissions) },
        )
    }

    fun update(
        spaceId: UUID,
        userId: UUID,
        patch: SpacePatch,
        ifMatch: String?,
    ): CommunitySpace {
        val visible = access.write(spaceId, userId)
        visible.require(Permission.SPACE_UPDATE)
        ETags.require(ifMatch, ETags.of(visible.record))
        val now = currentTime()
        val patched = patch.applyTo(visible.space, now)
        if (patched == visible.space) return patched
        val updated = patched.copy(updatedAt = now)
        spaces.updateDetails(updated)
        return updated
    }

    fun changeStatus(
        spaceId: UUID,
        key: RequestKey,
        request: StatusRequest,
    ): CommunitySpace =
        idempotency.once(key, listOf(spaceId, request), CommunitySpace::class.java) {
            spaces.lock(spaceId)
            val visible = access.visible(spaceId, key.userId)
            val space = visible.space
            // GLOBAL never changes its status, whoever asks.
            if (space.type == SpaceType.GLOBAL) throw statusConflict()
            val closing = request.targetStatus == SpaceStatus.CLOSED
            val actor = visible.require(if (closing) Permission.SPACE_CLOSE else Permission.SPACE_ARCHIVE)
            val allowed = if (closing) space.status.open else space.status == SpaceStatus.CLOSED
            if (!allowed) throw statusConflict()
            val reason =
                if (closing) StatusReason.CLOSED_BY_SPACE_MANAGER else StatusReason.ARCHIVED_BY_SPACE_MANAGER
            val now = currentTime()
            val cause = StatusCause(reason, ActorContext.roleHolder(space, actor), request.note)
            transitions.move(space, request.targetStatus, cause, now)
            space.copy(status = request.targetStatus, updatedAt = now)
        }

    fun updatePolicy(
        spaceId: UUID,
        userId: UUID,
        patch: PolicyPatch,
        ifMatch: String?,
    ): SpacePolicy {
        val visible = access.write(spaceId, userId)
        val actor = visible.require(Permission.SPACE_POLICY_UPDATE)
        val current = visible.record.policy
        ETags.require(ifMatch, ETags.of(current))
        val patched = patch.applyTo(current)
        if (patched == current) return current
        val updated =
            patched.copy(
                policyVersion = current.policyVersion + 1,
                updatedAt = currentTime(),
                updatedBy = ActorContext.roleHolder(visible.space, actor),
            )
        spaces.updatePolicy(updated)
        outbox.append(CommunityEvents.policyUpdated(visible.space, current, updated))
        return updated
    }
}
