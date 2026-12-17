package dev.rupom.lanremote.net

import android.util.Log
import android.webkit.CookieManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Bridges the native login to the WebView: the `tr_direct` session cookie returned by
 * `POST /api/auth` is installed into the WebView's [CookieManager], and read back from it
 * for native API calls. Call from the main thread.
 */
object SessionCookies {

    private const val TAG = "SessionCookies"

    /** Installs raw `Set-Cookie` header values for [endpoint] and persists them. */
    suspend fun install(endpoint: Endpoint, setCookieHeaders: List<String>) {
        if (setCookieHeaders.isEmpty()) return
        try {
            val manager = CookieManager.getInstance()
            manager.setAcceptCookie(true)
            setCookieHeaders.forEach { manager.setCookie(endpoint.baseUrl, it) }
            // flush() performs blocking disk I/O.
            withContext(Dispatchers.IO) { manager.flush() }
        } catch (e: RuntimeException) {
            // WebView provider missing or being updated; the viewer's own login form still works.
            Log.w(TAG, "Could not install session cookie", e)
        }
    }

    /** The `Cookie` request header value the WebView would send to [endpoint], if any. */
    fun header(endpoint: Endpoint): String? = try {
        CookieManager.getInstance().getCookie(endpoint.baseUrl)?.takeIf { it.isNotBlank() }
    } catch (e: RuntimeException) {
        Log.w(TAG, "Could not read session cookie", e)
        null
    }

    /** Forgets the session for [endpoint] (used when a computer is removed). */
    fun clear(endpoint: Endpoint) {
        try {
            val manager = CookieManager.getInstance()
            manager.setCookie(endpoint.baseUrl, "tr_direct=; Path=/; Max-Age=0")
        } catch (e: RuntimeException) {
            Log.w(TAG, "Could not clear session cookie", e)
        }
    }
}
