@file:OptIn(AbrovaPushInternalApi::class)

package ir.abrova.push.sdk

import android.app.Service
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import android.os.IBinder
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.ProcessLifecycleOwner
import ir.abrova.push.sdk.inbox.InboxContent
import ir.abrova.push.sdk.inbox.InboxMessage
import ir.abrova.push.sdk.inbox.InboxMessageStatus
import ir.abrova.push.sdk.internal.DeliveryAckTracker
import ir.abrova.push.sdk.internal.DisplayedMessageTracker
import org.json.JSONObject

/**
 * Foreground service that maintains PN Protocol connection and handles push notifications.
 */
class AbrovaPushService : Service() {
    companion object {
        private const val TAG = "Service"
        const val NOTIFICATION_ID = 1

        // Broadcast action for integrations (VoIP, etc.) - uses system broadcast for background support
        const val ACTION_MESSAGE = "ir.abrova.push.MESSAGE"
        const val EXTRA_DATA = "data"

        private var socketManager: PNSocketManager? = null
        private var notificationHelper: NotificationHelper? = null
        private var networkMonitor: NetworkMonitor? = null
        internal var config: AbrovaPushConfig? = null
        internal var appId: String? = null
        internal var deviceId: String? = null
        internal var appIdentifier: String? = null
        internal var subscriptionId: String? = null
        internal var callback: AbrovaPushCallback? = null

        private var serviceStartCount = 0
        private var socketManagerCreateCount = 0

        /**
         * Check if PN Protocol is currently connected
         */
        fun isConnected(): Boolean {
            return socketManager?.isConnected() == true
        }

        /**
         * Trigger immediate reconnection
         */
        fun reconnectNow() {
            Log.d(TAG, "reconnectNow() called from external")
            socketManager?.reconnectNow()
        }


        /** Replaced in tests. */
        internal var enterForeground: (Service, android.app.Notification) -> Unit = { service, notification ->
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                // Android 14+ (API 34): specialUse is the correct FGS type for a
                // long-running push connection. Manifest declares specialUse +
                // SPECIAL_USE_FGS_SUBTYPE reason Google Play reviews on submission.
                service.startForeground(
                    NOTIFICATION_ID,
                    notification,
                    android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
                )
            } else {
                // Android <14: specialUse type doesn't exist on the OS, so the
                // manifest attribute is ignored. Call startForeground with no type
                // flag — passing a type here would fail the "subset" check.
                service.startForeground(NOTIFICATION_ID, notification)
            }
        }

        private const val PREFS_NAME = "abrova_push_prefs"
        private const val KEY_ACKED_MESSAGE_IDS = "acked_message_ids"
        private const val KEY_DISPLAYED_MESSAGE_IDS = "displayed_message_ids"
        private const val KEY_INTERACTION_RECEIPT_IDS = "interaction_receipt_ids"

        /** Delays before re-trying a failed ack (in addition to HTTP-level retries). */
        internal val ACK_RETRY_DELAYS_MS = longArrayOf(5_000L, 30_000L, 120_000L)

        private var ackTracker: DeliveryAckTracker? = null
        private var interactionTracker: DeliveryAckTracker? = null
        private var displayTracker: DisplayedMessageTracker? = null
        /** Used to show notifications when the push service is not running (add-on transport). */
        private var fallbackNotificationHelper: NotificationHelper? = null
        private var ackClient: ApiClient? = null
        private var ackClientConfig: AbrovaPushConfig? = null

        @Synchronized
        private fun tracker(context: Context): DeliveryAckTracker {
            return ackTracker ?: DeliveryAckTracker().also { t ->
                try {
                    t.restore(
                        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                            .getString(KEY_ACKED_MESSAGE_IDS, null)
                    )
                } catch (e: Exception) {
                    Log.w(TAG, "Failed to restore acked message ids: ${e.message}")
                }
                ackTracker = t
            }
        }

        @Synchronized
        private fun displayedTracker(context: Context): DisplayedMessageTracker {
            return displayTracker ?: DisplayedMessageTracker().also { t ->
                try {
                    t.restore(
                        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                            .getString(KEY_DISPLAYED_MESSAGE_IDS, null)
                    )
                } catch (e: Exception) {
                    Log.w(TAG, "Failed to restore displayed message ids: ${e.message}")
                }
                displayTracker = t
            }
        }

