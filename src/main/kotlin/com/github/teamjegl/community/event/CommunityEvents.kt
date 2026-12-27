package com.github.teamjegl.community.event

import com.github.teamjegl.community.space.ActorContext
import com.github.teamjegl.community.space.CommunitySpace
import com.github.teamjegl.community.space.Membership
import com.github.teamjegl.community.space.MembershipEndReason
import com.github.teamjegl.community.space.SpaceOpening
import com.github.teamjegl.community.space.SpacePolicy
import com.github.teamjegl.community.space.SpaceStatus
import com.github.teamjegl.community.space.StatusCause
import java.time.Instant
import java.util.UUID

/** An event of one space. The space ID is the subject and the partition key of every community event. */
data class CommunityEvent(
    val type: String,
    val topic: String,
    val spaceId: UUID,
    val at: Instant,
    val data: Map<String, Any?>,
) {
    /** CloudEvents envelope 1.5.0. [firstEvent] is the event that started the same user action, if any. */
    fun envelope(
        id: UUID,
        firstEvent: UUID?,
    ): Map<String, Any> =
        buildMap {
            put("specversion", "1.0")
            put("id", id)
            put("source", "/community-service")
            put("type", type)
            put("subject", "space/$spaceId")
            put("time", at)
            put("datacontenttype", "application/json")
            put("dataschema", "urn:team-jegl:contracts:community-service:event:$type")
            put("partitionkey", spaceId)
            put("correlationid", firstEvent ?: id)
            firstEvent?.let { put("causationid", it) }
            put("data", data)
        }
}

/** Space and membership events. */
object CommunityEvents {
    const val SPACE_TOPIC = "community.space.events"
    const val MEMBERSHIP_TOPIC = "community.membership.events"
    const val POLICY_TOPIC = "community.policy.events"

    fun spaceCreated(
        space: CommunitySpace,
        policy: SpacePolicy,
        openingId: UUID?,
        createdBy: ActorContext,
    ) = CommunityEvent(
        "community.space.created.v1",
        SPACE_TOPIC,
        space.spaceId,
        space.createdAt,
        mapOf(
            "spaceId" to space.spaceId,
            "type" to space.type,
            "parentId" to space.parentId,
            "rootChannelId" to space.rootChannelId,
            "ownerRef" to space.ownerRef,
            "status" to space.status,
            "policyVersion" to space.policyVersion,
            "name" to space.name,
            "joinPolicy" to policy.joinPolicy,
            "memberLimit" to policy.memberLimit,
            "temporary" to space.temporary,
            "scheduledStartAt" to space.scheduledStartAt,
            "scheduledEndAt" to space.scheduledEndAt,
            "openingId" to openingId,
            "createdBy" to createdBy,
            "createdAt" to space.createdAt,
        ),
    )

    fun statusChanged(
        space: CommunitySpace,
        target: SpaceStatus,
        cause: StatusCause,
        at: Instant,
    ) = CommunityEvent(
        "community.space.status-changed.v1",
        SPACE_TOPIC,
        space.spaceId,
        at,
        mapOf(
            "spaceId" to space.spaceId,
            "type" to space.type,
            "rootChannelId" to space.rootChannelId,
            "fromStatus" to space.status,
            "toStatus" to target,
            "reason" to cause.reason,
            "policyVersion" to space.policyVersion,
            "changedBy" to cause.changedBy,
            "changedAt" to at,
        ),
    )

    fun openingSettled(opening: SpaceOpening) =
        CommunityEvent(
            "community.space.opening-settled.v1",
            SPACE_TOPIC,
            opening.spaceId,
            opening.settledAt,
            mapOf(
                "openingId" to opening.openingId,
                "spaceId" to opening.spaceId,
                "type" to opening.type,
                "method" to opening.method,
                "outcome" to opening.status,
                "assetOutcome" to opening.assetOutcome,
                "notReservedBasis" to opening.notReservedBasis,
                "failureCode" to opening.failureCode,
                "entitlementItemRef" to opening.entitlementItemRef,
                "assetReservationId" to opening.assetReservationId,
                "requestedBy" to opening.requestedBy,
                "settledAt" to opening.settledAt,
            ),
        )

    fun memberJoined(
        space: CommunitySpace,
        founder: Membership,
        invitationId: UUID? = null,
        joinRequestId: UUID? = null,
        approvedBy: ActorContext? = null,
    ) = CommunityEvent(
        "community.membership.member-joined.v1",
        MEMBERSHIP_TOPIC,
        space.spaceId,
        founder.joinedAt,
        mapOf(
            "spaceId" to space.spaceId,
            "spaceType" to space.type,
            "userId" to founder.userId,
            "role" to founder.role,
            "joinedVia" to founder.joinedVia,
            "invitationId" to invitationId,
            "joinRequestId" to joinRequestId,
            "approvedBy" to approvedBy,
            "membershipVersion" to founder.membershipVersion,
            "joinedAt" to founder.joinedAt,
        ),
    )

    /** Without [removedBy] the member left on their own. */
    fun memberLeft(
        space: CommunitySpace,
        member: Membership,
        removedBy: ActorContext?,
        at: Instant,
    ) = CommunityEvent(
        "community.membership.member-left.v1",
        MEMBERSHIP_TOPIC,
        space.spaceId,
        at,
        mapOf(
            "spaceId" to space.spaceId,
            "spaceType" to space.type,
            "userId" to member.userId,
            "reason" to if (removedBy == null) MembershipEndReason.LEFT else MembershipEndReason.REMOVED,
            "removedBy" to removedBy,
            "membershipVersion" to member.membershipVersion,
            "leftAt" to at,
        ),
    )

    fun roleChanged(
        space: CommunitySpace,
        previous: Membership,
        changed: Membership,
        changedBy: ActorContext,
        at: Instant,
    ) = CommunityEvent(
        "community.membership.role-changed.v1",
        MEMBERSHIP_TOPIC,
        space.spaceId,
        at,
        mapOf(
            "spaceId" to space.spaceId,
            "spaceType" to space.type,
            "userId" to changed.userId,
            "previousRole" to previous.role,
            "newRole" to changed.role,
            "changedBy" to changedBy,
            "membershipVersion" to changed.membershipVersion,
            "changedAt" to at,
        ),
    )

    /** Names the changed fields only. Consumers read the values through `getSpacePolicy`. */
    fun policyUpdated(
        space: CommunitySpace,
        previous: SpacePolicy,
        updated: SpacePolicy,
    ) = CommunityEvent(
        "community.policy.updated.v1",
        POLICY_TOPIC,
        space.spaceId,
        updated.updatedAt,
        mapOf(
            "spaceId" to space.spaceId,
            "spaceType" to space.type,
            "previousPolicyVersion" to previous.policyVersion,
            "policyVersion" to updated.policyVersion,
            "changedFields" to
                listOfNotNull(
                    "joinPolicy".takeIf { previous.joinPolicy != updated.joinPolicy },
                    "memberLimit".takeIf { previous.memberLimit != updated.memberLimit },
                    "discoveryPolicy".takeIf { previous.discoveryPolicy != updated.discoveryPolicy },
                ),
            "updatedBy" to updated.updatedBy,
            "updatedAt" to updated.updatedAt,
        ),
    )
}
