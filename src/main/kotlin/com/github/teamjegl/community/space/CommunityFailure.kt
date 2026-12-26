package com.github.teamjegl.community.space

/** One rejected request field. [pointer] is an RFC 6901 pointer, `#/query/<name>` or `#/header/<name>`. */
data class FieldError(
    val pointer: String,
    val code: String,
)

class CommunityFailure(
    val status: Int,
    val code: String,
    val error: FieldError? = null,
) : RuntimeException(code)

/** Stops the request with [failure] unless [condition] holds. */
inline fun ensure(
    condition: Boolean,
    failure: () -> CommunityFailure,
) {
    if (!condition) throw failure()
}

fun invalid(
    pointer: String,
    code: String,
) = CommunityFailure(400, "VALIDATION_FAILED", FieldError(pointer, code))

fun permissionDenied() = CommunityFailure(403, "COMMUNITY_PERMISSION_DENIED")

/** Also used for spaces the caller may not know about, so both cases look the same. */
fun spaceNotFound() = CommunityFailure(404, "COMMUNITY_SPACE_NOT_FOUND")

fun membershipNotFound() = CommunityFailure(404, "COMMUNITY_MEMBERSHIP_NOT_FOUND")

fun openingNotFound() = CommunityFailure(404, "COMMUNITY_OPENING_NOT_FOUND")

fun statusConflict() = CommunityFailure(409, "COMMUNITY_SPACE_STATUS_CONFLICT")

fun lastManager() = CommunityFailure(409, "COMMUNITY_LAST_MANAGER")

fun openingMethodNotAllowed() = CommunityFailure(409, "COMMUNITY_OPENING_METHOD_NOT_ALLOWED")

fun policyPending() = CommunityFailure(409, "COMMUNITY_POLICY_PENDING")

fun spaceLimitExceeded() = CommunityFailure(409, "COMMUNITY_SPACE_LIMIT_EXCEEDED")

fun preconditionFailed() = CommunityFailure(412, "PRECONDITION_FAILED")