        /**
         * Claim a message for handling. Returns false if the same messageId was
         * already handled — e.g. it arrived over PN Protocol and again over FCM.
         * Messages without an id are always handled.
         */
        private fun claimForDisplay(context: Context, messageId: String?): Boolean {
            if (messageId.isNullOrEmpty()) return true
            return try {
                val tracker = displayedTracker(context)
                if (!tracker.tryClaim(messageId)) return false
                val serialized = tracker.serialize()
                // commit on the IO thread: a process started only to handle an FCM
                // message may be killed soon after, and the id must survive it.
                AbrovaPushExecutors.executeIO {
                    context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                        .edit()
                        .putString(KEY_DISPLAYED_MESSAGE_IDS, serialized)
                        .commit()
                }
                true
            } catch (e: Exception) {
                // Never lose a notification because dedupe failed.
                Log.w(TAG, "Display dedupe failed: ${e.message}")
                true
            }
        }

        @Synchronized
        private fun clientFor(cfg: AbrovaPushConfig): ApiClient {
            val existing = ackClient
            if (existing != null && ackClientConfig === cfg) return existing
            return ApiClient(cfg).also {
                ackClient = it
                ackClientConfig = cfg
            }
        }

        /**
         * Config for acks: the live one, or the one persisted by AbrovaPush.init()
         * when this process was started (e.g. service restart) before init().
         */
        private fun ackConfig(context: Context): Pair<AbrovaPushConfig, String>? {
            val cfg = config ?: AbrovaPush.configOrNull()
            val device = deviceId ?: AbrovaPush.getDeviceId()
            if (cfg != null && device != null) return cfg to device
            val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            val apiKey = prefs.getString("apiKey", null) ?: return null
            val savedDevice = device ?: prefs.getString("device_id", null) ?: return null
            val restored = cfg ?: AbrovaPushConfig(
                apiKey = apiKey,
                notificationIcon = prefs.getString("notificationIcon", null),
                showServiceNotification = prefs.getBoolean("showServiceNotification", true),
                wrapperSdkName = prefs.getString("wrapperSdkName", null),
                wrapperSdkVersion = prefs.getString("wrapperSdkVersion", null),
                sendDiagnostics = prefs.getBoolean("sendDiagnostics", true)
            )
            return restored to savedDevice
        }

        /**
         * Confirm to Abrova Push that a notification arrived on this device.
         *
         * Deduplicated per messageId (PN Protocol may redeliver), retried a few
         * times with backoff on transient failures, and run off the calling
         * thread. No-op when the message carries no id (older backend) or no
         * configuration is available. Never throws: a missed ack costs a
         * delivery statistic, not a notification.
         */
        internal fun reportDelivered(
            context: Context,
            messageId: String?,
            transport: String = AbrovaPushTransports.TRANSPORT_PN
        ) {
            val id = messageId?.takeIf { it.isNotEmpty() } ?: return
            try {
                val appContext = context.applicationContext ?: context
                // This process may run without init() (service restart, add-on transport).
                ir.abrova.push.sdk.internal.UserTokenSession.attach(appContext)
                val (cfg, device) = ackConfig(appContext) ?: run {
                    Log.w(TAG, "Delivery ack skipped: SDK not configured")
                    return
                }
                val tracker = tracker(appContext)
                if (!tracker.tryClaim(id)) {
                    Log.d(TAG, "Delivery ack already sent for $id")
                    return
                }
                sendAck(appContext, clientFor(cfg), tracker, id, device, transport, attempt = 0)
            } catch (e: Exception) {
                Log.w(TAG, "Delivery ack failed: ${e.message}")
            }
        }

