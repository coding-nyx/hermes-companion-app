package app.hermes.companion.calls

import android.content.Context
import app.hermes.companion.data.remote.CallsApi
import app.hermes.companion.domain.CallPushPolicy
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import org.unifiedpush.android.connector.UnifiedPush

enum class CallPushState { OFF, NEEDS_APP, CONNECTING, READY, REFUSED }

/**
 * How a closed Companion hears about a call. The host posts an invitation id to an endpoint; the phone fetches the invitation
 * over authenticated HTTP before anything rings, so a forged or stale push can never ring. No Google service is involved.
 */
interface CallPush {
    val state: StateFlow<CallPushState>
    fun statusText(): String
    /** The user's own ntfy server. Empty (the default) turns call push off. */
    fun setServer(url: String)
    /** Re-register at app start or after a change. Cheap when push is off. */
    fun refresh()
    /** Tell one host where to reach this phone. Called when its lane opens. */
    suspend fun registerWith(origin: String)
}

/** The few platform calls call push needs, so the logic runs on a plain JVM. */
interface PushPort {
    /** Picks the saved or only distributor (a UnifiedPush app such as ntfy). False when there is none to use. */
    fun useDistributor(onResult: (Boolean) -> Unit)
    fun register(instance: String)
    fun unregister(instance: String)
}

class AndroidPushPort(private val context: Context) : PushPort {
    override fun useDistributor(onResult: (Boolean) -> Unit) = UnifiedPush.tryUseCurrentOrDefaultDistributor(context, onResult)
    override fun register(instance: String) = UnifiedPush.register(context, instance)
    override fun unregister(instance: String) = UnifiedPush.unregister(context, instance)
}

class UnifiedPushCalls(
    private val store: CallsStore,
    private val port: PushPort,
    private val scope: CoroutineScope,
    private val api: (origin: String) -> CallsApi?,
    private val origins: () -> List<String>,
    /** Hands an invitation id received by push to the call engine, for each paired host. */
    private val onInvitation: suspend (origin: String, id: String) -> Unit,
) : CallPush {
    private val _state = MutableStateFlow(if (CallPushPolicy.serverOrigin(store.pushServer) == null) CallPushState.OFF else CallPushState.CONNECTING)
    override val state: StateFlow<CallPushState> = _state

    override fun statusText(): String = when (_state.value) {
        CallPushState.OFF -> if (store.pushServer.isBlank()) "Optional. Use your own ntfy server to get calls while Hermes Deck is closed."
            else "That server address isn't usable. Use https, or http on your own network."
        CallPushState.NEEDS_APP -> "Install a push app such as ntfy and choose it as your push service."
        CallPushState.CONNECTING -> "Connecting to your push app…"
        CallPushState.READY -> "Ready. Calls can reach this phone while Hermes Deck is closed."
        CallPushState.REFUSED -> "Your push app gave an address that isn't on your server, so it was not used."
    }

    override fun setServer(url: String) {
        val before = store.pushServer
        store.pushServer = url
        if (CallPushPolicy.serverOrigin(store.pushServer) == null) turnOff() else if (store.pushServer != before) { store.pushEndpoint = ""; refresh() }
        else refresh()
    }

    private fun turnOff() {
        val had = store.pushEndpoint.isNotBlank()
        store.pushEndpoint = ""
        _state.value = CallPushState.OFF
        runCatching { port.unregister(INSTANCE) }
        if (had) scope.launch { origins().forEach { origin -> runCatching { api(origin)?.registerPush(origin, null) } } }
    }

    override fun refresh() {
        if (CallPushPolicy.serverOrigin(store.pushServer) == null) { if (_state.value != CallPushState.OFF) turnOff(); return }
        _state.value = CallPushState.CONNECTING
        port.useDistributor { available ->
            if (available) runCatching { port.register(INSTANCE) }.onFailure { _state.value = CallPushState.NEEDS_APP }
            else _state.value = CallPushState.NEEDS_APP
        }
    }

    /** The distributor gave this app an address. Only one on the user's own server is ever used or sent to a host. */
    fun onEndpoint(url: String) {
        if (!CallPushPolicy.endpointAllowed(url, store.pushServer)) {
            store.pushEndpoint = ""
            _state.value = CallPushState.REFUSED
            runCatching { port.unregister(INSTANCE) }
            return
        }
        store.pushEndpoint = url
        _state.value = CallPushState.READY
        scope.launch { origins().forEach { registerWith(it) } }
    }

    /** The push app dropped us (uninstalled, signed out): hosts must not keep posting to a dead address. */
    fun onUnregistered() {
        val had = store.pushEndpoint.isNotBlank()
        store.pushEndpoint = ""
        _state.value = if (CallPushPolicy.serverOrigin(store.pushServer) == null) CallPushState.OFF else CallPushState.NEEDS_APP
        if (had) scope.launch { origins().forEach { origin -> runCatching { api(origin)?.registerPush(origin, null) } } }
    }

    fun onFailure() { _state.value = CallPushState.NEEDS_APP }

    /** A message arrived. Only a well-formed invitation id is used; every paired host is asked whether it knows it. */
    fun onMessage(content: ByteArray) {
        val id = CallPushPolicy.parseMessage(content) ?: return
        scope.launch { origins().forEach { origin -> runCatching { onInvitation(origin, id) } } }
    }

    override suspend fun registerWith(origin: String) {
        val endpoint = store.pushEndpoint
        if (endpoint.isBlank() || _state.value != CallPushState.READY) return
        runCatching { api(origin)?.registerPush(origin, endpoint) }
    }

    private companion object { const val INSTANCE = "calls" }
}
