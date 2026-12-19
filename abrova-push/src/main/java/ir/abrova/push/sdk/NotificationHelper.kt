package ir.abrova.push.sdk

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.ContentResolver
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.AudioAttributes
import android.media.RingtoneManager
import android.net.Uri
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.net.URL
import java.util.Locale

/**
 * Helper class for displaying notifications with rich content support.
 */
class NotificationHelper(
    private val context: Context,
    private val config: AbrovaPushConfig
) {
    companion object {
        private const val TAG = "Notification"
        private val nextNotificationId = java.util.concurrent.atomic.AtomicInteger(1000)
        private const val CHANNEL_SCHEMA_VERSION = 7
        private const val CHANNEL_ID = "abrova_push_v${CHANNEL_SCHEMA_VERSION}_default"
        private const val SERVICE_CHANNEL_ID = "abrova_push_v${CHANNEL_SCHEMA_VERSION}_service"
        private val LEGACY_CHANNEL_IDS = listOf(
            "abrova_push_channel", "abrova_push_service_channel",
            "abrova_push_v2_default", "abrova_push_v2_service",
        )
        const val ACTION_BUTTON_CLICKED = "ir.abrova.push.ACTION_CLICKED"
        const val EXTRA_ACTION_ID = "action_id"
        const val EXTRA_MESSAGE_ID = "message_id"
        const val EXTRA_DEEP_LINK = "deep_link"
        const val EXTRA_ABROVA_NOTIFICATION_TAP = "abrova_notification_tap"
        const val EXTRA_MESSAGE_JSON = "abrova_message_json"
        const val EXTRA_NOTIFICATION_ID = "abrova_notification_id"
        /** Set for a conversation or a notificationTag notification (shown with a tag). */
        const val EXTRA_NOTIFICATION_TAG = "abrova_notification_tag"

        /**
         * Get the message that launched the app (when user tapped a notification)
         */
        fun getInitialMessage(context: Context): AbrovaPushMessage? {
            val prefs = context.getSharedPreferences("abrova_push_prefs", Context.MODE_PRIVATE)
            val json = prefs.getString("initial_message", null) ?: return null

            val map = com.google.gson.Gson().fromJson(
                json,
                object : com.google.gson.reflect.TypeToken<Map<String, Any?>>() {}.type
            ) as? Map<String, Any?> ?: return null

            return AbrovaPushMessage.fromMap(map)
        }

        /**
         * Check if the service notification channel is enabled.
         * Returns false if the user has disabled it (notification hidden).
         */
        fun isServiceChannelEnabled(context: Context): Boolean {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                val manager = context.getSystemService(NotificationManager::class.java)
                val channel = manager.getNotificationChannel(SERVICE_CHANNEL_ID)
                return channel == null || channel.importance != NotificationManager.IMPORTANCE_NONE
            }
            return true
        }

        /**
         * Get the service notification channel ID
         */
        fun getServiceChannelId(): String = SERVICE_CHANNEL_ID

        /**
         * Clear the initial message after reading
         */
        fun clearInitialMessage(context: Context) {
            AbrovaPushExecutors.executeIO {
                val prefs = context.getSharedPreferences("abrova_push_prefs", Context.MODE_PRIVATE)
                prefs.edit().remove("initial_message").apply()
            }
        }

        private const val KEY_INITIAL_ACTION = "initial_action"
        private const val KEY_INITIAL_ACTION_AT = "initial_action_at"
        /** The app asks right after it opens. An older press was never asked for and no longer explains the launch. */
        private const val INITIAL_ACTION_MAX_AGE_MS = 10 * 60 * 1000L

        internal fun storeInitialAction(context: Context, actionId: String, messageJson: String) {
            val json = com.google.gson.Gson().toJson(mapOf("actionId" to actionId, "message" to messageJson))
            context.getSharedPreferences("abrova_push_prefs", Context.MODE_PRIVATE).edit()
                .putString(KEY_INITIAL_ACTION, json)
                .putLong(KEY_INITIAL_ACTION_AT, System.currentTimeMillis())
                .apply()
        }

        /** The button press that opened the app, once. */
        @Synchronized
        internal fun takeInitialAction(context: Context): NotificationActionEvent? {
            val prefs = context.getSharedPreferences("abrova_push_prefs", Context.MODE_PRIVATE)
            val json = prefs.getString(KEY_INITIAL_ACTION, null) ?: return null
            val age = System.currentTimeMillis() - prefs.getLong(KEY_INITIAL_ACTION_AT, 0L)
            prefs.edit().remove(KEY_INITIAL_ACTION).remove(KEY_INITIAL_ACTION_AT).apply()
            if (age !in 0..INITIAL_ACTION_MAX_AGE_MS) return null
            return try {
                val stored = org.json.JSONObject(json)
                val message = AbrovaPushMessage.fromJson(stored.getString("message")) ?: return null
                NotificationActionEvent(stored.getString("actionId"), message)
            } catch (e: Exception) {
                Log.e(TAG, "Failed to read the initial action: ${e.message}")
                null
            }
        }

        /**
         * Get the action that was clicked
         */
        fun getClickedAction(context: Context): Map<String, String?>? {
            val prefs = context.getSharedPreferences("abrova_push_prefs", Context.MODE_PRIVATE)
            val actionId = prefs.getString("clicked_action_id", null) ?: return null
            val messageId = prefs.getString("clicked_message_id", null)
            val deepLink = prefs.getString("clicked_deep_link", null)

            // Clear after reading on background thread
            AbrovaPushExecutors.executeIO {
                prefs.edit()
                    .remove("clicked_action_id")
                    .remove("clicked_message_id")
                    .remove("clicked_deep_link")
                    .apply()
            }

            return mapOf(
                "actionId" to actionId,
                "messageId" to messageId,
                "deepLink" to deepLink
            )
        }
    }

    // Shared by every helper instance so notifications shown by the push service
    // and by an add-on transport (FCM, service not running) never reuse an id.
    private val notificationId get() = nextNotificationId

    init {
        createNotificationChannels()
    }

    private fun createNotificationChannels() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val manager = context.getSystemService(NotificationManager::class.java)

            LEGACY_CHANNEL_IDS.forEach { runCatching { manager.deleteNotificationChannel(it) } }
            manager.notificationChannels
                .filter {
                    it.id.startsWith("abrova_push_") &&
                        !it.id.startsWith("abrova_push_v${CHANNEL_SCHEMA_VERSION}_")
                }
                .forEach { runCatching { manager.deleteNotificationChannel(it.id) } }

            val defaultSoundUri = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_NOTIFICATION)
            val audioAttributes = AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_NOTIFICATION)
                .build()

            val channel = NotificationChannel(
                CHANNEL_ID,
                config.notificationChannelName,
                NotificationManager.IMPORTANCE_HIGH
            ).apply {
                description = "Push notifications"
                enableVibration(true)
                setSound(defaultSoundUri, audioAttributes)
            }
            manager.createNotificationChannel(channel)

            val serviceImportance = if (config.showServiceNotification) {
                NotificationManager.IMPORTANCE_LOW
            } else {
                NotificationManager.IMPORTANCE_MIN
            }
            val serviceChannel = NotificationChannel(
                SERVICE_CHANNEL_ID,
                "Push Service",
                serviceImportance
            ).apply {
                description = "Keeps push notifications active"
                setShowBadge(false)
                if (!config.showServiceNotification) {
                    setSound(null, null)
                    enableVibration(false)
                }
            }
            manager.createNotificationChannel(serviceChannel)
        }
    }

    /**
     * Show a push notification with rich content support
     */
    fun showNotification(message: AbrovaPushMessage) {
        // Note: We no longer store the message here.
        // The initial message is only stored when the user actually taps the notification.
        // This is handled in NotificationActionReceiver for action buttons,
        // or in the content intent PendingIntent for the main notification tap.

        // Get localized content based on device locale
        val deviceLocale = Locale.getDefault().language
        val title = message.getLocalizedTitle(deviceLocale)
        val body = message.getLocalizedBody(deviceLocale)

        // A chat message (data.conversationId): the sender's photo instead of the big picture.
        val conversation = ConversationInfo.from(message.data, title)
        if (conversation != null) {
            val avatarUrl = conversation.senderAvatarUrl
            if (avatarUrl != null) {
                CoroutineScope(Dispatchers.IO).launch {
                    val avatar = downloadImage(avatarUrl)
                    withContext(Dispatchers.Main) {
                        showNotificationWithBitmap(message, title, body, null, conversation, avatar)
                    }
                }
            } else {
                showNotificationWithBitmap(message, title, body, null, conversation, null)
            }
            return
        }

        // A tagged message replaces the visible one with its tag, unless a newer one is already there.
        val tagged = message.notificationTag?.takeIf { it.isNotEmpty() }?.let { tag ->
            TaggedNotifications.arrived(context, tag, message.notificationTagAt) ?: run {
                Log.d(TAG, "Not shown: a newer notification with this tag was already shown")
                return
            }
        }
        fun show(bitmap: Bitmap?) {
            if (tagged == null) showNotificationWithBitmap(message, title, body, bitmap)
            else TaggedNotifications.show(context, tagged) { showNotificationWithBitmap(message, title, body, bitmap) }
        }

        // Check if we need to download an image
        if (message.imageUrl != null) {
            CoroutineScope(Dispatchers.IO).launch {
                val bitmap = downloadImage(message.imageUrl)
                withContext(Dispatchers.Main) { show(bitmap) }
            }
        } else {
            show(null)
        }
    }

    private fun showNotificationWithBitmap(
        message: AbrovaPushMessage,
        title: String,
        body: String,
        imageBitmap: Bitmap?,
        conversation: ConversationInfo? = null,
        avatar: Bitmap? = null,
    ) {
        val currentNotificationId = notificationId.getAndIncrement()
        // A conversation keeps one notification (tag + fixed id) that each new message updates.
        // So does a notificationTag: the new notification takes the place of the old one.
        val replaceTag = message.notificationTag?.takeIf { it.isNotEmpty() && conversation == null }
        val shownTag = conversation?.tag ?: replaceTag?.let { TaggedNotifications.shownTag(it) }
        val shownId = when {
            conversation != null -> ConversationNotification.NOTIFICATION_ID
            replaceTag != null -> TaggedNotifications.NOTIFICATION_ID
            else -> currentNotificationId
        }
        // A replacement must open its own content: its intents get an identity of their own, so a system intent left
        // from an earlier notification is never reused. Request codes below zero are never used by other notifications.
        val intentKey = replaceTag?.let { message.messageId ?: java.util.UUID.randomUUID().toString() }
        fun requestCode(untagged: Int, slot: String): Int =
            if (intentKey == null) untagged else "$intentKey/$slot".hashCode() or Int.MIN_VALUE
        fun Intent.own(slot: String): Intent = apply {
            if (intentKey != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) identifier = "$intentKey/$slot"
        }

        // Check if this is an A/B test notification
        val abTestId = message.data?.get("abTestId")?.toString()
        val variantId = message.data?.get("variantId")?.toString()

        // Launch the host app's activity directly with PendingIntent.getActivity.
        // Going through a BroadcastReceiver + startActivity hits Android 10+
        // background-activity-launch restrictions when the user taps the
        // notification from the shade after a delay, silently dropping the launch.
        val messageJson = com.google.gson.Gson().toJson(message.toMap())
        val launchIntent = context.packageManager
            .getLaunchIntentForPackage(context.packageName)
            ?.apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or
                        Intent.FLAG_ACTIVITY_CLEAR_TOP or
                        Intent.FLAG_ACTIVITY_NEW_TASK
                putExtra(EXTRA_ABROVA_NOTIFICATION_TAP, true)
                putExtra(EXTRA_MESSAGE_ID, message.messageId)
                putExtra(EXTRA_DEEP_LINK, message.deepLink)
                putExtra(EXTRA_MESSAGE_JSON, messageJson)
                abTestId?.let { putExtra(NotificationActionReceiver.EXTRA_AB_TEST_ID, it) }
                variantId?.let { putExtra(NotificationActionReceiver.EXTRA_VARIANT_ID, it) }
                message.data?.forEach { (key, value) ->
                    putExtra("data_$key", value.toString())
                }
            } ?: Intent()

        val pendingIntent = PendingIntent.getActivity(
            context,
            requestCode(currentNotificationId, "tap"),
            launchIntent.own("tap"),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val iconRes = getNotificationIcon()

        // The message's channel (a Console channel or the app's own), else a custom-sound channel, else the default.
        val channelId = AbrovaPushChannels.channelFor(context, message) ?: getOrCreateSoundChannel(message.sound)
        // Before Android 8 there are no channels: the Console channel's sound and vibration apply per notification.
        val channelDef = if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) AbrovaPushChannels.definitionFor(context, message) else null

        val builder = NotificationCompat.Builder(context, channelId)
            .setSmallIcon(iconRes)
            .setContentTitle(title)
            .setContentText(body)
            .setAutoCancel(true)
            .setContentIntent(pendingIntent)

        // Report a swipe-away as `dismissed`. Android sends this only when the
        // user clears the notification, never for a tap or an app cancel().
        message.messageId?.takeIf { it.isNotEmpty() }?.let { id ->
            val dismissIntent = Intent(context, NotificationActionReceiver::class.java).apply {
                action = NotificationActionReceiver.ACTION_NOTIFICATION_DISMISSED
                putExtra(EXTRA_MESSAGE_ID, id)
            }
            builder.setDeleteIntent(
                PendingIntent.getBroadcast(
                    context,
                    requestCode(currentNotificationId * 10 + 9, "dismiss"),
                    dismissIntent.own("dismiss"),
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                )
            )
        }

        // Set priority
        val priority = when (message.priority) {
            "high" -> NotificationCompat.PRIORITY_HIGH
            "low" -> NotificationCompat.PRIORITY_LOW
            else -> NotificationCompat.PRIORITY_DEFAULT
        }
        builder.setPriority(priority)

        // Add large image if available
        if (imageBitmap != null) {
            builder.setLargeIcon(imageBitmap)
            builder.setStyle(
                NotificationCompat.BigPictureStyle()
                    .bigPicture(imageBitmap)
                    .bigLargeIcon(null as Bitmap?)
            )
        } else {
            // Use big text style for long messages
            builder.setStyle(NotificationCompat.BigTextStyle().bigText(body))
        }

        if (conversation != null) {
            ConversationNotification.apply(context, builder, conversation, body, avatar, launchIntent)
        }

        // Set group/thread for collapsing
        message.collapseKey?.let { builder.setGroup(it) }
        message.threadId?.let { builder.setGroup(it) }
        // A tagged notification is one row of its own: a group of one, so neither the app's groups nor the group Android
        // makes from an app's other notifications takes it in (a group's row shows a count, not the image).
        if (replaceTag != null) builder.setGroup(shownTag)

        // Add action buttons (max 3)
        message.actions?.take(3)?.forEachIndexed { index, action ->
            // Opens an activity directly: Android 12+ blocks a receiver started
            // by a notification from opening the app (notification trampoline).
            val actionIntent = Intent(context, NotificationActionActivity::class.java).apply {
                this.action = ACTION_BUTTON_CLICKED
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or
                        Intent.FLAG_ACTIVITY_NO_ANIMATION or
                        Intent.FLAG_ACTIVITY_EXCLUDE_FROM_RECENTS
                putExtra(EXTRA_ACTION_ID, action.id)
                putExtra(EXTRA_MESSAGE_ID, message.messageId)
                putExtra(EXTRA_DEEP_LINK, action.action ?: message.deepLink)
                // Receiver uses this to auto-dismiss after the action fires.
                putExtra(EXTRA_NOTIFICATION_ID, shownId)
                shownTag?.let { putExtra(EXTRA_NOTIFICATION_TAG, it) }
                // Full message so the receiver can deliver `data` to the
                // action-callback (action button alone carries only actionId).
                putExtra(EXTRA_MESSAGE_JSON, messageJson)
                // Pass A/B test IDs for automatic click tracking
                message.data?.get("abTestId")?.toString()?.let { putExtra(NotificationActionReceiver.EXTRA_AB_TEST_ID, it) }
                message.data?.get("variantId")?.toString()?.let { putExtra(NotificationActionReceiver.EXTRA_VARIANT_ID, it) }
            }

            val actionPendingIntent = PendingIntent.getActivity(
                context,
                requestCode(currentNotificationId * 10 + index, "action$index"),
                actionIntent.own("action$index"),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )

            val actionIcon = action.icon?.let {
                context.resources.getIdentifier(it, "drawable", context.packageName)
            } ?: 0

            builder.addAction(actionIcon, action.title, actionPendingIntent)
        }

        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O && channelDef != null) {
            if (message.priority == null) {
                builder.setPriority(
                    when (channelDef.importance) {
                        "high" -> NotificationCompat.PRIORITY_HIGH
                        "low" -> NotificationCompat.PRIORITY_LOW
                        else -> NotificationCompat.PRIORITY_DEFAULT
                    }
                )
            }
            val sound = message.sound?.takeIf { it.isNotEmpty() } ?: channelDef.soundName
            var defaults = 0
            if (channelDef.vibrates) defaults = defaults or NotificationCompat.DEFAULT_VIBRATE else builder.setVibrate(longArrayOf(0))
            when {
                sound == "none" -> builder.setSilent(!channelDef.vibrates)
                sound == "default" -> defaults = defaults or NotificationCompat.DEFAULT_SOUND
                else -> AbrovaPushChannels.soundUri(context, sound)?.let { builder.setSound(it) }
            }
            builder.setDefaults(defaults)
        } else if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) {
            if (message.sound.isNullOrEmpty() || message.sound == "default") {
                builder.setDefaults(NotificationCompat.DEFAULT_SOUND)
            } else {
                val soundResId = context.resources.getIdentifier(
                    message.sound, "raw", context.packageName
                )
                if (soundResId != 0) {
                    builder.setSound(
                        Uri.parse("${ContentResolver.SCHEME_ANDROID_RESOURCE}://${context.packageName}/raw/${message.sound}")
                    )
                } else {
                    builder.setDefaults(NotificationCompat.DEFAULT_SOUND)
                }
            }
        }

        // Every notification alerts, a replacement too; the sender can ask for a quiet one.
        if (replaceTag != null && message.notificationTagSilent) builder.setSilent(true)

        try {
            NotificationManagerCompat.from(context).notify(shownTag, shownId, builder.build())
            Log.d(TAG, "Notification shown: id=$shownId${shownTag?.let { ", $it" } ?: ""}, title=$title")
        } catch (e: SecurityException) {
            Log.e(TAG, "Notification permission not granted")
        }

        // Handle badge count (for supported launchers)
        message.badge?.let { badgeCount ->
            updateBadgeCount(badgeCount, message.badgeAction ?: "set")
        }
    }

    private fun getOrCreateSoundChannel(sound: String?): String {
        if (sound.isNullOrEmpty() || sound == "default") return CHANNEL_ID
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return CHANNEL_ID

        val soundResId = context.resources.getIdentifier(sound, "raw", context.packageName)
        if (soundResId == 0) {
            Log.w(TAG, "Sound '$sound' not found in res/raw/, using default channel")
            return CHANNEL_ID
        }

        val customChannelId = "abrova_push_v${CHANNEL_SCHEMA_VERSION}_sound_$sound"
        val manager = context.getSystemService(NotificationManager::class.java)

        if (manager.getNotificationChannel(customChannelId) == null) {
            val soundUri = Uri.parse(
                "${ContentResolver.SCHEME_ANDROID_RESOURCE}://${context.packageName}/raw/$sound"
            )

            val audioAttributes = AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_NOTIFICATION)
                .build()

            val channel = NotificationChannel(
                customChannelId,
                "${config.notificationChannelName} - ${sound.replaceFirstChar { it.uppercase() }}",
                NotificationManager.IMPORTANCE_HIGH
            ).apply {
                description = "Push notifications with custom sound"
                enableVibration(true)
                setSound(soundUri, audioAttributes)
            }
            manager.createNotificationChannel(channel)
        }

        return customChannelId
    }

    private fun downloadImage(url: String): Bitmap? {
        return try {
            val connection = URL(url).openConnection()
            connection.connectTimeout = 10000
            connection.readTimeout = 10000
            connection.getInputStream().use { inputStream ->
                BitmapFactory.decodeStream(inputStream)
            }
        } catch (e: Exception) {
            Log.e(TAG, "Failed to download image: ${e.message}")
            null
        }
    }

    private fun updateBadgeCount(count: Int, action: String) {
        try {
            val currentBadge = getBadgeCount()
            val newCount = when (action) {
                "increment" -> currentBadge + count
                "decrement" -> maxOf(0, currentBadge - count)
                "clear" -> 0
                else -> count // "set"
            }

            // Store badge count on background thread to avoid ANR
            AbrovaPushExecutors.executeIO {
                val prefs = context.getSharedPreferences("abrova_push_prefs", Context.MODE_PRIVATE)
                prefs.edit().putInt("badge_count", newCount).apply()
            }

            // Try to update launcher badge (Samsung, etc.)
            val launcherIntent = Intent("android.intent.action.BADGE_COUNT_UPDATE")
            launcherIntent.putExtra("badge_count", newCount)
            launcherIntent.putExtra("badge_count_package_name", context.packageName)
            launcherIntent.putExtra("badge_count_class_name", getLauncherClassName())
            context.sendBroadcast(launcherIntent)

            Log.d(TAG, "Badge count updated: $newCount (action=$action)")
        } catch (e: Exception) {
            Log.e(TAG, "Badge update failed: ${e.message}")
        }
    }

    private fun getBadgeCount(): Int {
        val prefs = context.getSharedPreferences("abrova_push_prefs", Context.MODE_PRIVATE)
        return prefs.getInt("badge_count", 0)
    }

    private fun getLauncherClassName(): String {
        val intent = Intent(Intent.ACTION_MAIN)
        intent.addCategory(Intent.CATEGORY_LAUNCHER)
        intent.setPackage(context.packageName)
        val resolveInfos = context.packageManager.queryIntentActivities(intent, 0)
        return if (resolveInfos.isNotEmpty()) {
            resolveInfos[0].activityInfo.name
        } else {
            ""
        }
    }

    /**
     * Get notification icon resource, checking drawable first then mipmap
     */
    private fun getNotificationIcon(): Int {
        val iconName = config.notificationIcon ?: return android.R.drawable.ic_dialog_info

        // Try drawable folder first
        var iconRes = context.resources.getIdentifier(iconName, "drawable", context.packageName)
        if (iconRes != 0) return iconRes

        // Try mipmap folder (where launcher icons are typically stored)
        iconRes = context.resources.getIdentifier(iconName, "mipmap", context.packageName)
        if (iconRes != 0) return iconRes

        // Fallback to system default
        Log.w(TAG, "Notification icon '$iconName' not found in drawable or mipmap, using default")
        return android.R.drawable.ic_dialog_info
    }

    /**
     * Create foreground service notification
     */
    fun createServiceNotification(): android.app.Notification {
        val iconRes = getNotificationIcon()

        return if (config.showServiceNotification) {
            // Standard visible notification
            NotificationCompat.Builder(context, SERVICE_CHANNEL_ID)
                .setSmallIcon(iconRes)
                .setContentTitle("Push notifications active")
                .setPriority(NotificationCompat.PRIORITY_LOW)
                .setOngoing(true)
                .build()
        } else {
            // Minimal/hidden notification - required for foreground service but less intrusive
            NotificationCompat.Builder(context, SERVICE_CHANNEL_ID)
                .setSmallIcon(iconRes)
                .setPriority(NotificationCompat.PRIORITY_MIN)
                .setOngoing(true)
                .setSilent(true)
                .build()
        }
    }

}
