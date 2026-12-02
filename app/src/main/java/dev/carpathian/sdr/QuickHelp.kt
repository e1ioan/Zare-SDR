package dev.carpathian.sdr

import android.content.SharedPreferences
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.unit.dp
import androidx.core.content.edit

/** Device-local onboarding; deliberately separate from restorable radio settings. */
internal class QuickHelpPreferences(private val prefs: SharedPreferences) {
    fun shouldShow() = !prefs.getBoolean("quickHelpSeen", false)

    fun dismiss() {
        prefs.edit { putBoolean("quickHelpSeen", true) }
    }
}

@Composable
internal fun QuickHelpPanel(fullscreen: Boolean, onDismiss: () -> Unit) {
    ReceiverPanel("Quick help", fullscreen, onDismiss, fullWindow = true, dismissLabel = "Got it") {
        HelpHeading("Start listening")
        HelpLine(
            "Start",
            "Connect your receiver, press Start USB and allow USB access. Zare chooses a supported rate.",
        )
        HelpLine(
            "Tune",
            "Tap the large frequency to enter one. Choose WFM for FM broadcast, NFM for two-way radio, or AM/USB/LSB as needed.",
        )
        HelpLine(
            "Sound",
            "VOL changes loudness. RF changes receiver gain. SQL mutes weak noise; raise it until a quiet channel stays quiet.",
        )
        HelpLine(
            "Listen with other apps",
            "In Settings → Audio, turn on Mix live radio with other apps. Use VOL for the radio level and SQL to keep idle channels quiet. Your other player keeps its headset controls. Library recordings use normal playback.",
        )
        HelpLine(
            "Bands",
            "Tap the band name above the spectrum. Band regions lets you combine regions. My bands stays visible. Use a band’s menu to edit or delete it. Tap Undo, or use Restore deleted built-in bands later.",
        )
        HelpHeading("Spectrum & waterfall")
        HelpLine("Tap", "Read frequency and signal level without tuning.")
        HelpLine("Double-tap", "Tune here.")
        HelpLine("Drag sideways", "Tune; drag right for a lower frequency.")
        HelpLine("Pinch", "Zoom in or out.")
        HelpLine(
            "Keep full span visible",
            "New installs show the full span when zoomed. You can switch to a linear view in Display → Levels. The listening frequency stays at the center. Tap a compressed side to tune there, swipe anywhere to tune, and pinch to zoom around the center. Tap inside the focus to inspect or double tap to tune. Tap a saved-channel marker's bubble to recall its settings and decoder.",
        )
        HelpLine(
            "Hold the spectrum",
            "Save a channel, tune and record, or copy the frequency under your finger. RF gain / SQL and Display are here too.",
        )
        HelpLine(
            "Lock",
            "Hold the padlock at the bottom right of the waterfall for one second to lock or unlock. Stop and mute remain available.",
        )
        HelpLine("Undo", "Return to your previous tuning and settings.")
        HelpHeading("Channels & decoders")
        HelpLine(
            "Channels",
            "Use the star to save a channel. Mark favorites and organize channels into zones.",
        )
        HelpLine(
            "Zone markers",
            "Open the zone menu on Radio. Use the checkboxes to show or hide zone markers on the spectrum. Tap a zone name to select it for channel stepping.",
        )
        HelpLine(
            "Decoders",
            "Choose one from Menu → Decoders. Tap its two-line strip for details. Recalling a saved channel also loads its saved decoder.",
        )
        HelpHeading("Scan favorites")
        HelpLine(
            "Scan",
            "Open Menu → Scan favorites, then start scanning. It checks favorites in order, pauses on activity and continues after a quiet delay.",
        )
        HelpLine(
            "Controls",
            "Hold stays on a channel. Resume continues. Skip moves on once. Lockout skips that channel until Stop scan.",
        )
        HelpLine(
            "Threshold",
            "A saved channel SQL threshold is used first; otherwise use the fallback in Scan settings. Raise it if scanning stops on noise.",
        )
        HelpLine(
            "Close",
            "Closing the scan sheet keeps scanning. Voice channels are included by default; other decoders are optional in Scan settings.",
        )
        HelpHeading("Recordings & satellites")
        HelpLine(
            "Library",
            "REC opens recording options. Library imports, plays, exports and deletes recordings and decoded images. Use Decode with to choose a playback decoder.",
        )
        HelpLine(
            "Satellites",
            "Set your location, add a satellite and update its orbit. Pick a pass and receive frequency, then Tune or Tune + decoder. Doppler tracking is optional.",
        )
        HelpLine(
            "Pass alerts",
            "Select a satellite and choose reminder times. In pass details or Live, select the downlink frequency and tap Tune or Tune + SSTV to start reception.",
        )
        HelpLine(
            "Point antenna",
            "Open Point antenna from a pass or Live. Mount the phone screen-up with its top edge forward. Tap Calibrate, choose a visible target or a map landmark and aim. Use the timer to get into position.",
        )
        HelpLine(
            "Offline maps",
            "Open Settings → Offline maps to download an area before going offline. Tap a marker on a decoder map to see its details.",
        )
        HelpHeading("Digital voice and data")
        HelpLine(
            "Voice",
            "Enable DMR, M17, YSF or D-STAR to see calls, messages and reported positions. M17 voice is built in. Full includes the other voice codecs. Play can use Zare Voice.",
        )
        HelpLine(
            "Own keys",
            "For a protected DMR or M17 call, select your own matching key in decoder settings. Export keys from the key manager to keep a password-protected copy.",
        )
        HelpLine(
            "Packets and images",
            "Choose APRS for amateur packets, AIS for ships, ADS-B or ACARS for aircraft, RS41 for sondes, or ISM for supported sensors. SSTV and Balloon show images as they arrive. Open Library → Images for saved pictures.",
        )
        HelpHeading("Identify and view signals")
        HelpLine(
            "Identify signal",
            "Open Radio → ⋮ → Identify signal. Drag the marker or tap a signal chip, set the width and tap Identify. Read the evidence and choose Open decoder when available. You can also identify a Library recording.",
        )
        HelpLine(
            "Signal reference database",
            "In Signal ID, use the database menu to import a reference catalogue. Possible matches are shown separately from confirmed decoder results.",
        )
        HelpLine(
            "Spectrogram",
            "Hold the spectrum and choose Spectrogram for a short live capture. Choose View spectrogram on a Library recording to read it without a dongle.",
        )
        HelpLine(
            "Create text",
            "Open Library → ⋮ → Create spectrogram text, enter your message and save a WAV or IQ recording. Choose View spectrogram to read it.",
        )
        HelpLine(
            "Receive text",
            "While receiving NFM, open Radio → ⋮ → Decoders → Spectrogram → Detect spectrogram text. Enable Auto-save spectrogram WAV before the message arrives to keep it in Library.",
        )
        // component:foxhunt:begin
        HelpHeading("Fox hunt")
        HelpLine(
            "Find a transmitter",
            "Tune to the transmitter, then open Radio → ⋮ → Fox hunt. Mount the phone screen up on a directional antenna with its top toward the antenna front. Keep the gain steady and turn slowly through a full circle; the ring lights where the signal is strongest.",
        )
        HelpLine(
            "Mark and map",
            "Hold on the strongest direction and press MARK. Move well sideways and mark again; MAP shows where the bearings cross. Without a location fix, place your observation point on the map by hand. Precise location is optional.",
        )
        HelpLine(
            "Close range",
            "When the hint says the signal is too strong, step the gain down, switch to off-channel measuring, or use Sniffer and its tone. An attenuator helps when the gain is already at its lowest.",
        )
        // component:foxhunt:end
        HelpHeading("Display and backups")
        HelpLine(
            "Display",
            "Hold the spectrum and choose Display. Change the theme and colors or use Levels to give more space to the spectrum or waterfall.",
        )
        HelpLine(
            "Transfer to another phone",
            "In Settings → Backup / restore, save the settings backup and choose Export all recordings. On the new phone, restore settings first to reconnect channels. Choose Import recordings from folder and select the exported folder. Import keys separately from the key manager.",
        )
        Text(
            "Reopen this guide from the Radio menu → Quick help.",
            style = MaterialTheme.typography.bodySmall,
        )
    }
}

@Composable
private fun HelpHeading(title: String) {
    Text(
        title,
        style = MaterialTheme.typography.titleMedium,
        color = MaterialTheme.colorScheme.primary,
    )
}

@Composable
private fun HelpLine(title: String, description: String) {
    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Text(title, style = MaterialTheme.typography.labelLarge)
        Text(description, style = MaterialTheme.typography.bodyMedium)
    }
}
