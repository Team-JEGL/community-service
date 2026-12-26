package com.github.teamjegl.community.space

import com.github.teamjegl.community.event.CommunityEvents
import com.github.teamjegl.community.event.CommunityOutbox
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.util.UUID

@Service
@Transactional
class MembershipService(
    private val access: SpaceAccess,
    private val spaces: SpaceStore,
    private val memberships: MembershipStore,
    private val outbox: CommunityOutbox,
) {
    @Transactional(readOnly = true)
    fun mySpaces(
        userId: UUID,
        type: SpaceType?,
        page: PageRequest,
    ): Page<MySpace> = memberships.spacesOf(userId, type, page)

    @Transactional(readOnly = true)
    fun members(
        spaceId: UUID,
        userId: UUID,
        page: PageRequest,
    ): Page<Membership> {
        access.read(spaceId, userId, Permission.MEMBER_LIST)
        return memberships.members(spaceId, page)
    }

    @Transactional(readOnly = true)
    fun member(
        spaceId: UUID,
        userId: UUID,
        memberId: UUID,
    ): Membership {
        access.read(spaceId, userId, Permission.MEMBER_LIST)
        return memberships.find(spaceId, memberId) ?: throw membershipNotFound()
    }

    /** ROLES.md chapter 3 decides which roles may change whom. */
    fun changeRole(
        spaceId: UUID,
        userId: UUID,
        memberId: UUID,
        role: SpaceRole,
    ): Membership {
        val visible = access.write(spaceId, userId)
        val actor = visible.require(Permission.MEMBER_ROLE_CHANGE)
        if (memberId == userId) {
            throw if (actor.role == SpaceRole.OWNER && role != SpaceRole.OWNER) lastManager() else permissionDenied()
        }
        val target = memberships.find(spaceId, memberId) ?: throw membershipNotFound()
        val allowed =
            actor.role == SpaceRole.OWNER || (target.role == SpaceRole.MEMBER && role == SpaceRole.ADMIN)
        ensure(allowed) { permissionDenied() }
        if (target.role == role) return target
        return if (role == SpaceRole.OWNER) {
            transferOwnership(visible, target)
        } else {
            changeRole(RoleChange(visible.space, actor, target, role)).first
        }
    }

    /** The old owner steps down first, so that no moment and no event order shows two owners. */
    private fun transferOwnership(
        visible: VisibleSpace,
        target: Membership,
    ): Membership {
        val owner = visible.require(Permission.SPACE_OWNERSHIP_TRANSFER)
        val space = visible.space
        val (_, stepDown) = changeRole(RoleChange(space, owner, owner, SpaceRole.ADMIN))
        spaces.updateOwner(space.spaceId, target.userId, currentTime())
        return changeRole(RoleChange(space, owner, target, SpaceRole.OWNER), stepDown).first
    }

    private data class RoleChange(
        val space: CommunitySpace,
        val actor: Membership,
        val target: Membership,
        val role: SpaceRole,
    )

    private fun changeRole(
        change: RoleChange,
        firstEvent: UUID? = null,
    ): Pair<Membership, UUID> {
        val changed = memberships.changeRole(change.target, change.role)
        val changedBy = ActorContext.roleHolder(change.space, change.actor)
        val event = CommunityEvents.roleChanged(change.space, change.target, changed, changedBy, currentTime())
        return changed to outbox.append(event, firstEvent)
    }

    /** Leaves the space when [memberId] is the caller, otherwise removes that member. */
    fun remove(
        spaceId: UUID,
        userId: UUID,
        memberId: UUID,
    ) {
        val visible = access.write(spaceId, userId)
        if (memberId == userId) {
            val member = visible.membership ?: throw permissionDenied()
            ensure(member.role != SpaceRole.OWNER) { lastManager() }
            end(visible.space, member, removedBy = null)
            return
        }
        val actor = visible.require(Permission.MEMBER_REMOVE)
        // The contract's 204 means "is not a member", so repeating a removal succeeds.
        val target = memberships.find(spaceId, memberId) ?: return
        val allowed =
            target.role == SpaceRole.MEMBER || (actor.role == SpaceRole.OWNER && target.role == SpaceRole.ADMIN)
        ensure(allowed) { permissionDenied() }
        end(visible.space, target, removedBy = ActorContext.roleHolder(visible.space, actor))
    }

    private fun end(
        space: CommunitySpace,
        member: Membership,
        removedBy: ActorContext?,
    ) {
        val now = currentTime()
        memberships.end(member, now)
        outbox.append(CommunityEvents.memberLeft(space, member, removedBy, now))
    }
}
