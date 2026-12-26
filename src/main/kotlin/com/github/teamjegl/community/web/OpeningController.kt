package com.github.teamjegl.community.web

import com.github.teamjegl.community.CommunitySettings
import com.github.teamjegl.community.space.OpeningService
import com.github.teamjegl.community.space.SpaceOpening
import com.github.teamjegl.community.space.parseOpeningRequest
import org.springframework.http.ResponseEntity
import org.springframework.security.core.annotation.AuthenticationPrincipal
import org.springframework.security.oauth2.jwt.Jwt
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestHeader
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RestController
import tools.jackson.databind.JsonNode
import java.net.URI

@RestController
@RequestMapping("/api/v1/space-openings")
class OpeningController(
    private val openings: OpeningService,
    private val settings: CommunitySettings,
) {
    @PostMapping
    fun requestSpaceOpening(
        @AuthenticationPrincipal jwt: Jwt,
        @RequestHeader(IDEMPOTENCY_KEY, required = false) key: String?,
        @RequestBody body: JsonNode,
    ): ResponseEntity<SpaceOpening> {
        val request = parseOpeningRequest(body, settings.space.memberLimit.max)
        val opening = openings.open(requestKey(jwt, "requestSpaceOpening", key), request)
        return ResponseEntity.created(URI("/api/v1/space-openings/${opening.openingId}")).body(opening)
    }

    @GetMapping("/{openingId}")
    fun getSpaceOpening(
        @AuthenticationPrincipal jwt: Jwt,
        @PathVariable openingId: String,
    ) = openings.get(pathId(openingId), userId(jwt))
}
