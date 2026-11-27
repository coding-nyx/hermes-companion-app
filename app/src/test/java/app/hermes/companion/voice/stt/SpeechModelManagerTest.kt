package app.hermes.companion.voice.stt

import app.hermes.companion.model.TranscriptionSource
import app.hermes.companion.voice.SpeechTransport
import app.hermes.companion.model.SynthesizedSpeech
import com.k2fsa.sherpa.onnx.OfflineRecognizerConfig
import java.io.File
import java.nio.file.Files
import java.security.MessageDigest
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okio.Buffer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test

class SpeechModelManagerTest {
    private val server = MockWebServer()
    private lateinit var root: File
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val weights = ByteArray(200_000) { (it * 17).toByte() }
    private val tokens = "<unk> 0\n".toByteArray()
    @Volatile private var status = 200
    private val loads = java.util.concurrent.atomic.AtomicInteger()

    @Before fun setUp() {
        root = Files.createTempDirectory("stt").toFile()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                if (status != 200) return MockResponse().setResponseCode(status)
                val bytes = if (request.path!!.endsWith("weights.onnx")) weights else tokens
                return MockResponse().setBody(Buffer().write(bytes))
            }
        }
        server.start()
    }

    @After fun tearDown() { scope.cancel(); server.shutdown(); root.deleteRecursively() }

    private fun sha(b: ByteArray) = MessageDigest.getInstance("SHA-256").digest(b).joinToString("") { "%02x".format(it) }
    private val spec get() = SpeechModelSpec(
        id = "test-model", label = "Test", licence = "MIT", repository = "org/repo", revision = "abc",
        files = listOf(ModelFile("weights.onnx", weights.size.toLong(), sha(weights)), ModelFile("tokens.txt", tokens.size.toLong(), sha(tokens))),
        config = { _, _ -> OfflineRecognizerConfig() }, host = server.url("").toString().trimEnd('/'))
    private fun manager(memoryOk: () -> Boolean = { true }) = SpeechModelManager(root, scope, spec, ModelInstaller(root),
        load = { _, _ -> loads.incrementAndGet(); object : UtteranceTranscriber {
            override val failureNotice = "x"
            override suspend fun transcribe(wav: ByteArray) = "loaded"
        } }, memoryOk = memoryOk)
    private val host = object : SpeechTransport {
        override suspend fun transcribe(wav: ByteArray) = "from host"
        override suspend fun synthesize(text: String): SynthesizedSpeech = error("not used")
    }

    @Test fun startsNotInstalledAndOffersNothingToLoad() = runBlocking<Unit> {
        val m = manager()
        assertEquals(SpeechModelStatus.NotInstalled, m.status.value)
        assertFalse(m.isReady)
        assertNull("a missing model is null, never a silent host fallback", m.open(TranscriptionSource.PHONE, host))
        assertEquals(0, loads.get())
    }

    @Test fun downloadsVerifiesAndThenLoadsTheModelForACall() = runBlocking<Unit> {
        val m = manager()
        m.download()
        withTimeout(10_000) { m.status.first { it == SpeechModelStatus.Ready } }
        val transcriber = m.open(TranscriptionSource.PHONE, host)
        assertNotNull(transcriber)
        assertEquals("loaded", transcriber!!.transcribe(ByteArray(0)))
        assertEquals(1, loads.get())
    }

    @Test fun anInstalledModelIsReadyAtStartup() = runBlocking<Unit> {
        val first = manager()
        first.download()
        withTimeout(10_000) { first.status.first { it == SpeechModelStatus.Ready } }
        assertEquals(SpeechModelStatus.Ready, manager().status.value)
    }

    @Test fun choosingTheHostNeverLoadsOrNeedsTheModel() = runBlocking<Unit> {
        val m = manager()
        val t = m.open(TranscriptionSource.HOST, host)
        assertTrue(t is HostTranscriber)
        assertEquals("from host", t!!.transcribe(ByteArray(0)))
        assertEquals(0, loads.get())
    }

    @Test fun removingTheModelReturnsToNotInstalledAndFreesTheFiles() = runBlocking<Unit> {
        val m = manager()
        m.download()
        withTimeout(10_000) { m.status.first { it == SpeechModelStatus.Ready } }
        m.remove()
        assertEquals(SpeechModelStatus.NotInstalled, m.status.value)
        assertFalse(File(root, "test-model").exists())
        assertNull(m.open(TranscriptionSource.PHONE, host))
    }

    @Test fun aFailedDownloadSaysWhatToDoAndCanBeRetried() = runBlocking<Unit> {
        status = 503
        val m = manager()
        m.download()
        val failed = withTimeout(10_000) { m.status.first { it is SpeechModelStatus.Failed } } as SpeechModelStatus.Failed
        assertTrue(failed.message, failed.message.startsWith("Couldn't download the speech model."))
        status = 200
        m.download()
        withTimeout(10_000) { m.status.first { it == SpeechModelStatus.Ready } }
    }

    @Test fun cancellingThenDownloadingAgainEndsReadyAndALateCancelNeverOverwritesIt() = runBlocking<Unit> {
        val m = manager()
        m.download()
        m.cancelDownload()
        assertEquals(SpeechModelStatus.NotInstalled, m.status.value)
        m.download()
        withTimeout(10_000) { m.status.first { it == SpeechModelStatus.Ready } }
        kotlinx.coroutines.delay(300) // the cancelled job finishing late must not change the result
        assertEquals(SpeechModelStatus.Ready, m.status.value)
    }

    @Test fun lowMemoryRefusesToLoadInsteadOfRiskingTheCall() = runBlocking<Unit> {
        val m = manager(memoryOk = { false })
        m.download()
        withTimeout(10_000) { m.status.first { it == SpeechModelStatus.Ready } }
        try { m.open(TranscriptionSource.PHONE, host); fail("expected a low-memory refusal") }
        catch (e: IllegalStateException) { assertEquals(SpeechModelManager.LOW_MEMORY, e.message) }
        assertEquals(0, loads.get())
    }

    @Test fun downloadSizeIsShownInDecimalMegabytesLikeAndroidDoes() {
        assertEquals("661 MB", ModelInstaller.mb(SpeechModels.parakeet.totalBytes))
    }

    @Test fun failuresAreExplainedInPlainWords() {
        assertEquals("Not enough storage. The speech model needs about 700 MB free.",
            SpeechModelManager.plainFailure(java.io.IOException("Not enough storage: needs 661 MB free, has 12 MB")))
        assertTrue(SpeechModelManager.plainFailure(java.net.UnknownHostException("huggingface.co")).startsWith("Couldn't download"))
        assertEquals("Couldn't set up the speech model. Try again.", SpeechModelManager.plainFailure(RuntimeException("boom")))
    }

    @Test fun percentNeverLeavesZeroToHundred() {
        assertEquals(0, SpeechModelStatus.Downloading(0, 0).percent)
        assertEquals(50, SpeechModelStatus.Downloading(50, 100).percent)
        assertEquals(100, SpeechModelStatus.Downloading(500, 100).percent)
    }
}
