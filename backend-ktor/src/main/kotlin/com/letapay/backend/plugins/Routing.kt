/*
 * Copyright 2026 Mifos Initiative
 *
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 *
 * See See https://github.com/openMF/kmp-project-template/blob/main/LICENSE
 */
package com.letapay.backend.plugins

import com.letapay.backend.config.AppConfig
import com.letapay.backend.routes.configureAiRoutes
import com.letapay.backend.routes.configureAuthRoutes
import com.letapay.backend.routes.configureCapabilityRoutes
import com.letapay.backend.routes.configureContactRoutes
import com.letapay.backend.routes.configureDeviceTokenRoutes
import com.letapay.backend.routes.configureHealthRoutes
import com.letapay.backend.routes.configurePriceRoutes
import com.letapay.backend.routes.configureSwapRoutes
import com.letapay.backend.routes.configureTransactionRoutes
import com.letapay.backend.routes.configureYieldRoutes
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.Application
import io.ktor.server.application.call
import io.ktor.server.application.install
import io.ktor.server.auth.authenticate
import io.ktor.server.plugins.cachingheaders.CachingHeaders
import io.ktor.server.plugins.cors.routing.CORS
import io.ktor.server.response.respondText
import io.ktor.server.routing.get
import io.ktor.server.routing.routing
import io.ktor.server.sse.SSE
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.koin.ktor.ext.get

fun Application.configureRouting() {
    val appConfig = get<AppConfig>()
    install(SSE)
    install(CachingHeaders)
    install(CORS) {
        allowHost("letapay.app", schemes = listOf("https"))
        if (!appConfig.isProduction) {
            allowHost("localhost:3000", schemes = listOf("http"))
            allowHost("localhost:8080", schemes = listOf("http"))
        }
        allowHeader(HttpHeaders.Authorization)
        allowHeader(HttpHeaders.ContentType)
        allowHeader("Idempotency-Key")
        allowMethod(HttpMethod.Options)
        allowMethod(HttpMethod.Post)
        allowMethod(HttpMethod.Get)
        allowMethod(HttpMethod.Put)
        allowMethod(HttpMethod.Delete)
    }
    routing {
        authenticate("session-auth") {
            get("/metrics") {
                val registry = call.application.attributes[PrometheusRegistryKey]
                call.respondText(registry.scrape(), status = HttpStatusCode.OK)
            }
        }
        get("/openapi") {
            call.respondText(buildOpenApiSpec(), contentType = ContentType.Application.Json, status = HttpStatusCode.OK)
        }
        configureHealthRoutes()
        configureAuthRoutes()
        configureDeviceTokenRoutes()
        configureAiRoutes()
        configurePriceRoutes()
        configureContactRoutes()
        configureCapabilityRoutes()
        configureTransactionRoutes()
        configureSwapRoutes()
        configureYieldRoutes()
    }
}

private fun buildOpenApiSpec(): String = openApiDocument().toString()

private fun openApiDocument(): JsonObject = buildJsonObject {
    put("openapi", "3.0.3")
    put(
        "info",
        buildJsonObject {
            put("title", "Leta Pay Backend API")
            put("version", "1.0.0")
            put(
                "description",
                "Wallet-scoped API. Transaction, swap, and staking execution are disabled " +
                    "until verified pipelines are available.",
            )
        },
    )
    put(
        "components",
        buildJsonObject {
            put(
                "securitySchemes",
                buildJsonObject {
                    put(
                        "SessionBearer",
                        buildJsonObject {
                            put("type", "http")
                            put("scheme", "bearer")
                            put("bearerFormat", "JWT")
                        },
                    )
                },
            )
        },
    )
    put("paths", openApiPaths())
}

private fun openApiPaths(): JsonObject = buildJsonObject {
    putPublicOpenApiPaths()
    putAuthAndAccountOpenApiPaths()
    putAiOpenApiPaths()
    putMarketAndDefiOpenApiPaths()
}

