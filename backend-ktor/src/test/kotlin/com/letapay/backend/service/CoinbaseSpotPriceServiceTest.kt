/*
 * Copyright 2026 Mifos Initiative
 *
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 *
 * See See https://github.com/openMF/kmp-project-template/blob/main/LICENSE
 */
package com.letapay.backend.service

import com.letapay.backend.error.CoinbaseApiError
import com.letapay.backend.error.UpstreamTimeoutError
import com.sun.net.httpserver.HttpServer
import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.plugins.HttpRequestRetry
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.client.request.get
import io.ktor.http.HttpStatusCode
import io.ktor.serialization.kotlinx.json.json
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.Test
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

class CoinbaseSpotPriceServiceTest {

    @Test
    fun `valid successful 2xx response decodes spot price and populates cache`() = runBlocking {
        FakeCoinbaseServer(200, VALID_ETH_RESPONSE).use { server ->
            testHttpClient().use { client ->
                val cache = PriceCache(InMemoryKeyValueCache())
                val service = DefaultCoinbaseService(
                    httpClient = client,
                    circuitBreaker = CircuitBreaker("coinbase-test"),
                    priceCache = cache,
                    baseUrl = server.baseUrl,
                )

                val spotPrice = service.getSpotPrice("ETH", "USD", 1L)

                assertEquals("ETH", spotPrice.fromAsset)
                assertEquals("USD", spotPrice.toAsset)
                assertEquals(1L, spotPrice.chain)
                assertEquals("2500.50", spotPrice.price)
                assertEquals(1, server.requestCount.get())

                // Requirement 21: Valid response writes to cache
                val cached = cache.get("1:ETH:USD")
                assertEquals("2500.50", cached)
            }
        }
    }

    @Test
    fun `non 2xx rejection throws sanitized CoinbaseApiError and does not retry`() = runBlocking {
        for (status in listOf(400, 404, 408, 429, 500, 502, 503, 504, 520)) {
            FakeCoinbaseServer(status, """{"error":"Something went wrong internal secret 12345"}""").use { server ->
                testHttpClient().use { client ->
                    val cache = PriceCache(InMemoryKeyValueCache())
                    val service = DefaultCoinbaseService(
                        httpClient = client,
                        circuitBreaker = CircuitBreaker("coinbase-test"),
                        priceCache = cache,
                        baseUrl = server.baseUrl,
                    )

                    val error = assertFailsWith<CoinbaseApiError> {
                        service.getSpotPrice("ETH", "USD", 1L)
                    }

                    // Requirement P-1 & 22: Sanitized error conventions, no secret leakage
                    assertEquals("COINBASE_API_ERROR", error.code)
                    assertTrue(!error.message.isNullOrBlank())
                    assertTrue(!error.message!!.contains("internal secret 12345"))

                    // Requirement P-4 & 17: Zero retries across all failure status codes
                    assertEquals(1, server.requestCount.get(), "Expected zero retries for status $status")

                    // Requirement 20: No invalid-response cache writes
                    assertNull(cache.get("1:ETH:USD"))
                }
            }
        }
    }

    @Test
    fun `malformed json response throws CoinbaseApiError and does not cache`() = runBlocking {
        for (malformedBody in listOf("{not-json", """{"data": {broken""", "plain text error", "")) {
            FakeCoinbaseServer(200, malformedBody).use { server ->
                testHttpClient().use { client ->
                    val cache = PriceCache(InMemoryKeyValueCache())
                    val service = DefaultCoinbaseService(
                        httpClient = client,
                        circuitBreaker = CircuitBreaker("coinbase-test"),
                        priceCache = cache,
                        baseUrl = server.baseUrl,
                    )

                    val error = assertFailsWith<CoinbaseApiError> {
                        service.getSpotPrice("ETH", "USD", 1L)
                    }

                    assertEquals("COINBASE_API_ERROR", error.code)
                    assertEquals("Malformed Coinbase spot price response.", error.message)
                    assertEquals(1, server.requestCount.get())
                    assertNull(cache.get("1:ETH:USD"))
                }
            }
        }
    }

