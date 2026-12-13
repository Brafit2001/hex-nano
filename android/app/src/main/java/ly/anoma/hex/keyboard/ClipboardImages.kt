package ly.anoma.hex.keyboard

import android.content.ClipDescription
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.util.LruCache
import android.view.inputmethod.InputConnection
import android.view.inputmethod.InputContentInfo
import androidx.core.content.FileProvider
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.Executors

class ClipboardProvider : FileProvider()

internal object ClipboardImages {
    private const val MAX_BYTES = 16 * 1024 * 1024
    private const val PREVIEW_SIZE = 320
    private val namePattern = Regex("[0-9a-f]{64}[.](png|jpg|webp)")
    private val previews by lazy { LruCache<String, Bitmap>(20) }
    private val decoder = Executors.newSingleThreadExecutor()

    fun directory(context: Context) = File(context.filesDir, "clipboard-images")

    fun validName(name: String) = namePattern.matches(name)

    private fun mime(name: String) = when (name.substringAfterLast('.')) {
        "jpg" -> "image/jpeg"
        "png" -> "image/png"
        "webp" -> "image/webp"
        else -> null
    }

    fun accepted(name: String, types: Array<out String>?): Boolean {
        val type = mime(name) ?: return false
        return types?.any { it == type || it == "image/*" || it == "*/*" } == true
    }

    /** The source grant can end at the next copy. Keep the original bytes privately, with bounded
     * size and decoded dimensions, and derive the type from the bytes rather than the provider. */
    fun importImage(context: Context, uri: Uri): String? {
        if (uri.scheme != "content" || uri.authority == context.packageName + ".clipboard") return null
        val dir = directory(context).apply { mkdirs() }
        val part = File.createTempFile("clip-", ".part", dir)
        try {
            val digest = MessageDigest.getInstance("SHA-256")
            context.contentResolver.openInputStream(uri)?.use { input ->
                part.outputStream().use { output ->
                    val buffer = ByteArray(32 * 1024)
                    var total = 0
                    while (true) {
                        val count = input.read(buffer)
                        if (count < 0) break
                        total += count
                        if (total > MAX_BYTES) return null
                        digest.update(buffer, 0, count)
                        output.write(buffer, 0, count)
                    }
                }
            } ?: return null
            val bounds = bounds(part)
            val extension = when (bounds.outMimeType) {
                "image/png" -> "png"
                "image/jpeg" -> "jpg"
                "image/webp" -> "webp"
                else -> return null
            }
            val name = digest.digest().joinToString("") { "%02x".format(it) } + "." + extension
            val file = File(dir, name)
            if (!file.exists()) {
                val bitmap = decode(part, bounds) ?: return null
                if (!part.renameTo(file)) return null
                previews.put(name, bitmap)
            }
            return name
        } finally {
            part.delete()
        }
    }

    private fun bounds(file: File) = BitmapFactory.Options().apply {
        inJustDecodeBounds = true
        BitmapFactory.decodeFile(file.path, this)
    }

    private fun decode(file: File, options: BitmapFactory.Options): Bitmap? {
        if (options.outWidth !in 1..32768 || options.outHeight !in 1..32768) return null
        options.inJustDecodeBounds = false
        options.inSampleSize = 1
        while (maxOf(options.outWidth, options.outHeight) / options.inSampleSize > PREVIEW_SIZE) {
            options.inSampleSize *= 2
        }
        return BitmapFactory.decodeFile(file.path, options)
    }

    /** Callbacks run on the main thread. The view checks it still shows the requested item. */
    fun preview(context: Context, name: String, show: (Bitmap) -> Unit) {
        previews.get(name)?.let { show(it); return }
        val file = File(directory(context), name)
        decoder.execute {
            val bitmap = previews.get(name) ?: runCatching { decode(file, bounds(file)) }.getOrNull() ?: return@execute
            context.mainExecutor.execute {
                if (ClipboardHistory.containsImage(name)) {
                    previews.put(name, bitmap)
                    show(bitmap)
                }
            }
        }
    }

    /** Runs on the same queue as imports, after the history snapshot has been written. */
    fun prune(dir: File, retained: Set<String>) {
        dir.listFiles()?.forEach { file ->
            if (file.name !in retained) {
                previews.remove(file.name)
                file.delete()
            }
        }
    }

    fun paste(context: Context, name: String, editor: InputConnection): Boolean {
        val type = mime(name) ?: return false
        val file = File(directory(context), name)
        if (!file.isFile) return false
        return runCatching {
            val uri = FileProvider.getUriForFile(context, context.packageName + ".clipboard", file)
            val description = ClipDescription(context.getString(ly.anoma.hex.R.string.keyboard_image), arrayOf(type))
            editor.commitContent(InputContentInfo(uri, description), InputConnection.INPUT_CONTENT_GRANT_READ_URI_PERMISSION, null)
        }.getOrDefault(false)
    }
}
