package com.localimage.workbench

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class HardwareProfilerTest {
    @Test
    fun topProfile_for16Gb() {
        val p = HardwareProfiler.profileFor(16, vulkan = true, hexagon = true, threads = 6)
        assertEquals(Tier.TOP, p.tier)
        assertEquals("Top", p.name)
        assertEquals(384, p.resolution)
        assertEquals(4, p.steps)
        assertTrue(p.vaeTiling)
        assertFalse(p.lowMem)
        assertTrue(p.vulkan)
        assertTrue(p.hexagon)
        assertEquals(6, p.threads)
        assertEquals(HardwareProfiler.TURBO_DIT, p.ditFile)
        assertEquals(HardwareProfiler.STANDARD_DIT, p.ditStandardFile)
        assertEquals(HardwareProfiler.TEXT_ENCODER_Q4, p.textEncoderFile)
        assertEquals(HardwareProfiler.TEXT_ENCODER_VISION, p.visionEncoderFile)
        assertEquals("q8_0", p.prefixCacheMode)
        assertEquals(HardwareProfiler.FULL_VAE, p.vaeFile)
        assertEquals(HardwareProfiler.TAE, p.taeFile)
        assertNull(p.warning)
    }

    @Test
    fun midProfile_for12GbUsesTilingAndLowMem() {
        val p = HardwareProfiler.profileFor(12, vulkan = true, hexagon = false, threads = 4)
        assertEquals(Tier.MID, p.tier)
        assertEquals("Medio", p.name)
        assertEquals(320, p.resolution)
        assertEquals(4, p.steps)
        assertTrue(p.vaeTiling)
        assertTrue(p.lowMem)
        assertEquals(HardwareProfiler.TURBO_DIT, p.ditFile)
        assertEquals(HardwareProfiler.TEXT_ENCODER_Q4, p.textEncoderFile)
        assertEquals(HardwareProfiler.TEXT_ENCODER_VISION, p.visionEncoderFile)
        assertEquals("q4_0", p.prefixCacheMode)
        assertEquals(HardwareProfiler.TAE, p.taeFile)
        assertFalse(p.hexagon)
    }

    @Test
    fun entryProfile_for8GbUsesStandardDitAndTae() {
        val p = HardwareProfiler.profileFor(8, vulkan = false, hexagon = false, threads = 2)
        assertEquals(Tier.ENTRY, p.tier)
        assertEquals("Entry", p.name)
        assertEquals(256, p.resolution)
        assertEquals(4, p.steps)
        assertTrue(p.vaeTiling)
        assertTrue(p.lowMem)
        assertEquals(HardwareProfiler.TURBO_DIT, p.ditFile)
        assertEquals(HardwareProfiler.TEXT_ENCODER_Q3, p.textEncoderFile)
        assertEquals(HardwareProfiler.TEXT_ENCODER_VISION, p.visionEncoderFile)
        assertEquals("off", p.prefixCacheMode)
        assertEquals(HardwareProfiler.TAE, p.vaeFile)
        assertNotNull(p.warning)
    }

    @Test
    fun unsupportedProfile_below8Gb() {
        val p = HardwareProfiler.profileFor(6, vulkan = true, hexagon = true, threads = 8)
        assertEquals(Tier.UNSUPPORTED, p.tier)
        assertEquals("Non supportato", p.name)
        assertEquals("", p.ditFile)
        assertNotNull(p.warning)
    }

    @Test
    fun tierBoundaries() {
        assertEquals(Tier.TOP, HardwareProfiler.profileFor(16, true, false).tier)
        assertEquals(Tier.MID, HardwareProfiler.profileFor(15, true, false).tier)
        assertEquals(Tier.MID, HardwareProfiler.profileFor(12, true, false).tier)
        assertEquals(Tier.ENTRY, HardwareProfiler.profileFor(11, true, false).tier)
        assertEquals(Tier.ENTRY, HardwareProfiler.profileFor(8, true, false).tier)
        assertEquals(Tier.UNSUPPORTED, HardwareProfiler.profileFor(7, true, false).tier)
    }

    @Test
    fun downgradeChain_topToMidToEntryToEntry256ThenNull() {
        val top = HardwareProfiler.profileFor(16, true, true, 6)

        val mid = HardwareProfiler.downgrade(top)
        assertNotNull(mid)
        assertEquals(Tier.MID, mid!!.tier)
        assertEquals(320, mid.resolution)
        assertEquals(4, mid.steps)
        assertTrue(mid.vaeTiling)
        assertTrue(mid.lowMem)
        assertEquals(6, mid.threads)
        assertEquals(16, mid.ramGb)

        val entry = HardwareProfiler.downgrade(mid)
        assertNotNull(entry)
        assertEquals(Tier.ENTRY, entry!!.tier)
        assertEquals(256, entry.resolution)
        assertEquals(HardwareProfiler.TAE, entry.vaeFile)
        assertTrue(entry.lowMem)

        assertNull(HardwareProfiler.downgrade(entry))
        assertNull(HardwareProfiler.downgrade(HardwareProfiler.profileFor(6, true, false)))
    }

    @Test
    fun downgraded_appliesMultipleTimes() {
        val top = HardwareProfiler.profileFor(16, true, false, 4)
        val p = HardwareProfiler.downgraded(top, 2)
        assertEquals(Tier.ENTRY, p.tier)
        assertEquals(256, p.resolution)
        val p9 = HardwareProfiler.downgraded(top, 9)
        assertEquals(256, p9.resolution)
    }

    @Test
    fun applyOverrideChain_downgradesAndNeverUpgrades() {
        val top = HardwareProfiler.profileFor(16, true, false, 4)
        assertEquals(Tier.MID, HardwareProfiler.applyOverrideChain(top, "Medio").tier)
        val e256 = HardwareProfiler.applyOverrideChain(top, HardwareProfile.OVERRIDE_ENTRY_256)
        assertEquals(Tier.ENTRY, e256.tier)
        assertEquals(256, e256.resolution)

        val entry = HardwareProfiler.profileFor(8, true, false, 4)
        // Un override "piu' alto" del profilo reale non deve migliorare il profilo.
        val notUpgraded = HardwareProfiler.applyOverrideChain(entry, "Top")
        assertEquals(Tier.ENTRY, notUpgraded.tier)
        val notUpgradedMid = HardwareProfiler.applyOverrideChain(entry, "Medio")
        assertEquals(Tier.ENTRY, notUpgradedMid.tier)
        // Override null = profilo rilevato invariato.
        assertEquals(top, HardwareProfiler.applyOverrideChain(top, null))
        // Override sconosciuto ignorato.
        assertEquals(top, HardwareProfiler.applyOverrideChain(top, "Boh"))
    }

    @Test
    fun overrideLabelsRoundTrip() {
        val top = HardwareProfiler.profileFor(16, true, false, 4)
        assertNull(top.overrideLabel)
        assertEquals("Medio", HardwareProfiler.downgrade(top)!!.overrideLabel)
        assertEquals(HardwareProfile.OVERRIDE_ENTRY_256, HardwareProfiler.downgrade(HardwareProfiler.downgrade(top)!!)!!.overrideLabel)
        val min = HardwareProfiler.profileFor(8, true, false, 4).copy(resolution = 256)
        assertEquals("Entry256", min.overrideLabel)
    }

    @Test
    fun thermalThreadReduction() {
        val p = HardwareProfiler.profileFor(16, true, false, 6)
        assertEquals(6, HardwareProfiler.threadsForThermal(p, 0))
        assertEquals(6, HardwareProfiler.threadsForThermal(p, 2))
        assertEquals(3, HardwareProfiler.threadsForThermal(p, 3))   // THERMAL_STATUS_SEVERE
        assertEquals(1, HardwareProfiler.threadsForThermal(p, 4))   // THERMAL_STATUS_CRITICAL
        assertEquals(1, HardwareProfiler.threadsForThermal(p, 6))
        val reduced = HardwareProfiler.withThreads(p, 2)
        assertEquals(2, reduced.threads)
        // Non puo' aumentare oltre i thread correnti.
        assertEquals(2, HardwareProfiler.withThreads(reduced, 8).threads)
        assertEquals(1, HardwareProfiler.withThreads(p, 0).threads)
    }

    @Test
    fun backendChain_prefersHexagonThenVulkanThenCpu() {
        val (c1, n1) = BackendChain.plan(
            hexagonProbe = "hexagon_ok|HTP0|Qualcomm Hexagon HTP0",
            vulkanProbe = "vulkan_ok|Adreno 750|8192|6144|fp16=1",
            threads = 6,
        )
        assertEquals(listOf("hexagon", "vulkan", "cpu"), c1.map { it.id })
        assertTrue(n1.isEmpty())

        val (c2, n2) = BackendChain.plan(
            hexagonProbe = "hexagon_fallback|Hexagon SDK non incluso nella build",
            vulkanProbe = "vulkan_ok|Mali-G720|8192|5120|fp16=1",
            threads = 4,
        )
        assertEquals(listOf("vulkan", "cpu"), c2.map { it.id })
        assertTrue(n2.any { it.contains("NPU:") })

        val (c3, n3) = BackendChain.plan(
            hexagonProbe = "hexagon_fallback|FastRPC CDSP non disponibile",
            vulkanProbe = "vulkan_fallback|16-bit storage non supportato",
            threads = 4,
        )
        assertEquals(listOf("cpu"), c3.map { it.id })
        assertEquals(2, n3.size)

        val (c4, n4) = BackendChain.plan(
            hexagonProbe = "hexagon_ok|HTP0|Qualcomm Hexagon HTP0",
            vulkanProbe = "vulkan_ok|Adreno 750|8192|6144|fp16=1",
            threads = 6,
            forceCpu = true,
        )
        assertEquals(listOf("cpu"), c4.map { it.id })
        assertTrue(n4.any { it.contains("CPU safe mode") })
    }

    @Test
    fun nominalRamGb_handlesAndroidKernelCarveouts() {
        val gb = 1024L * 1024L * 1024L
        assertEquals(24, HardwareProfiler.nominalRamGb((22.5 * gb).toLong()))
        assertEquals(16, HardwareProfiler.nominalRamGb((15.1 * gb).toLong()))
        assertEquals(12, HardwareProfiler.nominalRamGb((11.1 * gb).toLong()))
        assertEquals(8, HardwareProfiler.nominalRamGb((7.3 * gb).toLong()))
        assertEquals(5, HardwareProfiler.nominalRamGb((5.5 * gb).toLong()))
    }

    @Test
    fun memoryBudgetsGib_staysConservativeForAndroidLmkd() {
        val (vram12, ram12) = HardwareProfiler.memoryBudgetsGib(6800L)
        assertTrue("vram=$vram12", vram12 in 1.2f..1.8f)
        assertTrue("ram=$ram12", ram12 in 2.0f..2.8f)

        val (vramLow, ramLow) = HardwareProfiler.memoryBudgetsGib(2800L)
        assertEquals(0.85f, vramLow, 0.01f)
        assertEquals(1.10f, ramLow, 0.01f)

        val (vramHigh, ramHigh) = HardwareProfiler.memoryBudgetsGib(12000L)
        assertEquals(2.50f, vramHigh, 0.01f)
        assertEquals(4.00f, ramHigh, 0.01f)
    }

    @Test
    fun processHealth_decodesCommonPosixSignals() {
        assertEquals("SIGSEGV", ProcessHealth.decodeSignal(11))
        assertEquals("SIGABRT", ProcessHealth.decodeSignal(6))
        assertEquals("SIGKILL", ProcessHealth.decodeSignal(9))
        assertEquals("SIGSYS", ProcessHealth.decodeSignal(31))
        assertEquals("SIG(42)", ProcessHealth.decodeSignal(42))
    }

    @Test
    fun processHealth_extractsTombstoneLibraryAndSymbol() {
        val fakeProto = (
            "\u0000\u000a\u0020/system/lib64/libc.so\u0000\u0012" +
                "/vendor/lib64/hw/vulkan.adreno.so\u0000\u001a" +
                "ggml_vk_create_buffer\u0000"
            ).toByteArray(Charsets.UTF_8)
        assertEquals("vulkan.adreno.so · ggml_vk_create_buffer", ProcessHealth.extractCrashHint(fakeProto))

        val engineOnly = "\u0000/data/app/lib/arm64/libstable-diffusion.so\u0000".toByteArray(Charsets.UTF_8)
        assertEquals("libstable-diffusion.so", ProcessHealth.extractCrashHint(engineOnly))

        assertNull(ProcessHealth.extractCrashHint(ByteArray(0)))
    }

    @Test
    fun performanceCoreCount_excludesSlowLittleCores() {
        // Dimensity 8200 (MT6895Z): 4x A55 @ 2.0 GHz + 3x A78 @ 3.0 GHz + 1x A78 @ 3.1 GHz -> 4 big cores
        assertEquals(
            4,
            HardwareProfiler.performanceCoreCount(
                listOf(2000000, 2000000, 2000000, 2000000, 3000000, 3000000, 3000000, 3100000),
                totalCores = 8,
            ),
        )
        // Snapdragon 8 Gen 2: 3x A510 + 4x A715/A710 + 1x X3 -> 5 big cores
        assertEquals(
            5,
            HardwareProfiler.performanceCoreCount(
                listOf(2016000, 2016000, 2016000, 2803000, 2803000, 2803000, 2803000, 3187000),
                totalCores = 8,
            ),
        )
        // Unreadable sysfs fallback -> 4 threads on 8-core phone
        assertEquals(4, HardwareProfiler.performanceCoreCount(emptyList(), totalCores = 8))
    }

    @Test
    fun estimateRemainingSeconds_computesLinearEta() {
        assertNull(HardwareProfiler.estimateRemainingSeconds(0L, 1L, 4L))
        assertNull(HardwareProfiler.estimateRemainingSeconds(5000L, 0L, 4L))
        assertNull(HardwareProfiler.estimateRemainingSeconds(5000L, 4L, 4L))
        assertEquals(15L, HardwareProfiler.estimateRemainingSeconds(5000L, 1L, 4L))
        assertEquals(10L, HardwareProfiler.estimateRemainingSeconds(10000L, 2L, 4L))
    }
}