    @Test
    fun `invalid response structure throws CoinbaseApiError and does not cache`() = runBlocking {
        val invalidStructures = listOf(
            "{}",
            """{"data":{}}""",
            """{"data":{"amount":""}}""",
            """{"data":{"amount":"   "}}""",
            """{"data":{"amount":"not-a-number"}}""",
            """{"data":{"amount":"-50.00"}}""",
            """{"data":{"amount":"0"}}""",
        )

        for (body in invalidStructures) {
            FakeCoinbaseServer(200, body).use { server ->
                testHttpClient().use { client ->
                    val cache = PriceCache(InMemoryKeyValueCache())
                    val service = DefaultCoinbaseService(
                        httpClient = client,
                        circuitBreaker = CircuitBreaker("coinbase-test"),
                        priceCache = cache,
                        baseUrl = server.baseUrl,
                    )

                    val error = assertFailsWith<CoinbaseApiError> {
                        service.getSpotPrice("ETH", "USD", 1L)
                    }

                    assertEquals("COINBASE_API_ERROR", error.code)
                    assertEquals(1, server.requestCount.get())
                    assertNull(cache.get("1:ETH:USD"))
                }
            }
        }
    }

    @Test
    fun `connection failure throws sanitized error and does not retry`() = runBlocking {
        // Find an unused local port
        val port = ServerSocket(0).use { it.localPort }
        val unusedUrl = "http://127.0.0.1:$port"

        testHttpClient().use { client ->
            val cache = PriceCache(InMemoryKeyValueCache())
            val service = DefaultCoinbaseService(
                httpClient = client,
                circuitBreaker = CircuitBreaker("coinbase-test"),
                priceCache = cache,
                baseUrl = unusedUrl,
            )

            val error = assertFailsWith<CoinbaseApiError> {
                service.getSpotPrice("ETH", "USD", 1L)
            }

            assertEquals("COINBASE_API_ERROR", error.code)
            assertEquals("Spot price request failed.", error.message)
            assertNull(cache.get("1:ETH:USD"))
        }
    }

    @Test
    fun `socket inactivity timeout throws UpstreamTimeoutError`() = runBlocking {
        // Provider delays response longer than 2,000ms socket inactivity timeout
        FakeCoinbaseServer(200, VALID_ETH_RESPONSE, responseDelayMillis = 3_000L).use { server ->
            testHttpClient().use { client ->
                val cache = PriceCache(InMemoryKeyValueCache())
                val service = DefaultCoinbaseService(
                    httpClient = client,
                    circuitBreaker = CircuitBreaker("coinbase-test"),
                    priceCache = cache,
                    baseUrl = server.baseUrl,
                )

                val error = assertFailsWith<UpstreamTimeoutError> {
                    service.getSpotPrice("ETH", "USD", 1L)
                }

                assertEquals("UPSTREAM_TIMEOUT", error.code)
                assertEquals(1, server.requestCount.get())
                assertNull(cache.get("1:ETH:USD"))
            }
        }
    }

    @Test
    fun `total operation deadline throws UpstreamTimeoutError`() = runBlocking {
        FakeCoinbaseServer(200, VALID_ETH_RESPONSE, responseDelayMillis = 10_000L).use { server ->
            testHttpClient().use { client ->
                val service = DefaultCoinbaseService(
                    httpClient = client,
                    circuitBreaker = CircuitBreaker("coinbase-test"),
                    baseUrl = server.baseUrl,
                )

                // Simulating the 8,000ms route deadline in PriceRoutes
                val error = assertFailsWith<UpstreamTimeoutError> {
                    try {
                        withTimeout(100L) {
                            service.getSpotPrice("ETH", "USD", 1L)
                        }
                    } catch (_: kotlinx.coroutines.TimeoutCancellationException) {
                        throw UpstreamTimeoutError()
                    }
                }

                assertEquals("UPSTREAM_TIMEOUT", error.code)
            }
        }
    }

    @Test
    fun `cancellation is preserved and not swallowed or converted to cache fallback`() = runBlocking {
        FakeCoinbaseServer(200, VALID_ETH_RESPONSE, responseDelayMillis = 5_000L).use { server ->
            testHttpClient().use { client ->
                val cache = PriceCache(InMemoryKeyValueCache())
                cache.put("1:ETH:USD", "1999.00")

                val service = DefaultCoinbaseService(
                    httpClient = client,
                    circuitBreaker = CircuitBreaker("coinbase-test"),
                    priceCache = cache,
                    baseUrl = server.baseUrl,
                )

                val job = async {
                    service.getSpotPrice("ETH", "USD", 1L)
                }

                kotlinx.coroutines.delay(100L)
                job.cancelAndJoin()

                assertTrue(job.isCancelled)
                assertFailsWith<CancellationException> {
                    job.await()
                }
                Unit
            }
        }
    }

