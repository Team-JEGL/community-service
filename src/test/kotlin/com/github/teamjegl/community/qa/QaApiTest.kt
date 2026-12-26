package com.github.teamjegl.community.qa

import com.github.teamjegl.community.CommunityApiTest
import java.util.UUID
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

abstract class QaApiTest : CommunityApiTest() {
    protected val owner = newId()
    protected val id by lazy { crew(owner) }
    protected val target by lazy { member(id) }

    protected fun role(
        value: String = "ADMIN",
        declared: Boolean = true,
    ) = call(
        "changeSpaceMemberRole",
        "PATCH",
        "/api/v1/spaces/$id/members/$target",
        owner,
        """{"role":"$value"}""",
        declared = declared,
    )

    protected fun remove(
        actor: UUID,
        declared: Boolean = true,
    ) = call("removeSpaceMember", "DELETE", "/api/v1/spaces/$id/members/$target", actor, declared = declared)

    protected fun policy(
        headers: Map<String, String> = emptyMap(),
        declared: Boolean = true,
    ) = call(
        "updateSpacePolicy",
        "PATCH",
        "/api/v1/spaces/$id/policy",
        owner,
        """{"joinPolicy":"OPEN"}""",
        headers,
        declared,
    )

    protected fun close(
        space: UUID = id,
        key: UUID = newId(),
        declared: Boolean = true,
    ) = call(
        "changeSpaceStatus",
        "POST",
        "/api/v1/spaces/$space/status-transitions",
        owner,
        """{"targetStatus":"CLOSED"}""",
        mapOf("Idempotency-Key" to key.toString()),
        declared,
    )

    protected fun <T> race(vararg actions: () -> T): List<T> =
        Executors.newFixedThreadPool(actions.size).use { pool ->
            val start = CyclicBarrier(actions.size)
            actions
                .map { action ->
                    pool.submit<T> {
                        start.await(10, TimeUnit.SECONDS)
                        action()
                    }
                }.map { it.get(25, TimeUnit.SECONDS) }
        }
}
