package eu.kanade.presentation.more.settings.screen.cloud

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.Logout
import androidx.compose.material.icons.automirrored.outlined.OpenInNew
import androidx.compose.material.icons.outlined.CloudDownload
import androidx.compose.material.icons.outlined.ContentCopy
import androidx.compose.material.icons.outlined.Folder
import androidx.compose.material.icons.outlined.InsertDriveFile
import androidx.compose.material.icons.outlined.PlayCircle
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material.icons.outlined.Search
import androidx.compose.material.icons.outlined.Visibility
import androidx.compose.material.icons.outlined.VisibilityOff
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.material3.rememberTopAppBarState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import cafe.adriel.voyager.navigator.LocalNavigator
import cafe.adriel.voyager.navigator.currentOrThrow
import eu.kanade.presentation.components.AppBar
import eu.kanade.presentation.components.AppBarActions
import eu.kanade.presentation.util.Screen
import eu.kanade.tachiyomi.data.cloud.CloudAuthMode
import eu.kanade.tachiyomi.data.cloud.CloudEntry
import eu.kanade.tachiyomi.data.cloud.CloudOAuthManager
import eu.kanade.tachiyomi.data.cloud.CloudProvider
import eu.kanade.tachiyomi.data.cloud.CloudSession
import eu.kanade.tachiyomi.data.cloud.CloudStorageClient
import eu.kanade.tachiyomi.data.cloud.CloudStorageStore
import eu.kanade.tachiyomi.data.cloud.MegaApiClient
import eu.kanade.tachiyomi.ui.player.PlayerActivity
import eu.kanade.tachiyomi.util.system.toast
import kotlinx.collections.immutable.persistentListOf
import kotlinx.coroutines.launch
import tachiyomi.presentation.core.components.material.Scaffold

private data class FolderCrumb(val id: String, val name: String)

private const val BYTES_PER_KB = 1024L
private const val BYTES_PER_MB = 1024L * 1024L
private const val BYTES_PER_GB = 1024L * 1024L * 1024L

