package ir.abrova.push.sdk

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.SystemClock

/**
 * Keeps the newest notification of a `notificationTag` on screen.
 *
 * - Messages can arrive out of order (a waiting one delivered late, an image that loads slowly): an older one never
 *   replaces a newer one that is already shown. The newest send time per tag is kept on disk, because a push can start a
 *   new process.
 * - Android drops updates of a visible notification above about five a second, so in a burst the last one could be lost.
 *   Updates of a tag keep [MIN_UPDATE_INTERVAL_MS] apart; of those that wait, the newest is shown.
 */
internal object TaggedNotifications {
    const val NOTIFICATION_ID = 7_302
    const val MIN_UPDATE_INTERVAL_MS = 400L
    private const val PREFS_NAME = "abrova_push_notification_tags"
    private const val MAX_TAGS = 100

    /** [order] = arrival, [sentAt] = server time in ms (null when unknown). */
    class Entry(val tag: String, val sentAt: Long?, val order: Long)

    private class State {
        var shownOrder = 0L
        var lastUpdate = 0L
        var waiting: Pair<Entry, () -> Unit>? = null
    }

    private val states = HashMap<String, State>()
    private var nextOrder = 1L
    private val handler by lazy { Handler(Looper.getMainLooper()) }

    /** The notification tag on the phone, also its group; apart from the conversation tags. */
    fun shownTag(tag: String) = "abrova_tag:$tag"

    /** Registers an arriving message, or null when a newer one of its tag was already shown. */
    @Synchronized
    fun arrived(context: Context, tag: String, sentAt: Long?): Entry? =
        if (sentAt != null && sentAt < newestShown(context, tag)) null else Entry(tag, sentAt, nextOrder++)

    /** Runs [show] for a message that is ready (its image loaded), unless a newer one of its tag got there first. */
    @Synchronized
    fun show(context: Context, entry: Entry, show: () -> Unit) {
        val state = states.getOrPut(entry.tag) { State() }
        if (isOutdated(context, entry, state)) return
        val wait = state.lastUpdate + MIN_UPDATE_INTERVAL_MS - SystemClock.uptimeMillis()
        if (state.lastUpdate == 0L || wait <= 0) {
            display(context, entry, state, show)
            return
        }
        val waiting = state.waiting
        if (waiting != null && isNewer(waiting.first, entry)) return
        state.waiting = entry to show
        if (waiting == null) handler.postDelayed({ flush(context, entry.tag) }, wait)
    }

    @Synchronized
    private fun flush(context: Context, tag: String) {
        val state = states[tag] ?: return
        val (entry, show) = state.waiting ?: return
        state.waiting = null
        if (!isOutdated(context, entry, state)) display(context, entry, state, show)
    }

    /** For tests: forget what this process has shown (what is on disk stays). */
    @Synchronized
    internal fun forgetProcess() = states.clear()

    private fun display(context: Context, entry: Entry, state: State, show: () -> Unit) {
        state.shownOrder = entry.order
        state.lastUpdate = SystemClock.uptimeMillis()
        state.waiting?.let { if (isNewer(entry, it.first)) state.waiting = null }
        entry.sentAt?.let { remember(context, entry.tag, it) }
        show()
    }

    private fun isNewer(a: Entry, b: Entry): Boolean =
        if (a.sentAt != null && b.sentAt != null && a.sentAt != b.sentAt) a.sentAt > b.sentAt else a.order > b.order

    private fun isOutdated(context: Context, entry: Entry, state: State): Boolean {
        val newest = newestShown(context, entry.tag)
        if (entry.sentAt != null && newest > 0 && entry.sentAt != newest) return entry.sentAt < newest
        return entry.order < state.shownOrder
    }

    private fun prefs(context: Context) = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    private fun newestShown(context: Context, tag: String): Long = prefs(context).getLong(tag, 0L)

    private fun remember(context: Context, tag: String, sentAt: Long) {
        val known = prefs(context).all
        val edit = prefs(context).edit().putLong(tag, sentAt)
        val others = known.filterKeys { it != tag }
        if (others.size >= MAX_TAGS) {
            others.entries.sortedBy { (it.value as? Long) ?: 0L }.take(others.size - MAX_TAGS + 1).forEach {
                edit.remove(it.key)
                states.remove(it.key)
            }
        }
        edit.apply()
    }
}
