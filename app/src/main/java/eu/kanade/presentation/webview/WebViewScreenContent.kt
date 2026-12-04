package eu.kanade.presentation.webview

import android.content.pm.ApplicationInfo
import android.graphics.Bitmap
import android.os.Message
import android.webkit.CookieManager
import android.webkit.JsResult
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.ArrowBack
import androidx.compose.material.icons.outlined.ArrowForward
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.unit.dp
import com.kevinnzou.web.AccompanistWebChromeClient
import com.kevinnzou.web.AccompanistWebViewClient
import com.kevinnzou.web.LoadingState
import com.kevinnzou.web.WebView
import com.kevinnzou.web.rememberWebViewNavigator
import com.kevinnzou.web.rememberWebViewState
import eu.kanade.presentation.components.AppBar
import eu.kanade.presentation.components.AppBarActions
import eu.kanade.presentation.components.WarningBanner
import eu.kanade.tachiyomi.util.system.WebViewShield
import eu.kanade.tachiyomi.util.system.WebViewUtil
import eu.kanade.tachiyomi.util.system.isDebugBuildType
import eu.kanade.tachiyomi.util.system.isSlowConnection
import eu.kanade.tachiyomi.util.system.setDefaultSettings
import kotlinx.collections.immutable.persistentListOf
import tachiyomi.i18n.MR
import tachiyomi.presentation.core.components.material.Scaffold
import tachiyomi.presentation.core.i18n.stringResource
import android.os.SystemClock
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