        private fun sendAck(
            context: Context,
            client: ApiClient,
            tracker: DeliveryAckTracker,
            messageId: String,
            device: String,
            transport: String,
            attempt: Int
        ) {
            AbrovaPushExecutors.executeNetwork {
                val result = try {
                    client.reportDeliveredSync(messageId, device, transport)
                } catch (e: Exception) {
                    ApiClient.AckResult.RETRYABLE
                }
                when {
                    result == ApiClient.AckResult.SUCCESS -> {
                        tracker.markAcked(messageId)
                        val serialized = tracker.serialize()
                        AbrovaPushExecutors.executeIO {
                            context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                                .edit()
                                .putString(KEY_ACKED_MESSAGE_IDS, serialized)
                                .apply()
                        }
                    }
                    result == ApiClient.AckResult.RETRYABLE && attempt < ACK_RETRY_DELAYS_MS.size -> {
                        val delay = ACK_RETRY_DELAYS_MS[attempt]
                        Log.d(TAG, "Delivery ack for $messageId will retry in ${delay}ms")
                        AbrovaPushExecutors.scheduleBackground(delay) {
                            sendAck(context, client, tracker, messageId, device, transport, attempt + 1)
                        }
                    }
                    else -> {
                        Log.w(TAG, "Delivery ack for $messageId gave up ($result)")
                        tracker.release(messageId)
                    }
                }
            }
        }


        @Synchronized
        private fun interactionTracker(context: Context): DeliveryAckTracker {
            return interactionTracker ?: DeliveryAckTracker().also { t ->
                try {
                    t.restore(
                        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                            .getString(KEY_INTERACTION_RECEIPT_IDS, null)
                    )
                } catch (e: Exception) {
                    Log.w(TAG, "Failed to restore interaction receipt ids: ${e.message}")
                }
                interactionTracker = t
            }
        }

        /**
         * Tell Abrova Push the user opened (tapped), clicked an action button
         * of, or dismissed a notification.
         *
         * Same contract as [reportDelivered]: off the calling thread, sent once
         * per message and interaction, retried a few times on transient
         * failures, never throws and never delays opening the app. No-op when
         * the message carries no id or the SDK was never configured.
         */
        internal fun reportInteraction(
            context: Context,
            interaction: ApiClient.Interaction,
            messageId: String?,
            actionId: String? = null
        ) {
            val id = messageId?.takeIf { it.isNotEmpty() } ?: return
            try {
                val appContext = context.applicationContext ?: context
                ir.abrova.push.sdk.internal.UserTokenSession.attach(appContext)
                val (cfg, device) = ackConfig(appContext) ?: run {
                    Log.w(TAG, "${interaction.path} receipt skipped: SDK not configured")
                    return
                }
                val tracker = interactionTracker(appContext)
                val key = "${interaction.path}:$id"
                if (!tracker.tryClaim(key)) {
                    Log.d(TAG, "${interaction.path} receipt already sent for $id")
                    return
                }
                sendInteraction(appContext, clientFor(cfg), tracker, interaction, id, key, device, actionId, attempt = 0)
            } catch (e: Exception) {
                Log.w(TAG, "${interaction.path} receipt failed: ${e.message}")
            }
        }

        private fun sendInteraction(
            context: Context,
            client: ApiClient,
            tracker: DeliveryAckTracker,
            interaction: ApiClient.Interaction,
            messageId: String,
            key: String,
            device: String,
            actionId: String?,
            attempt: Int
        ) {
            AbrovaPushExecutors.executeNetwork {
                val result = try {
                    client.reportInteractionSync(interaction, messageId, device, actionId)
                } catch (e: Exception) {
                    ApiClient.AckResult.RETRYABLE
                }
                when {
                    result == ApiClient.AckResult.SUCCESS -> {
                        tracker.markAcked(key)
                        val serialized = tracker.serialize()
                        AbrovaPushExecutors.executeIO {
                            context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                                .edit()
                                .putString(KEY_INTERACTION_RECEIPT_IDS, serialized)
                                .apply()
                        }
                    }
                    result == ApiClient.AckResult.RETRYABLE && attempt < ACK_RETRY_DELAYS_MS.size -> {
                        val delay = ACK_RETRY_DELAYS_MS[attempt]
                        AbrovaPushExecutors.scheduleBackground(delay) {
                            sendInteraction(context, client, tracker, interaction, messageId, key, device, actionId, attempt + 1)
                        }
                    }
                    else -> {
                        Log.w(TAG, "${interaction.path} receipt for $messageId gave up ($result)")
                        tracker.release(key)
                    }
                }
            }
        }