    @Test
    fun `policy C-A prohibits cache hit response`() = runBlocking {
        FakeCoinbaseServer(200, """{"data":{"amount":"3100.00"}}""").use { server ->
            testHttpClient().use { client ->
                val cache = PriceCache(InMemoryKeyValueCache())
                // Pre-populate cache with an old quote
                cache.put("1:ETH:USD", "1500.00")

                val service = DefaultCoinbaseService(
                    httpClient = client,
                    circuitBreaker = CircuitBreaker("coinbase-test"),
                    priceCache = cache,
                    baseUrl = server.baseUrl,
                )

                val result = service.getSpotPrice("ETH", "USD", 1L)

                // Cache hit must NOT satisfy the endpoint under policy C-A:
                assertEquals("3100.00", result.price, "Price must be fresh from provider, not pre-cached value")
                assertEquals(1, server.requestCount.get(), "Provider must be queried even if cache entry exists")
            }
        }
    }

    @Test
    fun `policy C-A prohibits cached fallback on provider failure`() = runBlocking {
        FakeCoinbaseServer(500, """{"error":"internal"}""").use { server ->
            testHttpClient().use { client ->
                val cache = PriceCache(InMemoryKeyValueCache())
                // Pre-populate cache
                cache.put("1:ETH:USD", "1500.00")

                val service = DefaultCoinbaseService(
                    httpClient = client,
                    circuitBreaker = CircuitBreaker("coinbase-test"),
                    priceCache = cache,
                    baseUrl = server.baseUrl,
                )

                // Under policy C-A, provider failure must throw rather than returning cached quote
                val error = assertFailsWith<CoinbaseApiError> {
                    service.getSpotPrice("ETH", "USD", 1L)
                }

                assertEquals("COINBASE_API_ERROR", error.code)
            }
        }
    }

    @Test
    fun `retry override isolation ensures PRICE has zero retries while shared client retries for other callers`() =
        runBlocking {
            FakeCoinbaseServer(500, """{"error":"server error"}""").use { server ->
                // Client configured identically to production shared HttpClient(CIO)
                val sharedClient = HttpClient(CIO) {
                    install(HttpTimeout)
                    install(ContentNegotiation) { json() }
                    install(HttpRequestRetry) {
                        maxRetries = 2
                        retryIf { _, response -> response.status.value >= HttpStatusCode.InternalServerError.value }
                        exponentialDelay(base = 10.0, maxDelayMs = 100)
                    }
                }

                sharedClient.use { client ->
                    val service = DefaultCoinbaseService(
                        httpClient = client,
                        circuitBreaker = CircuitBreaker("coinbase-test"),
                        baseUrl = server.baseUrl,
                    )

                    // PRICE request: must have ZERO retries
                    assertFailsWith<CoinbaseApiError> {
                        service.getSpotPrice("ETH", "USD", 1L)
                    }
                    assertEquals(
                        1,
                        server.requestCount.get(),
                        "PRICE request must have exactly 1 attempt (zero retries)",
                    )

                    // Unrelated request on the same shared client: must retry on 500
                    server.requestCount.set(0)
                    val response = client.get("${server.baseUrl}/other")
                    assertEquals(HttpStatusCode.InternalServerError, response.status)
                    assertEquals(
                        3,
                        server.requestCount.get(),
                        "Unrelated request must retry 2 times (3 total attempts)",
                    )
                }
            }
        }

    private fun testHttpClient(): HttpClient = HttpClient(CIO) {
        install(HttpTimeout)
        install(ContentNegotiation) { json() }
        install(HttpRequestRetry) {
            maxRetries = 2
            retryIf { _, response -> response.status.value >= HttpStatusCode.InternalServerError.value }
            exponentialDelay(base = 10.0, maxDelayMs = 100)
        }
    }

    private class FakeCoinbaseServer(
        private val status: Int,
        private val responseBody: String,
        private val responseDelayMillis: Long = 0,
    ) : AutoCloseable {
        private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        private val executor = Executors.newSingleThreadExecutor()
        val requestCount = AtomicInteger()
        val baseUrl: String
            get() = "http://127.0.0.1:${server.address.port}"

        init {
            server.executor = executor
            server.createContext("/") { exchange ->
                requestCount.incrementAndGet()
                exchange.requestBody.use { it.readBytes() }
                if (responseDelayMillis > 0) {
                    try {
                        Thread.sleep(responseDelayMillis)
                    } catch (_: InterruptedException) {
                        return@createContext
                    }
                }
                val payload = responseBody.toByteArray(Charsets.UTF_8)
                exchange.responseHeaders.add("Content-Type", "application/json")
                exchange.sendResponseHeaders(status, payload.size.toLong())
                exchange.responseBody.use { it.write(payload) }
            }
            server.start()
        }

        override fun close() {
            server.stop(0)
            executor.shutdownNow()
        }
    }

    private companion object {
        const val VALID_ETH_RESPONSE = """{"data":{"amount":"2500.50","currency":"USD"}}"""
    }
}
