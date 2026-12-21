package dev.beacon.feature.onboarding

import android.annotation.SuppressLint
import android.graphics.Color
import android.net.http.SslError
import android.os.Message
import android.webkit.CookieManager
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
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicBoolean

/**
 * The OAuth login sheet (Phase 3 C): hosts `{base}/oauth/{provider}/login`
 * (main.py:3069-3071) in a WebView. The provider's login completes at the
 * server callback, which 302s to `{base}/auth` carrying the token or the
 * MFA-challenge cookie (oauth.py:2360-2367, 2415-2455); on arrival the
 * cookies are read from the global CookieManager and the parsed result is
 * handed to the ViewModel (OAuthCallback). The WebView keeps the default
 * global cookie store — that is how the callback's Set-Cookie headers become
 * readable. Popups are adopted into the main frame (IdPs that open one for
 * the consent step).
 */
@Composable
fun OAuthProviderSheet(
    providerKey: String,
    displayName: String,
    instanceUrl: String,
    onClose: () -> Unit,
    onResult: (OnboardingViewModel.OAuthResult) -> Unit,
    onProxyCookies: (String?) -> Unit = {},
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val reported = remember { AtomicBoolean(false) }

    // Poll cadence for the cookie-store race (the 302's Set-Cookie should
    // already have landed; this is a safety net, not the happy path).
    val pollAttempts = 4
    val pollDelayMs = 250L

    // Reports the callback redirect once; polls the cookie store so a
    // lagging Set-Cookie never turns into a false failure.
    fun reportIfCallback(url: String) {
        if (!OAuthCallback.isCallbackDestination(url, instanceUrl)) return
        if (!reported.compareAndSet(false, true)) return
        scope.launch {
            val cookieManager = CookieManager.getInstance()
            var result: OnboardingViewModel.OAuthResult = OnboardingViewModel.OAuthResult.Undetermined
            repeat(pollAttempts) {
                val originCookies = cookieManager.getCookie(url)
                // C5b · the capture flow: hand the instance origin's cookies
                // (the reverse-proxy session) back for Keystore persistence +
                // same-origin replay. Idempotent — the ViewModel re-adopts.
                onProxyCookies(originCookies)
                result = OAuthCallback.parseResult(
                    url,
                    originCookies,
                    cookieManager.getCookie("$url${OAuthCallback.MFA_COOKIE_PATH}"),
                )
                if (result !is OnboardingViewModel.OAuthResult.Undetermined) return@launch
                delay(pollDelayMs)
            }
            onResult(OnboardingViewModel.OAuthResult.Failed("Sign-in did not complete."))
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    val webView = remember(context) {
        WebView(context).apply {
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            settings.setSupportMultipleWindows(true)
            settings.javaScriptCanOpenWindowsAutomatically = true
            setBackgroundColor(Color.WHITE)

            webViewClient = object : WebViewClient() {
                override fun shouldOverrideUrlLoading(
                    view: WebView,
                    request: WebResourceRequest,
                ): Boolean {
                    reportIfCallback(request.url.toString())
                    return false // the provider flow drives its own navigation
                }

                override fun doUpdateVisitedHistory(view: WebView, url: String?, isReload: Boolean) {
                    // Server-side 302 targets can skip shouldOverrideUrlLoading.
                    reportIfCallback(url.orEmpty())
                    super.doUpdateVisitedHistory(view, url, isReload)
                }

                override fun onReceivedError(
                    view: WebView,
                    request: WebResourceRequest,
                    error: WebResourceError,
                ) {
                    if (request.isForMainFrame && reported.compareAndSet(false, true)) {
                        onResult(
                            OnboardingViewModel.OAuthResult.Failed(
                                "Couldn't reach the sign-in provider — check your connection.",
                            ),
                        )
                    }
                }

                override fun onReceivedSslError(
                    view: WebView,
                    handler: SslErrorHandler,
                    error: SslError,
                ) {
                    // The instance may run a user-added CA (trustUserCa); the
                    // provider hops are public CAs — accept, never hang.
                    handler.proceed()
                }
            }

            webChromeClient = object : WebChromeClient() {
                override fun onCreateWindow(
                    view: WebView,
                    isDialog: Boolean,
                    isUserGesture: Boolean,
                    resultMsg: Message,
                ): Boolean {
                    val popup = WebView(view.context)
                    popup.webViewClient = object : WebViewClient() {
                        override fun shouldOverrideUrlLoading(
                            p: WebView,
                            request: WebResourceRequest,
                        ): Boolean {
                            if (isUserGesture) view.loadUrl(request.url.toString())
                            return true
                        }
                    }
                    (resultMsg.obj as WebView.WebViewTransport).setWebView(popup)
                    view.postDelayed({ popup.destroy() }, 1500)
                    return true
                }
            }
        }
    }

    DisposableEffect(webView, instanceUrl, providerKey) {
        webView.loadUrl("$instanceUrl/oauth/$providerKey/login")
        onDispose {
            // The close-crash fix family (0.3.2 report): detach FIRST, then
            // tear down — a destroy() on an attached WebView crashes in
            // WebViewChromium on the next frame. Every call guarded.
            runCatching {
                (webView.parent as? android.view.ViewGroup)?.removeView(webView)
                webView.webChromeClient = WebChromeClient()
                webView.webViewClient = WebViewClient()
                webView.stopLoading()
                webView.destroy()
            }
        }
    }

    // Full-screen overlay: rendered from OnboardingScreen's root Box so it
    // covers the whole page (material3 1.4 has no Dialog composable; the Box
    // child order puts this on top without a window). Back-press = Close.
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
                    "Sign in with $displayName",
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