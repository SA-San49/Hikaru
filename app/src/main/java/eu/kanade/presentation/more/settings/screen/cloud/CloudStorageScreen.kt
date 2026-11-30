package eu.kanade.presentation.more.settings.screen.cloud

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.Image
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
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
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.KeyboardArrowRight
import androidx.compose.material.icons.automirrored.outlined.Logout
import androidx.compose.material.icons.automirrored.outlined.OpenInNew
import androidx.compose.material.icons.outlined.AudioFile
import androidx.compose.material.icons.outlined.CheckCircle
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.CloudDownload
import androidx.compose.material.icons.outlined.ContentCopy
import androidx.compose.material.icons.outlined.DeleteOutline
import androidx.compose.material.icons.outlined.ExpandLess
import androidx.compose.material.icons.outlined.ExpandMore
import androidx.compose.material.icons.outlined.Folder
import androidx.compose.material.icons.outlined.Image
import androidx.compose.material.icons.outlined.InsertDriveFile
import androidx.compose.material.icons.outlined.LibraryAdd
import androidx.compose.material.icons.outlined.LibraryAddCheck
import androidx.compose.material.icons.outlined.PlayCircle
import androidx.compose.material.icons.outlined.RadioButtonUnchecked
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material.icons.outlined.Search
import androidx.compose.material.icons.outlined.SelectAll
import androidx.compose.material.icons.outlined.Visibility
import androidx.compose.material.icons.outlined.VisibilityOff
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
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
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import cafe.adriel.voyager.navigator.LocalNavigator
import cafe.adriel.voyager.navigator.currentOrThrow
import coil3.compose.AsyncImage
import eu.kanade.presentation.components.AppBar
import eu.kanade.presentation.components.AppBarActions
import eu.kanade.presentation.util.Screen
import eu.kanade.tachiyomi.data.cloud.CloudBrowseSources
import eu.kanade.tachiyomi.data.cloud.CloudEntry
import eu.kanade.tachiyomi.data.cloud.CloudOAuthCallbackServer
import eu.kanade.tachiyomi.data.cloud.CloudOAuthManager
import eu.kanade.tachiyomi.data.cloud.CloudProvider
import eu.kanade.tachiyomi.data.cloud.CloudSession
import eu.kanade.tachiyomi.data.cloud.CloudStorageClient
import eu.kanade.tachiyomi.data.cloud.CloudStorageStore
import eu.kanade.tachiyomi.data.cloud.CloudVideoDownloader
import eu.kanade.tachiyomi.data.cloud.MegaApiClient
import eu.kanade.tachiyomi.data.cloud.OAuthWaitState
import eu.kanade.tachiyomi.ui.player.PlayerActivity
import eu.kanade.tachiyomi.util.system.toast
import kotlinx.collections.immutable.persistentListOf
import kotlinx.coroutines.launch
import tachiyomi.presentation.core.components.material.Scaffold
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

private data class FolderCrumb(val id: String, val name: String)
private data class ImagePreviewState(val entry: CloudEntry, val url: String)

private const val BYTES_PER_KB = 1024L
private const val BYTES_PER_MB = 1024L * 1024L
private const val BYTES_PER_GB = 1024L * 1024L * 1024L
private const val BYTES_PER_TB = 1024L * 1024L * 1024L * 1024L

