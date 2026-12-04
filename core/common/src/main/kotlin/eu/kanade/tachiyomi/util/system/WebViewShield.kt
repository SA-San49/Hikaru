package eu.kanade.tachiyomi.util.system

import android.net.Uri
import android.os.SystemClock
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import java.io.ByteArrayInputStream
import java.util.Locale

/**
 * High-performance WebView shield providing:
 * 1. O(1) domain-suffix ad, tracker, popunder, and malvertising blocking
 *    (curated from EasyList, EasyPrivacy, HaGeZi, uBlock Origin Badware/Popups, and AdGuard).
 * 2. Slow-internet Turbo Mode (blocks heavy third-party fonts/widgets/beacons, and in
 *    background Cloudflare mode blocks non-challenge media/images/fonts for faster clearance).
 * 3. Multi-layered anti-popup, anti-redirect, and anti-false-redirect protection
 *    (navigation guard + anti-hijack / anti-overlay JavaScript shield).
 */
object WebViewShield {

    private const val HTTP_OK = 200
    private const val HTTP_NO_CONTENT = 204
    private const val MIN_DOMAIN_PARTS = 2
    private const val MULTI_PART_TLD_MIN_PARTS = 3
    private const val THREE_PART_TLD_MIN_PARTS = 4
    private const val IPV4_DOT_COUNT = 3
    private const val MAX_CACHE_SECONDS = 86400
    private const val USER_GESTURE_REDIRECT_WINDOW_MS = 5_000L
    private const val LONG_SUSPICIOUS_HOST_LENGTH = 22

    private val EMPTY_BYTES = ByteArray(0)
    private val EMPTY_JS_BYTES = "/* blocked */".toByteArray(Charsets.UTF_8)
    private val EMPTY_CSS_BYTES = "/* blocked */".toByteArray(Charsets.UTF_8)

    private val BLOCKED_RESPONSE_HEADERS = mapOf(
        "Cache-Control" to "public, max-age=$MAX_CACHE_SECONDS",
        "X-Hikaru-Shield" to "blocked",
    )

