package ir.abrova.push.sdk

import android.app.Application
import android.app.Service
import android.content.Context
import android.content.Intent
import io.mockk.Runs
import io.mockk.every
import io.mockk.just
import io.mockk.mockkConstructor
import io.mockk.unmockkAll
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ServiceController

/**
 * Push comes back by itself: after Android stopped the app's process (the system starts the service again in a new
 * process, where nothing is in memory), after an update of the app, and after a restart of the phone.
 */
@RunWith(RobolectricTestRunner::class)
class ServiceRestartTest {
    private lateinit var context: Application

    @Before
    fun setUp() {
        context = RuntimeEnvironment.getApplication()
        // The connection itself is not under test
        mockkConstructor(PNSocketManager::class, NetworkMonitor::class)
        every { anyConstructed<PNSocketManager>().connect() } just Runs
        every { anyConstructed<PNSocketManager>().disconnect() } just Runs
        every { anyConstructed<PNSocketManager>().setCallback(any()) } just Runs
        every { anyConstructed<PNSocketManager>().setErrorCallback(any()) } just Runs
        every { anyConstructed<NetworkMonitor>().startMonitoring() } just Runs
        every { anyConstructed<NetworkMonitor>().stopMonitoring() } just Runs
        newProcess()
        prefs().edit().clear().commit()
    }

    @After
    fun tearDown() {
        services.forEach { it.destroy() }
        unmockkAll()
        newProcess()
        prefs().edit().clear().commit()
    }

    private fun prefs() = context.getSharedPreferences("abrova_push_prefs", Context.MODE_PRIVATE)

    /** What a new process has in memory: nothing. */
    private fun newProcess() {
        AbrovaPushService.config = null
        AbrovaPushService.appId = null
        AbrovaPushService.deviceId = null
        AbrovaPushService.appIdentifier = null
        AbrovaPushService.subscriptionId = null
    }

    private fun registered() {
        prefs().edit()
            .putString("apiKey", "ab_live_test")
            .putString("device_id", "device-1")
            .putString("appId", "project-1")
            .putString("appIdentifier", context.packageName)
            .putString("subscription_id", "sub-1")
            .putString("pnHost", "pn.example")
            .putInt("pnPort", 9443)
            .putBoolean("pnSecure", true)
            .putString("pnToken", "token-1")
            .putBoolean("service_enabled", true)
            .commit()
    }

    private val services = mutableListOf<ServiceController<AbrovaPushService>>()

    private fun service(): AbrovaPushService =
        Robolectric.buildService(AbrovaPushService::class.java).create().also { services.add(it) }.get()

    private fun startedService(): Intent? = shadowOf(context).nextStartedService

    // --- the process died, Android starts the service again

    @Test
    fun `the service the system starts again restores the saved connection and stays`() {
        registered()
        val service = service()

        val result = service.onStartCommand(null, 0, 1)

        assertEquals(Service.START_STICKY, result)
        assertFalse("it stopped itself", shadowOf(service).isStoppedBySelf)
        val config = AbrovaPushService.config
        assertNotNull(config)
        assertEquals("ab_live_test", config!!.apiKey)
        assertEquals("pn.example", config.pushHost)
        assertEquals(9443, config.pushPort)
        assertTrue(config.pushSecure)
        assertEquals("token-1", config.pnToken)
        assertEquals("project-1", AbrovaPushService.appId)
        assertEquals("device-1", AbrovaPushService.deviceId)
        assertEquals("sub-1", AbrovaPushService.subscriptionId)
    }

    @Test
    fun `without a saved registration it stops`() {
        val service = service()
        assertEquals(Service.START_NOT_STICKY, service.onStartCommand(null, 0, 1))
        assertTrue(shadowOf(service).isStoppedBySelf)
    }

    @Test
    fun `after unregister it stops`() {
        registered()
        prefs().edit().putBoolean("service_enabled", false).commit()
        val service = service()
        assertEquals(Service.START_NOT_STICKY, service.onStartCommand(null, 0, 1))
        assertTrue(shadowOf(service).isStoppedBySelf)
        assertNull(AbrovaPushService.config)
    }

