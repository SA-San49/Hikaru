package mihon.feature.announcements

import android.annotation.SuppressLint
import android.content.Intent
import android.net.Uri
import android.view.View
import android.view.ViewGroup
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.OpenInNew
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.outlined.Movie
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import coil3.compose.AsyncImage
import kotlinx.collections.immutable.ImmutableList

private const val TRAILER_ASPECT_RATIO = 16f / 9f
private val CARD_CORNER = 18.dp
private val PLAY_BUTTON_SIZE = 58.dp
private val PLAY_ICON_SIZE = 32.dp
private const val SCRIM_BOTTOM_ALPHA = 0.72f
private const val BORDER_ALPHA = 0.28f

@Composable
internal fun TrailerPlayerSection(
    trailers: ImmutableList<AnnouncementTrailer>,
    modifier: Modifier = Modifier,
) {
    if (trailers.isEmpty()) return
    val context = LocalContext.current
    var selectedIndex by remember(trailers) { mutableIntStateOf(0) }
    var isPlayingInline by remember(trailers) { mutableStateOf(false) }
    val active = trailers[selectedIndex.coerceIn(0, trailers.lastIndex)]

    Column(modifier = modifier.fillMaxWidth()) {
        if (trailers.size > 1) {
            LazyRow(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(bottom = 10.dp),
                contentPadding = PaddingValues(horizontal = 2.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                itemsIndexed(trailers, key = { idx, t -> "${t.site}_${t.id}_$idx" }) { index, trailer ->
                    FilterChip(
                        selected = selectedIndex == index,
                        onClick = { selectedIndex = index },
                        label = {
                            Text(
                                text = trailer.title,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        },
                    )
                }
            }
        }

        Surface(
            shape = RoundedCornerShape(CARD_CORNER),
            color = Color.Black,
            modifier = Modifier
                .fillMaxWidth()
                .aspectRatio(TRAILER_ASPECT_RATIO)
                .border(
                    width = 1.dp,
                    color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = BORDER_ALPHA),
                    shape = RoundedCornerShape(CARD_CORNER),
                )
                .clip(RoundedCornerShape(CARD_CORNER)),
        ) {
            if (isPlayingInline) {
                InlineTrailerWebView(
                    trailer = active,
                    onStop = { isPlayingInline = false },
                    onOpenExternal = {
                        runCatching {
                            context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(active.externalUrl)))
                        }
                    },
                )
            } else {
                TrailerPreviewCard(
                    trailer = active,
                    onPlayClick = { isPlayingInline = true },
                    onOpenExternal = {
                        runCatching {
                            context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(active.externalUrl)))
                        }
                    },
                )
            }
        }
    }
}

@Composable
private fun TrailerPreviewCard(
    trailer: AnnouncementTrailer,
    onPlayClick: () -> Unit,
    onOpenExternal: () -> Unit,
) {
    Box(
        modifier = Modifier
            .fillMaxSize()
            .clickable(onClick = onPlayClick),
    ) {
        if (!trailer.thumbnailUrl.isNullOrBlank()) {
            AsyncImage(
                model = trailer.thumbnailUrl,
                contentDescription = trailer.title,
                contentScale = ContentScale.Crop,
                modifier = Modifier.fillMaxSize(),
            )
        } else {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(MaterialTheme.colorScheme.surfaceContainerHighest),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    imageVector = Icons.Outlined.Movie,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(48.dp),
                )
            }
        }

        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(
                    Brush.verticalGradient(
                        0f to Color.Black.copy(alpha = 0.25f),
                        0.5f to Color.Black.copy(alpha = 0.15f),
                        1f to Color.Black.copy(alpha = SCRIM_BOTTOM_ALPHA),
                    ),
                ),
        )

        Box(
            modifier = Modifier
                .align(Alignment.Center)
                .size(PLAY_BUTTON_SIZE)
                .clip(CircleShape)
                .background(MaterialTheme.colorScheme.primary.copy(alpha = 0.92f)),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                imageVector = Icons.Filled.PlayArrow,
                contentDescription = "Play trailer",
                tint = MaterialTheme.colorScheme.onPrimary,
                modifier = Modifier.size(PLAY_ICON_SIZE),
            )
        }

        Row(
            modifier = Modifier
                .align(Alignment.BottomStart)
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = trailer.title,
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                    color = Color.White,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = "Tap to play · ${trailer.site.replaceFirstChar(Char::uppercase)}",
                    style = MaterialTheme.typography.labelSmall,
                    color = Color.White.copy(alpha = 0.78f),
                    maxLines = 1,
                )
            }
            Spacer(modifier = Modifier.width(8.dp))
            IconButton(onClick = onOpenExternal) {
                Icon(
                    imageVector = Icons.AutoMirrored.Outlined.OpenInNew,
                    contentDescription = "Open externally",
                    tint = Color.White,
                )
            }
        }
    }
}

