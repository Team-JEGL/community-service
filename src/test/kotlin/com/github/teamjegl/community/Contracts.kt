package com.github.teamjegl.community

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.networknt.schema.SchemaLocation
import com.networknt.schema.SchemaRegistry
import com.networknt.schema.SpecificationVersion
import org.yaml.snakeyaml.Yaml
import java.io.File

/** Checks responses against `contracts/openapi`. */
object OpenApiContract {
    private const val DOCUMENT_URI = "https://team-jegl.local/contracts/community-service.openapi.yaml"
    private val json = ObjectMapper()
    val document: JsonNode =
        File("contracts/openapi/community-service.openapi.yaml").reader().use { reader ->
            json.valueToTree(Yaml().load<Any>(reader))
        }
    private val registry =
        SchemaRegistry.withDefaultDialect(SpecificationVersion.DRAFT_2020_12) { builder ->
            builder.schemas(mapOf(DOCUMENT_URI to document.toString()))
        }

    fun errors(
        operationId: String,
        status: Int,
        body: String,
    ): List<String> {
        val (path, method) = operation(operationId)
        val response =
            document
                .path("paths")
                .path(path)
                .path(method)
                .path("responses")
                .path(status.toString())
        return when {
            response.isMissingNode -> listOf("$operationId does not declare $status")
            status == 204 -> if (body.isEmpty()) emptyList() else listOf("204 must not have a body")
            else -> bodyErrors(path, method, status, body)
        }
    }

    private fun bodyErrors(
        path: String,
        method: String,
        status: Int,
        body: String,
    ): List<String> {
        val pointer =
            if (status >= 400) {
                "/components/schemas/Problem"
            } else {
                "/paths/${path.replace("/", "~1")}/$method/responses/$status/content/application~1json/schema"
            }
        val schema = registry.getSchema(SchemaLocation.of("$DOCUMENT_URI#$pointer"))
        return schema.validate(json.readTree(body)).map { it.toString() }
    }

    private fun operation(operationId: String): Pair<String, String> =
        document
            .path("paths")
            .properties()
            .flatMap { (path, item) ->
                item.properties().map { (method, operation) -> Triple(path, method, operation) }
            }.single { (_, _, operation) -> operation.path("operationId").asText() == operationId }
            .let { (path, method) -> path to method }
}

/** Checks events against `contracts/events` and the published platform-common schemas. */
object EventContract {
    private val json = ObjectMapper()
    private val registry =
        SchemaRegistry.withDefaultDialect(SpecificationVersion.DRAFT_2020_12) { builder ->
            val shared =
                listOf("cloudevent-envelope-1.5.0", "principal-ref", "resource-ref").map { name ->
                    val resource = "/schemas/$name.schema.json"
                    json.readTree(requireNotNull(javaClass.getResource(resource)) { resource })
                }
            builder.schemas(shared.associate { it.path("\$id").asText() to it.toString() })
        }

    fun schema(type: String): JsonNode = json.readTree(File("contracts/events/schemas/$type.schema.json"))

    fun errors(
        type: String,
        payload: String,
    ): List<String> {
        val event = json.readTree(payload)
        val definition = schema(type)
        val errors = registry.getSchema(definition).validate(event).map { it.toString() }
        val key = event.at(definition.path("x-partition-key").asText()).asText()
        // Draft 2020-12 cannot compare two instance values.
        if (event.path("partitionkey").asText() != key || event.path("subject").asText() != "space/$key") {
            return errors + "The space ID must match partitionkey and subject"
        }
        return errors
    }
}
