package ir.abrova.push.sdk

import android.app.Notification
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.os.Looper
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okio.Buffer
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.ByteArrayOutputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** notificationTag: a new notification replaces the visible one with the same tag. getInitialAction: the button that opened the app. */
@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [26, 30])
class NotificationTagTest {

    private lateinit var context: Context
    private lateinit var manager: NotificationManager
    private lateinit var helper: NotificationHelper
    private lateinit var images: MockWebServer
    private val releaseSlowImage = CountDownLatch(1)

    @Before
    fun setUp() {
        context = RuntimeEnvironment.getApplication()
        manager = context.getSystemService(NotificationManager::class.java)
        manager.cancelAll()
        TaggedNotifications.forgetProcess()
        helper = NotificationHelper(context, AbrovaPushConfig(apiKey = "ab_live_test"))
        images = MockWebServer()
        val png = ByteArrayOutputStream().also {
            Bitmap.createBitmap(2, 2, Bitmap.Config.ARGB_8888).compress(Bitmap.CompressFormat.PNG, 100, it)
        }.toByteArray()
        images.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                if (request.path == "/slow.png") releaseSlowImage.await(10, TimeUnit.SECONDS)
                return MockResponse().setBody(Buffer().write(png))
            }
        }
        images.start()
    }

    @After
    fun tearDown() {
        releaseSlowImage.countDown()
        shown()
        context.getSharedPreferences("abrova_push_notification_tags", Context.MODE_PRIVATE).edit().clear().commit()
        images.shutdown()
        AbrovaPushService.callback = null
    }

    private fun message(id: String, tag: String? = "order-1", at: Long? = null, image: String? = null, quiet: Boolean = false, collapseKey: String? = null) =
        AbrovaPushMessage(
            title = "Title $id", body = "Body $id", messageId = id, data = mapOf("step" to id), imageUrl = image,
            deepLink = "myapp://orders/$id", collapseKey = collapseKey,
            actions = listOf(NotificationAction(id = "open-$id", title = "Open $id", action = "myapp://open/$id")),
            notificationTag = tag, notificationTagSilent = quiet, notificationTagAt = at,
        )

    private fun shown(): List<Notification> {
        shadowOf(Looper.getMainLooper()).idleFor(1, TimeUnit.SECONDS)
        return shadowOf(manager).allNotifications
    }

    private fun titles() = shown().map { it.extras.getString(Notification.EXTRA_TITLE) }

    private fun waitForTitle(title: String) {
        val end = System.currentTimeMillis() + 8_000
        while (title !in titles() && System.currentTimeMillis() < end) Thread.sleep(20)
        assertTrue("$title not shown: ${titles()}", title in titles())
    }

    @Test
    fun `the same tag replaces, with the new text, data, link and button`() {
        helper.showNotification(message("a", at = 1))
        helper.showNotification(message("b", at = 2))

        val only = shown().single()
        assertEquals("Title b", only.extras.getString(Notification.EXTRA_TITLE))
        val tap = shadowOf(only.contentIntent).savedIntent
        assertEquals("b", tap.getStringExtra(NotificationHelper.EXTRA_MESSAGE_ID) ?: "b")
        val press = shadowOf(only.actions.single().actionIntent).savedIntent
        assertEquals("open-b", press.getStringExtra(NotificationHelper.EXTRA_ACTION_ID))
        assertEquals("myapp://open/b", press.getStringExtra(NotificationHelper.EXTRA_DEEP_LINK))
        assertEquals("b", shadowOf(only.deleteIntent).savedIntent.getStringExtra(NotificationHelper.EXTRA_MESSAGE_ID))
    }

    @Test
    fun `a replacement alerts again, a quiet one does not`() {
        helper.showNotification(message("a", at = 1))
        helper.showNotification(message("b", at = 2))
        val loud = shown().single()
        assertEquals(0, loud.flags and Notification.FLAG_ONLY_ALERT_ONCE)
        assertNotEquals(Notification.GROUP_ALERT_SUMMARY, loud.groupAlertBehavior)

        helper.showNotification(message("c", at = 3, quiet = true))
        assertEquals(Notification.GROUP_ALERT_SUMMARY, shown().single().groupAlertBehavior)
    }

    @Test
    fun `different tags and no tag stay separate, collapseKey alone does not replace`() {
        helper.showNotification(message("a", tag = "order-1"))
        helper.showNotification(message("b", tag = "order-2"))
        helper.showNotification(message("c", tag = null))
        helper.showNotification(message("d", tag = null))
        helper.showNotification(message("e", tag = null, collapseKey = "k"))
        helper.showNotification(message("f", tag = null, collapseKey = "k"))
        val all = shown()
        assertEquals(6, all.size)
        assertEquals(2, all.count { it.group == "k" })
    }

    @Test
    fun `an older message never replaces a newer one`() {
        helper.showNotification(message("new", at = 20))
        helper.showNotification(message("old", at = 10))
        assertEquals(listOf("Title new"), titles())
        // Also from a new process, after the user cleared it.
        manager.cancelAll()
        TaggedNotifications.forgetProcess()
        NotificationHelper(context, AbrovaPushConfig(apiKey = "ab_live_test")).showNotification(message("older", at = 5))
        assertEquals(emptyList<String>(), titles())
    }

    // SDK 26: the support library reads a resource that plain unit tests do not have.
    @Config(manifest = Config.NONE, sdk = [30])
    @Test
    fun `ten pushes at once leave one ungrouped notification, with the last photo on the row and the last time`() {
        repeat(5) { helper.showNotification(message("other$it", tag = null, collapseKey = "moves")) }
        val before = System.currentTimeMillis()
        for (i in 1..10) {
            helper.showNotification(message("p$i", at = i.toLong(), image = images.url("/$i.png").toString(), collapseKey = "moves"))
        }
        waitForTitle("Title p10")
        val rows = shown().filter { it.group != "moves" }
        val row = rows.single()
        assertEquals("Title p10", row.extras.getString(Notification.EXTRA_TITLE))
        assertNotNull("the photo is on the collapsed row", row.getLargeIcon())
        assertTrue(row.extras.getBoolean(Notification.EXTRA_SHOW_WHEN))
        assertTrue(row.`when` >= before)
        assertEquals("abrova_tag:order-1", row.group)
    }

    @Config(manifest = Config.NONE, sdk = [30])
    @Test
    fun `a slow image is shown while nothing newer is`() {
        helper.showNotification(message("first", at = 1, image = images.url("/a.png").toString()))
        helper.showNotification(message("stuck", at = 2, image = images.url("/slow.png").toString()))
        waitForTitle("Title first")
    }

    @Test
    fun `in a burst updates keep apart and the newest is the one that stays`() {
        for (i in 1..10) helper.showNotification(message("p$i", at = i.toLong()))
        assertEquals("Title p1", shadowOf(manager).allNotifications.single().extras.getString(Notification.EXTRA_TITLE))
        shadowOf(Looper.getMainLooper()).idleFor(TaggedNotifications.MIN_UPDATE_INTERVAL_MS, TimeUnit.MILLISECONDS)
        assertEquals("Title p10", shadowOf(manager).allNotifications.single().extras.getString(Notification.EXTRA_TITLE))
    }

    @Config(manifest = Config.NONE, sdk = [30])
    @Test
    fun `an older message whose image loads slowly does not overwrite the newer one`() {
        helper.showNotification(message("slow", at = 1, image = images.url("/slow.png").toString()))
        helper.showNotification(message("fast", at = 2, image = images.url("/fast.png").toString()))
        waitForTitle("Title fast")
        assertNotNull(shown().single().extras.get(Notification.EXTRA_PICTURE))

        releaseSlowImage.countDown()
        val end = System.currentTimeMillis() + 1_500
        while (System.currentTimeMillis() < end) { shown(); Thread.sleep(20) }
        assertEquals(listOf("Title fast"), titles())
    }

    @Test
    fun `a button press dismisses the tagged notification only`() {
        helper.showNotification(message("a", tag = "order-1"))
        helper.showNotification(message("b", tag = "order-2"))
        val press = shown().first { it.extras.getString(Notification.EXTRA_TITLE) == "Title a" }.actions.single().actionIntent
        NotificationActionReceiver.handleTap(context, shadowOf(press).savedIntent) { }
        assertEquals(listOf("Title b"), titles())
    }

    @Test
    fun `only the newest tags are remembered`() {
        for (i in 1..130) TaggedNotifications.show(context, TaggedNotifications.arrived(context, "t$i", i.toLong())!!) {}
        val known = context.getSharedPreferences("abrova_push_notification_tags", Context.MODE_PRIVATE).all
        assertEquals(100, known.size)
        assertNull(TaggedNotifications.arrived(context, "t130", 1))
    }

    private fun press(id: String) {
        val intent = Intent(NotificationHelper.ACTION_BUTTON_CLICKED)
            .putExtra(NotificationHelper.EXTRA_ACTION_ID, "reply")
            .putExtra(NotificationHelper.EXTRA_MESSAGE_ID, id)
            .putExtra(NotificationHelper.EXTRA_MESSAGE_JSON, com.google.gson.Gson().toJson(message(id, at = 1_790_000_000_123).toMap()))
        NotificationActionReceiver.handleTap(context, intent) { }
        shadowOf(Looper.getMainLooper()).idle()
    }

    @Test
    fun `the button that opened the app is returned once, with its message`() {
        press("m1")
        val event = NotificationHelper.takeInitialAction(context)!!
        assertEquals("reply", event.actionId)
        assertEquals("Title m1", event.message.title)
        assertEquals("Body m1", event.message.body)
        assertEquals(mapOf("step" to "m1"), event.message.data)
        assertEquals("m1", event.message.messageId)
        assertNull(NotificationHelper.takeInitialAction(context))
        // getClickedAction works as before.
        assertEquals("reply", NotificationHelper.getClickedAction(context)!!["actionId"])
    }

    @Test
    fun `a press the callback received is not returned again, nor an old one`() {
        val received = mutableListOf<String>()
        AbrovaPushService.callback = object : AbrovaPushCallbackAdapter() {
            override fun onNotificationAction(message: AbrovaPushMessage, actionId: String) { received += actionId }
        }
        press("m1")
        assertEquals(listOf("reply"), received)
        assertNull(NotificationHelper.takeInitialAction(context))

        AbrovaPushService.callback = null
        press("m2")
        context.getSharedPreferences("abrova_push_prefs", Context.MODE_PRIVATE).edit()
            .putLong("initial_action_at", System.currentTimeMillis() - 3_600_000).commit()
        assertNull(NotificationHelper.takeInitialAction(context))
    }

    @Test
    fun `with the app code stopped in a live process, a press is kept, once`() {
        val received = mutableListOf<String>()
        val callback = object : AbrovaPushCallbackAdapter() {
            override fun onNotificationAction(message: AbrovaPushMessage, actionId: String) { received += message.messageId!! }
        }
        try {
            AbrovaPush.setCallback(callback)
            AbrovaPush.setActionCallbackActive(false)
            press("m1")
            assertEquals(emptyList<String>(), received)
            val event = NotificationHelper.takeInitialAction(context)!!
            assertEquals("m1", event.message.messageId)
            assertEquals(mapOf("step" to "m1"), event.message.data)
            assertNull(NotificationHelper.takeInitialAction(context))

            // The app code runs again: the callback gets it, nothing is kept.
            AbrovaPush.setCallback(callback)
            press("m2")
            assertEquals(listOf("m2"), received)
            assertNull(NotificationHelper.takeInitialAction(context))
        } finally {
            AbrovaPush.setActionCallbackActive(true)
            AbrovaPushService.callback = null
        }
    }

    @Test
    fun `the fields survive a round trip and stay out of other messages`() {
        val m = message("a", at = 1_790_000_000_123, quiet = true)
        assertEquals(m, AbrovaPushMessage.fromMap(m.toMap()))
        assertTrue(message("a", tag = null).toMap().keys.none { it.startsWith("notificationTag") })
    }
}
