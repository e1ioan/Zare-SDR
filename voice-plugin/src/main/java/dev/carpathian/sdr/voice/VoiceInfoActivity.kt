package dev.carpathian.sdr.voice

import android.app.Activity
import android.os.Bundle
import android.widget.ScrollView
import android.widget.TextView

class VoiceInfoActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val installed =
            runCatching { packageManager.getPackageInfo("dev.carpathian.sdr", 0) }.isSuccess
        val content =
            TextView(this).apply {
                setPadding(40, 60, 40, 40)
                textSize = 17f
                text = buildString {
                    appendLine("Zare Voice")
                    appendLine("Version ${BuildConfig.VERSION_NAME} · codec API 1")
                    appendLine(if (installed) "Zare is installed." else "Zare is not installed.")
                    appendLine()
                    appendLine(
                        "Local DMR, YSF and D-STAR speech synthesis service. No radio, keys or network access."
                    )
                    appendLine()
                    appendLine(
                        assets.open("mbelib-COPYRIGHT.txt").bufferedReader().use { it.readText() }
                    )
                    appendLine(
                        assets.open("mbelib-PATENT-NOTICE.txt").bufferedReader().use {
                            it.readText()
                        }
                    )
                }
            }
        setContentView(ScrollView(this).apply { addView(content) })
    }
}