        /**
         * Handle a message payload from any transport ("pn" or an add-on such as
         * "fcm"). Runs with or without the push service: when the service is not
         * running (process started by FCM) configuration is restored from what
         * AbrovaPush.init() persisted.
         *
         * @return false if no configuration is available on this install.
         */
        internal fun handleIncomingPayload(context: Context, payload: String, transport: String): Boolean {
            val appContext = context.applicationContext ?: context
            Log.d(TAG, "Handling $transport message payload: $payload")

            if (ackConfig(appContext) == null) {
                Log.w(TAG, "Ignoring $transport message: AbrovaPush was never initialized on this install")
                return false
            }

            // Check message type for routing
            try {
                val json = JSONObject(payload)
                val type = json.optString("type", "")
                if (type == "inbox_update") {
                    handleInboxUpdate(json)
                    return true
                }
            } catch (e: Exception) {
                Log.d(TAG, "Failed to parse type from payload, continuing with normal flow")
            }

            val message = AbrovaPushMessage.fromJson(payload)
            if (message == null) {
                Log.e(TAG, "Failed to parse message from JSON")
                return true
            }
            Log.d(TAG, "Parsed message: title=${message.title}, body=${message.body}, silent=${message.silent}")

            // The same message may arrive over PN Protocol and FCM: only the first
            // copy is shown, broadcast and passed to the callback.
            if (!claimForDisplay(appContext, message.messageId)) {
                Log.d(TAG, "Duplicate message ${message.messageId} via $transport - ignoring")
                // The first copy may have been shown without its ack getting out (the
                // process killed after an FCM wake, no network yet): the ack is what
                // stops the backend resending, so a repeat sends it. A no-op once acked.
                reportDelivered(appContext, message.messageId, transport)
                return true
            }

            // Confirm delivery first so every path (foreground, background, silent,
            // voip_call) is acked even if display or a callback throws. The transport
            // only tells the server a notification was accepted for sending — this
            // ack is the only signal that it actually reached the device.
            reportDelivered(appContext, message.messageId, transport)

            // Broadcast message for integrations (VoIP, etc.) to intercept
            // Uses system broadcast so manifest-registered receivers work even in background
            broadcastMessage(appContext, payload)

            // Check if this is a VoIP call message — handled by VoIP SDK, skip regular notification
            val isVoipCall = message.data?.get("type") == "voip_call"

            // Show notification if not silent, not voip_call, and (not in foreground OR showNotificationInForeground is true)
            if (!message.silent && !isVoipCall) {
                val isAppInForeground = AbrovaPush.getAppState().isInForeground
                val showInForeground = (config ?: AbrovaPush.configOrNull())?.showNotificationInForeground ?: true

                if (!isAppInForeground || showInForeground) {
                    Log.d(TAG, "Showing notification (foreground=$isAppInForeground, showInForeground=$showInForeground)")
                    val helper = notificationHelperFor(appContext)
                    if (helper != null) {
                        helper.showNotification(message)
                    } else {
                        Log.w(TAG, "Notification skipped: SDK not configured")
                    }
                } else {
                    Log.d(TAG, "Skipping notification - app in foreground and showNotificationInForeground=false")
                }
            } else if (isVoipCall) {
                Log.d(TAG, "VoIP call message - skipping regular notification, handled by VoIP SDK")
            } else {
                Log.d(TAG, "Silent message - skipping notification")
            }

            // Notify callback (always, even if notification is not shown)
            callback?.onMessageReceived(message)
            return true
        }

        /** The running service's helper, or one built from the live/persisted config. */
        @Synchronized
        private fun notificationHelperFor(context: Context): NotificationHelper? {
            notificationHelper?.let { return it }
            fallbackNotificationHelper?.let { return it }
            val cfg = ackConfig(context)?.first ?: return null
            return NotificationHelper(context, cfg).also { fallbackNotificationHelper = it }
        }

        /**
         * Handle inbox_update messages from pn-protocol.
         * Creates an InboxMessage from the payload and routes it to InboxManager.
         */
        private fun handleInboxUpdate(json: JSONObject) {
            Log.d(TAG, "Handling inbox_update message")
            try {
                val messageId = json.optString("messageId", "")
                val title = json.optString("title", "")
                val body = json.optString("body", "")

                if (messageId.isEmpty()) {
                    Log.e(TAG, "inbox_update missing messageId, ignoring")
                    return
                }

                val inboxMessage = InboxMessage(
                    id = messageId,
                    content = InboxContent(
                        title = title,
                        body = body,
                        imageUrl = if (json.has("imageUrl")) json.getString("imageUrl") else null,
                        deepLink = if (json.has("deepLink")) json.getString("deepLink") else null,
                        data = null
                    ),
                    status = InboxMessageStatus.UNREAD,
                    category = if (json.has("category")) json.getString("category") else null,
                    createdAt = json.optString("createdAt", System.currentTimeMillis().toString())
                )

                AbrovaPush.getInboxManager().handleIncomingMessage(inboxMessage)
                Log.d(TAG, "inbox_update routed to InboxManager: $messageId")
            } catch (e: Exception) {
                Log.e(TAG, "Failed to handle inbox_update: ${e.message}")
            }
        }

