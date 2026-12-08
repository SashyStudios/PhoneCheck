package com.sashystudios.phonecheck

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SectionStateTest {

    @Test
    fun defaults_everythingIsClosedIncludingBattery() {
        val s = SectionState.defaults()
        SectionState.ALL.forEach { assertFalse(it, s.isOpen(it)) }
    }

    @Test
    fun nothingSaved_givesDefaults() {
        val s = SectionState.fromStorage(null)
        assertEquals(SectionState.DEFAULT_OPEN, SectionState.ALL.filter { s.isOpen(it) }.toSet())
        assertFalse(s.isOpen("battery"))
    }

    @Test
    fun savedState_winsOverDefaults() {
        val s = SectionState.fromStorage("battery,cameras")
        assertTrue(s.isOpen("battery"))
        assertTrue(s.isOpen("cameras"))
        assertFalse(s.isOpen("ram"))
    }

    @Test
    fun expandAll_opensEverything() {
        val s = SectionState.defaults()
        s.expandAll()
        SectionState.ALL.forEach { assertTrue(it, s.isOpen(it)) }
    }

    @Test
    fun collapseAll_closesEverythingIncludingBattery() {
        val s = SectionState.defaults()
        s.collapseAll()
        SectionState.ALL.forEach { assertFalse(it, s.isOpen(it)) }
    }

    @Test
    fun saveAndRestore_keepsTheOpenSet() {
        val s = SectionState.defaults()
        s.setOpen("cameras", true)
        s.setOpen("battery", false)
        val back = SectionState.fromStorage(s.toStorage())
        assertTrue(back.isOpen("cameras"))
        assertFalse(back.isOpen("battery"))
        assertFalse(back.isOpen("ram"))
    }

    @Test
    fun saveAndRestore_allClosedStaysClosed() {
        val s = SectionState.defaults()
        s.collapseAll()
        val back = SectionState.fromStorage(s.toStorage())
        SectionState.ALL.forEach { assertFalse(it, back.isOpen(it)) }
    }

    @Test
    fun unknownIdsAreIgnored() {
        val s = SectionState.fromStorage("cameras,device,bogus")
        assertTrue(s.isOpen("cameras"))
        assertFalse(s.isOpen("device"))
        s.setOpen("device", true)
        assertFalse(s.isOpen("device"))
    }
}

class SpokenNameTest {
    @Test
    fun emojiAreStrippedAndAmpersandIsSpoken() {
        assertEquals("Battery", spokenName("🔋 Battery"))
        assertEquals("GPU and Graphics", spokenName("🎮 GPU & Graphics"))
        assertEquals("Display", spokenName("🖥️ Display"))
        assertEquals("Hardware Features", spokenName("🛠️ Hardware Features"))
        assertEquals("Sensors (12 detected)", spokenName("🔬 Sensors (12 detected)"))
        assertEquals("Network and Connectivity", spokenName("📡 Network & Connectivity"))
    }
}

class ImageFormatNameTest {
    @Test
    fun knownValuesGetNames() {
        assertEquals("PRIVATE", imageFormatName(34))
        assertEquals("RAW10", imageFormatName(37))
        assertEquals("RAW12", imageFormatName(38))
        assertEquals("YCBCR_P010", imageFormatName(54))
        assertEquals("YV12", imageFormatName(842094169))
        assertEquals("HEIC", imageFormatName(1212500294))
        assertEquals("Y8", imageFormatName(538982489))
    }

    @Test
    fun unknownValueStaysUnnamed() {
        assertEquals(null, imageFormatName(12345))
    }
}
