package com.touchlink.android.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class QrProvisionParserTest {
    @Test
    fun parsesStandardWifiQrWithEscapes() {
        val payload = parseProvisionQr("""WIFI:T:WPA;S:Quukk\;Lab;P:p@ss\:123\\ok;;""")
        assertTrue(payload is QrProvisionPayload.WifiCredentials)
        val wifi = payload as QrProvisionPayload.WifiCredentials
        assertEquals("Quukk;Lab", wifi.ssid)
        assertEquals("""p@ss:123\ok""", wifi.password)
    }

    @Test
    fun parsesOpenWifiQrWithoutPassword() {
        val payload = parseProvisionQr("WIFI:T:nopass;S:GuestNet;;")
        assertTrue(payload is QrProvisionPayload.WifiCredentials)
        val wifi = payload as QrProvisionPayload.WifiCredentials
        assertEquals("GuestNet", wifi.ssid)
        assertEquals("", wifi.password)
    }

    @Test
    fun ignoresUnrelatedQr() {
        assertNull(parseProvisionQr("https://example.com/hello"))
        assertNull(parseProvisionQr(""))
    }
}
