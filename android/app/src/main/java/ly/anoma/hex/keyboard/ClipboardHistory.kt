package ly.anoma.hex.keyboard

import android.content.ClipData
import android.content.ClipDescription
import android.content.Context
import android.net.Uri
import android.os.PersistableBundle
import android.util.AtomicFile
import java.io.File
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import org.json.JSONArray
import org.json.JSONObject

/** Images are identified by their private, content-addressed file name. Never persist a source URI. */
internal data class ClipboardItem(val text: String?, val copiedAt: Long, val pinned: Boolean = false, val image: String? = null) {
    init { require((text == null) != (image == null)) }

    fun sameContent(other: ClipboardItem) = text == other.text && image == other.image
}

/** Clipboard history's rules, without Android: what is kept, in which order and for how long. */
internal object ClipboardRules {
    /** Unpinned texts kept, newest first; pinned ones have their own limit. */
    const val RECENT = 20
    const val PINNED = 20
    /** An unpinned text goes an hour after it was copied, as Android 13's own clipboard and Gboard's history. */
    const val LIFETIME_MS = 60 * 60 * 1000L
    const val MAX_LENGTH = 10_000
    /** ClipDescription.EXTRA_IS_SENSITIVE from Android 13; password managers set the same key below it. */
    const val SENSITIVE = "android.content.extra.IS_SENSITIVE"
    /** On Hex's own copies (Home's Copy, the Quick Settings tile, Diagnostics), so a dictation never joins the history. */
    const val OWN = "ly.anoma.hex.extra.OWN_COPY"

    /** Whether a copy is kept: text only, never one marked sensitive or Hex's own, none copied while a password field
     * or a field that asks not to be learned from is open, and nothing blank or very long. */
    fun keeps(text: String?, isText: Boolean, sensitive: Boolean, own: Boolean, secureField: Boolean, noLearning: Boolean) =
        isText && !sensitive && !own && !secureField && !noLearning &&
            text != null && text.isNotBlank() && text.length <= MAX_LENGTH

    /** A clip's description marks it sensitive: the Android 13 constant and the literal key password managers set below
     * it are the same key. [extra] reads one boolean of the description's extras. */
    fun sensitive(extra: (String) -> Boolean) = extra(SENSITIVE)
    /** A clip is one of Hex's own copies ([hexClip]). */
    fun own(extra: (String) -> Boolean) = extra(OWN)

    fun add(items: List<ClipboardItem>, item: ClipboardItem): List<ClipboardItem> {
        val previous = items.find(item::sameContent)
        if (previous != null && previous.copiedAt >= item.copiedAt) return items
        return ordered(listOf(item.copy(pinned = previous?.pinned == true)) + items.filterNot(item::sameContent))
    }

    /** What is still kept at [now]: pinned first, then the newest. An unpinned text an hour old goes, and so does one
     * dated after [now] by a clock set back, rather than staying for longer than an hour. */
    fun current(items: List<ClipboardItem>, now: Long): List<ClipboardItem> =
        ordered(items.filter { it.pinned || now - it.copiedAt in 0 until LIFETIME_MS })

    /** When the next unpinned text kept at [now] expires, or null when none will (nothing kept, or every text pinned):
     * the keyboard sets its timer for that moment, and none at all when this is null. */
    fun nextExpiry(items: List<ClipboardItem>, now: Long): Long? =
        current(items, now).filter { !it.pinned }.minOfOrNull { it.copiedAt + LIFETIME_MS }

    private fun ordered(items: List<ClipboardItem>): List<ClipboardItem> {
        val (pinned, recent) = items.partition { it.pinned }
        return pinned.sortedByDescending { it.copiedAt }.take(PINNED) + recent.sortedByDescending { it.copiedAt }.take(RECENT)
    }

    fun pin(items: List<ClipboardItem>, item: ClipboardItem, on: Boolean) =
        ordered(items.map { if (it.sameContent(item)) it.copy(pinned = on) else it })
    fun delete(items: List<ClipboardItem>, item: ClipboardItem) = items.filterNot(item::sameContent)
    /** Clear: every unpinned text goes, pinned ones stay. */
    fun clear(items: List<ClipboardItem>) = items.filter { it.pinned }

    /** How a kept text reads in the panel: its own lines, each trimmed, without the blank ones. */
    fun preview(text: String) = text.lines().map(String::trim).filter(String::isNotEmpty).joinToString("\n")
}

/** Whether Hex listens for copies at all: only while the lab is on. Off, the listener is never added and the
 * clipboard is never read, as before the lab existed; turning it off removes the listener and deletes every text. */
internal class ClipboardKeeper(private val enabled: () -> Boolean, private val listen: (Boolean) -> Unit,
                               private val read: () -> Unit, private val forget: () -> Unit) {
    var listening = false
        private set
    /** The lab's setting, as Hex starts or as it changes. */
    fun sync() {
        val on = enabled()
        if (on == listening) return
        listening = on
        listen(on)
        if (!on) forget()
    }
    /** Android announced a copy, or the keyboard opened on one it may have missed. */
    fun copied() { if (listening && enabled()) read() }
    /** The keyboard is going away: the listener goes, what was kept stays. */
    fun stop() { if (listening) { listening = false; listen(false) } }
}