        /**
         * Broadcast message using explicit intents for integrations to intercept.
         * Uses explicit component targeting for Android 8.0+ compatibility.
         */
        private fun broadcastMessage(context: Context, payload: String) {
            Log.d(TAG, "Broadcasting message for integrations")

            // Known receivers that handle Abrova Push messages
            // These are discovered at compile time from dependent SDKs
            val knownReceivers = listOf(
                "ir.abrova.push.voip.AbrovaPushMessageReceiver"  // VoIP SDK receiver
            )

            var sentCount = 0
            for (receiverClass in knownReceivers) {
                try {
                    // Check if the receiver class exists in the app
                    Class.forName(receiverClass)

                    val receiverIntent = Intent(ACTION_MESSAGE).apply {
                        putExtra(EXTRA_DATA, payload)
                        component = ComponentName(context.packageName, receiverClass)
                    }
                    Log.d(TAG, "Sending to receiver: $receiverClass")
                    context.sendBroadcast(receiverIntent)
                    sentCount++
                } catch (e: ClassNotFoundException) {
                    // Receiver not available (SDK not included) - skip silently
                    Log.d(TAG, "Receiver not available: $receiverClass")
                }
            }

            Log.d(TAG, "Message broadcast sent to $sentCount receivers")
        }
    }

    // Reconnect triggers, registered while the service runs. Manifest receivers
    // for SCREEN_ON / USER_PRESENT are not delivered on modern Android.
    private var screenReceiver: BroadcastReceiver? = null
    private var foregroundObserver: LifecycleEventObserver? = null

    override fun onCreate() {
        super.onCreate()
        Log.d(TAG, "====== SERVICE CREATED ======")
        Log.d(TAG, "Service instance created")
        Log.d(TAG, "=============================")
        ir.abrova.push.sdk.internal.SdkDiagnostics.attach(
            this,
            getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).getBoolean("sendDiagnostics", true)
        )
        registerWakeTriggers()
    }

    private fun registerWakeTriggers() {
        if (screenReceiver == null) {
            val receiver = object : BroadcastReceiver() {
                override fun onReceive(context: Context, intent: Intent) {
                    val reason = when (intent.action) {
                        Intent.ACTION_SCREEN_ON -> "screen on"
                        Intent.ACTION_USER_PRESENT -> "user present"
                        else -> return
                    }
                    socketManager?.onWake(reason)
                }
            }
            val filter = IntentFilter().apply {
                addAction(Intent.ACTION_SCREEN_ON)
                addAction(Intent.ACTION_USER_PRESENT)
            }
            try {
                // System broadcasts are still delivered to a non-exported receiver
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED)
                } else {
                    registerReceiver(receiver, filter)
                }
                screenReceiver = receiver
            } catch (e: Exception) {
                Log.w(TAG, "Failed to register screen receiver: ${e.message}")
            }
        }

        if (foregroundObserver == null) {
            val observer = LifecycleEventObserver { _, event ->
                if (event == Lifecycle.Event.ON_START) {
                    socketManager?.onWake("app foreground")
                }
            }
            try {
                ProcessLifecycleOwner.get().lifecycle.addObserver(observer)
                foregroundObserver = observer
            } catch (e: Exception) {
                Log.w(TAG, "Failed to observe app foreground: ${e.message}")
            }
        }
    }

    private fun unregisterWakeTriggers() {
        screenReceiver?.let {
            try {
                unregisterReceiver(it)
            } catch (e: Exception) {
                Log.w(TAG, "Failed to unregister screen receiver: ${e.message}")
            }
        }
        screenReceiver = null

        foregroundObserver?.let {
            try {
                ProcessLifecycleOwner.get().lifecycle.removeObserver(it)
            } catch (e: Exception) {
                Log.w(TAG, "Failed to remove foreground observer: ${e.message}")
            }
        }
        foregroundObserver = null
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        serviceStartCount++
        Log.d(TAG, "======================================")
        Log.d(TAG, "SERVICE onStartCommand CALLED")
        Log.d(TAG, "Service start count: $serviceStartCount")
        Log.d(TAG, "StartId: $startId")
        Log.d(TAG, "Existing socketManager: ${socketManager != null}")
        Log.d(TAG, "======================================")

        // A new process that Android started for the service alone: nothing is in memory, the app has not run
        if (Companion.config?.hasPushConfig() != true || Companion.appId == null || Companion.deviceId == null) {
            ir.abrova.push.sdk.internal.SavedConnection.restore(this)
        }

        val safeConfig = Companion.config
        val safeAppId = Companion.appId
        val safeDeviceId = Companion.deviceId

        if (safeConfig == null || safeAppId == null || safeDeviceId == null || !safeConfig.hasPushConfig()) {
            Log.e(TAG, "Service started without configuration")
            stopSelf()
            return START_NOT_STICKY
        }

        // Start foreground
        notificationHelper = NotificationHelper(this, safeConfig)
        val notification = notificationHelper!!.createServiceNotification()
        try {
            enterForeground(this, notification)
        } catch (e: IllegalStateException) {
            // Android 12+ (ForegroundServiceStartNotAllowedException) may refuse a service that Android itself started
            // again while the app is in the background. Never a crash: what waits arrives when the app is opened.
            Log.w(TAG, "Foreground start refused: ${e.message}")
            if (socketManager == null) {
                stopSelf()
                return START_NOT_STICKY
            }
        }

        // Synchronized to prevent race conditions when onStartCommand is called
        // multiple times (e.g., BootReceiver + app registration simultaneously)
        synchronized(Companion) {
            val existingManager = socketManager
            val connState = existingManager?.getConnectionState()

            // Check if the socket manager was created with different connection parameters.
            // This happens when registration completes and updates appId from apiKey.take(16)
            // to the real server-provided projectId — the existing socket is subscribed to
            // the wrong pn-protocol topic and must be replaced.
            val currentAppId = existingManager?.appId
            val currentDeviceId = existingManager?.deviceId
            val currentAppIdentifier = existingManager?.appIdentifier
            val currentSubscriptionId = existingManager?.subscriptionId
            val parametersChanged = existingManager != null && (
                currentAppId != safeAppId ||
                currentDeviceId != safeDeviceId ||
                currentAppIdentifier != (Companion.appIdentifier ?: "_default") ||
                currentSubscriptionId != Companion.subscriptionId
            )

            if (parametersChanged) {
                Log.d(TAG, "====== CONNECTION PARAMETERS CHANGED - RECREATING SOCKET MANAGER ======")
                Log.d(TAG, "AppId: $currentAppId -> $safeAppId")
                Log.d(TAG, "DeviceId: $currentDeviceId -> $safeDeviceId")
                Log.d(TAG, "AppIdentifier: $currentAppIdentifier -> ${Companion.appIdentifier ?: "_default"}")
                Log.d(TAG, "=======================================================================")
                existingManager?.disconnect()
                socketManager = null
            }

            when {
                // Already connected or connecting with correct params — nothing to do
                !parametersChanged && (
                    connState == PNSocketManager.ConnectionState.CONNECTED ||
                    connState == PNSocketManager.ConnectionState.CONNECTING
                ) -> {
                    Log.d(TAG, "Socket Manager already $connState with correct params - reusing")
                    // Just update callbacks in case they changed
                    setupCallbacks()
                    return@synchronized
                }
                // Exists but disconnected/reconnecting — nudge reconnection
                socketManager != null -> {
                    Log.d(TAG, "Socket Manager exists but $connState - reconnecting")
                    setupCallbacks()
                    socketManager?.reconnectNow()
                    return@synchronized
                }
                // First time or params changed — create new socketManager
                else -> {
                    socketManagerCreateCount++
                    Log.d(TAG, "====== CREATING NEW SOCKET MANAGER ======")
                    Log.d(TAG, "SocketManager create count: $socketManagerCreateCount")
                    Log.d(TAG, "AppId: $safeAppId")
                    Log.d(TAG, "DeviceId: $safeDeviceId")
                    Log.d(TAG, "AppIdentifier: ${Companion.appIdentifier ?: "_default"}")
                    Log.d(TAG, "=========================================")

                    socketManager = PNSocketManager(
                        this, safeConfig, safeAppId, safeDeviceId,
                        Companion.appIdentifier ?: "_default",
                        Companion.subscriptionId,
                    )
                    setupCallbacks()
                    setupNetworkMonitor()
                    socketManager?.connect()
                }
            }
        }

        return START_STICKY
    }

    private fun setupCallbacks() {
        socketManager?.setCallback(object : PNSocketManager.PNSocketManagerCallback {
            override fun onConnected() {
                Log.d(TAG, "PN Protocol connected")
                callback?.onConnectionStateChanged(true)
            }

            override fun onDisconnected() {
                Log.d(TAG, "PN Protocol disconnected")
                callback?.onConnectionStateChanged(false)
            }

            override fun onMessageReceived(channel: String, message: String) {
                handleMessage(message)
            }

            override fun onError(error: String) {
                Log.d(TAG, "PN Protocol error: $error")
                callback?.onError(error)
            }
        })

        // Set up detailed error callback for structured errors
        socketManager?.setErrorCallback(object : PNSocketManager.PNSocketErrorCallback {
            override fun onError(error: AbrovaPushError) {
                Log.d(TAG, "PN Protocol detailed error: $error")
                callback?.onDetailedError(error)
            }

            override fun onConnectionStateChanged(
                state: PNSocketManager.ConnectionState,
                retryAttempt: Int,
                nextRetryMs: Long?
            ) {
                Log.d(TAG, "Connection state changed: $state, retry: $retryAttempt, nextRetry: ${nextRetryMs}ms")
                when (state) {
                    PNSocketManager.ConnectionState.RECONNECTING -> {
                        callback?.onReconnecting(retryAttempt, nextRetryMs ?: 0L)
                    }
                    PNSocketManager.ConnectionState.CONNECTED -> {
                        callback?.onConnectionStateChanged(true)
                    }
                    PNSocketManager.ConnectionState.DISCONNECTED -> {
                        callback?.onConnectionStateChanged(false)
                    }
                    else -> {}
                }
            }
        })
    }

    private fun setupNetworkMonitor() {
        if (networkMonitor == null) {
            Log.d(TAG, "====== SETTING UP NETWORK MONITOR ======")
            networkMonitor = NetworkMonitor(this)
            networkMonitor?.setCallback(object : NetworkMonitor.NetworkCallback {
                override fun onNetworkAvailable() {
                    Log.d(TAG, "Network became available")
                    val networkType = networkMonitor?.getNetworkType() ?: "unknown"
                    callback?.onNetworkStateChanged(true, networkType)

                    // Connect now (backoff reset) instead of waiting for the
                    // next scheduled retry. No-op while connected/connecting.
                    socketManager?.onNetworkAvailable()
                }

                override fun onNetworkChanged() {
                    val networkType = networkMonitor?.getNetworkType() ?: "unknown"
                    Log.d(TAG, "Network changed ($networkType)")
                    callback?.onNetworkStateChanged(true, networkType)
                    socketManager?.onNetworkChanged()
                }

                override fun onNetworkLost() {
                    Log.d(TAG, "Network lost")
                    callback?.onNetworkStateChanged(false, "none")
                }
            })
            networkMonitor?.startMonitoring()
            Log.d(TAG, "=========================================")
        } else {
            Log.d(TAG, "Network monitor already exists - reusing")
        }
    }

    private fun handleMessage(payload: String) {
        handleIncomingPayload(this, payload, AbrovaPushTransports.TRANSPORT_PN)
    }

    override fun onDestroy() {
        Log.d(TAG, "====== SERVICE DESTROYED ======")
        Log.d(TAG, "Total service starts: $serviceStartCount")
        Log.d(TAG, "Total socketManager creates: $socketManagerCreateCount")
        Log.d(TAG, "===============================")

        unregisterWakeTriggers()

        // Stop network monitoring
        networkMonitor?.stopMonitoring()
        networkMonitor = null

        socketManager?.disconnect()
        socketManager = null
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null
}
