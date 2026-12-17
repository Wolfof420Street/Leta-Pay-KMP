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

import com.letapay.backend.config.AppConfig
import com.letapay.backend.config.RuntimeEnvironment
import com.sun.net.httpserver.HttpServer
import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.plugins.HttpRequestRetry
import io.ktor.client.plugins.HttpTimeout
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.h2.jdbcx.JdbcDataSource
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class HealthServiceTest {
    @Test
    fun `health is ok when db, redis, and sidecar are healthy even with construction capability disabled`() =
        runBlocking {
            FakeSidecarHealthServer(
                status = 200,
                body = """
                {"status":"ok","checks":{"internalAuth":true,"maxTransactionValueEth":true,"process":true},
                "capabilities":{"transactionConstructionAvailable":false}}
                """.trimIndent().replace("\n", ""),
            ).use { server ->
                testHttpClient().use { client ->
                    val service = DefaultHealthService(
                        dataSource = h2DataSource(),
                        redisClient = RedisClient(""),
                        httpClient = client,
                        appConfig = testConfig(server.baseUrl),
                    )

                    val snapshot = service.status()

                    assertEquals("ok", snapshot.status)
                    assertEquals("ok", snapshot.db)
                    assertEquals("ok", snapshot.redis)
                    assertEquals("ok", snapshot.sidecar)
                    assertEquals(1, server.requestCount.get())
                }
            }
        }

    @Test
    fun `health is degraded and does not retry when sidecar reports 503 degraded`() = runBlocking {
        FakeSidecarHealthServer(
            status = 503,
            body = """
                {"status":"degraded","checks":{"internalAuth":true,"maxTransactionValueEth":false,"process":true},
                "capabilities":{"transactionConstructionAvailable":false}}
            """.trimIndent().replace("\n", ""),
        ).use { server ->
            testHttpClient().use { client ->
                val service = DefaultHealthService(
                    dataSource = h2DataSource(),
                    redisClient = RedisClient(""),
                    httpClient = client,
                    appConfig = testConfig(server.baseUrl),
                )

                val snapshot = service.status()

                assertEquals("degraded", snapshot.status)
                assertEquals("ok", snapshot.db)
                assertEquals("ok", snapshot.redis)
                assertEquals("degraded", snapshot.sidecar)
                assertEquals(1, server.requestCount.get())
            }
        }
    }

    @Test
    fun `health is degraded when sidecar is unreachable`() = runBlocking {
        val unusedPort = ServerSocket(0).use { it.localPort }
        testHttpClient().use { client ->
            val service = DefaultHealthService(
                dataSource = h2DataSource(),
                redisClient = RedisClient(""),
                httpClient = client,
                appConfig = testConfig("http://127.0.0.1:$unusedPort"),
            )

            val snapshot = service.status()

            assertEquals("degraded", snapshot.status)
            assertEquals("degraded", snapshot.sidecar)
        }
    }

    @Test
    fun `cancellation during sidecar health check propagates instead of returning degraded`(): Unit = runBlocking {
        FakeSidecarHealthServer(
            status = 200,
            body = """{"status":"ok"}""",
            responseDelayMillis = 5_000L,
        ).use { server ->
            testHttpClient().use { client ->
                val service = DefaultHealthService(
                    dataSource = h2DataSource(),
                    redisClient = RedisClient(""),
                    httpClient = client,
                    appConfig = testConfig(server.baseUrl),
                )

                val job = async { service.status() }
                delay(100L)
                job.cancelAndJoin()

                assertTrue(job.isCancelled)
                assertFailsWith<CancellationException> {
                    job.await()
                }
                Unit
            }
        }
    }

    private fun h2DataSource(): JdbcDataSource =
        JdbcDataSource().apply {
            setURL("jdbc:h2:mem:health-test-${System.nanoTime()};DB_CLOSE_DELAY=-1")
            user = "sa"
            password = ""
        }

    private fun testHttpClient(): HttpClient =
        HttpClient(CIO) {
            install(HttpTimeout)
            install(HttpRequestRetry) {
                maxRetries = 2
                retryIf { _, response -> response.status.value >= HttpStatusCode.InternalServerError.value }
            }
        }

    private fun testConfig(sidecarUrl: String): AppConfig =
        AppConfig(
            environment = RuntimeEnvironment.DEVELOPMENT,
            jwtIssuer = "leta-pay-backend",
            jwtAudience = "leta-pay-clients",
            jwtSecret = "dev-jwt-secret-change-me-0123456789",
            refreshTokenPepper = "dev-refresh-pepper-change-me",
            parseModel = "gpt-4o-mini",
            planModel = "gpt-4o",
            chatModel = "gpt-4o-mini",
            agentKitSidecarUrl = sidecarUrl,
            hasExplicitAgentKitSidecarUrl = true,
            sidecarSecret = "test-sidecar-secret",
            jwtPrivateKey = null,
            jwtPublicKey = null,
            appDomain = "letapay.app",
            appOrigin = "https://letapay.app",
            redisUrl = "",
            databaseUrl = null,
            dbMinPoolSize = 1,
            dbMaxPoolSize = 2,
            dbConnectionTimeoutMs = 5_000L,
            maxTransactionValueEth = null,
        )

    private class FakeSidecarHealthServer(
        private val status: Int,
        private val body: String,
        private val responseDelayMillis: Long = 0L,
    ) : AutoCloseable {
        private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        private val executor = Executors.newSingleThreadExecutor()
        val requestCount = AtomicInteger()
        val baseUrl: String
            get() = "http://127.0.0.1:${server.address.port}"

        init {
            server.executor = executor
            server.createContext("/health") { exchange ->
                requestCount.incrementAndGet()
                if (responseDelayMillis > 0L) {
                    try {
                        Thread.sleep(responseDelayMillis)
                    } catch (_: InterruptedException) {
                        return@createContext
                    }
                }
                val payload = body.toByteArray(Charsets.UTF_8)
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
}
