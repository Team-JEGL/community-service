package com.github.teamjegl.community.space

import java.time.Instant
import java.util.Base64
import java.util.UUID

private const val MAX_CURSOR_LENGTH = 512

// PostgreSQL cannot store every Instant.
private val cursorTimes = Instant.EPOCH..Instant.parse("9999-12-31T23:59:59Z")
private val uuid7 = Regex("[0-9a-f]{8}-[0-9a-f]{4}-7[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}")

fun isUuid7(value: String?) = value != null && uuid7.matches(value)

fun parseUuid7(
    value: String?,
    pointer: String,
): UUID {
    if (value == null || !isUuid7(value)) throw invalid(pointer, "UUID_V7")
    return UUID.fromString(value)
}

data class Page<T>(
    val items: List<T>,
    val nextCursor: String?,
    val hasNext: Boolean,
)

data class PagePosition(
    val at: Instant,
    val id: UUID,
)

/** A keyset page. Stores read [limit] + 1 rows after [after] so that [page] can tell whether more follow. */
class PageRequest(
    val limit: Int,
    cursor: String?,
) {
    val after: PagePosition? = cursor?.let(::decode)

    init {
        if (limit !in 1..100) throw invalid("#/query/limit", "RANGE")
    }

    fun <T> page(
        rows: List<T>,
        position: (T) -> PagePosition,
    ): Page<T> {
        val items = rows.take(limit)
        val hasNext = rows.size > limit
        return Page(items, if (hasNext) encode(position(items.last())) else null, hasNext)
    }

    private fun encode(position: PagePosition): String =
        Base64
            .getUrlEncoder()
            .withoutPadding()
            .encodeToString("${position.at}/${position.id}".toByteArray(Charsets.UTF_8))

    private fun decode(cursor: String): PagePosition =
        runCatching {
            require(cursor.length in 1..MAX_CURSOR_LENGTH)
            val (at, id) = String(Base64.getUrlDecoder().decode(cursor), Charsets.UTF_8).split('/', limit = 2)
            require(isUuid7(id))
            PagePosition(Instant.parse(at), UUID.fromString(id)).also {
                require(it.at in cursorTimes && encode(it) == cursor)
            }
        }.getOrElse { throw CommunityFailure(400, "PAGINATION_CURSOR_INVALID") }
}