    /**
     * Curated high-impact ad, popunder, click-hijack, malvertising, shortener, and analytics hosts.
     * Matched in O(depth) by walking dot-separated host suffixes.
     */
    private val BLOCKED_HOSTS: Set<String> = hashSetOf(
        // Major ad networks, RTB & DSP exchanges
        "doubleclick.net",
        "googlesyndication.com",
        "googleadservices.com",
        "adservice.google.com",
        "pagead2.googlesyndication.com",
        "tpc.googlesyndication.com",
        "fundingchoicesmessages.google.com",
        "amazon-adsystem.com",
        "adnxs.com",
        "appnexus.com",
        "criteo.com",
        "criteo.net",
        "rubiconproject.com",
        "pubmatic.com",
        "openx.net",
        "casalemedia.com",
        "indexww.com",
        "smartadserver.com",
        "adform.net",
        "bidswitch.net",
        "sharethrough.com",
        "triplelift.com",
        "33across.com",
        "lijit.com",
        "sovrn.com",
        "media.net",
        "yieldmo.com",
        "teads.tv",
        "outbrain.com",
        "taboola.com",
        "mgid.com",
        "revcontent.com",
        "zergnet.com",
        "zemanta.com",
        "adroll.com",
        "adcolony.com",
        "applovin.com",
        "unityads.unity3d.com",
        "vungle.com",
        "inmobi.com",
        "mopub.com",
        "chartboost.com",
        "ironsrc.com",
        "supersonicads.com",
        "startappservice.com",
        "flurry.com",
        "tapjoy.com",
        "fyber.com",
        "smaato.net",
        "advertising.com",
        "adsrvr.org",
        "rlcdn.com",
        "bluekai.com",
        "krxd.net",
        "demdex.net",
        "everesttech.net",
        "mathtag.com",
        "turn.com",
        "quantserve.com",
        "scorecardresearch.com",
        "moatads.com",
        "doubleverify.com",
        "adsafeprotected.com",
        "2mdn.net",
        "admob.com",
        "adition.com",
        "adtechus.com",
        "serving-sys.com",
        "flashtalking.com",
        "innovid.com",
        "spotxchange.com",
        "springserve.com",
        "connatix.com",
        "aniview.com",
        "primis.tech",
        "vdo.ai",
        "brid.tv",
        "playwire.com",
        "ezoic.net",
        "ezodn.com",
        "mediavine.com",
        "adthrive.com",
        "raptive.com",
        "snigelweb.com",
        "freestar.com",
        "nitropay.com",
        "buysellads.com",
        "carbonads.net",
        "bidgear.com",
        // Anime & streaming site popunder, click-hijack & malvertising networks
        "popads.net",
        "popcash.net",
        "propellerads.com",
        "propellerclick.com",
        "propu.sh",
        "monetag.com",
        "alwingulla.com",
        "glizauvo.net",
        "in-page-push.com",
        "adsterra.com",
        "highperformanceformat.com",
        "highcpmgate.com",
        "profitablegate.com",
        "effectivegatecpm.com",
        "topcreativeformat.com",
        "brutalprofit.com",
        "hilltopads.net",
        "hilltopads.com",
        "exoclick.com",
        "exosrv.com",
        "realsrv.com",
        "magsrv.com",
        "pemsrv.com",
        "juicyads.com",
        "trafficjunky.net",
        "trafficjunky.com",
        "trafficfactory.biz",
        "clickadu.com",
        "clickadu.net",
        "admaven.com",
        "ad-maven.com",
        "dolohen.com",
        "pushame.com",
        "pushub.net",
        "notifpush.com",
        "pushengage.com",
        "onesignal.com",
        "webpushs.com",
        "sendpulse.com",
        "gravitec.net",
        "adskeeper.com",
        "adskeeper.co.uk",
        "a-ads.com",
        "coinzilla.com",
        "bitmedia.io",
        "acscdn.com",
        "adsco.re",
        "adspyglass.com",
        "betteradsystem.com",
        "clickadilla.com",
        "galaksion.com",
        "kadam.net",
        "mondiad.com",
        "mybid.io",
        "richpush.co",
        "rollerads.com",
        "tsyndicate.com",
        "trafficstars.com",
        "zeropark.com",
        "popunderjs.com",
        "onclkds.com",
        "onclickalgo.com",
        "onclickmega.com",
        "onclickmax.com",
        "onclicktop.com",
        "clksite.com",
        "clkrev.com",
        "go2cloud.org",
        "voluumtrk.com",
        "bemobtracks.com",
        "binom.org",
        "redtrack.io",
        "dtscout.com",
        "amung.us",
        "histats.com",
        "statcounter.com",
        "wpadmngr.com",
        "rtmark.net",
        "bcloudhost.com",
        "wayfarerorthodox.com",
        "preferencenail.com",
        "hereditytuck.com",
        "whirlwindshove.com",
        "syndication.realsrv.com",
        "syndication.exosrv.com",
        "syndication.exdynsrv.com",
        "exdynsrv.com",
        "chaturbate.com",
        "stripchat.com",
        "bongacams.com",
        "livejasmin.com",
        "1xbet.com",
        "melbet.com",
        "mostbet.com",
        "betwinner.com",
        // Ad shorteners & forced redirect gates
        "adf.ly",
        "shink.in",
        "ouo.io",
        "ouo.press",
        "bc.vc",
        "linkvertise.com",
        "shrinkme.io",
        "exe.io",
        "fc.lc",
        "clk.sh",
        "za.gl",
        "cuty.io",
        "gplinks.co",
        "droplink.co",
        "shorte.st",
        "gestyy.com",
        "festyy.com",
        "destyy.com",
        // Analytics, telemetry, session replay & social bloat (big speedup on slow internet)
        "google-analytics.com",
        "googletagmanager.com",
        "googletagservices.com",
        "clarity.ms",
        "hotjar.com",
        "hotjar.io",
        "fullstory.com",
        "mouseflow.com",
        "crazyegg.com",
        "luckyorange.com",
        "mixpanel.com",
        "segment.io",
        "segment.com",
        "amplitude.com",
        "heap.io",
        "intercom.io",
        "crisp.chat",
        "tawk.to",
        "zendesk.com",
        "zdassets.com",
        "newrelic.com",
        "nr-data.net",
        "sentry.io",
        "bugsnag.com",
        "datadoghq.com",
        "branch.io",
        "appsflyer.com",
        "adjust.com",
        "kochava.com",
        "singular.net",
        "connect.facebook.net",
        "pixel.facebook.com",
        "analytics.tiktok.com",
        "ads-twitter.com",
        "static.cloudflareinsights.com",
        "cloudflareinsights.com",
        "disqus.com",
        "disquscdn.com",
        "platform.twitter.com",
        "platform.instagram.com",
        "addthis.com",
        "sharethis.com",
        "addtoany.com",
        "mc.yandex.ru",
        "top-fwz1.mail.ru",
        "counter.yadro.ru",
        "subscribers.com",
        "static.ads-twitter.com",
        "bat.bing.com",
        "snap.licdn.com",
        "px.ads.linkedin.com",
        "ct.pinterest.com",
        "sc-static.net",
        "tr.snapchat.com",
        "alb.reddit.com",
        "mc.yandex.ru",
        "an.yandex.ru",
        "addthis.com",
        "sharethis.com",
        "addtoany.com",
        "disqus.com",
        "disquscdn.com",
        "cloudflareinsights.com",
        "static.cloudflareinsights.com",
    )

