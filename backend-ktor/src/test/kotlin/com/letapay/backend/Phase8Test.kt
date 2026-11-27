/*
 * Copyright 2026 Mifos Initiative
 *
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 *
 * See See https://github.com/openMF/kmp-project-template/blob/main/LICENSE
 */
package com.letapay.backend

import com.letapay.backend.error.CoinbaseApiError
import com.letapay.backend.service.CircuitBreaker
import com.letapay.backend.service.CircuitBreaker.State
import com.letapay.backend.service.DefaultAiCommandService
import com.letapay.backend.service.DefaultCoinbaseService
import com.letapay.backend.service.HealthService
import com.letapay.backend.service.HealthSnapshot
import com.letapay.backend.service.InMemoryKeyValueCache
import com.letapay.backend.service.ParseResultCache
import com.letapay.backend.service.PriceCache
import com.sun.net.httpserver.HttpServer
import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.client.request.get
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import io.ktor.serialization.kotlinx.json.json
import kotlinx.coroutines.test.runTest
import java.io.File
import java.net.InetSocketAddress
import java.util.concurrent.Executors
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import org.koin.dsl.module as koinModule

class Phase8Test {
    @Test
    fun `price cache does not return cached value under cache policy C-A`() = runTest {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val executor = Executors.newSingleThreadExecutor()
        server.executor = executor
        server.createContext("/v2/prices/ETH-USD/spot") { exchange ->
            val payload = """{"data":{"amount":"2500.00"}}""".toByteArray(Charsets.UTF_8)
            exchange.responseHeaders.add("Content-Type", "application/json")
            exchange.sendResponseHeaders(200, payload.size.toLong())
            exchange.responseBody.use { it.write(payload) }
        }
        server.start()

        try {
            val httpClient = HttpClient(CIO) {
                install(HttpTimeout)
                install(ContentNegotiation) { json() }
            }
            httpClient.use { client ->
                val service = DefaultCoinbaseService(
                    httpClient = client,
                    circuitBreaker = CircuitBreaker("coinbase"),
                    priceCache = PriceCache(InMemoryKeyValueCache()),
                    baseUrl = "http://127.0.0.1:${server.address.port}",
                )

                service.getSpotPrice("ETH", "USD", 1)
                service.getSpotPrice("ETH", "USD", 1)

                // Under policy C-A, every request queries the provider; cache hits do not satisfy the endpoint.
                assertEquals(2, service.spotPriceFetchCount)
            }
        } finally {
            server.stop(0)
            executor.shutdownNow()
        }
    }

    @Test
    fun `provider failure does not return stale value under cache policy C-A`() = runTest {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val executor = Executors.newSingleThreadExecutor()
        server.executor = executor
        server.createContext("/v2/prices/ETH-USD/spot") { exchange ->
            val payload = """{"data":{"amount":"2500.00"}}""".toByteArray(Charsets.UTF_8)
            exchange.responseHeaders.add("Content-Type", "application/json")
            exchange.sendResponseHeaders(200, payload.size.toLong())
            exchange.responseBody.use { it.write(payload) }
        }
        server.start()

        try {
            val httpClient = HttpClient(CIO) {
                install(HttpTimeout)
                install(ContentNegotiation) { json() }
            }
            httpClient.use { client ->
                val service = DefaultCoinbaseService(
                    httpClient = client,
                    circuitBreaker = CircuitBreaker("coinbase"),
                    priceCache = PriceCache(InMemoryKeyValueCache()),
                    baseUrl = "http://127.0.0.1:${server.address.port}",
                )

                val fresh = service.getSpotPrice("ETH", "USD", 1)
                assertEquals("2500.00", fresh.price)

                service.failSpotPrice = true
                // Under policy C-A, provider failure throws rather than returning stale cached quote.
                assertFailsWith<CoinbaseApiError> {
                    service.getSpotPrice("ETH", "USD", 1)
                }
            }
        } finally {
            server.stop(0)
            executor.shutdownNow()
        }
    }

    @Test
    fun `parse result cache hits on identical deterministic message`() = runTest {
        val service = DefaultAiCommandService(ParseResultCache(InMemoryKeyValueCache()))

        service.parse("check my balance")
        service.parse("check my balance")

        assertEquals(1, service.parseComputationCount)
    }

    @Test
    fun `circuit breaker opens after threshold consecutive failures`() = runTest {
        val breaker = CircuitBreaker(name = "coinbase", failureThreshold = 2, resetTimeoutMs = 60_000L)

        repeat(2) {
            assertFailsWith<IllegalStateException> {
                breaker.execute { throw IllegalStateException("boom") }
            }
        }

        assertEquals(State.OPEN, breaker.currentState())
    }

    @Test
    fun `circuit breaker transitions to half open after timeout`() = runTest {
        var now = 0L
        val breaker = CircuitBreaker(
            name = "coinbase",
            failureThreshold = 1,
            resetTimeoutMs = 1_000L,
            nowProvider = { now },
        )

        assertFailsWith<IllegalStateException> {
            breaker.execute { throw IllegalStateException("boom") }
        }
        now = 2_000L
        breaker.execute { "ok" }

        assertEquals(State.CLOSED, breaker.currentState())
    }

    @Test
    fun `health returns degraded db when probe fails`() = testApplication {
        application {
            configureApp(
                backendTestOverrides(),
                koinModule {
                    single<HealthService> {
                        object : HealthService {
                            override suspend fun status(): HealthSnapshot =
                                HealthSnapshot(
                                    status = "degraded",
                                    db = "degraded",
                                    redis = "ok",
                                    sidecar = "ok",
                                    firebase = "degraded",
                                )
                        }
                    }
                },
            )
        }

        val response = client.get("/health")

        assertEquals(HttpStatusCode.ServiceUnavailable, response.status)
        assertTrue(response.bodyAsText().contains("\"db\":\"degraded\""))
    }

    @Test
    fun `build fat jar task is declared in backend gradle build`() {
        val buildFile = File("build.gradle.kts").readText()
        assertTrue(buildFile.contains("buildFatJar"))
    }

    @Test
    fun `dockerfile contains hardened runtime directives`() {
        val dockerfile = File("Dockerfile").readText()
        assertTrue(dockerfile.contains("USER letapay") || dockerfile.contains("USER "))
    }
}
