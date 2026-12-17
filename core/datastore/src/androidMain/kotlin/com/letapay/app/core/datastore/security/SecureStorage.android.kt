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

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import com.russhwolf.settings.Settings
import java.security.KeyStore
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

actual fun createSessionSecretStorage(): SessionSecretStorage = AndroidSessionSecretStorage()

private class AndroidSessionSecretStorage : SessionSecretStorage {
    private val settings = Settings()
    private val keyStore by lazy {
        KeyStore.getInstance(KEYSTORE_PROVIDER).apply { load(null) }
    }

    override suspend fun putString(key: String, value: String) {
        try {
            settings.putString(storageKey(key), encrypt(value))
        } catch (_: Exception) {
            throw SecureStorageException("write")
        }
    }

    override suspend fun getString(key: String): String? {
        try {
            settings.getStringOrNull(storageKey(key))?.let { return decrypt(it) }

            // One-time migration of the previous AES/GCM Settings format. The old item is
            // removed only after the protected replacement has been written successfully.
            val legacyCiphertext = settings.getStringOrNull(key) ?: return null
            val value = decrypt(legacyCiphertext)
            settings.putString(storageKey(key), encrypt(value))
            settings.remove(key)
            return value
        } catch (_: Exception) {
            throw SecureStorageException("read")
        }
    }

    override suspend fun remove(key: String) {
        try {
            settings.remove(storageKey(key))
            settings.remove(key)
        } catch (_: Exception) {
            throw SecureStorageException("delete")
        }
    }

    private val secretKey: SecretKey
        get() {
            val existing = keyStore.getKey(KEY_ALIAS, null) as? SecretKey
            if (existing != null) return existing
            return createSecretKey()
        }

    private fun createSecretKey(): SecretKey {
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, KEYSTORE_PROVIDER)
        val spec = KeyGenParameterSpec.Builder(
            KEY_ALIAS,
            KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
        ).setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256)
            .setUserAuthenticationRequired(false)
            .build()
        generator.init(spec)
        return generator.generateKey()
    }

    private fun encrypt(plainText: String): String {
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, secretKey)
        val iv = cipher.iv
        check(iv.size == IV_SIZE_BYTES)
        val encrypted = cipher.doFinal(plainText.encodeToByteArray())
        return Base64.getEncoder().encodeToString(iv + encrypted)
    }

    private fun decrypt(payload: String): String {
        val decoded = Base64.getDecoder().decode(payload)
        require(decoded.size >= IV_SIZE_BYTES + TAG_SIZE_BYTES)
        val iv = decoded.copyOfRange(0, IV_SIZE_BYTES)
        val cipherText = decoded.copyOfRange(IV_SIZE_BYTES, decoded.size)
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.DECRYPT_MODE, secretKey, GCMParameterSpec(TAG_LENGTH_BITS, iv))
        return cipher.doFinal(cipherText).decodeToString(throwOnInvalidSequence = true)
    }

    private companion object {
        const val KEYSTORE_PROVIDER = "AndroidKeyStore"
        const val KEY_ALIAS = "letapay_secure_storage_key"
        const val TRANSFORMATION = "AES/GCM/NoPadding"
        const val IV_SIZE_BYTES = 12
        const val TAG_SIZE_BYTES = 16
        const val TAG_LENGTH_BITS = 128
        const val STORAGE_PREFIX = "letapay_session_v1_"

        fun storageKey(key: String): String = STORAGE_PREFIX + key
    }
}
