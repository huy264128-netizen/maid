package top.aaa000111.maid.search

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SearchConfigRepositoryTest {
    @Test
    fun repositoryAlwaysStartsWithLocalAutomaticSearch() = runBlocking {
        SearchConfigRepository.resetForTest()
        val config = SearchConfigRepository.getConfig()
        assertEquals(SearxngMode.PROOT_LOCAL, config.searxngMode)
        assertTrue(config.autoStartLocalProot)
        assertEquals("http://127.0.0.1:8888", config.effectiveSearxngBaseUrl)
        assertEquals(config, SearchConfigRepository.observeConfig().value)
    }
}