class CloudStorageScreen(
    private val provider: CloudProvider,
) : Screen() {

    @Composable
    @Suppress("LongMethod")
    override fun Content() {
        val navigator = LocalNavigator.currentOrThrow
        val context = LocalContext.current
        val scope = rememberCoroutineScope()

        LaunchedEffect(Unit) {
            CloudStorageStore.ensureLoaded(context)
        }

        val sessions by CloudStorageStore.sessions.collectAsState()
        val session = sessions[provider]

        var pathStack by remember(provider) { mutableStateOf(listOf(FolderCrumb("", "Root"))) }
        var entries by remember(provider) { mutableStateOf<List<CloudEntry>>(emptyList()) }
        var loading by remember(provider) { mutableStateOf(false) }
        var loadError by remember(provider) { mutableStateOf<String?>(null) }
        var searchQuery by rememberSaveable(provider.id) { mutableStateOf("") }
        var refreshTrigger by remember { mutableStateOf(0) }
        val activeDownloads = remember { mutableStateMapOf<String, Float>() }

        val currentFolder = pathStack.last()

        BackHandler(enabled = session != null && pathStack.size > 1) {
            pathStack = pathStack.dropLast(1)
        }

        LaunchedEffect(session?.accessToken, currentFolder.id, refreshTrigger) {
            if (session == null) {
                entries = emptyList()
                loadError = null
                return@LaunchedEffect
            }
            loading = true
            loadError = null
            runCatching {
                CloudStorageClient.listFolder(
                    context = context,
                    provider = provider,
                    folderId = currentFolder.id,
                    forceRefresh = refreshTrigger > 0,
                )
            }.onSuccess { list ->
                entries = list
            }.onFailure { err ->
                loadError = err.message ?: "Failed to load folder"
            }
            loading = false
        }

        val topBarState = rememberTopAppBarState()
        Scaffold(
            topBarScrollBehavior = TopAppBarDefaults.pinnedScrollBehavior(topBarState),
            topBar = { scrollBehavior ->
                AppBar(
                    title = provider.displayName,
                    subtitle = session?.accountLabel?.takeIf { it.isNotBlank() } ?: provider.authMode.label,
                    navigateUp = {
                        if (session != null && pathStack.size > 1) {
                            pathStack = pathStack.dropLast(1)
                        } else {
                            navigator.pop()
                        }
                    },
                    actions = {
                        if (session != null) {
                            AppBarActions(
                                persistentListOf(
                                    AppBar.Action(
                                        title = "Refresh",
                                        icon = Icons.Outlined.Refresh,
                                        onClick = { refreshTrigger++ },
                                    ),
                                    AppBar.Action(
                                        title = "Sign out",
                                        icon = Icons.AutoMirrored.Outlined.Logout,
                                        onClick = {
                                            if (provider == CloudProvider.MEGA) {
                                                MegaApiClient.clearCache(session.accessToken)
                                            }
                                            CloudStorageStore.clearSession(context, provider)
                                            pathStack = listOf(FolderCrumb("", "Root"))
                                            context.toast("Signed out of ${provider.displayName}")
                                        },
                                    ),
                                ),
                            )
                        }
                    },
                    scrollBehavior = scrollBehavior,
                )
            },
        ) { contentPadding ->
            if (session == null) {
                CloudSignInContent(
                    provider = provider,
                    contentPadding = contentPadding,
                )
            } else {
                CloudBrowserContent(
                    provider = provider,
                    session = session,
                    pathStack = pathStack,
                    entries = entries,
                    loading = loading,
                    loadError = loadError,
                    searchQuery = searchQuery,
                    activeDownloads = activeDownloads,
                    contentPadding = contentPadding,
                    onSearchChange = { searchQuery = it },
                    onSelectCrumb = { idx -> pathStack = pathStack.take(idx + 1) },
                    onOpenFolder = { entry ->
                        pathStack = pathStack + FolderCrumb(entry.id, entry.name)
                    },
                    onPlayEntry = { entry ->
                        scope.launch {
                            runCatching {
                                CloudStorageClient.resolveStream(context, provider, entry)
                            }.onSuccess { target ->
                                context.startActivity(
                                    PlayerActivity.newDirectIntent(
                                        context = context,
                                        title = target.fileName,
                                        videoUrl = target.url,
                                        sourceLabel = provider.displayName,
                                        headers = target.headers,
                                    ),
                                )
                            }.onFailure { err ->
                                context.toast(err.message ?: "Could not start playback")
                            }
                        }
                    },
                    onDownloadEntry = { entry ->
                        if (activeDownloads.containsKey(entry.id)) return@CloudBrowserContent
                        activeDownloads[entry.id] = 0f
                        scope.launch {
                            val result = CloudStorageClient.downloadEntry(
                                context = context,
                                provider = provider,
                                entry = entry,
                                onProgress = { p -> activeDownloads[entry.id] = p },
                            )
                            activeDownloads.remove(entry.id)
                            result.onFailure { err ->
                                context.toast(err.message ?: "Download failed")
                            }
                        }
                    },
                    onRetry = { refreshTrigger++ },
                )
            }
        }
    }
}

@Composable
internal fun CloudProviderBadge(
    provider: CloudProvider,
    modifier: Modifier = Modifier,
    size: Dp = 42.dp,
    cornerRadius: Dp = 12.dp,
) {
    Surface(
        modifier = modifier.size(size),
        shape = RoundedCornerShape(cornerRadius),
        color = Color(provider.brandColorHex),
    ) {
        Box(contentAlignment = Alignment.Center) {
            Text(
                text = provider.shortBadge,
                color = Color.White,
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.Bold,
            )
        }
    }
}

