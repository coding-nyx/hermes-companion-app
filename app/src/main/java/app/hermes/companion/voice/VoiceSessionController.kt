package app.hermes.companion.voice

import app.hermes.companion.*
import app.hermes.companion.data.remote.NativeLiveProtocol
import app.hermes.companion.data.remote.DashboardException
import app.hermes.companion.data.local.VoiceCallRecord
import app.hermes.companion.domain.VoiceTextFilter
import app.hermes.companion.model.*
import app.hermes.companion.voice.route.RouteRules
import app.hermes.companion.voice.route.RouteState
import app.hermes.companion.voice.stt.SpeechSupport
import app.hermes.companion.voice.stt.TranscriberProvider
import app.hermes.companion.voice.stt.speechProblem
import app.hermes.companion.voice.stt.UtteranceTranscriber
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.*
import kotlinx.serialization.json.*
import java.util.UUID

/** Application-owned call. The foreground service holds its lifetime; screens only observe. */
class VoiceSessionController(
    private val app: CompanionApp,
    private val state: MutableStateFlow<CompanionState>,
    private val chat: VoiceConversation,
    private val audioFactory: () -> VoiceAudioSessionControl = { VoiceAudioSession(app) },
    private val captureFactory: (Int) -> CallSpeechCapture = { ContinuousSpeechCapture(it) },
    private val speechOutputFactory: ((CoroutineScope, StreamingSpeechTransport, SpeechCallbacks, Boolean) -> SpeechOutput)? = null,
    /** How this call turns the caller's speech into text. Resolved when a call starts, never per turn. */
    private val transcribers: TranscriberProvider = TranscriberProvider { source, host -> app.speechModels.open(source, host) },
    /** How long a transcript that reads as unfinished waits for its continuation. */
    private val holdMs: Long = 1_500L,
    /** Waits out a hold; tests swap in a clock that is not the test dispatcher's virtual one. */
    private val holdDelay: suspend (Long) -> Unit = { delay(it) },
    /** Played once when Hermes has stayed silent for [cueAfterMs] after a request. Null turns the cue off. */
    private val thinkingCue: ThinkingCue? = AndroidThinkingCue(),
    private val cueAfterMs: Long = 1_200L,
) {
    private val scope = app.appScope
    private data class Request(val text: String, val turn: String, val context: String, val inputEpoch: Long)
    private class Utterance(val inputEpoch: Long, val wav: ByteArray, val overAudio: Boolean, val echoRisk: Boolean, val endpointMs: Int = 0)
    /** A transcript that reads as unfinished, waiting briefly for what comes next. */
    private var held: String? = null
    private var holdJob: Job? = null
    private var cueJob: Job? = null
    /** The phone's own voice for this call, created the first time a reply needs it and reused for the rest of the call. */
    private var sharedPhoneVoice: SharedSpeechOutput? = null
    /** Utterances waiting for, or in, transcription: a held fragment keeps waiting while the caller is mid-thought. */
    private var queuedUtterances = 0
    private var transcribing = false
    private var requests: Channel<Request>? = null
    private var generation = 0L
    private var callJob: Job? = null
    private var releaseJob: Job? = null
    private var capture: CallSpeechCapture? = null
    private var output: SpeechOutput? = null
    private var system: VoiceStreamEngine? = null
    private var transcriber: UtteranceTranscriber? = null
    private var peer: NativeWebRtcPeer? = null
    private var audio: VoiceAudioSessionControl? = null
    private var inputGeneration = 0L
    private var speechLease: Triple<String, String, String>? = null
    private var waiting = false
    private var suppressed = false
    private var awaitingSteerFinal = false
    private var delegation: String? = null
    private var ownerEpoch = 0L
    private var callScope: CoroutineScope? = null
    private var snapshot: CompanionState? = null
    private var callSettings: HostVoiceSettings? = null
    private val liveText = StreamingSpeechText()
    private val timings = VoiceTimings()
    /** Hermes speech is reaching the speaker right now. */
    private var audible = false
    private var utteranceOverAudio = false
    /** Whether Hermes could reach the microphone when this utterance began; the route may change before it is transcribed. */
    private var utteranceEchoRisk = true
    private var feedFinished = false
    private var hearing = false
    /** Hermes' voice can reach the microphone (loudspeaker or earpiece); false on a headset, where the echo guards stand down. */
    @Volatile private var echoRisk = true
    /** Increments per accepted request so a late watchdog can never finish a newer turn. */
    private var turnSerial = 0L
    private var segmentId: String? = null
    /** Recently spoken reply text; a transcript that repeats it while audible is echo, not the caller. */
    private val recentSpeech = StringBuilder()
    private val level = VoiceInputLevel.level
    var callId: String = ""; private set
    val isActive: Boolean get() = callJob != null
    val isMicrophoneMuted: Boolean get() = state.value.voiceMicrophoneMuted
    val conversationEpoch: Long get() = ownerEpoch
    private fun update(change: (CompanionState) -> CompanionState) = state.update(change)

    init {
        chat.onAssistantDelta = ::onAssistantDelta
        chat.onTurnCompleted = {
            if (isActive && ownerEpoch == chat.conversationEpoch) {
                onAssistantFinal(turnText(state.value.messages)); onAssistantTurnCompleted()
            }
        }
        chat.onTurnInterrupted = ::onAssistantTurnInterrupted
        // One failed turn is not a failed call: say so and keep listening.
        chat.onTurnFailed = { if (isActive) turnFailed("Hermes couldn't finish that reply. Check the chat for details.") }
    }

    fun start() {
        if (isActive) return
        val epoch = ++generation
        callId = UUID.randomUUID().toString()
        timings.start()
        if (state.value.openSession == null) chat.newThread()
        ownerEpoch = chat.conversationEpoch
        update { it.copy(voiceCallPhase = NativeCallPhase.CONNECTING, voiceStreamState = VoiceStreamState.LISTENING,
            voiceMicrophoneReady = false, voiceMicrophoneMuted = false, voiceTranscript = emptyList(), voicePauseReason = "",
            voiceHearing = false, voiceTurnNotice = "", error = null) }
        val job = scope.launch(start = CoroutineStart.LAZY) {
            try {
                coroutineScope {
                    releaseJob?.join()
                    callScope = this
                    val inputs = Channel<Request>(8)
                    requests = inputs
                    launch {
                        for (request in inputs) {
                            try { accept(request, epoch) }
                            catch (e: CancellationException) { if (e is TimeoutCancellationException) turnFailed(SEND_STALLED) else throw e }
                            catch (e: Exception) { turnFailed("That request couldn't be sent. Check the chat and try again.") }
                        }
                    }
                    val before = state.value
                    require(!before.inRoom && before.origin != null && before.activeProfileId != null) { "Select a connected individual conversation" }
                    val session = chat.ensureVoiceSession()
                    ensureActive()
                    check(ownerEpoch == chat.conversationEpoch && generation == epoch)
                    val selected = state.value
                    snapshot = selected
                    launch {
                        var busy = false
                        state.collect { current ->
                            if (chat.conversationEpoch != ownerEpoch || current.origin != selected.origin ||
                                current.activeProfileId != selected.activeProfileId || current.openSessionId != session.id) {
                                fail("Voice conversation changed. Start voice again in the selected conversation.")
                            }
                            // A turn paused on an approval is still in progress, however long the caller takes.
                            val nowBusy = current.streaming || current.submitting || current.approval != null
                            if (busy && !nowBusy) watchTurnEnd(epoch)
                            busy = nowBusy
                        }
                    }
                    update { it.copy(voiceSessionTitle = session.title.takeUnless { it.isBlank() || it == "new thread" } ?: "Voice conversation") }
                    val origin = requireNotNull(selected.origin)
                    val profile = requireNotNull(selected.activeProfileId)
                    val api = app.clientFor(origin)
                    val settings = if (selected.speechBackend == SpeechBackend.SYSTEM) null else try { api.audioSettings(origin, profile) }
                    catch (e: DashboardException) {
                        if (e.code !in setOf("http_404", "http_405")) throw e
                        val status = try { api.voiceLiveStatus(origin, profile) }
                        catch (legacy: DashboardException) {
                            if (legacy.code !in setOf("http_404", "http_405")) throw legacy
                            NativeVoiceStatus()
                        }
                        HostVoiceSettings(live = status)
                    }
                    callSettings = settings
                    // Realtime streams the microphone to the host over WebRTC. When the phone is the one that listens,
                    // the call always uses the chained path: audio is transcribed here, and only the words are sent.
                    val realtime = settings?.realtime == true && selected.transcriptionSource == TranscriptionSource.HOST
                    update { it.copy(hostVoiceSettings = settings ?: it.hostVoiceSettings,
                        voiceModeLabel = if (realtime) "Realtime voice" else if (selected.speechBackend == SpeechBackend.SYSTEM) "Android speech" else "Hermes speech",
                        voiceDescription = when {
                            selected.speechBackend == SpeechBackend.SYSTEM || settings == null -> "Android recognition and text-to-speech"
                            selected.transcriptionSource == TranscriptionSource.PHONE -> "You speak to your phone; Hermes replies by voice"
                            else -> settings.description
                        }) }
                    if (realtime) {
                        check(settings?.live?.available == true) { settings?.live?.reason?.ifBlank { "Realtime voice is not configured on this profile" } ?: "Realtime voice is not configured on this profile" }
                        runRealtime(selected, session, epoch)
                    } else if (selected.speechBackend == SpeechBackend.SYSTEM) runSystem(selected)
                    else {
                        // The host's flag also needs its speech-to-text. When the phone listens, only replies need the host,
                        // and those have an offline voice, so a host without recognition must not block the call.
                        check(selected.transcriptionSource == TranscriptionSource.PHONE || settings?.speechAvailable != false) {
                            settings?.speechReason?.ifBlank { "Configure host speech before starting voice" }.orEmpty() }
                        runSpeech(selected, settings ?: HostVoiceSettings(), epoch)
                    }
                    awaitCancellation()
                }
            } catch (e: CancellationException) { throw e }
            // Throwable, not Exception: a failure in a child of this call (the utterance loop, a native decode) arrives
            // here as an Error, and a call job that fails with one on appScope would end the app.
            catch (e: Throwable) {
                if (generation == epoch) fail(when {
                    e is DashboardException -> "The host speech request failed (${e.code}). Check the configured provider on the host."
                    e is Exception -> e.message ?: "Voice could not start"
                    else -> e.speechProblem()
                })
            }
            finally { if (generation == epoch) stopStream() }
        }
        callJob = job
        job.start()
    }

    /**
     * Gated entry for an answered incoming call: the same call as [start], then [opening] is spoken as the first turn
     * (with [context] for the agent) as soon as the microphone is ready. Nothing else about the session changes.
     */
    fun startAnswering(opening: String, context: String) {
        if (isActive) return
        start()
        val call = callId
        scope.launch {
            withTimeoutOrNull(60_000) { state.first { it.voiceMicrophoneReady || !isActive } }
            if (isActive && callId == call && state.value.voiceMicrophoneReady) submit(opening, context = context)
        }
    }

    private fun runSystem(selected: CompanionState) {
        system = VoiceStreamEngine(app, requireNotNull(callScope), { submit(it) }, {},
            { next -> update { it.copy(voiceStreamState = next, voiceCallPhase = if (next == VoiceStreamState.IDLE) NativeCallPhase.ENDED else NativeCallPhase.CONNECTED) }
                if (next == VoiceStreamState.IDLE && isActive) stopStream() }, ::fail,
            onMutedChange = { muted -> update { it.copy(voiceMicrophoneMuted = muted) } },
            onReadinessChange = { ready -> update { it.copy(voiceMicrophoneReady = ready) } },
            onInputPaused = { reason -> update { it.copy(voicePauseReason = reason) } }).also { it.startStream(); followRoutes(it.routes) }
    }

    private suspend fun runSpeech(selected: CompanionState, settings: HostVoiceSettings, epoch: Long) {
        val call = requireNotNull(callScope)
        val origin = requireNotNull(selected.origin); val profile = requireNotNull(selected.activeProfileId)
        val token = if (settings.snapshots) app.clientFor(origin).beginSpeechSnapshot(origin, profile) else ""
        if (token.isNotBlank()) speechLease = Triple(origin, profile, token)
        val transport = NativeSpeechTransport(app.clientFor(origin), origin, profile, token)
        // Resolve how the caller is understood before touching the microphone. When the phone is chosen and its
        // model is missing, say so and stop: audio never goes to the host unless the user picked the host.
        val phone = selected.transcriptionSource == TranscriptionSource.PHONE
        if (phone) update { it.copy(voiceTurnNotice = SpeechSupport.GETTING_READY) }
        val opened = try { transcribers.open(selected.transcriptionSource, transport) }
        catch (e: CancellationException) { throw e }
        // Throwable, not Exception: a missing native library (a CPU the model isn't built for) is a LinkageError.
        catch (e: Throwable) {
            android.util.Log.w("VoiceCall", "Speech model unavailable: ${e.javaClass.simpleName}")
            if (generation == epoch) fail(e.speechProblem())
            return
        }
        if (generation != epoch) { opened?.close(); return }
        if (opened == null) { fail(SpeechSupport.MISSING); return }
        transcriber = opened
        if (phone) update { it.copy(voiceTurnNotice = "") }
        audio = audioFactory().also { session ->
            check(session.acquire { scope.launch { if (generation == epoch) fail("Voice ended because another app needs the microphone or speaker") } }) { "Another call owns audio" }
            check(session.autoRoute()) { "The selected audio route is unavailable" }
            followRoutes(session.routes)
        }
        val callbacks = SpeechCallbacks(
            { if (generation == epoch && !suppressed) {
                cancelThinkingCue(); timings.audio(); setAudible(true)
                if (hearing) { utteranceOverAudio = true; output?.duck(true) }
                update { if (it.voiceStreamState == VoiceStreamState.TRANSCRIBING) it else it.copy(voiceStreamState = VoiceStreamState.SPEAKING) }
            } },
            { if (generation == epoch) { waiting = false; suppressed = false; setAudible(false); settle() } },
            { error -> if (generation == epoch) {
                android.util.Log.w("VoiceCall", "Reply playback failed: $error")
                turnFailed("Couldn't play the reply aloud. It's in the chat.")
            } })
        output = speechOutputFactory?.invoke(call, transport, callbacks, settings.streaming) ?: HostReplySpeechOutput(
            call,
            host = { events ->
                if (settings.streaming) StreamingHostSpeechOutput(call, transport, AndroidPcmSpeechPlayer(call, onReport = { timings.playback(it) }), AndroidSpeechPlayer(), events)
                else HostSpeechOutput(call, transport, AndroidSpeechPlayer(), events)
            },
            offline = { events -> phoneVoice().lend(events) },
            callbacks = callbacks.copy(onError = { problem ->
                if (generation == epoch) {
                    android.util.Log.w("VoiceCall", "Reply playback failed: $problem")
                    turnFailed("$problem. It's in the chat.")
                }
            }),
            onOfflineStart = { text ->
                recentSpeech.clear(); remember(text)
                update { it.copy(voiceTurnNotice = OFFLINE_REPLY_NOTICE) }
            },
            onOfflineText = { text -> remember(text) },
            onHostProblem = { problem -> android.util.Log.w("VoiceCall", "Host voice unavailable, using phone voice: $problem") },
        )
        // Slow transcription drops the oldest waiting utterance rather than ending the call.
        val utterances = Channel<Utterance>(2, BufferOverflow.DROP_OLDEST, onUndeliveredElement = { queuedUtterances = (queuedUtterances - 1).coerceAtLeast(0); it.wav.fill(0); if (!hearing) output?.duck(false) })
        call.launch {
            try {
                for (utterance in utterances) {
                    queuedUtterances = (queuedUtterances - 1).coerceAtLeast(0)
                    val wav = utterance.wav
                    if (utterance.inputEpoch != inputGeneration || isMicrophoneMuted) { wav.fill(0); continue }
                    transcribing = true
                    try {
                        timings.utterance(utterance.endpointMs.toLong())
                        update { it.copy(voiceStreamState = VoiceStreamState.TRANSCRIBING, voiceHearing = false) }
                        val text = transcribe(opened, wav)
                        timings.transcribed()
                        if (generation != epoch || utterance.inputEpoch != inputGeneration || isMicrophoneMuted) continue
                        when {
                            text == null -> { output?.duck(false); update { it.copy(voiceTurnNotice = opened.failureNotice) } }
                            text.isBlank() -> output?.duck(false)
                            utterance.overAudio && utterance.echoRisk && isEcho(text) -> {
                                android.util.Log.i("VoiceCall", "Ignored speaker echo transcript")
                                output?.duck(false)
                            }
                            else -> {
                                // Barge-in commits only once real words arrive; a cough no longer drops the reply.
                                if (waiting || audible) stopPlayback()
                                // A control phrase is matched on this utterance alone, never on a sentence it was merged into.
                                when (TurnMerge.control(text)) {
                                    TurnMerge.Control.STOP_SPEAKING -> { dropHeld(); stopPlayback() }
                                    TurnMerge.Control.CANCEL_TASK -> { dropHeld(); stopPlayback(); chat.interrupt(); waiting = false }
                                    null -> holdOrSubmit(text, epoch)
                                }
                            }
                        }
                    } finally {
                        transcribing = false
                        wav.fill(0)
                        // Whatever the outcome, a reply that keeps playing must return to full volume.
                        if (generation == epoch && !hearing) output?.duck(false)
                        if (generation == epoch && state.value.voiceStreamState == VoiceStreamState.TRANSCRIBING) settle()
                    }
                }
            } finally { utterances.cancel() }
        }
        capture = captureFactory(selected.voicePacingMs).also { mic ->
            mic.muted = isMicrophoneMuted
            mic.echoRisk = echoRisk
            mic.inputDevice = { audio?.preferredInput() }
            mic.start(call,
            { ready -> if (generation == epoch) { if (ready) timings.ready(); update { it.copy(voiceMicrophoneReady = ready, voiceCallPhase = NativeCallPhase.CONNECTED) } } },
            { if (generation == epoch) {
                hearing = true
                utteranceOverAudio = audible
                utteranceEchoRisk = echoRisk
                if (audible) output?.duck(true)
                update { it.copy(voiceHearing = true, voiceTurnNotice = "") }
            } },
            { wav -> if (generation == epoch) {
                hearing = false
                update { it.copy(voiceHearing = false) }
                if (utterances.trySend(Utterance(inputGeneration, wav, utteranceOverAudio, utteranceEchoRisk, capture?.lastEndpointSilenceMs ?: 0)).isSuccess) queuedUtterances++
            } else wav.fill(0) },
            { error -> if (generation == epoch) fail(error) },
            onNoise = { if (generation == epoch) { hearing = false; output?.duck(false); update { it.copy(voiceHearing = false) } } },
            onLevel = { value -> if (generation == epoch) level.value = value }) }
    }

    /** One retry for transient failures. Null means the transcriber could not understand this utterance. */
    private suspend fun transcribe(transcriber: UtteranceTranscriber, wav: ByteArray): String? {
        repeat(2) { attempt ->
            try { return withTimeout(45_000) { transcriber.transcribe(wav) }.trim() }
            catch (e: TimeoutCancellationException) { android.util.Log.w("VoiceCall", "Transcription timed out") }
            catch (e: CancellationException) { throw e }
            catch (e: DashboardException) {
                android.util.Log.w("VoiceCall", "Transcription failed: ${e.code}")
                val permanent = e.code.startsWith("http_4") && e.code !in setOf("http_408", "http_429")
                if (permanent) return null
            }
            catch (e: Exception) { android.util.Log.w("VoiceCall", "Transcription failed: ${e.javaClass.simpleName}") }
            // A native failure or running out of memory while decoding fails this utterance, never the app.
            catch (e: LinkageError) { android.util.Log.w("VoiceCall", "Speech engine unavailable"); return null }
            catch (e: OutOfMemoryError) { android.util.Log.w("VoiceCall", "Out of memory while transcribing"); return null }
            if (attempt == 0) delay(400)
        }
        return null
    }

    /**
     * Speaker echo repeats the reply in order. Short transcripts ("no, stop") are always the
     * caller; longer ones are echo only when most of their word pairs appear in this reply.
     */
    private fun isEcho(transcript: String): Boolean {
        val heard = words(transcript)
        if (heard.size < 3) return false
        val spoken = words(recentSpeech.toString())
        val pairs = spoken.zipWithNext().toSet()
        val heardPairs = heard.zipWithNext()
        return heardPairs.count { it in pairs } >= (heardPairs.size * 0.6).coerceAtLeast(2.0)
    }
    private fun words(text: String) = text.lowercase().split(Regex("[^\\p{L}\\p{N}']+")).filter { it.length > 1 }

    private fun setAudible(value: Boolean) {
        audible = value
        capture?.outputAudible = value
    }

    /** Back to the state that matches what the call is doing now. */
    private fun settle() = update {
        it.copy(voiceStreamState = when {
            isMicrophoneMuted -> VoiceStreamState.MUTED
            audible -> VoiceStreamState.SPEAKING
            waiting -> VoiceStreamState.THINKING
            else -> VoiceStreamState.LISTENING
        })
    }

    private fun turnFailed(message: String) {
        if (!isActive) return
        if (waiting || audible) { output?.stop(); system?.bargeIn() }
        waiting = false; suppressed = false; awaitingSteerFinal = false; setAudible(false)
        update { it.copy(voiceTurnNotice = message, voiceHearing = false) }
        settle()
    }

    /** Some streams end without a completion event; never leave the caller waiting on a finished turn. */
    private fun watchTurnEnd(epoch: Long) {
        val call = callScope ?: return
        if (!waiting || feedFinished || suppressed) return
        val serial = turnSerial
        call.launch {
            delay(4000)
            val now = state.value
            if (generation == epoch && serial == turnSerial && waiting && !feedFinished && !suppressed &&
                !now.streaming && !now.submitting && now.approval == null) {
                android.util.Log.w("VoiceCall", "Turn ended without a completion event")
                onAssistantFinal(turnText(now.messages)); onAssistantTurnCompleted()
            }
        }
    }

    private suspend fun runRealtime(selected: CompanionState, session: SessionRef, epoch: Long) {
        val call = requireNotNull(callScope)
        val origin = requireNotNull(selected.origin); val profile = requireNotNull(selected.activeProfileId)
        val ledger = LiveConversationLedger()
        val token = if (callSettings?.snapshots == true) app.clientFor(origin).beginSpeechSnapshot(origin, profile) else ""
        if (token.isNotEmpty()) speechLease = Triple(origin, profile, token)
        var record = withContext(Dispatchers.IO) { app.voiceJournal.read(origin, profile, session.id) }
        suspend fun persist() {
            val saved = record
            withContext(Dispatchers.IO) { app.voiceJournal.save(origin, profile, session.id, saved) }
        }
        val live = NativeWebRtcPeer(app, NativeCallContext(origin, profile, session.id, epoch), audioFactory())
        peer = live
        followRoutes(live.audioSession.routes)
        live.mute(isMicrophoneMuted)
        var started = false
        call.launch(start = CoroutineStart.UNDISPATCHED) {
            live.phase.collect { phase ->
                if (epoch != generation) return@collect
                update { it.copy(voiceCallPhase = phase, voiceMicrophoneReady = started && phase == NativeCallPhase.CONNECTED && !isMicrophoneMuted) }
                if (phase in setOf(NativeCallPhase.DISCONNECTED, NativeCallPhase.FAILED, NativeCallPhase.ENDED))
                    fail("Realtime voice disconnected. Tap Voice to resume this conversation.")
            }
        }
        val pending = linkedMapOf<String, NativeLiveEvent.Delegation>()
        suspend fun delegate(event: NativeLiveEvent.Delegation) {
            if ("$callId:${event.id}" in record.delegations) { pending.remove(event.id); return }
            val request = ledger.request(event) ?: return
            record = record.copy(delegations = record.delegations + "$callId:${event.id}")
            persist() // Claim before execution; lost acknowledgements are never retried here.
            pending.remove(event.id)
            submit(request.first, event.id, request.second)
        }
        call.launch(start = CoroutineStart.UNDISPATCHED) {
            live.events.collect { event ->
                if (generation != epoch) return@collect
                when (event) {
                    is NativeLiveEvent.Caption -> if (ledger.caption(event)) {
                        record = record.copy(captions = (record.captions + ledger.captions.last()).takeLast(1000))
                        update { it.copy(voiceTranscript = ledger.captions.takeLast(200)) }
                        persist()
                        pending.values.toList().forEach { delegate(it) }
                    }
                    is NativeLiveEvent.Delegation -> {
                        check(pending.size < 32); pending[event.id] = event; delegate(event)
                        if (event.id in pending) call.launch {
                            delay(2000)
                            if (event.id in pending) fail("Hermes requested voice work without a usable transcript. Resume voice and repeat the request.")
                        }
                    }
                    is NativeLiveEvent.Error -> fail(event.message)
                    is NativeLiveEvent.Closed -> fail("Realtime voice ended. Tap Voice to resume this conversation.")
                    is NativeLiveEvent.Started -> { started = true; update { it.copy(voiceMicrophoneReady = live.phase.value == NativeCallPhase.CONNECTED && !isMicrophoneMuted) } }
                }
            }
        }
        val history = selected.messages.filter { !it.reasoning && !it.streaming && it.role in setOf(MessageRole.USER, MessageRole.ASSISTANT) }
            .takeLast(20).map { it.role.name.lowercase() to it.text.take(12000) } +
            record.captions.takeLast(30).map { it.role to it.text }
        val input = JsonArray(history.takeLast(24).map { (role, text) -> buildJsonObject {
            put("type", "message"); put("role", role); put("content", JsonArray(listOf(buildJsonObject { put("type", if (role == "assistant") "output_text" else "input_text"); put("text", text.take(1200)) })))
        } })
        val offer = live.offer()
        live.preferInput(live.audioSession.preferredInput())
        live.mute(isMicrophoneMuted)
        val answer = app.clientFor(origin).createRealtimeSession(origin, profile, offer, input, token)
        live.acceptAnswer(answer.sdp)
    }

    /**
     * A transcript that reads as cut off waits up to [holdMs] for the next utterance and goes out joined with it; a
     * continuation that arrives sooner is sent at once. Everything else is sent as it is.
     */
    private fun holdOrSubmit(text: String, epoch: Long) {
        val earlier = held
        if (earlier != null) {
            holdJob?.cancel(); holdJob = null; held = null
            timings.heldAndMerged(2)
            timings.turnSubmitted()
            submit(TurnMerge.merge(earlier, text))
            return
        }
        val scope = callScope
        if (scope == null || !TurnMerge.looksIncomplete(text)) { timings.turnSubmitted(); submit(text); return }
        held = text
        holdJob = scope.launch {
            // Only quiet time counts toward the hold: while the caller is speaking or a transcription is pending the
            // continuation is on its way. The wait is still bounded, at three times the hold.
            val step = minOf(HOLD_STEP_MS, holdMs)
            var quiet = 0L
            var elapsed = 0L
            while (true) {
                holdDelay(step)
                elapsed += step
                if (generation != epoch || held != text || isMicrophoneMuted) return@launch
                if (!(hearing || transcribing || queuedUtterances > 0)) quiet += step
                if (quiet >= holdMs || elapsed >= holdMs * 3) break
            }
            held = null; holdJob = null
            timings.holdExpired()
            timings.turnSubmitted()
            submit(text)
        }
    }
    private fun phoneVoice(): SharedSpeechOutput = sharedPhoneVoice ?: SharedSpeechOutput { start, completed, error ->
        TextToSpeechEngine(app, start, completed, error, audioAttributes = VoiceAudioSession.attributes, offlineOnly = true)
    }.also { sharedPhoneVoice = it }

    private fun dropHeld() { holdJob?.cancel(); holdJob = null; held = null }

    /** After [cueAfterMs] of silence since the request, one soft tone says Hermes is still working. */
    private fun armThinkingCue() {
        cueJob?.cancel(); cueJob = null
        val cue = thinkingCue ?: return
        // Only the host-voice path has silent gaps the app can see; Android speech and realtime speak for themselves.
        if (!thinkingCueApplies(output, peer, system)) return
        val scope = callScope ?: return
        val epoch = generation
        val turn = turnSerial
        cueJob = scope.launch {
            holdDelay(cueAfterMs)
            if (generation == epoch && turn == turnSerial && waiting && !audible && !hearing) {
                // The tone is not Hermes' voice, but the microphone should treat it like output while it plays.
                capture?.outputAudible = true
                cue.play()
                delay(450)
                if (!audible) capture?.outputAudible = false
            }
        }
    }
    private fun cancelThinkingCue() { cueJob?.cancel(); cueJob = null }

    private fun submit(text: String, turn: String = UUID.randomUUID().toString(), context: String = "") {
        val accepted = requests?.trySend(Request(text, turn, context, inputGeneration))?.isSuccess == true
        if (!accepted && isActive) update { it.copy(voiceTurnNotice = "Too many requests are waiting. Let Hermes finish, then try again.") }
    }
    private suspend fun accept(request: Request, epoch: Long) {
        withTimeout(180000) { while (state.value.submitting) delay(50) }
        if (epoch != generation || request.inputEpoch != inputGeneration || ownerEpoch != chat.conversationEpoch || isMicrophoneMuted) return
        val control = request.text.lowercase().trim().trimEnd('.', '!', '?')
        if (control in setOf("stop talking", "stop speaking")) { stopPlayback(); return }
        if (control in setOf("cancel that task", "cancel the task", "cancel current task", "cancel this task")) {
            stopPlayback(); chat.interrupt(); waiting = false; return
        }
        waiting = true; suppressed = false; feedFinished = false; segmentId = null; liveText.clear()
        turnSerial++; recentSpeech.clear()
        update { current -> current.copy(voiceStreamState = VoiceStreamState.THINKING, voiceTurnNotice = "",
            voiceTranscript = if (peer != null) current.voiceTranscript
                else (current.voiceTranscript + VoiceCaption("user", request.text)).takeLast(200)) }
        val metadata = VoiceTurnMetadata(callId, request.turn, context = request.context)
        if (peer != null) delegation = request.turn
        if (state.value.streaming) {
            suppressed = true; awaitingSteerFinal = true
            chat.steerVoice(request.text, metadata)
        } else chat.sendPrompt(request.text, voice = metadata)
        armThinkingCue()
    }
    fun onAssistantDelta(text: String) {
        if (!isActive || !waiting || suppressed) return
        cancelThinkingCue()
        timings.text()
        // Text after a tool call is a new transcript segment; keep a sentence break between them.
        val segment = state.value.messages.lastOrNull { it.role == MessageRole.ASSISTANT && !it.reasoning }?.id
        val spoken = if (segmentId != null && segment != segmentId) "\n$text" else text
        segmentId = segment
        remember(spoken)
        system?.onAssistantDelta(spoken)
        output?.feedToken(spoken)
        if (peer != null) { liveText.append(text); flushLive(final = false) }
    }
    fun onAssistantFinal(text: String) {
        if (!isActive || !waiting || (suppressed && !awaitingSteerFinal)) return
        if (peer == null && text.isNotBlank()) update { current ->
            if (current.voiceTranscript.lastOrNull()?.let { it.role == "assistant" && it.text == text.take(800) } == true) current
            else current.copy(voiceTranscript = (current.voiceTranscript + VoiceCaption("assistant", text.take(800))).takeLast(200))
        }
        system?.onAssistantFinal(text)
        output?.reconcileFinal(text)
        if (suppressed) { suppressed = false; awaitingSteerFinal = false; system?.onAssistantDelta(text); liveText.clear(); liveText.append(text) }
        else if (peer != null && !liveText.reconcile(text)) liveText.clear()
    }
    fun onAssistantTurnCompleted() {
        if (!isActive || !waiting || feedFinished) return
        feedFinished = true
        system?.onAssistantTurnCompleted()
        if (suppressed) {
            waiting = false; awaitingSteerFinal = false
            update { it.copy(voiceStreamState = if (isMicrophoneMuted) VoiceStreamState.MUTED else VoiceStreamState.LISTENING) }
            return
        }
        output?.finishFeed()
        if (peer != null) { flushLive(final = true); waiting = false; update { it.copy(voiceStreamState = if (isMicrophoneMuted) VoiceStreamState.MUTED else VoiceStreamState.LISTENING) } }
    }
    fun onAssistantTurnInterrupted() {
        system?.onAssistantTurnInterrupted(); stopPlayback(); waiting = false
    }
    private fun flushLive(final: Boolean) {
        val live = peer ?: return
        val id = delegation ?: return
        val batch = liveText.next(final) ?: return
        liveText.commit(batch)
        if (batch.text.isBlank()) return
        callScope?.launch { live.send(NativeLiveProtocol.append(batch.text, id)) }
    }
    fun stopPlayback() {
        if (!isActive) return
        cancelThinkingCue()
        val stopAt = timings.stopping()
        // Once the whole reply was handed to playback there is nothing left to wait for.
        if (feedFinished) waiting = false
        suppressed = waiting; awaitingSteerFinal = false
        output?.stop(); output?.duck(false); setAudible(false)
        timings.stopped(stopAt)
        system?.bargeIn()
        val live = peer
        if (live != null) callScope?.launch { live.send(listOf(buildJsonObject {
            put("type", "session.instructions.append"); put("content", "Stop speaking now and continue listening. Do not cancel backend work.")
        }.toString())) }
        update { it.copy(voiceStreamState = if (isMicrophoneMuted) VoiceStreamState.MUTED else VoiceStreamState.LISTENING) }
    }
    fun setMicrophoneMuted(muted: Boolean) {
        if (!isActive) return
        inputGeneration++
        update { it.copy(voiceMicrophoneMuted = muted, voiceStreamState = if (muted) VoiceStreamState.MUTED else VoiceStreamState.LISTENING) }
        capture?.muted = muted
        if (muted) { dropHeld(); hearing = false; output?.duck(false); update { it.copy(voiceHearing = false) } }
        system?.setMicrophoneMuted(muted)
        peer?.let { live -> callScope?.launch { live.mute(muted) } }
    }
    /** Mirrors the router's state into the call state, and moves the microphone along with the route. */
    private fun followRoutes(routes: StateFlow<RouteState>) {
        val call = callScope ?: return
        call.launch(start = CoroutineStart.UNDISPATCHED) {
            var lastActive: Int? = null
            routes.collect { now ->
                update { it.copy(voiceRoutes = now) }
                echoRisk = RouteRules.echoRisk(now)
                val active = now.active?.id
                // The first confirmed route counts too: a Bluetooth link is normally still pending when capture opens,
                // and the recorder is only rebuilt when the microphone really differs.
                val moved = active != null && active != lastActive
                capture?.let { mic ->
                    mic.echoRisk = echoRisk
                    // A recorder opened for the old device keeps hearing it; follow the route, never end the call.
                    if (moved) mic.routeChanged()
                }
                peer?.let { live -> if (moved) launch { live.preferInput(live.audioSession.preferredInput()) } }
                if (active != null) lastActive = active
            }
        }
    }
    private fun routing(): VoiceAudioSessionControl? = audio ?: peer?.audioSession

    /** The caller picked [id]; null is automatic (a connected headset, else the speaker). A refusal shows in [CompanionState.voiceRoutes] and the call carries on. */
    fun selectRoute(id: Int?) {
        system?.let { if (id == null) it.autoRoute() else it.selectRoute(id) }
        routing()?.let { if (id == null) it.autoRoute() else it.selectRoute(id) }
    }
    fun clearRouteNotice() { system?.clearRouteNotice(); routing()?.clearRouteNotice() }
    /** Re-read devices, e.g. once the nearby-devices permission was granted. */
    fun refreshRoutes() { system?.refreshRoutes(); routing()?.refreshRoutes() }
    fun stopStream() {
        if (!isActive && capture == null && peer == null && output == null && system == null) return
        generation++
        inputGeneration++
        speechLease?.let { (origin, profile, token) -> scope.launch {
            try { withTimeout(5000) { app.clientFor(origin).endSpeechSnapshot(origin, profile, token) } }
            catch (e: Exception) { android.util.Log.w("VoiceCall", "Speech snapshot release unavailable") }
        } }; speechLease = null
        dropHeld(); cancelThinkingCue()
        requests?.cancel(); requests = null
        callJob?.cancel(); callJob = null; callScope = null
        val stoppedInput = capture?.stop(); capture = null
        // Frees the speech model's memory. Closing waits behind any decode still running.
        transcriber?.close(); transcriber = null
        system?.shutdown(); system = null
        output?.shutdown(); output = null
        sharedPhoneVoice?.close(); sharedPhoneVoice = null
        val oldPeer = peer; peer = null
        val oldAudio = audio; audio = null
        val previousRelease = releaseJob
        releaseJob = scope.launch { previousRelease?.join(); stoppedInput?.join(); oldPeer?.close(); oldAudio?.release() }
        waiting = false; suppressed = false; awaitingSteerFinal = false; delegation = null; snapshot = null; callSettings = null
        audible = false; utteranceOverAudio = false; feedFinished = false; segmentId = null; hearing = false; echoRisk = true
        recentSpeech.clear(); level.value = 0f
        liveText.clear()
        update { it.copy(voiceStreamState = VoiceStreamState.IDLE, voiceCallPhase = NativeCallPhase.ENDED,
            voiceMicrophoneReady = false, voiceMicrophoneMuted = false, voiceHearing = false, voiceRoutes = RouteState()) }
        // Last, and guarded: a logging problem must never skip any of the cleanup above.
        runCatching { timings.summary() }
    }
    /** Main-thread callers can wait for capture, peer and the exclusive audio lease to close. */
    suspend fun awaitReleased() { releaseJob?.join() }

    fun shutdown() = stopStream()
    private fun remember(spoken: String) {
        recentSpeech.append(spoken)
        if (recentSpeech.length > 4000) recentSpeech.delete(0, recentSpeech.length - 4000)
    }

    private fun fail(message: String) {
        stopStream()
        update { it.copy(error = message, voicePauseReason = message, voiceCallPhase = NativeCallPhase.FAILED) }
    }

    private companion object {
        const val HOLD_STEP_MS = 250L
        const val SEND_STALLED = "The previous message is still sending. Try again in a moment."
        /** Every non-reasoning assistant segment after the caller's latest message, joined as spoken. */
        fun turnText(messages: List<ChatMessage>): String {
            val lastUser = messages.indexOfLast { it.role == MessageRole.USER }
            return messages.drop(lastUser + 1).filter { it.role == MessageRole.ASSISTANT && !it.reasoning }
                .joinToString("\n") { it.text }
        }
    }
}

/** Microphone level, 0..1, about ten times a second while a call listens. Kept out of
 *  [CompanionState] so a 10 Hz meter does not recompose every screen observing it. */
object VoiceInputLevel {
    internal val level = MutableStateFlow(0f)
    val value: StateFlow<Float> = level.asStateFlow()
}