    /**
     * Hosts required for Cloudflare/DDoS/CAPTCHA verification and legitimate OAuth/account logins.
     */
    private val ALLOWLISTED_CHALLENGE_AND_AUTH_HOSTS: Set<String> = hashSetOf(
        "cloudflare.com",
        "challenges.cloudflare.com",
        "hcaptcha.com",
        "recaptcha.net",
        "gstatic.com",
        "ddos-guard.net",
        "accounts.google.com",
        "google.com",
        "anilist.co",
        "myanimelist.net",
        "kitsu.io",
        "kitsu.app",
        "simkl.com",
        "shikimori.one",
        "discord.com",
        "discordapp.com",
        "github.com",
        "dropbox.com",
        "mega.nz",
        "t.me",
        "telegram.org",
    )

    private val CHALLENGE_ONLY_HOSTS: Set<String> = hashSetOf(
        "cloudflare.com",
        "challenges.cloudflare.com",
        "hcaptcha.com",
        "recaptcha.net",
        "gstatic.com",
        "ddos-guard.net",
    )

    private val BLOCKED_URL_PATTERNS: List<String> = listOf(
        "/pagead/",
        "/gpt/pubads",
        "/gtag/js",
        "/gtm.js",
        "/fbevents.js",
        "/popunder",
        "/popads",
        "/adserver",
        "/adclick",
        "/adview",
        "/banner_ad",
        "/sponsor_ad",
        "/vast.xml",
        "/vpaid",
        "/ima3.js",
        "/prebid",
        "prebid.js",
        "popunder.js",
        "/afu.php",
        "/fuckadblock",
        "/blockadblock",
        "adblock-detect",
        "/cdn-cgi/rum",
    )

    private val REDIRECT_GATE_PATHS: List<String> = listOf(
        "/afu.php",
        "/redirect.php",
        "/go.php",
        "/click.php",
        "/out.php",
        "/jump.php",
        "/track.php",
        "/r.php",
        "/visit.php",
        "/adclick",
        "/popunder",
        "/clickout",
    )

    private val AD_TRACKING_QUERY_PARAMS: List<String> = listOf(
        "clickid=",
        "subid=",
        "zoneid=",
        "aff_id=",
        "bannerid=",
        "adid=",
        "popunder=",
        "utm_campaign=pop",
    )

    private val SUSPICIOUS_AD_TLDS: Set<String> = hashSetOf(
        "xyz", "top", "click", "cfd", "icu", "buzz", "monster", "sbs", "rest",
        "quest", "bond", "cyou", "cam", "bar", "fit", "loan", "work", "bid",
        "gdn", "racing", "win", "date", "faith", "review", "trade", "party",
        "cricket", "science", "accountant",
    )

    private val MEDIA_STREAM_EXTENSIONS: List<String> = listOf(
        ".m3u8", ".mpd", ".ts", ".m4s", ".mp4", ".webm", ".mkv", ".vtt", ".srt", ".ass",
    )

    private val FONT_EXTENSIONS: List<String> = listOf(
        ".woff2", ".woff", ".ttf", ".otf", ".eot",
    )

    private val TURBO_FONT_HOSTS: Set<String> = hashSetOf(
        "fonts.googleapis.com",
        "fonts.gstatic.com",
        "use.fontawesome.com",
        "kit.fontawesome.com",
        "use.typekit.net",
    )

    private val HEAVY_NON_CHALLENGE_EXTENSIONS: List<String> = listOf(
        ".woff2", ".woff", ".ttf", ".otf", ".eot",
        ".mp4", ".webm", ".mkv", ".avi", ".mov", ".mp3", ".ogg", ".wav",
        ".jpg", ".jpeg", ".png", ".gif", ".webp", ".avif", ".bmp", ".ico",
    )

    private val MULTI_PART_PUBLIC_SUFFIXES: Set<String> = hashSetOf(
        "co.uk", "org.uk", "ac.uk", "gov.uk", "me.uk", "ltd.uk", "plc.uk",
        "com.au", "net.au", "org.au", "edu.au", "gov.au",
        "co.jp", "ne.jp", "or.jp", "go.jp", "ac.jp", "ed.jp",
        "com.cn", "net.cn", "org.cn", "edu.cn", "gov.cn",
        "com.br", "net.br", "org.br", "com.mx", "org.mx",
        "co.kr", "or.kr", "ne.kr", "co.in", "net.in", "org.in",
        "co.id", "or.id", "web.id", "com.tw", "org.tw", "com.hk", "org.hk",
        "com.sg", "org.sg", "com.my", "org.my", "com.ph", "org.ph", "com.pk",
        "co.th", "in.th", "or.th", "com.vn", "org.vn", "com.bd",
        "com.tr", "org.tr", "com.ar", "com.co", "com.pe", "com.ve", "com.ec", "com.uy",
        "co.nz", "net.nz", "org.nz", "co.za", "org.za", "co.il", "org.il",
        "com.sa", "com.eg", "com.ng", "com.ua", "org.ua", "com.pl", "net.pl", "org.pl",
        "com.ru", "net.ru", "org.ru", "pp.ru", "com.es", "org.es", "nom.es",
        "com.pt", "com.gr", "com.ro", "com.hr", "com.cy", "com.mt",
        // Multi-tenant hosting & dynamic DNS suffixes where each subdomain is an independent site
        "github.io", "gitlab.io", "pages.dev", "workers.dev", "netlify.app", "vercel.app",
        "web.app", "firebaseapp.com", "appspot.com", "herokuapp.com", "onrender.com",
        "fly.dev", "railway.app", "blogspot.com", "wordpress.com", "tumblr.com",
        "wixsite.com", "weebly.com", "carrd.co", "notion.site", "s3.amazonaws.com",
        "cloudfront.net", "azurewebsites.net", "storage.googleapis.com", "r2.dev",
        "b-cdn.net", "eu.org", "ddns.net", "duckdns.org", "no-ip.org", "myshopify.com",
        "substack.com", "medium.com",
    )

