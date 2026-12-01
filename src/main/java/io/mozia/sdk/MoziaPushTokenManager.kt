package io.mozia.sdk

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Provider-agnostic coordinator for the lifecycle of a push installation.
 *
 * The native layer (Firebase on Android, APNs on iOS, a web push subscription, ...) owns the
 * device token and the app owns the session; both arrive asynchronously and change over time.
 * This manager keeps the server's record of *this device* in step with them:
 *
 *  - register once a session and a token are both known (login),
 *  - rotate the token in place when the provider refreshes it (same session),
 *  - re-register under the new session on account switch,
 *  - [remove] the installation on logout.
 *
 * It is deliberately agnostic about Firebase: it never initialises a provider, requests a
 * permission, or reads a token itself. The app feeds it tokens and sessions; the manager
 * decides what server calls that implies and coalesces them.
 *
 * Concurrency guarantees:
 *  - A single reconcile loop performs every server call, so calls never overlap. Two
 *    near-simultaneous token refreshes converge to register-then-rotate — never two
 *    registrations.
 *  - Every session change bumps a generation. A server call captures the generation it was
 *    issued under; when it completes under a newer generation its RESULT IS DISCARDED and does
 *    not bind to the newer session (a late callback never attaches to the wrong account).
 *    Discarding a stale local result does NOT cancel the request already sent to the server.
 *  - [remove] awaits the in-flight sync before issuing the DELETE.
 *
 * All work runs on the caller-owned [scope]; nothing uses `GlobalScope`. [close] stops the
 * manager without touching the caller's scope. Raw tokens are never logged or placed in
 * observable state — only the server's masked suffix is exposed.
 */
