package com.github.teamjegl.community.qa

import com.github.teamjegl.community.ApiResponse
import com.github.teamjegl.community.MockIssuer
import com.github.teamjegl.community.OpenApiContract
import com.github.teamjegl.community.web.databaseUnavailable
import com.zaxxer.hikari.HikariDataSource
import org.assertj.core.api.Assertions.assertThat
import org.awaitility.Awaitility.await
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.dao.DataAccessResourceFailureException
import org.springframework.dao.DuplicateKeyException
import org.springframework.dao.QueryTimeoutException
import org.springframework.jdbc.UncategorizedSQLException
import org.springframework.test.context.TestPropertySource
import org.springframework.transaction.TransactionSystemException
import java.net.http.HttpResponse
import java.sql.SQLException
import java.sql.Statement
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit

@TestPropertySource(
    properties = ["spring.datasource.hikari.maximum-pool-size=2", "spring.datasource.hikari.connection-timeout=500"],
)
class DatabaseOutageTest : QaApiTest() {
    @Autowired
    private lateinit var pool: HikariDataSource

    private val closed = SQLException("Connection is closed")

    @Test
    fun `connection lost inside a transaction is 503 and the retry succeeds`() {
        val path = "/api/v1/spaces/$id/join-requests"
        val key = mapOf("Idempotency-Key" to newId().toString())
        val request = call("createSpaceJoinRequest", "POST", path, newId(), headers = key).text("/joinRequestId")

        fun approve() = post("$path/$request/approval")
        val failed = failing("PERFORM pg_terminate_backend(pg_backend_pid()); PERFORM pg_sleep(1);") { approve() }
        assertUnavailable("approveSpaceJoinRequest", failed)
        assertThat(approve().statusCode()).isEqualTo(200)
    }

    private fun assertUnavailable(
        operation: String,
        failed: HttpResponse<String>,
    ) {
        assertThat(failed.statusCode()).describedAs(failed.body()).isEqualTo(503)
        assertThat(failed.headers().firstValue("Content-Type").orElse("")).startsWith("application/problem+json")
        assertThat(failed.body()).contains("\"code\":\"DEPENDENCY_UNAVAILABLE\"")
        assertThat(failed.headers().firstValue("Retry-After")).hasValue("1")
        assertThat(OpenApiContract.errors(operation, 503, failed.body())).isEmpty()
    }

    private fun decide() =
        call(
            "decideSpaceAccess",
            "POST",
            "/api/v1/access-decisions",
            owner,
            """{"spaceRef":{"namespace":"community","type":"space","id":"$id"},
                "userId":"$owner","action":"SPACE_VIEW"}""",
            mapOf("Authorization" to "Bearer ${MockIssuer.token("svc-test", "community.access:check", user = false)}"),
        )

    private fun assertDenied(response: ApiResponse) {
        assertThat(response.status).isEqualTo(200)
        assertThat(response.text("/decision")).isEqualTo("DENY")
        assertThat(response.text("/reasonCode")).isEqualTo("UNDETERMINED")
    }

    @Test
    fun `disconnected reads return dependency problems`() {
        val path = "/api/v1/spaces/$id"
        val token = MockIssuer.token(owner.toString(), "community.space:read")

        fun get(url: String) = disconnect { send("GET", url, null, mapOf("Authorization" to "Bearer $token")) }
        assertUnavailable("getSpace", get(path))
        assertUnavailable("listMySpaces", get("/api/v1/me/spaces"))
    }

    @Test
    fun `access is denied both on pool exhaustion and on disconnect during the query`() {
        assertThat(decide().text("/decision")).isEqualTo("ALLOW")
        pool.connection.use {
            pool.connection.use { assertDenied(decide()) }
        }
        assertDenied(disconnect(::decide))
    }

