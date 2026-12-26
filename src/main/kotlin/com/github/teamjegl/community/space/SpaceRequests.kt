package com.github.teamjegl.community.space

import tools.jackson.databind.JsonNode
import java.time.Instant
import java.util.UUID

private const val MAX_NAME_LENGTH = 50
private const val MAX_DESCRIPTION_LENGTH = 1000
private const val MAX_NOTE_LENGTH = 500
private const val MAX_REFERENCE_ID_LENGTH = 128
private val policyKey = Regex("[A-Z][A-Z0-9_]{1,39}")
private val referenceName = Regex("[a-z][a-z0-9-]{1,39}")

// ECMA-262 `.` matches none of the line terminators, and PostgreSQL text cannot store NUL.
private val refusedInNames = setOf('\n', '\r', '\u2028', '\u2029', '\u0000')
private const val BYTE_ORDER_MARK = '\uFEFF'

/** The requested member limit. An absent limit takes the server default and an explicit null means no limit. */
data class RequestedLimit(
    val given: Boolean,
    val value: Int?,
)

data class OpeningRequest(
    val type: SpaceType,
    val parentId: UUID,
    val name: String,
    val description: String?,
    val method: OpeningMethod,
    val temporary: Boolean,
    val scheduledStartAt: Instant?,
    val scheduledEndAt: Instant?,
    val joinPolicy: JoinPolicy,
    val memberLimit: RequestedLimit,
    val discoveryPolicy: String,
)

fun parseOpeningRequest(
    body: JsonNode,
    maxMembers: Int,
): OpeningRequest {
    val fields = JsonFields(body, openingFields)
    val method = fields.enum("method", OpeningMethod.entries)
    validateReferences(fields, method)
    val temporary = fields.boolean("temporary", false)
    val start = fields.instantOrNull("scheduledStartAt")
    val end = fields.instantOrNull("scheduledEndAt")
    if (temporary && end == null) throw invalid("/scheduledEndAt", "REQUIRED")
    val policy = fields.child("initialPolicy", setOf("joinPolicy", "memberLimit", "discoveryPolicy"))
    return OpeningRequest(
        type = fields.enum("type", SpaceType.entries - SpaceType.GLOBAL),
        parentId = fields.uuid7("parentId"),
        name = name(fields),
        description = freeText(fields, "description", MAX_DESCRIPTION_LENGTH),
        method = method,
        temporary = temporary,
        scheduledStartAt = start,
        scheduledEndAt = end,
        joinPolicy = policy.enum("joinPolicy", JoinPolicy.entries),
        memberLimit = RequestedLimit(policy.has("memberLimit"), policy.positiveIntOrNull("memberLimit", maxMembers)),
        discoveryPolicy = discoveryPolicy(policy),
    )
}

private val openingFields =
    setOf(
        "type",
        "parentId",
        "name",
        "description",
        "method",
        "entitlementItemRef",
        "aiEventRef",
        "temporary",
        "scheduledStartAt",
        "scheduledEndAt",
        "initialPolicy",
    )

private fun validateReferences(
    fields: JsonFields,
    method: OpeningMethod,
) {
    val expected =
        when (method) {
            OpeningMethod.PERMISSION -> null
            OpeningMethod.ENTITLEMENT_ITEM -> "entitlementItemRef"
            OpeningMethod.AI_EVENT -> "aiEventRef"
        }
    listOf("entitlementItemRef", "aiEventRef").forEach { name ->
        ensure(name == expected || !fields.has(name)) { invalid(fields.pointer(name), "NOT_ALLOWED") }
    }
    if (expected == null) return
    val reference = fields.child(expected, setOf("namespace", "type", "id"))
    listOf("namespace", "type").forEach {
        ensure(referenceName.matches(reference.text(it))) { invalid(reference.pointer(it), "PATTERN") }
    }
    ensure(length(reference.text("id")) in 1..MAX_REFERENCE_ID_LENGTH) { invalid(reference.pointer("id"), "LENGTH") }
}

