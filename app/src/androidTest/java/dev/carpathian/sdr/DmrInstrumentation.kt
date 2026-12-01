package dev.carpathian.sdr

import android.app.Instrumentation
import android.os.Bundle
import android.os.ParcelFileDescriptor
import java.io.File

/** Explicit adb-only fixture runner. Does not start the radio or obtain audio focus. */
class DmrInstrumentation : Instrumentation() {
    override fun onCreate(arguments: Bundle?) {
        super.onCreate(arguments)
        start()
    }

    override fun onStart() {
        val result = Bundle()
        try {
            val directory = requireNotNull(targetContext.getExternalFilesDir(null))
            val input = File(directory, "dmr-test.dis")
            val outputs = listOf(File(directory, "dmr-slot1.s16"), File(directory, "dmr-slot2.s16"))
            ParcelFileDescriptor.open(input, ParcelFileDescriptor.MODE_READ_ONLY).use { source ->
                val flags =
                    ParcelFileDescriptor.MODE_CREATE or
                        ParcelFileDescriptor.MODE_TRUNCATE or
                        ParcelFileDescriptor.MODE_WRITE_ONLY
                ParcelFileDescriptor.open(outputs[0], flags).use { first ->
                    ParcelFileDescriptor.open(outputs[1], flags).use { second ->
                        val report = NativeDmrProbe.run(source.fd, first.fd, second.fd)
                        File(directory, "dmr-result.json").writeText(report)
                        result.putString("dmr", report)
                        check(!report.contains("\"error\"")) { report }
                    }
                }
            }
            finish(-1, result)
        } catch (error: Exception) {
            result.putString("error", error.message ?: error.javaClass.simpleName)
            finish(0, result)
        }
    }
}
