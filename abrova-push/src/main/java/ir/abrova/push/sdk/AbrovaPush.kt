package ir.abrova.push.sdk

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.provider.Settings
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.lifecycle.ProcessLifecycleOwner
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.LifecycleOwner
import ir.abrova.push.sdk.inapp.InAppMessage
import ir.abrova.push.sdk.inapp.InAppMessageCallback
import ir.abrova.push.sdk.inapp.InAppMessageManager
import ir.abrova.push.sdk.abtesting.ABTestingCallback
import ir.abrova.push.sdk.abtesting.ABTestingManager
import ir.abrova.push.sdk.abtesting.ABTestVariant
import ir.abrova.push.sdk.abtesting.ABTestSummary
import ir.abrova.push.sdk.abtesting.ABTestEvent
import ir.abrova.push.sdk.inbox.InboxCallback
import ir.abrova.push.sdk.inbox.InboxFilter
import ir.abrova.push.sdk.inbox.InboxManager
import ir.abrova.push.sdk.inbox.InboxMessage
import ir.abrova.push.sdk.inbox.InboxMessageStatus
import ir.abrova.push.sdk.inbox.InboxMessagesResponse
import ir.abrova.push.sdk.internal.DeferredServiceStart
import ir.abrova.push.sdk.internal.InstallId
import ir.abrova.push.sdk.internal.MqttEndpoints
import ir.abrova.push.sdk.internal.PrefsEndpointStore
import ir.abrova.push.sdk.internal.RegistrationRefreshPolicy
import ir.abrova.push.sdk.internal.SdkDiagnostics
import ir.abrova.push.sdk.internal.SdkIdentity
import ir.abrova.push.sdk.internal.UserTokenSession

/**
 * Main entry point for Abrova Push SDK
 *
 * Only apiKey is required. pn-protocol configuration is automatically
 * fetched from the server during registration.
 *
 * Usage:
 * ```kotlin
 * val config = AbrovaPushConfig(
 *     apiKey = "ab_live_your_api_key"
 * )
 *
 * AbrovaPush.init(context, config)
 * AbrovaPush.setCallback(object : AbrovaPushCallbackAdapter() {
 *     override fun onMessageReceived(message: AbrovaPushMessage) {
 *         // Handle message
 *     }
 * })
 * AbrovaPush.register()
 * ```
 */
object AbrovaPush {
    /** Version of this native SDK, e.g. "0.1.12". */
    const val SDK_VERSION: String = BuildConfig.SDK_VERSION

    private const val TAG = "AbrovaPush"
    private const val PREFS_NAME = "abrova_push_prefs"
    private const val KEY_DEVICE_ID = "device_id"
    private const val KEY_SUBSCRIPTION_ID = "subscription_id"
    private const val KEY_USER_ID = "user_id"
    private const val KEY_SERVICE_ENABLED = "service_enabled"
    private const val KEY_APP_VERSION = "app_version"
    private const val KEY_LAST_REGISTER_AT = "last_register_at"
    private const val KEY_REGISTER_FINGERPRINT = "register_fingerprint"
    private const val KEY_REGISTER_METADATA = "register_metadata"
    private const val KEY_REGISTERED_USER_ID = "registered_user_id"
    private const val KEY_TRANSPORT_FIELDS = "transport_register_fields"
    private const val KEY_NOTIFICATIONS_FIELD_REFUSED_AT = "notifications_field_refused_at"

    /** After an older server refused notificationsEnabled, try sending it again after this long. */
    private const val NOTIFICATIONS_FIELD_RETRY_MS = 24L * 60 * 60 * 1000

    /** Grace period so an explicit register() right after init() wins over auto-refresh. */
    private const val AUTO_REFRESH_DELAY_MS = 5_000L

    private const val NOTIFICATION_PERMISSION_REQUEST_CODE = 10001

    /** Back after this long away: a new session (the desktop SDK's sessionTimeout default). */
    private const val SESSION_TIMEOUT_MS = 30 * 60 * 1000L

    private var context: Context? = null
    private var config: AbrovaPushConfig? = null
    private var apiClient: ApiClient? = null
    private var callback: AbrovaPushCallback? = null
    private var deviceId: String? = null
    private var tapBeforeInit: Intent? = null
    private var subscriptionId: String? = null
    private var appId: String? = null
    private var currentUserId: String? = null
    private var notificationPermissionRequested = false
    @Volatile private var explicitRegisterRequested = false
    @Volatile private var autoRefreshScheduled = false
    @Volatile private var pendingTransportRefresh = false

    /**
     * Extension point for official add-ons (e.g. ir.abrova:abrova-push-fcm).
     * Not for app use.
     */
    @AbrovaPushInternalApi
    val internalTransports: AbrovaPushTransports
        get() = AbrovaPushTransports

    /**
     * Initialize Abrova Push SDK
     */
    fun init(context: Context, config: AbrovaPushConfig) {
        this.context = context.applicationContext
        this.config = config
        SdkDiagnostics.attach(context, config.sendDiagnostics)
        this.apiClient = ApiClient(config).also { client ->
            client.onNotificationsFieldRefused = {
                context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                    .edit().putLong(KEY_NOTIFICATIONS_FIELD_REFUSED_AT, System.currentTimeMillis()).apply()
            }
        }
        this.deviceId = getOrCreateDeviceId(context)

        // Signed user token: keep the last one next to the other credentials. A
        // provider set earlier (e.g. by a wrapper) stays when the config has none.
        UserTokenSession.attach(context)
        config.tokenProvider?.let { UserTokenSession.setProvider(it) }

        // Restore previously-issued subscriptionId so the foreground service can
        // subscribe to the new topic immediately on boot — register() will refresh it.
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        this.subscriptionId = prefs.getString(KEY_SUBSCRIPTION_ID, null)
        // Restore the userId set in a previous session so inbox queries hit the
        // right backend rows immediately on app launch (without requiring the
        // host app to call setUserId on every cold start).
        this.currentUserId = prefs.getString(KEY_USER_ID, null)

        // Use API key hash as app ID for pn-protocol topics
        this.appId = config.apiKey.take(16)

        Log.d(TAG, "AbrovaPush initialized with deviceId: $deviceId")

        // Save config for boot recovery
        saveConfig(context, config)

        // Check for app update
        checkForAppUpdate(context)

        // Keep a previously registered install fresh (app/SDK upgrades, userId, 24h)
        if (config.autoRefresh) {
            scheduleAutoRefresh(context.applicationContext)
        }

        // An add-on transport (FCM) reported new fields before init() ran in this process
        if (pendingTransportRefresh) {
            pendingTransportRefresh = false
            scheduleTransportRefresh(context.applicationContext, AUTO_REFRESH_DELAY_MS)
        }

        // setCurrentActivity() can run before init() (e.g. a cross-platform
        // plugin attaches to the activity first). A notification tap that
        // launched that activity was skipped then; handle it now so it is
        // stored for getInitialMessage() and reported as opened.
        pendingActivity?.let { handleNotificationIntent(it.intent) }
        tapBeforeInit?.let { handleNotificationIntent(it) }
        tapBeforeInit = null

        registerTapWatcher(context.applicationContext)

        // An activity shown before init(): ask now (if the app lets the SDK ask).
        pendingActivity?.let { requestNotificationPermissionIfNeeded(it) }

        // In-app "App open" / "Session start" by themselves when the app comes to the front.
        if (config.autoInAppTriggers) watchForeground()

        // First notifications on/off check of this process (later ones run when an activity resumes).
        checkNotificationPermission(context.applicationContext)
    }

    @Volatile private var foregroundWatched = false
    @Volatile private var backgroundSince = 0L
    @Volatile private var sessionStartedInProcess = false
    @Volatile private var foregroundTriggerPending = false

    /** App to the front: "App open", and "Session start" at the first one and after [SESSION_TIMEOUT_MS] away. */
    private fun watchForeground() {
        if (foregroundWatched) return
        foregroundWatched = true
        AbrovaPushExecutors.executeMain {
            ProcessLifecycleOwner.get().lifecycle.addObserver(LifecycleEventObserver { _, event ->
                when (event) {
                    Lifecycle.Event.ON_START -> onAppForeground()
                    Lifecycle.Event.ON_STOP -> backgroundSince = System.currentTimeMillis()
                    else -> {}
                }
            })
        }
    }

