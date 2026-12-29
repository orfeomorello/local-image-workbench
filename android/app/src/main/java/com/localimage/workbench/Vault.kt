package com.localimage.workbench

import android.content.Context
import android.os.Build
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.security.keystore.StrongBoxUnavailableException
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.KeyStore
import java.util.UUID
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Provider crittografico del Vault: Android Keystore in produzione, in-memory nei test JVM.
 * Ogni file ha una chiave AES-256-GCM dedicata: distruggere la chiave = crypto-shredding.
 */
interface VaultCrypto {
    fun getOrCreateKey(alias: String): SecretKey
    fun getKey(alias: String): SecretKey?
    fun deleteKey(alias: String): Boolean
    fun hasKey(alias: String): Boolean
}

/** Implementazione reale: chiavi AES-256-GCM non esportabili nel Android Keystore. */
class KeystoreVaultCrypto : VaultCrypto {
    private val keyStore: KeyStore = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }

    @Synchronized
    override fun getOrCreateKey(alias: String): SecretKey {
        (keyStore.getKey(alias, null) as? SecretKey)?.let { return it }
        fun buildKey(strongBox: Boolean): SecretKey {
            val gen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
            gen.init(
                KeyGenParameterSpec.Builder(
                    alias,
                    KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
                ).apply {
                    setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                    setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                    setKeySize(256)
                    setRandomizedEncryptionRequired(true)
                    if (strongBox) setIsStrongBoxBacked(true)
                }.build(),
            )
            return gen.generateKey()
        }
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            try {
                buildKey(strongBox = true)
            } catch (_: StrongBoxUnavailableException) {
                buildKey(strongBox = false)
            } catch (_: java.security.ProviderException) {
                buildKey(strongBox = false)
            }
        } else {
            buildKey(strongBox = false)
        }
    }

    override fun getKey(alias: String): SecretKey? = keyStore.getKey(alias, null) as? SecretKey
    override fun hasKey(alias: String): Boolean = keyStore.containsAlias(alias)

    @Synchronized
    override fun deleteKey(alias: String): Boolean {
        if (!keyStore.containsAlias(alias)) return false
        keyStore.deleteEntry(alias)
        return true
    }
}

data class VaultEntry(val id: String, val createdAt: Long, val expiresAt: Long)

/**
 * Vault privato cifrato: AES-256-GCM con chiave univoca per file nel Android Keystore.
 * Indice cifrato persistente (id, creazione, scadenza), crypto-shredding, sweep TTL.
 * Nessun metadato PNG (EXIF, prompt, tEXt/iTXt/zTXt/tIME) viene mai salvato.
 */
