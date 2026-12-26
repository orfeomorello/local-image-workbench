package com.localimage.workbench

import android.content.Context
import android.net.Uri
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.InputStream
import java.io.RandomAccessFile
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest

enum class ModelGroup { TURBO, STANDARD, EDITOR, ADVANCED }

data class ModelEntry(
    val id: String,
    val filename: String,
    val size: Long,
    val sha256: String,
    val url: String,
    val label: String = id,
    val license: String = "Qwen Research License",
    val group: ModelGroup = ModelGroup.TURBO,
)

/** Esito di un download/import riprendibile. */
sealed class DownloadOutcome {
    object Ok : DownloadOutcome()
    object Cancelled : DownloadOutcome()
    data class Failed(val retry: Boolean, val reason: String) : DownloadOutcome()
}

enum class ImportOutcome { OK, CHECKSUM_MISMATCH, WRONG_SIZE, IO_ERROR }

object ModelCatalog {
    private const val RESERVE_BYTES = 2L * 1024L * 1024L * 1024L

    val ENTRIES = listOf(
        ModelEntry(
            id = "dit_turbo", filename = "qwen-image-2.1-turbo-Q4_K_M.gguf", size = 4199565120,
            sha256 = "8940E8B522AF886E0C0F5AFDDF720E82DD223CB9A43580B5F61C4D740452AC20",
            url = "https://huggingface.co/unsloth/Qwen-Image-2.1-Turbo-GGUF/resolve/main/qwen-image-2.1-turbo-Q4_K_M.gguf",
            label = "Image Generator · Turbo (4–8 steps)",
            group = ModelGroup.TURBO,
        ),
        ModelEntry(
            id = "text_encoder_q4", filename = "Qwen3VL-8B-Instruct-Q4_K_M.gguf", size = 5027784800,
            sha256 = "67D1659BFE71B89D50B45A4AD1A9E5B997E5BB16CE5DA66A6A6167ABD569E9E2",
            url = "https://huggingface.co/Qwen/Qwen3-VL-8B-Instruct-GGUF/resolve/main/Qwen3VL-8B-Instruct-Q4_K_M.gguf",
            label = "Prompt Reader · Q4 (12–16 GB RAM)",
            license = "Apache-2.0",
            group = ModelGroup.TURBO,
        ),
        ModelEntry(
            id = "text_encoder_q3", filename = "Qwen3-VL-8B-Instruct-Q3_K_M.gguf", size = 4124162912,
            sha256 = "44D2EB1ED1E96F8848A9B18C732A9E34467EA7110003C475C7B495174FB18C4C",
            url = "https://huggingface.co/unsloth/Qwen3-VL-8B-Instruct-GGUF/resolve/main/Qwen3-VL-8B-Instruct-Q3_K_M.gguf",
            label = "Prompt Reader · Q3 Compact (8 GB RAM)",
            license = "Apache-2.0",
            group = ModelGroup.TURBO,
        ),
        ModelEntry(
            id = "tae", filename = "taeqi2_1.safetensors", size = 30591264,
            sha256 = "6578B31CC5E336233A2C842EBA61B56425BBCAC97C7088705F7C7DB93291887E",
            url = "https://huggingface.co/madebyollin/taeqi2_1/resolve/main/taeqi2_1.safetensors",
            label = "Fast Image Decoder · TAEQI2.1",
            license = "MIT / Qwen Research License for derivative weights",
            group = ModelGroup.TURBO,
        ),
        ModelEntry(
            id = "dit_standard", filename = "qwen_image_2.1_Q4_K_M.gguf", size = 4189343904,
            sha256 = "DC956C958FBFA1D5C64EC316D7E865283D17D97A9EB332A4A74A4D63AFAAE9A5",
            url = "https://huggingface.co/leejet/Qwen-Image-2.1-GGUF/resolve/main/qwen_image_2.1-Q4_K_M.gguf",
            label = "Image Generator · Standard (20 steps)",
            group = ModelGroup.STANDARD,
        ),
        ModelEntry(
            id = "vae", filename = "qwen_image_2.1_vae_bf16.safetensors", size = 675509688,
            sha256 = "BB21F7473051E1AC368515DD3F2E15CD44D7A11748EE8823E1DDCA3E4876B7C9",
            url = "https://huggingface.co/Comfy-Org/Qwen-Image-2.1/resolve/main/vae/qwen_image_2.1_vae_bf16.safetensors",
            label = "High-Detail Image Decoder · VAE BF16 (RGBA)",
            group = ModelGroup.STANDARD,
        ),
        ModelEntry(
            id = "text_encoder_vision", filename = "mmproj-Qwen3VL-8B-Instruct-F16.gguf", size = 1159029824,
            sha256 = "CA524100EBF825C9A870DB1C580D03879E0DA0AB2541697E2458E64891CF9D38",
            url = "https://huggingface.co/Qwen/Qwen3-VL-8B-Instruct-GGUF/resolve/main/mmproj-Qwen3VL-8B-Instruct-F16.gguf",
            label = "Photo Vision Module · mmproj (Image Editor)",
            license = "Apache-2.0",
            group = ModelGroup.EDITOR,
        ),
        ModelEntry(
            id = "text_encoder_w4a8", filename = "qwen3vl_8b_w4a8.safetensors", size = 6312105364,
            sha256 = "7754425E55E7BEA2BFDE4DDE59A4CC236CB44E5EE9C215EA66EF8D47012824EB",
            url = "https://huggingface.co/Comfy-Org/Qwen-Image-2.1/resolve/main/text_encoders/qwen3vl_8b_w4a8.safetensors",
            label = "Prompt Reader · W4A8 safetensors (PC/Android unified)",
            group = ModelGroup.ADVANCED,
        ),
    )