    private fun onAppForeground() {
        // A brand-new install has no subscription yet: the server doesn't know it, so wait for its register().
        if (subscriptionId == null) {
            foregroundTriggerPending = true
            return
        }
        foregroundTriggerPending = false
        val away = backgroundSince > 0 && System.currentTimeMillis() - backgroundSince >= SESSION_TIMEOUT_MS
        try {
            val manager = getInAppMessageManager()
            if (!sessionStartedInProcess || away) {
                sessionStartedInProcess = true
                manager.triggerOnSessionStart()
            }
            manager.triggerOnAppOpen()
        } catch (e: Exception) {
            Log.w(TAG, "In-app triggers skipped: ${e.message}")
        }
    }

    /** The first register() of a new install succeeded while the app was in front: fire what waited for it. */
    private fun runPendingForegroundTrigger() {
        if (!foregroundTriggerPending) return
        AbrovaPushExecutors.executeMain {
            if (ProcessLifecycleOwner.get().lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) onAppForeground()
        }
    }

    /**
     * Notification taps are picked up without app code, the way Firebase Messaging does it: every activity that
     * is created or resumed has its intent checked for a tap (opened receipt, onNotificationTapped,
     * getInitialMessage). A tap delivered to an activity that is already in front arrives in its onNewIntent();
     * the activity sees it when it calls setIntent(intent) there, or passes it to handleNotificationIntent().
     * The tap extra is consumed, so an intent is handled once however often it is seen.
     */
    private fun registerTapWatcher(app: Context) {
        if (tapWatcherRegistered) return
        val application = app as? android.app.Application ?: return
        tapWatcherRegistered = true
        application.registerActivityLifecycleCallbacks(object : android.app.Application.ActivityLifecycleCallbacks {
            override fun onActivityCreated(activity: Activity, savedInstanceState: android.os.Bundle?) {
                handleNotificationIntent(activity.intent)
            }
            override fun onActivityResumed(activity: Activity) {
                handleNotificationIntent(activity.intent)
                // Back from Settings (or the permission prompt): notifications may have been turned on or off.
                checkNotificationPermission(activity.applicationContext)
            }
            override fun onActivityStarted(activity: Activity) {}
            override fun onActivityPaused(activity: Activity) {}
            override fun onActivityStopped(activity: Activity) {}
            override fun onActivitySaveInstanceState(activity: Activity, outState: android.os.Bundle) {}
            override fun onActivityDestroyed(activity: Activity) {}
        })
    }

    private fun saveConfig(context: Context, config: AbrovaPushConfig) {
        // Save config on background thread to avoid ANR
        AbrovaPushExecutors.executeIO {
            context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .edit()
                .putString("apiKey", config.apiKey)
                .putString("notificationIcon", config.notificationIcon)
                .putBoolean("showServiceNotification", config.showServiceNotification)
                .putString("wrapperSdkName", config.wrapperSdkName)
                .putString("wrapperSdkVersion", config.wrapperSdkVersion)
                .putBoolean("sendDiagnostics", config.sendDiagnostics)
                // Save appIdentifier (packageName) for boot recovery
                .putString("appIdentifier", context.packageName)
                .apply()
        }
    }

    private fun saveAppId(context: Context, appId: String) {
        // Save server-provided appId for boot recovery
        AbrovaPushExecutors.executeIO {
            context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .edit()
                .putString("appId", appId)
                .apply()
        }
    }

    private fun savePNHost(context: Context, pnHost: String, pnPort: Int, pnSecure: Boolean) {
        // Save PN Protocol host for boot recovery
        AbrovaPushExecutors.executeIO {
            context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .edit()
                .putString("pnHost", pnHost)
                .putInt("pnPort", pnPort)
                .putBoolean("pnSecure", pnSecure)
                .apply()
        }
    }

