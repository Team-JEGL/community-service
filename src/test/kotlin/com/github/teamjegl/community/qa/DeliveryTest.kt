package com.github.teamjegl.community.qa

import com.github.teamjegl.community.EventContract
import com.github.teamjegl.community.TestDatabase
import com.github.teamjegl.community.event.CommunityOutboxRelay
import org.apache.kafka.clients.admin.Admin
import org.apache.kafka.clients.admin.NewTopic
import org.apache.kafka.clients.consumer.KafkaConsumer
import org.apache.kafka.clients.producer.ProducerRecord
import org.apache.kafka.common.TopicPartition
import org.apache.kafka.common.serialization.StringDeserializer
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.mockito.Mockito
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.kafka.autoconfigure.KafkaConfigBuilder
import org.springframework.boot.kafka.autoconfigure.KafkaProperties
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.jdbc.datasource.DriverManagerDataSource
import org.springframework.kafka.core.DefaultKafkaProducerFactory
import org.springframework.kafka.core.KafkaTemplate
import org.springframework.kafka.support.SendResult
import org.testcontainers.kafka.KafkaContainer
import tools.jackson.databind.json.JsonMapper
import java.time.Duration
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.TimeUnit

class DeliveryTest : QaApiTest() {
    @Autowired
    private lateinit var properties: KafkaProperties

    private val mapper = JsonMapper()

    // Give the relay only this test's HTTP events, preserving their sequence numbers.
    private fun withOutbox(
        limit: Int,
        test: (JdbcClient) -> Unit,
    ) {
        val schema = "qa_" + newId().toString().replace("-", "")
        db.sql("CREATE SCHEMA $schema").update()
        try {
            db
                .sql(
                    """
                    CREATE TABLE $schema.community_outbox AS SELECT * FROM community_outbox
                    WHERE partition_key = ? ORDER BY sequence_number LIMIT ?
                    """.trimIndent(),
                ).params(id, limit)
                .update()
            val pg = TestDatabase.postgres
            val source = DriverManagerDataSource(pg.jdbcUrl, pg.username, pg.password)
            source.schema = schema
            test(JdbcClient.create(source))
        } finally {
            db.sql("DROP SCHEMA $schema CASCADE").update()
        }
    }

    @Test
    fun `competing relays replay an expired delivery with the same identity`() {
        val first = events(id).first()["id"].stringValue()
        val records = ConcurrentLinkedQueue<ProducerRecord<String, String>>()

        @Suppress("UNCHECKED_CAST")
        val kafka = Mockito.mock(KafkaTemplate::class.java) as KafkaTemplate<String, String>
        withOutbox(1) { jdbc ->
            Mockito.`when`(kafka.send(Mockito.any<ProducerRecord<String, String>>())).thenAnswer {
                records.add(it.getArgument(0))
                CompletableFuture.completedFuture<SendResult<String, String>>(null)
            }
            val one = CommunityOutboxRelay(jdbc, kafka, properties)
            val two = CommunityOutboxRelay(jdbc, kafka, properties)
            val constraint = "ADD CONSTRAINT reject_completion CHECK (published_at IS NULL)"
            jdbc.sql("ALTER TABLE community_outbox $constraint").update()
            val outcomes = race({ runCatching { one.publish() } }, { runCatching { two.publish() } })
            assertThat(outcomes.mapNotNull { it.exceptionOrNull() }.single()).hasMessageContaining("reject_completion")
            assertThat(records).hasSize(1)
            jdbc.sql("ALTER TABLE community_outbox DROP CONSTRAINT reject_completion").update()
            jdbc.sql("UPDATE community_outbox SET claim_expires_at = now()").update()
            two.publish()
            val published = jdbc.sql("SELECT published_at IS NOT NULL FROM community_outbox")
            assertThat(published.query(Boolean::class.java).single()).isTrue()
            one.publish()
            assertThat(records).hasSize(2)
            assertThat(records.map { it.key() }).containsOnly(id.toString())
            assertThat(records.map { it.value() }.distinct()).hasSize(1)
            val processed = records.distinctBy { mapper.readTree(it.value())["id"].stringValue() }
            assertThat(processed).hasSize(1)
            assertThat(mapper.readTree(processed.single().value())["id"].stringValue()).isEqualTo(first)
        }
    }

    @Test
    fun `Kafka delivers all seven event types in space order`() {
        assertThat(policy().status).isEqualTo(200)
        assertThat(role().status).isEqualTo(200)
        assertThat(remove(target).status).isEqualTo(204)
        val expected = events(id)
        assertThat(expected.map { it["type"].stringValue() }.distinct()).hasSize(7)
        KafkaContainer("apache/kafka-native:4.1.0").use { broker ->
            broker.start()
            val config =
                KafkaConfigBuilder
                    .of(properties)
                    .producer()
                    .build()
                    .toMutableMap()
            config["bootstrap.servers"] = broker.bootstrapServers
            val factory = DefaultKafkaProducerFactory<String, String>(config)
            try {
                withOutbox(expected.size) { jdbc ->
                    val relay = CommunityOutboxRelay(jdbc, KafkaTemplate(factory), properties)
                    consume(broker.bootstrapServers, relay)
                }
            } finally {
                factory.destroy()
            }
        }
    }

    private fun consume(
        servers: String,
        relay: CommunityOutboxRelay,
    ) {
        val config = mapOf<String, Any>("bootstrap.servers" to servers, "enable.auto.commit" to false)
        val expected = events(id)
        val topics = expected.map { EventContract.schema(it["type"].stringValue()).path("x-topic").asText() }
        val partitions = topics.distinct().map { TopicPartition(it, 0) }
        Admin.create(mapOf<String, Any>("bootstrap.servers" to servers)).use { admin ->
            admin.createTopics(topics.distinct().map { NewTopic(it, 1, 1.toShort()) }).all().get(20, TimeUnit.SECONDS)
        }
        KafkaConsumer(config, StringDeserializer(), StringDeserializer()).use { consumer ->
            consumer.assign(partitions)
            consumer.seekToBeginning(partitions)
            expected.forEachIndexed { index, event ->
                relay.publish()
                val record = consumer.poll(Duration.ofSeconds(10)).single()
                val type = event["type"].stringValue()
                assertThat(record.topic()).isEqualTo(topics[index])
                assertThat(record.key()).isEqualTo(id.toString())
                val header = record.headers().lastHeader("content-type")
                assertThat(header.value().decodeToString()).isEqualTo("application/cloudevents+json")
                assertThat(EventContract.errors(type, record.value())).isEmpty()
                assertThat(mapper.readTree(record.value())).isEqualTo(event)
            }
        }
    }
}
