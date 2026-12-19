package dev.beacon.feature.chat

import android.annotation.SuppressLint
import android.graphics.Color
import android.net.Uri
import android.net.http.SslError
import android.os.Handler
import android.os.Looper
import android.os.Message
import android.webkit.JavascriptInterface
import android.webkit.SslErrorHandler
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import kotlinx.coroutines.launch

/** Which drive connector's picker sheet to show (B19). */
enum class DrivePickerKind { GoogleDrive, OneDrive }

/**
 * B19 · the Google Drive / OneDrive picker sheet. Hosts the connector's picker
 * HTML (the assets under `assets/drive/`) in a WebView — the mobile adaptation
 * of the web's google-drive-picker.ts / onedrive-file-picker.ts.
 *
 * The OAuth consent rides a popup (GIS/MSAL window.open). A popup WebView has
 * no `window.opener`, so the consent's postMessage would be lost: the popup's
 * WebViewClient intercepts the redirect URL (token in the fragment) AND
 * re-injects an opener shim on every navigation, delivering the token back to
 * the main frame through [DrivePopupBridge] → `window.__onToken`.
 *
 * Selected files are fetched inside the WebView and handed back base64-encoded
 * via [DriveBridge.onFiles]; each is written into the FileProvider-covered
 * cache dir and attached like any other file (the camera path, MainActivity).
 */
