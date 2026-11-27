package app.hermes.companion.voice.stt

import app.hermes.companion.model.SpeechBackend
import app.hermes.companion.model.SynthesizedSpeech
import app.hermes.companion.model.TranscriptionSource
import app.hermes.companion.voice.HostSpeechInput
import app.hermes.companion.voice.SpeechCapture
import app.hermes.companion.voice.SpeechInput
import app.hermes.companion.voice.SpeechTransport
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Before
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class DictationInputsTest {
    // Like viewModelScope: a SupervisorJob and no CoroutineExceptionHandler, so anything that escapes reaches the
    // thread's uncaught-exception handler, which on a phone ends the app.
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val uncaught = CopyOnWriteArrayList<Throwable>()
    private var previousHandler: Thread.UncaughtExceptionHandler? = null
    @Before fun captureUncaught() {
        previousHandler = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { _, e -> uncaught += e }
    }
    @After fun tearDown() { scope.cancel(); Thread.setDefaultUncaughtExceptionHandler(previousHandler) }

    /** A host that fails the test the moment anything reaches it. */
    private val forbiddenHost = object : SpeechTransport {
        val calls = AtomicInteger()
        override suspend fun transcribe(wav: ByteArray): String { calls.incrementAndGet(); fail("audio reached the host"); return "" }
        override suspend fun synthesize(text: String): SynthesizedSpeech { calls.incrementAndGet(); fail("the host was used"); error("unreachable") }
    }
    private val countingHost = object : SpeechTransport {
        val received = CopyOnWriteArrayList<Int>()
        override suspend fun transcribe(wav: ByteArray): String { received += wav.size; return "from the host" }
        override suspend fun synthesize(text: String): SynthesizedSpeech = error("not used")
    }

    private class Capture(private val wav: ByteArray? = ByteArray(32_000) { 1 }) : SpeechCapture {
        @Volatile var cancelled = false
        val recording = CompletableDeferred<Unit>()
        override suspend fun record(onReady: () -> Unit, onActivity: () -> Unit): ByteArray? { onReady(); onActivity(); recording.complete(Unit); return wav }
        override fun cancel() { cancelled = true }
    }

    private class Model(val text: String = "turn on the lights") : UtteranceTranscriber {
        @Volatile var closed = false
        val heard = CopyOnWriteArrayList<Int>()
        override val failureNotice = "x"
        override suspend fun transcribe(wav: ByteArray): String { heard += wav.size; return text }
        override fun close() { closed = true }
    }

    private class Provider(var model: UtteranceTranscriber?, var error: Throwable? = null) : TranscriberProvider {
        val sources = CopyOnWriteArrayList<TranscriptionSource>()
        val hosts = CopyOnWriteArrayList<SpeechTransport>()
        override suspend fun open(source: TranscriptionSource, host: SpeechTransport): UtteranceTranscriber? {
            sources += source; hosts += host
            error?.let { throw it }
            return model
        }
    }

    private class Events {
        val results = CopyOnWriteArrayList<String>(); val errors = CopyOnWriteArrayList<String>()
        val done = CompletableDeferred<Unit>(); val processing = AtomicInteger()
    }

    private fun run(input: SpeechInput, e: Events) = input.startListening(
        onResult = { e.results += it; e.done.complete(Unit) }, onError = { e.errors += it; e.done.complete(Unit) },
        onProcessing = { e.processing.incrementAndGet() })

    private fun inputs(capture: Capture, provider: Provider, host: SpeechTransport, android: SpeechInput = object : SpeechInput {
        override fun startListening(onPartial: (String) -> Unit, onResult: (String) -> Unit, onError: (String) -> Unit,
            onErrorCode: ((Int) -> Unit)?, onStateChange: (Boolean) -> Unit, onActivity: () -> Unit, onProcessing: () -> Unit) = Unit
        override fun stopListening() = Unit
    }) = DictationInputs(scope, { capture }, { android }, { host }, provider)

    // The dispatchers are pinned so a test never needs the Android main looper.
    private fun phoneInput(capture: Capture, provider: Provider) = TranscribingSpeechInput(
        scope, capture, open = { provider.open(TranscriptionSource.PHONE, forbiddenHost) },
        dispatcher = Dispatchers.Default, loader = Dispatchers.Default)

    @Test fun dictationOnThePhoneTranscribesLocallyAndNeverTouchesTheHost() = runBlocking<Unit> {
        val model = Model()
        val provider = Provider(model)
        val e = Events()
        run(phoneInput(Capture(), provider), e)
        withTimeout(5000) { e.done.await() }
        assertEquals(listOf("turn on the lights"), e.results.toList())
        assertEquals(0, forbiddenHost.calls.get())
        assertEquals(listOf(TranscriptionSource.PHONE), provider.sources.toList())
        assertTrue("the model is released as soon as the words are back", model.closed)
        assertEquals(1, e.processing.get())
    }

    /** The real factory, with dispatchers that need no Android main looper. */
    private fun factory(provider: Provider, host: () -> SpeechTransport, android: () -> SpeechInput = { error("android must not be used") },
        capture: () -> SpeechCapture = { Capture() }) =
        DictationInputs(scope, capture, android, host, provider, dispatcher = Dispatchers.Default, loader = Dispatchers.Default)

    @Test fun throughTheRealFactoryPhoneDictationNeverBuildsOrReachesTheHost() = runBlocking<Unit> {
        var hostBuilt = 0
        val model = Model()
        val provider = Provider(model)
        val input = factory(provider, host = { hostBuilt++; forbiddenHost }).create(SpeechBackend.HOST, TranscriptionSource.PHONE)
        assertTrue(input is TranscribingSpeechInput)
        val e = Events()
        run(input, e)
        withTimeout(5000) { e.done.await() }
        assertEquals(listOf("turn on the lights"), e.results.toList())
        assertEquals("the host transport is not even built, so dictation works with no host connected", 0, hostBuilt)
        assertEquals(0, forbiddenHost.calls.get())
        assertEquals(listOf(TranscriptionSource.PHONE), provider.sources.toList())
    }

    @Test fun theProviderOnThePhonePathIsHandedATransportThatRefusesTheHost() = runBlocking<Unit> {
        val provider = Provider(Model())
        val input = factory(provider, host = { error("not host") }).create(SpeechBackend.HOST, TranscriptionSource.PHONE)
        val e = Events()
        run(input, e)
        withTimeout(5000) { e.done.await() }
        val handed = provider.hosts.single()
        try { handed.transcribe(ByteArray(1)); fail("the host must not be reachable") } catch (_: IllegalStateException) { }
        try { handed.synthesize("x"); fail("the host must not be reachable") } catch (_: IllegalStateException) { }
    }

    @Test fun aMissingModelSaysSoInsteadOfRecordingForNothingOrAskingTheHost() = runBlocking<Unit> {
        val provider = Provider(model = null)
        val e = Events()
        run(phoneInput(Capture(), provider), e)
        withTimeout(5000) { e.done.await() }
        assertEquals(listOf(SpeechSupport.MISSING), e.errors.toList())
        assertTrue(e.results.isEmpty())
        assertEquals(0, forbiddenHost.calls.get())
        assertTrue("it tells the person where to go", SpeechSupport.MISSING.contains("Download the speech model"))
    }

    @Test fun aMissingNativeLibraryIsAnoticeNotACrash() = runBlocking<Unit> {
        for (error in listOf<Throwable>(UnsatisfiedLinkError("libsherpa-onnx-jni.so"), NoClassDefFoundError("OfflineRecognizer"))) {
            val e = Events()
            run(phoneInput(Capture(), Provider(Model(), error)), e)
            withTimeout(5000) { e.done.await() }
            assertEquals(listOf(SpeechSupport.UNSUPPORTED), e.errors.toList())
        }
    }

    @Test fun plainWordsForLowMemoryAndOtherFailuresNeverARawMessage() = runBlocking<Unit> {
        val low = Events()
        run(phoneInput(Capture(), Provider(Model(), SpeechUnavailableException(SpeechSupport.LOW_MEMORY))), low)
        withTimeout(5000) { low.done.await() }
        assertEquals(listOf(SpeechSupport.LOW_MEMORY), low.errors.toList())
        val broken = Events()
        run(phoneInput(Capture(), Provider(Model(), java.io.IOException("/data/user/0/x/encoder.onnx is corrupt"))), broken)
        withTimeout(5000) { broken.done.await() }
        assertEquals(listOf(SpeechSupport.BROKEN), broken.errors.toList())
    }

    @Test fun nothingWasRecordedMeansEmptyTextAndTheLoadedModelIsStillReleased() = runBlocking<Unit> {
        val model = Model()
        val provider = Provider(model)
        // Nothing is recorded, but only after the model has finished loading in the background.
        val capture = object : SpeechCapture {
            override suspend fun record(onReady: () -> Unit, onActivity: () -> Unit): ByteArray? {
                onReady(); while (provider.sources.isEmpty()) kotlinx.coroutines.delay(5); return null
            }
            override fun cancel() = Unit
        }
        val e = Events()
        run(TranscribingSpeechInput(scope, capture, open = { provider.open(TranscriptionSource.PHONE, forbiddenHost) },
            dispatcher = Dispatchers.Default, loader = Dispatchers.Default), e)
        withTimeout(5000) { e.done.await() }
        assertEquals(listOf(""), e.results.toList())
        withTimeout(5000) { while (!model.closed) kotlinx.coroutines.delay(10) }
        assertTrue("the model that loaded for nothing is released", model.closed)
        assertTrue(model.heard.isEmpty())
    }

    @Test fun stoppingDictationEarlyReleasesTheModelThatWasLoadingInTheBackground() = runBlocking<Unit> {
        val model = Model()
        val capture = object : SpeechCapture {
            val started = CompletableDeferred<Unit>()
            override suspend fun record(onReady: () -> Unit, onActivity: () -> Unit): ByteArray? { onReady(); started.complete(Unit); kotlinx.coroutines.awaitCancellation() }
            override fun cancel() = Unit
        }
        val provider = Provider(model)
        val input = TranscribingSpeechInput(scope, capture, open = { provider.open(TranscriptionSource.PHONE, forbiddenHost) },
            dispatcher = Dispatchers.Default, loader = Dispatchers.Default)
        run(input, Events())
        withTimeout(5000) { capture.started.await() }
        // The model finished loading while the person was still speaking.
        withTimeout(5000) { while (provider.sources.isEmpty()) kotlinx.coroutines.delay(10) }
        assertTrue(!model.closed)
        input.stopListening()
        withTimeout(5000) { while (!model.closed) kotlinx.coroutines.delay(10) }
        assertTrue("the model that loaded while the person spoke is freed when they cancel", model.closed)
    }

    @Test fun choosingTheHostStillDictatesThroughTheHost() = runBlocking<Unit> {
        val provider = Provider(Model())
        val input = factory(provider, host = { countingHost }).create(SpeechBackend.HOST, TranscriptionSource.HOST)
        assertTrue(input is HostSpeechInput)
        val e = Events()
        run(input, e)
        withTimeout(5000) { e.done.await() }
        assertEquals(listOf("from the host"), e.results.toList())
        assertEquals("the host got the recording", 1, countingHost.received.size)
        assertTrue("the phone's model is never opened when the host is chosen", provider.sources.isEmpty())
    }

    @Test fun androidVoiceKeepsAndroidsRecogniserWhateverTheStoredSource() {
        val android = object : SpeechInput {
            override fun startListening(onPartial: (String) -> Unit, onResult: (String) -> Unit, onError: (String) -> Unit,
                onErrorCode: ((Int) -> Unit)?, onStateChange: (Boolean) -> Unit, onActivity: () -> Unit, onProcessing: () -> Unit) = Unit
            override fun stopListening() = Unit
        }
        val factory = factory(Provider(Model()), host = { error("no host") }, android = { android })
        assertSame(android, factory.create(SpeechBackend.SYSTEM, TranscriptionSource.PHONE))
        assertSame(android, factory.create(SpeechBackend.SYSTEM, TranscriptionSource.HOST))
    }

    // ---- a failed model load must never reach the uncaught-exception handler (that is a crash on a phone) ----------

    private fun failures() = listOf<Pair<String, Throwable>>(
        "low memory" to SpeechUnavailableException(SpeechSupport.LOW_MEMORY),
        "damaged model" to SpeechUnavailableException(SpeechSupport.DAMAGED),
        "missing native library" to UnsatisfiedLinkError("dlopen failed: libsherpa-onnx-jni.so"),
        "no class" to NoClassDefFoundError("com/k2fsa/sherpa/onnx/OfflineRecognizer"),
        "out of memory" to OutOfMemoryError("Failed to allocate 700 MB"),
        "io error" to java.io.IOException("/data/user/0/x/encoder.onnx: read failed"),
    )

    @Test fun aFailedLoadIsReportedInWordsAndNeverCrashesTheApp() = runBlocking<Unit> {
        val expected = mapOf("low memory" to SpeechSupport.LOW_MEMORY, "damaged model" to SpeechSupport.DAMAGED,
            "missing native library" to SpeechSupport.UNSUPPORTED, "no class" to SpeechSupport.UNSUPPORTED,
            "out of memory" to SpeechSupport.BROKEN, "io error" to SpeechSupport.BROKEN)
        for ((name, error) in failures()) {
            val e = Events()
            run(phoneInput(Capture(), Provider(Model(), error)), e)
            withTimeout(5000) { e.done.await() }
            assertEquals(name, listOf(expected.getValue(name)), e.errors.toList())
            // The parent coroutine finishes a moment after onError; give any escaped exception time to surface.
            kotlinx.coroutines.delay(300)
            assertTrue("$name reached the uncaught-exception handler: ${uncaught.toList()}", uncaught.isEmpty())
        }
    }

    @Test fun aFailedLoadThroughTheRealFactoryNeverCrashesTheAppEither() = runBlocking<Unit> {
        for ((name, error) in failures()) {
            val input = factory(Provider(Model(), error), host = { error("no host") }).create(SpeechBackend.HOST, TranscriptionSource.PHONE)
            val e = Events()
            run(input, e)
            withTimeout(5000) { e.done.await() }
            kotlinx.coroutines.delay(300)
            assertEquals(name, 1, e.errors.size)
            assertTrue("$name reached the uncaught-exception handler: ${uncaught.toList()}", uncaught.isEmpty())
        }
    }

    @Test fun aLoadThatFailsWhileTheOtherPersonIsStillSpeakingIsReportedWhenTheyStop() = runBlocking<Unit> {
        // The load fails at once, long before recording ends. The failure must wait for the recording, not crash.
        val capture = object : SpeechCapture {
            val release = CompletableDeferred<Unit>()
            override suspend fun record(onReady: () -> Unit, onActivity: () -> Unit): ByteArray? { onReady(); release.await(); return ByteArray(32_000) }
            override fun cancel() = Unit
        }
        val e = Events()
        run(TranscribingSpeechInput(scope, capture, open = { throw UnsatisfiedLinkError("libsherpa-onnx-jni.so") },
            dispatcher = Dispatchers.Default, loader = Dispatchers.Default), e)
        kotlinx.coroutines.delay(300)
        assertTrue("an early failure must not escape while recording continues: ${uncaught.toList()}", uncaught.isEmpty())
        assertTrue(e.errors.isEmpty())
        capture.release.complete(Unit)
        withTimeout(5000) { e.done.await() }
        kotlinx.coroutines.delay(300)
        assertEquals(listOf(SpeechSupport.UNSUPPORTED), e.errors.toList())
        assertTrue(uncaught.toList().toString(), uncaught.isEmpty())
    }
}