    private fun <T> disconnect(request: () -> T): T =
        pool.connection.use { blocker ->
            blocker.autoCommit = false
            blocker.createStatement().use { statement ->
                statement.execute("LOCK TABLE community_space IN ACCESS EXCLUSIVE MODE")
                val response = CompletableFuture.supplyAsync(request)
                try {
                    terminateWaiter(statement)
                } finally {
                    blocker.rollback()
                }
                response.get(10, TimeUnit.SECONDS)
            }
        }

    private fun terminateWaiter(statement: Statement) {
        val sql =
            """
            SELECT pg_terminate_backend(pid, 2000) FROM pg_locks
            WHERE relation = 'community_space'::regclass AND NOT granted
              AND pg_backend_pid() = ANY(pg_blocking_pids(pid))
            """.trimIndent()
        await().atMost(5, TimeUnit.SECONDS).until {
            statement.executeQuery(sql).use { it.next() && it.getBoolean(1) }
        }
    }

    @Test
    fun `cancelled query and constraint violation stay 500`() {
        val path = "/api/v1/spaces/$id/status-transitions"
        for (error in listOf(
            "PERFORM pg_cancel_backend(pg_backend_pid()); PERFORM pg_sleep(1);",
            "RAISE EXCEPTION USING ERRCODE = '23514';",
            "RAISE EXCEPTION USING ERRCODE = '54000';",
            // The pool also drops the connection for this state, although the database is reachable.
            "RAISE EXCEPTION USING ERRCODE = '0A000';",
        )) {
            val failed = failing(error) { post(path, """{"targetStatus":"CLOSED"}""") }
            assertThat(failed.statusCode()).describedAs("$error ${failed.body()}").isEqualTo(500)
            assertThat(failed.body()).contains("\"INTERNAL_ERROR\"")
        }
    }

    @Test
    fun `failed rollback counts as an outage only with evidence of a lost connection`() {
        fun rollback(
            first: RuntimeException?,
            cause: SQLException = closed,
        ) = TransactionSystemException("JDBC rollback failed", cause).apply {
            first?.let(::initApplicationException)
        }

        fun lost(state: String) = DataAccessResourceFailureException("lost", SQLException("lost", state))
        for (state in listOf("08006", "08003", "57P01", "57P02", "57P03")) {
            assertThat(databaseUnavailable(rollback(lost(state)))).describedAs(state).isTrue()
            assertThat(databaseUnavailable(rollback(null, SQLException("lost", state)))).describedAs(state).isTrue()
        }
        for (first in listOf(
            null,
            IllegalStateException(),
            DuplicateKeyException("duplicate", SQLException("duplicate", "23505")),
            QueryTimeoutException("cancelled", SQLException("cancelled", "57014")),
            UncategorizedSQLException("task", null, SQLException("unsupported", "0A000")),
        )) {
            assertThat(databaseUnavailable(rollback(first))).describedAs("$first").isFalse()
        }
    }

    private fun post(
        path: String,
        body: String? = null,
    ): HttpResponse<String> {
        val token = MockIssuer.token(owner.toString(), "community.space:read community.space:write")
        val headers =
            mapOf(
                "Authorization" to "Bearer $token",
                "Content-Type" to "application/json",
                "Idempotency-Key" to newId().toString(),
            )
        return send("POST", path, body, headers)
    }

    /** Runs [statements] inside the transaction of the request, when it writes its event. */
    private fun <T> failing(
        statements: String,
        request: () -> T,
    ): T {
        db
            .sql(
                """
                CREATE FUNCTION fail_outage() RETURNS trigger LANGUAGE plpgsql AS
                $$ BEGIN $statements RETURN NEW; END $$;
                CREATE TRIGGER fail_outage BEFORE INSERT ON community_outbox
                FOR EACH ROW EXECUTE FUNCTION fail_outage()
                """.trimIndent(),
            ).update()
        return try {
            request()
        } finally {
            db.sql("DROP TRIGGER fail_outage ON community_outbox; DROP FUNCTION fail_outage()").update()
        }
    }
}
