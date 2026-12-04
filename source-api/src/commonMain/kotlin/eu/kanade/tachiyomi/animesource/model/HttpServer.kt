package eu.kanade.tachiyomi.animesource.model

import fi.iki.elonen.NanoHTTPD

open class HttpServer : NanoHTTPD(LOOPBACK_HOST, 0) {
    val url: String
        get() = "http://$LOOPBACK_HOST:$listeningPort"

    fun isRunning(): Boolean {
        return isRunning
    }

    @Volatile
    private var isRunning = false

    override fun start() {
        try {
            super.start()
            isRunning = true
        } catch (_: Exception) {
        }
    }

    override fun stop() {
        super.stop()
        isRunning = false
    }

    companion object {
        private const val LOOPBACK_HOST = "127.0.0.1"
        const val PLACEHOLDER_URL = "http://localhost:1"
    }
}
