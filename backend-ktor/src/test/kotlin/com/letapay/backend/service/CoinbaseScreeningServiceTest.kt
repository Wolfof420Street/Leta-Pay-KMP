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

import com.letapay.backend.error.AddressRejectedError
import com.letapay.backend.error.CoinbaseApiError
import com.sun.net.httpserver.HttpServer
import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.serialization.kotlinx.json.json
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Test
import java.net.InetSocketAddress
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class CoinbaseScreeningServiceTest {
    @Test
    fun `missing credential fails without making a request`() = runBlocking {
        FakeScreeningServer(200, CLEAR_RESPONSE).use { server ->
            screeningHttpClient().use { client ->
                val service = service(client, server.baseUrl, riskKey = "")

                val error = assertFailsWith<CoinbaseApiError> { service.check(TEST_ADDRESS) }

                assertEquals("COINBASE_API_ERROR", error.code)
                assertEquals(0, server.requestCount.get())
            }
        }
    }

    @Test
    fun `blank credential fails without making a request`() = runBlocking {
        FakeScreeningServer(200, CLEAR_RESPONSE).use { server ->
            screeningHttpClient().use { client ->
                val service = service(client, server.baseUrl, riskKey = "  \t")

                val error = assertFailsWith<CoinbaseApiError> { service.check(TEST_ADDRESS) }

                assertEquals("COINBASE_API_ERROR", error.code)
                assertEquals(0, server.requestCount.get())
            }
        }
    }

    @Test
    fun `explicit low risk response preserves clear result`() = runBlocking {
        FakeScreeningServer(200, CLEAR_RESPONSE).use { server ->
            screeningHttpClient().use { client ->
                val service = service(client, server.baseUrl, riskKey = TEST_CREDENTIAL)

                assertTrue(service.check(TEST_ADDRESS))
                assertEquals(1, server.requestCount.get())
            }
        }
    }

    @Test
    fun `flagged response is rejected`() = runBlocking {
        FakeScreeningServer(200, """{"flagged":true,"risk_level":"low"}""").use { server ->
            screeningHttpClient().use { client ->
                val service = service(client, server.baseUrl, riskKey = TEST_CREDENTIAL)

                assertFailsWith<AddressRejectedError> { service.check(TEST_ADDRESS) }
                assertEquals(1, server.requestCount.get())
            }
        }
    }

    @Test
    fun `high risk response is rejected even when flagged is false`() = runBlocking {
        FakeScreeningServer(200, """{"flagged":false,"risk_level":"high"}""").use { server ->
            screeningHttpClient().use { client ->
                val service = service(client, server.baseUrl, riskKey = TEST_CREDENTIAL)

                assertFailsWith<AddressRejectedError> { service.check(TEST_ADDRESS) }
                assertEquals(1, server.requestCount.get())
            }
        }
    }

    @Test
    fun `medium risk response is inconclusive rather than clear`() = runBlocking {
        FakeScreeningServer(200, """{"flagged":false,"risk_level":"medium"}""").use { server ->
            screeningHttpClient().use { client ->
                val service = service(client, server.baseUrl, riskKey = TEST_CREDENTIAL)

                assertFailsWith<CoinbaseApiError> { service.check(TEST_ADDRESS) }
                assertEquals(1, server.requestCount.get())
            }
        }
    }

    @Test
    fun `unknown risk level fails closed`() = runBlocking {
        FakeScreeningServer(200, """{"flagged":false,"risk_level":"unknown"}""").use { server ->
            screeningHttpClient().use { client ->
                val service = service(client, server.baseUrl, riskKey = TEST_CREDENTIAL)

                val error = assertFailsWith<CoinbaseApiError> { service.check(TEST_ADDRESS) }

                assertEquals("COINBASE_API_ERROR", error.code)
                assertEquals(1, server.requestCount.get())
            }
        }
    }

    @Test
    fun `unrecognized risk level fails closed`() = runBlocking {
        FakeScreeningServer(200, """{"flagged":false,"risk_level":"unrecognized"}""").use { server ->
            screeningHttpClient().use { client ->
                val service = service(client, server.baseUrl, riskKey = TEST_CREDENTIAL)

                assertFailsWith<CoinbaseApiError> { service.check(TEST_ADDRESS) }
                assertEquals(1, server.requestCount.get())
            }
        }
    }

    @Test
    fun `malformed response fails closed`() = runBlocking {
        for (payload in listOf("{}", """{"risk_level":"low"}""", """{"flagged":false}""", "{malformed")) {
            FakeScreeningServer(200, payload).use { server ->
                screeningHttpClient().use { client ->
                    val service = service(client, server.baseUrl, riskKey = TEST_CREDENTIAL)

                    assertFailsWith<CoinbaseApiError> { service.check(TEST_ADDRESS) }
                    assertEquals(1, server.requestCount.get())
                }
            }
        }
    }

    @Test
    fun `client error with clear-shaped body fails closed`() = runBlocking {
        FakeScreeningServer(400, CLEAR_RESPONSE).use { server ->
            screeningHttpClient().use { client ->
                val service = service(client, server.baseUrl, riskKey = TEST_CREDENTIAL)

                assertFailsWith<CoinbaseApiError> { service.check(TEST_ADDRESS) }
                assertEquals(1, server.requestCount.get())
            }
        }
    }

    @Test
    fun `server error with clear-shaped body fails closed`() = runBlocking {
        FakeScreeningServer(503, CLEAR_RESPONSE).use { server ->
            screeningHttpClient().use { client ->
                val service = service(client, server.baseUrl, riskKey = TEST_CREDENTIAL)

                assertFailsWith<CoinbaseApiError> { service.check(TEST_ADDRESS) }
                assertEquals(1, server.requestCount.get())
            }
        }
    }

    @Test
    fun `timeout fails closed`() = runBlocking {
        FakeScreeningServer(200, CLEAR_RESPONSE, responseDelayMillis = 1_000).use { server ->
            screeningHttpClient(requestTimeoutMillis = 500).use { client ->
                val service = service(client, server.baseUrl, riskKey = TEST_CREDENTIAL)

                assertFailsWith<CoinbaseApiError> { service.check(TEST_ADDRESS) }
                assertEquals(1, server.requestCount.get())
            }
        }
    }

    private fun service(client: HttpClient, baseUrl: String, riskKey: String) =
        CoinbaseScreeningService(
            httpClient = client,
            circuitBreaker = CircuitBreaker(name = "screening-test"),
            baseUrl = baseUrl,
            riskKey = riskKey,
        )

    private fun screeningHttpClient(requestTimeoutMillis: Long? = null): HttpClient = HttpClient(CIO) {
        install(ContentNegotiation) { json() }
        if (requestTimeoutMillis != null) {
            install(HttpTimeout) {
                this.requestTimeoutMillis = requestTimeoutMillis
            }
        }
    }

    private class FakeScreeningServer(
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
            server.createContext("/api/v1/risk/address") { exchange ->
                requestCount.incrementAndGet()
                exchange.requestBody.use { it.readBytes() }
                if (responseDelayMillis > 0) Thread.sleep(responseDelayMillis)
                val payload = responseBody.toByteArray(Charsets.UTF_8)
                exchange.responseHeaders.add("Content-Type", "application/json")
                exchange.sendResponseHeaders(status, payload.size.toLong())
                exchange.responseBody.use { it.write(payload) }
            }
            server.start()
        }

        override fun close() {
            server.stop(1)
            executor.shutdownNow()
        }
    }

    private companion object {
        const val TEST_ADDRESS = "0x1111111111111111111111111111111111111111"
        const val TEST_CREDENTIAL = "synthetic-screening-credential"
        const val CLEAR_RESPONSE = """{"flagged":false,"risk_level":"low"}"""
    }
}
