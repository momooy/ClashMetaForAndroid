package com.github.kr328.clash.service

import com.github.kr328.clash.service.model.AccessControl
import com.github.kr328.clash.service.model.AccessControlMode.*
import org.junit.Assert.*
import org.junit.Test

class AccessControlTest {
    @Test
    fun denySelected() {
        val access = AccessControl(DenySelected, setOf("com.ticked"))

        assertTrue(access.isBypassed("com.ticked"))
        assertFalse(access.isBypassed("com.other"))

        val more = access.bypass(setOf("com.other"))
        assertEquals(AccessControl(DenySelected, setOf("com.ticked", "com.other")), more)
        assertEquals(access, more.capture(setOf("com.other")))
        assertFalse(access.bypassChangesMode)
        assertTrue(access.wakenedBy(setOf("com.other")).isEmpty())
        assertEquals(access, access.capture(setOf("com.never.ticked")))
    }

    @Test
    fun acceptSelected() {
        val access = AccessControl(AcceptSelected, setOf("com.ticked"))

        assertFalse(access.isBypassed("com.ticked"))
        assertTrue(access.isBypassed("com.other"))
        assertEquals(AccessControl(AcceptSelected, emptySet()), access.bypass(setOf("com.ticked")))
        assertEquals(AccessControl(AcceptSelected, setOf("com.ticked", "com.other")), access.capture(setOf("com.other")))
        assertFalse(access.bypassChangesMode)
    }

    @Test
    fun acceptAll() {
        val access = AccessControl(AcceptAll, setOf("com.old"))

        assertFalse(access.isBypassed("com.old"))
        assertEquals(access, access.capture(setOf("com.old")))
        assertTrue(access.bypassChangesMode)
        assertEquals(setOf("com.old"), access.wakenedBy(setOf("com.other")))
        assertEquals(AccessControl(DenySelected, setOf("com.old", "com.other")), access.bypass(setOf("com.other")))
    }
}
