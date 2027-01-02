@file:JvmName("ExtensionReposScreenKt")

package eu.kanade.presentation.more.settings.screen.browse.components

import androidx.compose.animation.AnimatedContent
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Extension
import androidx.compose.material.icons.outlined.LiveTv
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import eu.kanade.presentation.category.components.CategoryFloatingActionButton
import eu.kanade.presentation.components.AppBar
import eu.kanade.presentation.more.settings.screen.browse.RepoScreenState
import eu.kanade.tachiyomi.data.iptv.IptvRepo
import mihon.domain.extensionrepo.model.ExtensionRepo
import tachiyomi.i18n.MR
import tachiyomi.presentation.core.components.material.Scaffold
import tachiyomi.presentation.core.components.material.padding
import tachiyomi.presentation.core.components.material.topSmallPaddingValues
import tachiyomi.presentation.core.i18n.stringResource
import tachiyomi.presentation.core.screens.EmptyScreen
import tachiyomi.presentation.core.util.plus

@Composable
fun ExtensionReposScreen(
    state: RepoScreenState.Success,
    selectedTab: Int,
    onSelectTab: (Int) -> Unit,
    onClickCreate: () -> Unit,
    onClickCreateIptv: () -> Unit,
    onOpenWebsite: (ExtensionRepo) -> Unit,
    onOpenIptvWebsite: (String) -> Unit,
    onClickDelete: (String) -> Unit,
    onClickDeleteIptv: (IptvRepo) -> Unit,
    onToggleVisibility: (String, Boolean) -> Unit,
    onToggleIptvVisibility: (String, Boolean) -> Unit,
    onClickRefresh: () -> Unit,
    onClickRefreshIptv: () -> Unit,
    onClickRefreshIptvRepo: (String) -> Unit,
    navigateUp: () -> Unit,
) {
    val extListState = rememberLazyListState()
    val iptvListState = rememberLazyListState()
    val activeListState = if (selectedTab == 0) extListState else iptvListState

    Scaffold(
        topBar = { scrollBehavior ->
            AppBar(
                navigateUp = navigateUp,
                title = stringResource(MR.strings.label_extension_repos),
                scrollBehavior = scrollBehavior,
                actions = {
                    IconButton(
                        onClick = if (selectedTab == 0) onClickRefresh else onClickRefreshIptv,
                    ) {
                        Icon(
                            imageVector = Icons.Outlined.Refresh,
                            contentDescription = stringResource(resource = MR.strings.action_webview_refresh),
                        )
                    }
                },
            )
        },
        floatingActionButton = {
            CategoryFloatingActionButton(
                lazyListState = activeListState,
                onCreate = if (selectedTab == 0) onClickCreate else onClickCreateIptv,
            )
        },
    ) { paddingValues ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(paddingValues),
        ) {
            SingleChoiceSegmentedButtonRow(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(
                        horizontal = MaterialTheme.padding.medium,
                        vertical = MaterialTheme.padding.small,
                    ),
            ) {
                SegmentedButton(
                    selected = selectedTab == 0,
                    onClick = { onSelectTab(0) },
                    shape = SegmentedButtonDefaults.itemShape(index = 0, count = 2),
                    icon = {
                        Icon(
                            imageVector = Icons.Outlined.Extension,
                            contentDescription = null,
                            modifier = Modifier.size(18.dp),
                        )
                    },
                ) {
                    Spacer(modifier = Modifier.width(4.dp))
                    Text("Extensions (${state.repos.size})")
                }
                SegmentedButton(
                    selected = selectedTab == 1,
                    onClick = { onSelectTab(1) },
                    shape = SegmentedButtonDefaults.itemShape(index = 1, count = 2),
                    icon = {
                        Icon(
                            imageVector = Icons.Outlined.LiveTv,
                            contentDescription = null,
                            modifier = Modifier.size(18.dp),
                        )
                    },
                ) {
                    Spacer(modifier = Modifier.width(4.dp))
                    Text("IPTV (${state.iptvRepos.size})")
                }
            }

            if (selectedTab == 1 && state.iptvRefreshing) {
                LinearProgressIndicator(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = MaterialTheme.padding.medium),
                )
                Spacer(modifier = Modifier.height(4.dp))
            }

            AnimatedContent(
                targetState = selectedTab,
                label = "repo_type_tab",
                modifier = Modifier.weight(1f),
            ) { tab ->
                if (tab == 0) {
                    if (state.isEmpty) {
                        EmptyScreen(
                            MR.strings.information_empty_repos,
                            modifier = Modifier.fillMaxSize(),
                        )
                    } else {
                        ExtensionReposContent(
                            repos = state.repos,
                            lazyListState = extListState,
                            paddingValues = topSmallPaddingValues +
                                PaddingValues(
                                    start = MaterialTheme.padding.medium,
                                    end = MaterialTheme.padding.medium,
                                    bottom = 88.dp,
                                ),
                            onOpenWebsite = onOpenWebsite,
                            onClickDelete = onClickDelete,
                            onToggleVisibility = onToggleVisibility,
                        )
                    }
                } else {
                    if (state.iptvRepos.isEmpty()) {
                        EmptyScreen(
                            message = "No IPTV repos yet. Tap + Add to add an M3U playlist, JSON IPTV repo, or Xtream Codes server.",
                            modifier = Modifier.fillMaxSize(),
                        )
                    } else {
                        IptvReposContent(
                            repos = state.iptvRepos,
                            lazyListState = iptvListState,
                            paddingValues = topSmallPaddingValues +
                                PaddingValues(
                                    start = MaterialTheme.padding.medium,
                                    end = MaterialTheme.padding.medium,
                                    bottom = 88.dp,
                                ),
                            onOpenWebsite = onOpenIptvWebsite,
                            onClickRefreshRepo = onClickRefreshIptvRepo,
                            onClickDelete = onClickDeleteIptv,
                            onToggleVisibility = onToggleIptvVisibility,
                        )
                    }
                }
            }
        }
    }
}
