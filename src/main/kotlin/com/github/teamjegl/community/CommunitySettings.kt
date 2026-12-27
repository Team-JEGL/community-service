package com.github.teamjegl.community

import com.github.teamjegl.community.space.isUuid7
import org.springframework.boot.context.properties.ConfigurationProperties
import java.util.UUID

/** Operating settings. The contract names them but leaves the numbers and IDs to each environment. */
@ConfigurationProperties("community")
data class CommunitySettings(
    val globalSpaceId: UUID,
    val systemPrincipalId: UUID,
    val crew: Crew,
    val space: Space,
    val opening: Opening = Opening(),
    val invitation: Invitation = Invitation(),
    val nestedSpaces: Boolean = false,
    val externalBinding: Boolean = false,
) {
    init {
        require(isUuid7(globalSpaceId.toString()) && isUuid7(systemPrincipalId.toString())) {
            "community.global-space-id and community.system-principal-id must be UUIDv7"
        }
        val enabled =
            mapOf(
                "community.opening.channel" to opening.channel,
                "community.opening.entitlement-item" to opening.entitlementItem,
                "community.opening.ai-event" to opening.aiEvent,
                "community.nested-spaces" to nestedSpaces,
                "community.external-binding" to externalBinding,
            ).filterValues { it }.keys
        require(enabled.isEmpty()) { "Phase 2 features are not implemented and must stay off: $enabled" }
    }

    data class Invitation(
        val ttl: java.time.Duration = java.time.Duration.ofDays(7),
    ) {
        init {
            require(ttl.isPositive) { "community.invitation.ttl must be positive" }
        }
    }

    data class Crew(
        val maxOpenPerUser: Int,
    ) {
        init {
            require(maxOpenPerUser >= 1) { "community.crew.max-open-per-user must be positive" }
        }
    }

    data class Space(
        val memberLimit: MemberLimit,
    )

    data class MemberLimit(
        val max: Int,
        val default: Int,
    ) {
        init {
            require(default in 1..max) { "community.space.member-limit.default must be between 1 and max" }
        }
    }

    data class Opening(
        val channel: Boolean = false,
        val entitlementItem: Boolean = false,
        val aiEvent: Boolean = false,
    )
}
