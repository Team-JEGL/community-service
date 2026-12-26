package com.github.teamjegl.community

import com.github.teamjegl.community.space.GlobalSpace
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import org.junit.jupiter.params.provider.ValueSource
import org.springframework.beans.factory.annotation.Autowired
import java.time.Instant
import java.util.UUID
import java.util.concurrent.Callable
import java.util.concurrent.Executors

class OpeningApiTest : CommunityApiTest() {
    @Autowired
    private lateinit var global: GlobalSpace

    @Test
    fun `opening a crew completes at once and publishes its events in order`() {
        val owner = newId()
        val opening = open(owner)

        assertThat(opening.status).isEqualTo(201)
        assertThat(opening.text("/status")).isEqualTo("COMPLETED")
        assertThat(opening.location).isEqualTo("/api/v1/space-openings/${opening.text("/openingId")}")
        val read = call("getSpaceOpening", "GET", checkNotNull(opening.location), owner)
        assertThat(read.body).isEqualTo(opening.body)

        val spaceId = UUID.fromString(opening.text("/spaceId"))
        val space = call("getSpace", "GET", "/api/v1/spaces/$spaceId", owner)
        assertThat(space.text("/status")).isEqualTo("ACTIVE")
        assertThat(space.text("/ownerRef/id")).isEqualTo(owner.toString())
        assertThat(space.body!!["memberCount"].intValue()).isEqualTo(1)
        assertThat(space.body["rootChannelId"].isNull).isTrue()

        val events = events(spaceId)
        assertThat(events.map { it["type"].stringValue() }).containsExactly(
            "community.space.created.v1",
            "community.membership.member-joined.v1",
            "community.space.status-changed.v1",
            "community.space.opening-settled.v1",
        )
        assertThat(events[0].at("/data/status").stringValue()).isEqualTo("DRAFT")
        assertThat(events[1].at("/data/role").stringValue()).isEqualTo("OWNER")
        assertThat(events[1].at("/data/joinedVia").stringValue()).isEqualTo("FOUNDER")
        assertThat(events[2].at("/data/toStatus").stringValue()).isEqualTo("ACTIVE")
        assertThat(events[2].at("/data/changedBy/executedBy/id").stringValue()).isEqualTo(SYSTEM)
        assertThat(events[3].at("/data/openingId").stringValue()).isEqualTo(opening.text("/openingId"))
        val first = events[0]["id"].stringValue()
        assertThat(events.map { it["correlationid"].stringValue() }).containsOnly(first)
        assertThat(events.drop(1).map { it["causationid"].stringValue() }).containsOnly(first)
    }

    @Test
    fun `an opening is visible to its requester only`() {
        val opening = open(newId())
        val stranger = call("getSpaceOpening", "GET", checkNotNull(opening.location), newId())
        val missing = call("getSpaceOpening", "GET", "/api/v1/space-openings/${newId()}", newId())
        assertThat(listOf(stranger.status, missing.status)).containsOnly(404)
        assertThat(listOf(stranger.code, missing.code)).containsOnly("COMMUNITY_OPENING_NOT_FOUND")
    }

    @Test
    fun `the same key replays the first opening and rejects another request`() {
        val owner = newId()
        val key = newId()
        val first = open(owner, key = key)
        assertThat(open(owner, key = key).body).isEqualTo(first.body)
        assertThat(events(UUID.fromString(first.text("/spaceId")))).hasSize(4)

        val other = open(owner, openingBody(extra = """"description":"other","""), key)
        assertThat(other.status).isEqualTo(422)
        assertThat(other.code).isEqualTo("IDEMPOTENCY_KEY_MISMATCH")
        assertThat(open(newId(), key = key).text("/openingId")).isNotEqualTo(first.text("/openingId"))
    }