    /**
     * Checks if [host] or any of its parent domains is in [BLOCKED_HOSTS].
     * Runs in O(dot_depth) without allocations beyond substring slices.
     */
    fun isBlockedHost(host: String?): Boolean {
        if (host.isNullOrBlank()) return false
        val cleanHost = host.lowercase(Locale.ENGLISH).trimEnd('.')
        if (cleanHost in BLOCKED_HOSTS) return true
        var dotIndex = cleanHost.indexOf('.')
        while (dotIndex != -1 && dotIndex + 1 < cleanHost.length) {
            val suffix = cleanHost.substring(dotIndex + 1)
            if (suffix in BLOCKED_HOSTS) return true
            dotIndex = cleanHost.indexOf('.', dotIndex + 1)
        }
        return false
    }

    fun isAuthOrChallengeHost(host: String?): Boolean {
        return matchesHostSet(host, ALLOWLISTED_CHALLENGE_AND_AUTH_HOSTS)
    }

    fun isChallengeUrl(url: String?): Boolean {
        if (url.isNullOrBlank()) return false
        val uri = try {
            Uri.parse(url)
        } catch (_: Exception) {
            return false
        }
        val host = uri.host?.lowercase(Locale.ENGLISH)
        val path = uri.path?.lowercase(Locale.ENGLISH).orEmpty()
        return matchesHostSet(host, CHALLENGE_ONLY_HOSTS) ||
            path.contains("/cdn-cgi/challenge") ||
            path.contains("/turnstile")
    }

    /**
     * Evaluates a sub-resource request inside `shouldInterceptRequest`.
     * Returns a surrogate empty [WebResourceResponse] if blocked, or `null` to let WebView load it.
     */
    fun shouldBlockRequest(
        request: WebResourceRequest,
        pageUrl: String?,
        turboMode: Boolean = false,
        isChallengeOnly: Boolean = false,
    ): WebResourceResponse? {
        if (request.isForMainFrame) {
            // Android WebView does not call shouldOverrideUrlLoading for POST form submissions.
            // Guard cross-site POST navigations targeting blocked or suspicious ad destinations.
            if (request.method.equals("POST", ignoreCase = true)) {
                val postUri = request.url ?: return null
                val postScheme = postUri.scheme?.lowercase(Locale.ENGLISH)
                if (postScheme != "http" && postScheme != "https") {
                    return createBlockedResponse("")
                }
                val postHost = postUri.host?.lowercase(Locale.ENGLISH) ?: return null
                if (isAuthOrChallengeHost(postHost)) return null
                if (isBlockedHost(postHost)) {
                    return createBlockedResponse(postUri.path?.lowercase(Locale.ENGLISH).orEmpty())
                }
                val originHost = extractHost(pageUrl)
                val isCrossSite = originHost != null && registrableDomain(postHost) != registrableDomain(originHost)
                if (isCrossSite) {
                    val postPath = postUri.path?.lowercase(Locale.ENGLISH).orEmpty()
                    val postUrlLower = postUri.toString().lowercase(Locale.ENGLISH)
                    if (
                        isChallengeOnly ||
                        !request.hasGesture() ||
                        isSuspiciousRedirectDestination(postHost, postPath, postUrlLower)
                    ) {
                        return createBlockedResponse(postPath)
                    }
                }
            }
            return null
        }

        val uri = request.url ?: return null
        val scheme = uri.scheme?.lowercase(Locale.ENGLISH) ?: return null
        if (scheme != "http" && scheme != "https") return null

        val host = uri.host?.lowercase(Locale.ENGLISH) ?: return null
        val urlString = uri.toString()
        val urlLower = urlString.lowercase(Locale.ENGLISH)
        val pathLower = uri.path?.lowercase(Locale.ENGLISH).orEmpty()

        // Always allow Cloudflare/CAPTCHA verification endpoints
        if (matchesHostSet(host, CHALLENGE_ONLY_HOSTS) || pathLower.contains("/cdn-cgi/challenge")) {
            return null
        }

        // 0. Drop speculative browser prefetch/prerender requests that waste slow-network bandwidth
        val headers = request.requestHeaders
        if (headers != null && isSpeculativePrefetch(headers)) {
            return createBlockedResponse(pathLower)
        }

        // 1. Exact/suffix domain match against ad, popunder, malvertising, and analytics blocklist
        if (isBlockedHost(host) || pathLower.endsWith(".map") || pathLower.startsWith("/cdn-cgi/rum")) {
            return createBlockedResponse(pathLower)
        }

        val pageHost = extractHost(pageUrl)
        val isThirdParty = pageHost != null && registrableDomain(host) != registrableDomain(pageHost)

        // 2. Background Cloudflare bypass mode: drop heavy non-challenge assets to solve 3-5x faster on slow internet
        if (isChallengeOnly) {
            val isHeavyAsset = HEAVY_NON_CHALLENGE_EXTENSIONS.any { pathLower.endsWith(it) }
            if (isHeavyAsset && !pathLower.contains("captcha") && !pathLower.contains("challenge")) {
                return createBlockedResponse(pathLower)
            }
        }

        // Protect legitimate video/subtitle streams from heuristic path rules
        val isMediaStream = MEDIA_STREAM_EXTENSIONS.any { pathLower.endsWith(it) }
        if (!isMediaStream) {
            // 3. URL path heuristic rules (EasyList/uBO patterns)
            if (BLOCKED_URL_PATTERNS.any { urlLower.contains(it) }) {
                return createBlockedResponse(pathLower)
            }

            // 4. Third-party ad script/iframe heuristics
            if (isThirdParty && isSuspiciousAdSubresource(host, pathLower, urlLower)) {
                return createBlockedResponse(pathLower)
            }

            // 5. Slow-internet Turbo Mode: skip third-party web fonts & decorative animated GIFs
            // so First Contentful Paint renders immediately with crisp system fonts.
            if (turboMode && isThirdParty) {
                val isThirdPartyFont = matchesHostSet(host, TURBO_FONT_HOSTS) ||
                    FONT_EXTENSIONS.any { pathLower.endsWith(it) }
                if (isThirdPartyFont || pathLower.endsWith(".gif")) {
                    return createBlockedResponse(pathLower)
                }
            }
        }

        return null
    }

