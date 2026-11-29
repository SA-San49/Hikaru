package eu.kanade.tachiyomi.util.system

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.widget.Toast
import dev.icerock.moko.resources.StringResource
import tachiyomi.core.common.i18n.stringResource

private val mainToastHandler by lazy { Handler(Looper.getMainLooper()) }

/**
 * Display a toast in this context.
 *
 * @param resource the text resource.
 * @param duration the duration of the toast. Defaults to short.
 */
fun Context.toast(
    resource: StringResource,
    duration: Int = Toast.LENGTH_SHORT,
    block: (Toast) -> Unit = {},
): Toast? {
    return toast(stringResource(resource), duration, block)
}

/**
 * Display a toast in this context. Safe to call from any thread.
 *
 * @param text the text to display.
 * @param duration the duration of the toast. Defaults to short.
 */
fun Context.toast(
    text: String?,
    duration: Int = Toast.LENGTH_SHORT,
    block: (Toast) -> Unit = {},
): Toast? {
    val appCtx = applicationContext
    val message = text.orEmpty()
    if (Looper.myLooper() == Looper.getMainLooper()) {
        return Toast.makeText(appCtx, message, duration).also {
            block(it)
            it.show()
        }
    }
    mainToastHandler.post {
        Toast.makeText(appCtx, message, duration).also {
            block(it)
            it.show()
        }
    }
    return null
}
