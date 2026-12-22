package eu.kanade.presentation.util

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import kotlinx.coroutines.delay

@Composable
fun rememberRequestPackageInstallsPermissionState(
    initialValue: Boolean = false,
    refreshKey: Int = 0,
): Boolean {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val windowInfo = LocalWindowInfo.current

    var installGranted by remember { mutableStateOf(initialValue) }
    var refreshTrigger by remember { mutableIntStateOf(0) }

    DisposableEffect(lifecycleOwner.lifecycle, context) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_START || event == Lifecycle.Event.ON_RESUME) {
                installGranted = context.packageManager.canRequestPackageInstalls()
                refreshTrigger++
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
        }
    }

    LaunchedEffect(windowInfo.isWindowFocused, context) {
        if (windowInfo.isWindowFocused) {
            installGranted = context.packageManager.canRequestPackageInstalls()
            refreshTrigger++
        }
    }

    LaunchedEffect(refreshKey, context) {
        if (refreshKey > 0) {
            installGranted = context.packageManager.canRequestPackageInstalls()
            refreshTrigger++
        }
    }

    LaunchedEffect(refreshTrigger, context) {
        installGranted = context.packageManager.canRequestPackageInstalls()
        if (!installGranted) {
            for (delayMs in INSTALL_PERMISSION_RECHECK_DELAYS_MS) {
                delay(delayMs)
                installGranted = context.packageManager.canRequestPackageInstalls()
                if (installGranted) break
            }
        }
    }

    return installGranted
}

private const val RECHECK_SHORT_DELAY_MS = 150L
private const val RECHECK_MEDIUM_DELAY_MS = 400L
private const val RECHECK_LONG_DELAY_MS = 1000L
private val INSTALL_PERMISSION_RECHECK_DELAYS_MS = longArrayOf(
    RECHECK_SHORT_DELAY_MS,
    RECHECK_MEDIUM_DELAY_MS,
    RECHECK_LONG_DELAY_MS,
)
