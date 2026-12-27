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
        val deadline = social.deadline()
        val rows =
            collect(page, false, space, null, status?.name) { batch ->
                val allowed = social.visible(user, batch.map { it.userId }, deadline) ?: return@collect null
                batch.filter { it.userId in allowed }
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
        val deadline = social.deadline()
        val rows =
            collect(page, true, space, recipient, status?.name) { batch ->
                val matches =
                    batch
                        .map { if (it.expired()) it.copy(status = "EXPIRED") else it }
                        .filter { status == null || it.status == status.name }
                if (space != null) return@collect matches
                val issuers = matches.map { requireNotNull(it.actor).executedBy.id }
                val allowed = social.visible(user, issuers, deadline) ?: return@collect null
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
        status: String?,
        visible: (List<Admission>) -> List<Admission>?,
    ): Page<Admission> {
        val result = mutableListOf<Admission>()
        var after = page.after
        var more = true
        while (more && result.size <= page.limit) {
            val batch = store.rows(invite, space, user, after = after, status = status)
            val accepted = visible(batch) ?: break
            result.addAll(accepted)
            more = batch.size == 100
            after = batch.lastOrNull()?.position()
        }
        return page.page(result, Admission::position)
    }
}