    val CORE_IDS = listOf("dit_turbo", "text_encoder_q4", "vae", "tae")

    /** File essenziali per iniziare subito in modalità Turbo (3 file, tarati sulla RAM del telefono). */
    fun turboIdsFor(profile: HardwareProfile): List<String> = when (profile.tier) {
        Tier.TOP, Tier.MID -> listOf("dit_turbo", "text_encoder_q4", "tae")
        Tier.ENTRY -> listOf("dit_turbo", "text_encoder_q3", "tae")
        Tier.UNSUPPORTED -> emptyList()
    }

    /** File aggiuntivi per la modalità Standard (20 step, alta qualità e RGBA). */
    fun standardAddonIds(): List<String> = listOf("dit_standard", "vae")

    /** File aggiuntivo per l'Editor fotografico (visione immagini di riferimento). */
    fun editorAddonIds(): List<String> = listOf("text_encoder_vision")

    /** File di compatibilità avanzata / alternativi alla RAM rilevata. */
    fun advancedIdsFor(profile: HardwareProfile): List<String> = when (profile.tier) {
        Tier.ENTRY -> listOf("text_encoder_q4", "text_encoder_w4a8")
        else -> listOf("text_encoder_q3", "text_encoder_w4a8")
    }

    fun coreIdsFor(profile: HardwareProfile): List<String> = when (profile.tier) {
        Tier.TOP -> listOf("dit_turbo", "text_encoder_q4", "vae", "tae")
        Tier.MID -> listOf("dit_turbo", "text_encoder_q4", "vae", "tae")
        Tier.ENTRY -> listOf("dit_turbo", "text_encoder_q3", "tae")
        Tier.UNSUPPORTED -> emptyList()
    }