    /**
     * Evaluates a top-level or iframe navigation inside `shouldOverrideUrlLoading`.
     * Returns `true` to BLOCK the navigation/redirect, or `false` to allow it.
     */
    fun shouldBlockNavigation(
        request: WebResourceRequest,
        currentPageUrl: String?,
        initialUrl: String?,
        hasFinishedInitialLoad: Boolean,
        isChallengeOnly: Boolean = false,
        lastUserGestureAtMs: Long = 0L,
        nowMs: Long = SystemClock.elapsedRealtime(),
    ): Boolean {
        val uri = request.url ?: return true
        val urlStr = uri.toString()
        val scheme = uri.scheme?.lowercase(Locale.ENGLISH).orEmpty()

        // Allow blob downloads/streams to proceed natively
        if (urlStr.startsWith("blob:http", ignoreCase = true)) {
            return false
        }

        // Block ALL non-HTTP(S) external app traps (intent://, market://, tel:, sms:, data:, javascript:, etc.)
        if (scheme != "http" && scheme != "https") {
            return true
        }

        val targetHost = uri.host?.lowercase(Locale.ENGLISH) ?: return true
        val urlLower = urlStr.lowercase(Locale.ENGLISH)
        val pathLower = uri.path?.lowercase(Locale.ENGLISH).orEmpty()

        // Block Google Play Store ad hijacks unless user explicitly opened Play Store
        val initialHost = extractHost(initialUrl)
        if (targetHost == "play.google.com" && initialHost != "play.google.com") {
            return true
        }

        // Always block known ad, popunder, malvertising, and ad-shortener hosts (even with user gesture!)
        if (isBlockedHost(targetHost)) {
            return true
        }

        val originHost = extractHost(currentPageUrl) ?: initialHost
        val sameSite = originHost == null || registrableDomain(targetHost) == registrableDomain(originHost)
        if (sameSite) {
            // Even same-site, block explicit ad redirect gate paths if query has ad tracking params
            val isGate = REDIRECT_GATE_PATHS.any { pathLower.contains(it) }
            val hasAdParams = AD_TRACKING_QUERY_PARAMS.any { urlLower.contains(it) }
            return isGate && hasAdParams
        }

        // Allow trusted challenge/CAPTCHA and OAuth login domains
        if (isAuthOrChallengeHost(targetHost)) {
            return false
        }

        val isSuspiciousDestination = isSuspiciousRedirectDestination(targetHost, pathLower, urlLower)
        if (isSuspiciousDestination) {
            // Block clickjacked / first-tap false redirects even when hasGesture() is true
            return true
        }

        // In challenge-only mode (Cloudflare interceptor), block ALL cross-domain navigations
        // outside trusted auth/challenge hosts (including redirects during startup).
        if (isChallengeOnly) {
            return true
        }

        // Apply no-gesture cross-domain redirect blocking only to main-frame navigations so
        // legitimate cross-origin iframes (e.g. embedded players) continue loading, while
        // still allowing user-clicked cross-domain HTTP redirect chains within a short window.
        if (request.isForMainFrame && !request.hasGesture()) {
            val isUserInitiatedRedirectChain = request.isRedirect &&
                lastUserGestureAtMs > 0L &&
                (nowMs - lastUserGestureAtMs) in 0L..USER_GESTURE_REDIRECT_WINDOW_MS
            val isLegitInitialMigration = request.isRedirect && !hasFinishedInitialLoad
            if (!isUserInitiatedRedirectChain && !isLegitInitialMigration) {
                return true
            }
        }

        return false
    }