    private fun saveMqttEndpoints(context: Context, endpoints: List<ir.abrova.protocol.PNEndpoint>) {
        try {
            // apply() updates the in-memory prefs at once, so the push service started
            // right after registration already sees the list.
            PrefsEndpointStore(context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE))
                .saveServerEndpoints(endpoints)
            if (endpoints.isNotEmpty()) Log.d(TAG, "Stored ${endpoints.size} PN endpoint(s)")
        } catch (e: Exception) {
            Log.w(TAG, "Failed to store PN endpoints: ${e.message}")
        }
    }

    private fun savePNToken(context: Context, pnToken: String) {
        // Save PN Protocol JWT token for boot recovery
        AbrovaPushExecutors.executeIO {
            context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .edit()
                .putString("pnToken", pnToken)
                .apply()
        }
    }

    /**
     * Set callback for push events
     */
    fun setCallback(callback: AbrovaPushCallback) {
        this.callback = callback
        AbrovaPushService.callback = callback
        actionCallbackActive = true
    }

    @Volatile private var actionCallbackActive = true

    /**
     * For frameworks such as Flutter: pass false when the app code behind the callback has stopped while the process
     * is still alive. A button press is then kept for [getInitialAction], as when the process was gone.
     * [setCallback] makes it active again.
     */
    @JvmStatic
    fun setActionCallbackActive(active: Boolean) {
        actionCallbackActive = active
    }

    /** Who to tell about a button press now; null = nobody, keep it for getInitialAction(). */
    internal fun actionCallback(): AbrovaPushCallback? = if (actionCallbackActive) AbrovaPushService.callback else null

    // ==================== Signed User Tokens ====================

    /**
     * Set, replace or remove (null) the token provider after init(). Same as
     * [AbrovaPushConfig.tokenProvider]; may be called before init().
     */
    @JvmStatic
    fun setTokenProvider(provider: PushTokenProvider?) {
        UserTokenSession.setProvider(provider)
    }

    /**
     * [setTokenProvider] for Java: [provider] is called on a background thread
     * and may block.
     */
    @JvmStatic
    fun setBlockingTokenProvider(provider: AbrovaPushBlockingTokenProvider?) {
        UserTokenSession.setBlockingProvider(provider)
    }

    /**
     * Hand the SDK a user token you fetched yourself, or null to forget it.
     * Without a token provider, call it again whenever you refresh the token.
     */
    @JvmStatic
    fun setUserToken(token: String?) {
        UserTokenSession.manager.set(token)
        Log.d(TAG, if (token.isNullOrEmpty()) "User token cleared" else "User token set (length ${token.length})")
    }

    /**
     * Listen for identity errors (see [AbrovaPushAuthError]). Called on the
     * main thread, in addition to [AbrovaPushCallback.onAuthError].
     */
    @JvmStatic
    fun setAuthErrorListener(listener: AbrovaPushAuthErrorListener?) {
        UserTokenSession.listener = listener
    }

    internal fun callbackOrNull(): AbrovaPushCallback? = callback

    /**
     * Set log level for SDK logging
     */
    fun setLogLevel(level: AbrovaPushLogLevel) {
        AbrovaPushLogger.logLevel = level
        Log.d(TAG, "Log level set to: $level")
    }

    /**
     * Request notification permission on Android 13+ (API 33+).
     * Call this from an Activity before or after register().
     * On older Android versions, this is a no-op (permission is granted at install time).
     */
    fun requestNotificationPermission(activity: Activity) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (ContextCompat.checkSelfPermission(activity, Manifest.permission.POST_NOTIFICATIONS)
                != PackageManager.PERMISSION_GRANTED
            ) {
                ActivityCompat.requestPermissions(
                    activity,
                    arrayOf(Manifest.permission.POST_NOTIFICATIONS),
                    NOTIFICATION_PERMISSION_REQUEST_CODE
                )
            }
        }
    }

    /**
     * Register device and start push service.
     *
     * If [userId] is null, the SDK falls back to the persisted userId from a
     * previous session (matches OneSignal/Airship). Pass an explicit userId
     * only when associating a new identity. Use [clearUserId] to dissociate.
     */
    fun register(userId: String? = null, metadata: Map<String, Any>? = null) {
        val ctx = context ?: throw IllegalStateException("AbrovaPush not initialized")
        val cfg = config ?: throw IllegalStateException("AbrovaPush not initialized")
        val client = apiClient ?: throw IllegalStateException("AbrovaPush not initialized")
        val devId = deviceId ?: throw IllegalStateException("Device ID not available")

        explicitRegisterRequested = true

        // Fall back to the previously-persisted userId so the host app can
        // call register() on every launch without forgetting the user identity.
        val effectiveUserId = userId ?: currentUserId

        Log.d(TAG, "Registering device: $devId, userId: $effectiveUserId" +
                if (userId == null && effectiveUserId != null) " (restored from previous session)" else "")

        // Fetch push config from server if not already fetched
        if (!cfg.hasPushConfig()) {
            Log.d(TAG, "Fetching push config from server...")
            client.fetchPushConfigAsync(object : ApiClient.ApiCallback<ApiClient.PushConfig> {
                private var reason: String? = null
                override fun onErrorReason(reason: String) { this.reason = reason }

                override fun onSuccess(pushConfig: ApiClient.PushConfig) {
                    Log.d(TAG, "Push config fetched: host=${pushConfig.host}, port=${pushConfig.port}")
                    cfg.updatePushConfig(host = pushConfig.host, port = pushConfig.port, username = pushConfig.username, password = pushConfig.password)
                    // Now proceed with registration
                    doRegister(ctx, cfg, client, devId, effectiveUserId, metadata)
                }

                override fun onError(error: String) {
                    Log.e(TAG, "Failed to fetch push config: $error")
                    callback?.onError("Failed to fetch push config: $error")
                    SdkDiagnostics.count(AbrovaPushErrorCode.CONFIGURATION_FAILED, reason)
                    callback?.onDetailedError(AbrovaPushError(AbrovaPushErrorCode.CONFIGURATION_FAILED, error))
                }
            })
        } else {
            // Push config already available, proceed with registration
            doRegister(ctx, cfg, client, devId, effectiveUserId, metadata)
        }
    }

    /**
     * @param silent true for init()-triggered auto-refresh: no callbacks, and the
     *        push service is not started (it may not be allowed from background).
     */
    private fun doRegister(
        ctx: Context,
        cfg: AbrovaPushConfig,
        client: ApiClient,
        devId: String,
        userId: String?,
        metadata: Map<String, Any>?,
        silent: Boolean = false
    ) {
        // Store userId for InboxManager
        currentUserId = userId

        // A cached user token for a different user must not go out with this request.
        userId?.let { UserTokenSession.manager.ensureSubject(it) }

        // Register with server (pass packageName as appIdentifier for per-app isolation)
        val appIdentifier = ctx.packageName

        // Auto-captured device attributes — sent as top-level fields so the
        // dashboard can offer typed segment filters (appVersion >, country =).
        val attrs = captureDeviceAttributes(ctx)

        // Fields from add-on transports (e.g. fcmToken). Empty without add-ons,
        // in which case the request is unchanged.
        val transportFields = registerFields(ctx)

        client.registerDevice(
            devId,
            userId,
            metadata,
            appIdentifier,
            appVersion = attrs.appVersion,
            appBuild = attrs.appBuild,
            osVersion = attrs.osVersion,
            deviceModel = attrs.deviceModel,
            language = attrs.language,
            country = attrs.country,
            timezone = attrs.timezone,
            installId = InstallId.get(ctx),
            extraFields = transportFields.takeIf { it.isNotEmpty() },
            callback = object : ApiClient.ApiCallback<ApiClient.RegisterResponse> {
            private var reason: String? = null
            override fun onErrorReason(reason: String) { this.reason = reason }

            override fun onSuccess(response: ApiClient.RegisterResponse) {
                Log.d(TAG, "Device registered: ${response.deviceId}, appId: ${response.appId}")

                // Update appId from server response if provided (projectId-based)
                if (!response.appId.isNullOrEmpty()) {
                    appId = response.appId
                    Log.d(TAG, "Using server-provided appId: $appId")
                    // Save appId for boot recovery
                    saveAppId(ctx, response.appId)
                }

                // Capture subscriptionId — the per-install UUID — and persist it.
                if (!response.subscriptionId.isNullOrEmpty()) {
                    subscriptionId = response.subscriptionId
                    ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                        .edit()
                        .putString(KEY_SUBSCRIPTION_ID, response.subscriptionId)
                        .apply()
                    Log.d(TAG, "Stored subscriptionId: ${response.subscriptionId}")
                    runPendingForegroundTrigger()
                }

                // Update PN Protocol config from registration response (includes JWT token and TLS setting)
                response.mqtt?.let { pnConfig ->
                    Log.d(TAG, "Updating PN config: host=${pnConfig.host}, port=${pnConfig.port}, secure=${pnConfig.secure}, hasToken=${pnConfig.token != null}")
                    cfg.updatePushConfig(pnConfig.host, pnConfig.port, pnConfig.secure, pnConfig.token)
                    // Save PN host and token for boot recovery
                    savePNHost(ctx, pnConfig.host, pnConfig.port, pnConfig.secure)
                    pnConfig.token?.let { savePNToken(ctx, it) }
                }

                // Optional failover endpoints. Absent = default endpoint only (clears any old list).
                saveMqttEndpoints(ctx, MqttEndpoints.parse(response.mqttEndpoints))

                // Create the project's notification channels now, so they show in the phone's settings.
                AbrovaPushChannels.sync(ctx, response.channels)

                // Update InboxManager with userId if it exists
                inboxManager?.setUserId(userId)

                // Remember what was registered so init() can tell when a refresh is due
                recordSuccessfulRegistration(ctx, cfg, attrs, userId, metadata, transportFields)

                if (silent) {
                    Log.d(TAG, "Registration refreshed")
                    return
                }

                callback?.onRegistered(response.deviceId)

                // Start foreground service
                startService(ctx, cfg)

                // Save state
                saveServiceState(ctx, true)
            }

            override fun onError(error: String) {
                if (silent) {
                    Log.w(TAG, "Registration refresh failed: $error")
                    return
                }
                Log.e(TAG, "Registration failed: $error")
                callback?.onError(error)
                SdkDiagnostics.count(AbrovaPushErrorCode.REGISTRATION_FAILED, reason)
                callback?.onDetailedError(AbrovaPushError(AbrovaPushErrorCode.REGISTRATION_FAILED, error))
            }
        })
    }

    /**
     * Subscribe to a topic
     */
    fun subscribeTopic(topic: String) {
        val client = apiClient ?: throw IllegalStateException("AbrovaPush not initialized")
        val devId = deviceId ?: throw IllegalStateException("Device ID not available")

        Log.d(TAG, "Subscribing to topic: $topic")

        client.subscribeTopic(devId, topic, object : ApiClient.ApiCallback<String> {
            private var reason: String? = null
            override fun onErrorReason(reason: String) { this.reason = reason }

            override fun onSuccess(response: String) {
                Log.d(TAG, "Subscribed to topic: $topic")
            }

            override fun onError(error: String) {
                Log.e(TAG, "Failed to subscribe to topic: $error")
                callback?.onError(error)
                SdkDiagnostics.count(AbrovaPushErrorCode.SUBSCRIPTION_FAILED, reason)
                callback?.onDetailedError(AbrovaPushError(AbrovaPushErrorCode.SUBSCRIPTION_FAILED, error))
            }
        })
    }

    /**
     * Unsubscribe from a topic
     */
    fun unsubscribeTopic(topic: String) {
        val client = apiClient ?: throw IllegalStateException("AbrovaPush not initialized")
        val devId = deviceId ?: throw IllegalStateException("Device ID not available")

        Log.d(TAG, "Unsubscribing from topic: $topic")

        client.unsubscribeTopic(devId, topic, object : ApiClient.ApiCallback<String> {
            private var reason: String? = null
            override fun onErrorReason(reason: String) { this.reason = reason }

            override fun onSuccess(response: String) {
                Log.d(TAG, "Unsubscribed from topic: $topic")
            }

            override fun onError(error: String) {
                Log.e(TAG, "Failed to unsubscribe from topic: $error")
                callback?.onError(error)
                SdkDiagnostics.count(AbrovaPushErrorCode.UNSUBSCRIPTION_FAILED, reason)
                callback?.onDetailedError(AbrovaPushError(AbrovaPushErrorCode.UNSUBSCRIPTION_FAILED, error))
            }
        })
    }

    /**
     * Set user ID for the current device.
     *
     * Persisted across app launches (matches OneSignal/Airship behaviour) so
     * inbox queries and any future user-scoped APIs hit the right backend rows
     * immediately on cold start. Call [clearUserId] on logout to wipe it.
     */
    fun setUserId(userId: String) {
        val ctx = context ?: throw IllegalStateException("AbrovaPush not initialized")
        val client = apiClient ?: throw IllegalStateException("AbrovaPush not initialized")
        val devId = deviceId ?: throw IllegalStateException("Device ID not available")

        Log.d(TAG, "Setting user ID: $userId")

        // Store userId locally and persist for next launch
        currentUserId = userId
        ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_USER_ID, userId)
            .apply()

        // Update InboxManager
        inboxManager?.setUserId(userId)

        // Drop a cached user token that belongs to another user; the provider is asked again.
        UserTokenSession.manager.ensureSubject(userId)

        client.setUserId(devId, userId, object : ApiClient.ApiCallback<String> {
            override fun onSuccess(response: String) {
                Log.d(TAG, "User ID set: $userId")
            }

            override fun onError(error: String) {
                Log.e(TAG, "Failed to set user ID: $error")
                callback?.onError(error)
            }
        })
    }

    /**
     * Clear user ID for the current device. Call this on logout.
     */
    fun clearUserId() {
        val ctx = context ?: throw IllegalStateException("AbrovaPush not initialized")
        val client = apiClient ?: throw IllegalStateException("AbrovaPush not initialized")
        val devId = deviceId ?: throw IllegalStateException("Device ID not available")

        Log.d(TAG, "Clearing user ID")

        // Clear userId locally and on disk
        currentUserId = null
        ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .remove(KEY_USER_ID)
            .apply()

        // Update InboxManager
        inboxManager?.setUserId(null)

        // The request still goes out with the current user token; it is forgotten
        // afterwards unless the app signed another user in meanwhile.
        val tokenMark = UserTokenSession.manager.mark()

        client.clearUserId(devId, object : ApiClient.ApiCallback<String> {
            override fun onSuccess(response: String) {
                Log.d(TAG, "User ID cleared")
                UserTokenSession.manager.clearIfUnchanged(tokenMark)
            }

            override fun onError(error: String) {
                Log.e(TAG, "Failed to clear user ID: $error")
                UserTokenSession.manager.clearIfUnchanged(tokenMark)
                callback?.onError(error)
            }
        })
    }

    /**
     * Get the currently-stored userId, if any. Survives app restarts.
     */
    fun getUserId(): String? = currentUserId

    /**
     * Get the message that launched the app (when user tapped a notification)
     */
    fun getInitialMessage(): AbrovaPushMessage? {
        val ctx = context ?: return null
        return NotificationHelper.getInitialMessage(ctx)
    }

    /**
     * Clear the initial message after handling
     */
    fun clearInitialMessage() {
        val ctx = context ?: return
        NotificationHelper.clearInitialMessage(ctx)
    }

    /**
     * Get the clicked action from a notification
     */
    fun getClickedAction(): Map<String, String?>? {
        val ctx = context ?: return null
        return NotificationHelper.getClickedAction(ctx)
    }

    /**
     * The notification button that opened the app, with its message; null when the app was not opened by a button.
     * Returned once. While a callback is set, presses arrive in [AbrovaPushCallback.onNotificationAction] instead.
     */
    fun getInitialAction(): NotificationActionEvent? {
        val ctx = context ?: return null
        return NotificationHelper.takeInitialAction(ctx)
    }

    /**
     * Inspect an Activity intent for a notification tap and, if found, fire the
     * onNotificationTapped callback, track the A/B click, and (when no live
     * callback is registered yet) store it as the initial message.
     *
     * Call this from your Activity's onCreate and onNewIntent so taps from the
     * status-bar shade — which launch the activity via PendingIntent.getActivity
     * to avoid Android 10+ background-launch restrictions — are delivered to
     * your app. The Flutter plugin invokes this automatically.
     *
     * The relevant extra is consumed so repeated calls on the same intent are
     * safe; returns true if a tap was processed.
     */
    fun handleNotificationIntent(intent: Intent?): Boolean {
        if (intent == null) return false
        if (!intent.getBooleanExtra(NotificationHelper.EXTRA_ABROVA_NOTIFICATION_TAP, false)) {
            return false
        }
        val ctx = context ?: run {
            // Android had ended the process of an app still in recent apps: the tap comes before init(), which handles it.
            tapBeforeInit = intent
            return false
        }
        // Consume so onNewIntent re-deliveries (config changes etc.) don't refire.
        intent.removeExtra(NotificationHelper.EXTRA_ABROVA_NOTIFICATION_TAP)

        // The user opened the notification: report it (off this thread, once per message).
        AbrovaPushService.reportInteraction(
            ctx,
            ApiClient.Interaction.OPENED,
            intent.getStringExtra(NotificationHelper.EXTRA_MESSAGE_ID)
        )

        val messageJson = intent.getStringExtra(NotificationHelper.EXTRA_MESSAGE_JSON)
        val abTestId = intent.getStringExtra(NotificationActionReceiver.EXTRA_AB_TEST_ID)
        val variantId = intent.getStringExtra(NotificationActionReceiver.EXTRA_VARIANT_ID)

        // Best-effort A/B click tracking (no-op if the IDs are absent).
        if (!abTestId.isNullOrBlank() && !variantId.isNullOrBlank()) {
            try {
                getABTestingManager().trackClicked(
                    testId = abTestId,
                    variantId = variantId,
                    onSuccess = { Log.d(TAG, "A/B click tracked from tap intent") },
                    onError = { err -> Log.e(TAG, "A/B click track failed: $err") }
                )
            } catch (e: Exception) {
                Log.e(TAG, "A/B click tracking threw: ${e.message}")
            }
        }

        if (messageJson.isNullOrBlank()) return true

        val message = try {
            val map = com.google.gson.Gson().fromJson(
                messageJson,
                object : com.google.gson.reflect.TypeToken<Map<String, Any?>>() {}.type
            ) as? Map<String, Any?>
            map?.let { AbrovaPushMessage.fromMap(it) }
        } catch (e: Exception) {
            Log.e(TAG, "Failed to parse tapped message JSON: ${e.message}")
            null
        } ?: return true

        val cb = callback
        if (cb != null) {
            // Deliver on the main thread for parity with the receiver path.
            android.os.Handler(android.os.Looper.getMainLooper()).post {
                cb.onNotificationTapped(message)
            }
        } else {
            // No callback yet — store so getInitialMessage() can pick it up.
            ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit()
                .putString("initial_message", messageJson)
                .apply()
        }
        return true
    }

    private fun startService(context: Context, config: AbrovaPushConfig) {
        AbrovaPushService.config = config
        AbrovaPushService.appId = appId
        AbrovaPushService.deviceId = deviceId
        AbrovaPushService.appIdentifier = context.packageName
        AbrovaPushService.subscriptionId = subscriptionId
        AbrovaPushService.callback = callback

        val intent = Intent(context, AbrovaPushService::class.java)
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
            Log.d(TAG, "Service started")
        } catch (e: IllegalStateException) {
            // Android 12+ throws ForegroundServiceStartNotAllowedException (an
            // IllegalStateException) when the app is not in the foreground, e.g.
            // registration finished while the screen was off. The device is
            // registered; only the connection has to wait.
            Log.w(TAG, "Service start refused in the background; it starts when the app is opened")
            deferServiceStart(context.applicationContext, config)
        }
    }

    /** Observer waiting for the app to come to the foreground, if a start was refused. */
    private var deferredStartObserver: LifecycleEventObserver? = null

    /** The app unregistered: a start that was waiting for the foreground must not happen. */
    private fun cancelDeferredServiceStart() {
        android.os.Handler(android.os.Looper.getMainLooper()).post {
            try {
                deferredStartObserver?.let { ProcessLifecycleOwner.get().lifecycle.removeObserver(it) }
            } catch (e: Exception) {
                Log.w(TAG, "Could not cancel the deferred service start: ${e.message}")
            }
            deferredStartObserver = null
        }
    }

    private fun deferServiceStart(appContext: Context, config: AbrovaPushConfig) {
        android.os.Handler(android.os.Looper.getMainLooper()).post {
            try {
                val lifecycle = ProcessLifecycleOwner.get().lifecycle
                deferredStartObserver?.let { lifecycle.removeObserver(it) }
                val deferred = DeferredServiceStart(
                    startedWhenRefused = lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)
                )
                val observer = object : LifecycleEventObserver {
                    override fun onStateChanged(source: LifecycleOwner, event: Lifecycle.Event) {
                        if (!deferred.shouldRetryOn(event)) return
                        lifecycle.removeObserver(this)
                        if (deferredStartObserver === this) deferredStartObserver = null
                        startService(appContext, config)
                    }
                }
                deferredStartObserver = observer
                lifecycle.addObserver(observer)
            } catch (e: Exception) {
                Log.w(TAG, "Could not defer the service start: ${e.message}")
            }
        }
    }

    /**
     * Stop push service
     */
    fun unregister() {
        val ctx = context ?: return
        cancelDeferredServiceStart()
        ctx.stopService(Intent(ctx, AbrovaPushService::class.java))
        saveServiceState(ctx, false)

        // Detach the user on the server too (as the iOS SDK does): stopping the
        // connection alone leaves the install linked to the user, so pushes to
        // that user would still target this device. Best effort: when offline,
        // the next registration detaches it (see the auto-refresh).
        val client = apiClient
        val devId = deviceId
        if (currentUserId != null && client != null && devId != null) {
            currentUserId = null
            ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .edit()
                .remove(KEY_USER_ID)
                .apply()
            inboxManager?.setUserId(null)
            // The request still carries the user's token; it is forgotten afterwards.
            val tokenMark = UserTokenSession.manager.mark()
            client.clearUserId(devId, object : ApiClient.ApiCallback<String> {
                override fun onSuccess(response: String) {
                    Log.d(TAG, "User detached on unregister")
                    UserTokenSession.manager.clearIfUnchanged(tokenMark)
                }

                override fun onError(error: String) {
                    Log.w(TAG, "Failed to detach user on unregister: $error")
                    UserTokenSession.manager.clearIfUnchanged(tokenMark)
                }
            })
        } else {
            UserTokenSession.manager.clear()
        }
        Log.d(TAG, "Service stopped")
    }

    /**
     * Check if pn-protocol is connected
     */
    fun isConnected(): Boolean {
        return AbrovaPushService.isConnected()
    }

    /**
     * Get current device ID
     */
    fun getDeviceId(): String? = deviceId

    /** Live config when init() ran in this process, else null. */
    internal fun configOrNull(): AbrovaPushConfig? = config

    /**
     * Get the per-install subscription ID issued by the server during register().
     * This is the canonical addressing key for inbox/A-B/in-app calls and the new
     * MQTT topic. Returns null until register() succeeds.
     */
    fun getSubscriptionId(): String? = subscriptionId

    @SuppressLint("HardwareIds")
    private fun getOrCreateDeviceId(context: Context): String {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        var id = prefs.getString(KEY_DEVICE_ID, null)

        if (id == null) {
            // Generate device ID using Android ID
            id = Settings.Secure.getString(context.contentResolver, Settings.Secure.ANDROID_ID)
                ?: java.util.UUID.randomUUID().toString()

            prefs.edit().putString(KEY_DEVICE_ID, id).apply()
            Log.d(TAG, "Generated new device ID: $id")
        }

        return id
    }

    private data class DeviceAttributes(
        val appVersion: String?,
        val appBuild: Long?,
        val osVersion: String?,
        val deviceModel: String?,
        val language: String?,
        val country: String?,
        val timezone: String?
    )

    /**
     * Read platform-native device attributes. Sent on every register() so
     * the dashboard can segment by app version, OS, locale, timezone, etc.
     * without customer apps having to populate metadata manually.
     */
    private fun captureDeviceAttributes(context: Context): DeviceAttributes {
        var appVersion: String? = null
        var appBuild: Long? = null
        try {
            val pi = context.packageManager.getPackageInfo(context.packageName, 0)
            appVersion = pi.versionName
            appBuild = if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.P) {
                pi.longVersionCode
            } else {
                @Suppress("DEPRECATION")
                pi.versionCode.toLong()
            }
        } catch (_: Exception) {
        }

        val locale = java.util.Locale.getDefault()

        return DeviceAttributes(
            appVersion = appVersion,
            appBuild = appBuild,
            osVersion = android.os.Build.VERSION.RELEASE,
            deviceModel = "${android.os.Build.MANUFACTURER} ${android.os.Build.MODEL}".trim(),
            language = locale.language.ifEmpty { null },
            country = locale.country.ifEmpty { null },
            timezone = java.util.TimeZone.getDefault().id
        )
    }

    private fun recordSuccessfulRegistration(
        ctx: Context,
        cfg: AbrovaPushConfig,
        attrs: DeviceAttributes,
        userId: String?,
        metadata: Map<String, Any>?,
        transportFields: Map<String, Any?>
    ) {
        val fingerprint = RegistrationRefreshPolicy.fingerprint(
            attrs.appVersion, attrs.appBuild, SdkIdentity.from(cfg), userId
        )
        // Persist an explicitly registered userId so later launches keep it (see register()).
        if (userId != null) {
            ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .edit()
                .putString(KEY_USER_ID, userId)
                .apply()
        }
        val metadataJson = metadata?.let {
            try { com.google.gson.Gson().toJson(it) } catch (_: Exception) { null }
        }
        AbrovaPushExecutors.executeIO {
            ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .edit()
                .putLong(KEY_LAST_REGISTER_AT, System.currentTimeMillis())
                .putString(KEY_REGISTER_FINGERPRINT, fingerprint)
                .putString(KEY_REGISTER_METADATA, metadataJson)
                .putString(KEY_REGISTERED_USER_ID, userId)
                .putString(KEY_TRANSPORT_FIELDS, transportFieldsJson(transportFields))
                .apply()
        }
    }

    /**
     * OneSignal-style "on session" refresh. Runs off the main thread after a short
     * grace period; skipped if the app calls register() itself in the meantime.
     * Never throws, never prompts, never starts the push service.
     */
    private fun scheduleAutoRefresh(ctx: Context) {
        if (autoRefreshScheduled) return
        autoRefreshScheduled = true
        try {
            AbrovaPushExecutors.scheduleBackground(AUTO_REFRESH_DELAY_MS) {
                try {
                    runAutoRefresh(ctx)
                } catch (e: Exception) {
                    Log.w(TAG, "Auto-refresh skipped: ${e.message}")
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "Auto-refresh not scheduled: ${e.message}")
        }
    }

    private fun runAutoRefresh(ctx: Context) {
        if (explicitRegisterRequested) {
            Log.d(TAG, "Auto-refresh skipped: register() called by app")
            return
        }
        val cfg = config ?: return
        val client = apiClient ?: return
        val devId = deviceId ?: return

        val prefs = ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val lastAt = prefs.getLong(KEY_LAST_REGISTER_AT, 0L)
        val hasRegisteredBefore = prefs.getBoolean(KEY_SERVICE_ENABLED, false) &&
            (lastAt > 0L || prefs.getString(KEY_SUBSCRIPTION_ID, null) != null)

        val attrs = captureDeviceAttributes(ctx)
        val userId = currentUserId
        val reason = RegistrationRefreshPolicy.decide(
            hasRegisteredBefore = hasRegisteredBefore,
            lastRegisteredAtMs = lastAt,
            nowMs = System.currentTimeMillis(),
            storedFingerprint = prefs.getString(KEY_REGISTER_FINGERPRINT, null),
            currentFingerprint = RegistrationRefreshPolicy.fingerprint(
                attrs.appVersion, attrs.appBuild, SdkIdentity.from(cfg), userId
            )
        )
        if (reason == null) {
            Log.d(TAG, "Auto-refresh not needed")
            return
        }

        val metadata = storedMetadata(prefs)

        // The server treats a missing userId as "keep existing", so a register
        // with userId=null cannot detach a logged-out user. If the last register
        // carried a userId and the app has since cleared it (and that DELETE may
        // have failed, e.g. offline), detach explicitly before refreshing.
        val detachUser = userId == null && prefs.getString(KEY_REGISTERED_USER_ID, null) != null

        Log.d(TAG, "Auto-refreshing registration ($reason)")
        AbrovaPushExecutors.executeMain {
            // Re-check: the app may have called register() while we were deciding.
            if (explicitRegisterRequested) return@executeMain
            if (detachUser && currentUserId == null) {
                client.clearUserId(devId, object : ApiClient.ApiCallback<String> {
                    override fun onSuccess(response: String) { Log.d(TAG, "Stale user detached") }
                    override fun onError(error: String) { Log.w(TAG, "Detach user failed: $error") }
                })
            }
            doRegister(ctx, cfg, client, devId, userId, metadata, silent = true)
        }
    }

    private fun storedMetadata(prefs: android.content.SharedPreferences): Map<String, Any>? {
        return prefs.getString(KEY_REGISTER_METADATA, null)?.let {
            try {
                com.google.gson.Gson().fromJson<Map<String, Any>>(
                    it, object : com.google.gson.reflect.TypeToken<Map<String, Any>>() {}.type
                )
            } catch (_: Exception) { null }
        }
    }

    private fun transportFieldsJson(fields: Map<String, Any?>): String =
        com.google.gson.GsonBuilder().serializeNulls().create().toJson(fields)

    /**
     * Called by an add-on transport when its register fields changed (e.g. new
     * FCM token). Re-registers silently, off the main thread, only for installs
     * that registered before — a first register() already includes the fields.
     */
    internal fun refreshTransportRegistration(ctx: Context) {
        if (config == null) {
            // init() has not run in this process yet; refresh right after it does.
            pendingTransportRefresh = true
            return
        }
        scheduleTransportRefresh(ctx, 0L)
    }

    private fun scheduleTransportRefresh(ctx: Context, delayMs: Long) {
        try {
            AbrovaPushExecutors.scheduleBackground(delayMs) {
                try {
                    runTransportRefresh(ctx)
                } catch (e: Exception) {
                    Log.w(TAG, "Transport refresh skipped: ${e.message}")
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "Transport refresh not scheduled: ${e.message}")
        }
    }

    @OptIn(AbrovaPushInternalApi::class)
    private fun runTransportRefresh(ctx: Context) {
        val cfg = config ?: return
        val client = apiClient ?: return
        val devId = deviceId ?: return

        val prefs = ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val hasRegisteredBefore = prefs.getBoolean(KEY_SERVICE_ENABLED, false) &&
            (prefs.getLong(KEY_LAST_REGISTER_AT, 0L) > 0L || prefs.getString(KEY_SUBSCRIPTION_ID, null) != null)
        if (!hasRegisteredBefore) {
            Log.d(TAG, "Transport refresh skipped: device not registered yet")
            return
        }

        val current = transportFieldsJson(registerFields(ctx))
        val lastSent = prefs.getString(KEY_TRANSPORT_FIELDS, null) ?: transportFieldsJson(emptyMap())
        if (current == lastSent) {
            Log.d(TAG, "Transport refresh not needed")
            return
        }

        val metadata = storedMetadata(prefs)
        Log.d(TAG, "Refreshing registration (transport fields changed)")
        AbrovaPushExecutors.executeMain {
            doRegister(ctx, cfg, client, devId, currentUserId, metadata, silent = true)
        }
    }

    private fun saveServiceState(context: Context, enabled: Boolean) {
        // Save state on background thread to avoid ANR
        AbrovaPushExecutors.executeIO {
            context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .edit()
                .putBoolean(KEY_SERVICE_ENABLED, enabled)
                .apply()
        }
    }

    private fun checkForAppUpdate(context: Context) {
        try {
            val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            val savedVersion = prefs.getString(KEY_APP_VERSION, null)
            val currentVersion = context.packageManager
                .getPackageInfo(context.packageName, 0)
                .versionName ?: "unknown"

            if (savedVersion != null && savedVersion != currentVersion) {
                Log.d(TAG, "App updated from $savedVersion to $currentVersion")
                callback?.onAppUpdated(savedVersion, currentVersion, true)
            }

            // Save current version on background thread to avoid ANR
            AbrovaPushExecutors.executeIO {
                prefs.edit().putString(KEY_APP_VERSION, currentVersion).apply()
            }
        } catch (e: Exception) {
            Log.e(TAG, "Failed to check app version: ${e.message}")
        }
    }

    // ==================== Service Notification ====================

    /**
     * Check if the service notification is currently hidden.
     * Returns true if the user has disabled the notification channel.
     */
    @JvmStatic
    fun isServiceNotificationHidden(): Boolean {
        val ctx = context ?: return false
        return !NotificationHelper.isServiceChannelEnabled(ctx)
    }

    /**
     * Open system settings for the service notification channel.
     * The user can toggle the channel off to hide the notification
     * while keeping the push service alive.
     * Only works on Android 8.0+ (API 26+).
     */
    @JvmStatic
    fun openServiceNotificationSettings() {
        val ctx = context ?: return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val intent = Intent(Settings.ACTION_CHANNEL_NOTIFICATION_SETTINGS).apply {
                putExtra(Settings.EXTRA_APP_PACKAGE, ctx.packageName)
                putExtra(Settings.EXTRA_CHANNEL_ID, NotificationHelper.getServiceChannelId())
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            ctx.startActivity(intent)
            Log.d(TAG, "Opened service notification channel settings")
        } else {
            Log.d(TAG, "Channel settings not available below Android 8.0")
        }
    }

    // ==================== Analytics ====================

    /**
     * Set the analytics handler to receive SDK events.
     * Automatically enables analytics tracking.
     *
     * @param handler The callback to receive analytics events
     */
    @JvmStatic
    fun setAnalyticsHandler(handler: AbrovaPushAnalyticsCallback?) {
        AbrovaPushAnalytics.setHandler(handler)
    }

    /**
     * Enable analytics tracking.
     * Note: You must also set a handler with setAnalyticsHandler() to receive events.
     */
    @JvmStatic
    fun enableAnalytics() {
        AbrovaPushAnalytics.enable()
    }

    /**
     * Disable analytics tracking.
     */
    @JvmStatic
    fun disableAnalytics() {
        AbrovaPushAnalytics.disable()
    }

    /**
     * Check if analytics is currently enabled.
     */
    @JvmStatic
    fun isAnalyticsEnabled(): Boolean = AbrovaPushAnalytics.isEnabled()

    // ==================== Log Level ====================

    /**
     * Get current log level
     */
    @JvmStatic
    fun getLogLevel(): AbrovaPushLogLevel = AbrovaPushLogger.logLevel

    // ==================== Badge Management ====================

    private const val KEY_BADGE_COUNT = "badge_count"

    /**
     * Get current badge count
     */
    @JvmStatic
    fun getBadgeCount(): Int {
        val ctx = context ?: return 0
        return ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getInt(KEY_BADGE_COUNT, 0)
    }

    /**
     * Set badge count
     * Note: On Android, this updates the app icon badge if supported by the launcher.
     */
    @JvmStatic
    fun setBadgeCount(count: Int) {
        val ctx = context ?: return
        val newCount = maxOf(0, count)

        // Save to preferences
        AbrovaPushExecutors.executeIO {
            ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .edit()
                .putInt(KEY_BADGE_COUNT, newCount)
                .apply()
        }

        // Update launcher badge if supported
        updateLauncherBadge(ctx, newCount)
        Log.d(TAG, "Badge count set to: $newCount")
    }

    /**
     * Clear badge (set to 0)
     */
    @JvmStatic
    fun clearBadge() {
        setBadgeCount(0)
    }

    /**
     * Increment badge count by a value
     */
    @JvmStatic
    fun incrementBadge(by: Int = 1) {
        setBadgeCount(getBadgeCount() + by)
    }

    /**
     * Decrement badge count by a value (minimum 0)
     */
    @JvmStatic
    fun decrementBadge(by: Int = 1) {
        setBadgeCount(getBadgeCount() - by)
    }

    private fun updateLauncherBadge(context: Context, count: Int) {
        try {
            // Use ShortcutBadger library pattern for broad launcher support
            // Most launchers on Android 8+ support badge counts via notification channels
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                // For Android 8+, badge is usually controlled by notification channel
                // The NotificationHelper should handle this
                Log.d(TAG, "Badge update: $count (handled by notification channel)")
            }
        } catch (e: Exception) {
            Log.w(TAG, "Failed to update launcher badge: ${e.message}")
        }
    }

    // ==================== State Getters ====================

    private var networkMonitor: NetworkMonitor? = null

    /**
     * Get current network state
     */
    @JvmStatic
    fun getNetworkState(): NetworkState {
        val ctx = context ?: return NetworkState(
            isAvailable = false,
            networkType = NetworkType.UNKNOWN
        )

        if (networkMonitor == null) {
            networkMonitor = NetworkMonitor(ctx)
        }

        val monitor = networkMonitor!!
        return NetworkState(
            isAvailable = monitor.isNetworkAvailable(),
            networkType = NetworkType.fromString(monitor.getNetworkType())
        )
    }

    /**
     * Get current app state (foreground/background)
     */
    @JvmStatic
    fun getAppState(): AppState {
        val isInForeground = try {
            ProcessLifecycleOwner.get().lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)
        } catch (e: Exception) {
            Log.w(TAG, "Failed to get app state: ${e.message}")
            false
        }

        return AppState(
            isInForeground = isInForeground,
            currentActivity = pendingActivity?.javaClass?.simpleName
        )
    }

    /**
     * Check if the app is currently in foreground
     */
    @JvmStatic
    fun isInForeground(): Boolean = getAppState().isInForeground

    // ==================== In-App Messages ====================

    private var inAppMessageManager: InAppMessageManager? = null
    // Store the activity until InAppMessageManager is created
    private var pendingActivity: Activity? = null
    /** Set once the activity lifecycle watcher for notification taps is registered (see registerTapWatcher). */
    private var tapWatcherRegistered = false

    /**
     * Get the in-app message manager instance
     */
    fun getInAppMessageManager(): InAppMessageManager {
        val ctx = context ?: throw IllegalStateException("AbrovaPush not initialized")
        val client = apiClient ?: throw IllegalStateException("AbrovaPush not initialized")
        val app = appId ?: throw IllegalStateException("AbrovaPush not initialized")
        val dev = deviceId ?: throw IllegalStateException("Device ID not available")

        if (inAppMessageManager == null) {
            inAppMessageManager = InAppMessageManager.getInstance(ctx, client, app, dev)
            // Apply any pending activity that was set before the manager was created
            pendingActivity?.let {
                inAppMessageManager?.setCurrentActivity(it)
                Log.d(TAG, "Applied pending activity to InAppMessageManager")
            }
        }
        return inAppMessageManager!!
    }

    /**
     * Set the current activity for in-app message display and permission requests.
     * Call this in your Activity's onResume()
     */
    fun setCurrentActivity(activity: Activity?) {
        // Always store the activity in case InAppMessageManager is created later
        pendingActivity = activity
        inAppMessageManager?.setCurrentActivity(activity)

        // Request notification permission when activity becomes available
        if (activity != null) {
            requestNotificationPermissionIfNeeded(activity)
            // Pick up any tap that launched (or re-entered) the activity.
            handleNotificationIntent(activity.intent)
        }
    }

    /**
     * Check if notification permission is granted (Android 13+).
     * On older versions, always returns true.
     */
    @JvmStatic
    fun hasNotificationPermission(): Boolean {
        val ctx = context ?: return false
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            ContextCompat.checkSelfPermission(ctx, Manifest.permission.POST_NOTIFICATIONS) ==
                PackageManager.PERMISSION_GRANTED
        } else {
            true
        }
    }

    // ==================== Notifications turned off ====================

    @Volatile private var lastNotificationsEnabled: Boolean? = null
    @Volatile private var notificationPermissionListener: ((Boolean) -> Unit)? = null

    /**
     * Whether this phone shows the app's notifications. False when the user blocked them (Android 13+ "Don't
     * allow", or Settings › Apps › Notifications on any version), or before they answered the Android 13+
     * prompt. Pushes still arrive then, but the phone does not show them. Abrova also tells the server, so the
     * Console shows these devices and why their messages were not seen.
     */
    @JvmStatic
    fun areNotificationsEnabled(): Boolean {
        val ctx = context ?: return false
        return notificationsEnabled(ctx)
    }

    private fun notificationsEnabled(ctx: Context): Boolean = try {
        androidx.core.app.NotificationManagerCompat.from(ctx).areNotificationsEnabled()
    } catch (_: Exception) {
        true
    }

    /**
     * Called on the main thread when notifications are turned on or off (checked at init and each time an
     * activity of the app comes to the front, e.g. back from Settings). Show your own "Turn on notifications"
     * hint here and call [openNotificationSettings] from it. Null removes the listener.
     */
    @JvmStatic
    fun setNotificationPermissionListener(listener: ((enabled: Boolean) -> Unit)?) {
        notificationPermissionListener = listener
    }

    /**
     * Opens this app's notification settings, where the user can turn notifications back on (an app can't do
     * it itself). Falls back to the app's details page. Returns false if no settings page could be opened.
     */
    @JvmStatic
    fun openNotificationSettings(): Boolean {
        val ctx = context ?: return false
        val intents = buildList {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                add(android.content.Intent(android.provider.Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                    .putExtra(android.provider.Settings.EXTRA_APP_PACKAGE, ctx.packageName))
            }
            add(android.content.Intent(android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS)
                .setData(android.net.Uri.fromParts("package", ctx.packageName, null)))
        }
        for (intent in intents) {
            try {
                ctx.startActivity(intent.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK))
                return true
            } catch (_: Exception) {
            }
        }
        return false
    }

    /** Tells the listener and the server when notifications were turned on or off since the last check. */
    private fun checkNotificationPermission(ctx: Context) {
        val now = notificationsEnabled(ctx)
        val before = lastNotificationsEnabled
        if (before == now) return
        lastNotificationsEnabled = now
        notificationPermissionListener?.let { listener ->
            AbrovaPushExecutors.executeMain { listener(now) }
        }
        if (before != null) {
            Log.d(TAG, "Notifications ${if (now) "turned on" else "turned off"}")
            refreshTransportRegistration(ctx)
        } else if (config != null) {
            // First check of this process. Turning notifications off in Settings kills the app, so the change
            // usually shows up here: compare with what the server was last told (no request when it's the same),
            // after a short wait so a register() the app makes at start goes first.
            scheduleTransportRefresh(ctx, AUTO_REFRESH_DELAY_MS)
        }
    }

    /**
     * Extra register fields: the add-on transports' (e.g. fcmToken) and whether notifications are shown. A
     * change in any of them re-registers silently (see runTransportRefresh).
     */
    @OptIn(AbrovaPushInternalApi::class)
    private fun registerFields(ctx: Context): Map<String, Any?> {
        val fields = LinkedHashMap(AbrovaPushTransports.collectRegisterFields(ctx))
        val refusedAt = ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getLong(KEY_NOTIFICATIONS_FIELD_REFUSED_AT, 0L)
        if (refusedAt == 0L || System.currentTimeMillis() - refusedAt !in 0 until NOTIFICATIONS_FIELD_RETRY_MS) {
            fields[ApiClient.NOTIFICATIONS_ENABLED_FIELD] = notificationsEnabled(ctx)
        }
        return fields
    }

    private fun requestNotificationPermissionIfNeeded(activity: Activity) {
        // Not before init() (a cross-platform plugin attaches to the activity first: the app's setting isn't known
        // yet; init() asks then), and never when the app asks itself (askNotificationPermission = false).
        val cfg = config ?: return
        if (!cfg.askNotificationPermission) return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && !notificationPermissionRequested) {
            if (ContextCompat.checkSelfPermission(activity, Manifest.permission.POST_NOTIFICATIONS) !=
                PackageManager.PERMISSION_GRANTED
            ) {
                Log.d(TAG, "Requesting POST_NOTIFICATIONS permission")
                notificationPermissionRequested = true
                ActivityCompat.requestPermissions(
                    activity,
                    arrayOf(Manifest.permission.POST_NOTIFICATIONS),
                    NOTIFICATION_PERMISSION_REQUEST_CODE
                )
            }
        }
    }

    /**
     * Handle notification permission result.
     * Call this from your Activity's onRequestPermissionsResult().
     *
     * @return true if this was a notification permission request handled by the SDK
     */
    @JvmStatic
    fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray): Boolean {
        if (requestCode == NOTIFICATION_PERMISSION_REQUEST_CODE) {
            val granted = grantResults.isNotEmpty() && grantResults[0] == PackageManager.PERMISSION_GRANTED
            Log.d(TAG, "Notification permission ${if (granted) "granted" else "denied"}")
            context?.let { checkNotificationPermission(it) }
            return true
        }
        return false
    }

    /**
     * Set callback for in-app message events
     */
    fun setInAppMessageCallback(callback: InAppMessageCallback?) {
        getInAppMessageManager().setCallback(callback)
    }

    /**
     * Fetch in-app messages from server
     */
    fun fetchInAppMessages(onComplete: ((List<InAppMessage>) -> Unit)? = null) {
        getInAppMessageManager().fetchMessages(onComplete)
    }

    /**
     * Trigger in-app messages for app open
     * Call this when your app becomes active
     */
    fun triggerInAppOnAppOpen() {
        try {
            getInAppMessageManager().triggerOnAppOpen()
        } catch (e: Exception) {
            Log.w(TAG, "InAppMessageManager not initialized: ${e.message}")
        }
    }

    /**
     * Trigger in-app messages for a custom event
     */
    fun triggerInAppEvent(eventName: String, properties: Map<String, Any>? = null) {
        try {
            getInAppMessageManager().triggerEvent(eventName, properties)
        } catch (e: Exception) {
            Log.w(TAG, "InAppMessageManager not initialized: ${e.message}")
        }
    }

    /**
     * Trigger in-app messages for session start
     */
    fun triggerInAppOnSessionStart() {
        try {
            getInAppMessageManager().triggerOnSessionStart()
        } catch (e: Exception) {
            Log.w(TAG, "InAppMessageManager not initialized: ${e.message}")
        }
    }

    /**
     * Show a specific in-app message by ID
     */
    fun showInAppMessage(messageId: String) {
        try {
            getInAppMessageManager().showMessage(messageId)
        } catch (e: Exception) {
            Log.w(TAG, "InAppMessageManager not initialized: ${e.message}")
        }
    }

    /**
     * Dismiss the currently displayed in-app message
     */
    fun dismissInAppMessage() {
        inAppMessageManager?.dismissCurrentMessage()
    }

    // ==================== Inbox ====================

    private var inboxManager: InboxManager? = null

    /**
     * Get the inbox manager instance
     */
    fun getInboxManager(): InboxManager {
        val ctx = context ?: throw IllegalStateException("AbrovaPush not initialized")
        val cfg = config ?: throw IllegalStateException("AbrovaPush not initialized")
        val dev = deviceId ?: throw IllegalStateException("Device ID not available")

        if (inboxManager == null) {
            inboxManager = InboxManager.getInstance(ctx, cfg, dev, currentUserId)
        }
        return inboxManager!!
    }

    /**
     * Set callback for inbox events
     */
    fun setInboxCallback(callback: InboxCallback?) {
        getInboxManager().setCallback(callback)
    }

    /**
     * Get inbox messages
     */
    fun getInboxMessages(
        filter: InboxFilter = InboxFilter(),
        onSuccess: (InboxMessagesResponse) -> Unit,
        onError: (String) -> Unit
    ) {
        getInboxManager().getMessages(filter, onSuccess, onError)
    }

    /**
     * Get a single inbox message
     */
    fun getInboxMessage(
        messageId: String,
        onSuccess: (InboxMessage) -> Unit,
        onError: (String) -> Unit
    ) {
        getInboxManager().getMessage(messageId, onSuccess, onError)
    }

    /**
     * Mark an inbox message as read
     */
    fun markInboxMessageAsRead(
        messageId: String,
        onSuccess: (() -> Unit)? = null,
        onError: ((String) -> Unit)? = null
    ) {
        getInboxManager().markAsRead(messageId, onSuccess, onError)
    }

    /**
     * Archive an inbox message
     */
    fun archiveInboxMessage(
        messageId: String,
        onSuccess: (() -> Unit)? = null,
        onError: ((String) -> Unit)? = null
    ) {
        getInboxManager().archiveMessage(messageId, onSuccess, onError)
    }

    /**
     * Delete an inbox message
     */
    fun deleteInboxMessage(
        messageId: String,
        onSuccess: (() -> Unit)? = null,
        onError: ((String) -> Unit)? = null
    ) {
        getInboxManager().deleteMessage(messageId, onSuccess, onError)
    }

    /**
     * Mark multiple inbox messages
     */
    fun markMultipleInboxMessages(
        messageIds: List<String>,
        status: InboxMessageStatus,
        onSuccess: (() -> Unit)? = null,
        onError: ((String) -> Unit)? = null
    ) {
        getInboxManager().markMultiple(messageIds, status, onSuccess, onError)
    }

    /**
     * Mark all inbox messages as read
     */
    fun markAllInboxMessagesAsRead(
        onSuccess: (() -> Unit)? = null,
        onError: ((String) -> Unit)? = null
    ) {
        getInboxManager().markAllAsRead(onSuccess, onError)
    }

    /**
     * Get unread inbox count (from cache)
     */
    fun getInboxUnreadCount(): Int {
        return try {
            getInboxManager().getUnreadCount()
        } catch (e: Exception) {
            0
        }
    }

    /**
     * Fetch unread inbox count from server
     */
    fun fetchInboxUnreadCount(
        onSuccess: (Int) -> Unit,
        onError: ((String) -> Unit)? = null
    ) {
        getInboxManager().fetchUnreadCount(onSuccess, onError)
    }

    /**
     * Get cached inbox messages without network call
     */
    fun getCachedInboxMessages(): List<InboxMessage> {
        return try {
            getInboxManager().getCachedMessages()
        } catch (e: Exception) {
            emptyList()
        }
    }

    /**
     * Clear inbox cache
     */
    fun clearInboxCache() {
        try {
            getInboxManager().clearCache()
        } catch (e: Exception) {
            Log.w(TAG, "Failed to clear inbox cache: ${e.message}")
        }
    }

    // ==================== A/B Testing ====================

    private var abTestingManager: ABTestingManager? = null

    /**
     * Get the A/B testing manager instance
     */
    fun getABTestingManager(): ABTestingManager {
        val ctx = context ?: throw IllegalStateException("AbrovaPush not initialized")
        val client = apiClient ?: throw IllegalStateException("AbrovaPush not initialized")
        val dev = deviceId ?: throw IllegalStateException("Device ID not available")

        if (abTestingManager == null) {
            abTestingManager = ABTestingManager.getInstance(ctx, client, dev)
        }
        return abTestingManager!!
    }

    /**
     * Set callback for A/B testing events
     */
    fun setABTestingCallback(callback: ABTestingCallback?) {
        getABTestingManager().setCallback(callback)
    }

    /**
     * Get all active A/B tests for the app
     */
    fun getActiveABTests(
        onSuccess: (List<ABTestSummary>) -> Unit,
        onError: ((String) -> Unit)? = null
    ) {
        getABTestingManager().getActiveTests(onSuccess, onError)
    }

    /**
     * Get variant assignment for a specific test
     */
    fun getABTestVariant(
        testId: String,
        forceRefresh: Boolean = false,
        onSuccess: (ABTestVariant) -> Unit,
        onError: ((String) -> Unit)? = null
    ) {
        getABTestingManager().getVariant(testId, forceRefresh, onSuccess, onError)
    }

    /**
     * Get cached variant for a test (no network call)
     */
    fun getCachedABTestVariant(testId: String): ABTestVariant? {
        return try {
            getABTestingManager().getCachedVariant(testId)
        } catch (e: Exception) {
            null
        }
    }

    /**
     * Track A/B test impression (variant shown to user)
     */
    fun trackABTestImpression(
        testId: String,
        variantId: String,
        onSuccess: (() -> Unit)? = null,
        onError: ((String) -> Unit)? = null
    ) {
        getABTestingManager().trackImpression(testId, variantId, onSuccess, onError)
    }

    /**
     * Track A/B test opened (user viewed content)
     */
    fun trackABTestOpened(
        testId: String,
        variantId: String,
        onSuccess: (() -> Unit)? = null,
        onError: ((String) -> Unit)? = null
    ) {
        getABTestingManager().trackOpened(testId, variantId, onSuccess, onError)
    }

    /**
     * Track A/B test clicked (user clicked CTA)
     */
    fun trackABTestClicked(
        testId: String,
        variantId: String,
        onSuccess: (() -> Unit)? = null,
        onError: ((String) -> Unit)? = null
    ) {
        getABTestingManager().trackClicked(testId, variantId, onSuccess, onError)
    }

    /**
     * Convenience method to track display of variant (impression + opened)
     */
    fun trackABTestDisplay(
        variant: ABTestVariant,
        onSuccess: (() -> Unit)? = null,
        onError: ((String) -> Unit)? = null
    ) {
        getABTestingManager().trackDisplay(variant, onSuccess, onError)
    }

    /**
     * Track A/B test conversion (user completed desired action like purchase, signup, etc.)
     */
    fun trackABTestConverted(
        testId: String,
        variantId: String,
        onSuccess: (() -> Unit)? = null,
        onError: ((String) -> Unit)? = null
    ) {
        getABTestingManager().trackConverted(testId, variantId, onSuccess, onError)
    }

    /**
     * Track A/B test conversion using cached variant (convenience method)
     */
    fun trackABTestConversion(
        testId: String,
        onSuccess: (() -> Unit)? = null,
        onError: ((String) -> Unit)? = null
    ) {
        getABTestingManager().trackConversion(testId, onSuccess, onError)
    }

    /**
     * Check if device is in control group for a test
     */
    fun isInControlGroup(testId: String): Boolean {
        return try {
            getABTestingManager().isInControlGroup(testId)
        } catch (e: Exception) {
            Log.w(TAG, "Failed to check control group: ${e.message}")
            false
        }
    }

    /**
     * Clear A/B testing cache
     */
    fun clearABTestingCache() {
        try {
            getABTestingManager().clearCache()
        } catch (e: Exception) {
            Log.w(TAG, "Failed to clear A/B testing cache: ${e.message}")
        }
    }
}
