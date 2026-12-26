package com.github.teamjegl.community.space

import org.apache.kafka.clients.consumer.ConsumerRecord
import org.slf4j.LoggerFactory
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.kafka.annotation.KafkaListener
import org.springframework.kafka.listener.DefaultErrorHandler
import org.springframework.stereotype.Component
import org.springframework.util.backoff.FixedBackOff
import tools.jackson.databind.json.JsonMapper

/** A profile creation or update establishes existence. Replaying either event is idempotent. */
@Component
class ProfileProjection(
    private val jdbc: JdbcClient,
    private val mapper: JsonMapper,
) {
    private val logger = LoggerFactory.getLogger(javaClass)

    @KafkaListener(
        topics = ["user.profile.events"],
        groupId = "community-profile-v1",
        autoStartup = "\${community.kafka.enabled:true}",
        properties = ["auto.offset.reset=earliest"],
    )
    fun consume(record: ConsumerRecord<String, String>) {
        val id =
            try {
                profileId(record)
            } catch (_: tools.jackson.core.JacksonException) {
                malformed(record)
            } catch (_: IllegalArgumentException) {
                malformed(record)
            } ?: return
        jdbc.sql("INSERT INTO community_profile VALUES (?::uuid) ON CONFLICT DO NOTHING").param(id).update()
    }

    private fun malformed(record: ConsumerRecord<String, String>): String? {
        logger.warn("Invalid profile event partition={} offset={}", record.partition(), record.offset())
        return null
    }

    private fun profileId(record: ConsumerRecord<String, String>): String? {
        val event = mapper.readTree(requireNotNull(record.value()))
        val type = event.path("type").stringValue(null)
        if (type !in setOf("user.profile.created.v1", "user.profile.updated.v1")) return null
        val id = event.at("/data/userId").stringValue(null)
        require(isUuid7(id) && id == record.key() && id == event.required("partitionkey").stringValue())
        require(event.required("source").stringValue() == "/user-service")
        require(event.required("subject").stringValue() == "profile/$id")
        return id
    }
}

@Configuration(proxyBeanMethods = false)
class ProfileConsumption {
    /** Never advance the partition past a failed database write. */
    @Bean
    fun profileErrorHandler(): DefaultErrorHandler {
        val delayMillis = 1000L
        return DefaultErrorHandler(FixedBackOff(delayMillis, FixedBackOff.UNLIMITED_ATTEMPTS))
    }
}
