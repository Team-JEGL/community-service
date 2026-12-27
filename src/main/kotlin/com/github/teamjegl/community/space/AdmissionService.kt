package com.github.teamjegl.community.space

import com.github.teamjegl.community.event.CommunityEvent
import com.github.teamjegl.community.event.CommunityEvents
import com.github.teamjegl.community.event.CommunityOutbox
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.util.UUID

data class Issued(
    val row: Admission,
    val created: Boolean,
)

data class InviteInput(
    val inviteeId: UUID,
    val message: String?,
)

private fun missingRequest() = CommunityFailure(404, "COMMUNITY_JOIN_REQUEST_NOT_FOUND")

private fun missingInvitation() = CommunityFailure(404, "COMMUNITY_INVITATION_NOT_FOUND")

private fun notPending() = CommunityFailure(409, "COMMUNITY_INVITATION_NOT_PENDING")

@Service
class AdmissionService(
    private val store: AdmissionStore,
    private val spaces: SpaceStore,
    private val members: MembershipStore,
    private val access: SpaceAccess,
    private val keys: Idempotency,
    private val social: SocialLookup,
    private val outbox: CommunityOutbox,
) {
    @Transactional
    fun apply(
        space: UUID,
        key: RequestKey,
    ) = keys.once(key, space, Admission::class.java) {
        val record = locked(space)
        ensure(record.space.type == SpaceType.CREW && record.space.parentId == spaces.globalId) { spaceNotFound() }
        ensure(record.policy.joinPolicy != JoinPolicy.INVITATION_ONLY) {
            CommunityFailure(409, "COMMUNITY_JOIN_NOT_ALLOWED")
        }
        checkCapacity(record, key.userId)
        val row = store.pending(space, key.userId, false) ?: Admission(store.next(), space, key.userId, currentTime())
        if (record.policy.joinPolicy == JoinPolicy.OPEN) approve(record, row) else store.save(row)
    }

    private fun locked(space: UUID): SpaceRecord {
        spaces.lock(space)
        return spaces.find(space)?.takeIf { it.space.status.open } ?: throw spaceNotFound()
    }

    private fun checkCapacity(
        record: SpaceRecord,
        user: UUID,
    ) {
        ensure(members.find(record.space.spaceId, user) == null) { CommunityFailure(409, "COMMUNITY_ALREADY_MEMBER") }
        ensure(
            (record.space.memberCount ?: 0) < minOf(record.policy.memberLimit ?: spaces.maxMembers, spaces.maxMembers),
        ) { CommunityFailure(409, "COMMUNITY_SPACE_FULL") }
    }

    fun review(
        space: UUID,
        id: UUID,
        user: UUID,
        approve: Boolean,
    ): Admission {
        if (approve) {
            access.checkManager(space, user, Permission.JOIN_REQUEST_REVIEW)
            val row = store.find(id, false)?.takeIf { it.spaceId == space } ?: throw missingRequest()
            social.verify(user, row.userId, missingRequest())
        }
        return store.atomic { reviewLocked(space, id, user, approve) }
    }

    private fun reviewLocked(
        space: UUID,
        id: UUID,
        user: UUID,
        approve: Boolean,
    ): Admission {
        spaces.lock(space)
        val request = store.find(id, false)?.takeIf { it.spaceId == space }
        val cancel = !approve && request?.userId == user
        val manager = if (cancel) null else access.write(space, user)
        val actor = manager?.let { ActorContext.roleHolder(it.space, it.require(Permission.JOIN_REQUEST_REVIEW)) }
        val row = request ?: throw missingRequest()
        if (row.status != "PENDING") {
            ensure(!approve || row.status == "APPROVED") { CommunityFailure(409, "COMMUNITY_JOIN_REQUEST_NOT_PENDING") }
            return row
        }
        return if (approve) {
            approve(requireNotNull(manager).record, row.copy(actor = actor))
        } else {
            store.save(
                row.copy(
                    actor = actor,
                    status = if (cancel) "CANCELLED" else "REJECTED",
                    respondedAt = currentTime(),
                ),
            )
        }
    }

    private fun actor(
        space: UUID,
        user: UUID,
        permission: Permission,
    ): ActorContext {
        val visible = access.read(space, user, permission)
        return ActorContext.roleHolder(visible.space, visible.require(permission))
    }

    private fun approve(
        record: SpaceRecord,
        row: Admission,
    ): Admission {
        val member = join(record, row, JoinedVia.JOIN_REQUEST)
        return store.save(row.copy(status = "APPROVED", respondedAt = member.joinedAt))
    }

    private fun join(
        record: SpaceRecord,
        row: Admission,
        via: JoinedVia,
    ): Membership {
        checkCapacity(record, row.userId)
        val member =
            Membership(
                row.spaceId,
                row.userId,
                SpaceRole.MEMBER,
                via,
                currentTime(),
                store.version(row.spaceId, row.userId),
                record.space.policyVersion,
            )
        members.insert(member)
        store.closeAlternatives(row, member.joinedAt)
        val invitation = via == JoinedVia.INVITATION
        outbox.append(
            CommunityEvents.memberJoined(
                record.space,
                member,
                if (invitation) row.id else null,
                if (invitation) null else row.id,
                if (invitation) null else row.actor,
            ),
        )
        return member
    }

    fun issue(
        space: UUID,
        key: RequestKey,
        input: InviteInput,
    ): Issued {
        access.checkManager(space, key.userId, Permission.INVITATION_ISSUE)
        val missing = CommunityFailure(404, "COMMUNITY_INVITEE_NOT_FOUND")
        social.verify(key.userId, input.inviteeId, missing)
        ensure(store.known(input.inviteeId)) { missing }
        return store.atomic { issueLocked(space, key, input) }
    }

    private fun issueLocked(
        space: UUID,
        key: RequestKey,
        input: InviteInput,
    ): Issued {
        val record = access.write(space, key.userId).record
        val issuer = actor(space, key.userId, Permission.INVITATION_ISSUE)
        return keys.once(key, listOf(space, input), Issued::class.java) {
            ensure(members.find(space, input.inviteeId) == null) { CommunityFailure(409, "COMMUNITY_ALREADY_MEMBER") }
            val existing = store.pending(space, input.inviteeId, true)
            if (existing != null) return@once Issued(existing, false)
            val now = currentTime()
            val expires = now.plus(spaces.invitationTtl)
            val row =
                store.save(
                    Admission(store.next(), space, input.inviteeId, now, expires, issuer, input.message),
                )
            outbox.append(
                CommunityEvent(
                    "community.membership.invitation-created.v1",
                    CommunityEvents.MEMBERSHIP_TOPIC,
                    space,
                    now,
                    mapOf(
                        "spaceId" to space,
                        "spaceType" to record.space.type,
                        "invitationId" to row.id,
                        "inviteeId" to row.userId,
                        "issuedBy" to issuer,
                        "createdAt" to now,
                        "expiresAt" to row.expiresAt,
                    ),
                ),
            )
            Issued(row, true)
        }
    }

    private fun recipient(
        id: UUID,
        user: UUID,
    ) = store.find(id, true)?.takeIf { it.userId == user } ?: throw missingInvitation()

    fun accept(
        id: UUID,
        user: UUID,
    ): Membership {
        val invitation = recipient(id, user)
        social.verify(user, requireNotNull(invitation.actor).executedBy.id, missingInvitation())
        return store.atomic { acceptLocked(invitation, user) }
    }

    private fun acceptLocked(
        invitation: Admission,
        user: UUID,
    ): Membership {
        val record = locked(invitation.spaceId)
        val row = recipient(invitation.id, user)
        row.acceptance?.let { return it }
        ensure(!row.expired() && row.status == "PENDING") { notPending() }
        val member = join(record, row, JoinedVia.INVITATION)
        store.save(row.copy(status = "ACCEPTED", respondedAt = member.joinedAt, acceptance = member))
        return member
    }

    @Transactional
    fun dismiss(
        id: UUID,
        user: UUID,
        space: UUID? = null,
    ) {
        val target = space ?: recipient(id, user).spaceId
        if (space != null) {
            access.write(space, user)
            actor(space, user, Permission.INVITATION_ISSUE)
        } else {
            spaces.lock(target)
        }
        val row = store.find(id, true)?.takeIf { it.spaceId == target } ?: throw missingInvitation()
        ensure(!row.expired() && row.status != "EXPIRED") { notPending() }
        if (row.status == "PENDING") {
            val status = if (space == null) "DECLINED" else "REVOKED"
            store.save(row.copy(status = status, respondedAt = currentTime()))
        }
    }
}
