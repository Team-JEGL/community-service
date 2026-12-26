package com.github.teamjegl.community.web

import com.github.teamjegl.community.space.AccessDecisions
import com.github.teamjegl.community.space.AdminOperations
import com.github.teamjegl.community.space.AdmissionLists
import com.github.teamjegl.community.space.AdmissionService
import com.github.teamjegl.community.space.DecisionQuery
import com.github.teamjegl.community.space.InviteInput
import com.github.teamjegl.community.space.InviteStatus
import com.github.teamjegl.community.space.JsonFields
import com.github.teamjegl.community.space.PageRequest
import com.github.teamjegl.community.space.Permission
import com.github.teamjegl.community.space.RequestStatus
import com.github.teamjegl.community.space.SpaceStatus
import com.github.teamjegl.community.space.decision
import com.github.teamjegl.community.space.invalid
import org.springframework.http.HttpStatus
import org.springframework.http.ResponseEntity
import org.springframework.security.core.annotation.AuthenticationPrincipal
import org.springframework.security.oauth2.jwt.Jwt
import org.springframework.web.bind.annotation.DeleteMapping
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestHeader
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.ResponseStatus
import org.springframework.web.bind.annotation.RestController
import tools.jackson.databind.JsonNode

@RestController
@RequestMapping("/api/v1")
class AdmissionController(
    private val service: AdmissionService,
    private val lists: AdmissionLists,
    private val decisions: AccessDecisions,
    private val admin: AdminOperations,
) {
    @PostMapping("/spaces/{spaceId}/join-requests")
    @ResponseStatus(HttpStatus.CREATED)
    fun createSpaceJoinRequest(
        @AuthenticationPrincipal jwt: Jwt,
        @PathVariable spaceId: String,
        @RequestHeader(IDEMPOTENCY_KEY, required = false) key: String?,
    ) = service.apply(pathId(spaceId), requestKey(jwt, "createSpaceJoinRequest", key)).request()

    @GetMapping("/spaces/{spaceId}/join-requests")
    fun listSpaceJoinRequests(
        @AuthenticationPrincipal jwt: Jwt,
        @PathVariable spaceId: String,
        @RequestParam(required = false) status: RequestStatus?,
        @RequestParam(required = false) cursor: String?,
        @RequestParam(defaultValue = "20") limit: Int,
    ) = lists.requests(pathId(spaceId), userId(jwt), status, PageRequest(limit, cursor))

    @DeleteMapping("/spaces/{spaceId}/join-requests/{joinRequestId}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    fun closeSpaceJoinRequest(
        @AuthenticationPrincipal jwt: Jwt,
        @PathVariable spaceId: String,
        @PathVariable joinRequestId: String,
    ) {
        service.review(pathId(spaceId), pathId(joinRequestId), userId(jwt), false)
    }

    @PostMapping("/spaces/{spaceId}/join-requests/{joinRequestId}/approval")
    fun approveSpaceJoinRequest(
        @AuthenticationPrincipal jwt: Jwt,
        @PathVariable spaceId: String,
        @PathVariable joinRequestId: String,
    ) = service.review(pathId(spaceId), pathId(joinRequestId), userId(jwt), true).request()

    @PostMapping("/spaces/{spaceId}/invitations")
    fun createSpaceInvitation(
        @AuthenticationPrincipal jwt: Jwt,
        @PathVariable spaceId: String,
        @RequestHeader(IDEMPOTENCY_KEY, required = false) key: String?,
        @RequestBody body: JsonNode,
    ): ResponseEntity<Map<String, Any?>> {
        val fields = JsonFields(body, setOf("inviteeId", "message"))
        val message = fields.textOrNull("message")
        val maxLength = 300
        if (message != null && (message.codePointCount(0, message.length) > maxLength || message.contains('\u0000'))) {
            throw invalid("/message", "LENGTH")
        }
        val result =
            service.issue(
                pathId(spaceId),
                requestKey(jwt, "createSpaceInvitation", key),
                InviteInput(fields.uuid7("inviteeId"), message),
            )
        return ResponseEntity
            .status(if (result.created) HttpStatus.CREATED else HttpStatus.OK)
            .body(result.row.invitation())
    }

    @GetMapping("/spaces/{spaceId}/invitations")
    fun listSpaceInvitations(
        @AuthenticationPrincipal jwt: Jwt,
        @PathVariable spaceId: String,
        @RequestParam(required = false) status: InviteStatus?,
        @RequestParam(required = false) cursor: String?,
        @RequestParam(defaultValue = "20") limit: Int,
    ) = lists.invitations(pathId(spaceId), userId(jwt), status, PageRequest(limit, cursor))

    @DeleteMapping("/spaces/{spaceId}/invitations/{invitationId}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    fun revokeSpaceInvitation(
        @AuthenticationPrincipal jwt: Jwt,
        @PathVariable spaceId: String,
        @PathVariable invitationId: String,
    ) = service.dismiss(pathId(invitationId), userId(jwt), pathId(spaceId))

    @GetMapping("/me/space-invitations")
    fun listMySpaceInvitations(
        @AuthenticationPrincipal jwt: Jwt,
        @RequestParam(required = false) status: InviteStatus?,
        @RequestParam(required = false) cursor: String?,
        @RequestParam(defaultValue = "20") limit: Int,
    ) = lists.invitations(null, userId(jwt), status, PageRequest(limit, cursor))

    @DeleteMapping("/me/space-invitations/{invitationId}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    fun declineSpaceInvitation(
        @AuthenticationPrincipal jwt: Jwt,
        @PathVariable invitationId: String,
    ) = service.dismiss(pathId(invitationId), userId(jwt))

    @PostMapping("/me/space-invitations/{invitationId}/acceptance")
    fun acceptSpaceInvitation(
        @AuthenticationPrincipal jwt: Jwt,
        @PathVariable invitationId: String,
    ) = service.accept(pathId(invitationId), userId(jwt))

    @PostMapping("/access-decisions")
    fun decideSpaceAccess(
        @RequestBody body: JsonNode,
    ): Map<String, Any?> {
        val fields = JsonFields(body, setOf("userId", "spaceRef", "action"))
        val ref = fields.child("spaceRef", setOf("namespace", "type", "id"))
        val group = ref.text("type") == "group"
        val namespace = ref.text("namespace")
        val valid =
            if (group) {
                namespace in setOf("community", "social")
            } else {
                namespace == "community" && ref.text("type") == "space"
            }
        if (!valid) {
            throw invalid("/spaceRef", "REFERENCE")
        }
        val query =
            DecisionQuery(fields.uuid7("userId"), ref.uuid7("id"), group, fields.enum("action", Permission.entries))
        return runCatching { decisions.decide(query) }.getOrElse { decision("UNDETERMINED") }
    }

    @PostMapping("/admin/spaces/{spaceId}/status-transitions")
    fun adminChangeSpaceStatus(
        @AuthenticationPrincipal jwt: Jwt,
        @PathVariable spaceId: String,
        @RequestHeader(IDEMPOTENCY_KEY, required = false) key: String?,
        @RequestBody body: JsonNode,
    ): com.github.teamjegl.community.space.CommunitySpace {
        val fields = JsonFields(body, setOf("targetStatus", "reason"))
        val reason = fields.text("reason")
        if (reason.isBlank() || reason.codePointCount(0, reason.length) > 500) throw invalid("/reason", "LENGTH")
        val target = fields.enum("targetStatus", listOf(SpaceStatus.CLOSED, SpaceStatus.ARCHIVED))
        return admin.change(pathId(spaceId), requestKey(jwt, "adminChangeSpaceStatus", key), target, reason)
    }
}