data class CloudStorageScreen(
    val provider: CloudProvider,
) : Screen() {

    @Suppress("CyclomaticComplexMethod", "LongMethod")
    @Composable
    override fun Content() {
        val navigator = LocalNavigator.currentOrThrow
        val context = LocalContext.current
        val scope = rememberCoroutineScope()
        val sessions by CloudStorageStore.sessions.collectAsState()
        val waitState by CloudOAuthCallbackServer.state.collectAsState()
        val browseSources by CloudBrowseSources.sourcesFlow.collectAsState()
        val downloadStates by CloudVideoDownloader.states.collectAsState()
        val session = sessions[provider]

        LaunchedEffect(provider) {
            CloudStorageStore.ensureLoaded(context)
            CloudBrowseSources.ensureLoaded(context)
            CloudVideoDownloader.syncWithDisk(context)
        }

        val defaultRootId = remember(provider) { CloudStorageClient.rootFolderId(provider) }
        var rootMode by rememberSaveable(provider.id) { mutableStateOf(defaultRootId) }
        val rootCrumb = remember(provider, rootMode) {
            when {
                provider == CloudProvider.GOOGLE_DRIVE && rootMode == CloudStorageClient.GOOGLE_DRIVE_SHARED ->
                    FolderCrumb(CloudStorageClient.GOOGLE_DRIVE_SHARED, "Shared with me")
                provider == CloudProvider.ONEDRIVE && rootMode == CloudStorageClient.ONEDRIVE_SHARED ->
                    FolderCrumb(CloudStorageClient.ONEDRIVE_SHARED, "Shared with me")
                provider == CloudProvider.GOOGLE_DRIVE ->
                    FolderCrumb(CloudStorageClient.GOOGLE_DRIVE_ROOT, "My Drive")
                provider == CloudProvider.ONEDRIVE ->
                    FolderCrumb(CloudStorageClient.ONEDRIVE_ROOT, "My files")
                else ->
                    FolderCrumb(CloudStorageClient.rootFolderId(provider), "Root")
            }
        }
        var pathStack by remember(provider, rootMode) { mutableStateOf(listOf(rootCrumb)) }
        var entries by remember { mutableStateOf<List<CloudEntry>>(emptyList()) }
        var isLoading by remember { mutableStateOf(false) }
        var errorMessage by remember { mutableStateOf<String?>(null) }
        var refreshTrigger by remember { mutableIntStateOf(0) }
        var forceRefreshNext by remember { mutableStateOf(false) }
        var searchQuery by rememberSaveable(provider.id) { mutableStateOf("") }
        var openingEntryId by remember { mutableStateOf<String?>(null) }
        var signOutConfirmOpen by remember { mutableStateOf(false) }
        var selectedIds by remember { mutableStateOf<Set<String>>(emptySet()) }
        var imagePreview by remember { mutableStateOf<ImagePreviewState?>(null) }

        val currentFolder = pathStack.lastOrNull() ?: rootCrumb
        val inBrowse = remember(browseSources, provider, currentFolder.id) {
            CloudBrowseSources.contains(browseSources, provider, currentFolder.id)
        }

        BackHandler(enabled = selectedIds.isNotEmpty() || pathStack.size > 1) {
            if (selectedIds.isNotEmpty()) {
                selectedIds = emptySet()
            } else if (pathStack.size > 1) {
                pathStack = pathStack.dropLast(1)
                searchQuery = ""
            }
        }

        LaunchedEffect(session?.accessToken, currentFolder.id, refreshTrigger) {
            selectedIds = emptySet()
            if (session == null || session.accessToken.isBlank()) {
                entries = emptyList()
                errorMessage = null
                return@LaunchedEffect
            }
            isLoading = true
            errorMessage = null
            val force = forceRefreshNext
            forceRefreshNext = false
            CloudStorageClient.listFolder(
                context = context,
                provider = provider,
                folderId = currentFolder.id,
                forceRefresh = force,
            ).onSuccess { list ->
                entries = list
                CloudVideoDownloader.syncWithDisk(context)
            }.onFailure { err ->
                errorMessage = err.message ?: "Failed to load ${provider.displayName}"
            }
            isLoading = false
        }

        LaunchedEffect(waitState) {
            if (waitState is OAuthWaitState.Success &&
                (waitState as OAuthWaitState.Success).provider == provider
            ) {
                CloudOAuthCallbackServer.clearOutcome()
                context.toast("Connected to ${provider.displayName}")
                refreshTrigger++
            }
        }

        if (signOutConfirmOpen) {
            AlertDialog(
                onDismissRequest = { signOutConfirmOpen = false },
                title = { Text("Disconnect ${provider.displayName}?") },
                text = {
                    Text(
                        "Saved tokens for ${provider.displayName} will be removed from this device. " +
                            "Your cloud files are never modified or deleted.",
                    )
                },
                confirmButton = {
                    TextButton(
                        onClick = {
                            signOutConfirmOpen = false
                            CloudStorageStore.clearSession(context, provider)
                            CloudStorageClient.invalidateCache(provider)
                            pathStack = listOf(rootCrumb)
                            entries = emptyList()
                            selectedIds = emptySet()
                            context.toast("Disconnected ${provider.displayName}")
                        },
                    ) {
                        Text("Disconnect", color = MaterialTheme.colorScheme.error)
                    }
                },
                dismissButton = {
                    TextButton(onClick = { signOutConfirmOpen = false }) { Text("Cancel") }
                },
            )
        }

        imagePreview?.let { preview ->
            val dlKey = CloudVideoDownloader.keyFor(provider, preview.entry.id)
            val dlState = downloadStates[dlKey]
            AlertDialog(
                onDismissRequest = { imagePreview = null },
                title = {
                    Text(
                        text = preview.entry.name,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                },
                text = {
                    AsyncImage(
                        model = preview.url,
                        contentDescription = preview.entry.name,
                        contentScale = ContentScale.Fit,
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = 180.dp, max = 420.dp)
                            .clip(RoundedCornerShape(12.dp)),
                    )
                },
                confirmButton = {
                    TextButton(onClick = { imagePreview = null }) { Text("Close") }
                },
                dismissButton = {
                    if (dlState?.status == CloudVideoDownloader.Status.COMPLETED) {
                        TextButton(
                            onClick = {
                                CloudVideoDownloader.deleteDownloaded(context, dlKey)
                            },
                        ) {
                            Text("Delete", color = MaterialTheme.colorScheme.error)
                        }
                    } else {
                        TextButton(
                            onClick = {
                                CloudVideoDownloader.enqueue(
                                    context = context,
                                    provider = provider,
                                    folderTitle = currentFolder.name,
                                    entries = listOf(preview.entry),
                                )
                            },
                        ) {
                            Text("Download")
                        }
                    }
                },
            )
        }

        val toggleBrowseCurrentFolder: () -> Unit = {
            if (inBrowse) {
                CloudBrowseSources.remove(context, provider, currentFolder.id)
                context.toast("Removed from Browse extensions")
            } else {
                val isRoot = pathStack.size <= 1 && currentFolder.id == rootCrumb.id
                val title = if (isRoot) {
                    provider.displayName
                } else {
                    "${provider.displayName} • ${currentFolder.name}"
                }
                CloudBrowseSources.addOrUpdate(
                    context = context,
                    provider = provider,
                    folderId = currentFolder.id,
                    title = title,
                    folderName = if (isRoot) "" else currentFolder.name,
                )
                context.toast("Added \"$title\" to Browse extensions")
            }
        }

        val topBarState = rememberTopAppBarState()
        Scaffold(
            topBarScrollBehavior = TopAppBarDefaults.pinnedScrollBehavior(topBarState),
            topBar = { scrollBehavior ->
                val isSignedIn = session != null && session.accessToken.isNotBlank()
                AppBar(
                    title = if (selectedIds.isNotEmpty()) {
                        "${selectedIds.size} selected"
                    } else {
                        provider.displayName
                    },
                    navigateUp = {
                        when {
                            selectedIds.isNotEmpty() -> selectedIds = emptySet()
                            pathStack.size > 1 -> {
                                pathStack = pathStack.dropLast(1)
                                searchQuery = ""
                            }
                            else -> navigator.pop()
                        }
                    },
                    actions = {
                        if (isSignedIn && selectedIds.isEmpty()) {
                            AppBarActions(
                                persistentListOf(
                                    AppBar.Action(
                                        title = if (inBrowse) "Remove from Browse" else "Add to Browse",
                                        icon = if (inBrowse) {
                                            Icons.Outlined.LibraryAddCheck
                                        } else {
                                            Icons.Outlined.LibraryAdd
                                        },
                                        onClick = toggleBrowseCurrentFolder,
                                    ),
                                    AppBar.Action(
                                        title = "Refresh",
                                        icon = Icons.Outlined.Refresh,
                                        onClick = {
                                            forceRefreshNext = true
                                            refreshTrigger++
                                        },
                                    ),
                                    AppBar.Action(
                                        title = "Disconnect",
                                        icon = Icons.AutoMirrored.Outlined.Logout,
                                        onClick = { signOutConfirmOpen = true },
                                    ),
                                ),
                            )
                        } else if (selectedIds.isNotEmpty()) {
                            AppBarActions(
                                persistentListOf(
                                    AppBar.Action(
                                        title = "Select all",
                                        icon = Icons.Outlined.SelectAll,
                                        onClick = {
                                            val fileIds = entries.filterNot { it.isFolder }.map { it.id }.toSet()
                                            selectedIds = if (selectedIds.size == fileIds.size) emptySet() else fileIds
                                        },
                                    ),
                                    AppBar.Action(
                                        title = "Clear",
                                        icon = Icons.Outlined.Close,
                                        onClick = { selectedIds = emptySet() },
                                    ),
                                ),
                            )
                        }
                    },
                    scrollBehavior = scrollBehavior,
                )
            },
            bottomBar = {
                if (selectedIds.isNotEmpty()) {
                    val selectedEntries = entries.filter { it.id in selectedIds && !it.isFolder }
                    val downloadable = selectedEntries.filter { e ->
                        val st = downloadStates[CloudVideoDownloader.keyFor(provider, e.id)]?.status
                        st != CloudVideoDownloader.Status.COMPLETED &&
                            st != CloudVideoDownloader.Status.QUEUED &&
                            st != CloudVideoDownloader.Status.DOWNLOADING
                    }
                    val deletableKeys = selectedEntries.mapNotNull { e ->
                        val k = CloudVideoDownloader.keyFor(provider, e.id)
                        k.takeIf { downloadStates[k]?.status == CloudVideoDownloader.Status.COMPLETED }
                    }
                    CloudSelectionBottomBar(
                        downloadableCount = downloadable.size,
                        deletableCount = deletableKeys.size,
                        onDownloadSelected = {
                            CloudVideoDownloader.enqueue(
                                context = context,
                                provider = provider,
                                folderTitle = currentFolder.name,
                                entries = downloadable,
                            )
                            selectedIds = emptySet()
                        },
                        onDeleteSelected = {
                            CloudVideoDownloader.deleteMultiple(context, deletableKeys)
                            selectedIds = emptySet()
                        },
                        onCancel = { selectedIds = emptySet() },
                    )
                }
            },
            containerColor = MaterialTheme.colorScheme.background,
        ) { contentPadding ->
            if (session == null || session.accessToken.isBlank()) {
                CloudSignInContent(
                    provider = provider,
                    waitState = waitState,
                    contentPadding = contentPadding,
                    onSignedIn = {
                        CloudOAuthCallbackServer.clearOutcome()
                        pathStack = listOf(rootCrumb)
                        refreshTrigger++
                    },
                )
            } else {
                CloudBrowserContent(
                    provider = provider,
                    session = session,
                    rootMode = rootMode,
                    onSelectRootMode = { mode ->
                        rootMode = mode
                        searchQuery = ""
                    },
                    inBrowse = inBrowse,
                    onToggleBrowse = toggleBrowseCurrentFolder,
                    pathStack = pathStack,
                    entries = entries,
                    searchQuery = searchQuery,
                    onSearchQueryChange = { searchQuery = it },
                    isLoading = isLoading,
                    errorMessage = errorMessage,
                    openingEntryId = openingEntryId,
                    downloadStates = downloadStates,
                    selectedIds = selectedIds,
                    contentPadding = contentPadding,
                    onSelectCrumb = { idx ->
                        pathStack = pathStack.take(idx + 1)
                        searchQuery = ""
                    },
                    onOpenFolder = { entry ->
                        pathStack = pathStack + FolderCrumb(entry.id, entry.name)
                        searchQuery = ""
                    },
                    onToggleSelect = { entry ->
                        if (!entry.isFolder) {
                            selectedIds = if (entry.id in selectedIds) {
                                selectedIds - entry.id
                            } else {
                                selectedIds + entry.id
                            }
                        }
                    },
                    onPlayEntry = { entry ->
                        if (openingEntryId != null) return@CloudBrowserContent
                        openingEntryId = entry.id
                        scope.launch {
                            CloudStorageClient.resolveStream(context, provider, entry)
                                .onSuccess { target ->
                                    if (entry.isImage) {
                                        imagePreview = ImagePreviewState(entry, target.url)
                                    } else {
                                        context.startActivity(
                                            PlayerActivity.newDirectIntent(
                                                context = context,
                                                title = target.fileName,
                                                videoUrl = target.url,
                                                sourceLabel = provider.displayName,
                                                headers = target.headers,
                                            ),
                                        )
                                    }
                                }
                                .onFailure { err ->
                                    context.toast(err.message ?: "Could not open file")
                                }
                            openingEntryId = null
                        }
                    },
                    onDownloadOrDeleteEntry = { entry ->
                        val key = CloudVideoDownloader.keyFor(provider, entry.id)
                        when (downloadStates[key]?.status) {
                            CloudVideoDownloader.Status.COMPLETED -> {
                                CloudVideoDownloader.deleteDownloaded(context, key)
                            }
                            CloudVideoDownloader.Status.QUEUED,
                            CloudVideoDownloader.Status.DOWNLOADING,
                            -> {
                                CloudVideoDownloader.cancelQueued(key)
                                context.toast("Cancelled ${entry.name}")
                            }
                            else -> {
                                CloudVideoDownloader.enqueue(
                                    context = context,
                                    provider = provider,
                                    folderTitle = currentFolder.name,
                                    entries = listOf(entry),
                                )
                            }
                        }
                    },
                    onRetry = {
                        forceRefreshNext = true
                        refreshTrigger++
                    },
                )
            }
        }
    }
}

