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
import com.letapay.backend.config.RuntimeState
import io.ktor.client.HttpClient
import io.ktor.client.plugins.retry
import io.ktor.client.plugins.timeout
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import javax.sql.DataSource

interface HealthService {
    suspend fun status(): HealthSnapshot
}

data class HealthSnapshot(
    val status: String,
    val db: String,
    val redis: String,
    val sidecar: String,
    val firebase: String,
)

class DefaultHealthService(
    private val dataSource: DataSource,
    private val redisClient: RedisClient,
    private val httpClient: HttpClient,
    private val appConfig: AppConfig,
) : HealthService {
    override suspend fun status(): HealthSnapshot {
        val db = checkDatabase()
        val redis = checkRedis()
        val sidecar = checkSidecar()
        val firebase = when {
            !RuntimeState.isFirebaseConfigured() -> "unconfigured"
            RuntimeState.isFirebaseHealthy() -> "ok"
            else -> "degraded"
        }
        return HealthSnapshot(
            status = if (db == "ok" && redis == "ok" && sidecar == "ok") "ok" else "degraded",
            db = db,
            redis = redis,
            sidecar = sidecar,
            firebase = firebase,
        )
    }

    private suspend fun checkDatabase(): String =
        withContext(Dispatchers.IO) {
            try {
                dataSource.connection.use { connection ->
                    connection.prepareStatement("SELECT 1").use { statement ->
                        statement.execute()
                    }
                }
                "ok"
            } catch (cancellation: CancellationException) {
                throw cancellation
            } catch (_: Exception) {
                "degraded"
            }
        }

    private suspend fun checkRedis(): String =
        try {
            redisClient.ping()
            "ok"
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (_: Exception) {
            "degraded"
        }

    private suspend fun checkSidecar(): String =
        try {
            val response = httpClient.get("${appConfig.agentKitSidecarUrl}/health") {
                timeout {
                    connectTimeoutMillis = 1_500L
                    socketTimeoutMillis = 2_000L
                    requestTimeoutMillis = 2_500L
                }
                retry {
                    noRetry()
                }
                header("X-Internal-Token", appConfig.sidecarSecret)
            }
            if (response.status != HttpStatusCode.OK) {
                "degraded"
            } else {
                val payload = Json.parseToJsonElement(response.bodyAsText()).jsonObject
                if (payload["status"]?.jsonPrimitive?.content == "ok") "ok" else "degraded"
            }
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (_: Exception) {
            "degraded"
        }
}
