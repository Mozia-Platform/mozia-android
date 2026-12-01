package io.mozia.sdk

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Behavioural tests for [MoziaPushTokenManager]'s coordination of async token and session.
 *
 * These use a gated fake gateway (never the network) so the manager's coalescing, generation
 * discarding and lifecycle can be driven deterministically. kotlinx-coroutines-test is not a
 * dependency, so timing is resolved with a bounded poll on the observable state.
 */
class MoziaPushTokenManagerTest {

    private class GatedGateway : MoziaPushTokenManager.InstallationGateway {
        val calls = CopyOnWriteArrayList<String>()

        /** When set, every call awaits it before returning (a completed one lets calls pass). */
        @Volatile var hold: CompletableDeferred<Unit>? = null

        /** When true, the next register throws, then resets. */
        @Volatile var failNextRegister = false

        override suspend fun register(session: String, deviceToken: String): MoziaInstallation {
            calls.add("register:$session:$deviceToken")
            hold?.await()
            if (failNextRegister) { failNextRegister = false; throw MoziaError("register failed", 503, null) }
            return MoziaInstallation(id = 1, appId = 1, deviceTokenSuffix = deviceToken.takeLast(4))
        }

        override suspend fun updateToken(session: String, deviceToken: String): MoziaInstallation {
            calls.add("updateToken:$session:$deviceToken")
            hold?.await()
            return MoziaInstallation(id = 2, appId = 1, deviceTokenSuffix = deviceToken.takeLast(4))
        }

        override suspend fun remove(session: String) { calls.add("remove:$session") }
    }

    private suspend fun waitUntil(timeoutMs: Long = 3_000, condition: () -> Boolean) {
        withTimeout(timeoutMs) { while (!condition()) delay(5) }
    }

    @Test
    fun `two near-simultaneous refreshes coalesce to register then rotate, never two registrations`() = runBlocking {
        val gw = GatedGateway().apply { hold = CompletableDeferred() }
        val scope = CoroutineScope(Dispatchers.Default)
        val mgr = MoziaPushTokenManager(scope, gw)

        mgr.onSession("S")
        mgr.onTokenRefresh("tokenONE")
        waitUntil { gw.calls.contains("register:S:tokenONE") }   // register is in flight (gated)
        mgr.onTokenRefresh("tokenTWO")                            // arrives mid-register
        gw.hold!!.complete(Unit)

        waitUntil { gw.calls.size == 2 }
        assertEquals(listOf("register:S:tokenONE", "updateToken:S:tokenTWO"), gw.calls.toList())
        scope.cancel()
    }

    @Test
    fun `a session change mid-sync discards the stale result and re-registers under the new session`() = runBlocking {
        val gw = GatedGateway().apply { hold = CompletableDeferred() }
        val logs = CopyOnWriteArrayList<String>()
        val scope = CoroutineScope(Dispatchers.Default)
        val mgr = MoziaPushTokenManager(scope, gw, log = { logs.add(it) })

        mgr.onSession("A")
        mgr.onTokenRefresh("tok")
        waitUntil { gw.calls.contains("register:A:tok") }
        mgr.onSession("B")              // account switch while register(A) is in flight
        gw.hold!!.complete(Unit)        // register(A) returns, but under a newer generation

        waitUntil { gw.calls.contains("register:B:tok") }
        waitUntil { mgr.state.value is MoziaPushTokenManager.State.Registered }

        assertTrue(gw.calls.contains("register:A:tok"))
        assertTrue(gw.calls.contains("register:B:tok"))
        assertFalse("no rotation: the stale A result must not have bound", gw.calls.any { it.startsWith("updateToken") })
        assertTrue("the stale result was discarded", logs.any { it.contains("discarded stale") })
        scope.cancel()
    }

    @Test
    fun `account switch re-registers under the new session`() = runBlocking {
        val gw = GatedGateway()
        val scope = CoroutineScope(Dispatchers.Default)
        val mgr = MoziaPushTokenManager(scope, gw)

        mgr.onSession("A")
        mgr.onTokenRefresh("tok")
        waitUntil { mgr.state.value is MoziaPushTokenManager.State.Registered }
        assertEquals(listOf("register:A:tok"), gw.calls.toList())

        mgr.onSession("B")
        waitUntil { gw.calls.size == 2 }
        assertEquals(listOf("register:A:tok", "register:B:tok"), gw.calls.toList())
        scope.cancel()
    }

