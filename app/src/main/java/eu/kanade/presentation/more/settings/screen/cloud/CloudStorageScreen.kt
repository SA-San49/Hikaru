package eu.kanade.presentation.more.settings.screen.cloud

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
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
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.KeyboardArrowRight
import androidx.compose.material.icons.automirrored.outlined.Logout
import androidx.compose.material.icons.automirrored.outlined.OpenInNew
import androidx.compose.material.icons.outlined.AudioFile
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.CloudDownload
import androidx.compose.material.icons.outlined.ContentCopy
import androidx.compose.material.icons.outlined.ExpandLess
import androidx.compose.material.icons.outlined.ExpandMore
import androidx.compose.material.icons.outlined.Folder
import androidx.compose.material.icons.outlined.InsertDriveFile
import androidx.compose.material.icons.outlined.PlayCircle
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material.icons.outlined.Search
import androidx.compose.material.icons.outlined.Visibility
import androidx.compose.material.icons.outlined.VisibilityOff
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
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
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import cafe.adriel.voyager.navigator.LocalNavigator
import cafe.adriel.voyager.navigator.currentOrThrow
import eu.kanade.presentation.components.AppBar
import eu.kanade.presentation.components.AppBarActions
import eu.kanade.presentation.util.Screen
import eu.kanade.tachiyomi.data.cloud.CloudEntry
import eu.kanade.tachiyomi.data.cloud.CloudOAuthCallbackServer
import eu.kanade.tachiyomi.data.cloud.CloudOAuthManager
import eu.kanade.tachiyomi.data.cloud.CloudProvider
import eu.kanade.tachiyomi.data.cloud.CloudSession
import eu.kanade.tachiyomi.data.cloud.CloudStorageClient
import eu.kanade.tachiyomi.data.cloud.CloudStorageStore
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
        val session = sessions[provider]

        LaunchedEffect(provider) {
            CloudStorageStore.ensureLoaded(context)
        }

        var driveRootMode by rememberSaveable(provider.id) {
            mutableStateOf(CloudStorageClient.GOOGLE_DRIVE_ROOT)
        }
        val rootCrumb = remember(provider, driveRootMode) {
            if (provider == CloudProvider.GOOGLE_DRIVE && driveRootMode == CloudStorageClient.GOOGLE_DRIVE_SHARED) {
                FolderCrumb(CloudStorageClient.GOOGLE_DRIVE_SHARED, "Shared with me")
            } else {
                val label = if (provider == CloudProvider.GOOGLE_DRIVE) "My Drive" else "Root"
                FolderCrumb(CloudStorageClient.rootFolderId(provider), label)
            }
        }
        var pathStack by remember(provider, driveRootMode) { mutableStateOf(listOf(rootCrumb)) }
        var entries by remember { mutableStateOf<List<CloudEntry>>(emptyList()) }
        var isLoading by remember { mutableStateOf(false) }
        var errorMessage by remember { mutableStateOf<String?>(null) }
        var refreshTrigger by remember { mutableIntStateOf(0) }
        var forceRefreshNext by remember { mutableStateOf(false) }
        var searchQuery by rememberSaveable(provider.id) { mutableStateOf("") }
        var openingEntryId by remember { mutableStateOf<String?>(null) }
        var signOutConfirmOpen by remember { mutableStateOf(false) }
        val activeDownloads = remember { mutableStateMapOf<String, Float>() }

        val currentFolder = pathStack.lastOrNull() ?: rootCrumb

        LaunchedEffect(session?.accessToken, currentFolder.id, refreshTrigger) {
            if (session == null) {
                entries = emptyList()
                errorMessage = null
                return@LaunchedEffect
            }
            isLoading = true
            errorMessage = null
            val force = forceRefreshNext
            forceRefreshNext = false
            val res = CloudStorageClient.listFolder(
                context = context,
                provider = provider,
                folderId = currentFolder.id,
                forceRefresh = force,
            )
            res.onSuccess { list ->
                entries = list
            }.onFailure { err ->
                entries = emptyList()
                errorMessage = err.message ?: "Failed to load folder"
            }
            isLoading = false
        }

        BackHandler(enabled = session != null && pathStack.size > 1) {
            pathStack = pathStack.dropLast(1)
            searchQuery = ""
        }

        if (signOutConfirmOpen) {
            AlertDialog(
                onDismissRequest = { signOutConfirmOpen = false },
                title = { Text("Sign out of ${provider.displayName}?") },
                text = {
                    Text(
                        "Your saved credentials for ${provider.displayName} will be removed from this device.",
                    )
                },
                confirmButton = {
                    TextButton(
                        onClick = {
                            signOutConfirmOpen = false
                            CloudStorageStore.clearSession(context, provider)
                            CloudStorageClient.invalidateCache(provider)
                            CloudOAuthCallbackServer.clearOutcome()
                            pathStack = listOf(rootCrumb)
                            context.toast("Signed out of ${provider.displayName}")
                        },
                    ) {
                        Text("Sign out", color = MaterialTheme.colorScheme.error)
                    }
                },
                dismissButton = {
                    TextButton(onClick = { signOutConfirmOpen = false }) {
                        Text("Cancel")
                    }
                },
            )
        }

        val topBarState = rememberTopAppBarState()
        Scaffold(
            topBarScrollBehavior = TopAppBarDefaults.pinnedScrollBehavior(topBarState),
            topBar = { scrollBehavior ->
                AppBar(
                    title = provider.displayName,
                    navigateUp = {
                        if (session != null && pathStack.size > 1) {
                            pathStack = pathStack.dropLast(1)
                            searchQuery = ""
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
                                        onClick = {
                                            forceRefreshNext = true
                                            refreshTrigger++
                                        },
                                    ),
                                    AppBar.Action(
                                        title = "Sign out",
                                        icon = Icons.AutoMirrored.Outlined.Logout,
                                        onClick = { signOutConfirmOpen = true },
                                    ),
                                ),
                            )
                        }
                    },
                    scrollBehavior = scrollBehavior,
                )
            },
            containerColor = MaterialTheme.colorScheme.background,
        ) { contentPadding ->
            if (session == null) {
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
                    driveRootMode = driveRootMode,
                    onSelectDriveRootMode = { mode ->
                        driveRootMode = mode
                        searchQuery = ""
                    },
                    pathStack = pathStack,
                    entries = entries,
                    searchQuery = searchQuery,
                    onSearchQueryChange = { searchQuery = it },
                    isLoading = isLoading,
                    errorMessage = errorMessage,
                    openingEntryId = openingEntryId,
                    activeDownloads = activeDownloads,
                    contentPadding = contentPadding,
                    onSelectCrumb = { idx ->
                        pathStack = pathStack.take(idx + 1)
                        searchQuery = ""
                    },
                    onOpenFolder = { entry ->
                        pathStack = pathStack + FolderCrumb(entry.id, entry.name)
                        searchQuery = ""
                    },
                    onPlayEntry = { entry ->
                        if (openingEntryId != null) return@CloudBrowserContent
                        openingEntryId = entry.id
                        scope.launch {
                            CloudStorageClient.resolveStream(context, provider, entry)
                                .onSuccess { target ->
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
                                .onFailure { err ->
                                    context.toast(err.message ?: "Could not start playback")
                                }
                            openingEntryId = null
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
                modifier = Modifier.size(size * 0.62f),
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

    // MEGA direct sign-in state
    var megaEmail by rememberSaveable { mutableStateOf("") }
    var megaPassword by rememberSaveable { mutableStateOf("") }
    var megaMfaCode by rememberSaveable { mutableStateOf("") }
    var showMegaPassword by remember { mutableStateOf(false) }
    var showMegaMfaField by rememberSaveable { mutableStateOf(false) }

    // TeraBox mode toggle (Web cookie recommended vs Open Platform OAuth)
    var teraBoxOAuthExpanded by rememberSaveable { mutableStateOf(false) }
    var teraBoxCookieInput by rememberSaveable { mutableStateOf("") }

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
        // Provider hero card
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
                Spacer(Modifier.width(16.dp))
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = provider.displayName,
                        style = MaterialTheme.typography.titleLarge,
                        fontWeight = FontWeight.SemiBold,
                    )
                    Spacer(Modifier.height(2.dp))
                    Text(
                        text = provider.tagline,
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Spacer(Modifier.height(6.dp))
                    Text(
                        text = provider.authMode.label,
                        style = MaterialTheme.typography.labelMedium,
                        color = brandColor,
                        fontWeight = FontWeight.Medium,
                    )
                }
            }
        }

        // Live loopback OAuth wait status banner
        if (providerWaitState != null) {
            OAuthWaitBanner(
                waitState = providerWaitState,
                brandColor = brandColor,
                onCancel = { CloudOAuthCallbackServer.cancel(context) },
            )
        }

        when (provider) {
            CloudProvider.MEGA -> {
                MegaSignInCard(
                    brandColor = brandColor,
                    email = megaEmail,
                    onEmailChange = { megaEmail = it },
                    password = megaPassword,
                    onPasswordChange = { megaPassword = it },
                    showPassword = showMegaPassword,
                    onTogglePassword = { showMegaPassword = !showMegaPassword },
                    showMfaField = showMegaMfaField,
                    onToggleMfaField = { showMegaMfaField = !showMegaMfaField },
                    mfaCode = megaMfaCode,
                    onMfaCodeChange = { megaMfaCode = it },
                    isBusy = isBusy,
                    onSubmit = {
                        isBusy = true
                        localError = null
                        scope.launch {
                            MegaApiClient.login(megaEmail, megaPassword, megaMfaCode)
                                .onSuccess { newSession ->
                                    CloudStorageStore.saveSession(context, newSession)
                                    context.toast("Connected to MEGA")
                                    onSignedIn()
                                }
                                .onFailure { err ->
                                    val msg = err.message ?: "MEGA sign-in failed"
                                    localError = msg
                                    if (msg.contains("2FA", ignoreCase = true) ||
                                        msg.contains("two-factor", ignoreCase = true)
                                    ) {
                                        showMegaMfaField = true
                                    }
                                }
                            isBusy = false
                        }
                    },
                )
            }

            CloudProvider.TERABOX -> {
                TeraBoxSignInCards(
                    brandColor = brandColor,
                    cookieInput = teraBoxCookieInput,
                    onCookieInputChange = { teraBoxCookieInput = it },
                    isBusy = isBusy,
                    onOpenBrowser = { openExternalUrl(context, provider.consoleUrl) },
                    onConnectCookie = {
                        isBusy = true
                        localError = null
                        scope.launch {
                            CloudOAuthManager.signInTeraBoxWeb(context, teraBoxCookieInput)
                                .onSuccess {
                                    context.toast("Connected to TeraBox")
                                    onSignedIn()
                                }
                                .onFailure { err ->
                                    localError = err.message ?: "Could not verify TeraBox session"
                                }
                            isBusy = false
                        }
                    },
                    oauthExpanded = teraBoxOAuthExpanded,
                    onToggleOAuthExpanded = { teraBoxOAuthExpanded = !teraBoxOAuthExpanded },
                    clientId = clientId,
                    onClientIdChange = { clientId = it },
                    clientSecret = clientSecret,
                    onClientSecretChange = { clientSecret = it },
                    showSecret = showSecret,
                    onToggleSecret = { showSecret = !showSecret },
                    onCopyRedirect = { copyToClipboard(context, provider.defaultRedirectUri) },
                    onStartOAuth = {
                        localError = null
                        CloudOAuthManager.startBrowserLogin(context, provider, clientId, clientSecret)
                            .onFailure { err -> localError = err.message ?: "Could not open browser" }
                    },
                )
            }

            else -> {
                BrowserOAuthSignInCards(
                    provider = provider,
                    brandColor = brandColor,
                    clientId = clientId,
                    onClientIdChange = { clientId = it },
                    clientSecret = clientSecret,
                    onClientSecretChange = { clientSecret = it },
                    showSecret = showSecret,
                    onToggleSecret = { showSecret = !showSecret },
                    setupExpanded = setupExpanded,
                    onToggleSetupExpanded = { setupExpanded = !setupExpanded },
                    isWaiting = providerWaitState is OAuthWaitState.Waiting ||
                        providerWaitState is OAuthWaitState.Exchanging,
                    onOpenConsole = { openExternalUrl(context, provider.consoleUrl) },
                    onCopyRedirect = { copyToClipboard(context, provider.defaultRedirectUri) },
                    onStartBrowserSignIn = {
                        localError = null
                        if (clientId.isBlank()) {
                            setupExpanded = true
                            localError = "Enter your ${provider.displayName} Client ID in Setup below first."
                            return@BrowserOAuthSignInCards
                        }
                        CloudOAuthManager.startBrowserLogin(context, provider, clientId, clientSecret)
                            .onFailure { err ->
                                localError = err.message ?: "Could not launch browser sign-in"
                            }
                    },
                )
            }
        }

        if (!localError.isNullOrBlank()) {
            Surface(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(14.dp),
                color = MaterialTheme.colorScheme.errorContainer,
            ) {
                Text(
                    text = localError.orEmpty(),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onErrorContainer,
                    modifier = Modifier.padding(14.dp),
                )
            }
        }
    }
}

