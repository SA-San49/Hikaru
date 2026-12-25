package eu.kanade.presentation.more.onboarding

import android.Manifest
import android.annotation.SuppressLint
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import androidx.activity.compose.ManagedActivityResultLauncher
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.ActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material3.Icon
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.unit.dp
import androidx.core.content.getSystemService
import androidx.core.net.toUri
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import eu.kanade.presentation.util.rememberRequestPackageInstallsPermissionState
import eu.kanade.tachiyomi.util.system.createAppDetailsSettingsIntent
import eu.kanade.tachiyomi.util.system.createRequestPackageInstallsIntent
import eu.kanade.tachiyomi.util.system.launchRequestPackageInstallsPermission
import eu.kanade.tachiyomi.util.system.toast
import kotlinx.coroutines.delay
import mihon.feature.airingschedule.notification.ScheduleNotifications
import tachiyomi.i18n.MR
import tachiyomi.presentation.core.i18n.stringResource
import tachiyomi.presentation.core.util.secondaryItemAlpha

internal class PermissionStep : OnboardingStep {

    private var notificationGranted by mutableStateOf(false)
    private var batteryGranted by mutableStateOf(false)
    private var exactAlarmGranted by mutableStateOf(false)

    override val isComplete: Boolean = true

    @Composable
    override fun Content() {
        val context = LocalContext.current
        val lifecycleOwner = LocalLifecycleOwner.current
        val windowInfo = LocalWindowInfo.current

        var refreshTick by remember { mutableIntStateOf(0) }
        val initialInstallGranted = remember(context) {
            context.packageManager.canRequestPackageInstalls()
        }
        val installGranted = rememberRequestPackageInstallsPermissionState(
            initialValue = initialInstallGranted,
            refreshKey = refreshTick,
        )

        fun refreshPermissions() {
            notificationGranted = isNotificationPermissionGranted(context)
            batteryGranted = isIgnoringBatteryOptimizations(context)
            exactAlarmGranted = ScheduleNotifications.canScheduleExactAlarms(context)
        }

        val settingsLauncher = rememberLauncherForActivityResult(
            contract = ActivityResultContracts.StartActivityForResult(),
            onResult = {
                refreshPermissions()
                refreshTick++
            },
        )

        DisposableEffect(lifecycleOwner.lifecycle, context) {
            val observer = LifecycleEventObserver { _, event ->
                if (event == Lifecycle.Event.ON_START || event == Lifecycle.Event.ON_RESUME) {
                    refreshPermissions()
                    refreshTick++
                }
            }
            lifecycleOwner.lifecycle.addObserver(observer)
            onDispose {
                lifecycleOwner.lifecycle.removeObserver(observer)
            }
        }

        LaunchedEffect(windowInfo.isWindowFocused, context) {
            if (windowInfo.isWindowFocused) {
                refreshPermissions()
                refreshTick++
            }
        }

        LaunchedEffect(refreshTick, context) {
            refreshPermissions()
            if (!areAllPermissionsGranted(context)) {
                for (delayMs in PERMISSION_RECHECK_DELAYS_MS) {
                    delay(delayMs)
                    refreshPermissions()
                    if (areAllPermissionsGranted(context)) break
                }
            }
        }

        Column {
            PermissionItem(
                title = stringResource(MR.strings.onboarding_permission_install_apps),
                subtitle = stringResource(MR.strings.onboarding_permission_install_apps_description),
                granted = installGranted,
                onButtonClick = {
                    try {
                        settingsLauncher.launch(context.createRequestPackageInstallsIntent())
                    } catch (_: ActivityNotFoundException) {
                        context.launchRequestPackageInstallsPermission()
                    }
                },
            )

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                val permissionRequester = rememberLauncherForActivityResult(
                    contract = ActivityResultContracts.RequestPermission(),
                    onResult = { granted ->
                        notificationGranted = granted || isNotificationPermissionGranted(context)
                        refreshTick++
                    },
                )
                PermissionItem(
                    title = stringResource(MR.strings.onboarding_permission_notifications),
                    subtitle = stringResource(MR.strings.onboarding_permission_notifications_description),
                    granted = notificationGranted,
                    onButtonClick = { permissionRequester.launch(Manifest.permission.POST_NOTIFICATIONS) },
                )
            }

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                PermissionItem(
                    title = "Alarms & reminders",
                    subtitle = "Allows exact schedule episode notifications and reliable background auto-refresh even when closed for weeks",
                    granted = exactAlarmGranted,
                    onButtonClick = {
                        val intent = Intent(Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM).apply {
                            data = "package:${context.packageName}".toUri()
                        }
                        try {
                            settingsLauncher.launch(intent)
                        } catch (_: ActivityNotFoundException) {
                            ScheduleNotifications.requestExactAlarmPermission(context)
                        }
                    },
                )
            }