    @Test
    fun `concurrent requests neither duplicate a key nor pass the crew limit`() {
        val owner = newId()
        val key = newId()
        val sameKey = inParallel(List(4) { Callable { open(owner, key = key) } })
        assertThat(sameKey.map { it.status }).containsOnly(201)
        assertThat(sameKey.map { it.text("/openingId") }.toSet()).hasSize(1)

        val others = inParallel(List(6) { Callable { open(owner) } })
        assertThat(others.count { it.status == 201 }).isEqualTo(MAX_CREWS - 1)
        assertThat(others.filter { it.status != 201 }.map { it.code }).containsOnly("COMMUNITY_SPACE_LIMIT_EXCEEDED")
    }

    @Test
    fun `closed crews no longer count towards the limit`() {
        val owner = newId()
        val crews = List(MAX_CREWS) { crew(owner) }
        val key = newId()
        val rejected = open(owner, key = key)
        assertThat(rejected.status).isEqualTo(409)
        assertThat(rejected.code).isEqualTo("COMMUNITY_SPACE_LIMIT_EXCEEDED")

        val closed =
            call(
                "changeSpaceStatus",
                "POST",
                "/api/v1/spaces/${crews.first()}/status-transitions",
                owner,
                """{"targetStatus":"CLOSED"}""",
                mapOf("Idempotency-Key" to newId().toString()),
            )
        assertThat(closed.status).isEqualTo(200)
        // A failed request does not use up its key.
        assertThat(open(owner, key = key).status).isEqualTo(201)
    }

    @ParameterizedTest
    @CsvSource(
        "CHANNEL, PERMISSION, COMMUNITY_OPENING_METHOD_NOT_ALLOWED",
        "CHANNEL, ENTITLEMENT_ITEM, COMMUNITY_OPENING_METHOD_NOT_ALLOWED",
        "CREW, ENTITLEMENT_ITEM, COMMUNITY_OPENING_METHOD_NOT_ALLOWED",
        "CREW, AI_EVENT, COMMUNITY_OPENING_METHOD_NOT_ALLOWED",
        "TEAM, PERMISSION, COMMUNITY_POLICY_PENDING",
    )
    fun `phase 2 paths are refused without side effects`(
        type: String,
        method: String,
        code: String,
    ) {
        val reference = """{"namespace":"asset","type":"item-instance","id":"1"}"""
        val extra =
            when (method) {
                "ENTITLEMENT_ITEM" -> """"entitlementItemRef":$reference,"""
                "AI_EVENT" -> """"aiEventRef":$reference,"""
                else -> ""
            }
        val before = counts()
        val response = open(newId(), openingBody(type, method = method, extra = extra))
        assertThat(response.status).isEqualTo(409)
        assertThat(response.code).isEqualTo(code)
        assertThat(counts()).isEqualTo(before)
    }

    @Test
    fun `nested spaces are refused alike for real and unknown parents`() {
        val manager = newId()
        val parents = listOf(channel(manager), crew(manager), newId())
        parents.forEach { parent ->
            listOf("CREW", "TEAM").forEach { type ->
                val response = open(manager, openingBody(type, parent.toString()))
                assertThat(response.status).isEqualTo(409)
                assertThat(response.code).isEqualTo("COMMUNITY_POLICY_PENDING")
            }
        }
    }

    @Test
    fun `an omitted member limit takes the server default and null means none`() {
        val owner = newId()

        fun limit(policy: String) =
            call("getSpacePolicy", "GET", "/api/v1/spaces/${crew(owner, openingBody(policy = policy))}/policy", owner)
                .body!!["memberLimit"]
        val rest = """"joinPolicy":"OPEN","discoveryPolicy":"C1P04_DISCOVERY_A""""
        assertThat(limit("{$rest}").intValue()).isEqualTo(DEFAULT_MEMBERS)
        assertThat(limit("""{$rest,"memberLimit":null}""").isNull).isTrue()
    }

