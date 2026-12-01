package dev.carpathian.sdr

import android.app.Activity
import android.content.Intent
import android.net.Uri
import android.os.Looper
import androidx.lifecycle.ViewModelProvider
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import java.io.File
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], qualifiers = "w411dp-h891dp")
class BackupActivityTest {
    @get:Rule val ui = createEmptyComposeRule()

    @Test
    fun completionFollowsSuccessfulFileOperations() {
        val owner = Robolectric.buildActivity(BackupActivity::class.java).setup()
        val activity = owner.get()
        val file = File(activity.cacheDir, "settings-test.json")
        val documentUri = Uri.parse("content://zare.test.documents/settings.json")
        val resolver = shadowOf(activity.contentResolver)
        resolver.registerOutputStreamSupplier(documentUri) { file.outputStream() }
        resolver.registerInputStreamSupplier(documentUri) { file.inputStream() }
        fun click(label: String) {
            val find = hasText(label) and hasClickAction() and isEnabled()
            ui.waitUntil(15000) { ui.onAllNodes(find).fetchSemanticsNodes().isNotEmpty() }
            ui.onNode(find).performClick()
        }
        fun result(uri: Uri?) {
            val request = shadowOf(activity).nextStartedActivityForResult
            activity.activityResultRegistry.dispatchResult(
                request.requestCode,
                if (uri == null) Activity.RESULT_CANCELED else Activity.RESULT_OK,
                Intent().setData(uri),
            )
        }
        fun await(title: String) {
            val model = ViewModelProvider(activity)[BackupModel::class.java]
            ui.waitUntil(20000) {
                shadowOf(Looper.getMainLooper()).idle()
                check(model.status.isBlank() || model.busy) { model.status }
                ui.onAllNodesWithText(title).fetchSemanticsNodes().isNotEmpty()
            }
        }
        try {
            click("Save backup")
            ui.onNodeWithText("Decryption keys are not backed up.", substring = true).assertExists()
            click("Save settings backup")
            result(null)
            ui.onNodeWithText("Backup complete").assertDoesNotExist()
            click("Save backup")
            click("Save settings backup")
            result(documentUri)
            await("Backup complete")
            assertTrue(file.length() > 0)
            click("Done")
            click("Choose backup to restore")
            result(documentUri)
            await("Restore from backup")
            click("Restore")
            await("Restore complete")
            assertFalse(activity.isFinishing)
            click("Done")
            assertTrue(activity.isFinishing)
        } finally {
            owner.pause().stop().destroy()
            file.delete()
        }
    }
}