/** A copy Hex makes itself (a dictation, a diagnostics report), marked so Clipboard history never keeps it. */
internal fun hexClip(label: CharSequence, text: CharSequence): ClipData = ClipData.newPlainText(label, text).apply {
    description.extras = PersistableBundle().apply { putBoolean(ClipboardRules.OWN, true) }
}

/** Coalesces clipboard-history snapshots and full-wipe deletes onto one background thread so
 * `AtomicFile.finishWrite` (`fsync`) never blocks the IME main thread, and `deleteAll` always
 * orders after or supersedes any queued write. */
internal class ClipboardPersistence<T>(
    private val executor: Executor,
    private val write: (File, T) -> Unit,
    private val remove: (File) -> Unit = { AtomicFile(it).delete() },
) {
    private sealed interface Action<out T> {
        val file: File
        data class Write<T>(override val file: File, val snapshot: T) : Action<T>
        data class Delete(override val file: File) : Action<Nothing>
    }

    private val lock = Any()
    private var pending: Action<T>? = null
    private var running = false

    fun save(file: File, snapshot: T) = enqueue(Action.Write(file, snapshot))
    fun delete(file: File) = enqueue(Action.Delete(file))

    private fun enqueue(action: Action<T>) {
        val start: Boolean
        synchronized(lock) {
            pending = action
            start = !running
            if (start) running = true
        }
        if (start) executor.execute(::drain)
    }

    private fun drain() {
        try {
            while (true) {
                val next = synchronized(lock) {
                    val a = pending ?: run { running = false; return }
                    pending = null
                    a
                }
                runCatching {
                    when (next) {
                        is Action.Write -> write(next.file, next.snapshot)
                        is Action.Delete -> remove(next.file)
                    }
                }
            }
        } catch (t: Throwable) {
            synchronized(lock) { running = false }
            throw t
        }
    }
}

/** Metadata and text live in noBackupFilesDir. The private image directory is excluded by data_extraction_rules. */
internal object ClipboardHistory {
    private const val FILE = "clipboard-history.json"
    private data class Snapshot(val seen: Long, val items: List<ClipboardItem>)

    private var loaded: List<ClipboardItem>? = null
    /** The newest copy already looked at: reopening the keyboard never brings back a deleted text, and turning the lab
     * on keeps only what is copied after. */
    private var seen = 0L

    private var generation = 0L
    private val worker = Executors.newSingleThreadExecutor { Thread(it, "Hex clipboard history").apply { isDaemon = true } }
    private val persistence = ClipboardPersistence<Snapshot>(executor = worker, write = ::writeSnapshot)

    @Synchronized fun containsImage(name: String) = loaded.orEmpty().any { it.image == name }

    private fun prune(context: Context) {
        val dir = ClipboardImages.directory(context)
        worker.execute {
            val retained = synchronized(this) { loaded.orEmpty().mapNotNull { it.image }.toSet() }
            ClipboardImages.prune(dir, retained)
        }
    }

    /** Told after each change, so the keyboard sets its timer for the next expiry again. */
    @Volatile var changed: (() -> Unit)? = null

    private fun targetFile(context: Context) = File(context.applicationContext.noBackupFilesDir, FILE)
    private fun file(context: Context) = AtomicFile(targetFile(context))

    /** Expired texts leave the file now, not when someone next looks; returns when the next one expires, if any. */
    @Synchronized fun purge(context: Context, now: Long = System.currentTimeMillis()): Long? =
        ClipboardRules.nextExpiry(items(context, now), now)

    @Synchronized fun items(context: Context, now: Long = System.currentTimeMillis()): List<ClipboardItem> {
        val firstRead = loaded == null
        val all = loaded ?: read(context)
        val current = ClipboardRules.current(all, now)
        loaded = current
        if (current != all) write(context)
        if (firstRead || current != all) prune(context)
        return current
    }

    /** The lab turned on: only copies made from now on are kept. */
    @Synchronized fun begin(context: Context) {
        items(context)
        seen = maxOf(seen, System.currentTimeMillis())
        write(context)
        changed?.invoke()
    }

