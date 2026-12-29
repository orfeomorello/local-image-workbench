package com.localimage.workbench

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/** Provider crittografico in-memory per i test JVM (stesso formato iv+ciphertext del Keystore). */
private class InMemoryVaultCrypto : VaultCrypto {
    private val keys = LinkedHashMap<String, SecretKey>()

    override fun getOrCreateKey(alias: String): SecretKey = keys.getOrPut(alias) {
        val raw = ByteArray(32).also { SecureRandom().nextBytes(it) }
        SecretKeySpec(raw, "AES")
    }

    override fun getKey(alias: String): SecretKey? = keys[alias]
    override fun deleteKey(alias: String): Boolean = keys.remove(alias) != null
    override fun hasKey(alias: String): Boolean = keys.containsKey(alias)
    fun keyCount(): Int = keys.size
}

class VaultTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private val pngSignature = byteArrayOf(-119, 80, 78, 71, 13, 10, 26, 10)

    private fun chunk(type: String, data: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(ByteBuffer.allocate(4).putInt(data.size).array())
        out.write(type.toByteArray(Charsets.US_ASCII))
        out.write(data)
        out.write(byteArrayOf(0, 0, 0, 0)) // CRC fittizio: lo stripping non lo ricalcola
        return out.toByteArray()
    }

    private fun pngWithMetadata(suffix: String = "segreto"): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(pngSignature)
        out.write(chunk("IHDR", ByteArray(13) { it.toByte() }))
        out.write(chunk("tEXt", "prompt=$suffix".toByteArray(Charsets.UTF_8)))
        out.write(chunk("iTXt", "XML:com.adobe.xmp".toByteArray(Charsets.UTF_8)))
        out.write(chunk("zTXt", "comment=$suffix".toByteArray(Charsets.UTF_8)))
        out.write(chunk("eXIf", byteArrayOf(1, 2, 3, 4)))
        out.write(chunk("tIME", ByteArray(7) { 1 }))
        out.write(chunk("tRNS", byteArrayOf(0)))
        out.write(chunk("IDAT", byteArrayOf(9, 8, 7, 6, 5, 4, 3, 2)))
        out.write(chunk("IEND", ByteArray(0)))
        return out.toByteArray()
    }

    private fun containsBytes(haystack: ByteArray, needle: ByteArray): Boolean {
        outer@ for (i in 0..haystack.size - needle.size) {
            for (j in needle.indices) if (haystack[i + j] != needle[j]) continue@outer
            return true
        }
        return false
    }

    // ------------------------------------------------------------------ stripPngMetadata

    @Test
    fun stripPngMetadata_removesAllAncillaryChunks() {
        val clean = stripPngMetadata(pngWithMetadata())
        assertTrue(clean.copyOfRange(0, 8).contentEquals(pngSignature))
        val ascii = String(clean, Charsets.ISO_8859_1)
        assertTrue(ascii.contains("IHDR"))
        assertTrue(ascii.contains("IDAT"))
        assertTrue(ascii.contains("IEND"))
        assertTrue(ascii.contains("tRNS"))
        assertFalse(ascii.contains("tEXt"))
        assertFalse(ascii.contains("iTXt"))
        assertFalse(ascii.contains("zTXt"))
        assertFalse(ascii.contains("eXIf"))
        assertFalse(ascii.contains("tIME"))
        assertFalse(containsBytes(clean, "segreto".toByteArray()))
        assertFalse(containsBytes(clean, "prompt=".toByteArray()))
    }

    @Test
    fun stripPngMetadata_leavesNonPngUntouched() {
        val jpeg = byteArrayOf(-1, -40, -1, -32, 1, 2, 3, 4, 5)
        assertArrayEquals(jpeg, stripPngMetadata(jpeg))
        val empty = ByteArray(0)
        assertArrayEquals(empty, stripPngMetadata(empty))
    }

    @Test
    fun stripPngMetadata_handlesTruncatedChunk() {
        val full = pngWithMetadata()
        val truncated = full.copyOfRange(0, full.size - 6) // ultimo chunk incompleto
        val clean = stripPngMetadata(truncated)
        assertTrue(clean.size >= 8)
        assertFalse(containsBytes(clean, "segreto".toByteArray()))
    }

    // ------------------------------------------------------------------ Vault

    private fun newVault(
        crypto: VaultCrypto,
        dir: File = File(tmp.root, "vault"),
        clock: () -> Long = System::currentTimeMillis,
    ) = Vault(dir, crypto, clock)

    @Test
    fun saveAndRead_roundTripWithMetadataStripped() {
        val dir = File(tmp.root, "vault")
        val crypto = InMemoryVaultCrypto()
        val vault = newVault(crypto) { 1_000_000L }
        val id = vault.save(pngWithMetadata())

        assertTrue(vault.list().contains(id))
        assertTrue(crypto.hasKey("qwen21_vault_$id"))
        val file = File(dir, "$id.enc")
        assertTrue(file.isFile)
        // Il ciphertext su disco non deve contenere ne' il prompt ne' chunk in chiaro.
        val raw = file.readBytes()
        assertFalse(containsBytes(raw, "segreto".toByteArray()))
        assertFalse(containsBytes(raw, "IDAT".toByteArray()))

        val decrypted = vault.read(id)
        assertNotNull(decrypted)
        assertArrayEquals(stripPngMetadata(pngWithMetadata()), decrypted)
        assertFalse(containsBytes(decrypted!!, "segreto".toByteArray()))
        assertTrue(containsBytes(decrypted, "IDAT".toByteArray()))
    }

    @Test
    fun save_returnsEntryWithCreationAndNoExpiry() {
        val vault = newVault(InMemoryVaultCrypto()) { 5_000L }
        val id = vault.save(pngWithMetadata())
        val entries = vault.listEntries()
        assertEquals(1, entries.size)
        val e = entries[0]
        assertEquals(id, e.id)
        assertEquals(5_000L, e.createdAt)
        assertEquals(0L, e.expiresAt)
    }

    @Test
    fun shred_deletesKeyAndCiphertext() {
        val dir = File(tmp.root, "vault")
        val crypto = InMemoryVaultCrypto()
        val vault = newVault(crypto)
        val id = vault.save(pngWithMetadata())
        val file = File(dir, "$id.enc")
        assertTrue(file.isFile)
        assertTrue(crypto.hasKey("qwen21_vault_$id"))

        vault.shred(id)

        assertNull(vault.read(id))
        assertFalse(vault.list().contains(id))
        assertFalse(crypto.hasKey("qwen21_vault_$id"))
        assertFalse(file.exists())
    }

    @Test
    fun shred_unknownId_isNoOp() {
        val crypto = InMemoryVaultCrypto()
        val vault = newVault(crypto)
        vault.shred("non-esiste")
        assertTrue(vault.list().isEmpty())
        assertEquals(0, crypto.keyCount())
    }

    @Test
    fun ttlImage_isReadableBeforeExpiryAndRemovedAfter() {
        val dir = File(tmp.root, "vault")
        val crypto = InMemoryVaultCrypto()
        var now = 1_000_000L
        val vault = newVault(crypto) { now }

        val id = vault.save(pngWithMetadata(), ttlSeconds = 60)
        val entry = vault.listEntries().single()
        assertEquals(now, entry.createdAt)
        assertEquals(now + 60_000L, entry.expiresAt)

        now += 59_000L
        assertNotNull(vault.read(id))
        assertTrue(vault.list().contains(id))

        now += 2_000L
        assertTrue(vault.list().isEmpty())
        assertNull(vault.read(id))
        assertFalse(File(dir, "$id.enc").exists())
        assertFalse(crypto.hasKey("qwen21_vault_$id"))
    }

    @Test
    fun ttlImage_sweepExpiredReturnsRemovedCount() {
        var now = 100L
        val crypto = InMemoryVaultCrypto()
        val vault = newVault(crypto) { now }
        vault.save(pngWithMetadata(), ttlSeconds = 10)
        vault.save(pngWithMetadata())                 // senza scadenza
        val before = vault.sweepExpired()
        now += 20_000L
        assertEquals(0, before)
        // listEntries() fa lo sweep e rimuove la scaduta
        assertEquals(1, vault.listEntries().size)
        assertFalse(crypto.hasKey("qwen21_vault_index") && crypto.keyCount() == 0)
        // la chiave della scaduta e' stata distrutta; resta quella del file senza scadenza + indice
        assertEquals(2, crypto.keyCount())
    }

    @Test
    fun index_isPersistedEncryptedAndReloaded() {
        val dir = File(tmp.root, "vault")
        val crypto = InMemoryVaultCrypto()
        var now = 10_000L
        val vault1 = newVault(crypto) { now }
        val id1 = vault1.save(pngWithMetadata("uno"), ttlSeconds = 0)
        now += 1000
        val id2 = vault1.save(pngWithMetadata("due"), ttlSeconds = 3600)

        // L'indice su disco e' cifrato: non contiene gli id in chiaro.
        val indexRaw = File(dir, "index.enc").readBytes()
        assertFalse(containsBytes(indexRaw, id1.toByteArray()))
        assertFalse(containsBytes(indexRaw, id2.toByteArray()))

        // Nuova istanza (riavvio app) con lo stesso storage e le stesse chiavi: indice ricaricato.
        val vault2 = newVault(crypto) { now }
        val ids = vault2.list()
        assertEquals(setOf(id1, id2), ids.toSet())
        val e2 = vault2.listEntries().first { it.id == id2 }
        assertEquals(now, e2.createdAt)
        assertEquals(now + 3_600_000L, e2.expiresAt)
        assertNotNull(vault2.read(id1))
        assertNotNull(vault2.read(id2))
        assertTrue(String(vault2.read(id2)!!, Charsets.ISO_8859_1).contains("IDAT"))
    }

    @Test
    fun index_ttlExpiryIsAppliedOnReloadAfterAppRestart() {
        val dir = File(tmp.root, "vault")
        val crypto = InMemoryVaultCrypto()
        var now = 10_000L
        val vault1 = newVault(crypto) { now }
        val shortId = vault1.save(pngWithMetadata(), ttlSeconds = 30)
        val longId = vault1.save(pngWithMetadata(), ttlSeconds = 300)

        // L'app viene chiusa; il tempo passa e il job WorkManager/riapertura ricrea il Vault.
        now += 60_000L
        val vault2 = newVault(crypto) { now }
        assertFalse(vault2.list().contains(shortId))
        assertTrue(vault2.list().contains(longId))
        assertFalse(File(dir, "$shortId.enc").exists())
        assertFalse(crypto.hasKey("qwen21_vault_$shortId"))
        assertNotNull(vault2.read(longId))
    }

    @Test
    fun index_supportsLegacyTwoColumnFormat() {
        val dir = File(tmp.root, "vault").apply { mkdirs() }
        val crypto = InMemoryVaultCrypto()
        val vault = newVault(crypto) { 100L }
        val id = vault.save(pngWithMetadata())
        // Riscrive l'indice nel vecchio formato "id,expiresAt" cifrato con la chiave indice.
        val legacyPlain = "$id,0\n".toByteArray(Charsets.UTF_8)
        val key = crypto.getOrCreateKey("qwen21_vault_index")
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key)
        File(dir, "index.enc").writeBytes(cipher.iv + cipher.doFinal(legacyPlain))

        val reloaded = newVault(crypto) { 200L }
        assertEquals(listOf(id), reloaded.list())
        assertNotNull(reloaded.read(id))
    }

    @Test
    fun orphanFiles_areRemovedOnInit() {
        val dir = File(tmp.root, "vault").apply { mkdirs() }
        val orphan = File(dir, "orfano.enc").apply { writeBytes(byteArrayOf(1, 2, 3)) }
        val stray = File(dir, "altro.bin").apply { writeBytes(byteArrayOf(1)) }
        val crypto = InMemoryVaultCrypto()
        val vault = newVault(crypto)
        vault.save(pngWithMetadata())
        assertFalse(orphan.exists())
        assertTrue(stray.exists())
        assertEquals(1, vault.list().size)
    }

    @Test
    fun tamperedCiphertext_failsAuthentication() {
        val dir = File(tmp.root, "vault")
        val crypto = InMemoryVaultCrypto()
        val vault = newVault(crypto)
        val id = vault.save(pngWithMetadata())
        val file = File(dir, "$id.enc")
        val raw = file.readBytes()
        raw[raw.size - 1] = (raw[raw.size - 1].toInt() xor 0x01).toByte()
        file.writeBytes(raw)
        assertNull(vault.read(id))
    }

    @Test
    fun missingKey_returnsNull() {
        val crypto = InMemoryVaultCrypto()
        val vault = newVault(crypto)
        val id = vault.save(pngWithMetadata())
        crypto.deleteKey("qwen21_vault_$id")
        assertNull(vault.read(id))
        assertNotEquals(0, File(tmp.root, "vault/$id.enc").length())
    }

    @Test
    fun shredAll_destroysEverythingIncludingIndexKey() {
        val dir = File(tmp.root, "vault")
        val crypto = InMemoryVaultCrypto()
        val vault = newVault(crypto)
        val id1 = vault.save(pngWithMetadata())
        val id2 = vault.save(pngWithMetadata())
        assertTrue(crypto.hasKey("qwen21_vault_index"))

        vault.shredAll()

        assertTrue(vault.list().isEmpty())
        assertNull(vault.read(id1))
        assertNull(vault.read(id2))
        assertFalse(File(dir, "$id1.enc").exists())
        assertFalse(File(dir, "$id2.enc").exists())
        assertFalse(File(dir, "index.enc").exists())
        assertFalse(crypto.hasKey("qwen21_vault_index"))
        assertEquals(0, crypto.keyCount())
        // Anche una nuova istanza parte vuota.
        assertTrue(newVault(crypto).list().isEmpty())
    }

    @Test
    fun encryptedThumbnail_savedReadAndShreddedWithEntry() {
        val dir = File(tmp.root, "vault")
        val crypto = InMemoryVaultCrypto()
        val vault = newVault(crypto)
        val thumb = pngWithMetadata()
        val id = vault.save(pngWithMetadata(), ttlSeconds = 0L, thumbnail = thumb)

        val thumbFile = File(dir, "$id.thumb.enc")
        assertTrue(thumbFile.isFile)
        assertArrayEquals(stripPngMetadata(thumb), vault.readThumbnail(id))

        vault.shred(id)
        assertFalse(thumbFile.exists())
        assertNull(vault.readThumbnail(id))
    }

    @Test
    fun hasExpiringEntries_tracksTimedEntriesOnly() {
        var now = 1_000_000L
        val crypto = InMemoryVaultCrypto()
        val vault = newVault(crypto) { now }
        assertFalse(vault.hasExpiringEntries())

        val permanentId = vault.save(pngWithMetadata(), ttlSeconds = 0L)
        assertFalse(vault.hasExpiringEntries())

        val timedId = vault.save(pngWithMetadata(), ttlSeconds = 30L)
        assertTrue(vault.hasExpiringEntries())

        now += 31_000L
        assertFalse(vault.hasExpiringEntries())
        assertEquals(listOf(permanentId), vault.list())

        val timedId2 = vault.save(pngWithMetadata(), ttlSeconds = 60L)
        assertTrue(vault.hasExpiringEntries())
        vault.shred(timedId2)
        assertFalse(vault.hasExpiringEntries())
    }
}
