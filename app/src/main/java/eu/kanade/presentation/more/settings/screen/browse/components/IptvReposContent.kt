package eu.kanade.presentation.more.settings.screen.browse.components

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.OpenInNew
import androidx.compose.material.icons.automirrored.outlined.PlaylistPlay
import androidx.compose.material.icons.outlined.CheckCircle
import androidx.compose.material.icons.outlined.ContentCopy
import androidx.compose.material.icons.outlined.Delete
import androidx.compose.material.icons.outlined.Dns
import androidx.compose.material.icons.outlined.ErrorOutline
import androidx.compose.material.icons.outlined.ExpandLess
import androidx.compose.material.icons.outlined.ExpandMore
import androidx.compose.material.icons.outlined.FolderOpen
import androidx.compose.material.icons.outlined.LiveTv
import androidx.compose.material.icons.outlined.Lock
import androidx.compose.material.icons.outlined.Person
import androidx.compose.material.icons.outlined.Public
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material.icons.outlined.Tune
import androidx.compose.material.icons.outlined.Visibility
import androidx.compose.material.icons.outlined.VisibilityOff
import androidx.compose.material.icons.outlined.WarningAmber
import androidx.compose.material.icons.outlined.Link
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.ElevatedCard
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import kotlinx.coroutines.delay
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import eu.kanade.tachiyomi.data.iptv.IptvPresets
import eu.kanade.tachiyomi.data.iptv.IptvRepo
import eu.kanade.tachiyomi.data.iptv.IptvRepoType
import eu.kanade.tachiyomi.data.iptv.IptvRepoUrlHelper
import eu.kanade.tachiyomi.util.system.copyToClipboard
import kotlinx.collections.immutable.ImmutableList
import tachiyomi.i18n.MR
import tachiyomi.presentation.core.components.material.padding
import tachiyomi.presentation.core.i18n.stringResource
import java.text.DateFormat
import java.text.NumberFormat
import java.util.Date

@Composable
fun IptvReposContent(
    repos: ImmutableList<IptvRepo>,
    lazyListState: LazyListState,
    paddingValues: PaddingValues,
    onOpenWebsite: (String) -> Unit,
    onClickRefreshRepo: (String) -> Unit,
    onClickDelete: (IptvRepo) -> Unit,
    onToggleVisibility: (String, Boolean) -> Unit,
    modifier: Modifier = Modifier,
) {
    val activeCount = remember(repos) { repos.count { it.isVisible } }
    val totalChannels = remember(repos) { repos.filter { it.isVisible }.sumOf { it.channelCount } }
    val errorCount = remember(repos) { repos.count { !it.lastError.isNullOrBlank() } }
    val nf = remember { NumberFormat.getIntegerInstance() }

    LazyColumn(
        state = lazyListState,
        contentPadding = paddingValues,
        verticalArrangement = Arrangement.spacedBy(10.dp),
        modifier = modifier,
    ) {
        item(key = "iptv_summary_header") {
            Surface(
                shape = RoundedCornerShape(16.dp),
                color = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.45f),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 14.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    IptvStatBlock("Sources", "${repos.size}")
                    IptvStatBlock("Active", "$activeCount")
                    IptvStatBlock("Channels", nf.format(totalChannels))
                    IptvStatBlock(
                        label = "Health",
                        value = if (errorCount == 0) "OK" else "$errorCount err",
                        tint = if (errorCount == 0) Color(0xFF4CAF50) else MaterialTheme.colorScheme.error,
                    )
                }
            }
        }
        items(items = repos, key = { it.id }) { repo ->
            IptvRepoListItem(
                modifier = Modifier.animateItem(),
                repo = repo,
                onOpenWebsite = { repo.website?.let(onOpenWebsite) },
                onRefresh = { onClickRefreshRepo(repo.id) },
                onDelete = { onClickDelete(repo) },
                onToggleVisibility = { onToggleVisibility(repo.id, !repo.isVisible) },
            )
        }
    }
}