@Composable
private fun OAuthWaitBanner(
    waitState: OAuthWaitState,
    brandColor: Color,
    onCancel: () -> Unit,
) {
    val isError = waitState is OAuthWaitState.Error
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(16.dp),
        color = if (isError) {
            MaterialTheme.colorScheme.errorContainer
        } else {
            brandColor.copy(alpha = 0.12f)
        },
        border = BorderStroke(
            1.dp,
            if (isError) MaterialTheme.colorScheme.error.copy(alpha = 0.4f) else brandColor.copy(alpha = 0.35f),
        ),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(14.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (!isError) {
                CircularProgressIndicator(
                    modifier = Modifier.size(20.dp),
                    strokeWidth = 2.dp,
                    color = brandColor,
                )
                Spacer(Modifier.width(12.dp))
            }
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = when (waitState) {
                        is OAuthWaitState.Waiting -> "Waiting for browser sign-in…"
                        is OAuthWaitState.Exchanging -> "Completing sign-in…"
                        is OAuthWaitState.Error -> "Sign-in failed"
                        else -> ""
                    },
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                    color = if (isError) MaterialTheme.colorScheme.onErrorContainer else MaterialTheme.colorScheme.onSurface,
                )
                val detail = when (waitState) {
                    is OAuthWaitState.Waiting -> "Listening locally on ${waitState.redirectUri}"
                    is OAuthWaitState.Exchanging -> "Exchanging authorization token securely"
                    is OAuthWaitState.Error -> waitState.message
                    else -> ""
                }
                if (detail.isNotBlank()) {
                    Text(
                        text = detail,
                        style = MaterialTheme.typography.bodySmall,
                        color = if (isError) {
                            MaterialTheme.colorScheme.onErrorContainer
                        } else {
                            MaterialTheme.colorScheme.onSurfaceVariant
                        },
                    )
                }
            }
            TextButton(onClick = onCancel) {
                Text(if (isError) "Dismiss" else "Cancel")
            }
        }
    }
}

