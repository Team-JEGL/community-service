package com.github.teamjegl.community.web

import com.github.teamjegl.community.space.CommunityFailure
import com.github.teamjegl.community.space.FieldError
import jakarta.servlet.http.HttpServletRequest
import jakarta.servlet.http.HttpServletResponse
import org.slf4j.LoggerFactory
import org.slf4j.event.Level
import org.springframework.beans.TypeMismatchException
import org.springframework.core.annotation.Order
import org.springframework.dao.DataAccessResourceFailureException
import org.springframework.dao.QueryTimeoutException
import org.springframework.dao.TransientDataAccessResourceException
import org.springframework.http.HttpStatus
import org.springframework.http.MediaType
import org.springframework.http.converter.HttpMessageNotReadableException
import org.springframework.transaction.CannotCreateTransactionException
import org.springframework.transaction.TransactionTimedOutException
import org.springframework.web.ErrorResponse
import org.springframework.web.bind.annotation.ExceptionHandler
import org.springframework.web.bind.annotation.RestControllerAdvice
import tools.jackson.databind.ObjectMapper
import java.util.Locale
import java.util.UUID

@Order(-1)
@RestControllerAdvice
class Problems(
    private val mapper: ObjectMapper,
) {
    private val logger = LoggerFactory.getLogger(javaClass)

    @ExceptionHandler(Exception::class)
    fun handle(
        failure: Exception,
        request: HttpServletRequest,
        response: HttpServletResponse,
    ) {
        val problem =
            when (failure) {
                is CommunityFailure -> {
                    Problem(failure.status, failure.code, failure.error)
                }

                is HttpMessageNotReadableException, is TypeMismatchException -> {
                    Problem(400, "VALIDATION_FAILED")
                }

                is ErrorResponse -> {
                    failure.headers.forEach { name, values -> values.forEach { response.addHeader(name, it) } }
                    val status = failure.statusCode.value()
                    Problem(status, requestCodes[status] ?: "REQUEST_REJECTED")
                }

                is CannotCreateTransactionException,
                is TransactionTimedOutException,
                is DataAccessResourceFailureException,
                is TransientDataAccessResourceException,
                is QueryTimeoutException,
                -> {
                    Problem(HttpStatus.SERVICE_UNAVAILABLE.value(), "SERVICE_UNAVAILABLE")
                }

                else -> {
                    Problem(500, "INTERNAL_ERROR")
                }
            }
        write(request, response, problem, failure)
    }

    fun write(
        request: HttpServletRequest,
        response: HttpServletResponse,
        problem: Problem,
        failure: Exception? = null,
    ) {
        val (status, code, error) = problem
        if (code == "DEPENDENCY_UNAVAILABLE") response.setHeader("Retry-After", "1")
        val traceId =
            request
                .getHeader("traceparent")
                ?.takeIf { it.matches(traceparent) }
                ?.substring(3, 35)
                ?.takeUnless { it.all { digit -> digit == '0' } }
                ?: UUID.randomUUID().toString().replace("-", "")
        val slug = code.lowercase(Locale.ROOT).replace('_', '-')
        logger
            .atLevel(if (status >= 500) Level.ERROR else Level.DEBUG)
            .apply { if (status >= 500) setCause(failure) }
            .log("Community response status={} code={} traceId={}", status, code, traceId)
        response.status = status
        response.contentType = MediaType.APPLICATION_PROBLEM_JSON_VALUE
        mapper.writeValue(
            response.outputStream,
            listOfNotNull(
                "type" to "urn:team-jegl:problem:$slug",
                "title" to (HttpStatus.resolve(status)?.reasonPhrase ?: "Request failed"),
                "status" to status,
                "instance" to request.requestURI,
                "code" to code,
                "traceId" to traceId,
                error?.let { "errors" to listOf(it) },
            ).toMap(),
        )
    }

    data class Problem(
        val status: Int,
        val code: String,
        val error: FieldError? = null,
    )

    private companion object {
        val traceparent = Regex("00-[0-9a-f]{32}-[0-9a-f]{16}-[0-9a-f]{2}")
        val requestCodes =
            mapOf(
                400 to "VALIDATION_FAILED",
                404 to "RESOURCE_NOT_FOUND",
                405 to "METHOD_NOT_ALLOWED",
                415 to "UNSUPPORTED_MEDIA_TYPE",
            )
    }
}
