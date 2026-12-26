package com.github.teamjegl.community.space

import org.springframework.stereotype.Component
import java.util.UUID

/** A space that the caller may know about. Only GLOBAL is visible without a membership. */
data class VisibleSpace(
    val record: SpaceRecord,
    val membership: Membership?,
) {
    val space: CommunitySpace get() = record.space

    /** The membership when its role holds [permission]. GLOBAL has no roles, so nothing is permitted there. */
    fun require(permission: Permission): Membership {
        val permitted = membership?.takeIf { permission in it.role.permissions }
        return permitted ?: throw permissionDenied()
    }
}

/** Decides what a user may see and do, following ACCESS_DECISION chapter 2. */
@Component
class SpaceAccess(
    private val spaces: SpaceStore,
    private val memberships: MembershipStore,
) {
    fun visible(
        spaceId: UUID,
        userId: UUID,
    ): VisibleSpace {
        val record = spaces.find(spaceId) ?: throw spaceNotFound()
        val membership = memberships.find(spaceId, userId)
        if (membership == null && record.space.type != SpaceType.GLOBAL) throw spaceNotFound()
        return VisibleSpace(record, membership)
    }

    /** Records inside a space that is not open are hidden even from its members until C1-P02 is decided. */
    fun read(
        spaceId: UUID,
        userId: UUID,
        permission: Permission,
    ): VisibleSpace {
        val visible = visible(spaceId, userId)
        if (!visible.space.status.open) throw spaceNotFound()
        visible.require(permission)
        return visible
    }

    /** Locks the space for a change. The caller still has to check the permission. */
    fun write(
        spaceId: UUID,
        userId: UUID,
    ): VisibleSpace {
        spaces.lock(spaceId)
        val visible = visible(spaceId, userId)
        if (!visible.space.status.open) throw statusConflict()
        return visible
    }

    fun checkManager(
        space: UUID,
        user: UUID,
        permission: Permission,
    ) {
        val visible = visible(space, user)
        ensure(visible.space.status.open) { statusConflict() }
        visible.require(permission)
    }
}
