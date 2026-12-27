package com.github.teamjegl.community.qa

import com.github.teamjegl.community.MockIssuer
import com.github.teamjegl.community.OpenApiContract
import com.github.teamjegl.community.web.databaseUnavailable
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.springframework.dao.DataAccessResourceFailureException
import org.springframework.dao.DuplicateKeyException
import org.springframework.dao.QueryTimeoutException
import org.springframework.jdbc.UncategorizedSQLException
import org.springframework.transaction.TransactionSystemException
import java.net.http.HttpResponse
import java.sql.SQLException

class DatabaseOutageTest : QaApiTest() {
    private val closed = SQLException("Connection is closed")

    @Test
    fun `connection lost inside a transaction is 503 and the retry succeeds`() {
        val path = "/api/v1/spaces/$id/join-requests"
        val key = mapOf("Idempotency-Key" to newId().toString())
        val request = call("createSpaceJoinRequest", "POST", path, newId(), headers = key).text("/joinRequestId")

        fun approve() = post("$path/$request/approval")
        val failed = failing("PERFORM pg_terminate_backend(pg_backend_pid()); PERFORM pg_sleep(1);") { approve() }
        assertThat(failed.statusCode()).describedAs(failed.body()).isEqualTo(503)
        assertThat(failed.body()).contains("\"DEPENDENCY_UNAVAILABLE\"")
        assertThat(failed.headers().firstValue("Retry-After")).hasValue("1")
        assertThat(OpenApiContract.errors("approveSpaceJoinRequest", 503, failed.body())).isEmpty()
        assertThat(approve().statusCode()).isEqualTo(200)
    }

    @Test
    fun `cancelled query and constraint violation stay 500`() {
        val path = "/api/v1/spaces/$id/status-transitions"
        for (error in listOf(
            "PERFORM pg_cancel_backend(pg_backend_pid()); PERFORM pg_sleep(1);",
            "RAISE EXCEPTION USING ERRCODE = '23514';",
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
