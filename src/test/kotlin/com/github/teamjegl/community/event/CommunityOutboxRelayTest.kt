package com.github.teamjegl.community.event

import com.github.teamjegl.community.TestDatabase
import org.apache.kafka.clients.producer.ProducerRecord
import org.assertj.core.api.Assertions.assertThat
import org.flywaydb.core.Flyway
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.mockito.Mockito
import org.springframework.boot.kafka.autoconfigure.KafkaProperties
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.jdbc.datasource.DataSourceTransactionManager
import org.springframework.jdbc.datasource.DriverManagerDataSource
import org.springframework.kafka.core.KafkaTemplate
import org.springframework.kafka.support.SendResult
import org.springframework.transaction.support.TransactionSynchronizationManager
import org.springframework.transaction.support.TransactionTemplate
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit

@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class CommunityOutboxRelayTest {
    private val schema = "relay_test_" + UUID.randomUUID().toString().replace("-", "")
    private lateinit var dataSource: DriverManagerDataSource
    private lateinit var db: JdbcClient
    private val topics = mutableListOf<String>()

    @BeforeAll
    fun migrate() {
        val postgres = TestDatabase.postgres
        dataSource = DriverManagerDataSource(postgres.jdbcUrl, postgres.username, postgres.password)
        Flyway
            .configure()
            .dataSource(dataSource)
            .schemas(schema)
            .load()
            .migrate()
        dataSource.schema = schema
        db = JdbcClient.create(dataSource)
    }

    @AfterAll
    fun clean() {
        db.sql("DROP SCHEMA $schema CASCADE").update()
    }

    @BeforeEach
    fun clearOutbox() {
        db.sql("TRUNCATE community_outbox").update()
        topics.clear()
    }

    @Test
    fun `submits a batch before waiting and releases locks while maintaining partition order across topics`() {
        val partition = UUID.randomUUID()
        val first = insert(partition)
        val successor = insert(partition, CommunityEvents.MEMBERSHIP_TOPIC)
        val independent = insert()
        val submitted = mutableListOf<UUID>()
        val otherWorker = relay { error("No head is eligible while the first batch waits") }
        val pending =
            object : CompletableFuture<SendResult<String, String>>() {
                override fun get(
                    timeout: Long,
                    unit: TimeUnit,
                ): SendResult<String, String>? {
                    assertThat(unit.toNanos(timeout)).isBetween(0L, TimeUnit.MILLISECONDS.toNanos(ACK_WAIT_MS))
                    assertThat(submitted).containsExactly(first, independent)
                    assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse()
                    TransactionTemplate(DataSourceTransactionManager(dataSource)).executeWithoutResult {
                        val locked =
                            db
                                .sql("SELECT id FROM community_outbox WHERE id = :id FOR UPDATE NOWAIT")
                                .param("id", first)
                                .query(UUID::class.java)
                                .single()
                        assertThat(locked).isEqualTo(first)
                    }
                    otherWorker.publish()
                    complete(null)
                    return super.get(timeout, unit)
                }
            }
        val worker =
            relay { id ->
                assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse()
                submitted += id
                if (id == first) pending else acknowledged()
            }

        worker.publish()
        assertThat(submitted).containsExactly(first, independent)
        worker.publish()
        assertThat(submitted).containsExactly(first, independent, successor)
        assertThat(topics)
            .containsExactly(CommunityEvents.SPACE_TOPIC, CommunityEvents.SPACE_TOPIC, CommunityEvents.MEMBERSHIP_TOPIC)
    }

    @Test
    fun `reclaims an expired claim and ignores the old owner's successful acknowledgement`() {
        val partition = UUID.randomUUID()
        val head = insert(partition)
        val successor = insert(partition, CommunityEvents.MEMBERSHIP_TOPIC)
        val retried = mutableListOf<UUID>()
        val recoveringWorker =
            relay { id ->
                retried += id
                CompletableFuture.failedFuture(IllegalStateException("delivery failed"))
            }
        val originalWorker =
            relay {
                db
                    .sql("UPDATE community_outbox SET claim_expires_at = now() WHERE id = :id")
                    .param("id", head)
                    .update()
                recoveringWorker.publish()
                acknowledged()
            }

        originalWorker.publish()
        assertThat(retried).containsExactly(head)
        val afterRecovery = relay { error("Backoff must block both the recovered head and its successor") }
        afterRecovery.publish()

        db
            .sql("UPDATE community_outbox SET next_attempt_at = now() WHERE id = :id")
            .param("id", head)
            .update()
        val worker =
            relay { id ->
                retried += id
                acknowledged()
            }
        worker.publish()
        worker.publish()
        assertThat(retried).containsExactly(head, head, successor)
    }

    private fun insert(
        partition: UUID = UUID.randomUUID(),
        topic: String = CommunityEvents.SPACE_TOPIC,
    ): UUID {
        val id = UUID.randomUUID()
        db
            .sql(
                """
                INSERT INTO community_outbox (id, topic, partition_key, payload, created_at)
                VALUES (:id, :topic, :partition, :payload, now())
                """.trimIndent(),
            ).param("id", id)
            .param("partition", partition)
            .param("topic", topic)
            .param("payload", id.toString())
            .update()
        return id
    }

    private fun relay(send: (UUID) -> CompletableFuture<SendResult<String, String>>): CommunityOutboxRelay {
        @Suppress("UNCHECKED_CAST")
        val kafka = Mockito.mock(KafkaTemplate::class.java) as KafkaTemplate<String, String>
        Mockito.`when`(kafka.send(Mockito.any<ProducerRecord<String, String>>())).thenAnswer {
            val record = it.getArgument<ProducerRecord<String, String>>(0)
            topics += record.topic()
            send(UUID.fromString(record.value()))
        }
        val kafkaProperties =
            KafkaProperties().apply {
                producer.properties["delivery.timeout.ms"] = ACK_WAIT_MS.toString()
                producer.properties["max.block.ms"] = "5000"
            }
        return CommunityOutboxRelay(db, kafka, kafkaProperties)
    }

    private fun acknowledged(): CompletableFuture<SendResult<String, String>> = CompletableFuture.completedFuture(null)

    private companion object {
        const val ACK_WAIT_MS = 2000L
    }
}