class Vault(
    private val dir: File,
    private val crypto: VaultCrypto,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    constructor(context: Context) : this(File(context.filesDir, "vault"), KeystoreVaultCrypto())

    private val indexFile = File(dir, "index.enc")
    private val entries = LinkedHashMap<String, VaultEntry>()

    init {
        dir.mkdirs()
        loadIndex()
        sweepExpired()
        cleanupOrphans()
    }

    private fun keyAlias(id: String) = "qwen21_vault_$id"
    private fun indexAlias() = "qwen21_vault_index"

    private fun encrypt(alias: String, plaintext: ByteArray): ByteArray {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, crypto.getOrCreateKey(alias))
        val ct = cipher.doFinal(plaintext)
        return cipher.iv + ct
    }

    private fun decrypt(alias: String, blob: ByteArray): ByteArray? {
        if (blob.size <= 12) return null
        val key = crypto.getKey(alias) ?: return null
        return try {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, blob.copyOfRange(0, 12)))
            cipher.doFinal(blob, 12, blob.size - 12)
        } catch (_: Exception) {
            null
        }
    }

    @Synchronized
    private fun loadIndex() {
        entries.clear()
        if (!indexFile.isFile) return
        val raw = runCatching { indexFile.readBytes() }.getOrNull() ?: return
        val plain = decrypt(indexAlias(), raw) ?: return
        try {
            String(plain, Charsets.UTF_8).lineSequence().forEach { line ->
                if (line.isBlank()) return@forEach
                val parts = line.split(',')
                when {
                    parts.size >= 3 -> {
                        val id = parts[0].trim()
                        val created = parts[1].trim().toLongOrNull() ?: 0L
                        val expires = parts[2].trim().toLongOrNull() ?: 0L
                        if (id.isNotEmpty()) entries[id] = VaultEntry(id, created, expires)
                    }
                    // Formato legacy: id,expiresAt
                    parts.size == 2 -> {
                        val id = parts[0].trim()
                        val expires = parts[1].trim().toLongOrNull() ?: 0L
                        if (id.isNotEmpty()) entries[id] = VaultEntry(id, expires, expires)
                    }
                }
            }
        } finally {
            plain.fill(0)
        }
    }

    @Synchronized
    private fun saveIndex() {
        val sb = StringBuilder()
        for (e in entries.values) {
            sb.append(e.id).append(',').append(e.createdAt).append(',').append(e.expiresAt).append('\n')
        }
        val plain = sb.toString().toByteArray(Charsets.UTF_8)
        val blob = encrypt(indexAlias(), plain)
        plain.fill(0)
        val tmp = File(dir, "index.enc.tmp")
        tmp.writeBytes(blob)
        try {
            Files.move(tmp.toPath(), indexFile.toPath(), StandardCopyOption.REPLACE_EXISTING)
        } catch (_: Exception) {
            indexFile.writeBytes(blob)
            tmp.delete()
        }
    }

    /** Elimina i file .enc non tracciati dall'indice cifrato (orfani). */
    @Synchronized
    private fun cleanupOrphans() {
        val known = HashSet<String>(entries.size * 2)
        entries.keys.forEach {
            known += "$it.enc"
            known += "$it.thumb.enc"
        }
        dir.listFiles()?.forEach { f ->
            if (f.name != indexFile.name && f.name != "index.enc.tmp" &&
                f.name.endsWith(".enc") && f.name !in known
            ) {
                f.delete()
            }
        }
    }

    private fun destroyLocked(id: String) {
        entries.remove(id)
        crypto.deleteKey(keyAlias(id))
        File(dir, "$id.enc").delete()
        File(dir, "$id.thumb.enc").delete()
    }

    /** Sweep TTL: elimina chiavi e ciphertext delle immagini scadute. Ritorna quante ne ha rimosse. */
    @Synchronized
    fun sweepExpired(): Int {
        val now = clock()
        val expired = entries.values.filter { it.expiresAt in 1L..now }.map { it.id }
        if (expired.isEmpty()) return 0
        expired.forEach { destroyLocked(it) }
        saveIndex()
        return expired.size
    }

    /** Cifra (dopo lo stripping dei metadati PNG) e salva nel Vault. ttlSeconds=0: nessuna scadenza. */
    @Synchronized
    fun save(png: ByteArray, ttlSeconds: Long = 0L, thumbnail: ByteArray? = null): String {
        val id = UUID.randomUUID().toString()
        val clean = stripPngMetadata(png)
        val blob = encrypt(keyAlias(id), clean)
        File(dir, "$id.enc").writeBytes(blob)
        if (thumbnail != null && thumbnail.isNotEmpty()) {
            val cleanThumb = stripPngMetadata(thumbnail)
            val thumbBlob = encrypt(keyAlias(id), cleanThumb)
            File(dir, "$id.thumb.enc").writeBytes(thumbBlob)
        }
        val now = clock()
        val expires = if (ttlSeconds > 0) now + ttlSeconds * 1000L else 0L
        entries[id] = VaultEntry(id, now, expires)
        saveIndex()
        return id
    }

    /** Decifra in RAM. Ritorna null se il file non esiste, la chiave e' stata distrutta o e' scaduto. */
    @Synchronized
    fun read(id: String): ByteArray? {
        sweepExpired()
        val f = File(dir, "$id.enc")
        if (!f.isFile) return null
        val raw = runCatching { f.readBytes() }.getOrNull() ?: return null
        return decrypt(keyAlias(id), raw)
    }

    /** Decifra la miniatura cifrata in RAM, se presente. */
    @Synchronized
    fun readThumbnail(id: String): ByteArray? {
        sweepExpired()
        val f = File(dir, "$id.thumb.enc")
        if (!f.isFile) return null
        val raw = runCatching { f.readBytes() }.getOrNull() ?: return null
        return decrypt(keyAlias(id), raw)
    }

    /** Distrugge la chiave nel Keystore e il ciphertext: crypto-shredding. */
    @Synchronized
    fun shred(id: String) {
        if (!entries.containsKey(id) && !File(dir, "$id.enc").exists()) {
            crypto.deleteKey(keyAlias(id))
            return
        }
        destroyLocked(id)
        saveIndex()
    }

    @Synchronized
    fun listEntries(): List<VaultEntry> {
        sweepExpired()
        return entries.values.sortedByDescending { it.createdAt }
    }

    @Synchronized
    fun hasExpiringEntries(): Boolean {
        sweepExpired()
        return entries.values.any { it.expiresAt > 0L }
    }

    @Synchronized
    fun list(): List<String> = listEntries().map { it.id }

    @Synchronized
    fun shredAll() {
        entries.keys.toList().forEach { destroyLocked(it) }
        dir.listFiles()?.forEach { f ->
            if (f.name.endsWith(".enc") && f.name != indexFile.name) f.delete()
        }
        entries.clear()
        crypto.deleteKey(indexAlias())
        indexFile.delete()
    }
}

/**
 * Rimuove tutti i chunk PNG ancillari (EXIF/eXIf, tEXt, iTXt, zTXt, tIME, ...) e conserva
 * solo IHDR, PLTE, IDAT, IEND, tRNS. I file non PNG vengono restituiti invariati.
 */
fun stripPngMetadata(data: ByteArray): ByteArray {
    val signature = byteArrayOf(-119, 80, 78, 71, 13, 10, 26, 10)
    if (data.size < 8 || !data.copyOfRange(0, 8).contentEquals(signature)) return data
    val keep = setOf("IHDR", "PLTE", "IDAT", "IEND", "tRNS")
    val out = ByteArrayOutputStream(data.size)
    out.write(data, 0, 8)
    var pos = 8
    while (pos + 12 <= data.size) {
        val len = ((data[pos].toInt() and 0xff) shl 24) or
            ((data[pos + 1].toInt() and 0xff) shl 16) or
            ((data[pos + 2].toInt() and 0xff) shl 8) or
            (data[pos + 3].toInt() and 0xff)
        if (len < 0) break
        val end = pos.toLong() + 12L + len.toLong()
        if (end > data.size) break
        val type = String(data, pos + 4, 4, Charsets.US_ASCII)
        if (type in keep) out.write(data, pos, (end - pos).toInt())
        pos = end.toInt()
    }
    return out.toByteArray()
}
