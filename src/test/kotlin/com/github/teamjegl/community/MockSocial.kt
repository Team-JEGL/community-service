package com.github.teamjegl.community

import com.nimbusds.jose.jwk.gen.RSAKeyGenerator
import com.sun.net.httpserver.HttpServer
import tools.jackson.databind.json.JsonMapper
import java.net.InetSocketAddress
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

object MockSocial {
    val modes = ConcurrentHashMap<UUID, String>()
    val clientSecret: String = RSAKeyGenerator(2048).keyID("social-test").generate().toJSONString()
    private val mapper = JsonMapper()
    private val server =
        HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            createContext("/api/v1/internal/relationships/lookup") { exchange ->
                check(exchange.requestMethod == "POST")
                check(exchange.requestHeaders.getFirst("Authorization") == "Bearer mock-service")
                val body = mapper.readTree(exchange.requestBody)
                val viewer = UUID.fromString(body["viewerId"].stringValue())
                if (modes[viewer] == "stall") {
                    exchange.sendResponseHeaders(200, 0)
                    exchange.responseBody.flush()
                    java.util.concurrent.TimeUnit.SECONDS
                        .sleep(5)
                    exchange.close()
                    return@createContext
                }
                val items =
                    body["authorIds"].mapNotNull { node ->
                        val id = UUID.fromString(node.stringValue())
                        when (modes[viewer] ?: modes[id]) {
                            "missing" -> {
                                null
                            }

                            "wrong" -> {
                                mapOf("authorId" to viewer, "following" to false, "blocked" to false)
                            }

                            else -> {
                                mapOf(
                                    "authorId" to id,
                                    "following" to false,
                                    "blocked" to (modes[viewer] == "block" || modes[id] == "block"),
                                )
                            }
                        }
                    }
                val bytes = mapper.writeValueAsBytes(mapOf("items" to items))
                exchange.sendResponseHeaders(if (modes[viewer] == "fail") 403 else 200, bytes.size.toLong())
                exchange.responseBody.use { it.write(bytes) }
            }
            createContext("/oauth2/token") { exchange ->
                val bytes = """{"access_token":"mock-service","token_type":"Bearer","expires_in":900}""".toByteArray()
                exchange.sendResponseHeaders(200, bytes.size.toLong())
                exchange.responseBody.use { it.write(bytes) }
            }
            executor =
                java.util.concurrent.Executors
                    .newVirtualThreadPerTaskExecutor()
            start()
        }
    val url = "http://127.0.0.1:${server.address.port}"
}
