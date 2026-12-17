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

/**
 * Storage contract for session material. J1's Android/iOS/Desktop implementations must use
 * platform-protected storage or fail closed. Web/Wasm remain outside J1 and use volatile memory.
 */
interface SessionSecretStorage {
    suspend fun putString(key: String, value: String)

    /** Returns null only when the item is absent. Read/access/corruption errors must throw. */
    suspend fun getString(key: String): String?

    suspend fun remove(key: String)
}

/** Safe to expose to UI: messages and causes must never contain the stored value. */
class SecureStorageException(
    val operation: String,
) : Exception("Secure session storage failed during $operation.")

expect fun createSessionSecretStorage(): SessionSecretStorage
