package app.hermes.companion.speechlab

import com.k2fsa.sherpa.onnx.OfflineRecognizerConfig
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.security.MessageDigest
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okio.Buffer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test

class ModelInstallerTest {
    private val server = MockWebServer()
    private lateinit var root: File
    private val encoder = ByteArray(300_000) { (it * 31).toByte() }
    private val tokens = "<unk> 0\n▁hi 1\n".toByteArray()
    private val requests = mutableListOf<String?>()

    @Before fun setUp() {
        root = Files.createTempDirectory("models").toFile()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val bytes = if (request.path!!.endsWith("encoder.onnx")) encoder else tokens
                val range = request.getHeader("Range")
                requests += range
                val start = range?.removePrefix("bytes=")?.removeSuffix("-")?.toInt() ?: 0
                return MockResponse().setResponseCode(if (start > 0) 206 else 200)
                    .setBody(Buffer().write(bytes, start, bytes.size - start))
            }
        }
        server.start()
    }

    @After fun tearDown() { server.shutdown(); root.deleteRecursively() }

    private fun spec(encoderSha: String = sha(encoder)) = SpeechModelSpec(
        id = "test-model", label = "Test", licence = "MIT", repository = "org/repo", revision = "abc123",
        files = listOf(ModelFile("encoder.onnx", encoder.size.toLong(), encoderSha), ModelFile("tokens.txt", tokens.size.toLong(), sha(tokens))),
        config = { _, _ -> OfflineRecognizerConfig() },
        host = server.url("").toString().trimEnd('/'),
    )

    @Test fun installsVerifiesAndMarksReady() = runBlocking {
        val installer = ModelInstaller(root)
        val spec = spec()
        assertFalse(installer.isReady(spec))
        var last = 0L
        installer.install(spec) { done, total, _ -> assertTrue(done <= total); last = done }
        assertTrue(installer.isReady(spec))
        assertEquals(spec.totalBytes, last)
        assertEquals("/org/repo/resolve/abc123/encoder.onnx", server.takeRequest().path)
        assertTrue(File(installer.directory(spec), "encoder.onnx").readBytes().contentEquals(encoder))
    }

    @Test fun resumesAPartialDownloadWithARangeRequest() = runBlocking {
        val installer = ModelInstaller(root)
        val spec = spec()
        val dir = installer.directory(spec).apply { mkdirs() }
        File(dir, "encoder.onnx${ModelInstaller.PART}").writeBytes(encoder.copyOf(100_000))
        assertEquals(100_000L, installer.downloadedBytes(spec))
        installer.install(spec) { _, _, _ -> }
        assertTrue(installer.isReady(spec))
        assertEquals("bytes=100000-", requests.first())
        assertTrue(File(dir, "encoder.onnx").readBytes().contentEquals(encoder))
    }

    @Test fun aChecksumMismatchDeletesTheFileAndNeverMarksReady() = runBlocking {
        val installer = ModelInstaller(root)
        val spec = spec(encoderSha = "0".repeat(64))
        try { installer.install(spec) { _, _, _ -> }; fail("expected a checksum failure") } catch (e: IOException) {
            assertTrue(e.message!!.contains("checksum"))
        }
        assertFalse(installer.isReady(spec))
        assertFalse(File(installer.directory(spec), "encoder.onnx").exists())
        assertFalse(File(installer.directory(spec), "encoder.onnx${ModelInstaller.PART}").exists())
    }

    @Test fun removeDeletesEveryRevision() = runBlocking {
        val installer = ModelInstaller(root)
        val spec = spec()
        installer.install(spec) { _, _, _ -> }
        installer.remove(spec)
        assertFalse(installer.isReady(spec))
        assertEquals(0L, installer.downloadedBytes(spec))
    }

    private fun sha(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
}