@Suppress("LongParameterList", "LongMethod")
@Composable
private fun BrowserOAuthSignInCards(
    provider: CloudProvider,
    brandColor: Color,
    clientId: String,
    onClientIdChange: (String) -> Unit,
    clientSecret: String,
    onClientSecretChange: (String) -> Unit,
    showSecret: Boolean,
    onToggleSecret: () -> Unit,
    setupExpanded: Boolean,
    onToggleSetupExpanded: () -> Unit,
    isWaiting: Boolean,
    onOpenConsole: () -> Unit,
    onCopyRedirect: () -> Unit,
    onStartBrowserSignIn: () -> Unit,
) {
    // Primary sign-in action card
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
                text = "Sign in using your browser",
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold,
            )
            Text(
                text = "Your browser opens the official ${provider.displayName} consent page and returns " +
                    "automatically to Hikaru through a secure local callback.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Button(
                onClick = onStartBrowserSignIn,
                enabled = !isWaiting,
                modifier = Modifier
                    .fillMaxWidth()
                    .height(48.dp),
                shape = RoundedCornerShape(14.dp),
                colors = ButtonDefaults.buttonColors(
                    containerColor = brandColor,
                    contentColor = Color.White,
                ),
            ) {
                Icon(
                    imageVector = Icons.AutoMirrored.Outlined.OpenInNew,
                    contentDescription = null,
                    modifier = Modifier.size(18.dp),
                )
                Spacer(Modifier.width(8.dp))
                Text(
                    text = if (isWaiting) "Waiting for browser…" else "Sign in with ${provider.displayName}",
                    fontWeight = FontWeight.SemiBold,
                )
            }
        }
    }

    // Collapsible OAuth App Credentials & Setup Guide
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(18.dp),
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        border = BorderStroke(0.5.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.3f)),
    ) {
        Column(modifier = Modifier.padding(16.dp)) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable(onClick = onToggleSetupExpanded),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "OAuth App Credentials",
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold,
                    )
                    Text(
                        text = if (clientId.isNotBlank()) {
                            "Configured • Tap to edit"
                        } else {
                            "Required once • Follow the 3 steps below"
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Icon(
                    imageVector = if (setupExpanded) Icons.Outlined.ExpandLess else Icons.Outlined.ExpandMore,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }

            if (setupExpanded) {
                Spacer(Modifier.height(14.dp))
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    provider.setupSteps.forEachIndexed { index, step ->
                        Row(verticalAlignment = Alignment.Top) {
                            Surface(
                                modifier = Modifier
                                    .padding(top = 1.dp)
                                    .size(20.dp),
                                shape = CircleShape,
                                color = brandColor.copy(alpha = 0.16f),
                            ) {
                                Box(contentAlignment = Alignment.Center) {
                                    Text(
                                        text = "${index + 1}",
                                        style = MaterialTheme.typography.labelSmall,
                                        fontWeight = FontWeight.Bold,
                                        color = brandColor,
                                    )
                                }
                            }
                            Spacer(Modifier.width(10.dp))
                            Text(
                                text = step,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }

                    // Redirect URI copy row
                    Surface(
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(12.dp),
                        color = MaterialTheme.colorScheme.surfaceContainerHighest.copy(alpha = 0.55f),
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 12.dp, vertical = 8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = "Redirect URI",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                                Text(
                                    text = provider.defaultRedirectUri,
                                    style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                            IconButton(onClick = onCopyRedirect) {
                                Icon(
                                    imageVector = Icons.Outlined.ContentCopy,
                                    contentDescription = "Copy redirect URI",
                                    modifier = Modifier.size(18.dp),
                                )
                            }
                        }
                    }

                    OutlinedButton(
                        onClick = onOpenConsole,
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(12.dp),
                    ) {
                        Icon(
                            imageVector = Icons.AutoMirrored.Outlined.OpenInNew,
                            contentDescription = null,
                            modifier = Modifier.size(16.dp),
                        )
                        Spacer(Modifier.width(8.dp))
                        Text("Open ${provider.displayName} Developer Console")
                    }

                    OutlinedTextField(
                        value = clientId,
                        onValueChange = onClientIdChange,
                        label = {
                            Text(
                                if (provider == CloudProvider.DROPBOX) "App Key (Client ID)" else "Client ID",
                            )
                        },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )

                    if (provider.supportsClientSecret) {
                        OutlinedTextField(
                            value = clientSecret,
                            onValueChange = onClientSecretChange,
                            label = {
                                Text(
                                    if (provider.requiresClientSecret) {
                                        "Client Secret"
                                    } else {
                                        "Client Secret (optional)"
                                    },
                                )
                            },
                            singleLine = true,
                            visualTransformation = if (showSecret) {
                                VisualTransformation.None
                            } else {
                                PasswordVisualTransformation()
                            },
                            trailingIcon = {
                                IconButton(onClick = onToggleSecret) {
                                    Icon(
                                        imageVector = if (showSecret) {
                                            Icons.Outlined.VisibilityOff
                                        } else {
                                            Icons.Outlined.Visibility
                                        },
                                        contentDescription = "Toggle secret visibility",
                                    )
                                }
                            },
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                }
            }
        }
    }
}

@Suppress("LongParameterList")
@Composable
private fun MegaSignInCard(
    brandColor: Color,
    email: String,
    onEmailChange: (String) -> Unit,
    password: String,
    onPasswordChange: (String) -> Unit,
    showPassword: Boolean,
    onTogglePassword: () -> Unit,
    showMfaField: Boolean,
    onToggleMfaField: () -> Unit,
    mfaCode: String,
    onMfaCodeChange: (String) -> Unit,
    isBusy: Boolean,
    onSubmit: () -> Unit,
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
                text = "Sign in to your MEGA account",
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold,
            )
            Text(
                text = "Direct MEGA API login (v1 & v2). Your decryption key stays locally on this device.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            OutlinedTextField(
                value = email,
                onValueChange = onEmailChange,
                label = { Text("Email") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )
            OutlinedTextField(
                value = password,
                onValueChange = onPasswordChange,
                label = { Text("Password") },
                singleLine = true,
                visualTransformation = if (showPassword) {
                    VisualTransformation.None
                } else {
                    PasswordVisualTransformation()
                },
                trailingIcon = {
                    IconButton(onClick = onTogglePassword) {
                        Icon(
                            imageVector = if (showPassword) {
                                Icons.Outlined.VisibilityOff
                            } else {
                                Icons.Outlined.Visibility
                            },
                            contentDescription = "Toggle password",
                        )
                    }
                },
                modifier = Modifier.fillMaxWidth(),
            )

            if (showMfaField) {
                OutlinedTextField(
                    value = mfaCode,
                    onValueChange = onMfaCodeChange,
                    label = { Text("6-digit 2FA authenticator code") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
            } else {
                TextButton(
                    onClick = onToggleMfaField,
                    contentPadding = PaddingValues(horizontal = 4.dp, vertical = 0.dp),
                ) {
                    Text("Account has two-factor authentication (2FA)?")
                }
            }

            Button(
                onClick = onSubmit,
                enabled = !isBusy && email.isNotBlank() && password.isNotEmpty(),
                modifier = Modifier
                    .fillMaxWidth()
                    .height(48.dp),
                shape = RoundedCornerShape(14.dp),
                colors = ButtonDefaults.buttonColors(
                    containerColor = brandColor,
                    contentColor = Color.White,
                ),
            ) {
                if (isBusy) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(18.dp),
                        strokeWidth = 2.dp,
                        color = Color.White,
                    )
                    Spacer(Modifier.width(8.dp))
                }
                Text(
                    text = if (isBusy) "Signing in…" else "Sign in to MEGA",
                    fontWeight = FontWeight.SemiBold,
                )
            }
        }
    }
}

