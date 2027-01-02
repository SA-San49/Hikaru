package eu.kanade.presentation.more.settings.screen.browse

import androidx.compose.runtime.Immutable
import cafe.adriel.voyager.core.model.StateScreenModel
import cafe.adriel.voyager.core.model.screenModelScope
import dev.icerock.moko.resources.StringResource
import eu.kanade.tachiyomi.data.iptv.IptvRepo
import eu.kanade.tachiyomi.data.iptv.IptvRepository
import kotlinx.collections.immutable.ImmutableList
import kotlinx.collections.immutable.ImmutableSet
import kotlinx.collections.immutable.persistentListOf
import kotlinx.collections.immutable.toImmutableList
import kotlinx.collections.immutable.toImmutableSet
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.update
import mihon.domain.extensionrepo.interactor.CreateExtensionRepo
import mihon.domain.extensionrepo.interactor.DeleteExtensionRepo
import mihon.domain.extensionrepo.interactor.GetExtensionRepo
import mihon.domain.extensionrepo.interactor.ReplaceExtensionRepo
import mihon.domain.extensionrepo.interactor.ToggleExtensionRepoVisibility
import mihon.domain.extensionrepo.interactor.UpdateExtensionRepo
import mihon.domain.extensionrepo.model.ExtensionRepo
import tachiyomi.core.common.util.lang.launchIO
import tachiyomi.i18n.MR
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get