@Composable
private fun CloudSelectionBottomBar(
    downloadableCount: Int,
    deletableCount: Int,
    onDownloadSelected: () -> Unit,
    onDeleteSelected: () -> Unit,
    onCancel: () -> Unit,
) {
    Surface(
        tonalElevation = 6.dp,
        shadowElevation = 8.dp,
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 14.dp, vertical = 10.dp),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (downloadableCount > 0) {
                Button(
                    onClick = onDownloadSelected,
                    modifier = Modifier.weight(1f),
                    shape = RoundedCornerShape(12.dp),
                ) {
                    Icon(
                        imageVector = Icons.Outlined.CloudDownload,
                        contentDescription = null,
                        modifier = Modifier.size(18.dp),
                    )
                    Spacer(modifier = Modifier.width(6.dp))
                    Text("Download ($downloadableCount)", maxLines = 1)
                }
            }
            if (deletableCount > 0) {
                Button(
                    onClick = onDeleteSelected,
                    modifier = Modifier.weight(1f),
                    shape = RoundedCornerShape(12.dp),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = MaterialTheme.colorScheme.error,
                        contentColor = MaterialTheme.colorScheme.onError,
                    ),
                ) {
                    Icon(
                        imageVector = Icons.Outlined.DeleteOutline,
                        contentDescription = null,
                        modifier = Modifier.size(18.dp),
                    )
                    Spacer(modifier = Modifier.width(6.dp))
                    Text("Delete ($deletableCount)", maxLines = 1)
                }
            }
            TextButton(onClick = onCancel) { Text("Cancel") }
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
    val border = if (provider.isLightIconSurface) {
        BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.45f))
    } else {
        null
    }
    Surface(
        modifier = modifier.size(size),
        shape = RoundedCornerShape(cornerRadius),
        color = Color(provider.iconSurfaceHex),
        border = border,
    ) {
        Box(contentAlignment = Alignment.Center) {
            Image(
                painter = painterResource(provider.logoRes),
                contentDescription = provider.displayName,
                modifier = Modifier.size(size * 0.68f),
            )
        }
    }
}

