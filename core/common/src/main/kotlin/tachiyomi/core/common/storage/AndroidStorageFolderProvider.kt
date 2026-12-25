package tachiyomi.core.common.storage

import android.content.Context
import android.os.Environment
import androidx.core.net.toUri
import java.io.File

class AndroidStorageFolderProvider(
    @Suppress("UNUSED_PARAMETER") private val context: Context,
) : FolderProvider {

    override fun directory(): File {
        return File(Environment.getExternalStorageDirectory(), DEDICATED_FOLDER_NAME)
    }

    override fun path(): String {
        return directory().toUri().toString()
    }

    companion object {
        const val DEDICATED_FOLDER_NAME = "Hikaru"
    }
}