@Composable
fun WebViewScreenContent(
    onNavigateUp: () -> Unit,
    initialTitle: String?,
    url: String,
    onShare: (String) -> Unit,
    onOpenInBrowser: (String) -> Unit,
    onClearCookies: (String) -> Unit,
    headers: Map<String, String> = emptyMap(),
    onUrlChange: (String) -> Unit = {},
) {
    val context = LocalContext.current
    val state = rememberWebViewState(url = url, additionalHttpHeaders = headers)
    val navigator = rememberWebViewNavigator()
    val uriHandler = LocalUriHandler.current

    var currentUrl by remember { mutableStateOf(url) }
    var showCloudflareHelp by remember { mutableStateOf(false) }
    var turboMode by remember { mutableStateOf(WebViewUtil.isSlowConnection(context)) }

    // Non-User-Agent custom headers only: User-Agent is already applied on webView.settings,
    // so skipping manual loadUrl() overrides when only User-Agent is present preserves
    // Chromium's speculative navigation, connection reuse, and back-forward cache.
    val customNavigationHeaders = remember(headers) {
        headers.filterKeys { !it.equals("user-agent", ignoreCase = true) }
    }
    val explicitUserAgent = remember(headers) {
        headers.entries.firstOrNull { it.key.equals("user-agent", ignoreCase = true) }?.value
    }

    // Lock-free references for WebViewClient callbacks executed on Chromium's IO thread
    val currentUrlRef = remember { AtomicReference(url) }
    val hasFinishedInitialLoadRef = remember { AtomicBoolean(false) }
    val lastUserGestureNavAtMsRef = remember { AtomicLong(0L) }
    val turboModeRef = remember { AtomicBoolean(turboMode) }

    val webClient = remember {
        object : AccompanistWebViewClient() {
            override fun shouldInterceptRequest(
                view: WebView?,
                request: WebResourceRequest?,
            ): WebResourceResponse? {
                if (request != null) {
                    WebViewShield.shouldBlockRequest(
                        request = request,
                        pageUrl = currentUrlRef.get(),
                        turboMode = turboModeRef.get(),
                        isChallengeOnly = false,
                    )?.let { return it }
                }
                return super.shouldInterceptRequest(view, request)
            }

            override fun onPageStarted(view: WebView, url: String?, favicon: Bitmap?) {
                super.onPageStarted(view, url, favicon)
                url?.let {
                    currentUrl = it
                    currentUrlRef.set(it)
                    onUrlChange(it)
                    if (!WebViewShield.isChallengeUrl(it)) {
                        view.evaluateJavascript(WebViewShield.ANTI_AD_REDIRECT_JS, null)
                    }
                }
            }

            override fun onPageFinished(view: WebView, url: String?) {
                super.onPageFinished(view, url)
                hasFinishedInitialLoadRef.set(true)
                CookieManager.getInstance().flush()
                if (!WebViewShield.isChallengeUrl(url)) {
                    view.evaluateJavascript(WebViewShield.ANTI_AD_REDIRECT_JS, null)
                }
                view.evaluateJavascript(WebViewShield.CLOUDFLARE_CHECK_JS) { result ->
                    showCloudflareHelp = result == "true"
                }
            }

            override fun doUpdateVisitedHistory(
                view: WebView,
                url: String?,
                isReload: Boolean,
            ) {
                super.doUpdateVisitedHistory(view, url, isReload)
                url?.let {
                    currentUrl = it
                    currentUrlRef.set(it)
                    onUrlChange(it)
                }
            }

            override fun shouldOverrideUrlLoading(
                view: WebView?,
                request: WebResourceRequest?,
            ): Boolean {
                val req = request ?: return false
                val targetUrl = req.url?.toString().orEmpty()

                if (targetUrl.startsWith("blob:http", ignoreCase = true)) {
                    return false
                }

                val nowMs = SystemClock.elapsedRealtime()
                if (WebViewShield.shouldBlockNavigation(
                        request = req,
                        currentPageUrl = currentUrlRef.get(),
                        initialUrl = url,
                        hasFinishedInitialLoad = hasFinishedInitialLoadRef.get(),
                        lastUserGestureAtMs = lastUserGestureNavAtMsRef.get(),
                        nowMs = nowMs,
                    )
                ) {
                    return true
                }
                if (req.isForMainFrame && req.hasGesture()) {
                    lastUserGestureNavAtMsRef.set(nowMs)
                }

                // Attach custom non-UA headers (e.g. Referer/Auth) only when actually needed;
                // returning false otherwise lets Chromium reuse connections & speculative navigation.
                if (customNavigationHeaders.isNotEmpty() && req.isForMainFrame) {
                    val targetHost = req.url?.host
                    val initialHost = android.net.Uri.parse(url).host
                    val isSameSite = targetHost != null && initialHost != null &&
                        WebViewShield.registrableDomain(targetHost) == WebViewShield.registrableDomain(initialHost)
                    if (isSameSite && view != null) {
                        view.loadUrl(targetUrl, customNavigationHeaders)
                        return true
                    }
                }

                return false
            }
        }
    }

    val webChromeClient = remember {
        object : AccompanistWebChromeClient() {
            // Strictly block all window.open / target="_blank" popups and popunders
            override fun onCreateWindow(
                view: WebView?,
                isDialog: Boolean,
                isUserGesture: Boolean,
                resultMsg: Message?,
            ): Boolean = false

            // Block exit-trap beforeunload dialogs
            override fun onJsBeforeUnload(
                view: WebView?,
                url: String?,
                message: String?,
                result: JsResult?,
            ): Boolean {
                result?.cancel()
                return true
            }

            override fun onJsAlert(
                view: WebView?,
                url: String?,
                message: String?,
                result: JsResult?,
            ): Boolean {
                if (WebViewShield.isScamDialogMessage(message)) {
                    result?.cancel()
                    return true
                }
                return super.onJsAlert(view, url, message, result)
            }

            override fun onJsConfirm(
                view: WebView?,
                url: String?,
                message: String?,
                result: JsResult?,
            ): Boolean {
                if (WebViewShield.isScamDialogMessage(message)) {
                    result?.cancel()
                    return true
                }
                return super.onJsConfirm(view, url, message, result)
            }
        }
    }

    Scaffold(
        topBar = {
            Box {
                Column {
                    AppBar(
                        title = state.pageTitle ?: initialTitle,
                        subtitle = currentUrl,
                        navigateUp = onNavigateUp,
                        navigationIcon = Icons.Outlined.Close,
                        actions = {
                            AppBarActions(
                                persistentListOf(
                                    AppBar.Action(
                                        title = stringResource(MR.strings.action_webview_back),
                                        icon = Icons.Outlined.ArrowBack,
                                        onClick = {
                                            if (navigator.canGoBack) {
                                                navigator.navigateBack()
                                            }
                                        },
                                        enabled = navigator.canGoBack,
                                    ),
                                    AppBar.Action(
                                        title = stringResource(MR.strings.action_webview_forward),
                                        icon = Icons.Outlined.ArrowForward,
                                        onClick = {
                                            if (navigator.canGoForward) {
                                                navigator.navigateForward()
                                            }
                                        },
                                        enabled = navigator.canGoForward,
                                    ),
                                    AppBar.OverflowAction(
                                        title = stringResource(MR.strings.action_webview_refresh),
                                        onClick = { navigator.reload() },
                                    ),
                                    AppBar.OverflowAction(
                                        title = if (turboMode) "Turbo Mode: ON" else "Turbo Mode: OFF",
                                        onClick = {
                                            val next = !turboMode
                                            turboMode = next
                                            turboModeRef.set(next)
                                            navigator.reload()
                                        },
                                    ),
                                    AppBar.OverflowAction(
                                        title = stringResource(MR.strings.action_share),
                                        onClick = { onShare(currentUrl) },
                                    ),
                                    AppBar.OverflowAction(
                                        title = stringResource(MR.strings.action_open_in_browser),
                                        onClick = { onOpenInBrowser(currentUrl) },
                                    ),
                                    AppBar.OverflowAction(
                                        title = stringResource(MR.strings.pref_clear_cookies),
                                        onClick = { onClearCookies(currentUrl) },
                                    ),
                                ),
                            )
                        },
                    )

                    if (showCloudflareHelp) {
                        Surface(
                            modifier = Modifier.padding(8.dp),
                        ) {
                            WarningBanner(
                                textRes = MR.strings.information_cloudflare_help,
                                modifier = Modifier
                                    .clip(MaterialTheme.shapes.small)
                                    .clickable {
                                        uriHandler.openUri(
                                            "https://aniyomi.org/docs/guides/troubleshooting/#cloudflare",
                                        )
                                    },
                            )
                        }
                    }
                }
                when (val loadingState = state.loadingState) {
                    is LoadingState.Initializing -> LinearProgressIndicator(
                        modifier = Modifier
                            .fillMaxWidth()
                            .align(Alignment.BottomCenter),
                    )
                    is LoadingState.Loading -> LinearProgressIndicator(
                        progress = { (loadingState as? LoadingState.Loading)?.progress ?: 1f },
                        modifier = Modifier
                            .fillMaxWidth()
                            .align(Alignment.BottomCenter),
                    )
                    else -> {}
                }
            }
        },
    ) { contentPadding ->
        WebView(
            state = state,
            modifier = Modifier
                .fillMaxSize()
                .padding(contentPadding),
            navigator = navigator,
            onCreated = { webView ->
                webView.setDefaultSettings()

                // Fix flickering issues
                webView.setLayerType(android.view.View.LAYER_TYPE_HARDWARE, null)
                webView.isDrawingCacheEnabled = false
                webView.setBackgroundColor(0)

                // Debug mode (chrome://inspect/#devices)
                if (isDebugBuildType &&
                    0 != webView.context.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE
                ) {
                    WebView.setWebContentsDebuggingEnabled(true)
                }

                explicitUserAgent?.let {
                    webView.settings.userAgentString = it
                }
            },
            client = webClient,
            chromeClient = webChromeClient,
        )
    }
}
