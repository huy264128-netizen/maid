package top.aaa000111.maid.search

import android.os.Bundle
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * 联网设备验证，需显式选择安装测试或启动测试；保留应用、rootfs 和安装文件。
 */
@RunWith(AndroidJUnit4::class)
class ProotSearXngDeviceTest {
    @Test
    fun startupDefaultsStartLocalSearch() = runBlocking {
        assumeTrue(
            "Pass -e searxngStartup true to test application startup and live search",
            InstrumentationRegistry.getArguments().getString("searxngStartup") == "true",
        )
        delay(2_000)
        val saved = SearchConfigRepository.getConfig()
        InstrumentationRegistry.getInstrumentation().sendStatus(0, Bundle().apply {
            putString("startup_saved_mode", saved.searxngMode.name)
            putBoolean("startup_saved_auto_start", saved.autoStartLocalProot)
            putString("startup_phase", ProotSearXngManager.status.value.phase.name)
        })
        assertEquals(SearxngMode.PROOT_LOCAL, saved.searxngMode)
        assertTrue(saved.autoStartLocalProot)
        // 只观察 Application 自动启动流程，不主动调用 install/start。
        try {
            withTimeout(11 * 60_000L) {
                while (!ProotSearXngManager.status.value.isRunning) {
                    val status = ProotSearXngManager.status.value
                    check(status.phase != ProotSearXngPhase.ERROR) {
                        "Automatic preparation failed: ${status.lastLog}"
                    }
                    delay(500)
                }
            }
            val config = SearchConfigRepository.getConfig()
            assertEquals(SearxngMode.PROOT_LOCAL, config.searxngMode)
            assertTrue(config.autoStartLocalProot)
            assertTrue(request(config.safeLocalProotPort, "/config").containsKey("engines"))
            SearchEngineRouter.createDefault(filter = RuleOnlySearchResultFilter).use { router ->
                val response = router.search(SearchQuery("Android"), useTinyModelFilter = false)
                assertEquals("searxng", response.engineId)
                assertTrue(response.results.isNotEmpty())
                InstrumentationRegistry.getInstrumentation().sendStatus(0, Bundle().apply {
                    putString("startup_default_engine", response.engineId)
                    putInt("startup_result_count", response.results.size)
                })
            }
        } finally {
            ProotSearXngManager.stop()
        }
    }

    private suspend fun request(port: Int, path: String) = withContext(Dispatchers.IO) {
        KtorSearchHttpClient.createDefault().use { client ->
            val response = client.get("http://127.0.0.1:$port$path", timeoutMillis = 90_000)
            check(response.statusCode == 200) { "SearXNG returned HTTP ${response.statusCode}" }
            Json.parseToJsonElement(response.body).jsonObject
        }
    }
}
