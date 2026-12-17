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

import java.io.File

/**
 * Loads environment variables from .env files based on ENV/ENVIRONMENT.
 * Process environment variables always take precedence over dotenv file entries.
 */
interface EnvironmentProvider {
    fun get(key: String): String?

    fun load() = Unit
}

class DotenvConfig(
    private val baseDir: File = File("."),
    private val envLookup: (String) -> String? = System::getenv,
) : EnvironmentProvider {
    private val dotenvValues: Map<String, String> by lazy(::readDotenv)

    private fun readDotenv(): Map<String, String> {
        val env = (envLookup("ENV") ?: envLookup("ENVIRONMENT") ?: "dev").trim().lowercase()
        val fileName = when (env) {
            "test" -> null
            "staging", "stage" -> ".env.staging"
            "production", "prod" -> ".env"
            else -> ".env.dev"
        }

        val file = fileName?.let { File(baseDir, it) }?.takeIf(File::exists)
        return if (file == null) {
            emptyMap()
        } else {
            buildMap {
                file.bufferedReader().use { reader ->
                    reader.forEachLine { line ->
                        val trimmed = line.trim()
                        if (trimmed.isNotEmpty() && !trimmed.startsWith("#") && trimmed.contains("=")) {
                            val parts = trimmed.split("=", limit = 2)
                            val key = parts[0].trim()
                            val value = parts[1].trim().removeSurrounding("\"").removeSurrounding("'")
                            put(key, value)
                        }
                    }
                }
            }
        }
    }

    override fun load() {
        dotenvValues
    }

    override fun get(key: String): String? = envLookup(key) ?: dotenvValues[key]

    fun getOrDefault(key: String, default: String): String = get(key) ?: default
}

object EnvLoader : EnvironmentProvider {
    private val defaultSource = DotenvConfig()

    override fun load() = defaultSource.load()

    override fun get(key: String): String? = defaultSource.get(key)

    fun getOrDefault(key: String, default: String): String = defaultSource.getOrDefault(key, default)
}

object IsolatedTestEnvironment : EnvironmentProvider {
    override fun get(key: String): String? = when (key) {
        "ENV" -> "test"
        "REDIS_URL" -> ""
        else -> null
    }
}