@Suppress("LongParameterList", "LongMethod")
@Composable
private fun TeraBoxSignInCards(
    brandColor: Color,
    cookieInput: String,
    onCookieInputChange: (String) -> Unit,
    isBusy: Boolean,
    onOpenBrowser: () -> Unit,
    onConnectCookie: () -> Unit,
    oauthExpanded: Boolean,
    onToggleOAuthExpanded: () -> Unit,
    clientId: String,
    onClientIdChange: (String) -> Unit,
    clientSecret: String,
    onClientSecretChange: (String) -> Unit,
    showSecret: Boolean,
    onToggleSecret: () -> Unit,
    onCopyRedirect: () -> Unit,
    onStartOAuth: () -> Unit,
) {
    // Primary Web Session card (works immediately for every TeraBox user)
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
                text = "Web Session Sign-In (Recommended)",
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold,
            )
            Text(
                text = "Sign in to TeraBox in your browser, copy your ndus cookie (or full Cookie header), " +
                    "and paste it below. Region host and jsToken are resolved automatically.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            OutlinedButton(
                onClick = onOpenBrowser,
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(12.dp),
            ) {
                Icon(
                    imageVector = Icons.AutoMirrored.Outlined.OpenInNew,
                    contentDescription = null,
                    modifier = Modifier.size(16.dp),
                )
                Spacer(Modifier.width(8.dp))
                Text("Open TeraBox in Browser")
            }
            OutlinedTextField(
                value = cookieInput,
                onValueChange = onCookieInputChange,
                label = { Text("ndus cookie or full Cookie header") },
                placeholder = { Text("ndus=Y...") },
                minLines = 2,
                maxLines = 4,
                modifier = Modifier.fillMaxWidth(),
            )
            Button(
                onClick = onConnectCookie,
                enabled = !isBusy && cookieInput.isNotBlank(),
                modifier = Modifier
                    .fillMaxWidth()
                    .height(48.dp),
                shape = RoundedCornerShape(14.dp),
                colors = ButtonDefaults.buttonColors(
                    containerColor = brandColor,
                    contentColor = Color.White,
                ),
            ) {
                if (isBusy) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(18.dp),
                        strokeWidth = 2.dp,
                        color = Color.White,
                    )
                    Spacer(Modifier.width(8.dp))
                }
                Text(
                    text = if (isBusy) "Verifying session…" else "Connect TeraBox",
                    fontWeight = FontWeight.SemiBold,
                )
            }
        }
    }

    // Optional Open Platform OAuth card
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(18.dp),
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        border = BorderStroke(0.5.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.3f)),
    ) {
        Column(modifier = Modifier.padding(16.dp)) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable(onClick = onToggleOAuthExpanded),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "TeraBox Open Platform OAuth",
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold,
                    )
                    Text(
                        text = "Optional • For approved TeraBox developer apps",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Icon(
                    imageVector = if (oauthExpanded) Icons.Outlined.ExpandLess else Icons.Outlined.ExpandMore,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            if (oauthExpanded) {
                Spacer(Modifier.height(12.dp))
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Surface(
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(12.dp),
                        color = MaterialTheme.colorScheme.surfaceContainerHighest.copy(alpha = 0.55f),
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 12.dp, vertical = 8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(
                                text = CloudProvider.TERABOX.defaultRedirectUri,
                                style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                                modifier = Modifier.weight(1f),
                            )
                            IconButton(onClick = onCopyRedirect) {
                                Icon(
                                    imageVector = Icons.Outlined.ContentCopy,
                                    contentDescription = "Copy redirect URI",
                                    modifier = Modifier.size(18.dp),
                                )
                            }
                        }
                    }
                    OutlinedTextField(
                        value = clientId,
                        onValueChange = onClientIdChange,
                        label = { Text("App Key (Client ID)") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    OutlinedTextField(
                        value = clientSecret,
                        onValueChange = onClientSecretChange,
                        label = { Text("Secret Key") },
                        singleLine = true,
                        visualTransformation = if (showSecret) {
                            VisualTransformation.None
                        } else {
                            PasswordVisualTransformation()
                        },
                        trailingIcon = {
                            IconButton(onClick = onToggleSecret) {
                                Icon(
                                    imageVector = if (showSecret) {
                                        Icons.Outlined.VisibilityOff
                                    } else {
                                        Icons.Outlined.Visibility
                                    },
                                    contentDescription = "Toggle secret",
                                )
                            }
                        },
                        modifier = Modifier.fillMaxWidth(),
                    )
                    OutlinedButton(
                        onClick = onStartOAuth,
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(12.dp),
                    ) {
                        Text("Sign in via TeraBox OAuth")
                    }
                }
            }
        }
    }
}