@Suppress("LongMethod", "CyclomaticComplexMethod")
@Composable
private fun CloudSignInContent(
    provider: CloudProvider,
    waitState: OAuthWaitState,
    contentPadding: PaddingValues,
    onSignedIn: () -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val brandColor = Color(provider.brandColorHex)

    var clientId by rememberSaveable(provider.id) {
        mutableStateOf(CloudStorageStore.getClientId(context, provider))
    }
    var clientSecret by rememberSaveable(provider.id) {
        mutableStateOf(CloudStorageStore.getClientSecret(context, provider))
    }
    var showSecret by remember { mutableStateOf(false) }
    var setupExpanded by rememberSaveable(provider.id) {
        mutableStateOf(clientId.isBlank())
    }

    var megaEmail by rememberSaveable { mutableStateOf("") }
    var megaPassword by rememberSaveable { mutableStateOf("") }
    var megaMfaCode by rememberSaveable { mutableStateOf("") }
    var showMegaPassword by remember { mutableStateOf(false) }
    var showMegaMfaField by rememberSaveable { mutableStateOf(false) }

    var isBusy by remember { mutableStateOf(false) }
    var localError by remember { mutableStateOf<String?>(null) }

    val providerWaitState = when (waitState) {
        is OAuthWaitState.Waiting -> if (waitState.provider == provider) waitState else null
        is OAuthWaitState.Exchanging -> if (waitState.provider == provider) waitState else null
        is OAuthWaitState.Error -> if (waitState.provider == provider) waitState else null
        else -> null
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(
                start = 16.dp,
                end = 16.dp,
                top = contentPadding.calculateTopPadding() + 12.dp,
                bottom = contentPadding.calculateBottomPadding() + 32.dp,
            ),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        Surface(
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(20.dp),
            color = MaterialTheme.colorScheme.surfaceContainerLow,
            border = BorderStroke(0.5.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.3f)),
        ) {
            Row(
                modifier = Modifier.padding(18.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                CloudProviderBadge(provider = provider, size = 54.dp, cornerRadius = 15.dp)
                Spacer(modifier = Modifier.width(16.dp))
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = provider.displayName,
                        style = MaterialTheme.typography.titleLarge,
                        fontWeight = FontWeight.Bold,
                    )
                    Spacer(modifier = Modifier.height(3.dp))
                    Text(
                        text = provider.tagline,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }

        if (provider == CloudProvider.MEGA) {
            MegaSignInCard(
                brandColor = brandColor,
                email = megaEmail,
                onEmailChange = { megaEmail = it },
                password = megaPassword,
                onPasswordChange = { megaPassword = it },
                showPassword = showMegaPassword,
                onToggleShowPassword = { showMegaPassword = !showMegaPassword },
                mfaCode = megaMfaCode,
                onMfaCodeChange = { megaMfaCode = it },
                showMfaField = showMegaMfaField,
                isBusy = isBusy,
                errorText = localError,
                onSignIn = {
                    isBusy = true
                    localError = null
                    scope.launch {
                        MegaApiClient.login(
                            email = megaEmail.trim(),
                            password = megaPassword,
                            mfaCode = megaMfaCode.trim(),
                        ).onSuccess { session ->
                            CloudStorageStore.saveSession(context, session)
                            CloudStorageClient.invalidateCache(CloudProvider.MEGA)
                            megaPassword = ""
                            megaMfaCode = ""
                            isBusy = false
                            context.toast("Signed in to MEGA")
                            onSignedIn()
                        }.onFailure { err ->
                            val msg = err.message ?: "MEGA sign-in failed"
                            if (msg.contains("two-factor", ignoreCase = true) ||
                                msg.contains("2FA", ignoreCase = true)
                            ) {
                                showMegaMfaField = true
                            }
                            localError = msg
                            isBusy = false
                        }
                    }
                },
            )
        } else {
            OAuthBrowserSignInCard(
                provider = provider,
                brandColor = brandColor,
                clientId = clientId,
                onClientIdChange = { clientId = it },
                clientSecret = clientSecret,
                onClientSecretChange = { clientSecret = it },
                showSecret = showSecret,
                onToggleShowSecret = { showSecret = !showSecret },
                setupExpanded = setupExpanded,
                onToggleSetup = { setupExpanded = !setupExpanded },
                waitState = providerWaitState,
                localError = localError,
                onStartBrowserLogin = {
                    localError = null
                    val trimmedId = clientId.trim()
                    val trimmedSecret = clientSecret.trim()
                    if (trimmedId.isBlank()) {
                        localError = "Enter your ${provider.displayName} Client ID first"
                        setupExpanded = true
                        return@OAuthBrowserSignInCard
                    }
                    if (provider.requiresClientSecret && trimmedSecret.isBlank()) {
                        localError = "Enter your ${provider.displayName} Client Secret first"
                        setupExpanded = true
                        return@OAuthBrowserSignInCard
                    }
                    CloudStorageStore.saveClientConfig(context, provider, trimmedId, trimmedSecret)
                    CloudOAuthManager.startBrowserLogin(context, provider, trimmedId, trimmedSecret)
                        .onFailure { err ->
                            localError = err.message ?: "Could not launch browser sign-in"
                        }
                },
                onCancelWait = { CloudOAuthCallbackServer.cancel(context) },
            )
        }
    }
}

@Suppress("LongParameterList", "LongMethod")
@Composable
private fun MegaSignInCard(
    brandColor: Color,
    email: String,
    onEmailChange: (String) -> Unit,
    password: String,
    onPasswordChange: (String) -> Unit,
    showPassword: Boolean,
    onToggleShowPassword: () -> Unit,
    mfaCode: String,
    onMfaCodeChange: (String) -> Unit,
    showMfaField: Boolean,
    isBusy: Boolean,
    errorText: String?,
    onSignIn: () -> Unit,
) {
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(18.dp),
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        border = BorderStroke(0.5.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.3f)),
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text(
                text = "Sign in to MEGA",
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold,
            )
            Text(
                text = "MEGA uses end-to-end encryption. Your password derives the master key " +
                    "locally on this device and is never stored.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            OutlinedTextField(
                value = email,
                onValueChange = onEmailChange,
                label = { Text("Email address") },
                singleLine = true,
                enabled = !isBusy,
                modifier = Modifier.fillMaxWidth(),
            )
            OutlinedTextField(
                value = password,
                onValueChange = onPasswordChange,
                label = { Text("Password") },
                singleLine = true,
                enabled = !isBusy,
                visualTransformation = if (showPassword) {
                    VisualTransformation.None
                } else {
                    PasswordVisualTransformation()
                },
                trailingIcon = {
                    IconButton(onClick = onToggleShowPassword) {
                        Icon(
                            imageVector = if (showPassword) {
                                Icons.Outlined.VisibilityOff
                            } else {
                                Icons.Outlined.Visibility
                            },
                            contentDescription = null,
                        )
                    }
                },
                modifier = Modifier.fillMaxWidth(),
            )
            if (showMfaField) {
                OutlinedTextField(
                    value = mfaCode,
                    onValueChange = onMfaCodeChange,
                    label = { Text("2FA authenticator code (6 digits)") },
                    singleLine = true,
                    enabled = !isBusy,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
            if (!errorText.isNullOrBlank()) {
                Text(
                    text = errorText,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                )
            }
            Button(
                onClick = onSignIn,
                enabled = !isBusy && email.isNotBlank() && password.isNotBlank(),
                colors = ButtonDefaults.buttonColors(
                    containerColor = brandColor,
                    contentColor = Color.White,
                ),
                shape = RoundedCornerShape(12.dp),
                modifier = Modifier
                    .fillMaxWidth()
                    .height(48.dp),
            ) {
                if (isBusy) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(18.dp),
                        strokeWidth = 2.dp,
                        color = Color.White,
                    )
                    Spacer(modifier = Modifier.width(10.dp))
                    Text("Deriving keys & signing in…")
                } else {
                    Text("Sign in with MEGA", fontWeight = FontWeight.SemiBold)
                }
            }
        }
    }
}