    /** Controllo veloce (senza SHA-256) dei file mancanti su disco per la modalità selezionata. */
    fun missingForGeneration(
        context: Context,
        profile: HardwareProfile,
        variant: String,
        forEditor: Boolean = false,
    ): List<ModelEntry> {
        if (profile.tier == Tier.UNSUPPORTED) return emptyList()
        val missing = mutableListOf<ModelEntry>()
        fun present(id: String): Boolean {
            val e = entry(id) ?: return false
            val f = path(context, e)
            return f.isFile && f.length() == e.size
        }

        val ditId = if (variant == InferenceService.VARIANT_STANDARD) "dit_standard" else "dit_turbo"
        if (!present(ditId)) entry(ditId)?.let { missing += it }

        val hasAnyTe = present("text_encoder_q4") || present("text_encoder_q3") || present("text_encoder_w4a8")
        if (!hasAnyTe) {
            val recTe = if (profile.tier == Tier.ENTRY) "text_encoder_q3" else "text_encoder_q4"
            entry(recTe)?.let { missing += it }
        }

        val hasAnyDecoder = present("tae") || present("vae")
        if (!hasAnyDecoder) {
            val recDec = if (variant == InferenceService.VARIANT_STANDARD) "vae" else "tae"
            entry(recDec)?.let { missing += it }
        }

        if (forEditor && !present("text_encoder_w4a8") && !present("text_encoder_vision")) {
            entry("text_encoder_vision")?.let { missing += it }
        }
        return missing
    }

    fun entry(id: String): ModelEntry? = ENTRIES.firstOrNull { it.id == id }

    fun modelsDir(context: Context): File =
        (context.getExternalFilesDir("models") ?: File(context.filesDir, "models")).apply { mkdirs() }

    fun path(context: Context, entry: ModelEntry): File = File(modelsDir(context), entry.filename)

