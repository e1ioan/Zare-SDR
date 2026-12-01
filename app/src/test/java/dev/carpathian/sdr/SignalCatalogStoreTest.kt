package dev.carpathian.sdr

import java.io.ByteArrayInputStream
import java.io.File
import java.util.UUID
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class SignalCatalogStoreTest {
    @Test
    fun validatedImportSurvivesReopenAndInvalidReplacementKeepsPrevious() = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        val name = "catalog-test-${UUID.randomUUID()}.json"
        val valid =
            """{"format":"zare-signal-catalog","version":1,"title":"Test","revision":"1","entries":[{"id":"test","name":"Example","bandwidthHz":[5000,10000]}]}"""
        val store = SignalCatalogStore(context, name)
        try {
            store.load()
            assertNull(store.state.value.catalog)
            store.importFrom { ByteArrayInputStream(valid.encodeToByteArray()) }
            assertEquals("1", store.state.value.catalog?.revision)
            store.importFrom { ByteArrayInputStream("invalid".encodeToByteArray()) }
            assertTrue(store.state.value.message!!.startsWith("Import failed"))
            assertEquals("1", store.state.value.catalog?.revision)
            val reopened = SignalCatalogStore(context, name)
            reopened.load()
            assertEquals("1", reopened.state.value.catalog?.revision)
            reopened.importFrom {
                ByteArrayInputStream(
                    valid.replace("\"revision\":\"1\"", "\"revision\":\"2\"").encodeToByteArray()
                )
            }
            assertEquals("2", reopened.state.value.catalog?.revision)
            assertEquals(
                "2",
                SignalCatalogStore(context, name).also { it.load() }.state.value.catalog?.revision,
            )
        } finally {
            File(context.filesDir, name).delete()
        }
    }
}
