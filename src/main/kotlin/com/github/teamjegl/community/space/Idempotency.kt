package com.github.teamjegl.community.space

import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.stereotype.Repository
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.annotation.Transactional
import tools.jackson.databind.json.JsonMapper
import java.security.MessageDigest
import java.util.HexFormat
import java.util.UUID

data class RequestKey(
    val userId: UUID,
    val operation: String,
    val key: UUID,
)

/** Keeps the first successful response of an Idempotency-Key in the transaction that produced it. */
@Repository
class Idempotency(
    private val jdbc: JdbcClient,
    private val mapper: JsonMapper,
) {
    /** Runs [action] once per key. A concurrent request with the same key waits here until the first one ends. */
    @Transactional(propagation = Propagation.MANDATORY)
    fun <T : Any> once(
        key: RequestKey,
        request: Any,
        type: Class<T>,
        action: () -> T,
    ): T {
        val hash = hash(request)
        val claimed =
            bind(
                """
                INSERT INTO idempotent_request (user_id, operation, idempotency_key, request_hash)
                VALUES (:userId, :operation, :key, :hash)
                ON CONFLICT DO NOTHING
                """.trimIndent(),
                key,
            ).param("hash", hash).update() == 1
        if (!claimed) return replay(key, hash, type)
        val response = action()
        bind("UPDATE idempotent_request SET response = :response $BY_KEY", key)
            .param("response", mapper.writeValueAsString(response))
            .update()
        return response
    }

    private fun <T : Any> replay(
        key: RequestKey,
        hash: String,
        type: Class<T>,
    ): T {
        val (storedHash, response) =
            bind("SELECT request_hash, response FROM idempotent_request $BY_KEY", key)
                .query { row, _ -> row.getString("request_hash") to row.getString("response") }
                .single()
        if (storedHash != hash) throw CommunityFailure(422, "IDEMPOTENCY_KEY_MISMATCH")
        return mapper.readValue(response, type)
    }

    private fun bind(
        sql: String,
        key: RequestKey,
    ) = jdbc
        .sql(sql)
        .param("userId", key.userId)
        .param("operation", key.operation)
        .param("key", key.key)

    private fun hash(request: Any): String =
        HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(mapper.writeValueAsBytes(request)))

    private companion object {
        const val BY_KEY = "WHERE user_id = :userId AND operation = :operation AND idempotency_key = :key"
    }
}
