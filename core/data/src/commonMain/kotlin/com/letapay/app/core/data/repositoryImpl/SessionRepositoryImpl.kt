/*
 * Copyright 2026 Mifos Initiative
 *
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 *
 * See See https://github.com/openMF/kmp-project-template/blob/main/LICENSE
 */
package com.letapay.app.core.data.repositoryImpl

import com.letapay.app.core.common.DevicePlatform
import com.letapay.app.core.common.currentDevicePlatform
import com.letapay.app.core.data.repository.ConnectWalletRequest
import com.letapay.app.core.data.repository.FirebaseAuthRepository
import com.letapay.app.core.data.repository.SessionRepository
import com.letapay.app.core.data.repository.SessionState
import com.letapay.app.core.datastore.UserPreferencesRepository
import com.letapay.app.core.datastore.security.SecureStorageException
import com.letapay.app.core.datastore.security.SessionSecretStorage
import com.letapay.app.core.model.auth.WalletSession
import com.letapay.app.core.model.blockchain.WalletAddress
import com.letapay.app.core.network.BackendApiException
import com.letapay.app.core.network.auth.AuthApi
import com.letapay.app.core.network.auth.VerifySignatureRequest
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import template.core.base.common.manager.DispatcherManager
import kotlin.time.Clock

class SessionRepositoryImpl(
    private val authApi: AuthApi,
    private val firebaseAuthRepository: FirebaseAuthRepository,
    private val userPreferencesRepository: UserPreferencesRepository,
    private val secureStorage: SessionSecretStorage,
    dispatcherManager: DispatcherManager,
) : SessionRepository {

    private val scope = CoroutineScope(SupervisorJob() + dispatcherManager.main)
    private val mutableSessionState = MutableStateFlow(SessionState())
    private val sessionMutationMutex = Mutex()

    override val sessionState: StateFlow<SessionState> = mutableSessionState.asStateFlow()

    init {
        scope.launch {
            bootstrap()
        }
    }

    override suspend fun bootstrap() {
        sessionMutationMutex.withLock { bootstrapLocked() }
    }

    private suspend fun bootstrapLocked() {
        mutableSessionState.update { it.copy(isLoading = true, errorMessage = null) }
        val storedSession = try {
            loadPersistedSession()
        } catch (_: SecureStorageException) {
            clearLocalAuthenticatedState()
            mutableSessionState.value = SessionState(
                isBootstrapped = true,
                errorMessage = SECURE_STORAGE_UNAVAILABLE_MESSAGE,
            )
            null
        }
        if (storedSession == null) {
            try {
                clearPersistedSession()
                mutableSessionState.update { SessionState(isBootstrapped = true) }
            } catch (_: SecureStorageException) {
                clearLocalAuthenticatedState()
                mutableSessionState.value = SessionState(
                    isBootstrapped = true,
                    errorMessage = SECURE_STORAGE_UNAVAILABLE_MESSAGE,
                )
            }
        } else {
            continueBootstrapLocked(
                storedSession,
                SessionBootstrapContext(
                    authApi = authApi,
                    mutableSessionState = mutableSessionState,
                    persistSession = ::persistSession,
                    clearPersistedSession = ::clearPersistedSession,
                    clearLocalAuthenticatedState = ::clearLocalAuthenticatedState,
                ),
            )
        }
    }

    override suspend fun requestNonce(walletAddress: WalletAddress) {
        sessionMutationMutex.withLock { requestNonceLocked(walletAddress) }
    }

    private suspend fun requestNonceLocked(walletAddress: WalletAddress) {
        mutableSessionState.update {
            it.copy(
                isLoading = true,
                errorMessage = null,
                challenge = null,
            )
        }

        runCatching {
            authApi.requestNonce(walletAddress)
        }.onSuccess { challenge ->
            mutableSessionState.update {
                it.copy(
                    isBootstrapped = true,
                    isLoading = false,
                    challenge = challenge,
                    errorMessage = null,
                )
            }
        }.onFailure { throwable ->
            val shouldClearState = throwable.isFatalSessionError()
            if (shouldClearState) {
                clearPersistedSession()
            }
            mutableSessionState.update {
                (if (shouldClearState) SessionState(isBootstrapped = true) else it).copy(
                    isBootstrapped = true,
                    isLoading = false,
                    errorMessage = throwable.toUserMessage(),
                )
            }
        }
    }

    override suspend fun authenticate(request: ConnectWalletRequest) {
        sessionMutationMutex.withLock { authenticateLocked(request) }
    }

    private suspend fun authenticateLocked(request: ConnectWalletRequest) {
        mutableSessionState.update { it.copy(isLoading = true, errorMessage = null) }

        runCatching {
            authApi.verifySignature(
                VerifySignatureRequest(
                    walletAddress = request.walletAddress,
                    signature = request.signature,
                    nonce = request.nonce,
                    message = request.message,
                ),
            )
        }.onSuccess { session ->
            try {
                persistSession(session)
                mutableSessionState.update {
                    it.copy(
                        isBootstrapped = true,
                        isLoading = false,
                        session = session,
                        challenge = null,
                        errorMessage = null,
                    )
                }
            } catch (_: SecureStorageException) {
                runCatching { clearPersistedSession() }
                clearLocalAuthenticatedState()
                mutableSessionState.value = SessionState(
                    isBootstrapped = true,
                    errorMessage = SECURE_STORAGE_UNAVAILABLE_MESSAGE,
                )
            }
        }.onFailure { throwable ->
            if (throwable.isNonceRecoveryRequired()) {
                clearPersistedSession()
            }
            mutableSessionState.update {
                it.copy(
                    isBootstrapped = true,
                    isLoading = false,
                    errorMessage = throwable.toUserMessage(),
                )
            }
        }
    }

    override suspend fun refreshSession() {
        sessionMutationMutex.withLock { refreshSessionLocked() }
    }

    private suspend fun refreshSessionLocked() {
        SessionRefreshCoordinator(
            authApi = authApi,
            secureStorage = secureStorage,
            mutableSessionState = mutableSessionState,
            sessionState = sessionState,
            persistSession = ::persistSession,
            clearPersistedSession = ::clearPersistedSession,
            clearLocalAuthenticatedState = ::clearLocalAuthenticatedState,
        ).refresh()
    }

    override suspend fun clearError() {
        mutableSessionState.update { it.copy(errorMessage = null) }
    }

    override suspend fun logout() {
        sessionMutationMutex.withLock { logoutLocked() }
    }

    private suspend fun logoutLocked() {
        val sessionToken = sessionState.value.session?.sessionToken

        // Drop authenticated in-memory state before any network request. The mutex ensures
        // an already-running refresh completes before this and cannot publish after logout.
        mutableSessionState.value = SessionState(isBootstrapped = true)

        if (!sessionToken.isNullOrBlank()) {
            runCatching {
                authApi.revokeSession(sessionToken)
            }
        }

        try {
            clearPersistedSession()
        } catch (_: SecureStorageException) {
            clearLocalAuthenticatedState()
            mutableSessionState.value = SessionState(
                isBootstrapped = true,
                errorMessage = SECURE_STORAGE_CLEAR_ERROR_MESSAGE,
            )
        }
    }

    private suspend fun loadPersistedSession(): WalletSession? {
        val sessionToken = secureStorage.getString(SESSION_TOKEN_KEY)
        val walletAddress = secureStorage.getString(WALLET_ADDRESS_KEY)?.let {
            runCatching { WalletAddress(it) }.getOrNull()
        }

        if (sessionToken == null || walletAddress == null) {
            return null
        }

        return WalletSession(
            walletAddress = walletAddress,
            sessionToken = sessionToken,
            refreshToken = secureStorage.getString(REFRESH_TOKEN_KEY),
            firebaseToken = secureStorage.getString(FIREBASE_TOKEN_KEY),
            userId = secureStorage.getString(USER_ID_KEY) ?: walletAddress.value,
            displayName = secureStorage.getString(DISPLAY_NAME_KEY),
            avatarUrl = secureStorage.getString(AVATAR_URL_KEY),
            createdAtEpochMillis = null,
            lastActiveAtEpochMillis = secureStorage.getString(LAST_ACTIVE_AT_KEY)?.toLongOrNull(),
            expiresAtEpochMillis = (
                secureStorage.getString(EXPIRES_AT_KEY) ?: secureStorage.getString(CREATED_AT_KEY)
                )?.toLongOrNull(),
        )
    }

    private suspend fun persistSession(session: WalletSession) {
        // The access token is the commit marker and is written last. A partial write cannot
        // restore an authenticated session after process death.
        secureStorage.remove(SESSION_TOKEN_KEY)
        secureStorage.putString(WALLET_ADDRESS_KEY, session.walletAddress.value)
        secureStorage.putString(USER_ID_KEY, session.userId)

        val refreshToken = session.refreshToken
        if (!refreshToken.isNullOrBlank() && currentDevicePlatform() != DevicePlatform.Web) {
            secureStorage.putString(REFRESH_TOKEN_KEY, refreshToken)
        } else {
            secureStorage.remove(REFRESH_TOKEN_KEY)
        }
        persistOptionalString(secureStorage, FIREBASE_TOKEN_KEY, session.firebaseToken)
        persistOptionalString(secureStorage, DISPLAY_NAME_KEY, session.displayName)
        persistOptionalString(secureStorage, AVATAR_URL_KEY, session.avatarUrl)
        persistOptionalLong(secureStorage, CREATED_AT_KEY, session.createdAtEpochMillis)
        persistOptionalLong(secureStorage, LAST_ACTIVE_AT_KEY, session.lastActiveAtEpochMillis)
        persistOptionalLong(secureStorage, EXPIRES_AT_KEY, session.expiresAtEpochMillis)

        userPreferencesRepository.setActiveUserId(session.userId)
        userPreferencesRepository.setIsAuthenticated(true)

        session.firebaseToken?.let { firebaseToken ->
            firebaseAuthRepository.signIn(
                customToken = firebaseToken,
                walletAddress = session.walletAddress.value,
                sessionId = session.userId,
            )
        }
        secureStorage.putString(SESSION_TOKEN_KEY, session.sessionToken)
    }

    private suspend fun clearPersistedSession() {
        var failedToClear = false
        SESSION_STORAGE_KEYS.forEach { key ->
            try {
                secureStorage.remove(key)
            } catch (_: SecureStorageException) {
                failedToClear = true
            }
        }
        firebaseAuthRepository.signOut()
        userPreferencesRepository.clearUserData()
        if (failedToClear) throw SecureStorageException("delete")
    }

    private suspend fun clearLocalAuthenticatedState() {
        runCatching { firebaseAuthRepository.signOut() }
        runCatching { userPreferencesRepository.clearUserData() }
    }

    private companion object {
        const val SESSION_TOKEN_KEY = "session_token"
        const val WALLET_ADDRESS_KEY = "wallet_address"
        const val USER_ID_KEY = "wallet_user_id"
        const val FIREBASE_TOKEN_KEY = "wallet_firebase_token"
        const val DISPLAY_NAME_KEY = "wallet_display_name"
        const val AVATAR_URL_KEY = "wallet_avatar_url"
        const val CREATED_AT_KEY = "wallet_created_at"
        const val LAST_ACTIVE_AT_KEY = "wallet_last_active_at"
        const val EXPIRES_AT_KEY = "wallet_expires_at"
        val SESSION_STORAGE_KEYS = listOf(
            SESSION_TOKEN_KEY,
            REFRESH_TOKEN_KEY,
            WALLET_ADDRESS_KEY,
            USER_ID_KEY,
            FIREBASE_TOKEN_KEY,
            DISPLAY_NAME_KEY,
            AVATAR_URL_KEY,
            CREATED_AT_KEY,
            LAST_ACTIVE_AT_KEY,
            EXPIRES_AT_KEY,
        )
    }
}

