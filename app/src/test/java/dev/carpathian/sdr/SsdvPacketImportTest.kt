package dev.carpathian.sdr

import android.content.Context
import android.content.ContextWrapper
import android.net.Uri
import java.io.File
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], manifest = Config.NONE)
class SsdvPacketImportTest {
    @Test
    fun unavailableTemporaryStorageEndsImportWithVisibleError() = runBlocking {
        val app = RuntimeEnvironment.getApplication() as Context
        val blocked = File.createTempFile("blocked-cache-", ".file", app.cacheDir)
        val context =
            object : ContextWrapper(app) {
                override fun getApplicationContext(): Context = this

                override fun getCacheDir(): File = blocked
            }
        try {
            SsdvPacketImport.start(context, Uri.parse("content://fixture/packets.bin"), 256)
            val result = withTimeout(5000) { SsdvPacketImport.state.first { !it.running } }
            assertTrue(result.message.startsWith("Import stopped:"))
            assertEquals(0, result.saved)
            assertFalse(result.running)
        } finally {
            blocked.delete()
        }
    }
}
