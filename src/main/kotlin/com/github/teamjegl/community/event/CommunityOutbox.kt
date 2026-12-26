package com.github.teamjegl.community.event

import com.github.teamjegl.common.core.UuidV7Generator
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.stereotype.Repository
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.annotation.Transactional
import tools.jackson.databind.json.JsonMapper
import java.time.ZoneOffset
import java.util.UUID

@Repository
class CommunityOutbox(
    private val jdbc: JdbcClient,
    private val mapper: JsonMapper,
) {
    private val ids = UuidV7Generator()

    /** Stores [event] in the transaction of the change it describes and returns the event ID. */
    @Transactional(propagation = Propagation.MANDATORY)
    fun append(
        event: CommunityEvent,
        firstEvent: UUID? = null,
    ): UUID {
        val id = ids.next()
        jdbc
            .sql(
                """
                INSERT INTO community_outbox (id, topic, partition_key, payload, created_at)
                VALUES (:id, :topic, :key, :payload, :createdAt)
                """.trimIndent(),
            ).param("id", id)
            .param("topic", event.topic)
            .param("key", event.spaceId)
            .param("payload", mapper.writeValueAsString(event.envelope(id, firstEvent)))
            .param("createdAt", event.at.atOffset(ZoneOffset.UTC))
            .update()
        return id
    }
}