    /** The primary clip changed, or the keyboard opened on one it may have missed. The clip itself is asked for only
     * once its description allows keeping it. */
    @Synchronized fun copied(context: Context, description: ClipDescription?, clip: () -> ClipData?,
                             secureField: Boolean, noLearning: Boolean, imagesSince: Long) {
        description ?: return
        val at = description.timestamp.takeIf { it > 0 } ?: System.currentTimeMillis()
        val items = items(context)
        if (at <= seen) return
        seen = at
        val extras = description.extras
        val isText = description.hasMimeType("text/*")
        val sensitive = ClipboardRules.sensitive { extras?.getBoolean(it) == true }
        val own = ClipboardRules.own { extras?.getBoolean(it) == true }
        val image = imagesSince > 0 && at > imagesSince && description.hasMimeType("image/*")
        if (sensitive || own || secureField || noLearning || (!isText && !image)) {
            write(context)
            return
        }
        val first = clip()?.takeIf { it.itemCount > 0 }?.getItemAt(0)
        val uri = first?.uri
        if (image && uri != null) {
            importImage(context, uri, at)
            return
        }
        val text = first?.text?.toString()
        if (!ClipboardRules.keeps(text, isText, sensitive, own, secureField, noLearning)) { write(context); return }
        update(context, ClipboardRules.add(items, ClipboardItem(text, at)))
    }

    /** Clearing or disabling the lab invalidates outstanding imports, even if a provider is still reading. */
    @Synchronized fun importImage(context: Context, uri: Uri, at: Long) {
        val app = context.applicationContext
        val started = generation
        worker.execute {
            if (synchronized(this) { started != generation }) return@execute
            val name = runCatching { ClipboardImages.importImage(app, uri) }.getOrNull()
            synchronized(this) {
                if (started != generation) {
                    prune(app)
                } else if (name != null) {
                    val item = ClipboardItem(null, at, image = name)
                    update(app, ClipboardRules.add(items(app), item))
                    if (!containsImage(name)) prune(app)
                } else {
                    write(app)
                }
            }
        }
    }

    @Synchronized fun deleteImages(context: Context) {
        generation++
        update(context, items(context).filter { it.image == null })
        prune(context)
    }

    /** Labs › Keyboard › Offer what I just copied: the newest copy already tapped, dismissed or typed past, in memory
     * only (a copy is offered for 2 minutes, so a restarted process at most offers it once more). */
    private var offered = 0L
    /** The copy the strip may offer now ([JustCopied.fresh]). */
    @Synchronized fun fresh(context: Context, now: Long = System.currentTimeMillis()): ClipboardItem? =
        JustCopied.fresh(items(context, now), now, offered)
    /** The copy made at [copiedAt] was tapped, dismissed or typed past: it is never offered again. */
    @Synchronized fun offered(copiedAt: Long) { offered = maxOf(offered, copiedAt) }

    @Synchronized fun pin(context: Context, item: ClipboardItem, on: Boolean) =
        update(context, ClipboardRules.pin(items(context), item, on))
    @Synchronized fun delete(context: Context, item: ClipboardItem) =
        update(context, ClipboardRules.delete(items(context), item))
    @Synchronized fun clearUnpinned(context: Context) {
        generation++
        update(context, ClipboardRules.clear(items(context)))
    }
    /** The lab turned off: every text goes, from memory and from the phone. */
    @Synchronized fun deleteAll(context: Context) {
        loaded = emptyList(); seen = 0L; offered = 0L
        generation++
        persistence.delete(targetFile(context))
        prune(context)
        changed?.invoke()
    }

    private fun update(context: Context, items: List<ClipboardItem>) {
        val previous = loaded.orEmpty()
        val current = ClipboardRules.current(items, System.currentTimeMillis())
        loaded = current
        write(context)
        if (previous.any { it.image != null && !containsImage(it.image) }) prune(context)
        changed?.invoke()
    }

    private fun read(context: Context): List<ClipboardItem> = runCatching {
        val json = JSONObject(String(file(context).readFully()))
        seen = json.optLong("seen")
        val list = json.getJSONArray("items")
        (0 until list.length()).mapNotNull { i ->
            val row = list.optJSONObject(i) ?: return@mapNotNull null
            val at = row.optLong("at")
            val pinned = row.optBoolean("pinned")
            if (row.has("image")) {
                val name = row.optString("image")
                if (!ClipboardImages.validName(name) || !File(ClipboardImages.directory(context), name).isFile) return@mapNotNull null
                ClipboardItem(null, at, pinned, name)
            } else {
                row.optString("text").takeIf { it.isNotBlank() }?.let { ClipboardItem(it, at, pinned) }
            }
        }
    }.getOrDefault(emptyList())

    private fun write(context: Context) {
        persistence.save(targetFile(context), Snapshot(seen, loaded.orEmpty().toList()))
    }

    private fun writeSnapshot(target: File, snapshot: Snapshot) {
        val json = JSONObject().put("seen", snapshot.seen).put("items", JSONArray().apply {
            snapshot.items.forEach {
                put(JSONObject().put("text", it.text).put("image", it.image).put("at", it.copiedAt).put("pinned", it.pinned))
            }
        })
        val bytes = json.toString().toByteArray()
        val f = AtomicFile(target)
        runCatching {
            val out = f.startWrite()
            try {
                out.write(bytes)
                f.finishWrite(out)
            } catch (t: Throwable) {
                f.failWrite(out)
                throw t
            }
        }
    }
}
