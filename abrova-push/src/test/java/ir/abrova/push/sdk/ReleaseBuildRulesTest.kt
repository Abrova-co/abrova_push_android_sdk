package ir.abrova.push.sdk

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * What an app's release build (R8) needs from this SDK, on Android Gradle Plugin 8 and 9. The real proof is the release
 * app on a phone; these keep the reasons from being undone.
 */
class ReleaseBuildRulesTest {
    private val rules = File("consumer-rules.pro").readText()
    private val build = File("build.gradle.kts").readText()

    /** Paho finds its logger and its network modules by name; without them no app with R8 ever connects. */
    @Test
    fun `Paho is kept`() = assertTrue(rules.contains("-keep class org.eclipse.paho.client.mqttv3.** { *; }"))

    /** Gson reads the generic types of TypeToken subclasses. */
    @Test
    fun `generic types are kept for Gson`() {
        assertTrue(Regex("-keepattributes .*Signature").containsMatchIn(rules))
        assertTrue(rules.contains("class * extends com.google.gson.reflect.TypeToken"))
    }

    /** Unused, and its database class loses its constructor under AGP 9: the app stopped at launch. */
    @Test
    fun `WorkManager is not brought into apps`() = assertFalse(build.contains("androidx.work"))
}