private const val SECURE_STORAGE_UNAVAILABLE_MESSAGE =
    "Secure session storage is unavailable. Reconnect your wallet after resolving the storage issue."
private const val SECURE_STORAGE_CLEAR_ERROR_MESSAGE =
    "The session was disconnected, but secure storage could not be cleared. " +
        "Restart the app only after resolving the storage issue."
private const val REFRESH_TOKEN_KEY = "refresh_token"

private data class SessionBootstrapContext(
    val authApi: AuthApi,
    val mutableSessionState: MutableStateFlow<SessionState>,
    val persistSession: suspend (WalletSession) -> Unit,
    val clearPersistedSession: suspend () -> Unit,
    val clearLocalAuthenticatedState: suspend () -> Unit,
)

private suspend fun continueBootstrapLocked(
    storedSession: WalletSession,
    context: SessionBootstrapContext,
) {
    context.mutableSessionState.update {
        it.copy(session = storedSession, isLoading = true, errorMessage = null)
    }
    val expired = storedSession.refreshToken.isNullOrBlank() &&
        storedSession.expiresAtEpochMillis?.let {
            it <= Clock.System.now().toEpochMilliseconds()
        } == true
    if (expired) {
        context.clearPersistedSession()
        context.mutableSessionState.value = SessionState(isBootstrapped = true)
    } else {
        val refreshedSession = refreshBootstrapSession(
            storedSession,
            context,
        )
        if (refreshedSession != null) {
            persistBootstrapSession(
                refreshedSession,
                context,
            )
        }
    }
}