@Suppress("LongParameterList", "LongMethod", "CyclomaticComplexMethod")
@Composable
private fun OAuthBrowserSignInCard(
    provider: CloudProvider,
    brandColor: Color,
    clientId: String,
    onClientIdChange: (String) -> Unit,
    clientSecret: String,
    onClientSecretChange: (String) -> Unit,
    showSecret: Boolean,
    onToggleShowSecret: () -> Unit,
    setupExpanded: Boolean,
    onToggleSetup: () -> Unit,
    waitState: OAuthWaitState?,
    localError: String?,
    onStartBrowserLogin: () -> Unit,
    onCancelWait: () -> Unit,
) {
    val context = LocalContext.current
    val isWaiting = waitState is OAuthWaitState.Waiting || waitState is OAuthWaitState.Exchanging
    val activeError = localError ?: (waitState as? OAuthWaitState.Error)?.message

    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(18.dp),
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        border = BorderStroke(0.5.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.3f)),
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text(
                text = "Sign in via browser",
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold,
            )
            Text(
                text = "Opens ${provider.displayName}'s official sign-in page in your default browser " +
                    "and returns automatically once you approve access.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )

            Surface(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(12.dp))
                    .clickable(onClick = onToggleSetup),
                shape = RoundedCornerShape(12.dp),
                color = MaterialTheme.colorScheme.surfaceContainer,
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = "App credentials & redirect URI",
                            style = MaterialTheme.typography.labelLarge,
                            fontWeight = FontWeight.SemiBold,
                        )
                        Text(
                            text = if (clientId.isBlank()) {
                                "Required once • Copy redirect URI below"
                            } else {
                                "Client ID configured"
                            },
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    Icon(
                        imageVector = if (setupExpanded) {
                            Icons.Outlined.ExpandLess
                        } else {
                            Icons.Outlined.ExpandMore
                        },
                        contentDescription = null,
                    )
                }
            }

            if (setupExpanded) {
                Surface(
                    shape = RoundedCornerShape(12.dp),
                    color = MaterialTheme.colorScheme.surfaceContainerHighest.copy(alpha = 0.45f),
                ) {
                    Column(
                        modifier = Modifier.padding(12.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        provider.setupSteps.forEachIndexed { idx, step ->
                            Text(
                                text = "${idx + 1}. $step",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        Spacer(modifier = Modifier.height(2.dp))
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = "Redirect URI (rclone standard)",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                                Text(
                                    text = provider.defaultRedirectUri,
                                    style = MaterialTheme.typography.bodySmall.copy(
                                        fontFamily = FontFamily.Monospace,
                                    ),
                                    fontWeight = FontWeight.Medium,
                                )
                            }
                            IconButton(
                                onClick = { copyText(context, "Redirect URI", provider.defaultRedirectUri) },
                            ) {
                                Icon(
                                    imageVector = Icons.Outlined.ContentCopy,
                                    contentDescription = "Copy redirect URI",
                                    modifier = Modifier.size(18.dp),
                                )
                            }
                        }
                        OutlinedButton(
                            onClick = { openExternalUrl(context, provider.consoleUrl) },
                            shape = RoundedCornerShape(10.dp),
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Text("Open ${provider.displayName} Developer Console")
                            Spacer(modifier = Modifier.width(6.dp))
                            Icon(
                                imageVector = Icons.AutoMirrored.Outlined.OpenInNew,
                                contentDescription = null,
                                modifier = Modifier.size(16.dp),
                            )
                        }
                    }
                }

                OutlinedTextField(
                    value = clientId,
                    onValueChange = onClientIdChange,
                    label = { Text("${provider.displayName} Client ID") },
                    singleLine = true,
                    enabled = !isWaiting,
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = clientSecret,
                    onValueChange = onClientSecretChange,
                    label = {
                        Text(
                            if (provider.requiresClientSecret) {
                                "${provider.displayName} Client Secret (required)"
                            } else {
                                "${provider.displayName} Client Secret (optional)"
                            },
                        )
                    },
                    singleLine = true,
                    enabled = !isWaiting,
                    visualTransformation = if (showSecret) {
                        VisualTransformation.None
                    } else {
                        PasswordVisualTransformation()
                    },
                    trailingIcon = {
                        IconButton(onClick = onToggleShowSecret) {
                            Icon(
                                imageVector = if (showSecret) {
                                    Icons.Outlined.VisibilityOff
                                } else {
                                    Icons.Outlined.Visibility
                                },
                                contentDescription = null,
                            )
                        }
                    },
                    modifier = Modifier.fillMaxWidth(),
                )
            }

            if (isWaiting) {
                Surface(
                    shape = RoundedCornerShape(12.dp),
                    color = brandColor.copy(alpha = 0.1f),
                    border = BorderStroke(0.5.dp, brandColor.copy(alpha = 0.35f)),
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(18.dp),
                            strokeWidth = 2.dp,
                            color = brandColor,
                        )
                        Spacer(modifier = Modifier.width(12.dp))
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = if (waitState is OAuthWaitState.Exchanging) {
                                    "Completing authorization…"
                                } else {
                                    "Waiting for browser sign-in…"
                                },
                                style = MaterialTheme.typography.bodyMedium,
                                fontWeight = FontWeight.Medium,
                            )
                            Text(
                                text = "Complete login in your browser to return automatically.",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        TextButton(onClick = onCancelWait) { Text("Cancel") }
                    }
                }
            }

            if (!activeError.isNullOrBlank()) {
                Text(
                    text = activeError,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                )
            }

            Button(
                onClick = onStartBrowserLogin,
                enabled = !isWaiting,
                colors = ButtonDefaults.buttonColors(
                    containerColor = brandColor,
                    contentColor = Color.White,
                ),
                shape = RoundedCornerShape(12.dp),
                modifier = Modifier
                    .fillMaxWidth()
                    .height(48.dp),
            ) {
                Icon(
                    imageVector = Icons.AutoMirrored.Outlined.OpenInNew,
                    contentDescription = null,
                    modifier = Modifier.size(18.dp),
                )
                Spacer(modifier = Modifier.width(8.dp))
                Text(
                    text = "Continue with ${provider.displayName}",
                    fontWeight = FontWeight.SemiBold,
                )
            }
        }
    }
}