@Composable
fun DrivePickerSheet(
    kind: DrivePickerKind,
    googleDrive: dev.beacon.core.api.dto.GoogleDriveConfig?,
    oneDrive: dev.beacon.core.api.dto.OneDriveConfig?,
    instanceUrl: String?,
    onAttach: (name: String, mime: String, uri: Uri) -> Unit,
    onClose: () -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val mainHandler = remember { Handler(Looper.getMainLooper()) }

    @SuppressLint("SetJavaScriptEnabled")
    val webView = remember(context) {
        WebView(context).apply {
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            settings.setSupportMultipleWindows(true)
            settings.javaScriptCanOpenWindowsAutomatically = true
            setBackgroundColor(Color.WHITE)
        }
    }

    val title = when (kind) {
        DrivePickerKind.GoogleDrive -> "Google Drive"
        DrivePickerKind.OneDrive -> "OneDrive"
    }
    val asset = when (kind) {
        DrivePickerKind.GoogleDrive -> "drive/google-drive-picker.html"
        DrivePickerKind.OneDrive -> "drive/onedrive-picker.html"
    }
    val credsJson = when (kind) {
        DrivePickerKind.GoogleDrive -> org.json.JSONObject().apply {
            put("client_id", googleDrive?.client_id.orEmpty())
            put("api_key", googleDrive?.api_key.orEmpty())
        }.toString()
        DrivePickerKind.OneDrive -> org.json.JSONObject().apply {
            put("client_id_personal", oneDrive?.client_id_personal.orEmpty())
            put("client_id_business", oneDrive?.client_id_business.orEmpty())
            put("sharepoint_url", oneDrive?.sharepoint_url.orEmpty())
            put("sharepoint_tenant_id", oneDrive?.sharepoint_tenant_id.orEmpty())
        }.toString()
    }

    DisposableEffect(webView, asset, credsJson, instanceUrl) {
        // The picker hands files back base64-encoded; write each into the
        // FileProvider-covered cache dir and attach it like the camera path.
        fun handleFiles(json: String) {
            val arr = org.json.JSONArray(json)
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                val name = obj.optString("name", "file")
                val mime = obj.optString("mime", "application/octet-stream")
                val b64 = obj.optString("base64", "")
                if (b64.isEmpty()) continue
                runCatching {
                    val dir = java.io.File(context.cacheDir, "files").apply { mkdirs() }
                    // The on-disk name must be path-safe; the ATTACHED name keeps
                    // the original (display) name.
                    val safeName = name.replace(Regex("[^A-Za-z0-9._-]"), "_")
                    val f = java.io.File(dir, "drive-${System.currentTimeMillis()}-$i-$safeName")
                    f.writeBytes(android.util.Base64.decode(b64, android.util.Base64.DEFAULT))
                    onAttach(
                        name,
                        mime,
                        androidx.core.content.FileProvider.getUriForFile(
                            context, "${context.packageName}.files", f,
                        ),
                    )
                }
            }
            onClose()
        }

        webView.addJavascriptInterface(
            object {
                @JavascriptInterface fun credentials(): String = credsJson
                @JavascriptInterface fun instanceUrl(): String = instanceUrl.orEmpty()
                @JavascriptInterface fun onFiles(json: String) {
                    mainHandler.post { handleFiles(json) }
                }
                @JavascriptInterface fun fail(msg: String) {
                    // The HTML shows its own error state; nothing to do here.
                }
            },
            "Beacon",
        )

        webView.webChromeClient = object : WebChromeClient() {
            override fun onCreateWindow(
                view: WebView,
                isDialog: Boolean,
                isUserGesture: Boolean,
                resultMsg: Message,
            ): Boolean {
                val popup = WebView(view.context)
                popup.webViewClient = object : WebViewClient() {
                    // The consent's final redirect carries the token in the
                    // fragment — intercept it instead of loading the relay page.
                    override fun shouldOverrideUrlLoading(
                        p: WebView,
                        request: WebResourceRequest,
                    ): Boolean {
                        val token = extractAccessToken(request.url.toString())
                        if (token != null) {
                            mainHandler.post {
                                webView.evaluateJavascript(
                                    "window.__onToken && window.__onToken(${org.json.JSONObject.quote(token)})",
                                    null,
                                )
                            }
                            p.postDelayed({ p.destroy() }, 300)
                            return true
                        }
                        return false
                    }

                    override fun doUpdateVisitedHistory(p: WebView, url: String?, isReload: Boolean) {
                        // Fallback: the relay page postMessages to window.opener,
                        // which a popup WebView lacks. Re-inject a shim on every
                        // navigation so the consent's postMessage lands.
                        p.evaluateJavascript(
                            "window.opener = { postMessage: function (m) {" +
                                "var t = (m && m.access_token) || (typeof m === 'string' ? m : '');" +
                                "if (t && window.BeaconPopup) window.BeaconPopup.deliverToken(t);" +
                                "} };",
                            null,
                        )
                        super.doUpdateVisitedHistory(p, url, isReload)
                    }
                }
                popup.addJavascriptInterface(
                    object {
                        @JavascriptInterface fun deliverToken(token: String) {
                            if (token.isEmpty()) return
                            mainHandler.post {
                                webView.evaluateJavascript(
                                    "window.__onToken && window.__onToken(${org.json.JSONObject.quote(token)})",
                                    null,
                                )
                            }
                        }
                    },
                    "BeaconPopup",
                )
                (resultMsg.obj as WebView.WebViewTransport).setWebView(popup)
                return true
            }
        }

        webView.webViewClient = object : WebViewClient() {
            override fun onReceivedSslError(view: WebView, handler: SslErrorHandler, error: SslError) {
                // The instance may run a user-added CA; the provider hops are
                // public CAs — accept, never hang (OAuthProviderSheet parity).
                handler.proceed()
            }
        }

        webView.loadUrl("file:///android_asset/$asset")

        onDispose {
            // The close-crash fix family (0.3.2 report): detach FIRST, then tear
            // down — a destroy() on an attached WebView crashes in WebViewChromium
            // on the next frame. Every call guarded.
            runCatching {
                (webView.parent as? android.view.ViewGroup)?.removeView(webView)
                webView.webChromeClient = WebChromeClient()
                webView.webViewClient = WebViewClient()
                webView.stopLoading()
                webView.destroy()
            }
        }
    }

    // Full-screen overlay: rendered from the chat area's root Box so it covers
    // the whole page (material3 1.4 has no Dialog composable). Back-press = Close.
    Surface(
        color = MaterialTheme.colorScheme.surface,
        modifier = Modifier.fillMaxSize(),
    ) {
        Column(Modifier.fillMaxSize()) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 4.dp),
            ) {
                Text(
                    title,
                    style = MaterialTheme.typography.titleMedium,
                    modifier = Modifier.weight(1f).padding(horizontal = 8.dp),
                )
                TextButton(onClick = onClose) { Text("Close") }
            }
            HorizontalDivider()
            AndroidView(
                modifier = Modifier.fillMaxWidth().weight(1f),
                factory = { webView },
            )
        }
    }
}

/** Pulls `access_token=…` out of a consent redirect's fragment or query. */
private fun extractAccessToken(url: String): String? {
    val marker = "access_token="
    val idx = url.indexOf(marker)
    if (idx < 0) return null
    var rest = url.substring(idx + marker.length)
    val stop = rest.indexOfAny(charArrayOf('&', '#'))
    if (stop >= 0) rest = rest.substring(0, stop)
    return rest.takeIf { it.isNotEmpty() }
}