private suspend fun refreshBootstrapSession(
    storedSession: WalletSession,
    context: SessionBootstrapContext,
): WalletSession? =
    if (storedSession.refreshToken.isNullOrBlank()) {
        storedSession
    } else {
        runCatching {
            context.authApi.refreshSession(
                refreshToken = storedSession.refreshToken,
                walletAddress = storedSession.walletAddress,
            )
        }.getOrElse { throwable ->
            if (throwable.isFatalSessionError()) {
                context.clearPersistedSession()
                context.mutableSessionState.update { SessionState(isBootstrapped = true) }
            } else {
                context.mutableSessionState.update {
                    SessionState(
                        isBootstrapped = true,
                        errorMessage = throwable.toUserMessage(),
                    )
                }
            }
            null
        }
    }

private suspend fun persistBootstrapSession(
    refreshedSession: WalletSession,
    context: SessionBootstrapContext,
) {
    try {
        context.persistSession(refreshedSession)
        context.mutableSessionState.update {
            it.copy(
                isBootstrapped = true,
                isLoading = false,
                session = refreshedSession,
                errorMessage = null,
            )
        }
    } catch (_: SecureStorageException) {
        context.clearLocalAuthenticatedState()
        context.mutableSessionState.value = SessionState(
            isBootstrapped = true,
            errorMessage = SECURE_STORAGE_UNAVAILABLE_MESSAGE,
        )
    }
}

