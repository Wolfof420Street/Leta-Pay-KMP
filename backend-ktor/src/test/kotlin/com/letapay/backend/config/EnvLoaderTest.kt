/*
 * Copyright 2026 Mifos Initiative
 *
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 *
 * See See https://github.com/openMF/kmp-project-template/blob/main/LICENSE
 */
package com.letapay.backend.config

import com.letapay.app.core.domain.RateLimiter
import com.letapay.backend.backendTestOverrides
import com.letapay.backend.configureApp
import com.letapay.backend.plugins.configureDependencyInjection
import com.letapay.backend.service.RedisClient
import com.letapay.backend.testApplication
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.config.MapApplicationConfig
import kotlinx.coroutines.runBlocking
import org.koin.core.qualifier.named
import org.koin.dsl.module
import org.koin.ktor.ext.get
import java.io.File
import java.net.URI
import java.nio.file.Files
import java.util.UUID
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

class EnvLoaderTest {

    @Test
    fun `OS environment variables take precedence over dotenv values including empty and whitespace`() {
        val tempDir = Files.createTempDirectory("envloader-precedence").toFile()
        try {
            File(tempDir, ".env.dev").writeText(
                """
                REDIS_URL=redis://dotenv-host:6379
                SESSION_SECRET=dotenv-secret
                ONLY_IN_DOTENV=from-dotenv
                """.trimIndent(),
            )
            val osEnv = mapOf(
                "ENV" to "dev",
                "REDIS_URL" to "",
                "DATABASE_URL" to "   ",
                "SESSION_SECRET" to "os-secret",
            )
            val source = DotenvConfig(baseDir = tempDir, envLookup = osEnv::get)
            source.load()

            assertEquals("", source.get("REDIS_URL"))
            assertEquals("   ", source.get("DATABASE_URL"))
            assertEquals("os-secret", source.get("SESSION_SECRET"))
            assertEquals("from-dotenv", source.get("ONLY_IN_DOTENV"))

            val cfg = AppConfig.from(MapApplicationConfig(), allowMissingJwtKeys = true, envProvider = source)
            assertEquals("redis://localhost:6379", cfg.redisUrl)
            assertNull(cfg.databaseUrl)
            assertEquals("os-secret", cfg.jwtSecret)
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun `ENV=test skips loading dotenv dev and staging files`() {
        val tempDir = Files.createTempDirectory("envloader-test-env").toFile()
        try {
            File(tempDir, ".env.dev").writeText("REDIS_URL=redis://dev-should-not-load:6379\n")
            File(tempDir, ".env.staging").writeText("REDIS_URL=redis://staging-should-not-load:6379\n")

            val source = DotenvConfig(baseDir = tempDir, envLookup = mapOf("ENV" to "test")::get)
            source.load()
            assertNull(source.get("REDIS_URL"))
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun `production and staging precedence regression preserves fail-closed validation`() {
        val tempDir = Files.createTempDirectory("envloader-prod-staging").toFile()
        try {
            File(tempDir, ".env").writeText(
                """
                SESSION_SECRET=prod-dotenv-secret-0123456789abcdef
                REFRESH_TOKEN_PEPPER=prod-dotenv-pepper-012345
                SIDECAR_SECRET=prod-dotenv-sidecar-012345
                APP_DOMAIN=dotenv.letapay.app
                APP_ORIGIN=https://dotenv.letapay.app
                REDIS_URL=redis://dotenv-redis:6379
                DATABASE_URL=jdbc:postgresql://dotenv-db:5432/letapay
                MAX_TRANSACTION_VALUE_ETH=1.5
                """.trimIndent(),
            )
            val osProd = mapOf(
                "ENV" to "production",
                "REDIS_URL" to "redis://os-prod-redis:6379",
            )
            val prodSource = DotenvConfig(baseDir = tempDir, envLookup = osProd::get)
            prodSource.load()
            val prodCfg = AppConfig.from(MapApplicationConfig(), allowMissingJwtKeys = true, envProvider = prodSource)

            assertEquals(RuntimeEnvironment.PRODUCTION, prodCfg.environment)
            assertEquals("redis://os-prod-redis:6379", prodCfg.redisUrl)
            assertEquals("jdbc:postgresql://dotenv-db:5432/letapay", prodCfg.databaseUrl)

            // Production without REDIS_URL fails closed
            val missingRedisSource = DotenvConfig(
                baseDir = Files.createTempDirectory("empty").toFile(),
                envLookup = mapOf(
                    "ENV" to "production",
                    "SESSION_SECRET" to "prod-os-secret-0123456789abcdef01",
                    "REFRESH_TOKEN_PEPPER" to "prod-os-pepper-012345",
                    "SIDECAR_SECRET" to "prod-os-sidecar-012345",
                    "APP_DOMAIN" to "letapay.app",
                    "APP_ORIGIN" to "https://letapay.app",
                    "REDIS_URL" to "   ",
                    "DATABASE_URL" to "jdbc:postgresql://db:5432/letapay",
                    "MAX_TRANSACTION_VALUE_ETH" to "1.0",
                )::get,
            )
            missingRedisSource.load()
            assertFailsWith<IllegalStateException> {
                AppConfig.from(MapApplicationConfig(), allowMissingJwtKeys = true, envProvider = missingRedisSource)
            }
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun `concurrent DotenvConfig instances remain isolated`() {
        val pool = Executors.newFixedThreadPool(4)
        try {
            val futures = (1..8).map { idx ->
                pool.submit(
                    Callable {
                        val env = mapOf("ENV" to "test", "SESSION_SECRET" to "secret-$idx")
                        val src = DotenvConfig(envLookup = env::get)
                        src.load()
                        AppConfig.from(MapApplicationConfig(), allowMissingJwtKeys = true, envProvider = src).jwtSecret
                    },
                )
            }
            futures.forEachIndexed { i, f ->
                assertEquals("secret-${i + 1}", f.get())
            }
        } finally {
            pool.shutdownNow()
        }
    }

    @Test
    fun `test configuration ignores unprovided host settings and defaults to in-memory Redis`() {
        val provider = DotenvConfig(envLookup = mapOf("ENV" to "test", "REDIS_URL" to "")::get)
        val cfg = AppConfig.from(MapApplicationConfig(), allowMissingJwtKeys = true, envProvider = provider)

        assertEquals(RuntimeEnvironment.TEST, cfg.environment)
        assertEquals("", cfg.redisUrl)
        assertNull(cfg.databaseUrl)
        assertEquals("dev-jwt-secret-change-me", cfg.jwtSecret)
        assertNull(provider.get("DATABASE_URL"))
        assertNull(provider.get("SESSION_SECRET"))
    }

    @Test
    fun `ordinary testApplication dependency configuration ignores host environment`() = testApplication {
        application {
            configureDependencyInjection()
            val config = get<AppConfig>()

            assertEquals(RuntimeEnvironment.TEST, config.environment)
            assertEquals("", config.redisUrl)
            assertNull(config.databaseUrl)
            assertEquals("dev-jwt-secret-change-me", config.jwtSecret)
            RedisClient(config.redisUrl).use { client ->
                assertEquals("PONG", runBlocking { client.ping() })
            }
        }
    }

    @Test
    fun `RedisClient with blank URL operates strictly in-memory`() = runBlocking {
        RedisClient("").use { client ->
            assertEquals("PONG", client.ping())
            client.set("k1", "v1", 60)
            assertEquals("v1", client.get("k1"))
            assertEquals(1L, client.incr("cnt"))
            assertEquals(2L, client.incr("cnt"))
            client.del("k1")
            assertNull(client.get("k1"))
        }
    }

    @Test
    fun `explicit disposable Redis integration URL supports real commands`() = runBlocking {
        if (System.getenv("REDIS_TEST_ALLOW_INTEGRATION") != "true") {
            org.junit.jupiter.api.Assumptions.assumeTrue(false, "Set REDIS_TEST_ALLOW_INTEGRATION=true to opt in.")
        }
        val redisUrl = System.getenv("REDIS_TEST_URL")
            ?: error("REDIS_TEST_URL is required when Redis integration is explicitly enabled.")
        val uri = URI.create(redisUrl)
        require(uri.scheme == "redis" && uri.host in setOf("127.0.0.1", "localhost")) {
            "Redis integration URL must target local disposable Redis."
        }

        val suffix = UUID.randomUUID().toString()
        val valueKey = "phase0:integration:value:$suffix"
        val counterKey = "phase0:integration:counter:$suffix"
        RedisClient(redisUrl).use { client ->
            try {
                assertEquals("PONG", client.ping())
                client.set(valueKey, "redis-7", 60)
                assertEquals("redis-7", client.get(valueKey))
                assertTrue(client.pttl(valueKey) in 1..60_000)
                assertEquals(1L, client.incr(counterKey))
                assertEquals(2L, client.incr(counterKey))
            } finally {
                client.del(valueKey)
                client.del(counterKey)
            }
        }
    }

    @Test
    fun `refresh-token still fails closed with 503 when Redis rate limiter fails under isolated testApplication`() =
        testApplication {
            application {
                configureApp(
                    backendTestOverrides(),
                    module {
                        single<RateLimiter>(named("rateLimiter")) {
                            object : RateLimiter {
                                override suspend fun isAllowed(
                                    key: String,
                                    maxRequests: Int,
                                    windowSeconds: Long,
                                ): Boolean = error("Simulated Redis outage")

                                override suspend fun reset(key: String) = Unit
                            }
                        }
                    },
                )
            }

            val response = client.post("/auth/refresh-token") {
                contentType(ContentType.Application.Json)
                setBody("""{"refreshToken":"selector:secret"}""")
            }
            assertEquals(HttpStatusCode.ServiceUnavailable, response.status)
        }
}