@Composable
private fun IptvStatBlock(label: String, value: String, tint: Color = MaterialTheme.colorScheme.onSurface) {
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        Text(value, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold, color = tint)
        Text(label, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@Composable
private fun IptvRepoListItem(
    repo: IptvRepo,
    onOpenWebsite: () -> Unit,
    onRefresh: () -> Unit,
    onDelete: () -> Unit,
    onToggleVisibility: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val nf = remember { NumberFormat.getIntegerInstance() }
    val safeUrl = remember(repo) { IptvRepoUrlHelper.displayUrl(repo) }
    val (typeLabel, typeIcon, badgeColor, badgeFg) = when (repo.type) {
        IptvRepoType.M3U -> Quad("M3U", Icons.AutoMirrored.Outlined.PlaylistPlay, MaterialTheme.colorScheme.secondaryContainer, MaterialTheme.colorScheme.onSecondaryContainer)
        IptvRepoType.JSON_REPO -> Quad("JSON", Icons.Outlined.FolderOpen, MaterialTheme.colorScheme.tertiaryContainer, MaterialTheme.colorScheme.onTertiaryContainer)
        IptvRepoType.XTREAM -> Quad("XTREAM", Icons.Outlined.Dns, MaterialTheme.colorScheme.primaryContainer, MaterialTheme.colorScheme.onPrimaryContainer)
    }
    val statusColor = when {
        !repo.isVisible -> MaterialTheme.colorScheme.outline
        !repo.lastError.isNullOrBlank() -> MaterialTheme.colorScheme.error
        repo.lastUpdatedMs > 0L -> Color(0xFF4CAF50)
        else -> MaterialTheme.colorScheme.primary
    }
    val nowMs by produceState(initialValue = System.currentTimeMillis(), repo.lastUpdatedMs) {
        if (repo.lastUpdatedMs <= 0L) return@produceState
        while (true) {
            delay(60_000L)
            value = System.currentTimeMillis()
        }
    }
    val updatedLabel = remember(repo.lastUpdatedMs, nowMs) {
        if (repo.lastUpdatedMs > 0L) formatRelativeTime(repo.lastUpdatedMs, nowMs) else "Not synced"
    }

    ElevatedCard(
        shape = RoundedCornerShape(16.dp),
        modifier = modifier.fillMaxWidth().alpha(if (repo.isVisible) 1f else 0.72f),
    ) {
        Column(modifier = Modifier.fillMaxWidth()) {
            Row(
                modifier = Modifier.fillMaxWidth().padding(start = 14.dp, top = 14.dp, end = 12.dp, bottom = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Box(modifier = Modifier.size(44.dp)) {
                    Box(
                        modifier = Modifier.size(44.dp).clip(RoundedCornerShape(12.dp)).background(badgeColor),
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(typeIcon, contentDescription = null, tint = badgeFg, modifier = Modifier.size(22.dp))
                    }
                    Box(
                        modifier = Modifier
                            .size(11.dp)
                            .align(Alignment.BottomEnd)
                            .clip(CircleShape)
                            .background(MaterialTheme.colorScheme.surface)
                            .padding(2.dp)
                            .clip(CircleShape)
                            .background(statusColor),
                    )
                }
                Spacer(modifier = Modifier.width(12.dp))
                Column(modifier = Modifier.weight(1f)) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text(
                            text = repo.name,
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f, fill = false),
                        )
                        IptvMetaPill(typeLabel, badgeColor, badgeFg)
                        if (repo.type == IptvRepoType.XTREAM) {
                            IptvMetaPill(
                                text = repo.streamFormat.uppercase(),
                                bg = MaterialTheme.colorScheme.surfaceContainerHighest,
                                fg = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                    repo.author?.takeIf { it.isNotBlank() }?.let { author ->
                        Text(author, style = MaterialTheme.typography.labelSmall, fontStyle = FontStyle.Italic, color = MaterialTheme.colorScheme.primary)
                    }
                    Spacer(modifier = Modifier.height(2.dp))
                    Text(safeUrl, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Spacer(modifier = Modifier.height(6.dp))
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(
                            text = "${nf.format(repo.channelCount)} channels",
                            style = MaterialTheme.typography.labelSmall,
                            fontWeight = FontWeight.Medium,
                            color = MaterialTheme.colorScheme.onSurface,
                        )
                        Text("·", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        Icon(
                            imageVector = if (repo.lastError.isNullOrBlank()) Icons.Outlined.CheckCircle else Icons.Outlined.ErrorOutline,
                            contentDescription = null,
                            tint = statusColor,
                            modifier = Modifier.size(13.dp),
                        )
                        Text(
                            text = if (repo.isVisible) updatedLabel else "Hidden",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }
            if (!repo.lastError.isNullOrBlank()) {
                Surface(
                    shape = RoundedCornerShape(10.dp),
                    color = MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.65f),
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 14.dp).padding(bottom = 8.dp),
                ) {
                    Text(
                        text = repo.lastError,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onErrorContainer,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                    )
                }
            }
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.45f))
            Row(
                modifier = Modifier.fillMaxWidth().padding(horizontal = 6.dp, vertical = 2.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    IconButton(onClick = onToggleVisibility) {
                        Icon(
                            imageVector = if (repo.isVisible) Icons.Outlined.Visibility else Icons.Outlined.VisibilityOff,
                            contentDescription = if (repo.isVisible) "Hide IPTV repo" else "Show IPTV repo",
                        )
                    }
                    IconButton(onClick = onRefresh) {
                        Icon(Icons.Outlined.Refresh, contentDescription = "Refresh IPTV playlist")
                    }
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    if (!repo.website.isNullOrBlank()) {
                        IconButton(onClick = onOpenWebsite) {
                            Icon(Icons.AutoMirrored.Outlined.OpenInNew, contentDescription = stringResource(MR.strings.action_open_in_browser))
                        }
                    }
                    IconButton(onClick = { val c = IptvRepoUrlHelper.copyUrl(repo); context.copyToClipboard(c, c) }) {
                        Icon(Icons.Outlined.ContentCopy, contentDescription = stringResource(MR.strings.action_copy_to_clipboard))
                    }
                    IconButton(onClick = onDelete) {
                        Icon(Icons.Outlined.Delete, contentDescription = stringResource(MR.strings.action_delete))
                    }
                }
            }
        }
    }
}

@Composable
private fun IptvMetaPill(text: String, bg: Color, fg: Color) {
    Surface(shape = RoundedCornerShape(6.dp), color = bg) {
        Text(text, style = MaterialTheme.typography.labelSmall, fontWeight = FontWeight.SemiBold, color = fg, maxLines = 1, softWrap = false, modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp))
    }
}

private data class Quad<A, B, C, D>(val a: A, val b: B, val c: C, val d: D)

private fun formatRelativeTime(timestampMs: Long, nowMs: Long = System.currentTimeMillis()): String {
    val diff = (nowMs - timestampMs).coerceAtLeast(0L)
    val mins = diff / 60_000L
    return when {
        mins < 1L -> "Just now"
        mins < 60L -> "${mins}m ago"
        mins < 1_440L -> "${mins / 60L}h ago"
        else -> DateFormat.getDateInstance(DateFormat.SHORT).format(Date(timestampMs))
    }
}

@Composable
fun IptvRepoCreateDialog(
    onDismissRequest: () -> Unit,
    onCreateM3uOrJson: (url: String, name: String?, userAgent: String?) -> Unit,
    onCreateXtream: (name: String, serverUrl: String, username: String, password: String, streamFormat: String, userAgent: String?, allowInsecureHttp: Boolean) -> Unit,
) {
    var mode by remember { mutableIntStateOf(0) }
    var name by remember { mutableStateOf("") }
    var url by remember { mutableStateOf("") }
    var userAgent by remember { mutableStateOf("") }
    var username by remember { mutableStateOf("") }
    var password by remember { mutableStateOf("") }
    var showPassword by remember { mutableStateOf(false) }
    var showAdvanced by remember { mutableStateOf(false) }
    var streamFormat by remember { mutableStateOf("m3u8") }
    var allowInsecureHttp by remember { mutableStateOf(false) }
    val isInsecureXtream = mode == 1 && IptvRepoUrlHelper.isInsecureHttpUrl(url)
    val canSubmit = if (mode == 0) {
        url.trim().isNotEmpty()
    } else {
        url.trim().isNotEmpty() && username.trim().isNotEmpty() && password.trim().isNotEmpty() && (!isInsecureXtream || allowInsecureHttp)
    }

    AlertDialog(
        onDismissRequest = onDismissRequest,
        title = {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Box(
                    modifier = Modifier.size(40.dp).clip(RoundedCornerShape(12.dp)).background(MaterialTheme.colorScheme.primaryContainer),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(Icons.Outlined.LiveTv, contentDescription = null, tint = MaterialTheme.colorScheme.onPrimaryContainer)
                }
                Column {
                    Text("Add IPTV Source", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.SemiBold)
                    Text("Playlists, JSON repos & Xtream", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        },
        text = {
            Column(
                modifier = Modifier.fillMaxWidth().verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                SingleChoiceSegmentedButtonRow(modifier = Modifier.fillMaxWidth()) {
                    SegmentedButton(
                        selected = mode == 0,
                        onClick = { mode = 0 },
                        shape = SegmentedButtonDefaults.itemShape(0, 2),
                    ) { Text("M3U / JSON", maxLines = 1, softWrap = false) }
                    SegmentedButton(
                        selected = mode == 1,
                        onClick = { mode = 1 },
                        shape = SegmentedButtonDefaults.itemShape(1, 2),
                    ) { Text("Xtream", maxLines = 1, softWrap = false) }
                }

                if (mode == 0) {
                    if (IptvPresets.starterPresets.isNotEmpty()) {
                        Text("Quick-add public playlists", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        IptvPresets.starterPresets.forEach { preset ->
                            Surface(
                                shape = RoundedCornerShape(12.dp),
                                color = MaterialTheme.colorScheme.surfaceContainerHigh,
                                modifier = Modifier.fillMaxWidth().clickable { name = preset.name; url = preset.url },
                            ) {
                                Row(modifier = Modifier.padding(horizontal = 12.dp, vertical = 9.dp), verticalAlignment = Alignment.CenterVertically) {
                                    Icon(Icons.Outlined.Public, contentDescription = null, tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(18.dp))
                                    Spacer(modifier = Modifier.width(10.dp))
                                    Column(modifier = Modifier.weight(1f)) {
                                        Text(preset.name, style = MaterialTheme.typography.labelLarge, maxLines = 1)
                                        Text(preset.description, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1)
                                    }
                                }
                            }
                        }
                    }
                    OutlinedTextField(
                        value = name,
                        onValueChange = { name = it },
                        label = { Text("Display name", maxLines = 1) },
                        placeholder = { Text("Optional") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    OutlinedTextField(
                        value = url,
                        onValueChange = { url = it },
                        label = { Text("Playlist or JSON URL", maxLines = 1) },
                        placeholder = { Text("https://.../playlist.m3u") },
                        leadingIcon = { Icon(Icons.Outlined.Link, contentDescription = null) },
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                } else {
                    OutlinedTextField(
                        value = name,
                        onValueChange = { name = it },
                        label = { Text("Display name", maxLines = 1) },
                        placeholder = { Text("Optional") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    OutlinedTextField(
                        value = url,
                        onValueChange = { url = it },
                        label = { Text("Server URL", maxLines = 1) },
                        placeholder = { Text("https://server.example:8443") },
                        leadingIcon = { Icon(Icons.Outlined.Dns, contentDescription = null) },
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    OutlinedTextField(
                        value = username,
                        onValueChange = { username = it },
                        label = { Text("Username", maxLines = 1) },
                        leadingIcon = { Icon(Icons.Outlined.Person, contentDescription = null) },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    OutlinedTextField(
                        value = password,
                        onValueChange = { password = it },
                        label = { Text("Password", maxLines = 1) },
                        leadingIcon = { Icon(Icons.Outlined.Lock, contentDescription = null) },
                        trailingIcon = {
                            IconButton(onClick = { showPassword = !showPassword }) {
                                Icon(if (showPassword) Icons.Outlined.VisibilityOff else Icons.Outlined.Visibility, contentDescription = "Toggle password")
                            }
                        },
                        visualTransformation = if (showPassword) VisualTransformation.None else PasswordVisualTransformation(),
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text("Stream format", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        SingleChoiceSegmentedButtonRow(modifier = Modifier.fillMaxWidth()) {
                            SegmentedButton(
                                selected = streamFormat == "m3u8",
                                onClick = { streamFormat = "m3u8" },
                                shape = SegmentedButtonDefaults.itemShape(0, 2),
                            ) { Text("HLS (m3u8)", maxLines = 1, softWrap = false) }
                            SegmentedButton(
                                selected = streamFormat == "ts",
                                onClick = { streamFormat = "ts" },
                                shape = SegmentedButtonDefaults.itemShape(1, 2),
                            ) { Text("MPEG-TS", maxLines = 1, softWrap = false) }
                        }
                    }
                    if (isInsecureXtream) {
                        Surface(
                            shape = RoundedCornerShape(12.dp),
                            color = MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.7f),
                            modifier = Modifier.fillMaxWidth().clickable { allowInsecureHttp = !allowInsecureHttp },
                        ) {
                            Row(modifier = Modifier.padding(end = 10.dp), verticalAlignment = Alignment.CenterVertically) {
                                Checkbox(checked = allowInsecureHttp, onCheckedChange = { allowInsecureHttp = it })
                                Icon(Icons.Outlined.WarningAmber, contentDescription = null, tint = MaterialTheme.colorScheme.error, modifier = Modifier.size(18.dp))
                                Spacer(modifier = Modifier.width(6.dp))
                                Text("Send credentials over unencrypted HTTP", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onErrorContainer)
                            }
                        }
                    }
                }

                Surface(
                    shape = RoundedCornerShape(10.dp),
                    color = MaterialTheme.colorScheme.surfaceContainerLow,
                    modifier = Modifier.fillMaxWidth().clickable { showAdvanced = !showAdvanced },
                ) {
                    Row(modifier = Modifier.padding(horizontal = 12.dp, vertical = 9.dp), verticalAlignment = Alignment.CenterVertically) {
                        Icon(Icons.Outlined.Tune, contentDescription = null, modifier = Modifier.size(18.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
                        Spacer(modifier = Modifier.width(8.dp))
                        Text("Advanced options", style = MaterialTheme.typography.labelMedium, modifier = Modifier.weight(1f))
                        Icon(if (showAdvanced) Icons.Outlined.ExpandLess else Icons.Outlined.ExpandMore, contentDescription = null, modifier = Modifier.size(18.dp))
                    }
                }
                AnimatedVisibility(visible = showAdvanced) {
                    OutlinedTextField(
                        value = userAgent,
                        onValueChange = { userAgent = it },
                        label = { Text("User-Agent", maxLines = 1) },
                        placeholder = { Text("Optional custom header") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            }
        },
        confirmButton = {
            Button(
                enabled = canSubmit,
                onClick = {
                    if (mode == 0) {
                        onCreateM3uOrJson(url.trim(), name.trim().takeIf { it.isNotEmpty() }, userAgent.trim().takeIf { it.isNotEmpty() })
                    } else {
                        onCreateXtream(name.trim(), url.trim(), username.trim(), password.trim(), streamFormat, userAgent.trim().takeIf { it.isNotEmpty() }, allowInsecureHttp)
                    }
                    onDismissRequest()
                },
            ) { Text(stringResource(MR.strings.action_add)) }
        },
        dismissButton = {
            TextButton(onClick = onDismissRequest) { Text(stringResource(MR.strings.action_cancel)) }
        },
    )
}

@Composable
fun IptvRepoDeleteDialog(
    repoName: String,
    onDismissRequest: () -> Unit,
    onDelete: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismissRequest,
        title = { Text("Remove IPTV Source") },
        text = { Text("Remove \"$repoName\" and its cached channels?") },
        confirmButton = {
            TextButton(onClick = { onDelete(); onDismissRequest() }) { Text(stringResource(MR.strings.action_ok)) }
        },
        dismissButton = {
            TextButton(onClick = onDismissRequest) { Text(stringResource(MR.strings.action_cancel)) }
        },
    )
}
