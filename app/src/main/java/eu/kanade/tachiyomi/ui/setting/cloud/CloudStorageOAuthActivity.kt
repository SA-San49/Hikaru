package eu.kanade.tachiyomi.ui.setting.cloud

import android.net.Uri
import android.widget.Toast
import androidx.lifecycle.lifecycleScope
import eu.kanade.tachiyomi.data.cloud.CloudOAuthManager
import eu.kanade.tachiyomi.ui.setting.track.BaseOAuthLoginActivity
import eu.kanade.tachiyomi.util.system.toast
import kotlinx.coroutines.launch

class CloudStorageOAuthActivity : BaseOAuthLoginActivity() {

    override fun handleResult(data: Uri?) {
        lifecycleScope.launch {
            val result = CloudOAuthManager.handleDeepLink(this@CloudStorageOAuthActivity, data)
            result.onSuccess { session ->
                if (session != null) {
                    toast(
                        "Connected to ${session.provider.displayName}",
                        Toast.LENGTH_LONG,
                    )
                }
            }.onFailure { err ->
                toast(
                    err.message ?: "Cloud sign-in failed",
                    Toast.LENGTH_LONG,
                )
            }
            returnToSettings()
        }
    }
}