            PermissionItem(
                title = stringResource(MR.strings.onboarding_permission_ignore_battery_opts),
                subtitle = stringResource(MR.strings.onboarding_permission_ignore_battery_opts_description),
                granted = batteryGranted,
                onButtonClick = { launchBatteryOptimizationSettings(context, settingsLauncher) },
            )
        }
    }

    private fun isNotificationPermissionGranted(context: Context): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) ==
                PackageManager.PERMISSION_GRANTED
        } else {
            true
        }
    }

    private fun isIgnoringBatteryOptimizations(context: Context): Boolean {
        return context.getSystemService<PowerManager>()
            ?.isIgnoringBatteryOptimizations(context.packageName) == true
    }

    private fun areAllPermissionsGranted(context: Context): Boolean {
        return context.packageManager.canRequestPackageInstalls() &&
            isNotificationPermissionGranted(context) &&
            isIgnoringBatteryOptimizations(context) &&
            ScheduleNotifications.canScheduleExactAlarms(context)
    }

    private fun launchBatteryOptimizationSettings(
        context: Context,
        launcher: ManagedActivityResultLauncher<Intent, ActivityResult>,
    ) {
        @SuppressLint("BatteryLife")
        val primaryIntent = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
            data = "package:${context.packageName}".toUri()
        }
        val candidates = listOf(
            primaryIntent,
            Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS),
            context.createAppDetailsSettingsIntent(),
        )
        for (intent in candidates) {
            try {
                launcher.launch(intent)
                return
            } catch (_: ActivityNotFoundException) {
                // Fall back to the next battery/app settings intent
            }
        }
        context.toast(MR.strings.battery_optimization_setting_activity_not_found)
    }

    @Composable
    private fun SectionHeader(
        text: String,
        modifier: Modifier = Modifier,
    ) {
        Text(
            text = text,
            style = MaterialTheme.typography.titleLarge,
            modifier = modifier
                .padding(horizontal = 16.dp)
                .secondaryItemAlpha(),
        )
    }

    @Composable
    private fun PermissionItem(
        title: String,
        subtitle: String,
        granted: Boolean,
        modifier: Modifier = Modifier,
        onButtonClick: () -> Unit,
    ) {
        ListItem(
            modifier = modifier,
            headlineContent = { Text(text = title) },
            supportingContent = { Text(text = subtitle) },
            trailingContent = {
                OutlinedButton(
                    enabled = !granted,
                    onClick = onButtonClick,
                ) {
                    if (granted) {
                        Icon(
                            imageVector = Icons.Default.Check,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.primary,
                        )
                    } else {
                        Text(stringResource(MR.strings.onboarding_permission_action_grant))
                    }
                }
            },
            colors = ListItemDefaults.colors(containerColor = Color.Transparent),
        )
    }
}

private const val PERMISSION_RECHECK_SHORT_DELAY_MS = 150L
private const val PERMISSION_RECHECK_MEDIUM_DELAY_MS = 400L
private const val PERMISSION_RECHECK_LONG_DELAY_MS = 900L
private val PERMISSION_RECHECK_DELAYS_MS = longArrayOf(
    PERMISSION_RECHECK_SHORT_DELAY_MS,
    PERMISSION_RECHECK_MEDIUM_DELAY_MS,
    PERMISSION_RECHECK_LONG_DELAY_MS,
)