private class SessionRefreshCoordinator(
    private val authApi: AuthApi,
    private val secureStorage: SessionSecretStorage,
    private val mutableSessionState: MutableStateFlow<SessionState>,
    private val sessionState: StateFlow<SessionState>,
    private val persistSession: suspend (WalletSession) -> Unit,
    private val clearPersistedSession: suspend () -> Unit,
    private val clearLocalAuthenticatedState: suspend () -> Unit,
) {
    suspend fun refresh() {
        val refreshToken = readRefreshToken()
        if (refreshToken.isNullOrBlank()) {
            mutableSessionState.update {
                it.copy(errorMessage = "No refresh token is available for this session.")
            }
        } else {
            refreshWithAvailableWallet(refreshToken)
        }
    }

    private suspend fun readRefreshToken(): String? =
        try {
            sessionState.value.session?.refreshToken ?: secureStorage.getString(REFRESH_TOKEN_KEY)
        } catch (_: SecureStorageException) {
            clearLocalAuthenticatedState()
            mutableSessionState.value = SessionState(
                isBootstrapped = true,
                errorMessage = SECURE_STORAGE_UNAVAILABLE_MESSAGE,
            )
            null
        }

    private suspend fun refreshWithAvailableWallet(refreshToken: String) {
        mutableSessionState.update { it.copy(isLoading = true, errorMessage = null) }
        val walletAddress = sessionState.value.session?.walletAddress
        if (walletAddress == null) {
            mutableSessionState.update {
                it.copy(
                    isLoading = false,
                    errorMessage = "No wallet address is available for this session.",
                )
            }
        } else {
            refreshWithWallet(refreshToken, walletAddress)
        }
    }

    private suspend fun refreshWithWallet(refreshToken: String, walletAddress: WalletAddress) {
        runCatching {
            authApi.refreshSession(refreshToken = refreshToken, walletAddress = walletAddress)
        }.onSuccess { session ->
            persistRefreshedSession(session)
        }.onFailure { throwable ->
            handleRefreshFailure(throwable)
        }
    }

    private suspend fun persistRefreshedSession(session: WalletSession) {
        try {
            persistSession(session)
            mutableSessionState.update {
                it.copy(
                    isBootstrapped = true,
                    isLoading = false,
                    session = session,
                    errorMessage = null,
                )
            }
        } catch (_: SecureStorageException) {
            runCatching { clearPersistedSession() }
            clearLocalAuthenticatedState()
            mutableSessionState.value = SessionState(
                isBootstrapped = true,
                errorMessage = SECURE_STORAGE_UNAVAILABLE_MESSAGE,
            )
        }
    }

    private suspend fun handleRefreshFailure(throwable: Throwable) {
        if (throwable.isFatalSessionError()) {
            clearPersistedSession()
            mutableSessionState.update { SessionState(isBootstrapped = true) }
        } else {
            clearLocalAuthenticatedState()
            mutableSessionState.update {
                SessionState(
                    isBootstrapped = true,
                    errorMessage = throwable.toUserMessage(),
                )
            }
        }
    }
}

