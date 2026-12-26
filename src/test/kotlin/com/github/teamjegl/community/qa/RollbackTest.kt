package com.github.teamjegl.community.qa

import com.github.teamjegl.community.ApiResponse
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test

class RollbackTest : QaApiTest() {
    @Test
    fun `opening rolls back even on the fourth event`() {
        for (late in listOf(false, true)) {
            val key = newId()
            verifyRollback(201, late) { declared ->
                call(
                    "requestSpaceOpening",
                    "POST",
                    "/api/v1/space-openings",
                    owner,
                    openingBody(),
                    mapOf("Idempotency-Key" to key.toString()),
                    declared,
                )
            }
        }
    }

    @Test
    fun `policy role departure expulsion and close roll back`() {
        val user = target
        val key = newId()
        verifyRollback(200) { policy(declared = it) }
        verifyRollback(200) { role(declared = it) }
        verifyRollback(204) { remove(user, it) }
        val other = member(id)
        verifyRollback(204) {
            call("removeSpaceMember", "DELETE", "/api/v1/spaces/$id/members/$other", owner, declared = it)
        }
        verifyRollback(200) { close(key = key, declared = it) }
    }

    private fun verifyRollback(
        success: Int,
        late: Boolean = false,
        request: (Boolean) -> ApiResponse,
    ) {
        val before = snapshot()
        val condition = if (late) "WHEN (NEW.payload::jsonb ->> 'type' = 'community.space.opening-settled.v1')" else ""
        db
            .sql(
                """
                CREATE FUNCTION fail_outbox() RETURNS trigger LANGUAGE plpgsql AS
                $$ BEGIN RAISE EXCEPTION 'QA outbox failure'; END $$;
                CREATE TRIGGER fail_event BEFORE INSERT ON community_outbox
                FOR EACH ROW $condition EXECUTE FUNCTION fail_outbox()
                """.trimIndent(),
            ).update()
        try {
            assertThat(request(false).status).isBetween(500, 599)
            assertThat(snapshot()).isEqualTo(before)
        } finally {
            db.sql("DROP TRIGGER fail_event ON community_outbox; DROP FUNCTION fail_outbox()").update()
        }
        assertThat(request(true).status).isEqualTo(success)
    }

    private fun snapshot() =
        listOf("community_space", "space_membership", "space_opening", "idempotent_request", "community_outbox")
            .associateWith { table ->
                db.sql("SELECT to_jsonb(t)::text FROM $table t ORDER BY 1").query(String::class.java).list()
            }
}