@Composable
@Suppress("LongMethod")
private fun CloudSignInContent(
    provider: CloudProvider,
    contentPadding: PaddingValues,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var errorText by remember(provider) { mutableStateOf<String?>(null) }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(contentPadding)
            .padding(horizontal = 16.dp, vertical = 14.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        Surface(
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(18.dp),
            color = MaterialTheme.colorScheme.surfaceContainerLow,
        ) {
            Row(
                modifier = Modifier.padding(16.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                CloudProviderBadge(provider = provider, size = 48.dp, cornerRadius = 14.dp)
                Spacer(Modifier.width(14.dp))
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = provider.displayName,
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold,
                    )
                    Spacer(Modifier.height(2.dp))
                    Text(
                        text = provider.authSummary,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }

        if (provider.authMode == CloudAuthMode.DIRECT_API_LOGIN) {
            MegaDirectLoginCard(
                onError = { errorText = it },
                onSuccess = { errorText = null },
            )
        } else {
            BrowserOAuthCard(
                provider = provider,
                onError = { errorText = it },
            )
            if (provider == CloudProvider.TERABOX) {
                TeraBoxCookieFallbackCard(
                    onError = { errorText = it },
                    onSuccess = {
                        errorText = null
                        context.toast("Connected to TeraBox")
                    },
                )
            }
        }

        if (!errorText.isNullOrBlank()) {
            Surface(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(12.dp),
                color = MaterialTheme.colorScheme.errorContainer,
            ) {
                Text(
                    text = errorText.orEmpty(),
                    color = MaterialTheme.colorScheme.onErrorContainer,
                    style = MaterialTheme.typography.bodySmall,
                    modifier = Modifier.padding(12.dp),
                )
            }
        }

        OutlinedButton(
            onClick = {
                scope.launch {
                    runCatching {
                        context.startActivity(
                            Intent(Intent.ACTION_VIEW, Uri.parse(provider.developerDocsUrl)).apply {
                                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                            },
                        )
                    }.onFailure {
                        context.toast("Could not open browser")
                    }
                }
            },
            modifier = Modifier.fillMaxWidth(),
        ) {
            Icon(Icons.AutoMirrored.Outlined.OpenInNew, contentDescription = null, modifier = Modifier.size(18.dp))
            Spacer(Modifier.width(8.dp))
            Text("Open ${provider.displayName} API docs")
        }
    }
}

@Composable
@Suppress("LongMethod")
private fun BrowserOAuthCard(
    provider: CloudProvider,
    onError: (String?) -> Unit,
) {
    val context = LocalContext.current
    var clientId by remember(provider) {
        mutableStateOf(CloudStorageStore.getClientId(context, provider))
    }
    var clientSecret by remember(provider) {
        mutableStateOf(CloudStorageStore.getClientSecret(context, provider))
    }
    var showSecret by remember { mutableStateOf(false) }

    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(18.dp),
        color = MaterialTheme.colorScheme.surfaceContainerLow,
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text(
                text = "Website OAuth login (default browser)",
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.SemiBold,
            )
            Text(
                text = "Register this Redirect URI in your ${provider.displayName} developer app so " +
                    "your browser returns directly to Hikaru after sign-in:",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Surface(
                shape = RoundedCornerShape(12.dp),
                color = MaterialTheme.colorScheme.surfaceContainerHigh,
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 12.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = provider.redirectUri,
                        style = MaterialTheme.typography.bodySmall,
                        fontWeight = FontWeight.Medium,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                    )
                    IconButton(
                        onClick = {
                            val cb = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                            cb?.setPrimaryClip(ClipData.newPlainText("Redirect URI", provider.redirectUri))
                            context.toast("Redirect URI copied")
                        },
                    ) {
                        Icon(Icons.Outlined.ContentCopy, contentDescription = "Copy redirect URI")
                    }
                }
            }
            OutlinedTextField(
                value = clientId,
                onValueChange = { clientId = it },
                label = { Text(provider.clientIdLabel) },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )
            if (provider.supportsClientSecret) {
                OutlinedTextField(
                    value = clientSecret,
                    onValueChange = { clientSecret = it },
                    label = { Text("Client Secret (optional)") },
                    singleLine = true,
                    visualTransformation = if (showSecret) {
                        VisualTransformation.None
                    } else {
                        PasswordVisualTransformation()
                    },
                    trailingIcon = {
                        IconButton(onClick = { showSecret = !showSecret }) {
                            Icon(
                                imageVector = if (showSecret) Icons.Outlined.VisibilityOff else Icons.Outlined.Visibility,
                                contentDescription = null,
                            )
                        }
                    },
                    modifier = Modifier.fillMaxWidth(),
                )
            }
            Button(
                onClick = {
                    val trimmedId = clientId.trim()
                    if (trimmedId.isBlank()) {
                        onError("Enter your ${provider.clientIdLabel} before opening the browser.")
                        return@Button
                    }
                    onError(null)
                    CloudStorageStore.saveClientConfig(context, provider, trimmedId, clientSecret)
                    runCatching {
                        val intent = CloudOAuthManager.buildBrowserSignInIntent(context, provider)
                        context.startActivity(intent)
                    }.onFailure { err ->
                        onError(err.message ?: "Could not launch default browser")
                    }
                },
                modifier = Modifier.fillMaxWidth(),
            ) {
                Icon(Icons.AutoMirrored.Outlined.OpenInNew, contentDescription = null, modifier = Modifier.size(18.dp))
                Spacer(Modifier.width(8.dp))
                Text("Continue in Browser")
            }
        }
    }
}

