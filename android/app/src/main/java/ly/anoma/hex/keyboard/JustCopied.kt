package ly.anoma.hex.keyboard

/** Labs › Keyboard › Offer what I just copied (#3188): the text copied in the last 2 minutes, as a chip in the strip's
 * empty line where Keyboard tools would show. It reads only what Clipboard history already kept, never the clipboard, so
 * every copy Clipboard history skips (sensitive, Hex's own, a password or no-learning field) is never offered. */
internal object JustCopied {
    /** How long after its copy a text is offered, as Gboard's suggestion row does. */
    const val FRESH_MS = 2 * 60 * 1000L

    /** The newest kept text when it was copied in the last [FRESH_MS] before [now], and after [offered], the newest copy
     * already tapped, dismissed or typed past: each copy is offered once. A clock set back offers nothing. */
    fun fresh(items: List<ClipboardItem>, now: Long, offered: Long): ClipboardItem? =
        items.maxByOrNull { it.copiedAt }?.takeIf { it.copiedAt > offered && now - it.copiedAt in 0 until FRESH_MS }

    /** Images have their own opt-in and may replace sentence starters. Text uses the idle tools row. */
    fun offer(enabled: Boolean, history: Boolean, tools: Boolean, busy: Boolean, secure: () -> Boolean,
              images: Boolean = false, accepts: (String) -> Boolean = { false },
              predictions: Boolean = false, fresh: () -> ClipboardItem?): ClipboardItem? {
        val text = enabled && tools && !predictions
        if ((!text && !images) || !history || busy || secure()) return null
        val item = fresh() ?: return null
        return if (item.image != null) item.takeIf { images && accepts(item.image) } else item.takeIf { text }
    }

    /** The chip's words: the text's first line that isn't blank, trimmed. */
    fun label(text: String) = ClipboardRules.preview(text).lineSequence().first()
}
