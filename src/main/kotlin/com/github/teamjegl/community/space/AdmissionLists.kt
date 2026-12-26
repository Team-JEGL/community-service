package com.github.teamjegl.community.space

import org.springframework.stereotype.Service
import java.util.UUID

@Service
class AdmissionLists(
    private val store: AdmissionStore,
    private val access: SpaceAccess,
    private val social: SocialLookup,
) {
    fun requests(
        space: UUID,
        user: UUID,
        status: RequestStatus?,
        page: PageRequest,
    ): Page<Map<String, Any?>> {
        access.read(space, user, Permission.JOIN_REQUEST_REVIEW)
        val rows =
            collect(page, false, space, null) { batch ->
                val matches = batch.filter { status == null || it.status == status.name }
                val allowed = social.visible(user, matches.map { it.userId })
                matches.filter { it.userId in allowed }
            }
        return Page(rows.items.map(Admission::request), rows.nextCursor, rows.hasNext)
    }

    fun invitations(
        space: UUID?,
        user: UUID,
        status: InviteStatus?,
        page: PageRequest,
    ): Page<Map<String, Any?>> {
        if (space != null) access.read(space, user, Permission.INVITATION_LIST)
        val recipient = user.takeIf { space == null }
        val rows =
            collect(page, true, space, recipient) { batch ->
                val matches =
                    batch
                        .map { if (it.expired()) it.copy(status = "EXPIRED") else it }
                        .filter { status == null || it.status == status.name }
                if (space != null) return@collect matches
                val allowed = social.visible(user, matches.map { requireNotNull(it.actor).executedBy.id })
                matches.filter { it.actor?.executedBy?.id in allowed }
            }
        return Page(rows.items.map(Admission::invitation), rows.nextCursor, rows.hasNext)
    }

    /** Only visible rows can supply the next cursor or prove that another page exists. */
    private fun collect(
        page: PageRequest,
        invite: Boolean,
        space: UUID?,
        user: UUID?,
        visible: (List<Admission>) -> List<Admission>,
    ): Page<Admission> {
        val result = mutableListOf<Admission>()
        var after = page.after
        while (result.size <= page.limit) {
            val batch = store.rows(invite, space, user, after = after)
            result.addAll(visible(batch))
            if (batch.size < 100) break
            after = batch.last().position()
        }
        return page.page(result, Admission::position)
    }
}
