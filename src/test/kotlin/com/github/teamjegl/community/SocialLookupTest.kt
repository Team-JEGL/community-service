package com.github.teamjegl.community

import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import com.github.teamjegl.community.space.CommunityFailure
import com.github.teamjegl.community.space.SocialFailureLog
import com.github.teamjegl.community.space.SocialHttp
import com.github.teamjegl.community.space.SocialLookup
import com.github.teamjegl.community.space.SocialStatusException
import com.github.teamjegl.community.space.SocialTokens
import com.nimbusds.jose.crypto.RSASSAVerifier
import com.nimbusds.jose.jwk.gen.RSAKeyGenerator
import com.nimbusds.jwt.SignedJWT
import com.sun.net.httpserver.HttpServer
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import org.slf4j.LoggerFactory
import org.springframework.boot.convert.ApplicationConversionService
import org.springframework.boot.test.context.runner.ApplicationContextRunner
import tools.jackson.databind.json.JsonMapper
import java.net.InetSocketAddress
import java.net.URLDecoder
import java.net.http.HttpRequest
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import java.util.UUID
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicInteger

/** Token issue, renewal and failure handling against local HTTP servers, without the application or a database. */
class SocialLookupTest {
    private val viewer = UUID.randomUUID()
    private val target = UUID.randomUUID()
    private val clock = TestClock()
    private val forms = ConcurrentLinkedQueue<String>()
    private val used = ConcurrentLinkedQueue<String>()
    private val issued = AtomicInteger()
    private val workers = Executors.newVirtualThreadPerTaskExecutor()

    @Volatile private var tokenStatus = 200

    @Volatile private var tokenBody: (Int) -> String = { token("issued-$it") }

    @Volatile private var tokenDelay = 0L

    @Volatile private var tokenBodyDelay = 0L

    @Volatile private var socialStatus: (String) -> Int = { 200 }

