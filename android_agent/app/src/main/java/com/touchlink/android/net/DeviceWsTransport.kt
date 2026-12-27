package com.touchlink.android.net

import okhttp3.OkHttpClient
import java.util.concurrent.TimeUnit

// OkHttp drops the call deadline after HTTP 101. Bound TCP/TLS/upgrade, not the
// lifetime of the socket. The application still sends device.heartbeat every 15 s.
internal fun newDeviceWsClient() = OkHttpClient.Builder()
    .connectTimeout(10, TimeUnit.SECONDS)
    .readTimeout(10, TimeUnit.SECONDS)
    .callTimeout(15, TimeUnit.SECONDS)
    // Allow short Wi-Fi stalls. Two ping intervals remain below the 45 s server lease.
    .pingInterval(20, TimeUnit.SECONDS)
    .build()
