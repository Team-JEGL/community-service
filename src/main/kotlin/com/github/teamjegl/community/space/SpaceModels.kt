package com.github.teamjegl.community.space

import com.github.teamjegl.community.space.Permission.INVITATION_ISSUE
import com.github.teamjegl.community.space.Permission.INVITATION_LIST
import com.github.teamjegl.community.space.Permission.JOIN_REQUEST_REVIEW
import com.github.teamjegl.community.space.Permission.MEMBER_LIST
import com.github.teamjegl.community.space.Permission.MEMBER_REMOVE
import com.github.teamjegl.community.space.Permission.MEMBER_ROLE_CHANGE
import com.github.teamjegl.community.space.Permission.SPACE_VIEW
import java.time.Instant
import java.util.UUID

enum class SpaceType { GLOBAL, CHANNEL, CREW, TEAM }

enum class SpaceStatus {
    DRAFT,
    SCHEDULED,
    ACTIVE,
    CLOSED,
    ARCHIVED,
    ;

    /** Only open spaces expose their records or accept writes (ACCESS_DECISION 2.1, step 3). */
    val open: Boolean get() = this == SCHEDULED || this == ACTIVE
}

enum class StatusReason {
    OPENING_COMPLETED,
    SCHEDULE_STARTED,
    SCHEDULE_ENDED,
    CLOSED_BY_SPACE_MANAGER,
    ARCHIVED_BY_SPACE_MANAGER,
    CLOSED_BY_PLATFORM_ADMIN,
    ARCHIVED_BY_PLATFORM_ADMIN,
}

enum class JoinPolicy { OPEN, APPROVAL_REQUIRED, INVITATION_ONLY }

enum class JoinedVia { FOUNDER, INVITATION, JOIN_REQUEST }

enum class MembershipEndReason { LEFT, REMOVED }

enum class OpeningMethod { PERMISSION, ENTITLEMENT_ITEM, AI_EVENT }

enum class Permission {
    SPACE_VIEW,
    SPACE_UPDATE,
    SPACE_CLOSE,
    SPACE_ARCHIVE,
    SPACE_POLICY_UPDATE,
    SPACE_CREATE_CHILD,
    SPACE_OWNERSHIP_TRANSFER,
    MEMBER_LIST,
    MEMBER_REMOVE,
    MEMBER_ROLE_CHANGE,
    JOIN_REQUEST_REVIEW,
    INVITATION_ISSUE,
    INVITATION_LIST,
    EXTERNAL_BINDING_VIEW,
    EXTERNAL_BINDING_MANAGE,
}

/** The role to permission mapping of D-V41-93. It is the same in every space. */
enum class SpaceRole(
    val permissions: List<Permission>,
) {
    OWNER(Permission.entries),
    ADMIN(
        listOf(
            SPACE_VIEW,
            MEMBER_LIST,
            MEMBER_REMOVE,
            MEMBER_ROLE_CHANGE,
            JOIN_REQUEST_REVIEW,
            INVITATION_ISSUE,
            INVITATION_LIST,
        ),
    ),
    MEMBER(listOf(SPACE_VIEW, MEMBER_LIST)),
}

enum class PrincipalType { USER, GROUP, SYSTEM }

data class PrincipalRef(
    val type: PrincipalType,
    val id: UUID,
)

data class Authority(
    val spaceId: UUID,
    val role: SpaceRole,
)

/** In whose name an action happened ([principal]) and who carried it out ([executedBy]). */
data class ActorContext(
    val principal: PrincipalRef,
    val executedBy: PrincipalRef,
    val authority: Authority? = null,
) {
    companion object {
        fun user(id: UUID): ActorContext = PrincipalRef(PrincipalType.USER, id).let { ActorContext(it, it) }

        fun system(id: UUID): ActorContext = PrincipalRef(PrincipalType.SYSTEM, id).let { ActorContext(it, it) }

        /** A role holder acts in the name of a CREW or TEAM. PrincipalRef has no type for a CHANNEL. */
        fun roleHolder(
            space: CommunitySpace,
            member: Membership,
        ): ActorContext {
            val user = PrincipalRef(PrincipalType.USER, member.userId)
            val group = space.type == SpaceType.CREW || space.type == SpaceType.TEAM
            return ActorContext(
                principal = if (group) PrincipalRef(PrincipalType.GROUP, space.spaceId) else user,
                executedBy = user,
                authority = Authority(space.spaceId, member.role),
            )
        }
    }
}

data class CommunitySpace(
    val spaceId: UUID,
    val type: SpaceType,
    val parentId: UUID?,
    val rootChannelId: UUID?,
    val ownerRef: PrincipalRef,
    val status: SpaceStatus,
    val policyVersion: Int,
    val name: String,
    val description: String?,
    val temporary: Boolean,
    val scheduledStartAt: Instant?,
    val scheduledEndAt: Instant?,
    val memberCount: Int?,
    val createdAt: Instant,
    val updatedAt: Instant,
)

data class SpacePolicy(
    val spaceId: UUID,
    val policyVersion: Int,
    val joinPolicy: JoinPolicy,
    val memberLimit: Int?,
    val discoveryPolicy: String?,
    val updatedAt: Instant,
    val updatedBy: ActorContext,
) {
    // Undecided policies stay null and have no storage: C1-P01, C1-P02 and C1-P04.
    val parentMembershipRule: String? get() = null
    val retentionPolicy: String? get() = null
    val defaultPublication: Any? get() = null
}

/** One stored space: its public view, its policy and the version of the space row. */
data class SpaceRecord(
    val space: CommunitySpace,
    val policy: SpacePolicy,
    val version: Long,
)

data class Membership(
    val spaceId: UUID,
    val userId: UUID,
    val role: SpaceRole,
    val joinedVia: JoinedVia,
    val joinedAt: Instant,
    val membershipVersion: Int,
    val policyVersion: Int,
) {
    val permissions: List<Permission> get() = role.permissions
}

data class MySpace(
    val space: CommunitySpace,
    val membership: Membership,
)

data class RolePermissions(
    val roleKey: SpaceRole,
    val permissions: List<Permission>,
)

data class SpaceRoleList(
    val spaceId: UUID,
    val policyVersion: Int,
    val items: List<RolePermissions>,
)

/** A completed PERMISSION opening (OPENING_FLOW row O2), the only state that phase 1 stores. */
data class SpaceOpening(
    val openingId: UUID,
    val spaceId: UUID,
    val type: SpaceType,
    val method: OpeningMethod,
    val status: String,
    val requestedBy: ActorContext,
    val createdAt: Instant,
    val settledAt: Instant,
    val assetOutcome: String = "NONE",
    val entitlementItemRef: String? = null,
    val assetReservationId: UUID? = null,
    val notReservedBasis: String? = null,
    val failureCode: String? = null,
)
