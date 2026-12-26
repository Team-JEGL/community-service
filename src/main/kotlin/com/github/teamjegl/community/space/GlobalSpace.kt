package com.github.teamjegl.community.space

import com.github.teamjegl.community.CommunitySettings
import com.github.teamjegl.community.event.CommunityEvents
import com.github.teamjegl.community.event.CommunityOutbox
import org.springframework.beans.factory.InitializingBean
import org.springframework.stereotype.Component
import org.springframework.transaction.support.TransactionTemplate

/** Creates the single GLOBAL space on the first start. Every CREW needs it as its parent. */
@Component
class GlobalSpace(
    private val settings: CommunitySettings,
    private val spaces: SpaceStore,
    private val outbox: CommunityOutbox,
    private val transactions: TransactionTemplate,
) : InitializingBean {
    override fun afterPropertiesSet() = transactions.executeWithoutResult { createIfMissing() }

    private fun createIfMissing() {
        val now = currentTime()
        val system = ActorContext.system(settings.systemPrincipalId)
        val space =
            CommunitySpace(
                spaceId = settings.globalSpaceId,
                type = SpaceType.GLOBAL,
                parentId = null,
                rootChannelId = null,
                ownerRef = system.principal,
                status = SpaceStatus.ACTIVE,
                policyVersion = 1,
                name = "ALL",
                description = null,
                temporary = false,
                scheduledStartAt = null,
                scheduledEndAt = null,
                memberCount = null,
                createdAt = now,
                updatedAt = now,
            )
        // GLOBAL takes no join requests or invitations. INVITATION_ONLY follows the contract's seed example.
        val policy =
            SpacePolicy(
                spaceId = space.spaceId,
                policyVersion = 1,
                joinPolicy = JoinPolicy.INVITATION_ONLY,
                memberLimit = null,
                discoveryPolicy = null,
                updatedAt = now,
                updatedBy = system,
            )
        if (spaces.insert(space, policy)) {
            outbox.append(CommunityEvents.spaceCreated(space, policy, openingId = null, system))
        } else {
            check(spaces.find(settings.globalSpaceId)?.space?.type == SpaceType.GLOBAL) {
                "community.global-space-id differs from the GLOBAL space in the database"
            }
        }
    }
}
