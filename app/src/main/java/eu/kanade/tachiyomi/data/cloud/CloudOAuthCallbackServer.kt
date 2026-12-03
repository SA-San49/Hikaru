package eu.kanade.tachiyomi.data.cloud

import android.content.Context
import fi.iki.elonen.NanoHTTPD
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking

sealed interface OAuthWaitState {
    data object Idle : OAuthWaitState
    data class Waiting(val provider: CloudProvider, val redirectUri: String) : OAuthWaitState
    data class Exchanging(val provider: CloudProvider) : OAuthWaitState
    data class Success(val provider: CloudProvider, val accountLabel: String) : OAuthWaitState
    data class Error(val provider: CloudProvider, val message: String) : OAuthWaitState
}

/**
 * Localhost loopback OAuth 2.0 callback receiver modeled after rclone's oauthutil
 * (binds strictly to 127.0.0.1:53682, matching http://127.0.0.1:53682/ and
 * http://localhost:53682/ required by Google Drive, Dropbox, pCloud, and OneDrive).
 *
 * Starts on demand when browser sign-in begins and shuts down immediately after
 * handling the callback, on user cancel, or after the 10-minute session timeout.
 */
object CloudOAuthCallbackServer {
    const val DEFAULT_PORT = 53682
    private const val LOOPBACK_BIND = "127.0.0.1"
    private const val SOCKET_TIMEOUT_MS = 15_000
    private const val AUTO_SHUTDOWN_MS = 10L * 60L * 1000L
    private const val POST_RESPONSE_SHUTDOWN_MS = 1_500L
    private const val RETURN_DEEP_LINK = "hikaru://cloud-auth/return"

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val _state = MutableStateFlow<OAuthWaitState>(OAuthWaitState.Idle)
    val state: StateFlow<OAuthWaitState> = _state.asStateFlow()

    @Volatile
    private var server: LoopbackServer? = null

    @Volatile
    private var timeoutJob: Job? = null

    @Synchronized
    fun startForProvider(context: Context, provider: CloudProvider): String {
        stopInternal(resetState = false)
        val appContext = context.applicationContext
        val created = try {
            LoopbackServer(appContext, provider, DEFAULT_PORT).also {
                it.start(SOCKET_TIMEOUT_MS, true)
            }
        } catch (_: Exception) {
            // Fall back to ephemeral loopback port if 53682 is temporarily busy.
            LoopbackServer(appContext, provider, 0).also {
                it.start(SOCKET_TIMEOUT_MS, true)
            }
        }
        server = created
        val host = provider.loopbackHost.ifBlank { LOOPBACK_BIND }
        val redirectUri = "http://$host:${created.listeningPort}/"
        _state.value = OAuthWaitState.Waiting(provider, redirectUri)
        timeoutJob?.cancel()
        timeoutJob = scope.launch {
            delay(AUTO_SHUTDOWN_MS)
            synchronized(this@CloudOAuthCallbackServer) {
                if (server === created) {
                    stopInternal(resetState = true)
                }
            }
        }
        return redirectUri
    }

    @Synchronized
    fun cancel(context: Context) {
        CloudStorageStore.clearPendingOAuthAttempt(context)
        stopInternal(resetState = true)
    }

    fun clearOutcome() {
        val current = _state.value
        if (current is OAuthWaitState.Success || current is OAuthWaitState.Error) {
            _state.value = OAuthWaitState.Idle
        }
    }

    @Synchronized
    private fun stopInternal(resetState: Boolean) {
        timeoutJob?.cancel()
        timeoutJob = null
        runCatching { server?.stop() }
        server = null
        if (resetState) {
            _state.value = OAuthWaitState.Idle
        }
    }

    private fun scheduleShutdown(target: LoopbackServer) {
        scope.launch {
            delay(POST_RESPONSE_SHUTDOWN_MS)
            synchronized(this@CloudOAuthCallbackServer) {
                if (server === target) {
                    stopInternal(resetState = false)
                }
            }
        }
    }

    private class LoopbackServer(
        private val appContext: Context,
        private val provider: CloudProvider,
        port: Int,
    ) : NanoHTTPD(LOOPBACK_BIND, port) {

        @Suppress("ReturnCount")
        override fun serve(session: IHTTPSession): Response {
            val path = session.uri.orEmpty()
            if (path == "/favicon.ico") {
                return newFixedLengthResponse(Response.Status.NOT_FOUND, MIME_PLAINTEXT, "")
            }
            val params = session.parameters.mapValues { it.value.firstOrNull().orEmpty() }
            val hasAuthParam = params.containsKey("code") ||
                params.containsKey("access_token") ||
                params.containsKey("error")

            // For implicit/fragment callbacks (#access_token=...&state=...), the fragment only exists
            // client-side in the browser; bounce it once to /fragment on this loopback server.
            if (!hasAuthParam && path == "/") {
                return htmlResponse(buildFragmentBridgeHtml(provider.displayName))
            }

            _state.value = OAuthWaitState.Exchanging(provider)
            val result = runBlocking {
                CloudOAuthManager.completeCallbackParams(
                    context = appContext,
                    expectedProvider = provider,
                    params = params,
                )
            }
            scheduleShutdown(this)
            return result.fold(
                onSuccess = { saved ->
                    val label = saved.accountLabel.ifBlank { saved.provider.displayName }
                    _state.value = OAuthWaitState.Success(saved.provider, label)
                    htmlResponse(
                        buildOutcomeHtml(
                            title = "Connected to ${saved.provider.displayName}",
                            subtitle = "Signed in as $label. Returning to Hikaru...",
                            isSuccess = true,
                        ),
                    )
                },
                onFailure = { err ->
                    val msg = err.message ?: "Sign-in could not be completed"
                    _state.value = OAuthWaitState.Error(provider, msg)
                    htmlResponse(
                        buildOutcomeHtml(
                            title = "${provider.displayName} sign-in failed",
                            subtitle = msg,
                            isSuccess = false,
                        ),
                    )
                },
            )
        }
    }

