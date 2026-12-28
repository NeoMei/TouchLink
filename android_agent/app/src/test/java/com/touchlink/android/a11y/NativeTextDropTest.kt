package com.touchlink.android.a11y

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class NativeTextDropTest {
    @Test
    fun affectedBuildAvoidsTouchDragWithoutChangingOtherDevices() {
        assertTrue(NativeTextDrop.useNodeDrop(36, "OnePlus", "PJE110"))
        assertTrue(NativeTextDrop.useNodeDrop(36, "ONEPLUS", "PJE110"))
        assertFalse(NativeTextDrop.useNodeDrop(35, "OnePlus", "PJE110"))
        assertFalse(NativeTextDrop.useNodeDrop(37, "OnePlus", "PJE110"))
        assertFalse(NativeTextDrop.useNodeDrop(36, "OnePlus", "other"))
        assertFalse(NativeTextDrop.useNodeDrop(36, "other", "PJE110"))
    }

    @Test
    fun neitherAndroidAcknowledgementNorReadbackAloneProvesDelivery() {
        val text = "夏日冷泡，微甜"
        assertEquals(DropOutcome.VERIFIED, NativeTextDrop.delivery(true, text, text))
        assertEquals(DropOutcome.UNSUPPORTED, NativeTextDrop.delivery(false, "", text))
        for (ack in listOf(null, false, true)) {
            assertEquals(DropOutcome.UNVERIFIED, NativeTextDrop.delivery(ack, "夏日", text))
            assertEquals(DropOutcome.UNVERIFIED, NativeTextDrop.delivery(ack, "$text ", text))
            if (ack != true) assertEquals(DropOutcome.UNVERIFIED, NativeTextDrop.delivery(ack, text, text))
            if (ack != false) assertEquals(DropOutcome.UNVERIFIED, NativeTextDrop.delivery(ack, "", text))
        }
    }
}