    private val server =
        HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            createContext("/oauth2/token") { exchange ->
                forms.add(exchange.requestBody.bufferedReader().readText())
                Thread.sleep(tokenDelay)
                val bytes = tokenBody(issued.incrementAndGet()).toByteArray()
                exchange.sendResponseHeaders(tokenStatus, bytes.size.toLong())
                exchange.responseBody.flush()
                Thread.sleep(tokenBodyDelay)
                exchange.responseBody.use { it.write(bytes) }
            }
            createContext("/api/v1/internal/relationships/lookup") { exchange ->
                exchange.requestBody.readAllBytes()
                val token = exchange.requestHeaders.getFirst("Authorization").removePrefix("Bearer ")
                used.add(token)
                val status = socialStatus(token)
                val item = """{"authorId":"$target","following":false,"blocked":false}"""
                val bytes = (if (status == 200) """{"items":[$item]}""" else "$SECRET_BODY $viewer").toByteArray()
                exchange.sendResponseHeaders(status, bytes.size.toLong())
                exchange.responseBody.use { it.write(bytes) }
            }
            executor = workers
            start()
        }
    private val port = server.address.port
    private val origin = "http://127.0.0.1:$port"

    @AfterEach
    fun stop() {
        server.stop(0)
        workers.shutdownNow()
    }

    private fun social(
        base: String = origin,
        tokenUrl: String = "$origin/oauth2/token",
        secret: String = key.toJSONString(),
        hosts: List<String> = emptyList(),
    ): SocialLookup {
        val http = SocialHttp(hosts)
        val mapper = JsonMapper()
        return SocialLookup(mapper, http, SocialTokens(http, mapper, tokenUrl, "svc-community", secret, clock), base)
    }

    private fun SocialLookup.allowed() = visible(viewer, listOf(target), deadline()) == setOf(target)

    private fun token(
        value: String,
        seconds: Long = 900,
    ) = """{"access_token":"$value","token_type":"Bearer","expires_in":$seconds}"""

    @Test
    fun `expired deadline times out before building the request`() {
        val http = SocialHttp(emptyList())
        // Building this request would fail because it has no URI.
        assertThatThrownBy { http.send(HttpRequest.newBuilder(), System.nanoTime()) }
            .isInstanceOf(TimeoutException::class.java)
    }

    @Test
    fun `requests one scope with a signed assertion`() {
        assertThat(social().allowed()).isTrue()
        val form =
            forms.single().split("&").associate {
                it.substringBefore("=") to URLDecoder.decode(it.substringAfter("="), Charsets.UTF_8)
            }
        assertThat(form.keys)
            .containsExactlyInAnyOrder("grant_type", "scope", "client_id", "client_assertion_type", "client_assertion")
        assertThat(form["grant_type"]).isEqualTo("client_credentials")
        assertThat(form["scope"]).isEqualTo("social.relationship.internal:read")
        assertThat(form["client_id"]).isEqualTo("svc-community")
        val jwt = SignedJWT.parse(form["client_assertion"])
        assertThat(jwt.verify(RSASSAVerifier(key.toRSAPublicKey()))).isTrue()
        assertThat(jwt.header.keyID).isEqualTo(key.keyID)
        with(jwt.jwtClaimsSet) {
            assertThat(listOf(issuer, subject)).containsOnly("svc-community")
            assertThat(audience).containsExactly("$origin/oauth2/token")
            assertThat(Duration.between(issueTime.toInstant(), expirationTime.toInstant())).hasSeconds(60)
            assertThat(jwtid).isNotBlank()
        }
    }

    @Test
    fun `renews one minute before expiry and recovers after expiry`() {
        val social = social()
        for ((second, expected) in listOf(0L to 1, 839L to 1, 840L to 2, 5000L to 3)) {
            clock.now = Instant.EPOCH.plusSeconds(second)
            assertThat(social.allowed()).isTrue()
            assertThat(used.last()).isEqualTo("issued-$expected")
        }
        assertThat(forms).hasSize(3)
    }

    @Test
    fun `failed renewal never falls back to the old token and recovers later`() {
        val social = social()
        assertThat(social.allowed()).isTrue()
        clock.now = Instant.EPOCH.plusSeconds(901)
        tokenStatus = 500
        assertUnavailable(social)
        assertThat(used).containsExactly("issued-1")
        tokenStatus = 200
        assertThat(social.allowed()).isTrue()
        assertThat(used.last()).isEqualTo("issued-3")
    }

    @Test
    fun `concurrent requests share one token request`() {
        tokenDelay = 300
        val social = social()
        assertThat(together { social.allowed() }).containsOnly(true)
        assertThat(forms).hasSize(1)
        clock.now = Instant.EPOCH.plusSeconds(840)
        assertThat(together { social.allowed() }).containsOnly(true)
        assertThat(forms).hasSize(2)
    }

    @Test
    fun `concurrent requests share one failure`() {
        tokenDelay = 300
        tokenStatus = 400
        val social = social()
        assertThat(together { social.allowed() }).containsOnly(false)
        assertThat(forms).hasSize(1)
        assertThat(used).isEmpty()
    }

    private fun together(action: () -> Boolean): List<Boolean> =
        Executors.newVirtualThreadPerTaskExecutor().use { pool ->
            List(20) { pool.submit<Boolean> { action() } }.map { it.get(10, TimeUnit.SECONDS) }
        }

    @ParameterizedTest
    @ValueSource(booleans = [false, true])
    fun `slow token response is unavailable within the limit`(headersFirst: Boolean) {
        if (headersFirst) tokenBodyDelay = 5000 else tokenDelay = 5000
        val started = System.nanoTime()
        assertUnavailable(social())
        assertThat(Duration.ofNanos(System.nanoTime() - started)).isLessThan(Duration.ofSeconds(4))
        assertThat(used).isEmpty()
    }

    @ParameterizedTest
    @ValueSource(
        strings = [
            "{}",
            "not json",
            """{"access_token":"a","token_type":"Basic","expires_in":900}""",
            """{"access_token":"a b","token_type":"Bearer","expires_in":900}""",
            """{"access_token":"a","token_type":"Bearer","expires_in":0}""",
            """{"access_token":"a","token_type":"Bearer","expires_in":900,"scope":"social.relationship:write"}""",
        ],
    )
    fun `unusable token response never reaches social`(body: String) {
        tokenBody = { body }
        assertUnavailable(social())
        assertThat(used).isEmpty()
    }

    @Test
    fun `401 replaces the token and retries once`() {
        socialStatus = { if (it == "issued-1") 401 else 200 }
        val social = social()
        assertThat(social.allowed()).isTrue()
        assertThat(used).containsExactly("issued-1", "issued-2")
        assertThat(social.allowed()).isTrue()
        assertThat(forms).hasSize(2)
    }

    @Test
    fun `repeated 401 stops after one retry and other statuses are not retried`() {
        val social = social()
        socialStatus = { 401 }
        assertUnavailable(social)
        assertThat(used).containsExactly("issued-1", "issued-2")
        socialStatus = { 403 }
        assertUnavailable(social)
        assertThat(used).hasSize(3)
        assertThat(forms).hasSize(3)
    }

    @Test
    fun `plain HTTP needs an exactly listed host`() {
        val local = "http://localhost:$port"
        assertThat(social(base = local, hosts = listOf("localhost")).allowed()).isTrue()
        assertThat(social(base = "$local/", hosts = listOf("other", "localhost")).allowed()).isTrue()
        val sent = used.size
        for (hosts in listOf(emptyList(), listOf("local"), listOf("localhost.internal"), listOf("LOCALHOST"))) {
            assertUnavailable(social(base = local, hosts = hosts))
        }
        for (url in listOf("http://user@localhost:$port", "$local?x=", "ftp://localhost", "")) {
            assertUnavailable(social(base = url, hosts = listOf("localhost")))
        }
        assertThat(used).hasSize(sent)
    }

    @Test
    fun `host list does not open the token address`() {
        assertUnavailable(social(tokenUrl = "http://localhost:$port/oauth2/token", hosts = listOf("localhost")))
        assertThat(forms).isEmpty()
    }

    @Test
    fun `HTTPS needs no host entry`() {
        val http = SocialHttp(emptyList())
        val endpoint = http.socialEndpoint("https://social.internal", "/x")
        assertThat(endpoint.toString()).isEqualTo("https://social.internal/x")
        assertThat(http.tokenEndpoint("https://auth.internal/oauth2/token").host).isEqualTo("auth.internal")
    }

    @ParameterizedTest
    @ValueSource(strings = ["*", "*.internal", "social-*", "http://social", "social:8080", "social/", "social,,other"])
    fun `rejects wildcards and anything but host names at startup`(hosts: String) {
        context.withPropertyValues("community.social.http-hosts=$hosts").run { assertThat(it).hasFailed() }
    }

    @Test
    fun `host list is empty by default and comma separated`() {
        for (property in listOf("unrelated=1", "community.social.http-hosts=")) {
            context.withPropertyValues(property).run {
                val http = it.getBean(SocialHttp::class.java)
                assertThatThrownBy { http.socialEndpoint("http://social", "/x") }.isNotNull()
            }
        }
        context.withPropertyValues("community.social.http-hosts=social, other").run {
            assertThat(it.getBean(SocialHttp::class.java).socialEndpoint("http://other", "/x").host).isEqualTo("other")
        }
    }

    @Test
    fun `logs name only the status or exception type`() {
        val events =
            logged {
                socialStatus = { 500 }
                assertUnavailable(social())
                tokenStatus = 400
                tokenBody = { SECRET_BODY }
                assertUnavailable(social())
                tokenStatus = 200
                assertUnavailable(social())
                assertUnavailable(social(secret = "$SECRET_BODY ${key.toJSONString()}"))
                assertUnavailable(social(secret = ""))
            }
        assertThat(events.map { it.formattedMessage }).allMatch { it.matches(safeMessage) }
        assertThat(events.map { it.formattedMessage }).contains(
            "Social lookup failed: HTTP 500 (suppressed=0)",
            "Social token failed: HTTP 400 (suppressed=0)",
            "Social token failed: SocialConfigurationException (suppressed=0)",
        )
        assertThat(events).hasSize(5).allMatch { it.throwableProxy == null }
        val text = events.joinToString { it.formattedMessage }
        for (secret in listOf(SECRET_BODY, "issued-", viewer.toString(), target.toString(), key.keyID)) {
            assertThat(text).doesNotContain(secret)
        }
    }

    @Test
    fun `repeated failures are logged once a minute with a count`() {
        var now = 0L
        val events =
            logged {
                val log = SocialFailureLog { now }
                repeat(50) { log.record("lookup", SocialStatusException(500)) }
                log.record("token", SocialStatusException(500))
                now = TimeUnit.MINUTES.toNanos(1)
                log.record("lookup", SocialStatusException(500))
            }
        assertThat(events.map { it.formattedMessage }).containsExactly(
            "Social lookup failed: HTTP 500 (suppressed=0)",
            "Social token failed: HTTP 500 (suppressed=0)",
            "Social lookup failed: HTTP 500 (suppressed=49)",
        )
    }

    private fun logged(action: () -> Unit): List<ILoggingEvent> {
        val logger = LoggerFactory.getLogger(SocialLookup::class.java) as Logger
        val events = ListAppender<ILoggingEvent>().apply { start() }
        logger.addAppender(events)
        try {
            action()
        } finally {
            logger.detachAppender(events)
        }
        return events.list.toList()
    }

    private fun assertUnavailable(social: SocialLookup) {
        assertThatThrownBy { social.verify(viewer, target, CommunityFailure(404, "MISSING")) }
            .isInstanceOfSatisfying(CommunityFailure::class.java) {
                assertThat(it.status to it.code).isEqualTo(503 to "DEPENDENCY_UNAVAILABLE")
            }
    }

    private class TestClock : Clock() {
        @Volatile var now: Instant = Instant.EPOCH

        override fun instant(): Instant = now

        override fun getZone(): ZoneId = ZoneOffset.UTC

        override fun withZone(zone: ZoneId): Clock = fixed(now, zone)
    }

    private companion object {
        const val SECRET_BODY = "sensitive-body"
        val key = RSAKeyGenerator(2048).keyID("unit-key").generate()
        val safeMessage = Regex("Social (token|lookup) failed: (HTTP \\d{3}|[A-Za-z]+Exception) \\(suppressed=\\d+\\)")
        val context =
            ApplicationContextRunner()
                // SpringApplication installs the same conversion service.
                .withInitializer {
                    it.beanFactory.conversionService = ApplicationConversionService.getSharedInstance()
                }.withBean(SocialHttp::class.java)
    }
}