    @Test
    fun `logout removes the installation and returns to Inactive`() = runBlocking {
        val gw = GatedGateway()
        val scope = CoroutineScope(Dispatchers.Default)
        val mgr = MoziaPushTokenManager(scope, gw)

        mgr.onSession("A")
        mgr.onTokenRefresh("tok")
        waitUntil { mgr.state.value is MoziaPushTokenManager.State.Registered }

        mgr.remove()
        assertTrue(gw.calls.contains("remove:A"))
        assertEquals(MoziaPushTokenManager.State.Inactive, mgr.state.value)
        scope.cancel()
    }

    @Test
    fun `remove awaits the in-flight sync before deleting`() = runBlocking {
        val gw = GatedGateway().apply { hold = CompletableDeferred() }
        val scope = CoroutineScope(Dispatchers.Default)
        val mgr = MoziaPushTokenManager(scope, gw)

        mgr.onSession("A")
        mgr.onTokenRefresh("tok")
        waitUntil { gw.calls.contains("register:A:tok") }

        val removal = scope.launch { mgr.remove() }
        delay(60)
        assertFalse("DELETE must not precede the in-flight register", gw.calls.contains("remove:A"))

        gw.hold!!.complete(Unit)
        removal.join()
        assertTrue(gw.calls.indexOf("remove:A") > gw.calls.indexOf("register:A:tok"))
        assertEquals(MoziaPushTokenManager.State.Inactive, mgr.state.value)
        scope.cancel()
    }

    @Test
    fun `a failed sync surfaces an error and the next event retries`() = runBlocking {
        val gw = GatedGateway().apply { failNextRegister = true }
        val scope = CoroutineScope(Dispatchers.Default)
        val mgr = MoziaPushTokenManager(scope, gw)

        mgr.onSession("A")
        mgr.onTokenRefresh("tok1")
        waitUntil { mgr.state.value is MoziaPushTokenManager.State.Failed }

        mgr.onTokenRefresh("tok2")      // a later event reschedules the sync
        waitUntil { mgr.state.value is MoziaPushTokenManager.State.Registered }
        val registered = mgr.state.value as MoziaPushTokenManager.State.Registered
        assertEquals("tok2".takeLast(4), registered.deviceTokenSuffix)
        scope.cancel()
    }

    @Test
    fun `close stops the manager without cancelling the caller scope`() = runBlocking {
        val gw = GatedGateway().apply { hold = CompletableDeferred() }
        val scope = CoroutineScope(Dispatchers.Default)
        val mgr = MoziaPushTokenManager(scope, gw)

        mgr.onSession("A")
        mgr.onTokenRefresh("tok")
        waitUntil { gw.calls.contains("register:A:tok") }
        mgr.close()
        gw.hold!!.complete(Unit)

        // After close the manager issues no further calls even as more events arrive.
        mgr.onTokenRefresh("tok-later")
        delay(60)
        assertFalse(gw.calls.any { it.contains("tok-later") })
        // The caller's scope is untouched: a new child still runs.
        var ran = false
        scope.launch { ran = true }.join()
        assertTrue(ran)
        scope.cancel()
    }

    @Test
    fun `observable state and logs never carry a raw token`() = runBlocking {
        val gw = GatedGateway()
        val logs = CopyOnWriteArrayList<String>()
        val scope = CoroutineScope(Dispatchers.Default)
        val raw = "raw-secret-fcm-token-abcd"
        val mgr = MoziaPushTokenManager(scope, gw, log = { logs.add(it) })

        mgr.onSession("A")
        mgr.onTokenRefresh(raw)
        waitUntil { mgr.state.value is MoziaPushTokenManager.State.Registered }

        val state = mgr.state.value as MoziaPushTokenManager.State.Registered
        assertEquals("abcd", state.deviceTokenSuffix)
        assertFalse(state.toString().contains(raw))
        assertFalse(logs.any { it.contains(raw) })
        scope.cancel()
    }
}
