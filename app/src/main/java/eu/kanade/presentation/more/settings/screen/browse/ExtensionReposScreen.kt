package eu.kanade.presentation.more.settings.screen.browse

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import cafe.adriel.voyager.core.model.rememberScreenModel
import cafe.adriel.voyager.navigator.LocalNavigator
import cafe.adriel.voyager.navigator.currentOrThrow
import eu.kanade.presentation.more.settings.screen.browse.components.ExtensionRepoConfirmDialog
import eu.kanade.presentation.more.settings.screen.browse.components.ExtensionRepoConflictDialog
import eu.kanade.presentation.more.settings.screen.browse.components.ExtensionRepoCreateDialog
import eu.kanade.presentation.more.settings.screen.browse.components.ExtensionRepoDeleteDialog
import eu.kanade.presentation.more.settings.screen.browse.components.ExtensionReposScreen
import eu.kanade.presentation.more.settings.screen.browse.components.IptvRepoCreateDialog
import eu.kanade.presentation.more.settings.screen.browse.components.IptvRepoDeleteDialog
import eu.kanade.presentation.util.Screen
import eu.kanade.tachiyomi.util.system.openInBrowser
import eu.kanade.tachiyomi.util.system.toast
import kotlinx.collections.immutable.toImmutableSet
import kotlinx.coroutines.flow.collectLatest
import tachiyomi.presentation.core.screens.LoadingScreen

class ExtensionReposScreen(
    private val url: String? = null,
    private val initialTab: Int = TAB_EXTENSIONS,
) : Screen() {

    @Composable
    override fun Content() {
        val context = LocalContext.current
        val navigator = LocalNavigator.currentOrThrow
        val screenModel = rememberScreenModel { ExtensionReposScreenModel() }
        val state by screenModel.state.collectAsState()
        var selectedTab by rememberSaveable { mutableIntStateOf(initialTab.coerceIn(0, 1)) }

        LaunchedEffect(url) {
            url?.let {
                selectedTab = TAB_EXTENSIONS
                screenModel.showDialog(RepoDialog.Confirm(it))
            }
        }

        if (state is RepoScreenState.Loading) {
            LoadingScreen()
            return
        }

        val successState = state as RepoScreenState.Success
        ExtensionReposScreen(
            state = successState,
            selectedTab = selectedTab,
            onSelectTab = { selectedTab = it },
            onClickCreate = { screenModel.showDialog(RepoDialog.Create) },
            onClickCreateIptv = { screenModel.showDialog(RepoDialog.CreateIptv) },
            onOpenWebsite = { context.openInBrowser(it.website) },
            onOpenIptvWebsite = { context.openInBrowser(it) },
            onClickDelete = { screenModel.showDialog(RepoDialog.Delete(it)) },
            onClickDeleteIptv = { screenModel.showDialog(RepoDialog.DeleteIptv(it)) },
            onToggleVisibility = screenModel::onToggleRepoVisibility,
            onToggleIptvVisibility = screenModel::onToggleIptvRepoVisibility,
            onClickRefresh = { screenModel.refreshRepos() },
            onClickRefreshIptv = { screenModel.refreshIptvRepos() },
            onClickRefreshIptvRepo = { screenModel.refreshIptvRepo(it) },
            navigateUp = navigator::pop,
        )

        when (val dialog = successState.dialog) {
            null -> {}
            is RepoDialog.Create -> {
                ExtensionRepoCreateDialog(
                    onDismissRequest = screenModel::dismissDialog,
                    onCreate = { screenModel.createRepo(it) },
                    repoUrls = successState.repos.map { it.baseUrl }.toImmutableSet(),
                )
            }
            is RepoDialog.CreateIptv -> {
                IptvRepoCreateDialog(
                    onDismissRequest = screenModel::dismissDialog,
                    onCreateM3uOrJson = screenModel::createIptvM3uOrJsonRepo,
                    onCreateXtream = screenModel::createIptvXtreamRepo,
                )
            }
            is RepoDialog.Delete -> {
                ExtensionRepoDeleteDialog(
                    onDismissRequest = screenModel::dismissDialog,
                    onDelete = { screenModel.deleteRepo(dialog.repo) },
                    repo = dialog.repo,
                )
            }
            is RepoDialog.DeleteIptv -> {
                IptvRepoDeleteDialog(
                    onDismissRequest = screenModel::dismissDialog,
                    onDelete = { screenModel.deleteIptvRepo(dialog.repo.id) },
                    repoName = dialog.repo.name,
                )
            }
            is RepoDialog.Conflict -> {
                ExtensionRepoConflictDialog(
                    onDismissRequest = screenModel::dismissDialog,
                    onMigrate = { screenModel.replaceRepo(dialog.newRepo) },
                    oldRepo = dialog.oldRepo,
                    newRepo = dialog.newRepo,
                )
            }
            is RepoDialog.Confirm -> {
                ExtensionRepoConfirmDialog(
                    onDismissRequest = screenModel::dismissDialog,
                    onCreate = { screenModel.createRepo(dialog.url) },
                    repo = dialog.url,
                )
            }
        }

        LaunchedEffect(Unit) {
            screenModel.events.collectLatest { event ->
                when (event) {
                    is RepoEvent.LocalizedMessage -> context.toast(event.stringRes)
                    is RepoEvent.Message -> context.toast(event.text)
                }
            }
        }
    }

    companion object {
        const val TAB_EXTENSIONS = 0
        const val TAB_IPTV = 1
    }
}
