package com.sashystudios.phonecheck

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SectionStateTest {

    @Test
    fun defaults_onlyBatteryIsOpen() {
        val s = SectionState.defaults()
        assertTrue(s.isOpen("battery"))
        SectionState.ALL.filter { it != "battery" }.forEach { assertFalse(it, s.isOpen(it)) }
    }

    @Test
    fun nothingSaved_givesDefaults() {
        val s = SectionState.fromStorage(null)
        assertEquals(SectionState.DEFAULT_OPEN, SectionState.ALL.filter { s.isOpen(it) }.toSet())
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
