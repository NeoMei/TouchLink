package com.touchlink.android.net

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import java.io.IOException

internal suspend fun registerWithRetry(
    delays: List<Long> = listOf(1000L, 3000L, 8000L),
    register: suspend () -> String,
): String? {
    for (wait in listOf(0L) + delays) {
        delay(wait)
        try {
            return register()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: IOException) {
            // The install key is stable even if the response was lost after commit.
        } catch (_: IllegalStateException) {
            return null
        } catch (_: org.json.JSONException) {
            return null
        }
    }
    return null
}
