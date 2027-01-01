package com.touchlink.android.ui

import com.touchlink.android.ble.EspWifiStatus
import org.junit.Assert.*
import org.junit.Test

class SetupQrTest {
    private val mac = "AA:BB:CC:12:34:56"
    private val url = "https://touchlink.quukk.com/setup"
    @Test fun acceptsPrintedDisplayAndBrowserCodes() {
        assertEquals(mac, parseSetupAddress("$url?ble=TouchLink&mac=$mac"))
        assertEquals(mac, parseSetupAddress("$url/?mac=" + mac.lowercase()))
        assertEquals(mac, parseSetupAddress("touchlink://setup?ble=TouchLink&mac=" + mac.replace(":", "%3A")))
    }
    @Test fun invalidCodesNeverSelectByName() {
        for (bad in listOf("$url?ble=TouchLink", "$url?mac=00:00:00:00:00:00", "$url?mac=a", "$url?mac=$mac&mac=$mac",
            "$url?mac=$mac&server=foo", "$url/other?mac=$mac", "https://other.example/setup?mac=$mac",
            "touchlink://setup?ble=other&mac=$mac", "$url?mac=$mac#fragment", "touchlink://setup?mac=%ZZ")) {
            assertNull(bad, parseProvisionQr(bad))
        }
    }
    @Test fun sharedWifiPreservesEscapedValues() {
        assertEquals(QrProvisionPayload.WifiCredentials("lab;net", " a:b\\c; "),
            parseProvisionQr("""WIFI:T:WPA;S:lab\;net;P: a\:b\\c\; ;;"""))
        assertNull(parseProvisionQr("WIFI:S:;P:x;;"))
        assertNull(parseSetupAddress("WIFI:S:lab;P:x;;"))
    }
    @Test fun requiresTargetIpAndSuccessfulAuthentication() {
        val ok = EspWifiStatus(state = 2, ssid = "office", ip = "192.168.0.10")
        assertTrue(ok.confirmedNetwork(null))
        assertTrue(ok.confirmedNetwork("office"))
        assertFalse(ok.confirmedNetwork("other"))
        assertFalse(ok.copy(ip = "0.0.0.0").confirmedNetwork(null))
        assertFalse(ok.copy(authFailed = true).confirmedNetwork(null))
        assertFalse(ok.copy(state = 1).confirmedNetwork(null))
    }

    @Test fun receiptIsNotRemoteReadiness() {
        assertEquals(SetupStage.PAIR, setupStage(false, true, false, true, true))
        assertEquals(SetupStage.REGISTERING, setupStage(true, false, true, false, false))
        assertEquals(SetupStage.RETRY, setupStage(true, false, false, false, false))
        assertEquals(SetupStage.CLAIM, setupStage(true, true, false, false, true))
        assertEquals(SetupStage.CONNECT, setupStage(true, true, false, true, false))
        assertEquals(SetupStage.CONNECTING, setupStage(true, true, false, true, false, true))
        assertEquals(SetupStage.ONLINE, setupStage(true, true, false, true, true))
    }
}
