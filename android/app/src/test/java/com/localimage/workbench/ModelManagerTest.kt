package com.localimage.workbench

import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Server HTTP minimale su ServerSocket (con supporto Range/206) per i test JVM.
 * Non usa com.sun.net.httpserver perche' il bootclasspath dei test unitari Android e' android.jar.
 */
private class TestHttpServer {
    class Headers {
        private val map = LinkedHashMap<String, MutableList<String>>()
        fun add(name: String, value: String) {
            map.getOrPut(name.lowercase()) { mutableListOf() } += value
        }
        fun getFirst(name: String): String? = map[name.lowercase()]?.firstOrNull()
        fun forEach(action: (String, String) -> Unit) {
            map.forEach { (k, v) -> v.forEach { action(k, it) } }
        }
    }

    class Exchange(
        val requestHeaders: Headers,
        private val rawOut: OutputStream,
        private val socket: Socket,
    ) {
        val responseHeaders = Headers()
        val responseBody: OutputStream get() = rawOut

        fun sendResponseHeaders(code: Int, length: Long) {
            val reason = when (code) {
                200 -> "OK"
                206 -> "Partial Content"
                404 -> "Not Found"
                else -> "Status"
            }
            val sb = StringBuilder("HTTP/1.1 $code $reason\r\n")
            responseHeaders.forEach { k, v -> sb.append(k).append(": ").append(v).append("\r\n") }
            if (length >= 0) sb.append("Content-Length: ").append(length).append("\r\n")
            sb.append("Connection: close\r\n\r\n")
            rawOut.write(sb.toString().toByteArray(Charsets.ISO_8859_1))
            rawOut.flush()
        }

        fun close() {
            runCatching { rawOut.close() }
            runCatching { socket.close() }
        }
    }

    private val serverSocket = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
    val port: Int get() = serverSocket.localPort
    private val routes = ConcurrentHashMap<String, (Exchange) -> Unit>()
    @Volatile private var running = true
    private var started = false

    fun createContext(path: String, handler: (Exchange) -> Unit) {
        routes[path] = handler
    }

    fun start() {
        if (started) return
        started = true
        Thread {
            while (running) {
                val client = try {
                    serverSocket.accept()
                } catch (_: Exception) {
                    break
                }
                Thread {
                    try {
                        client.use { s ->
                            val req = readRequest(s.getInputStream()) ?: return@use
                            val handler = routes[req.first]
                            val ex = Exchange(req.second, s.getOutputStream(), s)
                            if (handler != null) handler(ex) else ex.sendResponseHeaders(404, -1)
                        }
                    } catch (_: Exception) {
                        // Connessione chiusa dal client (es. cancellazione del download).
                    }
                }.apply { isDaemon = true; start() }
            }
        }.apply { isDaemon = true; start() }
    }

    fun stop() {
        running = false
        runCatching { serverSocket.close() }
    }

    private fun readRequest(input: InputStream): Pair<String, Headers>? {
        val sb = StringBuilder()
        var tail = ""
        while (true) {
            val b = input.read()
            if (b == -1) return null
            sb.append(b.toChar())
            tail = (tail + b.toChar()).takeLast(4)
            if (tail == "\r\n\r\n") break
            if (sb.length > 65536) return null
        }
        val lines = sb.toString().split("\r\n")
        val path = lines[0].split(" ").getOrNull(1) ?: "/"
        val headers = Headers()
        for (i in 1 until lines.size) {
            val idx = lines[i].indexOf(':')
            if (idx > 0) headers.add(lines[i].substring(0, idx).trim(), lines[i].substring(idx + 1).trim())
        }
        return path to headers
    }
}

class ModelManagerTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private lateinit var server: TestHttpServer
    private var port: Int = 0

    @Before
    fun setUp() {
        server = TestHttpServer()
        port = server.port
    }

    @After
    fun tearDown() {
        server.stop()
    }

    private fun payload(size: Int): ByteArray = ByteArray(size) { i -> ((i * 31 + 7) and 0xff).toByte() }

    private fun sha256(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }.uppercase()

    private fun entryFor(bytes: ByteArray, path: String = "/file", id: String = "test"): ModelEntry =
        ModelEntry(
            id = id, filename = "test.gguf", size = bytes.size.toLong(),
            sha256 = sha256(bytes), url = "http://127.0.0.1:$port$path",
        )

    /** Handler HTTP con supporto Range (206 Partial Content) e conteggio richieste. */
    private fun serve(
        path: String,
        bytes: ByteArray,
        ranges: MutableList<String?> = CopyOnWriteArrayList(),
        statuses: MutableList<Int> = CopyOnWriteArrayList(),
    ) {
        server.createContext(path) { ex: TestHttpServer.Exchange ->
            val range = ex.requestHeaders.getFirst("Range")
            ranges += range
            val start = range?.removePrefix("bytes=")?.substringBefore('-')?.toIntOrNull()
            if (start != null && start in 1 until bytes.size) {
                val slice = bytes.copyOfRange(start, bytes.size)
                ex.responseHeaders.add("Content-Range", "bytes $start-${bytes.size - 1}/${bytes.size}")
                ex.sendResponseHeaders(206, slice.size.toLong())
                statuses += 206
                ex.responseBody.use { it.write(slice) }
            } else {
                ex.sendResponseHeaders(200, bytes.size.toLong())
                statuses += 200
                ex.responseBody.use { it.write(bytes) }
            }
        }
    }

    // ------------------------------------------------------------------ catalogo / verifica

    @Test
    fun catalog_entriesAreConsistent() {
        val ids = ModelCatalog.ENTRIES.map { it.id }
        assertEquals(ids.size, ids.toSet().size)
        val files = ModelCatalog.ENTRIES.map { it.filename }
        assertEquals(files.size, files.toSet().size)
        ModelCatalog.ENTRIES.forEach { e ->
            assertTrue(e.size > 0)
            assertTrue("sha non valido per ${e.id}", Regex("[0-9A-F]{64}").matches(e.sha256))
            assertTrue(e.url.startsWith("https://"))
            assertTrue(e.filename.endsWith(".gguf") || e.filename.endsWith(".safetensors"))
        }
        // File core richiesti dalla pipeline Turbo (DiT + text encoder + VAE).
        ModelCatalog.CORE_IDS.forEach { id -> assertTrue("manca $id", ModelCatalog.entry(id) != null) }
        val turbo = ModelCatalog.entry("dit_turbo")!!
        assertEquals("qwen-image-2.1-turbo-Q4_K_M.gguf", turbo.filename)
        assertEquals(4199565120L, turbo.size)
        assertEquals("8940E8B522AF886E0C0F5AFDDF720E82DD223CB9A43580B5F61C4D740452AC20", turbo.sha256)
        assertTrue(ModelCatalog.entry("dit_standard") == null)
        assertTrue(ModelCatalog.entry("tae") != null)
        assertTrue(ModelCatalog.entry("vae") != null)

        val top = HardwareProfiler.profileFor(16, vulkan = true, hexagon = false)
        val entry = HardwareProfiler.profileFor(8, vulkan = true, hexagon = false)
        assertEquals(listOf("dit_turbo", "text_encoder_q4", "tae"), ModelCatalog.turboIdsFor(top))
        assertEquals(listOf("dit_turbo", "text_encoder_q3", "tae"), ModelCatalog.turboIdsFor(entry))
        assertEquals(listOf("text_encoder_vision", "vae"), ModelCatalog.optionalAddonIds())
        assertEquals(listOf("text_encoder_vision"), ModelCatalog.editorAddonIds())
        assertEquals(listOf("vae"), ModelCatalog.rgbaAddonIds())
    }

    @Test
    fun resumeOffset_cases() {
        assertEquals(0L, ModelCatalog.resumeOffset(0L, 100L))
        assertEquals(0L, ModelCatalog.resumeOffset(-5L, 100L))
        assertEquals(40L, ModelCatalog.resumeOffset(40L, 100L))
        assertEquals(99L, ModelCatalog.resumeOffset(99L, 100L))
        assertEquals(0L, ModelCatalog.resumeOffset(100L, 100L))   // dimensione errata: riparte da capo
        assertEquals(0L, ModelCatalog.resumeOffset(150L, 100L))   // file troppo grande: riparte da capo
    }

    @Test
    fun verifyFile_checksSizeAndSha() {
        val dir = tmp.newFolder("verify")
        val bytes = payload(200_000)
        val file = File(dir, "ok.bin").apply { writeBytes(bytes) }
        val entry = entryFor(bytes)

        assertTrue(ModelCatalog.verifyFile(file, entry))
        // Lo SHA-256 in minuscolo nel catalogo deve comunque corrispondere.
        assertTrue(ModelCatalog.verifyFile(file, entry.copy(sha256 = entry.sha256.lowercase())))
        // SHA errato.
        assertFalse(ModelCatalog.verifyFile(file, entry.copy(sha256 = "0".repeat(64))))
        // Dimensione errata (file troncato).
        val truncated = File(dir, "short.bin").apply { writeBytes(bytes.copyOfRange(0, bytes.size - 1)) }
        assertFalse(ModelCatalog.verifyFile(truncated, entry))
        // File mancante.
        assertFalse(ModelCatalog.verifyFile(File(dir, "assente.bin"), entry))
    }

    // ------------------------------------------------------------------ download HTTP Range

    @Test
    fun downloadResumable_freshDownloadSucceeds() {
        val bytes = payload(300_000)
        val ranges = CopyOnWriteArrayList<String?>()
        val statuses = CopyOnWriteArrayList<Int>()
        serve("/full", bytes, ranges, statuses)
        server.start()

        val dest = File(tmp.newFolder("dl"), "model.gguf")
        val progress = CopyOnWriteArrayList<Long>()
        val outcome = ModelCatalog.downloadResumable(
            url = "http://127.0.0.1:$port/full",
            dest = dest,
            expectedSize = bytes.size.toLong(),
            expectedSha256 = sha256(bytes),
            onProgress = { done, _ -> progress += done },
        )

        assertTrue(outcome is DownloadOutcome.Ok)
        assertArrayEquals(bytes, dest.readBytes())
        assertEquals(1, statuses.size)
        assertEquals(200, statuses[0])
        assertEquals(null, ranges[0])
        assertTrue(progress.isNotEmpty())
        assertEquals(bytes.size.toLong(), progress.last())
    }

    @Test
    fun downloadResumable_resumesFromPartialFileWithRange() {
        val bytes = payload(300_000)
        val ranges = CopyOnWriteArrayList<String?>()
        val statuses = CopyOnWriteArrayList<Int>()
        serve("/resume", bytes, ranges, statuses)
        server.start()

        val dir = tmp.newFolder("resume")
        val dest = File(dir, "model.gguf")
        val partial = 100_000
        dest.writeBytes(bytes.copyOfRange(0, partial))   // download interrotto a meta'

        val outcome = ModelCatalog.downloadResumable(
            url = "http://127.0.0.1:$port/resume",
            dest = dest,
            expectedSize = bytes.size.toLong(),
            expectedSha256 = sha256(bytes),
        )

        assertTrue(outcome is DownloadOutcome.Ok)
        assertArrayEquals(bytes, dest.readBytes())
        assertEquals(listOf("bytes=$partial-"), ranges.toList())
        assertEquals(listOf(206), statuses.toList())
    }

    @Test
    fun downloadResumable_completeValidFileSkipsNetwork() {
        val bytes = payload(50_000)
        val ranges = CopyOnWriteArrayList<String?>()
        val statuses = CopyOnWriteArrayList<Int>()
        serve("/done", bytes, ranges, statuses)
        server.start()

        val dir = tmp.newFolder("done")
        val dest = File(dir, "model.gguf").apply { writeBytes(bytes) }
        val outcome = ModelCatalog.downloadResumable(
            url = "http://127.0.0.1:$port/done",
            dest = dest,
            expectedSize = bytes.size.toLong(),
            expectedSha256 = sha256(bytes),
        )

        assertTrue(outcome is DownloadOutcome.Ok)
        assertTrue("nessuna richiesta attesa", statuses.isEmpty())
    }

    @Test
    fun downloadResumable_checksumMismatchDeletesFile() {
        val bytes = payload(120_000)
        serve("/bad", bytes)
        server.start()
        val dest = File(tmp.newFolder("bad"), "model.gguf")

        val outcome = ModelCatalog.downloadResumable(
            url = "http://127.0.0.1:$port/bad",
            dest = dest,
            expectedSize = bytes.size.toLong(),
            expectedSha256 = "0".repeat(64),
        )

        assertTrue(outcome is DownloadOutcome.Failed)
        assertFalse((outcome as DownloadOutcome.Failed).retry)
        assertFalse(dest.exists())
    }

    @Test
    fun downloadResumable_httpErrorIsRetryable() {
        server.createContext("/missing") { ex ->
            ex.sendResponseHeaders(404, -1)
            ex.close()
        }
        server.start()
        val dest = File(tmp.newFolder("404"), "model.gguf")
        val outcome = ModelCatalog.downloadResumable(
            url = "http://127.0.0.1:$port/missing",
            dest = dest,
            expectedSize = 100L,
            expectedSha256 = "0".repeat(64),
        )
        assertTrue(outcome is DownloadOutcome.Failed)
        assertTrue((outcome as DownloadOutcome.Failed).retry)
        assertFalse(dest.exists())
    }

    @Test
    fun downloadResumable_reopensWithRangeAfterDroppedConnection() {
        val bytes = payload(200_000)
        val half = bytes.size / 2
        val requests = AtomicInteger(0)
        val ranges = CopyOnWriteArrayList<String?>()
        server.createContext("/flaky") { ex ->
            val n = requests.incrementAndGet()
            val range = ex.requestHeaders.getFirst("Range")
            ranges += range
            if (n == 1) {
                // Prima risposta: dichiara tutto il file ma chiude la connessione a meta'.
                ex.sendResponseHeaders(200, bytes.size.toLong())
                ex.responseBody.write(bytes, 0, half)
                ex.responseBody.flush()
                ex.close()
            } else {
                val start = range?.removePrefix("bytes=")?.substringBefore('-')?.toIntOrNull() ?: 0
                val slice = bytes.copyOfRange(start, bytes.size)
                ex.responseHeaders.add("Content-Range", "bytes $start-${bytes.size - 1}/${bytes.size}")
                ex.sendResponseHeaders(206, slice.size.toLong())
                ex.responseBody.use { it.write(slice) }
            }
        }
        server.start()

        val dest = File(tmp.newFolder("flaky"), "model.gguf")
        val outcome = ModelCatalog.downloadResumable(
            url = "http://127.0.0.1:$port/flaky",
            dest = dest,
            expectedSize = bytes.size.toLong(),
            expectedSha256 = sha256(bytes),
        )

        assertTrue("outcome=$outcome", outcome is DownloadOutcome.Ok)
        assertArrayEquals(bytes, dest.readBytes())
        assertTrue("richieste=${requests.get()}", requests.get() >= 2)
        assertEquals(null, ranges[0])
        assertTrue("la ripresa deve usare Range: $ranges", ranges.drop(1).any { it != null && it.startsWith("bytes=") })
    }

    @Test
    fun downloadResumable_cancellationKeepsPartialFile() {
        val bytes = payload(512 * 1024)
        server.createContext("/slow") { ex ->
            ex.sendResponseHeaders(200, bytes.size.toLong())
            ex.responseBody.use { out ->
                var off = 0
                while (off < bytes.size) {
                    val n = minOf(4096, bytes.size - off)
                    runCatching { out.write(bytes, off, n); out.flush() }
                    off += n
                    runCatching { Thread.sleep(2) }
                }
            }
        }
        server.start()
        val dir = tmp.newFolder("cancel")
        val dest = File(dir, "model.gguf")
        val cancelled = AtomicBoolean(false)

        val outcome = ModelCatalog.downloadResumable(
            url = "http://127.0.0.1:$port/slow",
            dest = dest,
            expectedSize = bytes.size.toLong(),
            expectedSha256 = sha256(bytes),
            onProgress = { done, _ -> if (done > 0) cancelled.set(true) },
            isCancelled = { cancelled.get() },
        )

        assertTrue("outcome=$outcome", outcome is DownloadOutcome.Cancelled)
        assertTrue(dest.isFile)
        assertTrue(dest.length() > 0)
        assertTrue(dest.length() < bytes.size)
    }

    // ------------------------------------------------------------------ import offline SAF

    @Test
    fun importStream_verifiesAndMovesFile() {
        val bytes = payload(150_000)
        val entry = entryFor(bytes)
        val dir = tmp.newFolder("import")
        val dest = File(dir, entry.filename)

        val outcome = ModelCatalog.importStream(entry, dest, ByteArrayInputStream(bytes))
        assertEquals(ImportOutcome.OK, outcome)
        assertArrayEquals(bytes, dest.readBytes())
        assertFalse(File(dir, entry.filename + ".part").exists())
    }

    @Test
    fun importStream_rejectsChecksumMismatchAndWrongSize() {
        val bytes = payload(80_000)
        val entry = entryFor(bytes)
        val dir = tmp.newFolder("import-bad")

        val badSha = entry.copy(sha256 = "A".repeat(64))
        val dest1 = File(dir, "badsha.bin")
        assertEquals(ImportOutcome.CHECKSUM_MISMATCH, ModelCatalog.importStream(badSha, dest1, ByteArrayInputStream(bytes)))
        assertFalse(dest1.exists())
        assertFalse(File(dir, "badsha.bin.part").exists())

        val dest2 = File(dir, "short.bin")
        assertEquals(ImportOutcome.WRONG_SIZE, ModelCatalog.importStream(entry, dest2, ByteArrayInputStream(bytes.copyOfRange(0, 100))))
        assertFalse(dest2.exists())

        val dest3 = File(dir, "long.bin")
        val bigger = bytes + byteArrayOf(1, 2, 3)
        assertEquals(ImportOutcome.WRONG_SIZE, ModelCatalog.importStream(entry, dest3, ByteArrayInputStream(bigger)))
        assertFalse(dest3.exists())
    }

    @Test
    fun coreIdsFor_includesTaeForLowMemProfiles() {
        val top = HardwareProfiler.profileFor(16, vulkan = true, hexagon = false)
        val mid = HardwareProfiler.profileFor(12, vulkan = true, hexagon = false)
        val entry = HardwareProfiler.profileFor(8, vulkan = true, hexagon = false)
        val unsupported = HardwareProfiler.profileFor(6, vulkan = true, hexagon = false)

        assertEquals(listOf("dit_turbo", "text_encoder_q4", "vae", "tae"), ModelCatalog.coreIdsFor(top))
        assertEquals(listOf("dit_turbo", "text_encoder_q4", "vae", "tae"), ModelCatalog.coreIdsFor(mid))
        assertEquals(listOf("dit_turbo", "text_encoder_q3", "tae"), ModelCatalog.coreIdsFor(entry))
        assertTrue(ModelCatalog.coreIdsFor(unsupported).isEmpty())
    }
}