private suspend fun persistOptionalString(
    secureStorage: SessionSecretStorage,
    key: String,
    value: String?,
) {
    if (value.isNullOrBlank()) {
        secureStorage.remove(key)
    } else {
        secureStorage.putString(key, value)
    }
}

private suspend fun persistOptionalLong(
    secureStorage: SessionSecretStorage,
    key: String,
    value: Long?,
) {
    if (value == null) {
        secureStorage.remove(key)
    } else {
        secureStorage.putString(key, value.toString())
    }
}

private fun Throwable.isFatalSessionError(): Boolean =
    this is BackendApiException && code in setOf("INVALID_REFRESH_TOKEN", "TOKEN_FAMILY_REVOKED")

private fun Throwable.isNonceRecoveryRequired(): Boolean =
    this is BackendApiException && code in setOf("NONCE_EXPIRED", "NONCE_ALREADY_USED")

private fun Throwable.toUserMessage(): String = when (this) {
    is BackendApiException -> when (code) {
        "RATE_LIMIT_EXCEEDED" -> {
            val retryAfterText = retryAfterSeconds?.let { " Please wait $it seconds." }.orEmpty()
            "Too many requests.$retryAfterText"
        }
        "NONCE_EXPIRED",
        "NONCE_ALREADY_USED",
        -> "Your sign-in challenge expired. Please reconnect your wallet."
        "INVALID_REFRESH_TOKEN" -> "Your session expired. Please connect your wallet again."
        "TOKEN_FAMILY_REVOKED" -> "Your session was revoked for security reasons. Please reconnect."
        "KILL_SWITCH_ACTIVE" -> "Transactions are temporarily paused. Try again shortly."
        else -> message
    }
    else -> message ?: "Unable to complete the request."
}