    @Test
    fun `a future start leaves the space scheduled`() {
        val owner = newId()
        val start = Instant.now().plusSeconds(3600)
        val times = """"temporary":true,"scheduledStartAt":"$start","scheduledEndAt":"${start.plusSeconds(60)}","""
        val spaceId = crew(owner, openingBody(extra = times))
        assertThat(call("getSpace", "GET", "/api/v1/spaces/$spaceId", owner).text("/status")).isEqualTo("SCHEDULED")
        assertThat(events(spaceId)[2].at("/data/toStatus").stringValue()).isEqualTo("SCHEDULED")
    }

    @ParameterizedTest
    @ValueSource(
        strings = [
            """{"type":"GLOBAL"}""",
            """{"parentId":"not-a-uuid"}""",
            """{"name":" padded"}""",
            """{"name":""}""",
            """{"name":"two\nlines"}""",
            """{"name":"\u00a0nbsp"}""",
            """{"name":null}""",
            """{"description":"\u0000"}""",
            """{"method":"FREE"}""",
            """{"method":"ENTITLEMENT_ITEM"}""",
            """{"aiEventRef":{"namespace":"asset","type":"event","id":"1"}}""",
            """{"temporary":true}""",
            """{"temporary":"yes"}""",
            """{"scheduledEndAt":"2020-01-01T00:00:00Z"}""",
            """{"scheduledEndAt":"2090-01-01T00:00:00+09:00"}""",
            """{"scheduledStartAt":"2090-13-01T00:00:00Z"}""",
            """{"initialPolicy":null}""",
            """{"initialPolicy":{"discoveryPolicy":"C1P04_DISCOVERY_A"}}""",
            """{"initialPolicy":{"joinPolicy":"OPEN"}}""",
            """{"initialPolicy":{"joinPolicy":"FREE","discoveryPolicy":"C1P04_DISCOVERY_A"}}""",
            """{"initialPolicy":{"joinPolicy":"OPEN","discoveryPolicy":"lower"}}""",
            """{"initialPolicy":{"joinPolicy":"OPEN","discoveryPolicy":"AB","memberLimit":51}}""",
            """{"initialPolicy":{"joinPolicy":"OPEN","discoveryPolicy":"AB","memberLimit":0}}""",
            """{"unknown/field":1}""",
        ],
    )
    fun `invalid openings are rejected with the field that failed`(change: String) {
        val mapper =
            tools.jackson.databind.json.JsonMapper
                .builder()
                .build()
        val body = mapper.readTree(openingBody()) as tools.jackson.databind.node.ObjectNode
        body.setAll(mapper.readTree(change) as tools.jackson.databind.node.ObjectNode)
        val response = open(newId(), body.toString())
        assertThat(response.status).isEqualTo(400)
        assertThat(response.code).isEqualTo("VALIDATION_FAILED")
        assertThat(response.body!!["errors"]).hasSize(1)
    }

    @Test
    fun `an opening needs an idempotency key and a JSON object`() {
        val owner = newId()
        val missing = call("requestSpaceOpening", "POST", "/api/v1/space-openings", owner, openingBody())
        assertThat(missing.status).isEqualTo(400)
        assertThat(missing.text("/errors/0/pointer")).isEqualTo("#/header/Idempotency-Key")
        assertThat(open(owner, "[]").status).isEqualTo(400)
        assertThat(open(owner, "{").status).isEqualTo(400)
    }

    @Test
    fun `the GLOBAL space is created once and announced`() {
        global.afterPropertiesSet()
        val events = events(UUID.fromString(GLOBAL))
        assertThat(events.map { it["type"].stringValue() }).containsExactly("community.space.created.v1")
        assertThat(events.single().at("/data/ownerRef/id").stringValue()).isEqualTo(SYSTEM)
    }

    private fun counts() =
        listOf("community_space", "space_opening", "space_membership", "community_outbox", "idempotent_request").map {
            db.sql("SELECT count(*) FROM $it").query(Int::class.javaObjectType).single()
        }

    private fun <T> inParallel(tasks: List<Callable<T>>): List<T> =
        Executors.newFixedThreadPool(tasks.size).use { pool -> pool.invokeAll(tasks).map { it.get() } }
}
