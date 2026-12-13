package ly.anoma.hex.keyboard

import android.content.Context
import android.content.Intent
import android.database.ContentObserver
import android.database.Cursor
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import ly.anoma.hex.typing.TypingPreferences
import java.util.concurrent.Executors

/** Some phones save a screenshot without putting it on the clipboard. Watch only the directory
 * selected in Android's folder picker. A keyboard opening also catches missed notifications. */
internal class ScreenshotFolder(context: Context, private val prefs: TypingPreferences, private val privateField: () -> Boolean) {
    private val app = context.applicationContext
    private val main = Handler(Looper.getMainLooper())
    private val worker = Executors.newSingleThreadExecutor()
    private var folder: Uri? = null
    private var revision = 0
    private var cursor: Cursor? = null // worker only; closing the cursor stops the provider's directory watch
    private val scan = Runnable { query() }
    private val observer = object : ContentObserver(main) {
        override fun onChange(selfChange: Boolean) {
            main.removeCallbacks(scan)
            if (folder != null) main.postDelayed(scan, 350)
        }
    }

    fun sync() {
        val selected = if (prefs.clipboardHistory && prefs.clipboardImagesSince > 0) prefs.screenshotFolder else null
        val next = selected?.let(Uri::parse)
        if (next != folder) {
            revision++
            folder = next
            worker.execute { cursor?.close(); cursor = null }
        }
        main.removeCallbacks(scan)
        if (next != null) main.post(scan)
    }

    fun stop() {
        revision++
        if (folder != null) worker.execute { cursor?.close() }
        folder = null
        main.removeCallbacks(scan)
        worker.shutdown()
    }

    private fun query() {
        val tree = folder ?: return
        val request = ++revision
        val blocked = privateField()
        val since = maxOf(prefs.screenshotSince, System.currentTimeMillis() - JustCopied.FRESH_MS)
        worker.execute {
            val recent = runCatching { recentImages(tree, since) }.getOrNull() ?: return@execute
            main.post {
                if (request != revision || tree != folder) return@post
                val skip = blocked || privateField()
                for ((at, uri) in recent) {
                    if (!skip) ClipboardHistory.importImage(app, uri, at)
                }
                recent.lastOrNull()?.let { prefs.screenshotSince = it.first }
            }
        }
    }

    private fun recentImages(tree: Uri, since: Long): List<Pair<Long, Uri>> {
        val children = DocumentsContract.buildChildDocumentsUriUsingTree(tree, DocumentsContract.getTreeDocumentId(tree))
        val columns = arrayOf(Document.COLUMN_DOCUMENT_ID, Document.COLUMN_LAST_MODIFIED, Document.COLUMN_MIME_TYPE, Document.COLUMN_SIZE)
        val rows = app.contentResolver.query(children, columns, null, null, null) ?: return emptyList()
        cursor?.close()
        cursor = rows
        rows.registerContentObserver(observer)
        val now = System.currentTimeMillis()
        val found = mutableListOf<Pair<Long, Uri>>()
        while (rows.moveToNext()) {
            val at = rows.getLong(1)
            if (at <= since || at > now || rows.getLong(3) <= 0 || !rows.getString(2).startsWith("image/")) continue
            found.add(at to DocumentsContract.buildDocumentUriUsingTree(tree, rows.getString(0)))
        }
        return found.sortedBy { it.first }.takeLast(ClipboardRules.RECENT)
    }

    companion object {
        fun select(context: Context, prefs: TypingPreferences, tree: Uri?): Boolean {
            val previous = prefs.screenshotFolder?.let(Uri::parse)
            val read = Intent.FLAG_GRANT_READ_URI_PERMISSION
            if (tree != null) {
                if (!prefs.clipboardHistory || prefs.clipboardImagesSince == 0L) return false
                if (runCatching { context.contentResolver.takePersistableUriPermission(tree, read) }.isFailure) return false
            }
            prefs.screenshotFolder = tree?.toString()
            if (previous != null && previous != tree) {
                runCatching { context.contentResolver.releasePersistableUriPermission(previous, read) }
            }
            return true
        }
    }
}