    /**
     * Checks whether a JavaScript dialog message looks like a scam/ad trap.
     */
    fun isScamDialogMessage(message: String?): Boolean {
        if (message.isNullOrBlank()) return false
        val lower = message.lowercase(Locale.ENGLISH)
        return lower.contains("virus") ||
            lower.contains("infected") ||
            lower.contains("congratulations") ||
            lower.contains("won a ") ||
            lower.contains("claim your prize") ||
            lower.contains("update your browser") ||
            lower.contains("clean your device") ||
            lower.contains("leave this site")
    }

    private fun isSpeculativePrefetch(headers: Map<String, String>): Boolean {
        for ((key, value) in headers) {
            if (key.equals("Purpose", ignoreCase = true) ||
                key.equals("Sec-Purpose", ignoreCase = true) ||
                key.equals("X-Purpose", ignoreCase = true)
            ) {
                val v = value.lowercase(Locale.ENGLISH)
                if (v.contains("prefetch") || v.contains("prerender") || v.contains("preview")) {
                    return true
                }
            }
        }
        return false
    }

    private fun isSuspiciousAdSubresource(host: String, pathLower: String, urlLower: String): Boolean {
        if (host.startsWith("ads.") || host.startsWith("ad.") || host.startsWith("adserver.") ||
            host.startsWith("pop.") || host.startsWith("pops.") || host.startsWith("tracker.") ||
            host.startsWith("metrics.") || host.startsWith("telemetry.")
        ) {
            return true
        }
        val isRedirectGate = REDIRECT_GATE_PATHS.any { pathLower.contains(it) }
        val hasAdParams = AD_TRACKING_QUERY_PARAMS.any { urlLower.contains(it) }
        return isRedirectGate || hasAdParams
    }

    private fun isSuspiciousRedirectDestination(host: String, pathLower: String, urlLower: String): Boolean {
        val tld = host.substringAfterLast('.', "")
        val hasAdParams = AD_TRACKING_QUERY_PARAMS.any { urlLower.contains(it) }
        val hasRedirectGate = REDIRECT_GATE_PATHS.any { pathLower.contains(it) }
        if (hasRedirectGate || hasAdParams) return true
        if (tld in SUSPICIOUS_AD_TLDS && (urlLower.contains("?") || host.length > LONG_SUSPICIOUS_HOST_LENGTH)) return true
        return host.startsWith("ads.") || host.startsWith("pop.") || host.startsWith("click.") ||
            host.startsWith("go.") || host.startsWith("track.") || host.startsWith("trk.")
    }

    private fun createBlockedResponse(pathLower: String): WebResourceResponse {
        return when {
            pathLower.endsWith(".js") -> WebResourceResponse(
                "application/javascript",
                "utf-8",
                HTTP_OK,
                "OK",
                BLOCKED_RESPONSE_HEADERS,
                ByteArrayInputStream(EMPTY_JS_BYTES),
            )
            pathLower.endsWith(".css") -> WebResourceResponse(
                "text/css",
                "utf-8",
                HTTP_OK,
                "OK",
                BLOCKED_RESPONSE_HEADERS,
                ByteArrayInputStream(EMPTY_CSS_BYTES),
            )
            else -> WebResourceResponse(
                "text/plain",
                "utf-8",
                HTTP_NO_CONTENT,
                "No Content",
                BLOCKED_RESPONSE_HEADERS,
                ByteArrayInputStream(EMPTY_BYTES),
            )
        }
    }

    private fun matchesHostSet(host: String?, set: Set<String>): Boolean {
        if (host.isNullOrBlank()) return false
        val cleanHost = host.lowercase(Locale.ENGLISH).trimEnd('.')
        if (cleanHost in set) return true
        var dotIndex = cleanHost.indexOf('.')
        while (dotIndex != -1 && dotIndex + 1 < cleanHost.length) {
            val suffix = cleanHost.substring(dotIndex + 1)
            if (suffix in set) return true
            dotIndex = cleanHost.indexOf('.', dotIndex + 1)
        }
        return false
    }