/** Merge patch of a space. A null member means that the patch leaves the field alone. */
class SpacePatch(
    body: JsonNode,
) {
    private val fields = JsonFields(body, setOf("name", "description", "scheduledStartAt", "scheduledEndAt"))
    private val name: String?
    private val description: String?
    private val start: Instant?
    private val end: Instant?

    init {
        if (fields.isEmpty) throw invalid("", "MIN_PROPERTIES")
        name = if (fields.has("name")) name(fields) else null
        description = freeText(fields, "description", MAX_DESCRIPTION_LENGTH)
        start = fields.instantOrNull("scheduledStartAt")
        end = fields.instantOrNull("scheduledEndAt")
    }

    fun applyTo(
        space: CommunitySpace,
        now: Instant,
    ): CommunitySpace {
        val patched =
            space.copy(
                name = name ?: space.name,
                description = if (fields.has("description")) description else space.description,
                scheduledStartAt = if (fields.has("scheduledStartAt")) start else space.scheduledStartAt,
                scheduledEndAt = if (fields.has("scheduledEndAt")) end else space.scheduledEndAt,
            )
        if (patched.scheduledStartAt != space.scheduledStartAt) {
            // The start time only has a meaning until the space starts.
            ensure(space.status == SpaceStatus.SCHEDULED) { statusConflict() }
            ensure(patched.scheduledStartAt != null) { invalid("/scheduledStartAt", "REQUIRED") }
        }
        ensure(!patched.temporary || patched.scheduledEndAt != null) { invalid("/scheduledEndAt", "REQUIRED") }
        val rescheduled =
            patched.scheduledStartAt != space.scheduledStartAt || patched.scheduledEndAt != space.scheduledEndAt
        if (rescheduled) requireValidSchedule(patched.scheduledStartAt, patched.scheduledEndAt, now)
        return patched
    }
}

fun requireValidSchedule(
    start: Instant?,
    end: Instant?,
    now: Instant,
) {
    if (end != null && end <= maxOf(start ?: now, now)) throw invalid("/scheduledEndAt", "RANGE")
}

data class StatusRequest(
    val targetStatus: SpaceStatus,
    val note: String?,
)

fun parseStatusRequest(body: JsonNode): StatusRequest {
    val fields = JsonFields(body, setOf("targetStatus", "note"))
    return StatusRequest(
        fields.enum("targetStatus", listOf(SpaceStatus.CLOSED, SpaceStatus.ARCHIVED)),
        freeText(fields, "note", MAX_NOTE_LENGTH),
    )
}

fun parseRoleChange(body: JsonNode): SpaceRole = JsonFields(body, setOf("role")).enum("role", SpaceRole.entries)

/** Merge patch of a policy. Undecided policies may only be sent as null, so that no user picks their value early. */
class PolicyPatch(
    body: JsonNode,
    maxMembers: Int,
) {
    private val fields = JsonFields(body, patchable + undecided)
    private val joinPolicy: JoinPolicy?
    private val memberLimit: Int?
    private val discoveryPolicy: String?

    init {
        if (fields.isEmpty) throw invalid("", "MIN_PROPERTIES")
        undecided.firstOrNull { fields.has(it) && !fields.required(it).isNull }?.let {
            throw invalid(fields.pointer(it), "POLICY_UNDECIDED")
        }
        joinPolicy = if (fields.has("joinPolicy")) fields.enum("joinPolicy", JoinPolicy.entries) else null
        memberLimit = fields.positiveIntOrNull("memberLimit", maxMembers)
        discoveryPolicy = if (fields.has("discoveryPolicy")) discoveryPolicy(fields) else null
    }

    fun applyTo(policy: SpacePolicy): SpacePolicy =
        policy.copy(
            joinPolicy = joinPolicy ?: policy.joinPolicy,
            memberLimit = if (fields.has("memberLimit")) memberLimit else policy.memberLimit,
            discoveryPolicy = discoveryPolicy ?: policy.discoveryPolicy,
        )

    private companion object {
        val patchable = setOf("joinPolicy", "memberLimit", "discoveryPolicy")

        // C1-P01, C1-P02 and C1-P04.
        val undecided = setOf("parentMembershipRule", "retentionPolicy", "defaultPublication")
    }
}

private fun discoveryPolicy(fields: JsonFields): String =
    fields.text("discoveryPolicy").also {
        if (!policyKey.matches(it)) throw invalid(fields.pointer("discoveryPolicy"), "PATTERN")
    }

/** SpaceName of the contract: ECMA-262 `^\S(.*\S)?$` with 1 to 50 code points. */
private fun name(fields: JsonFields): String =
    fields.text("name").also {
        ensure(length(it) in 1..MAX_NAME_LENGTH) { invalid(fields.pointer("name"), "LENGTH") }
        val padded = blank(it.first()) || blank(it.last())
        ensure(!padded && it.none(refusedInNames::contains)) { invalid(fields.pointer("name"), "PATTERN") }
    }

private fun blank(char: Char) = char.isWhitespace() || char == BYTE_ORDER_MARK

private fun freeText(
    fields: JsonFields,
    name: String,
    maxLength: Int,
): String? =
    fields.textOrNull(name)?.also {
        // PostgreSQL text cannot store NUL.
        if (length(it) > maxLength || '\u0000' in it) throw invalid(fields.pointer(name), "LENGTH")
    }

private fun length(value: String) = value.codePointCount(0, value.length)