    private fun htmlResponse(html: String): NanoHTTPD.Response =
        NanoHTTPD.newFixedLengthResponse(
            NanoHTTPD.Response.Status.OK,
            "text/html; charset=utf-8",
            html,
        ).apply {
            addHeader("Cache-Control", "no-store")
            addHeader("X-Content-Type-Options", "nosniff")
        }

    private fun buildFragmentBridgeHtml(providerName: String): String {
        val safeName = htmlEscape(providerName)
        return """
            <!doctype html>
            <html lang="en">
            <head>
              <meta charset="utf-8" />
              <meta name="viewport" content="width=device-width,initial-scale=1" />
              <title>Completing $safeName sign-in</title>
              <style>
                body{font-family:system-ui,-apple-system,sans-serif;background:#111318;color:#f1f3f8;
                display:flex;align-items:center;justify-content:center;min-height:100vh;margin:0;padding:24px;}
                .card{max-width:420px;width:100%;background:#1b1f27;border-radius:18px;padding:28px;text-align:center;}
                p{color:#a8b0bf;font-size:14px;}
              </style>
            </head>
            <body>
              <div class="card">
                <h2>Completing $safeName sign-in</h2>
                <p id="msg">Finishing secure handoff to Hikaru...</p>
              </div>
              <script>
                (function(){
                  var h = window.location.hash || "";
                  if (h.length > 1) {
                    window.location.replace("/fragment?" + h.substring(1));
                  } else {
                    document.getElementById("msg").textContent =
                      "No authorization parameters received. You may close this tab and try again in Hikaru.";
                  }
                })();
              </script>
            </body>
            </html>
        """.trimIndent()
    }

    private fun buildOutcomeHtml(
        title: String,
        subtitle: String,
        isSuccess: Boolean,
    ): String {
        val safeTitle = htmlEscape(title)
        val safeSub = htmlEscape(subtitle)
        val badgeColor = if (isSuccess) "#16a34a" else "#dc2626"
        val badgeText = if (isSuccess) "Success" else "Sign-in issue"
        return """
            <!doctype html>
            <html lang="en">
            <head>
              <meta charset="utf-8" />
              <meta name="viewport" content="width=device-width,initial-scale=1" />
              <title>$safeTitle</title>
              <style>
                body{font-family:system-ui,-apple-system,sans-serif;background:#111318;color:#f1f3f8;
                display:flex;align-items:center;justify-content:center;min-height:100vh;margin:0;padding:24px;}
                .card{max-width:420px;width:100%;background:#1b1f27;border-radius:20px;padding:28px;
                text-align:center;box-shadow:0 16px 40px rgba(0,0,0,.45);}
                .pill{display:inline-block;padding:5px 12px;border-radius:999px;font-size:12px;
                font-weight:600;background:$badgeColor;color:#fff;margin-bottom:14px;}
                h2{margin:0 0 10px 0;font-size:20px;}
                p{margin:0 0 22px 0;color:#b2bac8;font-size:14px;line-height:1.5;}
                a.btn{display:inline-block;background:#3b82f6;color:#fff;text-decoration:none;
                padding:12px 22px;border-radius:12px;font-weight:600;font-size:14px;}
              </style>
            </head>
            <body>
              <div class="card">
                <div class="pill">$badgeText</div>
                <h2>$safeTitle</h2>
                <p>$safeSub</p>
                <a class="btn" href="$RETURN_DEEP_LINK">Return to Hikaru</a>
              </div>
              <script>
                setTimeout(function(){ window.location.replace("$RETURN_DEEP_LINK"); }, 450);
              </script>
            </body>
            </html>
        """.trimIndent()
    }

    private fun htmlEscape(raw: String): String = buildString(raw.length) {
        for (ch in raw) {
            when (ch) {
                '&' -> append("&amp;")
                '<' -> append("&lt;")
                '>' -> append("&gt;")
                '"' -> append("&quot;")
                '\'' -> append("&#39;")
                else -> append(ch)
            }
        }
    }
}