class MoziaPushTokenManager(
    private val scope: CoroutineScope,
    private val gateway: InstallationGateway,
    /** Optional sink for diagnostic messages. It is NEVER passed a raw device token. */
    private val log: (String) -> Unit = {},
) {

    /**
     * Transport the manager drives. The default [MoziaInstallationGateway] binds it to an
     * [InstallationsApi] built per-session; supply a custom one for tests or other transports.
     * Implementations must not log raw tokens.
     */
    interface InstallationGateway {
        suspend fun register(session: String, deviceToken: String): MoziaInstallation
        suspend fun updateToken(session: String, deviceToken: String): MoziaInstallation
        suspend fun remove(session: String)
    }

    /** Observable state. Carries only the masked suffix, never the raw token. */
    sealed interface State {
        /** No token and/or no session yet: nothing to register. */
        object Inactive : State

        /** A server call is in flight. */
        object Syncing : State

        /** The device is registered under the current session. */
        data class Registered(val installationId: Long, val deviceTokenSuffix: String?) : State

        /** The last server call failed; the next token/session change retries. */
        data class Failed(val error: MoziaError) : State
    }

    private val _state = MutableStateFlow<State>(State.Inactive)
    val state: StateFlow<State> = _state.asStateFlow()

    private val lock = Mutex()

    // --- Desired target (what the app wants) ---
    private var desiredSession: String? = null
    private var desiredToken: String? = null
    private var generation: Long = 0

    // --- Committed fact (what the server is believed to hold for this device) ---
    private var registeredSession: String? = null
    private var registeredToken: String? = null

    private var reconciler: Job? = null
    private var closed = false

    /** The provider delivered a new token (first token, or a refresh). */
    suspend fun onTokenRefresh(deviceToken: String?) {
        lock.withLock {
            if (closed) return
            desiredToken = deviceToken?.takeIf { it.isNotBlank() }
            scheduleLocked()
        }
    }

    /**
     * The app logged in, or switched account. Bumps the generation so any in-flight call's
     * result is discarded, and re-registers under [sessionToken].
     */
    suspend fun onSession(sessionToken: String?) {
        lock.withLock {
            if (closed) return
            val next = sessionToken?.takeIf { it.isNotBlank() }
            if (next != desiredSession) generation++
            desiredSession = next
            scheduleLocked()
        }
    }

    /**
     * Log out: await the in-flight sync, then DELETE the installation if one is registered.
     * Clears the session so nothing re-registers until [onSession] is called again.
     */
    suspend fun remove() {
        val inFlight = lock.withLock {
            // Stop further registrations, but do NOT bump the generation: the in-flight sync
            // must be allowed to COMMIT so we know what the server holds and can delete it.
            desiredSession = null
            reconciler
        }
        inFlight?.join()            // await the in-flight sync before the DELETE

        val session = lock.withLock { registeredSession }
        if (session != null) {
            _state.value = State.Syncing
            try {
                gateway.remove(session)
                log("installation removed")
            } catch (e: MoziaError) {
                lock.withLock { if (!closed) _state.value = State.Failed(e) }
                throw e
            }
            lock.withLock {
                registeredSession = null
                registeredToken = null
                if (!closed) _state.value = State.Inactive
            }
        } else {
            lock.withLock { if (!closed) _state.value = State.Inactive }
        }
    }

    /** Stop the manager. Cancels the reconcile loop; does NOT touch the caller's scope. */
    fun close() {
        closed = true
        reconciler?.cancel()
        reconciler = null
    }

    // --- internals ---

    /** Launch the reconcile loop if it is not already running. Must hold [lock]. */
    private fun scheduleLocked() {
        if (closed) return
        if (reconciler?.isActive == true) return
        reconciler = scope.launch { reconcileLoop() }
    }

    private sealed interface Action {
        val generation: Long
        val session: String
        val token: String

        data class Register(override val generation: Long, override val session: String, override val token: String) : Action
        data class Rotate(override val generation: Long, override val session: String, override val token: String) : Action
    }

    /**
     * Drains the gap between desired and registered state, one server call at a time. Only one
     * loop runs at a time, which is what serialises and coalesces concurrent refreshes.
     */
    private suspend fun reconcileLoop() {
        while (true) {
            val action = lock.withLock {
                val computed = computeActionLocked()
                if (computed == null) {
                    reconciler = null       // cleared under the same lock callers schedule under
                    if (!closed && registeredSession == null) _state.value = State.Inactive
                    return
                }
                _state.value = State.Syncing
                computed
            }

            val result = runCatching {
                when (action) {
                    is Action.Register -> gateway.register(action.session, action.token)
                    is Action.Rotate -> gateway.updateToken(action.session, action.token)
                }
            }
            // Cancellation (scope end or close) is not an installation failure: let it propagate.
            (result.exceptionOrNull() as? kotlinx.coroutines.CancellationException)?.let { throw it }

            lock.withLock {
                if (closed) { reconciler = null; return }
                if (action.generation != generation) {
                    // Stale: the session changed while the call was in flight. Discard the
                    // result (it must not bind to the newer session) and re-evaluate. The
                    // server request itself already went out and is NOT cancelled.
                    log("discarded stale installation sync (generation changed)")
                    return@withLock
                }
                result
                    .onSuccess { installation ->
                        registeredSession = action.session
                        registeredToken = action.token
                        _state.value = State.Registered(installation.id, installation.deviceTokenSuffix)
                    }
                    .onFailure { error ->
                        val moziaError = error as? MoziaError
                            ?: MoziaError(error.message ?: "Installation sync failed", 0, MoziaError.NETWORK_ERROR, cause = error)
                        _state.value = State.Failed(moziaError)
                        // Stop the loop on failure; the next token/session event reschedules
                        // a retry rather than spinning on a persistent error.
                        reconciler = null
                        return
                    }
            }
        }
    }

    /** The next action, or null when registered state already matches desired. Must hold [lock]. */
    private fun computeActionLocked(): Action? {
        val session = desiredSession ?: return null
        val token = desiredToken ?: return null
        return when {
            registeredSession != session -> Action.Register(generation, session, token) // login / account switch
            registeredToken != token -> Action.Rotate(generation, session, token)        // token refresh
            else -> null
        }
    }
}

/**
 * Default [MoziaPushTokenManager.InstallationGateway] backed by [InstallationsApi].
 *
 * It holds the base [config] (public app key, server URL) and the device metadata, and builds
 * a per-session [InstallationsApi] for each call by copying the config with the session token
 * handed in by the manager. No server key is involved, and the raw token passes straight to the
 * API without being logged.
 */
class MoziaInstallationGateway(
    private val config: MoziaConfig,
    private val appId: AppId,
    private val deviceType: String = "android",
    private val pushType: String? = "fcm",
    private val appVersion: String? = null,
    private val locale: String? = null,
) : MoziaPushTokenManager.InstallationGateway {

    private fun apiFor(session: String): InstallationsApi =
        InstallationsApi(config.copy(sessionToken = session))

    override suspend fun register(session: String, deviceToken: String): MoziaInstallation =
        apiFor(session).register(appId, deviceToken, deviceType, pushType, appVersion, locale)

    override suspend fun updateToken(session: String, deviceToken: String): MoziaInstallation =
        apiFor(session).updateToken(appId, deviceToken)

    override suspend fun remove(session: String) {
        apiFor(session).remove(appId)
    }
}
