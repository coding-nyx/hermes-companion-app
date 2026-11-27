package app.hermes.companion

import app.hermes.companion.console.TerminalLogEntry
import app.hermes.companion.data.local.OperatorCredStore
import app.hermes.companion.data.remote.DashboardClient
import app.hermes.companion.data.remote.HostClientPool
import app.hermes.companion.domain.OriginPolicy
import app.hermes.companion.model.SavedGateway
import app.hermes.companion.model.TerminalExecResult
import app.hermes.companion.model.NativeVoiceStatus
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * Host-side tools reached over the dashboard REST surface (A7.4): metrics, cron, git review,
 * terminal, model catalog, Hermes update and the saved-gateway book. Pure request/response;
 * nothing here holds a socket.
 */
class HostToolsController(
    private val clients: HostClientPool,
    private val operatorCreds: OperatorCredStore,
    private val _state: MutableStateFlow<CompanionState>,
    private val scope: CoroutineScope,
    private val onConnect: (String) -> Unit,
) {
    private fun client(origin: String): DashboardClient = clients.forOrigin(origin)

    private fun applyIfOrigin(origin: String, transform: (CompanionState) -> CompanionState) {
        _state.update { if (it.origin != origin) it else transform(it) }
    }

    fun loadConnectionHealth() {
        val origin = _state.value.origin ?: return
        applyIfOrigin(origin) { it.copy(relayHealthLoading = true) }
        scope.launch {
            val health = try { client(origin).companionHealth(origin) }
            catch (t: Throwable) { if (t is CancellationException) { applyIfOrigin(origin) { it.copy(relayHealthLoading = false) }; throw t }; null }
            applyIfOrigin(origin) { it.copy(relayHealth = health, relayHealthLoading = false) }
        }
    }

    fun setConnectionMode(mode: String) {
        val current = _state.value
        val origin = current.origin ?: return
        val expected = current.relayHealth?.mode ?: return
        if (current.connectionModeBusy || current.relayHealth.connectionSettings != true || mode == expected) return
        if (current.isVoiceStreamActive) {
            applyIfOrigin(origin) { it.copy(connectionModeError = "End the current voice conversation before changing this gateway's connection mode.") }
            return
        }
        applyIfOrigin(origin) { it.copy(connectionModeBusy = true, connectionModeError = null) }
        scope.launch {
            try {
                client(origin).setConnectionMode(origin, mode, expected)
                val health = client(origin).companionHealth(origin)
                applyIfOrigin(origin) { it.copy(relayHealth = health, connectionModeBusy = false, botMode = BotModeState()) }
                if (_state.value.origin == origin) {
                    client(origin).closeRpc(); client(origin).closeBotSockets()
                    onConnect(origin)
                }
            } catch (t: Throwable) {
                if (t is CancellationException) throw t
                applyIfOrigin(origin) { it.copy(connectionModeBusy = false, connectionModeError = t.message ?: "Could not change the host's connection mode. Refresh and check its current mode.") }
                loadConnectionHealth()
            }
        }
    }

    fun refreshHostMetrics() {
        val origin = _state.value.origin ?: return
        scope.launch {
            applyIfOrigin(origin) { it.copy(hostLoading = true) }
            val metrics = runCatching { client(origin).getHostMetrics(origin) }.getOrNull()
            applyIfOrigin(origin) { it.copy(hostMetrics = metrics, hostLoading = false) }
        }
    }

    fun loadCronJobs() {
        val origin = _state.value.origin ?: return
        scope.launch {
            applyIfOrigin(origin) { it.copy(cronLoading = true) }
            val result = runCatching { client(origin).getCronJobs(origin) }
            // A failed refresh keeps the last list and says so; it never turns into "No schedules yet".
            applyIfOrigin(origin) { it.withCronResult(result) }
        }
    }

    fun triggerCronJob(jobId: String) {
        val origin = _state.value.origin ?: return
        scope.launch {
            runCatching { client(origin).triggerCronJob(origin, jobId) }
            loadCronJobs()
        }
    }

    fun toggleCronJob(jobId: String, currentEnabled: Boolean) {
        val origin = _state.value.origin ?: return
        scope.launch {
            runCatching { client(origin).toggleCronJob(origin, jobId, pause = currentEnabled) }
            loadCronJobs()
        }
    }

    /**
     * Never removes the row before the host says so. While it runs [CompanionState.cronLoading] is true,
     * which disables the schedule's buttons so a second tap cannot send a second delete.
     */
    fun deleteCronJob(jobId: String) {
        val origin = _state.value.origin ?: return
        scope.launch {
            applyIfOrigin(origin) { it.copy(cronLoading = true, cronDeleteFailure = null) }
            val outcome = try {
                cronDeleteOutcome(client(origin).deleteCronJob(origin, jobId), jobId) { runCatching { client(origin).getCronJobs(origin) }.getOrNull() }
            } catch (t: Throwable) {
                if (t is CancellationException) { applyIfOrigin(origin) { it.copy(cronLoading = false) }; throw t }
                CronDeleteOutcome.FAILED
            }
            applyIfOrigin(origin) { it.withCronDeleteOutcome(jobId, outcome) }
        }
    }

    fun loadModelCatalog() {
        val origin = _state.value.origin ?: return
        scope.launch {
            applyIfOrigin(origin) { it.copy(modelLoading = true) }
            val cat = runCatching { client(origin).getModelCatalog(origin) }.getOrNull()
            applyIfOrigin(origin) {
                val override = it.modelOverride.ifBlank {
                    cat?.currentModel.orEmpty().ifBlank { it.activeProfile?.model.orEmpty() }
                }
                it.copy(
                    modelCatalog = cat,
                    modelLoading = false,
                    modelOverride = override,
                )
            }
        }
    }

    fun loadVoiceStatus() {
        val origin = _state.value.origin ?: return
        val profile = _state.value.activeProfileId ?: return
        scope.launch {
            val status = try { client(origin).voiceLiveStatus(origin, profile) }
            catch (t: Throwable) {
                if (t is CancellationException) throw t
                NativeVoiceStatus(reason = "Voice readiness could not be checked")
            }
            _state.update { if (!it.owns(origin, profile)) it else it.copy(nativeVoiceStatus = status) }
        }
    }

    fun switchModel(model: String, provider: String) {
        val origin = _state.value.origin ?: return
        val profile = _state.value.activeProfileId
        _state.update { it.copy(modelOverride = model) }
        scope.launch {
            val ok = runCatching { client(origin).switchModel(origin, model, provider, profile) }.getOrDefault(false)
            if (ok) {
                loadModelCatalog()
                val status = runCatching { client(origin).probe(origin) }.getOrNull()
                if (status != null) _state.update { it.copy(status = status) }
            }
        }
    }

    fun loadGitStatus() {
        val origin = _state.value.origin ?: return
        scope.launch {
            _state.update { it.copy(gitLoading = true) }
            val result = runCatching { client(origin).getGitStatus(origin) }
            _state.update { it.withGitResult(result) }
        }
    }

    fun loadGitDiff(file: String) {
        val origin = _state.value.origin ?: return
        scope.launch {
            _state.update { it.copy(gitLoading = true, gitSelectedFile = file) }
            val diff = runCatching { client(origin).getGitDiff(origin, file) }.getOrNull()
            _state.update { it.copy(gitDiff = diff, gitLoading = false) }
        }
    }

    fun closeGitDiff() {
        _state.update { it.copy(gitSelectedFile = null, gitDiff = null) }
    }

    fun stageGitFile(file: String, stage: Boolean) {
        val origin = _state.value.origin ?: return
        scope.launch {
            runCatching { client(origin).stageGitFile(origin, file, stage) }
            loadGitStatus()
        }
    }

    fun commitGit(message: String) {
        val origin = _state.value.origin ?: return
        scope.launch {
            _state.update { it.copy(gitLoading = true) }
            runCatching { client(origin).commitGit(origin, message) }
            loadGitStatus()
        }
    }

    fun executeTerminal(command: String) {
        val origin = _state.value.origin ?: return
        if (command.isBlank()) return
        scope.launch {
            val time = java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.getDefault()).format(java.util.Date())
            val runningEntry = TerminalLogEntry(command = command, result = null, isRunning = true, timestamp = time)
            _state.update { it.copy(terminalLogs = it.terminalLogs + runningEntry, terminalExecuting = true) }
            val res = runCatching { client(origin).executeTerminalCommand(origin, command) }.getOrElse {
                TerminalExecResult(ok = false, exitCode = 1, stderr = it.message.orEmpty())
            }
            _state.update { st ->
                val updated = st.terminalLogs.map { if (it.command == command && it.isRunning) it.copy(result = res, isRunning = false) else it }
                st.copy(terminalLogs = updated, terminalExecuting = false)
            }
        }
    }

    fun clearTerminalLogs() {
        _state.update { it.copy(terminalLogs = emptyList()) }
    }

    fun checkUpdates() {
        val origin = _state.value.origin ?: return
        scope.launch {
            _state.update { it.copy(updateLoading = true) }
            val status = runCatching { client(origin).checkHermesUpdate(origin) }.getOrNull()
            _state.update { it.copy(updateStatus = status ?: it.updateStatus, updateLoading = false) }
        }
    }

    fun applyUpdate() {
        val origin = _state.value.origin ?: return
        scope.launch {
            runCatching { client(origin).applyHermesUpdate(origin) }
            checkUpdates()
        }
    }

    fun loadSavedGateways() {
        val currentOrigin = _state.value.origin?.let { OriginPolicy.canonicalize(it) }
        val gateways = operatorCreds.loadGateways().toMutableList()
        if (!currentOrigin.isNullOrBlank()) {
            val key = HostClientPool.key(currentOrigin)
            if (gateways.none { HostClientPool.key(it.origin) == key }) {
                val name = if (gateways.isEmpty()) "Primary Host" else OriginPolicy.host(currentOrigin)
                gateways.add(SavedGateway(id = currentOrigin, name = name, origin = currentOrigin, isActive = true))
                operatorCreds.saveGateways(gateways)
            }
        }
        val withActive = gateways.map {
            it.copy(isActive = currentOrigin != null && HostClientPool.key(it.origin) == HostClientPool.key(currentOrigin))
        }
        _state.update { it.copy(savedGateways = withActive) }
    }

    fun addSavedGateway(name: String, origin: String) {
        val origin = OriginPolicy.canonicalize(origin)
        val current = operatorCreds.loadGateways().toMutableList()
        val existingIdx = current.indexOfFirst { HostClientPool.key(it.origin) == HostClientPool.key(origin) }
        val newGw = SavedGateway(id = origin, name = name.ifBlank { OriginPolicy.host(origin) }, origin = origin, isActive = true)
        if (existingIdx >= 0) {
            current[existingIdx] = newGw
        } else {
            current.add(newGw)
        }
        val updated = current.map { it.copy(isActive = HostClientPool.key(it.origin) == HostClientPool.key(origin)) }
        operatorCreds.saveGateways(updated)
        _state.update { it.copy(savedGateways = updated) }
        onConnect(origin)
    }

    fun selectGateway(gw: SavedGateway) {
        val current = operatorCreds.loadGateways().map { it.copy(isActive = it.id == gw.id) }
        operatorCreds.saveGateways(current)
        _state.update { it.copy(savedGateways = current) }
        onConnect(gw.origin)
    }

    fun removeSavedGateway(origin: String) {
        val key = HostClientPool.key(origin)
        val updated = operatorCreds.loadGateways().filter { HostClientPool.key(it.origin) != key }
        operatorCreds.saveGateways(updated)
        _state.update { it.copy(savedGateways = updated) }
    }
}