private fun kotlinx.serialization.json.JsonObjectBuilder.putPublicOpenApiPaths() {
    put(
        "/health",
        getOperation("Backend health snapshot", false, "200" to "Healthy", "503" to "Degraded"),
    )
    put(
        "/metrics",
        getOperation("Prometheus metrics", true, "200" to "Prometheus text format", "401" to "Session required"),
    )
    put("/openapi", getOperation("OpenAPI document", false, "200" to "This document"))
    put("/.well-known/jwks.json", getOperation("JWT verification keys", false, "200" to "JSON Web Key Set"))
    put("/capabilities/chains", getOperation("Supported chain capabilities", false, "200" to "Chain capabilities"))
}

private fun kotlinx.serialization.json.JsonObjectBuilder.putAuthAndAccountOpenApiPaths() {
    put(
        "/auth/request-nonce",
        postOperation(
            "Request a wallet-signing nonce",
            false,
            "200" to "Nonce and expiry",
            "400" to "Invalid wallet address",
            "429" to "Rate limit exceeded",
        ),
    )
    put(
        "/auth/verify-signature",
        postOperation(
            "Verify a wallet signature and issue session tokens",
            false,
            "200" to "Session tokens",
            "400" to "Invalid SIWE message or signature",
            "429" to "Rate limit exceeded",
        ),
    )
    put(
        "/auth/refresh-token",
        postOperation(
            "Rotate a refresh token",
            false,
            "200" to "Rotated session tokens",
            "401" to "Invalid, expired, or revoked token",
            "429" to "Rate limit exceeded",
            "503" to "Rate limiter unavailable",
        ),
    )
    put(
        "/auth/firebase-token",
        postOperation("Mint a Firebase token", true, "200" to "Firebase custom token", "401" to "Session required"),
    )
    put(
        "/auth/revoke-session",
        postOperation("Revoke the current session", true, "204" to "Session revoked", "401" to "Session required"),
    )
    put(
        "/device-token",
        pathOperations(
            putOperation = operation(
                true,
                "Register a device token",
                "204" to "Token registered",
                "401" to "Session required",
            ),
            deleteOperation = operation(
                true,
                "Remove a device token",
                "204" to "Token removed",
                "401" to "Session required",
            ),
        ),
    )
    put(
        "/contacts",
        getOperation(
            "List contacts for the authenticated wallet",
            true,
            "200" to "Wallet-owned contacts",
            "401" to "Session required",
        ),
    )
}

private fun kotlinx.serialization.json.JsonObjectBuilder.putAiOpenApiPaths() {
    put(
        "/ai/chat-stream",
        getOperation(
            "Stream a transaction summary",
            true,
            "200" to "Server-sent events",
            "401" to "Session required",
            "429" to "AI usage limit exceeded",
        ),
    )
    put(
        "/api/ai/chat-stream",
        postOperation(
            "Stream an AI plan response",
            true,
            "200" to "Server-sent events",
            "401" to "Session required",
            "429" to "AI usage limit exceeded",
        ),
    )
    put(
        "/ai/parse",
        postOperation(
            "Parse a wallet command",
            true,
            "200" to "Parsed command",
            "401" to "Session required",
            "429" to "AI usage limit exceeded",
        ),
    )
    put(
        "/ai/plan",
        postOperation(
            "Plan a wallet command",
            true,
            "200" to "Command plan",
            "401" to "Session required",
            "429" to "AI usage limit exceeded",
            "503" to "Kill switch active",
        ),
    )
}

private fun kotlinx.serialization.json.JsonObjectBuilder.putMarketAndDefiOpenApiPaths() {
    put("/prices/{chain}/{asset}", getPriceOperation())
    put("/transactions/build", postTransactionBuildOperation())
    put(
        "/transactions/send",
        postOperation("Submit a signed transaction (disabled)", true, "503" to "Execution unavailable"),
    )
    put(
        "/transactions/history",
        getOperation(
            "List wallet-owned transactions",
            true,
            "200" to "Paginated history",
            "401" to "Session required",
        ),
    )
    put("/transactions/status/{txHash}", getTransactionStatusOperation())
    put(
        "/swap/quote",
        postOperation("Request a swap quote (disabled)", true, "503" to "Construction unavailable"),
    )
    put(
        "/swap/execute",
        postOperation("Execute a swap (disabled)", true, "503" to "Execution unavailable"),
    )
    put(
        "/yield/opportunities",
        getOperation(
            "List staking opportunities",
            true,
            "200" to "Supported opportunities",
            "401" to "Session required",
        ),
    )
    put(
        "/yield/stake",
        postOperation("Create a staking position (disabled)", true, "503" to "Execution unavailable"),
    )
    put(
        "/yield/unstake",
        postOperation("Prepare an unstake operation (disabled)", true, "503" to "Execution unavailable"),
    )
    put(
        "/yield/positions",
        getOperation("List staking positions (disabled)", true, "503" to "Position data unavailable"),
    )
}