@Composable
@Suppress("LongMethod")
private fun MegaDirectLoginCard(
    onError: (String?) -> Unit,
    onSuccess: () -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var email by rememberSaveable { mutableStateOf("") }
    var password by remember { mutableStateOf("") }
    var mfaCode by remember { mutableStateOf("") }
    var showPassword by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }

    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(18.dp),
        color = MaterialTheme.colorScheme.surfaceContainerLow,
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text(
                text = "Direct MEGA API login",
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.SemiBold,
            )
            OutlinedTextField(
                value = email,
                onValueChange = { email = it },
                label = { Text("MEGA email") },
                singleLine = true,
                enabled = !busy,
                modifier = Modifier.fillMaxWidth(),
            )
            OutlinedTextField(
                value = password,
                onValueChange = { password = it },
                label = { Text("Password") },
                singleLine = true,
                enabled = !busy,
                visualTransformation = if (showPassword) {
                    VisualTransformation.None
                } else {
                    PasswordVisualTransformation()
                },
                trailingIcon = {
                    IconButton(onClick = { showPassword = !showPassword }) {
                        Icon(
                            imageVector = if (showPassword) Icons.Outlined.VisibilityOff else Icons.Outlined.Visibility,
                            contentDescription = null,
                        )
                    }
                },
                modifier = Modifier.fillMaxWidth(),
            )
            OutlinedTextField(
                value = mfaCode,
                onValueChange = { mfaCode = it },
                label = { Text("2FA code (if enabled)") },
                singleLine = true,
                enabled = !busy,
                modifier = Modifier.fillMaxWidth(),
            )
            Button(
                onClick = {
                    busy = true
                    onError(null)
                    scope.launch {
                        val res = MegaApiClient.signIn(context, email, password, mfaCode)
                        busy = false
                        res.onSuccess {
                            onSuccess()
                            context.toast("Connected to MEGA")
                        }.onFailure { err ->
                            onError(err.message ?: "MEGA sign-in failed")
                        }
                    }
                },
                enabled = !busy && email.isNotBlank() && password.isNotEmpty(),
                modifier = Modifier.fillMaxWidth(),
            ) {
                if (busy) {
                    CircularProgressIndicator(modifier = Modifier.size(18.dp), strokeWidth = 2.dp)
                    Spacer(Modifier.width(8.dp))
                }
                Text(if (busy) "Signing in…" else "Sign in to MEGA")
            }
        }
    }
}

@Composable
@Suppress("LongMethod")
private fun TeraBoxCookieFallbackCard(
    onError: (String?) -> Unit,
    onSuccess: () -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var ndus by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }

    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(18.dp),
        color = MaterialTheme.colorScheme.surfaceContainerLow,
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Text(
                text = "Alternative: TeraBox Web Session (ndus cookie)",
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.SemiBold,
            )
            Text(
                text = "If you do not have an approved TeraBox Open Platform App Key, paste your " +
                    "ndus cookie value after signing in on terabox.com.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            OutlinedTextField(
                value = ndus,
                onValueChange = { ndus = it },
                label = { Text("ndus cookie value") },
                singleLine = true,
                enabled = !busy,
                modifier = Modifier.fillMaxWidth(),
            )
            OutlinedButton(
                onClick = {
                    busy = true
                    onError(null)
                    scope.launch {
                        val res = CloudStorageClient.signInTeraBoxCookie(context, ndus)
                        busy = false
                        res.onSuccess { onSuccess() }
                            .onFailure { err -> onError(err.message ?: "TeraBox cookie sign-in failed") }
                    }
                },
                enabled = !busy && ndus.isNotBlank(),
                modifier = Modifier.fillMaxWidth(),
            ) {
                if (busy) {
                    CircularProgressIndicator(modifier = Modifier.size(18.dp), strokeWidth = 2.dp)
                    Spacer(Modifier.width(8.dp))
                }
                Text(if (busy) "Verifying…" else "Connect with ndus cookie")
            }
        }
    }
}