@Suppress("LongParameterList", "LongMethod", "CyclomaticComplexMethod")
@Composable
private fun CloudBrowserContent(
    provider: CloudProvider,
    session: CloudSession,
    rootMode: String,
    onSelectRootMode: (String) -> Unit,
    inBrowse: Boolean,
    onToggleBrowse: () -> Unit,
    pathStack: List<FolderCrumb>,
    entries: List<CloudEntry>,
    searchQuery: String,
    onSearchQueryChange: (String) -> Unit,
    isLoading: Boolean,
    errorMessage: String?,
    openingEntryId: String?,
    downloadStates: Map<String, CloudVideoDownloader.DownloadItemState>,
    selectedIds: Set<String>,
    contentPadding: PaddingValues,
    onSelectCrumb: (Int) -> Unit,
    onOpenFolder: (CloudEntry) -> Unit,
    onToggleSelect: (CloudEntry) -> Unit,
    onPlayEntry: (CloudEntry) -> Unit,
    onDownloadOrDeleteEntry: (CloudEntry) -> Unit,
    onRetry: () -> Unit,
) {
    val brandColor = Color(provider.brandColorHex)
    val filtered = remember(entries, searchQuery) {
        val q = searchQuery.trim()
        if (q.isBlank()) entries else entries.filter { it.name.contains(q, ignoreCase = true) }
    }
    val quotaText = remember(session) { formatQuotaSummary(session) }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(
                top = contentPadding.calculateTopPadding(),
                bottom = contentPadding.calculateBottomPadding(),
            ),
    ) {
        Surface(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 8.dp),
            shape = RoundedCornerShape(16.dp),
            color = MaterialTheme.colorScheme.surfaceContainerLow,
            border = BorderStroke(0.5.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.28f)),
        ) {
            Column(
                modifier = Modifier.padding(horizontal = 14.dp, vertical = 12.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    CloudProviderBadge(provider = provider, size = 36.dp, cornerRadius = 10.dp)
                    Spacer(modifier = Modifier.width(12.dp))
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = session.accountLabel.ifBlank { provider.displayName },
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        if (quotaText.isNotBlank()) {
                            Text(
                                text = quotaText,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                            )
                        }
                    }
                    FilledTonalButton(
                        onClick = onToggleBrowse,
                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                        shape = RoundedCornerShape(10.dp),
                    ) {
                        Icon(
                            imageVector = if (inBrowse) {
                                Icons.Outlined.LibraryAddCheck
                            } else {
                                Icons.Outlined.LibraryAdd
                            },
                            contentDescription = null,
                            modifier = Modifier.size(15.dp),
                        )
                        Spacer(modifier = Modifier.width(5.dp))
                        Text(
                            text = if (inBrowse) "In Browse" else "Add to Browse",
                            style = MaterialTheme.typography.labelMedium,
                        )
                    }
                }
                if (session.quotaTotalBytes > 0L) {
                    val ratio = (session.quotaUsedBytes.toFloat() / session.quotaTotalBytes.toFloat())
                        .coerceIn(0f, 1f)
                    LinearProgressIndicator(
                        progress = { ratio },
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(4.dp)
                            .clip(CircleShape),
                        color = brandColor,
                        trackColor = brandColor.copy(alpha = 0.16f),
                    )
                }
            }
        }

        if (provider == CloudProvider.GOOGLE_DRIVE || provider == CloudProvider.ONEDRIVE) {
            val primaryId = if (provider == CloudProvider.GOOGLE_DRIVE) {
                CloudStorageClient.GOOGLE_DRIVE_ROOT
            } else {
                CloudStorageClient.ONEDRIVE_ROOT
            }
            val sharedId = if (provider == CloudProvider.GOOGLE_DRIVE) {
                CloudStorageClient.GOOGLE_DRIVE_SHARED
            } else {
                CloudStorageClient.ONEDRIVE_SHARED
            }
            val primaryLabel = if (provider == CloudProvider.GOOGLE_DRIVE) "My Drive" else "My files"
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                FilterChip(
                    selected = rootMode == primaryId,
                    onClick = { onSelectRootMode(primaryId) },
                    label = { Text(primaryLabel) },
                )
                FilterChip(
                    selected = rootMode == sharedId,
                    onClick = { onSelectRootMode(sharedId) },
                    label = { Text("Shared with me") },
                )
            }
        }

        Row(
            modifier = Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState())
                .padding(horizontal = 16.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            pathStack.forEachIndexed { idx, crumb ->
                val isLast = idx == pathStack.lastIndex
                Surface(
                    shape = RoundedCornerShape(8.dp),
                    color = if (isLast) brandColor.copy(alpha = 0.16f) else Color.Transparent,
                    modifier = Modifier
                        .clip(RoundedCornerShape(8.dp))
                        .clickable(enabled = !isLast) { onSelectCrumb(idx) },
                ) {
                    Text(
                        text = crumb.name,
                        style = MaterialTheme.typography.labelMedium,
                        fontWeight = if (isLast) FontWeight.SemiBold else FontWeight.Normal,
                        color = if (isLast) brandColor else MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                    )
                }
                if (!isLast) {
                    Icon(
                        imageVector = Icons.AutoMirrored.Outlined.KeyboardArrowRight,
                        contentDescription = null,
                        modifier = Modifier.size(16.dp),
                        tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.55f),
                    )
                }
            }
        }

        if (entries.size > 6 || searchQuery.isNotBlank()) {
            OutlinedTextField(
                value = searchQuery,
                onValueChange = onSearchQueryChange,
                placeholder = { Text("Filter in this folder…") },
                singleLine = true,
                leadingIcon = { Icon(Icons.Outlined.Search, contentDescription = null) },
                trailingIcon = {
                    if (searchQuery.isNotBlank()) {
                        IconButton(onClick = { onSearchQueryChange("") }) {
                            Icon(Icons.Outlined.Close, contentDescription = "Clear")
                        }
                    }
                },
                shape = RoundedCornerShape(14.dp),
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 4.dp),
            )
        }

        when {
            isLoading -> {
                Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    CircularProgressIndicator(color = brandColor)
                }
            }
            errorMessage != null -> {
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(24.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Column(
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        Text(
                            text = errorMessage,
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.error,
                        )
                        Button(onClick = onRetry) { Text("Retry") }
                    }
                }
            }
            filtered.isEmpty() -> {
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(24.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        text = if (searchQuery.isNotBlank()) {
                            "No matching files in this folder"
                        } else {
                            "This folder is empty"
                        },
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            else -> {
                LazyColumn(
                    modifier = Modifier.fillMaxSize(),
                    contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    items(filtered, key = { it.id }) { entry ->
                        val dlKey = CloudVideoDownloader.keyFor(provider, entry.id)
                        val dlState = downloadStates[dlKey]
                        CloudEntryRow(
                            entry = entry,
                            brandColor = brandColor,
                            isOpening = openingEntryId == entry.id,
                            downloadState = dlState,
                            selectionMode = selectedIds.isNotEmpty(),
                            isSelected = entry.id in selectedIds,
                            onClick = {
                                when {
                                    selectedIds.isNotEmpty() && !entry.isFolder -> onToggleSelect(entry)
                                    entry.isFolder -> onOpenFolder(entry)
                                    entry.isVideo || entry.isAudio || entry.isImage -> onPlayEntry(entry)
                                    else -> onDownloadOrDeleteEntry(entry)
                                }
                            },
                            onLongClick = {
                                if (!entry.isFolder) onToggleSelect(entry)
                            },
                            onDownloadOrDelete = { onDownloadOrDeleteEntry(entry) },
                        )
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Suppress("LongParameterList", "CyclomaticComplexMethod")
@Composable
private fun CloudEntryRow(
    entry: CloudEntry,
    brandColor: Color,
    isOpening: Boolean,
    downloadState: CloudVideoDownloader.DownloadItemState?,
    selectionMode: Boolean,
    isSelected: Boolean,
    onClick: () -> Unit,
    onLongClick: () -> Unit,
    onDownloadOrDelete: () -> Unit,
) {
    val icon = when {
        entry.isFolder -> Icons.Outlined.Folder
        entry.isVideo -> Icons.Outlined.PlayCircle
        entry.isImage -> Icons.Outlined.Image
        entry.isAudio -> Icons.Outlined.AudioFile
        else -> Icons.Outlined.InsertDriveFile
    }
    val iconTint = when {
        entry.isFolder -> brandColor
        entry.isVideo -> MaterialTheme.colorScheme.primary
        entry.isImage -> MaterialTheme.colorScheme.tertiary
        else -> MaterialTheme.colorScheme.onSurfaceVariant
    }
    val subtitle = buildString {
        if (entry.isFolder) {
            append("Folder")
        } else {
            if (entry.sizeBytes > 0L) append(formatBytes(entry.sizeBytes))
            if (entry.modifiedAtMs > 0L) {
                if (isNotEmpty()) append(" • ")
                append(formatDate(entry.modifiedAtMs))
            }
            when (downloadState?.status) {
                CloudVideoDownloader.Status.COMPLETED -> {
                    if (isNotEmpty()) append(" • ")
                    append("Downloaded")
                }
                CloudVideoDownloader.Status.QUEUED -> {
                    if (isNotEmpty()) append(" • ")
                    append("Queued")
                }
                CloudVideoDownloader.Status.DOWNLOADING -> {
                    val pct = (downloadState.progress * 100f).toInt().coerceIn(0, 100)
                    if (isNotEmpty()) append(" • ")
                    append("Downloading $pct%")
                }
                else -> Unit
            }
        }
    }
    val containerColor = if (isSelected) {
        MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.45f)
    } else {
        MaterialTheme.colorScheme.surfaceContainerLow
    }

    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(14.dp))
            .combinedClickable(
                onClick = onClick,
                onLongClick = onLongClick,
            ),
        shape = RoundedCornerShape(14.dp),
        color = containerColor,
        border = BorderStroke(
            width = if (isSelected) 1.dp else 0.5.dp,
            color = if (isSelected) {
                MaterialTheme.colorScheme.primary
            } else {
                MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.25f)
            },
        ),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 14.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (selectionMode && !entry.isFolder) {
                Icon(
                    imageVector = if (isSelected) {
                        Icons.Outlined.CheckCircle
                    } else {
                        Icons.Outlined.RadioButtonUnchecked
                    },
                    contentDescription = null,
                    tint = if (isSelected) {
                        MaterialTheme.colorScheme.primary
                    } else {
                        MaterialTheme.colorScheme.onSurfaceVariant
                    },
                    modifier = Modifier.size(22.dp),
                )
                Spacer(modifier = Modifier.width(10.dp))
            }
            Surface(
                modifier = Modifier.size(40.dp),
                shape = RoundedCornerShape(11.dp),
                color = iconTint.copy(alpha = 0.14f),
            ) {
                Box(contentAlignment = Alignment.Center) {
                    if (isOpening) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(18.dp),
                            strokeWidth = 2.dp,
                            color = iconTint,
                        )
                    } else {
                        Icon(
                            imageVector = icon,
                            contentDescription = null,
                            tint = iconTint,
                            modifier = Modifier.size(22.dp),
                        )
                    }
                }
            }
            Spacer(modifier = Modifier.width(12.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = entry.name,
                    style = MaterialTheme.typography.bodyLarge,
                    fontWeight = FontWeight.Medium,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
                if (subtitle.isNotBlank()) {
                    Text(
                        text = subtitle,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            if (!entry.isFolder && !selectionMode) {
                when (downloadState?.status) {
                    CloudVideoDownloader.Status.QUEUED,
                    CloudVideoDownloader.Status.DOWNLOADING,
                    -> {
                        IconButton(onClick = onDownloadOrDelete) {
                            Box(contentAlignment = Alignment.Center, modifier = Modifier.size(24.dp)) {
                                if (downloadState.status == CloudVideoDownloader.Status.DOWNLOADING &&
                                    downloadState.progress > 0f
                                ) {
                                    CircularProgressIndicator(
                                        progress = { downloadState.progress },
                                        modifier = Modifier.size(22.dp),
                                        strokeWidth = 2.2.dp,
                                    )
                                } else {
                                    CircularProgressIndicator(
                                        modifier = Modifier.size(22.dp),
                                        strokeWidth = 2.2.dp,
                                    )
                                }
                                Icon(
                                    imageVector = Icons.Outlined.Close,
                                    contentDescription = "Cancel download",
                                    modifier = Modifier.size(12.dp),
                                )
                            }
                        }
                    }
                    CloudVideoDownloader.Status.COMPLETED -> {
                        IconButton(onClick = onDownloadOrDelete) {
                            Icon(
                                imageVector = Icons.Outlined.DeleteOutline,
                                contentDescription = "Delete downloaded file",
                                tint = MaterialTheme.colorScheme.error,
                                modifier = Modifier.size(20.dp),
                            )
                        }
                    }
                    else -> {
                        IconButton(onClick = onDownloadOrDelete) {
                            Icon(
                                imageVector = Icons.Outlined.CloudDownload,
                                contentDescription = "Download",
                                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.size(20.dp),
                            )
                        }
                    }
                }
            } else if (entry.isFolder) {
                Icon(
                    imageVector = Icons.AutoMirrored.Outlined.KeyboardArrowRight,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.55f),
                )
            }
        }
    }
}

internal fun formatQuotaSummary(session: CloudSession): String {
    val used = session.quotaUsedBytes
    val total = session.quotaTotalBytes
    return when {
        total > 0L -> "${formatBytes(used)} / ${formatBytes(total)}"
        used > 0L -> "${formatBytes(used)} used"
        else -> ""
    }
}

private fun formatBytes(bytes: Long): String {
    if (bytes <= 0L) return "0 B"
    return when {
        bytes >= BYTES_PER_TB -> String.format(Locale.US, "%.2f TB", bytes.toDouble() / BYTES_PER_TB)
        bytes >= BYTES_PER_GB -> String.format(Locale.US, "%.2f GB", bytes.toDouble() / BYTES_PER_GB)
        bytes >= BYTES_PER_MB -> String.format(Locale.US, "%.1f MB", bytes.toDouble() / BYTES_PER_MB)
        bytes >= BYTES_PER_KB -> String.format(Locale.US, "%.0f KB", bytes.toDouble() / BYTES_PER_KB)
        else -> "$bytes B"
    }
}

private fun formatDate(ms: Long): String = runCatching {
    SimpleDateFormat("MMM d, yyyy", Locale.US).format(Date(ms))
}.getOrDefault("")

private fun copyText(context: Context, label: String, text: String) {
    val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
    cm?.setPrimaryClip(ClipData.newPlainText(label, text))
    context.toast("$label copied")
}

private fun openExternalUrl(context: Context, url: String) {
    val parsed = Uri.parse(url)
    if (!parsed.scheme.equals("https", ignoreCase = true)) return
    val intent = Intent(Intent.ACTION_VIEW, parsed).apply {
        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    }
    runCatching { context.startActivity(intent) }
        .onFailure { context.toast("No browser found to open link") }
}