class ExtensionReposScreenModel(
    private val getExtensionRepo: GetExtensionRepo = Injekt.get(),
    private val createExtensionRepo: CreateExtensionRepo = Injekt.get(),
    private val deleteExtensionRepo: DeleteExtensionRepo = Injekt.get(),
    private val replaceExtensionRepo: ReplaceExtensionRepo = Injekt.get(),
    private val updateExtensionRepo: UpdateExtensionRepo = Injekt.get(),
    private val toggleRepoVisibility: ToggleExtensionRepoVisibility = Injekt.get(),
    private val iptvRepository: IptvRepository = Injekt.get(),
) : StateScreenModel<RepoScreenState>(RepoScreenState.Loading) {

    private val _events: Channel<RepoEvent> = Channel(Int.MAX_VALUE)
    val events = _events.receiveAsFlow()
    @Volatile
    private var pendingDialog: RepoDialog? = null

    init {
        screenModelScope.launchIO {
            iptvRepository.ensureLoaded()
            combine(
                getExtensionRepo.subscribeAll(),
                iptvRepository.repos,
                iptvRepository.isRefreshing,
            ) { repos, iptvRepos, iptvRefreshing ->
                Triple(repos, iptvRepos, iptvRefreshing)
            }.collectLatest { (repos, iptvRepos, iptvRefreshing) ->
                mutableState.update { current ->
                    val existingDialog = (current as? RepoScreenState.Success)?.dialog ?: pendingDialog
                    pendingDialog = null
                    RepoScreenState.Success(
                        repos = repos.toImmutableSet(),
                        iptvRepos = iptvRepos.toImmutableList(),
                        iptvRefreshing = iptvRefreshing,
                        dialog = existingDialog,
                    )
                }
            }
        }
    }

    fun createRepo(baseUrl: String) {
        screenModelScope.launchIO {
            when (val result = createExtensionRepo.await(baseUrl)) {
                CreateExtensionRepo.Result.InvalidUrl -> _events.send(RepoEvent.InvalidUrl)
                CreateExtensionRepo.Result.RepoAlreadyExists -> _events.send(RepoEvent.RepoAlreadyExists)
                is CreateExtensionRepo.Result.DuplicateFingerprint -> {
                    showDialog(RepoDialog.Conflict(result.oldRepo, result.newRepo))
                }
                else -> {}
            }
        }
    }

    fun createIptvM3uOrJsonRepo(url: String, name: String?, userAgent: String?) {
        screenModelScope.launchIO {
            when (iptvRepository.addM3uOrJsonRepo(url, name, userAgent)) {
                IptvRepository.AddResult.InvalidUrl -> _events.send(RepoEvent.Message("Invalid IPTV URL. Use http:// or https://"))
                IptvRepository.AddResult.AlreadyExists -> _events.send(RepoEvent.Message("IPTV repo already exists"))
                is IptvRepository.AddResult.Updated -> _events.send(RepoEvent.Message("IPTV repo updated"))
                is IptvRepository.AddResult.Success -> _events.send(RepoEvent.Message("IPTV repo added"))
                IptvRepository.AddResult.StorageError -> _events.send(RepoEvent.Message("Could not save IPTV data: saved state file could not be read"))
            }
        }
    }

    fun createIptvXtreamRepo(
        name: String,
        serverUrl: String,
        username: String,
        password: String,
        streamFormat: String,
        userAgent: String?,
        allowInsecureHttp: Boolean = false,
    ) {
        screenModelScope.launchIO {
            when (iptvRepository.addXtreamRepo(name, serverUrl, username, password, streamFormat, userAgent, allowInsecureHttp)) {
                IptvRepository.AddResult.InvalidUrl -> _events.send(RepoEvent.Message("Invalid server URL or credentials"))
                IptvRepository.AddResult.AlreadyExists -> _events.send(RepoEvent.Message("IPTV account already exists"))
                is IptvRepository.AddResult.Updated -> _events.send(RepoEvent.Message("Xtream IPTV repo updated"))
                is IptvRepository.AddResult.Success -> _events.send(RepoEvent.Message("Xtream IPTV repo added"))
                IptvRepository.AddResult.StorageError -> _events.send(RepoEvent.Message("Could not save IPTV data: saved state file could not be read"))
            }
        }
    }

    fun replaceRepo(newRepo: ExtensionRepo) {
        screenModelScope.launchIO {
            replaceExtensionRepo.await(newRepo)
        }
    }

    fun refreshRepos() {
        val status = state.value
        if (status is RepoScreenState.Success) {
            screenModelScope.launchIO {
                updateExtensionRepo.awaitAll()
            }
        }
    }

    fun refreshIptvRepos() {
        screenModelScope.launchIO {
            iptvRepository.refreshAll()
        }
    }

    fun refreshIptvRepo(repoId: String) {
        screenModelScope.launchIO {
            iptvRepository.refreshRepo(repoId)
        }
    }

    fun deleteRepo(baseUrl: String) {
        screenModelScope.launchIO {
            deleteExtensionRepo.await(baseUrl)
        }
    }

    fun deleteIptvRepo(repoId: String) {
        screenModelScope.launchIO {
            if (!iptvRepository.deleteRepo(repoId)) {
                _events.send(RepoEvent.Message("Could not save IPTV data: saved state file could not be read"))
            }
        }
    }

    fun onToggleRepoVisibility(baseUrl: String, isVisible: Boolean) {
        screenModelScope.launchIO {
            toggleRepoVisibility.await(baseUrl, isVisible)
        }
    }

    fun onToggleIptvRepoVisibility(repoId: String, isVisible: Boolean) {
        screenModelScope.launchIO {
            if (!iptvRepository.toggleRepoVisibility(repoId, isVisible)) {
                _events.send(RepoEvent.Message("Could not save IPTV data: saved state file could not be read"))
            }
        }
    }

    fun showDialog(dialog: RepoDialog) {
        mutableState.update {
            when (it) {
                RepoScreenState.Loading -> {
                    pendingDialog = dialog
                    it
                }
                is RepoScreenState.Success -> it.copy(dialog = dialog)
            }
        }
    }

    fun dismissDialog() {
        mutableState.update {
            when (it) {
                RepoScreenState.Loading -> it
                is RepoScreenState.Success -> it.copy(dialog = null)
            }
        }
    }
}

sealed class RepoEvent {
    sealed class LocalizedMessage(val stringRes: StringResource) : RepoEvent()
    data class Message(val text: String) : RepoEvent()
    data object InvalidUrl : LocalizedMessage(MR.strings.invalid_repo_name)
    data object RepoAlreadyExists : LocalizedMessage(MR.strings.error_repo_exists)
}

sealed class RepoDialog {
    data object Create : RepoDialog()
    data object CreateIptv : RepoDialog()
    data class Delete(val repo: String) : RepoDialog()
    data class DeleteIptv(val repo: IptvRepo) : RepoDialog()
    data class Conflict(val oldRepo: ExtensionRepo, val newRepo: ExtensionRepo) : RepoDialog()
    data class Confirm(val url: String) : RepoDialog()
}

sealed class RepoScreenState {
    @Immutable
    data object Loading : RepoScreenState()

    @Immutable
    data class Success(
        val repos: ImmutableSet<ExtensionRepo>,
        val iptvRepos: ImmutableList<IptvRepo> = persistentListOf(),
        val iptvRefreshing: Boolean = false,
        val oldRepos: ImmutableSet<String>? = null,
        val dialog: RepoDialog? = null,
    ) : RepoScreenState() {
        val isEmpty: Boolean
            get() = repos.isEmpty()
    }
}
