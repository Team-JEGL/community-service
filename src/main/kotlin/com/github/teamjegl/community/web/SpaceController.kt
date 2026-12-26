package com.github.teamjegl.community.web

import com.github.teamjegl.community.CommunitySettings
import com.github.teamjegl.community.space.CommunitySpace
import com.github.teamjegl.community.space.ETags
import com.github.teamjegl.community.space.MembershipService
import com.github.teamjegl.community.space.PageRequest
import com.github.teamjegl.community.space.PolicyPatch
import com.github.teamjegl.community.space.RequestKey
import com.github.teamjegl.community.space.SpacePatch
import com.github.teamjegl.community.space.SpacePolicy
import com.github.teamjegl.community.space.SpaceService
import com.github.teamjegl.community.space.SpaceType
import com.github.teamjegl.community.space.parseRoleChange
import com.github.teamjegl.community.space.parseStatusRequest
import com.github.teamjegl.community.space.parseUuid7
import org.springframework.http.HttpStatus
import org.springframework.http.ResponseEntity
import org.springframework.security.core.annotation.AuthenticationPrincipal
import org.springframework.security.oauth2.jwt.Jwt
import org.springframework.web.bind.annotation.DeleteMapping
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PatchMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestHeader
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.ResponseStatus
import org.springframework.web.bind.annotation.RestController
import tools.jackson.databind.JsonNode
import java.util.UUID

internal const val IDEMPOTENCY_KEY = "Idempotency-Key"
private const val MERGE_PATCH = "application/merge-patch+json"

internal fun userId(jwt: Jwt): UUID = parseUuid7(jwt.subject, "")

internal fun requestKey(
    jwt: Jwt,
    operation: String,
    key: String?,
) = RequestKey(userId(jwt), operation, parseUuid7(key, "#/header/$IDEMPOTENCY_KEY"))

internal fun pathId(value: String): UUID = parseUuid7(value, "")

@RestController
@RequestMapping("/api/v1")
class SpaceController(
    private val spaces: SpaceService,
    private val memberships: MembershipService,
    private val settings: CommunitySettings,
) {
    @GetMapping("/me/spaces")
    fun listMySpaces(
        @AuthenticationPrincipal jwt: Jwt,
        @RequestParam(required = false) type: SpaceType?,
        @RequestParam(required = false) cursor: String?,
        @RequestParam(defaultValue = "20") limit: Int,
    ) = memberships.mySpaces(userId(jwt), type, PageRequest(limit, cursor))

    @GetMapping("/spaces/{spaceId}")
    fun getSpace(
        @AuthenticationPrincipal jwt: Jwt,
        @PathVariable spaceId: String,
    ): ResponseEntity<CommunitySpace> {
        val record = spaces.get(pathId(spaceId), userId(jwt))
        return ResponseEntity.ok().eTag(ETags.of(record.version)).body(record.space)
    }

    @PatchMapping("/spaces/{spaceId}", consumes = [MERGE_PATCH])
    fun updateSpace(
        @AuthenticationPrincipal jwt: Jwt,
        @PathVariable spaceId: String,
        @RequestHeader("If-Match", required = false) ifMatch: String?,
        @RequestBody body: JsonNode,
    ) = spaces.update(pathId(spaceId), userId(jwt), SpacePatch(body), ifMatch)

    @PostMapping("/spaces/{spaceId}/status-transitions")
    fun changeSpaceStatus(
        @AuthenticationPrincipal jwt: Jwt,
        @PathVariable spaceId: String,
        @RequestHeader(IDEMPOTENCY_KEY, required = false) key: String?,
        @RequestBody body: JsonNode,
    ) = spaces.changeStatus(pathId(spaceId), requestKey(jwt, "changeSpaceStatus", key), parseStatusRequest(body))

    @GetMapping("/spaces/{spaceId}/policy")
    fun getSpacePolicy(
        @AuthenticationPrincipal jwt: Jwt,
        @PathVariable spaceId: String,
    ): ResponseEntity<SpacePolicy> {
        val policy = spaces.policy(pathId(spaceId), userId(jwt))
        return ResponseEntity.ok().eTag(ETags.of(policy.policyVersion.toLong())).body(policy)
    }

    @PatchMapping("/spaces/{spaceId}/policy", consumes = [MERGE_PATCH])
    fun updateSpacePolicy(
        @AuthenticationPrincipal jwt: Jwt,
        @PathVariable spaceId: String,
        @RequestHeader("If-Match", required = false) ifMatch: String?,
        @RequestBody body: JsonNode,
    ): SpacePolicy {
        val patch = PolicyPatch(body, settings.space.memberLimit.max)
        return spaces.updatePolicy(pathId(spaceId), userId(jwt), patch, ifMatch)
    }

    @GetMapping("/spaces/{spaceId}/roles")
    fun listSpaceRoles(
        @AuthenticationPrincipal jwt: Jwt,
        @PathVariable spaceId: String,
    ) = spaces.roles(pathId(spaceId), userId(jwt))

    @GetMapping("/spaces/{spaceId}/members")
    fun listSpaceMembers(
        @AuthenticationPrincipal jwt: Jwt,
        @PathVariable spaceId: String,
        @RequestParam(required = false) cursor: String?,
        @RequestParam(defaultValue = "20") limit: Int,
    ) = memberships.members(pathId(spaceId), userId(jwt), PageRequest(limit, cursor))

    @GetMapping("/spaces/{spaceId}/members/{memberId}")
    fun getSpaceMembership(
        @AuthenticationPrincipal jwt: Jwt,
        @PathVariable spaceId: String,
        @PathVariable memberId: String,
    ) = memberships.member(pathId(spaceId), userId(jwt), pathId(memberId))

    @PatchMapping("/spaces/{spaceId}/members/{memberId}", consumes = ["application/json"])
    fun changeSpaceMemberRole(
        @AuthenticationPrincipal jwt: Jwt,
        @PathVariable spaceId: String,
        @PathVariable memberId: String,
        @RequestBody body: JsonNode,
    ) = memberships.changeRole(pathId(spaceId), userId(jwt), pathId(memberId), parseRoleChange(body))

    @DeleteMapping("/spaces/{spaceId}/members/{memberId}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    fun removeSpaceMember(
        @AuthenticationPrincipal jwt: Jwt,
        @PathVariable spaceId: String,
        @PathVariable memberId: String,
    ) = memberships.remove(pathId(spaceId), userId(jwt), pathId(memberId))
}