    private fun extractHost(url: String?): String? {
        if (url.isNullOrBlank()) return null
        return try {
            Uri.parse(url).host?.lowercase(Locale.ENGLISH)
        } catch (_: Exception) {
            null
        }
    }

    /**
     * Computes a lightweight registrable domain (eTLD+1) for same-site comparison.
     */
    fun registrableDomain(host: String): String {
        val clean = host.lowercase(Locale.ENGLISH).trimEnd('.')
        if (clean.contains(':') || isIpv4Literal(clean)) return clean
        val parts = clean.split('.')
        if (parts.size <= MIN_DOMAIN_PARTS) return clean
        val lastTwo = "${parts[parts.size - 2]}.${parts[parts.size - 1]}"
        if (parts.size >= THREE_PART_TLD_MIN_PARTS) {
            val lastThree = "${parts[parts.size - 3]}.$lastTwo"
            if (lastThree in MULTI_PART_PUBLIC_SUFFIXES) {
                return "${parts[parts.size - 4]}.$lastThree"
            }
        }
        return if (lastTwo in MULTI_PART_PUBLIC_SUFFIXES && parts.size >= MULTI_PART_TLD_MIN_PARTS) {
            "${parts[parts.size - 3]}.$lastTwo"
        } else {
            lastTwo
        }
    }

    private fun isIpv4Literal(host: String): Boolean {
        if (host.isEmpty()) return false
        var dots = 0
        for (ch in host) {
            if (ch == '.') {
                dots++
            } else if (ch !in '0'..'9') {
                return false
            }
        }
        return dots == IPV4_DOT_COUNT
    }