@Suppress("LongParameterList", "LongMethod")
@Composable
private fun CloudBrowserContent(
    provider: CloudProvider,
    session: CloudSession,
    driveRootMode: String,
    onSelectDriveRootMode: (String) -> Unit,
    pathStack: List<FolderCrumb>,
    entries: List<CloudEntry>,
    searchQuery: String,
    onSearchQueryChange: (String) -> Unit,
    isLoading: Boolean,
    errorMessage: String?,
    openingEntryId: String?,
    activeDownloads: Map<String, Float>,
    contentPadding: PaddingValues,
    onSelectCrumb: (Int) -> Unit,
    onOpenFolder: (CloudEntry) -> Unit,
    onPlayEntry: (CloudEntry) -> Unit,
    onDownloadEntry: (CloudEntry) -> Unit,
    onRetry: () -> Unit,
) {
    val brandColor = Color(provider.brandColorHex)
    val filteredEntries = remember(entries, searchQuery) {
        val q = searchQuery.trim()
        if (q.isEmpty()) entries else entries.filter { it.name.contains(q, ignoreCase = true) }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(top = contentPadding.calculateTopPadding()),
    ) {
        // Account & storage quota banner
        Surface(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 8.dp),
            shape = RoundedCornerShape(16.dp),
            color = MaterialTheme.colorScheme.surfaceContainerLow,
            border = BorderStroke(0.5.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.3f)),
        ) {
            Column(modifier = Modifier.padding(14.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    CloudProviderBadge(provider = provider, size = 36.dp, cornerRadius = 10.dp)
                    Spacer(Modifier.width(12.dp))
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = session.accountLabel.ifBlank { provider.displayName },
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        val quotaText = formatQuotaSummary(session)
                        if (quotaText.isNotBlank()) {
                            Text(
                                text = quotaText,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                    Text(
                        text = "${entries.size} items",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                if (session.quota.hasValidQuota) {
                    Spacer(Modifier.height(10.dp))
                    LinearProgressIndicator(
                        progress = { session.quota.fraction },
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(5.dp)
                            .clip(CircleShape),
                        color = brandColor,
                        trackColor = MaterialTheme.colorScheme.surfaceVariant,
                    )
                }
            }
        }

        // Google Drive root switcher (My Drive vs Shared with me)
        if (provider == CloudProvider.GOOGLE_DRIVE) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 2.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                FilterChip(
                    selected = driveRootMode == CloudStorageClient.GOOGLE_DRIVE_ROOT,
                    onClick = { onSelectDriveRootMode(CloudStorageClient.GOOGLE_DRIVE_ROOT) },
                    label = { Text("My Drive") },
                )
                FilterChip(
                    selected = driveRootMode == CloudStorageClient.GOOGLE_DRIVE_SHARED,
                    onClick = { onSelectDriveRootMode(CloudStorageClient.GOOGLE_DRIVE_SHARED) },
                    label = { Text("Shared with me") },
                )
            }
        }

        // Folder breadcrumbs
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState())
                .padding(horizontal = 16.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            pathStack.forEachIndexed { idx, crumb ->
                if (idx > 0) {
                    Icon(
                        imageVector = Icons.AutoMirrored.Outlined.KeyboardArrowRight,
                        contentDescription = null,
                        modifier = Modifier.size(16.dp),
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                val isCurrent = idx == pathStack.lastIndex
                Surface(
                    shape = RoundedCornerShape(10.dp),
                    color = if (isCurrent) {
                        brandColor.copy(alpha = 0.14f)
                    } else {
                        MaterialTheme.colorScheme.surfaceContainerLow
                    },
                    modifier = Modifier.clickable { onSelectCrumb(idx) },
                ) {
                    Text(
                        text = crumb.name,
                        style = MaterialTheme.typography.labelLarge,
                        fontWeight = if (isCurrent) FontWeight.SemiBold else FontWeight.Normal,
                        color = if (isCurrent) brandColor else MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                    )
                }
            }
        }

        // Folder search bar (shown when folder has items)
        if (entries.isNotEmpty() || searchQuery.isNotBlank()) {
            OutlinedTextField(
                value = searchQuery,
                onValueChange = onSearchQueryChange,
                placeholder = { Text("Filter in ${pathStack.lastOrNull()?.name ?: "folder"}") },
                leadingIcon = {
                    Icon(
                        imageVector = Icons.Outlined.Search,
                        contentDescription = null,
                        modifier = Modifier.size(18.dp),
                    )
                },
                trailingIcon = if (searchQuery.isNotEmpty()) {
                    {
                        IconButton(onClick = { onSearchQueryChange("") }) {
                            Icon(
                                imageVector = Icons.Outlined.Close,
                                contentDescription = "Clear filter",
                                modifier = Modifier.size(18.dp),
                            )
                        }
                    }
                } else {
                    null
                },
                singleLine = true,
                shape = RoundedCornerShape(14.dp),
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 4.dp),
            )
        }

        when {
            isLoading -> {
                Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        CircularProgressIndicator(color = brandColor)
                        Spacer(Modifier.height(12.dp))
                        Text(
                            text = "Loading ${pathStack.lastOrNull()?.name ?: "files"}…",
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }
            !errorMessage.isNullOrBlank() -> {
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(24.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        Text(
                            text = errorMessage,
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.error,
                        )
                        Spacer(Modifier.height(12.dp))
                        Button(onClick = onRetry, shape = RoundedCornerShape(12.dp)) {
                            Text("Retry")
                        }
                    }
                }
            }
            filteredEntries.isEmpty() -> {
                Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    Text(
                        text = if (searchQuery.isNotBlank()) {
                            "No matches for \"$searchQuery\""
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
                    contentPadding = PaddingValues(
                        start = 16.dp,
                        end = 16.dp,
                        top = 6.dp,
                        bottom = contentPadding.calculateBottomPadding() + 24.dp,
                    ),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    items(filteredEntries, key = { "${it.isFolder}_${it.id}_${it.name}" }) { entry ->
                        CloudEntryRow(
                            entry = entry,
                            brandColor = brandColor,
                            isOpening = openingEntryId == entry.id,
                            downloadProgress = activeDownloads[entry.id],
                            onClick = {
                                when {
                                    entry.isFolder -> onOpenFolder(entry)
                                    entry.isVideo || entry.isAudio -> onPlayEntry(entry)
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
private fun CloudEntryRow(
    entry: CloudEntry,
    brandColor: Color,
    isOpening: Boolean,
    downloadProgress: Float?,
    onClick: () -> Unit,
    onDownload: () -> Unit,
) {
    val iconBg = when {
        entry.isFolder -> MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.7f)
        entry.isVideo -> brandColor.copy(alpha = 0.14f)
        entry.isAudio -> MaterialTheme.colorScheme.tertiaryContainer.copy(alpha = 0.7f)
        else -> MaterialTheme.colorScheme.surfaceContainerHighest.copy(alpha = 0.7f)
    }
    val iconTint = when {
        entry.isFolder -> MaterialTheme.colorScheme.onSecondaryContainer
        entry.isVideo -> brandColor
        entry.isAudio -> MaterialTheme.colorScheme.onTertiaryContainer
        else -> MaterialTheme.colorScheme.onSurfaceVariant
    }
    val iconVector = when {
        entry.isFolder -> Icons.Outlined.Folder
        entry.isVideo -> Icons.Outlined.PlayCircle
        entry.isAudio -> Icons.Outlined.AudioFile
        else -> Icons.Outlined.InsertDriveFile
    }

    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick),
        shape = RoundedCornerShape(16.dp),
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        border = BorderStroke(0.5.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.25f)),
    ) {
        Column(modifier = Modifier.padding(horizontal = 12.dp, vertical = 11.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Surface(
                    modifier = Modifier.size(40.dp),
                    shape = RoundedCornerShape(11.dp),
                    color = iconBg,
                ) {
                    Box(contentAlignment = Alignment.Center) {
                        if (isOpening) {
                            CircularProgressIndicator(
                                modifier = Modifier.size(20.dp),
                                strokeWidth = 2.dp,
                                color = iconTint,
                            )
                        } else {
                            Icon(
                                imageVector = iconVector,
                                contentDescription = null,
                                tint = iconTint,
                                modifier = Modifier.size(22.dp),
                            )
                        }
                    }
                }
                Spacer(Modifier.width(12.dp))
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = entry.name,
                        style = MaterialTheme.typography.bodyLarge.copy(
                            fontWeight = if (entry.isFolder) FontWeight.SemiBold else FontWeight.Medium,
                            fontSize = 15.sp,
                        ),
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                    val meta = buildEntryMeta(entry)
                    if (meta.isNotBlank()) {
                        Text(
                            text = meta,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
                if (entry.isFolder) {
                    Icon(
                        imageVector = Icons.AutoMirrored.Outlined.KeyboardArrowRight,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.6f),
                    )
                } else {
                    if (downloadProgress != null) {
                        val pct = (downloadProgress * 100f).toInt().coerceIn(0, 100)
                        Text(
                            text = "$pct%",
                            style = MaterialTheme.typography.labelMedium,
                            fontWeight = FontWeight.SemiBold,
                            color = brandColor,
                            modifier = Modifier.padding(horizontal = 8.dp),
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
            if (downloadProgress != null) {
                Spacer(Modifier.height(8.dp))
                LinearProgressIndicator(
                    progress = { downloadProgress.coerceIn(0f, 1f) },
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(4.dp)
                        .clip(CircleShape),
                    color = brandColor,
                )
            }
        }
    }
}

internal fun formatQuotaSummary(session: CloudSession): String {
    if (!session.quota.hasValidQuota) return ""
    return "${formatCloudBytes(session.quota.usedBytes)} / ${formatCloudBytes(session.quota.totalBytes)}"
}

internal fun formatCloudBytes(bytes: Long): String {
    if (bytes <= 0L) return "0 B"
    return when {
        bytes >= BYTES_PER_TB -> String.format(Locale.US, "%.2f TB", bytes.toDouble() / BYTES_PER_TB)
        bytes >= BYTES_PER_GB -> String.format(Locale.US, "%.2f GB", bytes.toDouble() / BYTES_PER_GB)
        bytes >= BYTES_PER_MB -> String.format(Locale.US, "%.1f MB", bytes.toDouble() / BYTES_PER_MB)
        bytes >= BYTES_PER_KB -> String.format(Locale.US, "%.0f KB", bytes.toDouble() / BYTES_PER_KB)
        else -> "$bytes B"
    }
}

private fun buildEntryMeta(entry: CloudEntry): String = buildString {
    if (entry.isFolder) {
        append("Folder")
    } else {
        if (entry.sizeBytes > 0L) {
            append(formatCloudBytes(entry.sizeBytes))
        }
        val ext = entry.name.substringAfterLast('.', "").uppercase()
        if (ext.isNotBlank() && ext.length <= 5 && ext != entry.name.uppercase()) {
            if (isNotEmpty()) append(" • ")
            append(ext)
        }
    }
    if (entry.modifiedAtMs > 0L) {
        val date = runCatching {
            SimpleDateFormat("MMM d, yyyy", Locale.US).format(Date(entry.modifiedAtMs))
        }.getOrNull()
        if (!date.isNullOrBlank()) {
            if (isNotEmpty()) append(" • ")
            append(date)
        }
    }
}

private fun copyToClipboard(context: Context, value: String) {
    val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
    cm?.setPrimaryClip(ClipData.newPlainText("Redirect URI", value))
    context.toast("Copied $value")
}

private fun openExternalUrl(context: Context, url: String) {
    runCatching {
        val intent = Intent(Intent.ACTION_VIEW, Uri.parse(url)).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        context.startActivity(intent)
    }.onFailure {
        context.toast("Could not open browser")
    }
}