@Composable
@Suppress("LongMethod", "LongParameterList", "UnstableCollections")
private fun CloudBrowserContent(
    provider: CloudProvider,
    session: CloudSession,
    pathStack: List<FolderCrumb>,
    entries: List<CloudEntry>,
    loading: Boolean,
    loadError: String?,
    searchQuery: String,
    activeDownloads: Map<String, Float>,
    contentPadding: PaddingValues,
    onSearchChange: (String) -> Unit,
    onSelectCrumb: (Int) -> Unit,
    onOpenFolder: (CloudEntry) -> Unit,
    onPlayEntry: (CloudEntry) -> Unit,
    onDownloadEntry: (CloudEntry) -> Unit,
    onRetry: () -> Unit,
) {
    val filtered = remember(entries, searchQuery) {
        val q = searchQuery.trim()
        if (q.isEmpty()) entries else entries.filter { it.name.contains(q, ignoreCase = true) }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(contentPadding),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState())
                .padding(horizontal = 12.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            pathStack.forEachIndexed { idx, crumb ->
                if (idx > 0) {
                    Text(
                        text = "/",
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(horizontal = 2.dp),
                    )
                }
                TextButton(onClick = { onSelectCrumb(idx) }) {
                    Text(
                        text = crumb.name,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        fontWeight = if (idx == pathStack.lastIndex) FontWeight.SemiBold else FontWeight.Normal,
                    )
                }
            }
        }

        OutlinedTextField(
            value = searchQuery,
            onValueChange = onSearchChange,
            placeholder = { Text("Filter in ${pathStack.last().name} (${session.accountLabel.ifBlank { provider.displayName }})") },
            leadingIcon = { Icon(Icons.Outlined.Search, contentDescription = null) },
            singleLine = true,
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 4.dp),
        )

        when {
            loading -> {
                Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    CircularProgressIndicator()
                }
            }
            loadError != null -> {
                Column(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(24.dp),
                    verticalArrangement = Arrangement.Center,
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    Text(
                        text = loadError,
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.error,
                    )
                    Spacer(Modifier.height(12.dp))
                    Button(onClick = onRetry) {
                        Text("Retry")
                    }
                }
            }
            filtered.isEmpty() -> {
                Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    Text(
                        text = if (searchQuery.isBlank()) "This folder is empty" else "No matching files",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            else -> {
                LazyColumn(
                    modifier = Modifier.fillMaxSize(),
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    items(filtered, key = { "${it.isFolder}:${it.id}:${it.name}" }) { entry ->
                        CloudEntryRow(
                            entry = entry,
                            downloadProgress = activeDownloads[entry.id],
                            onClick = {
                                when {
                                    entry.isFolder -> onOpenFolder(entry)
                                    entry.isVideo -> onPlayEntry(entry)
                                    else -> onDownloadEntry(entry)
                                }
                            },
                            onDownload = { onDownloadEntry(entry) },
                        )
                    }
                }
            }
        }
    }
}

@Composable
@Suppress("LongMethod")
private fun CloudEntryRow(
    entry: CloudEntry,
    downloadProgress: Float?,
    onClick: () -> Unit,
    onDownload: () -> Unit,
) {
    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick),
        shape = RoundedCornerShape(14.dp),
        color = MaterialTheme.colorScheme.surfaceContainerLow,
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 14.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(
                modifier = Modifier
                    .size(40.dp)
                    .background(
                        color = MaterialTheme.colorScheme.surfaceContainerHigh,
                        shape = RoundedCornerShape(10.dp),
                    ),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    imageVector = when {
                        entry.isFolder -> Icons.Outlined.Folder
                        entry.isVideo -> Icons.Outlined.PlayCircle
                        else -> Icons.Outlined.InsertDriveFile
                    },
                    contentDescription = null,
                    tint = if (entry.isFolder || entry.isVideo) {
                        MaterialTheme.colorScheme.primary
                    } else {
                        MaterialTheme.colorScheme.onSurfaceVariant
                    },
                )
            }
            Spacer(Modifier.width(12.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = entry.name,
                    style = MaterialTheme.typography.bodyMedium,
                    fontWeight = FontWeight.Medium,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
                val subtitle = when {
                    entry.isFolder -> "Folder"
                    entry.sizeBytes > 0L -> formatFileSize(entry.sizeBytes) + if (entry.isVideo) " • Tap to play" else ""
                    entry.isVideo -> "Video • Tap to play"
                    else -> "File"
                }
                Text(
                    text = subtitle,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            if (!entry.isFolder) {
                if (downloadProgress != null) {
                    CircularProgressIndicator(
                        progress = { downloadProgress.coerceIn(0f, 1f) },
                        modifier = Modifier
                            .padding(horizontal = 8.dp)
                            .size(24.dp),
                        strokeWidth = 2.5.dp,
                    )
                } else {
                    IconButton(onClick = onDownload) {
                        Icon(
                            imageVector = Icons.Outlined.CloudDownload,
                            contentDescription = "Download",
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }
        }
    }
}

private fun formatFileSize(bytes: Long): String = when {
    bytes >= BYTES_PER_GB -> "%.2f GB".format(bytes.toDouble() / BYTES_PER_GB)
    bytes >= BYTES_PER_MB -> "%.1f MB".format(bytes.toDouble() / BYTES_PER_MB)
    bytes >= BYTES_PER_KB -> "%.1f KB".format(bytes.toDouble() / BYTES_PER_KB)
    else -> "$bytes B"
}
