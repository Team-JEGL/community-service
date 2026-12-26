package com.github.teamjegl.community.space

import tools.jackson.databind.JsonNode
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.UUID

/**
 * Strict reader for a JSON object. Unknown fields are rejected, and an absent field stays distinguishable from null,
 * which merge patches need.
 */
class JsonFields(
    private val node: JsonNode,
    allowed: Set<String>,
    private val path: String = "",
) {
    init {
        if (!node.isObject) throw invalid(path, "OBJECT")
        node.propertyNames().firstOrNull { it !in allowed }?.let {
            throw invalid("$path/${it.replace("~", "~0").replace("/", "~1")}", "UNKNOWN_FIELD")
        }
    }

    val isEmpty: Boolean get() = node.isEmpty

    fun has(name: String): Boolean = node.has(name)

    fun pointer(name: String) = "$path/$name"

    fun required(name: String): JsonNode = node.get(name) ?: throw invalid(pointer(name), "REQUIRED")

    fun child(
        name: String,
        allowed: Set<String>,
    ) = JsonFields(required(name), allowed, pointer(name))

    fun text(name: String): String {
        val value = required(name)
        if (!value.isString) throw invalid(pointer(name), "STRING")
        return value.stringValue()
    }

    fun textOrNull(name: String): String? = present(name)?.let { text(name) }

    fun uuid7(name: String): UUID = parseUuid7(text(name), pointer(name))

    fun <T : Enum<T>> enum(
        name: String,
        values: Collection<T>,
    ): T {
        val value = text(name)
        return values.find { it.name == value } ?: throw invalid(pointer(name), "UNKNOWN_VALUE")
    }

    fun boolean(
        name: String,
        default: Boolean,
    ): Boolean {
        val value = node.get(name) ?: return default
        if (!value.isBoolean) throw invalid(pointer(name), "BOOLEAN")
        return value.booleanValue()
    }

    fun instantOrNull(name: String): Instant? =
        present(name)?.let {
            text(name)
                .takeIf(utcInstant::matches)
                ?.let { value -> runCatching { Instant.parse(value) }.getOrNull() }
                ?.truncatedTo(ChronoUnit.MICROS)
                ?: throw invalid(pointer(name), "UTC_INSTANT")
        }

    fun positiveIntOrNull(
        name: String,
        max: Int,
    ): Int? =
        present(name)?.let {
            if (!it.isIntegralNumber || !it.canConvertToInt() || it.intValue() !in 1..max) {
                throw invalid(pointer(name), "RANGE")
            }
            it.intValue()
        }

    private fun present(name: String): JsonNode? = node.get(name)?.takeUnless { it.isNull }

    private companion object {
        val utcInstant = Regex("""\d{4}-\d{2}-\d{2}T\d{2}:\d{2}:\d{2}(\.\d{1,9})?Z""")
    }
}