private fun getOperation(summary: String, authenticated: Boolean, vararg responses: Pair<String, String>): JsonObject =
    buildJsonObject { put("get", operation(authenticated, summary, *responses)) }

private fun postOperation(summary: String, authenticated: Boolean, vararg responses: Pair<String, String>): JsonObject =
    buildJsonObject { put("post", operation(authenticated, summary, *responses)) }

private fun operation(
    authenticated: Boolean,
    summary: String,
    vararg responses: Pair<String, String>,
): JsonObject = buildJsonObject {
    put("summary", summary)
    put("security", if (authenticated) sessionSecurity() else buildJsonArray {})
    put(
        "responses",
        buildJsonObject {
            responses.forEach { (code, description) ->
                put(code, buildJsonObject { put("description", description) })
            }
        },
    )
}

private fun sessionSecurity(): JsonArray = buildJsonArray {
    add(buildJsonObject { put("SessionBearer", buildJsonArray {}) })
}

private fun pathOperations(
    get: JsonObject? = null,
    post: JsonObject? = null,
    putOperation: JsonObject? = null,
    deleteOperation: JsonObject? = null,
): JsonObject = buildJsonObject {
    get?.let { put("get", it) }
    post?.let { put("post", it) }
    putOperation?.let { put("put", it) }
    deleteOperation?.let { put("delete", it) }
}

private fun getPriceOperation(): JsonObject = buildJsonObject {
    put(
        "get",
        withParameters(
            operation(
                false,
                "Get a public spot price",
                "200" to "Spot price quote",
                "429" to "Usage limit exceeded",
                "503" to "Provider unavailable",
            ),
            buildJsonArray {
                add(pathParameter("chain"))
                add(pathParameter("asset"))
            },
        ),
    )
}

private fun postTransactionBuildOperation(): JsonObject = buildJsonObject {
    put(
        "post",
        withParameters(
            operation(
                true,
                "Build an unsigned transaction",
                "200" to "Unsigned transaction",
                "401" to "Session required",
                "409" to "Conflicting request",
                "503" to "Unavailable or kill switch active",
            ),
            buildJsonArray {
                add(headerParameter("Idempotency-Key", "string"))
                add(headerParameter("X-Chain-Id", "integer"))
            },
        ),
    )
}

private fun getTransactionStatusOperation(): JsonObject = buildJsonObject {
    put(
        "get",
        withParameters(
            operation(
                true,
                "Get a wallet-owned transaction status",
                "200" to "Transaction status",
                "400" to "Invalid hash",
                "401" to "Session required",
                "404" to "Transaction not found",
            ),
            buildJsonArray { add(pathParameter("txHash", "^0x[a-fA-F0-9]{64}$")) },
        ),
    )
}

private fun withParameters(operation: JsonObject, parameters: JsonArray): JsonObject = buildJsonObject {
    operation.forEach { (key, value) -> put(key, value) }
    put("parameters", parameters)
}

private fun pathParameter(name: String, pattern: String? = null): JsonObject = buildJsonObject {
    put("name", name)
    put("in", "path")
    put("required", true)
    put(
        "schema",
        buildJsonObject {
            put("type", "string")
            pattern?.let { put("pattern", it) }
        },
    )
}

private fun headerParameter(name: String, type: String): JsonObject = buildJsonObject {
    put("name", name)
    put("in", "header")
    put("required", true)
    put("schema", buildJsonObject { put("type", type) })
}
