package com.github.teamjegl.community

import org.assertj.core.api.Assertions.assertThat
import org.awaitility.Awaitility.await
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.kafka.config.KafkaListenerEndpointRegistry
import org.springframework.kafka.core.KafkaTemplate
import org.springframework.test.annotation.DirtiesContext
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import org.testcontainers.kafka.KafkaContainer
import java.util.UUID
import java.util.concurrent.TimeUnit

@DirtiesContext
class ProfileKafkaTest : CommunityApiTest() {
    @Autowired
    private lateinit var kafka: KafkaTemplate<String, String>

    @Autowired
    private lateinit var registry: KafkaListenerEndpointRegistry

    private fun publish(
        id: UUID,
        malformed: Boolean = false,
    ) {
        val event =
            """{"source":"/user-service","subject":"profile/$id","type":"user.profile.created.v1",
                "partitionkey":"$id","data":{"userId":"$id","createdAt":"2026-12-04T02:00:00Z"}}"""
        kafka.send("user.profile.events", 0, id.toString(), if (malformed) "{" else event).get(20, TimeUnit.SECONDS)
    }

    private fun known(id: UUID) =
        db
            .sql("SELECT EXISTS(SELECT 1 FROM community_profile WHERE user_id=?)")
            .param(id)
            .query(Boolean::class.java)
            .single()

    @Test
    fun `retry failed inserts without skipping the offset and isolate malformed input`() {
        val first = newId()
        val failed = newId()
        val last = newId()
        publish(first)
        registry.listenerContainers.forEach { it.start() }
        await().atMost(35, TimeUnit.SECONDS).until { known(first) }
        // Sequence increments survive the rollback and prove that the listener encountered the fault.
        db
            .sql(
                """
                CREATE SEQUENCE profile_attempt;
                CREATE FUNCTION fail_profile() RETURNS trigger LANGUAGE plpgsql AS
                $$ BEGIN PERFORM nextval('profile_attempt'); RAISE EXCEPTION 'QA database outage'; END $$;
                CREATE TRIGGER fail_insert BEFORE INSERT ON community_profile
                FOR EACH ROW EXECUTE FUNCTION fail_profile()
                """.trimIndent(),
            ).update()
        try {
            publish(failed)
            val beyondDefaultRetries = 11L
            await().atMost(35, TimeUnit.SECONDS).until {
                val attempts = db.sql("SELECT last_value FROM profile_attempt").query(Long::class.java).single()
                attempts >= beyondDefaultRetries
            }
            assertThat(known(failed)).isFalse()
        } finally {
            db
                .sql(
                    "DROP TRIGGER fail_insert ON community_profile; DROP FUNCTION fail_profile(); " +
                        "DROP SEQUENCE profile_attempt",
                ).update()
        }
        publish(newId(), malformed = true)
        publish(last)
        await().atMost(35, TimeUnit.SECONDS).until { known(last) }
        assertThat(known(failed)).isTrue()
    }

    companion object {
        private val broker = KafkaContainer("apache/kafka-native:4.1.0").apply { start() }

        @JvmStatic
        @DynamicPropertySource
        fun kafka(registry: DynamicPropertyRegistry) {
            registry.add("spring.kafka.bootstrap-servers") { broker.bootstrapServers }
        }
    }
}
