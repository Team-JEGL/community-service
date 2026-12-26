package com.github.teamjegl.community.space

import org.apache.kafka.clients.consumer.ConsumerRecord
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.kafka.annotation.KafkaListener
import org.springframework.stereotype.Component
import tools.jackson.databind.json.JsonMapper

/** A profile creation or update establishes existence. Replaying either event is idempotent. */
@Component
class ProfileProjection(
    private val jdbc: JdbcClient,
    private val mapper: JsonMapper,
) {
    @KafkaListener(
        topics = ["user.profile.events"],
        groupId = "community-profile-v1",
        autoStartup = "\${community.kafka.enabled:true}",
        properties = ["auto.offset.reset=earliest"],
    )
    fun consume(record: ConsumerRecord<String, String>) {
        val event = mapper.readTree(record.value())
        val type = event.path("type").stringValue(null)
        if (type !in setOf("user.profile.created.v1", "user.profile.updated.v1")) return
        val id = event.at("/data/userId").stringValue(null)
        require(isUuid7(id) && id == record.key() && id == event.required("partitionkey").stringValue())
        require(event.required("source").stringValue() == "/user-service")
        require(event.required("subject").stringValue() == "profile/$id")
        jdbc.sql("INSERT INTO community_profile VALUES (?::uuid) ON CONFLICT DO NOTHING").param(id).update()
    }
}
