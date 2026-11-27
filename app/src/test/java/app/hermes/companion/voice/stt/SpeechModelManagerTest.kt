package app.hermes.companion.voice.stt

import app.hermes.companion.model.SynthesizedSpeech
import app.hermes.companion.model.TranscriptionSource
import app.hermes.companion.voice.SpeechTransport
import com.k2fsa.sherpa.onnx.OfflineRecognizerConfig
import java.io.File
import java.nio.file.Files
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicInteger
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
    private val loads = AtomicInteger()
    private val hits = AtomicInteger()

    @Before fun setUp() {
        root = Files.createTempDirectory("stt").toFile()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                hits.incrementAndGet()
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
    private fun manager(memoryOk: () -> Boolean = { true }, supported: Boolean = true, metered: () -> Boolean = { false }) =
        SpeechModelManager(root, scope, spec, ModelInstaller(root),
            load = { _, _ -> loads.incrementAndGet(); object : UtteranceTranscriber {
                override val failureNotice = "x"
                override suspend fun transcribe(wav: ByteArray) = "loaded"
            } }, memoryOk = memoryOk, supported = supported, isMetered = metered)
    private val host = object : SpeechTransport {
        override suspend fun transcribe(wav: ByteArray) = "from host"
        override suspend fun synthesize(text: String): SynthesizedSpeech = error("not used")
    }
    private suspend fun ready(m: SpeechModelManager) { m.download(); withTimeout(10_000) { m.status.first { it == SpeechModelStatus.Ready } } }

    @Test fun startsNotInstalledAndOffersNothingToLoad() = runBlocking<Unit> {
        val m = manager()
        assertEquals(SpeechModelStatus.NotInstalled, m.status.value)
        assertFalse(m.isReady)
        assertNull("a missing model is null, never a silent host fallback", m.open(TranscriptionSource.PHONE, host))
        assertEquals(0, loads.get())
    }

    @Test fun downloadsVerifiesAndThenLoadsTheModelForACall() = runBlocking<Unit> {
        val m = manager()
        ready(m)
        val transcriber = m.open(TranscriptionSource.PHONE, host)
        assertNotNull(transcriber)
        assertEquals("loaded", transcriber!!.transcribe(ByteArray(0)))
        assertEquals(1, loads.get())
    }

    @Test fun anInstalledModelIsReadyAtStartup() = runBlocking<Unit> {
        ready(manager())
        assertEquals(SpeechModelStatus.Ready, manager().status.value)
    }

    @Test fun choosingTheHostNeverLoadsOrNeedsTheModel() = runBlocking<Unit> {
        val m = manager()
        val t = m.open(TranscriptionSource.HOST, host)
        assertTrue(t is HostTranscriber)
        assertEquals("from host", t!!.transcribe(ByteArray(0)))
        assertEquals(0, loads.get())
    }

    @Test fun removingTheModelReturnsToNotInstalledAndFreesTheFilesOffTheCallingThread() = runBlocking<Unit> {
        val m = manager()
        ready(m)
        m.remove()
        assertEquals("the screen updates at once", SpeechModelStatus.NotInstalled, m.status.value)
        m.settled()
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
        ready(m)
    }

    @Test fun cancellingThenDownloadingAgainEndsReadyAndALateCancelNeverOverwritesIt() = runBlocking<Unit> {
        val m = manager()
        m.download()
        m.cancelDownload()
        assertEquals(SpeechModelStatus.NotInstalled, m.status.value)
        m.download()
        withTimeout(10_000) { m.status.first { it == SpeechModelStatus.Ready } }
        m.settled()
        assertEquals(SpeechModelStatus.Ready, m.status.value)
        assertTrue(File(root, "test-model/abc/weights.onnx").isFile)
    }

    @Test fun removingThenDownloadingWaitsForTheRemovalSoTheNewFilesSurvive() = runBlocking<Unit> {
        val m = manager()
        ready(m)
        m.remove()
        m.download() // straight away, while the deletion may still be running
        withTimeout(10_000) { m.status.first { it == SpeechModelStatus.Ready } }
        m.settled()
        assertEquals(SpeechModelStatus.Ready, m.status.value)
        assertTrue("the removal must not delete the new download", ModelInstaller(root).isReady(spec))
        assertNotNull(m.open(TranscriptionSource.PHONE, host))
    }

    // ---- memory, ABI, mobile data, verification --------------------------------------------------------------

    @Test fun lowMemoryRefusesToLoadWithPlainWordsInsteadOfRiskingTheCall() = runBlocking<Unit> {
        val m = manager(memoryOk = { false })
        ready(m)
        try { m.open(TranscriptionSource.PHONE, host); fail("expected a low-memory refusal") }
        catch (e: SpeechUnavailableException) { assertEquals(SpeechSupport.LOW_MEMORY, e.userMessage) }
        assertEquals(0, loads.get())
    }

    @Test fun aPhoneThatCannotRunTheModelNeverDownloadsAndNeverFallsBackToTheHost() = runBlocking<Unit> {
        val m = manager(supported = false)
        assertFalse(m.supported)
        m.download()
        m.download(confirmedMobileData = true)
        assertEquals(SpeechModelStatus.NotInstalled, m.status.value)
        assertEquals("no 661 MB request on an unsupported phone", 0, hits.get())
        try { m.open(TranscriptionSource.PHONE, host); fail("expected an unsupported refusal") }
        catch (e: SpeechUnavailableException) { assertEquals(SpeechSupport.UNSUPPORTED, e.userMessage) }
        // The host is still available when the user chooses it.
        assertTrue(m.open(TranscriptionSource.HOST, host) is HostTranscriber)
    }

    @Test fun onMobileDataItAsksBeforeDownloadingAndWaitForWifiDownloadsNothing() = runBlocking<Unit> {
        val m = manager(metered = { true })
        m.download()
        assertEquals(SpeechModelStatus.ConfirmMobileData, m.status.value)
        assertEquals("nothing is requested until the person says so", 0, hits.get())
        m.download() // asking again is still only asking
        assertEquals(SpeechModelStatus.ConfirmMobileData, m.status.value)
        m.waitForWifi()
        assertEquals(SpeechModelStatus.NotInstalled, m.status.value)
        assertEquals(0, hits.get())
    }

    @Test fun confirmingMobileDataDownloadsAndWifiNeverAsks() = runBlocking<Unit> {
        val metered = manager(metered = { true })
        metered.download()
        metered.download(confirmedMobileData = true)
        withTimeout(10_000) { metered.status.first { it == SpeechModelStatus.Ready } }
        assertTrue(hits.get() > 0)
        root.deleteRecursively(); root.mkdirs(); hits.set(0)
        val wifi = manager(metered = { false })
        // ready() waits for Ready, so if this had stopped at the mobile-data question it would time out and fail.
        ready(wifi)
        assertEquals(SpeechModelStatus.Ready, wifi.status.value)
    }

    @Test fun aFileChangedAfterDownloadIsNeverLoadedAndTheModelIsRemoved() = runBlocking<Unit> {
        val m = manager()
        ready(m)
        val file = File(root, "test-model/abc/weights.onnx")
        file.writeBytes(weights.copyOf().also { it[10] = (it[10] + 1).toByte() })
        file.setLastModified(file.lastModified() + 5_000) // a change in the bytes that also touches the file
        try { m.open(TranscriptionSource.PHONE, host); fail("a damaged model must not load") }
        catch (e: SpeechUnavailableException) { assertEquals(SpeechSupport.DAMAGED, e.userMessage) }
        assertEquals(0, loads.get())
        assertEquals("the screen offers the download again", SpeechModelStatus.NotInstalled, m.status.value)
        assertFalse(File(root, "test-model").exists())
    }

    @Test fun anInstallWithoutAVerifiedMarkerIsHashedOnceBeforeItsFirstLoadThenRemembered() = runBlocking<Unit> {
        val m = manager()
        ready(m)
        val marker = File(root, "test-model/abc/${ModelInstaller.VERIFIED}")
        assertTrue("the install itself records what it just hashed", marker.isFile)
        marker.delete() // an install from before this check existed
        assertNotNull(m.open(TranscriptionSource.PHONE, host))
        assertTrue("verified once, then remembered against size and modification time", marker.isFile)
        // Same bytes, size and time: no second pass is needed, and a later load still works.
        assertNotNull(m.open(TranscriptionSource.PHONE, host))
        assertEquals(2, loads.get())
    }

    @Test fun anErrorWhileDownloadingIsAFailedDownloadNotACrash() = runBlocking<Unit> {
        // OutOfMemoryError and friends are Errors, not Exceptions. The scope here has no handler, like appScope before.
        val uncaught = java.util.concurrent.CopyOnWriteArrayList<Throwable>()
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { _, e -> uncaught += e }
        try {
            for (error in listOf<Throwable>(OutOfMemoryError("map failed"), UnsatisfiedLinkError("x"), java.io.IOError(RuntimeException("disk")))) {
                val failing = object : ModelInstaller(root) {
                    override suspend fun install(spec: SpeechModelSpec, onProgress: (done: Long, total: Long, step: String) -> Unit) { throw error }
                }
                val m = SpeechModelManager(root, scope, spec, failing, load = { _, _ -> error("not used") })
                m.download()
                val failed = withTimeout(10_000) { m.status.first { it is SpeechModelStatus.Failed } } as SpeechModelStatus.Failed
                assertEquals(error.toString(), "Couldn't set up the speech model. Try again.", failed.message)
                kotlinx.coroutines.delay(200)
                assertTrue("$error reached the uncaught handler: ${uncaught.toList()}", uncaught.isEmpty())
            }
        } finally { Thread.setDefaultUncaughtExceptionHandler(previous) }
    }

    @Test fun downloadSizeIsShownInDecimalMegabytesLikeAndroidDoes() {
        assertEquals("661 MB", ModelInstaller.mb(SpeechModels.parakeet.totalBytes))
    }

    @Test fun failuresAreExplainedInPlainWordsWithoutFileNamesOrChecksums() {
        assertEquals("Not enough storage. The speech model needs about 700 MB free.",
            SpeechModelManager.plainFailure(NotEnoughStorageException("Not enough storage: needs 661 MB free, has 12 MB")))
        // A full disk surfaces from write() as a bare IOException, sometimes wrapped.
        assertEquals("Not enough storage. The speech model needs about 700 MB free.",
            SpeechModelManager.plainFailure(java.io.IOException("write failed: ENOSPC (No space left on device)")))
        assertEquals("Not enough storage. The speech model needs about 700 MB free.",
            SpeechModelManager.plainFailure(RuntimeException("wrapper", java.io.IOException("No space left on device"))))
        val damaged = SpeechModelManager.plainFailure(DamagedDownloadException("encoder.int8.onnx"))
        assertEquals("The download was damaged. Try again.", damaged)
        assertFalse(damaged.contains("checksum", ignoreCase = true)); assertFalse(damaged.contains(".onnx"))
        assertTrue(SpeechModelManager.plainFailure(java.net.UnknownHostException("huggingface.co")).startsWith("Couldn't download"))
        assertEquals("Couldn't set up the speech model. Try again.", SpeechModelManager.plainFailure(RuntimeException("boom")))
    }

    @Test fun percentNeverLeavesZeroToHundred() {
        assertEquals(0, SpeechModelStatus.Downloading(0, 0).percent)
        assertEquals(50, SpeechModelStatus.Downloading(50, 100).percent)
        assertEquals(100, SpeechModelStatus.Downloading(500, 100).percent)
    }
}
