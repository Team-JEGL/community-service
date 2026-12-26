package com.github.teamjegl.community.qa

import com.github.teamjegl.community.space.SpaceRole
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.dao.DuplicateKeyException
import org.springframework.transaction.support.TransactionTemplate
import java.security.MessageDigest
import java.util.HexFormat
import java.util.UUID
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.TimeUnit

class IntegrityTest : QaApiTest() {
    @Autowired
    private lateinit var transactions: TransactionTemplate

    private val connected = CyclicBarrier(2)

    @Test
    fun `published schemas match platform common c51cb9c`() {
        val hashes =
            mapOf(
                "cloudevent-envelope-1.5.0" to "232e7b57ffe480995f98bb1e99ffbd6100804d6b10003a2cf065d6b75d78c821",
                "principal-ref" to "0cda606fc32fa181a1411c00b0a721feab94f14851c6053714587249e499be25",
                "resource-ref" to "a612405380a3071de7cd074ad50095ed99b1fa8e95b8f70a504dda01c79ead0b",
            )
        hashes.forEach { (name, hash) ->
            val url = requireNotNull(javaClass.getResource("/schemas/$name.schema.json"))
            assertThat(url.toString()).contains("common-contracts-1.7.0.jar!")
            val digest = MessageDigest.getInstance("SHA-256").digest(url.readBytes())
            assertThat(HexFormat.of().formatHex(digest)).describedAs(name).isEqualTo(hash)
        }
    }

    @Test
    fun `duplicate members and second owners violate unique constraints`() {
        val user = target
        assertThatThrownBy { member(id, user = user) }.isInstanceOf(DuplicateKeyException::class.java)
        assertThatThrownBy { member(id, SpaceRole.OWNER) }.isInstanceOf(DuplicateKeyException::class.java)
        assertThatThrownBy { promote(user) }.isInstanceOf(DuplicateKeyException::class.java)
        val other = newId()
        val insert = { attempt { member(id, user = other) } }
        assertThat(race(insert, insert)).containsExactlyInAnyOrder(true, false)
        db
            .sql("UPDATE space_membership SET role = 'ADMIN' WHERE space_id = ? AND user_id = ?")
            .params(id, owner)
            .update()
        try {
            assertThat(race({ attempt { promote(user) } }, { attempt { promote(other) } }))
                .containsExactlyInAnyOrder(true, false)
        } finally {
            db.sql("UPDATE space_membership SET role = 'MEMBER' WHERE space_id = ?").param(id).update()
            promote(owner)
        }
    }

    private fun promote(user: UUID) {
        val sql = "UPDATE space_membership SET role = 'OWNER' WHERE space_id = ? AND user_id = ?"
        assertThat(db.sql(sql).params(id, user).update()).isOne()
    }

    private fun attempt(action: () -> Unit) =
        try {
            transactions.executeWithoutResult {
                connected.await(10, TimeUnit.SECONDS)
                action()
            }
            true
        } catch (_: DuplicateKeyException) {
            false
        }
}
