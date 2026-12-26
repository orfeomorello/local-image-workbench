package com.localimage.workbench

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test

class PrivacyKeyboardTest {
    @Test
    fun appendAndBackspace_handlesAsciiAndUnicode() {
        var s = ""
        s = PrivacyKeyboardEngine.append(s, "c")
        s = PrivacyKeyboardEngine.append(s, "i")
        s = PrivacyKeyboardEngine.append(s, "à")
        s = PrivacyKeyboardEngine.append(s, "🎨")
        assertEquals("cià🎨", s)

        s = PrivacyKeyboardEngine.backspace(s)
        assertEquals("cià", s)
        s = PrivacyKeyboardEngine.backspace(s)
        assertEquals("ci", s)
        s = PrivacyKeyboardEngine.backspace("")
        assertEquals("", s)
    }

    @Test
    fun letterRows_supportsUppercaseAndDeterministicShuffle() {
        val lower = PrivacyKeyboardEngine.letterRows(uppercase = false, shuffled = false)
        assertEquals(listOf(10, 9, 7), lower.map { it.size })
        assertEquals("q", lower[0][0])

        val upper = PrivacyKeyboardEngine.letterRows(uppercase = true, shuffled = false)
        assertEquals("Q", upper[0][0])

        val shuffledA = PrivacyKeyboardEngine.letterRows(uppercase = false, shuffled = true, seed = 42L)
        val shuffledB = PrivacyKeyboardEngine.letterRows(uppercase = false, shuffled = true, seed = 42L)
        assertEquals(shuffledA, shuffledB)
        assertNotEquals(lower.flatten(), shuffledA.flatten())
        assertEquals(lower.flatten().toSet(), shuffledA.flatten().toSet())
    }

    @Test
    fun controller_allowsOnlySingleActiveFieldAtATime() {
        val ctrl = PrivacyKeyboardController()
        var fieldA = "hello"
        var fieldB = ""

        assertEquals(false, ctrl.isOpen)
        ctrl.open("fieldA", "Prompt", fieldA, true) { fieldA = it }
        assertEquals(true, ctrl.isOpen)
        assertEquals(true, ctrl.isActive("fieldA"))
        assertEquals(false, ctrl.isActive("fieldB"))

        ctrl.applyText("hello world")
        assertEquals("hello world", fieldA)
        assertEquals("", fieldB)

        // Switching to fieldB must deactivate fieldA so two keyboards can never coexist
        ctrl.toggle("fieldB", "Negative", fieldB, false) { fieldB = it }
        assertEquals(true, ctrl.isOpen)
        assertEquals(false, ctrl.isActive("fieldA"))
        assertEquals(true, ctrl.isActive("fieldB"))
        ctrl.applyText("blurry")
        assertEquals("hello world", fieldA)
        assertEquals("blurry", fieldB)

        // Toggling active field again closes the keyboard
        ctrl.toggle("fieldB", "Negative", fieldB, false) { fieldB = it }
        assertEquals(false, ctrl.isOpen)
    }
}
