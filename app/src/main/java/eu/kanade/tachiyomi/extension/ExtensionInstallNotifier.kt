package eu.kanade.tachiyomi.extension

import android.content.Context
import android.graphics.BitmapFactory
import eu.kanade.tachiyomi.R
import eu.kanade.tachiyomi.data.notification.HikaruNotificationStyler
import eu.kanade.tachiyomi.data.notification.Notifications
import eu.kanade.tachiyomi.util.system.notificationBuilder
import eu.kanade.tachiyomi.util.system.notificationManager
import eu.kanade.tachiyomi.util.system.notify
import tachiyomi.core.common.i18n.stringResource
import tachiyomi.i18n.MR

class ExtensionInstallNotifier(private val context: Context) {

    private val roundedLauncherIcon by lazy {
        BitmapFactory.decodeResource(context.resources, R.mipmap.ic_launcher)
            ?.let { HikaruNotificationStyler.toCrispRoundedPoster(it) }
    }

    val progressNotificationBuilder = context.notificationBuilder(Notifications.CHANNEL_EXTENSIONS_UPDATE) {
        setSmallIcon(R.drawable.ic_extension_24dp)
        roundedLauncherIcon?.let { setLargeIcon(it) }
        setSubText("Extensions")
        setColorized(true)
        setOngoing(true)
        setOnlyAlertOnce(true)
    }

    fun showProgressNotification(pkgName: String, progress: Int, max: Int) {
        val notificationId = Notifications.ID_EXTENSION_PROGRESS + pkgName.hashCode()
        context.notify(
            notificationId,
            Notifications.CHANNEL_EXTENSIONS_UPDATE,
        ) {
            setContentTitle(context.stringResource(MR.strings.ext_installing))
            roundedLauncherIcon?.let { setLargeIcon(it) }
            setSubText("Extensions")
            setColorized(true)
            setProgress(max, progress, false)
            setSmallIcon(R.drawable.ic_extension_24dp)
            setOngoing(true)
            setOnlyAlertOnce(true)
        }
    }

    fun cancelProgressNotification(pkgName: String) {
        val notificationId = Notifications.ID_EXTENSION_PROGRESS + pkgName.hashCode()
        context.notificationManager.cancel(notificationId)
    }
}