    /**
     * Lightweight, non-breaking anti-popup, anti-hijack, and cosmetic ad-hiding script.
     * Skips Cloudflare/CAPTCHA pages automatically so Turnstile challenges remain intact.
     */
    val ANTI_AD_REDIRECT_JS: String = """
        (function() {
            try {
                if (window.__hikaruShieldActive) return;
                var host = (location && location.hostname || '').toLowerCase();
                if (host.indexOf('cloudflare') !== -1 || host.indexOf('hcaptcha') !== -1 || host.indexOf('recaptcha') !== -1) return;
                window.__hikaruShieldActive = true;

                // 1. Neutralize window.open popups/popunders without crashing ad scripts
                var fakeWin = {
                    closed: false,
                    focus: function() {},
                    blur: function() {},
                    close: function() { this.closed = true; },
                    postMessage: function() {},
                    location: { href: '', assign: function() {}, replace: function() {} }
                };
                try {
                    Object.defineProperty(window, 'open', {
                        configurable: false,
                        writable: false,
                        value: function() { return fakeWin; }
                    });
                } catch (e) {
                    window.open = function() { return fakeWin; };
                }

                // 2. Block exit-trap beforeunload dialogs & Notification spam prompts
                var origAddEvent = EventTarget.prototype.addEventListener;
                EventTarget.prototype.addEventListener = function(type, listener, options) {
                    if (type === 'beforeunload') return;
                    return origAddEvent.call(this, type, listener, options);
                };
                try {
                    Object.defineProperty(window, 'onbeforeunload', {
                        get: function() { return null; },
                        set: function() {}
                    });
                } catch (e) {}
                if (window.Notification && window.Notification.requestPermission) {
                    window.Notification.requestPermission = function() { return Promise.resolve('denied'); };
                }

                // 3. Block programmatic synthetic cross-origin target=_blank click popunders
                var origAnchorClick = HTMLAnchorElement.prototype.click;
                HTMLAnchorElement.prototype.click = function() {
                    try {
                        var href = this.getAttribute('href') || '';
                        var target = (this.getAttribute('target') || '').toLowerCase();
                        if (target === '_blank' && href && href.indexOf('http') === 0) {
                            var destHost = new URL(href, location.href).hostname.toLowerCase();
                            if (destHost !== host) return;
                        }
                    } catch (e) {}
                    return origAnchorClick.apply(this, arguments);
                };

                // 4. Strip external meta-refresh false redirects
                function cleanMetaRefresh() {
                    var metas = document.querySelectorAll('meta[http-equiv="refresh" i]');
                    for (var i = 0; i < metas.length; i++) {
                        var content = metas[i].getAttribute('content') || '';
                        var match = content.match(/url\s*=\s*['"]?([^'";\s]+)/i);
                        if (match && match[1]) {
                            try {
                                var dest = new URL(match[1], location.href);
                                if (dest.hostname.toLowerCase() !== host) {
                                    metas[i].remove();
                                }
                            } catch (e) {}
                        }
                    }
                }

                // 5. Cosmetic ad container hiding CSS
                function injectCosmeticCss() {
                    if (document.getElementById('hikaru-shield-css')) return;
                    var style = document.createElement('style');
                    style.id = 'hikaru-shield-css';
                    style.textContent = [
                        'ins.adsbygoogle,',
                        '[id^="google_ads_iframe"],',
                        '[id^="div-gpt-ad"],',
                        '.adsbygoogle,',
                        '[class*="popunder"],',
                        '[id*="popunder"],',
                        'iframe[src*="doubleclick.net"],',
                        'iframe[src*="googlesyndication.com"],',
                        'iframe[src*="exoclick"],',
                        'iframe[src*="adsterra"],',
                        'iframe[src*="popads"],',
                        'iframe[src*="propeller"],',
                        'iframe[src*="juicyads"],',
                        'iframe[src*="trafficjunky"]',
                        '{ display: none !important; visibility: hidden !important; ' +
                        'pointer-events: none !important; height: 0 !important; width: 0 !important; }'
                    ].join('');
                    (document.head || document.documentElement).appendChild(style);
                }

                // 6. Zero-reflow hijack overlay inspection (only inspects single elements or newly added nodes)
                function isTransparentHijackOverlay(el) {
                    if (!el || el.nodeType !== 1 || el.id === 'hikaru-shield-css') return false;
                    var tag = el.tagName;
                    if (tag !== 'DIV' && tag !== 'A' && tag !== 'SECTION' && tag !== 'INS') return false;
                    if (el.childElementCount > 4) return false;
                    var textLen = (el.textContent || '').trim().length;
                    if (textLen > 0) return false;
                    if (el.querySelector('video, iframe, input, form, button')) return false;
                    var cs = window.getComputedStyle(el);
                    if (cs.position !== 'fixed' && cs.position !== 'absolute') return false;
                    var z = parseInt(cs.zIndex, 10);
                    if (isNaN(z) || z < 999) return false;
                    var vw = window.innerWidth || 360;
                    var vh = window.innerHeight || 640;
                    var rect = el.getBoundingClientRect();
                    if (rect.width < vw * 0.65 || rect.height < vh * 0.65) return false;
                    var opacity = parseFloat(cs.opacity);
                    var bg = cs.backgroundColor || '';
                    return opacity < 0.05 || bg === 'transparent' || bg === 'rgba(0, 0, 0, 0)';
                }

                // O(1) capture-phase tap guard: instantly destroys clickjack overlays on tap with 0 load-time cost
                document.addEventListener('click', function(e) {
                    try {
                        var t = e.target;
                        if (isTransparentHijackOverlay(t)) {
                            e.preventDefault();
                            e.stopImmediatePropagation();
                            t.remove();
                        }
                    } catch (err) {}
                }, true);

                var pendingNodes = [];
                var idleScheduled = false;
                function flushPendingNodes() {
                    idleScheduled = false;
                    var batch = pendingNodes;
                    pendingNodes = [];
                    var limit = Math.min(batch.length, 40);
                    for (var i = 0; i < limit; i++) {
                        var node = batch[i];
                        if (node && node.isConnected && isTransparentHijackOverlay(node)) {
                            node.remove();
                        }
                    }
                }
                function scheduleInspect(node) {
                    if (!node || node.nodeType !== 1) return;
                    if (node.tagName === 'META') {
                        cleanMetaRefresh();
                        return;
                    }
                    if (pendingNodes.length < 60) {
                        pendingNodes.push(node);
                    }
                    if (!idleScheduled) {
                        idleScheduled = true;
                        if (window.requestIdleCallback) {
                            window.requestIdleCallback(flushPendingNodes, { timeout: 500 });
                        } else {
                            setTimeout(flushPendingNodes, 200);
                        }
                    }
                }

                function inspectBodyChildren() {
                    if (!document.body) return;
                    var children = document.body.children;
                    for (var i = 0; i < children.length; i++) {
                        scheduleInspect(children[i]);
                    }
                }

                cleanMetaRefresh();
                injectCosmeticCss();
                if (document.readyState === 'loading') {
                    document.addEventListener('DOMContentLoaded', function() {
                        cleanMetaRefresh();
                        injectCosmeticCss();
                        inspectBodyChildren();
                    }, { once: true });
                } else {
                    inspectBodyChildren();
                }

                var observer = new MutationObserver(function(mutations) {
                    for (var i = 0; i < mutations.length; i++) {
                        var added = mutations[i].addedNodes;
                        for (var j = 0; j < added.length; j++) {
                            scheduleInspect(added[j]);
                        }
                    }
                });
                if (document.body || document.documentElement) {
                    observer.observe(document.body || document.documentElement, { childList: true });
                }
            } catch (e) {}
        })();
    """.trimIndent()

    /**
     * Sub-millisecond Cloudflare challenge detector that avoids serializing the entire DOM
     * via `document.documentElement.outerHTML` on every `onPageFinished`.
     */
    const val CLOUDFLARE_CHECK_JS: String =
        "(function(){try{return !!(window._cf_chl_opt||(document.body&&document.body.innerText&&" +
            "document.body.innerText.indexOf('Ray ID is')!==-1));}catch(e){return false;}})()"
}