    fun sha256(file: File): String {
        val md = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buf = ByteArray(1024 * 1024)
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                md.update(buf, 0, n)
            }
        }
        return md.digest().joinToString("") { "%02x".format(it) }.uppercase()
    }

    /** Verifica logica pura (JVM-testabile): dimensione esatta + SHA-256. */
    fun verifyFile(file: File, entry: ModelEntry): Boolean =
        file.isFile && file.length() == entry.size && sha256(file) == entry.sha256.uppercase()

    fun verify(context: Context, entry: ModelEntry): Boolean = verifyFile(path(context, entry), entry)

    /**
     * Offset di ripresa per HTTP Range: 0 se il file non esiste, e' vuoto o ha gia' una dimensione
     * >= attesa (in quel caso va riscaricato da capo perche' non valido).
     */
    fun resumeOffset(existingLength: Long, expectedSize: Long): Long =
        if (existingLength <= 0L || existingLength >= expectedSize) 0L else existingLength

    fun freeBytes(context: Context): Long = modelsDir(context).usableSpace

    /**
     * Download riprendibile (HTTP Range) con verifica SHA-256. Nessuna API Android: testabile su JVM.
     * - riprende dal byte salvato se il server risponde 206 Partial Content;
     * - se la connessione cade riapre con Range dal byte corrente;
     * - su SHA-256 errato elimina il file e ritorna Failed(retry=false).
     */
    fun downloadResumable(
        url: String,
        dest: File,
        expectedSize: Long,
        expectedSha256: String,
        onProgress: (done: Long, total: Long) -> Unit = { _, _ -> },
        isCancelled: () -> Boolean = { false },
    ): DownloadOutcome {
        val sha = expectedSha256.uppercase()
        if (dest.isFile && dest.length() == expectedSize && sha256(dest) == sha) return DownloadOutcome.Ok
        dest.parentFile?.mkdirs()
        var offset = resumeOffset(if (dest.exists()) dest.length() else 0L, expectedSize)
        if (offset == 0L && dest.exists()) dest.delete()

        var failures = 0
        while (offset < expectedSize) {
            if (isCancelled()) return DownloadOutcome.Cancelled
            if (failures > 3) return DownloadOutcome.Failed(true, "connessione interrotta")
            val free = dest.parentFile?.usableSpace ?: Long.MAX_VALUE
            if (free < (expectedSize - offset) + RESERVE_BYTES) {
                return DownloadOutcome.Failed(false, "spazio su disco insufficiente")
            }
            var attemptFailed = false
            var conn: HttpURLConnection? = null
            try {
                conn = (URL(url).openConnection() as HttpURLConnection).apply {
                    connectTimeout = 30_000
                    readTimeout = 60_000
                    if (offset > 0L) setRequestProperty("Range", "bytes=$offset-")
                }
                val code = conn.responseCode
                if (code != HttpURLConnection.HTTP_OK && code != HttpURLConnection.HTTP_PARTIAL) {
                    failures++
                    if (failures > 3) return DownloadOutcome.Failed(true, "HTTP $code")
                    continue
                }
                val partial = offset > 0L && code == HttpURLConnection.HTTP_PARTIAL
                RandomAccessFile(dest, "rw").use { raf ->
                    if (partial) {
                        raf.seek(offset)
                    } else {
                        raf.setLength(0)
                        offset = 0L
                        raf.seek(0)
                    }
                    val input = conn.inputStream
                    try {
                        val buf = ByteArray(1024 * 1024)
                        while (offset < expectedSize) {
                            if (isCancelled()) return DownloadOutcome.Cancelled
                            val n = try {
                                input.read(buf)
                            } catch (_: java.io.IOException) {
                                attemptFailed = true
                                break
                            }
                            if (n < 0) {
                                attemptFailed = true  // EOF prematuro: si riapre con Range
                                break
                            }
                            val writeN = minOf(n.toLong(), expectedSize - offset).toInt()
                            raf.write(buf, 0, writeN)
                            offset += writeN
                            failures = 0
                            onProgress(offset, expectedSize)
                            if (writeN < n) break
                        }
                    } finally {
                        runCatching { input.close() }
                    }
                }
            } catch (e: Exception) {
                attemptFailed = true
            } finally {
                runCatching { conn?.disconnect() }
            }
            if (attemptFailed) failures++
        }
        if (isCancelled()) return DownloadOutcome.Cancelled
        if (dest.length() != expectedSize || sha256(dest) != sha) {
            dest.delete()
            return DownloadOutcome.Failed(false, "SHA-256 non corrispondente")
        }
        return DownloadOutcome.Ok
    }

    /** Import offline da SAF/stream con verifica SHA-256 (copia su .part e rinomina solo se valido). */
    fun importStream(
        entry: ModelEntry,
        dest: File,
        input: InputStream,
        onProgress: (done: Long, total: Long) -> Unit = { _, _ -> },
    ): ImportOutcome {
        dest.parentFile?.mkdirs()
        val part = File(dest.parentFile, dest.name + ".part")
        try {
            input.use { ins ->
                part.outputStream().use { out ->
                    val buf = ByteArray(1024 * 1024)
                    var total = 0L
                    while (true) {
                        val n = ins.read(buf)
                        if (n < 0) break
                        total += n
                        if (total > entry.size) {
                            part.delete()
                            return ImportOutcome.WRONG_SIZE
                        }
                        out.write(buf, 0, n)
                        onProgress(total, entry.size)
                    }
                }
            }
            if (part.length() != entry.size) {
                part.delete()
                return ImportOutcome.WRONG_SIZE
            }
            if (sha256(part) != entry.sha256.uppercase()) {
                part.delete()
                return ImportOutcome.CHECKSUM_MISMATCH
            }
            if (dest.exists()) dest.delete()
            if (!part.renameTo(dest)) {
                part.delete()
                return ImportOutcome.IO_ERROR
            }
            return ImportOutcome.OK
        } catch (_: Exception) {
            part.delete()
            return ImportOutcome.IO_ERROR
        }
    }
}