    @Test
    fun `what the app set in this process is kept, not the saved values`() {
        registered()
        AbrovaPushService.config = AbrovaPushConfig(apiKey = "ab_live_other").apply { updatePushConfig("other.example") }
        AbrovaPushService.appId = "project-2"
        AbrovaPushService.deviceId = "device-2"
        val service = service()
        service.onStartCommand(Intent(context, AbrovaPushService::class.java), 0, 1)
        assertEquals("ab_live_other", AbrovaPushService.config!!.apiKey)
        assertEquals("project-2", AbrovaPushService.appId)
    }

    /** Android 12+ may refuse the foreground state for a service it started again itself (ForegroundServiceStartNotAllowedException, an IllegalStateException). */
    @Test
    fun `a refused foreground start never crashes the app, the service stops until the app is opened`() {
        registered()
        val enter = AbrovaPushService.enterForeground
        AbrovaPushService.enterForeground = { _, _ -> throw IllegalStateException("startForeground() not allowed") }
        try {
            val service = service()
            assertEquals(Service.START_NOT_STICKY, service.onStartCommand(null, 0, 1))
            assertTrue(shadowOf(service).isStoppedBySelf)
        } finally {
            AbrovaPushService.enterForeground = enter
        }
    }

    // --- the app was updated

    private fun updated() = AppUpdateReceiver().onReceive(context, Intent(Intent.ACTION_MY_PACKAGE_REPLACED))

    @Test
    fun `an update of the app starts the service again`() {
        registered()
        updated()
        assertEquals(AbrovaPushService::class.java.name, startedService()?.component?.className)
        assertEquals("sub-1", AbrovaPushService.subscriptionId)
    }

    @Test
    fun `an update starts nothing when the app never registered or unregistered`() {
        updated()
        assertNull(startedService())
        registered()
        prefs().edit().putBoolean("service_enabled", false).commit()
        updated()
        assertNull(startedService())
    }

    // --- the phone was restarted

    @Test
    fun `a restart of the phone starts nothing after unregister`() {
        registered()
        prefs().edit().putBoolean("service_enabled", false).commit()
        BootReceiver().onReceive(context, Intent(Intent.ACTION_BOOT_COMPLETED))
        assertNull(startedService())
    }

    @Test
    fun `an install from an older version without the saved port or state still starts`() {
        prefs().edit().putString("apiKey", "ab_live_test").putString("device_id", "device-1").putString("pnHost", "pn.example").commit()
        BootReceiver().onReceive(context, Intent(Intent.ACTION_BOOT_COMPLETED))
        assertNotNull(startedService())
        assertEquals(8883, AbrovaPushService.config!!.pushPort)
        assertTrue(AbrovaPushService.config!!.pushSecure)
    }

    // --- init() ran, but the app has not registered yet (nobody signed in): no server address is known

    private fun onlyInitialized() {
        prefs().edit().putString("apiKey", "ab_live_test").putString("device_id", "device-1")
            .putString("appIdentifier", context.packageName).commit()
    }

    @Test
    fun `an update before the first registration starts nothing`() {
        onlyInitialized()
        updated()
        assertNull(startedService())
    }

    @Test
    fun `a restart of the phone before the first registration starts nothing`() {
        onlyInitialized()
        BootReceiver().onReceive(context, Intent(Intent.ACTION_BOOT_COMPLETED))
        assertNull(startedService())
    }

    @Test
    fun `a service started without a server address stops instead of crashing`() {
        AbrovaPushService.config = AbrovaPushConfig(apiKey = "ab_live_test")
        AbrovaPushService.appId = "project-1"
        AbrovaPushService.deviceId = "device-1"
        val service = service()
        assertEquals(Service.START_NOT_STICKY, service.onStartCommand(Intent(context, AbrovaPushService::class.java), 0, 1))
        assertTrue(shadowOf(service).isStoppedBySelf)
    }
}
