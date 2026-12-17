/*
 * Copyright 2026 Mifos Initiative
 *
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 *
 * See See https://github.com/openMF/kmp-project-template/blob/main/LICENSE
 */
package com.letapay.app.core.datastore.security

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.fail

class SessionSecretStorageContractTest {
    @Test
    fun memoryDoubleSupportsWriteUpdateReadAndDelete() = kotlinx.coroutines.test.runTest {
        val storage = MemoryStorage()

        assertNull(storage.getString("session"))
        storage.putString("session", "first")
        assertEquals("first", storage.getString("session"))
        storage.putString("session", "updated")
        assertEquals("updated", storage.getString("session"))
        storage.remove("session")
        assertNull(storage.getString("session"))
    }

    @Test
    fun storageFailuresAreNotRepresentedAsMissingValues() = kotlinx.coroutines.test.runTest {
        val storage = FailingStorage()

        assertStorageFailure { storage.getString("session") }
        assertStorageFailure { storage.putString("session", "secret") }
        assertStorageFailure { storage.remove("session") }
    }

    private class MemoryStorage : SessionSecretStorage {
        private val values = mutableMapOf<String, String>()

        override suspend fun putString(key: String, value: String) {
            values[key] = value
        }

        override suspend fun getString(key: String): String? = values[key]

        override suspend fun remove(key: String) {
            values.remove(key)
        }
    }

    private class FailingStorage : SessionSecretStorage {
        override suspend fun putString(key: String, value: String): Nothing = fail()

        override suspend fun getString(key: String): String? = fail()

        override suspend fun remove(key: String): Nothing = fail()

        private fun fail(): Nothing = throw SecureStorageException("test operation")
    }

    private suspend fun assertStorageFailure(block: suspend () -> Unit) {
        try {
            block()
            fail("Expected secure storage failure")
        } catch (_: SecureStorageException) {
            // Expected: storage failures are distinguishable from an absent record.
        }
    }
}