/** Downloader WorkManager: solo se la licenza e' accettata; Wi-Fi di default; pausa/riprendi via Range. */
class DownloadWorker(ctx: Context, params: WorkerParameters) : CoroutineWorker(ctx, params) {
    override suspend fun doWork(): Result = coroutineScope {
        val entry = ModelCatalog.entry(inputData.getString("model_id") ?: "") ?: return@coroutineScope Result.failure()
        if (!Settings(applicationContext).licenseAccepted) return@coroutineScope Result.failure()
        val dest = ModelCatalog.path(applicationContext, entry)
        // setProgress e' suspend: onProgress (bloccante) gli passa i valori con un Channel.
        val progress = Channel<Int>(Channel.CONFLATED)
        val reporter = launch {
            for (pct in progress) {
                setProgress(workDataOf("progress" to pct))
            }
        }
        return@coroutineScope try {
            val outcome = withContext(Dispatchers.IO) {
                var lastPct = -1
                ModelCatalog.downloadResumable(
                    url = entry.url,
                    dest = dest,
                    expectedSize = entry.size,
                    expectedSha256 = entry.sha256,
                    onProgress = { done, total ->
                        val pct = if (total > 0) (done * 100 / total).toInt() else 0
                        if (pct != lastPct) {
                            lastPct = pct
                            progress.trySend(pct)
                        }
                    },
                    isCancelled = { isStopped },
                )
            }
            when (outcome) {
                DownloadOutcome.Ok -> Result.success()
                DownloadOutcome.Cancelled -> Result.retry()
                is DownloadOutcome.Failed ->
                    if (outcome.retry) Result.retry() else Result.failure(workDataOf("error" to outcome.reason))
            }
        } finally {
            progress.close()
            reporter.cancel()
        }
    }
}

/** Controllo dei download dal lato UI (WorkManager): avvio, pausa, ripresa, annullamento, import SAF. */
object ModelManager {
    private fun workName(id: String) = "download_$id"

    /** Avvia i download richiesti. Ritorna false se licenza non accettata o Airgap attivo. */
    fun enqueue(context: Context, ids: List<String>, wifiOnly: Boolean, licenseAccepted: Boolean): Boolean {
        if (!licenseAccepted || Settings(context).airgap) return false
        val netType = if (wifiOnly) NetworkType.UNMETERED else NetworkType.CONNECTED
        val wm = WorkManager.getInstance(context)
        ids.filter { ModelCatalog.entry(it) != null }.forEach { id ->
            val req = OneTimeWorkRequestBuilder<DownloadWorker>()
                .setConstraints(Constraints.Builder().setRequiredNetworkType(netType).build())
                .setInputData(workDataOf("model_id" to id))
                .build()
            wm.enqueueUniqueWork(workName(id), ExistingWorkPolicy.KEEP, req)
        }
        return true
    }

    /** Pausa: annulla il lavoro WorkManager conservando il file parziale (la ripresa usa HTTP Range). */
    fun pause(context: Context, id: String) {
        WorkManager.getInstance(context).cancelUniqueWork(workName(id))
    }

    /** Annulla: ferma il download e rimuove il file parziale. */
    fun cancel(context: Context, id: String) {
        WorkManager.getInstance(context).cancelUniqueWork(workName(id))
        val entry = ModelCatalog.entry(id) ?: return
        val dest = ModelCatalog.path(context, entry)
        if (dest.isFile && !ModelCatalog.verifyFile(dest, entry)) dest.delete()
    }

    /** Import offline via SAF (OpenDocument): copia su file privato dell'app e verifica SHA-256. */
    suspend fun importOffline(context: Context, id: String, uri: Uri): ImportOutcome = withContext(Dispatchers.IO) {
        val entry = ModelCatalog.entry(id) ?: return@withContext ImportOutcome.IO_ERROR
        val dest = ModelCatalog.path(context, entry)
        try {
            val input = context.contentResolver.openInputStream(uri)
                ?: return@withContext ImportOutcome.IO_ERROR
            ModelCatalog.importStream(entry, dest, input)
        } catch (_: Exception) {
            ImportOutcome.IO_ERROR
        }
    }

    fun verifyNow(context: Context, entry: ModelEntry): Boolean = ModelCatalog.verify(context, entry)

    /** Elimina un modello scaricato o parziale dal disco privato dell'app. */
    fun delete(context: Context, id: String): Boolean {
        WorkManager.getInstance(context).cancelUniqueWork(workName(id))
        val entry = ModelCatalog.entry(id) ?: return false
        val dest = ModelCatalog.path(context, entry)
        val part = File(dest.parentFile, dest.name + ".part")
        var removed = false
        if (dest.isFile && dest.delete()) removed = true
        if (part.isFile && part.delete()) removed = true
        return removed
    }
}