@SuppressLint("SetJavaScriptEnabled")
@Composable
private fun InlineTrailerWebView(
    trailer: AnnouncementTrailer,
    onStop: () -> Unit,
    onOpenExternal: () -> Unit,
) {
    val embedHtml = remember(trailer.embedUrl) { buildTrailerEmbedHtml(trailer.embedUrl) }
    val baseUrl = remember(trailer.site) {
        if (trailer.site == "dailymotion") "https://www.dailymotion.com" else "https://www.youtube-nocookie.com"
    }
    var webViewRef by remember { mutableStateOf<WebView?>(null) }

    DisposableEffect(trailer.embedUrl) {
        onDispose {
            webViewRef?.apply {
                stopLoading()
                loadUrl("about:blank")
                destroy()
            }
            webViewRef = null
        }
    }

    Box(modifier = Modifier.fillMaxSize()) {
        AndroidView(
            modifier = Modifier.fillMaxSize(),
            factory = { ctx ->
                WebView(ctx).apply {
                    layoutParams = ViewGroup.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.MATCH_PARENT,
                    )
                    setBackgroundColor(android.graphics.Color.BLACK)
                    setLayerType(View.LAYER_TYPE_HARDWARE, null)
                    settings.javaScriptEnabled = true
                    settings.domStorageEnabled = true
                    settings.mediaPlaybackRequiresUserGesture = false
                    settings.loadWithOverviewMode = true
                    settings.useWideViewPort = true
                    settings.mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
                    webChromeClient = WebChromeClient()
                    webViewClient = object : WebViewClient() {
                        override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                            val target = request?.url?.toString() ?: return false
                            val isEmbed = target.contains("/embed/")
                            if (!isEmbed) {
                                runCatching {
                                    ctx.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(target)))
                                }
                                return true
                            }
                            return false
                        }
                    }
                    loadDataWithBaseURL(baseUrl, embedHtml, "text/html", "utf-8", null)
                    webViewRef = this
                }
            },
            update = { view ->
                if (view.tag != trailer.embedUrl) {
                    view.tag = trailer.embedUrl
                    view.loadDataWithBaseURL(baseUrl, embedHtml, "text/html", "utf-8", null)
                }
            },
        )

        Row(
            modifier = Modifier
                .align(Alignment.TopEnd)
                .padding(6.dp),
            horizontalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Surface(
                onClick = onOpenExternal,
                shape = CircleShape,
                color = Color.Black.copy(alpha = 0.65f),
                contentColor = Color.White,
            ) {
                Icon(
                    imageVector = Icons.AutoMirrored.Outlined.OpenInNew,
                    contentDescription = "Open externally",
                    modifier = Modifier
                        .padding(6.dp)
                        .size(18.dp),
                )
            }
            Surface(
                onClick = onStop,
                shape = CircleShape,
                color = Color.Black.copy(alpha = 0.65f),
                contentColor = Color.White,
            ) {
                Icon(
                    imageVector = Icons.Filled.Close,
                    contentDescription = "Close trailer",
                    modifier = Modifier
                        .padding(6.dp)
                        .size(18.dp),
                )
            }
        }
    }
}

private fun buildTrailerEmbedHtml(embedUrl: String): String {
    return """
        <!DOCTYPE html>
        <html>
        <head>
            <meta name="viewport" content="width=device-width, initial-scale=1.0, maximum-scale=1.0, user-scalable=no" />
            <style>
                html, body {
                    margin: 0;
                    padding: 0;
                    width: 100%;
                    height: 100%;
                    background-color: #000000;
                    overflow: hidden;
                }
                iframe {
                    position: absolute;
                    top: 0;
                    left: 0;
                    width: 100%;
                    height: 100%;
                    border: 0;
                }
            </style>
        </head>
        <body>
            <iframe
                src="$embedUrl"
                allow="autoplay; encrypted-media; fullscreen; picture-in-picture"
                allowfullscreen>
            </iframe>
        </body>
        </html>
    """.trimIndent()
}
