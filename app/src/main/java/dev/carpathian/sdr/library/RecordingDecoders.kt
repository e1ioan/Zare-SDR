package dev.carpathian.sdr.library

import androidx.compose.runtime.*
import dev.carpathian.sdr.*
import dev.carpathian.sdr.core.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** Decoder candidates by input kind. The chooser also checks the recording metadata. */
internal fun recordingDecoderIds(kind: AssetKind): List<String> =
    decoderOrder.filter { kind == AssetKind.IQ || DecoderEligibility.acceptsAudio(it) }

/** Inspect RF metadata on IO only when the user opens a recording's decoder menu. */
@Composable
internal fun recordingChoices(repository: LibraryRepository, item: LibraryItem): List<String>? {
    val choices by
        produceState<List<String>?>(null, item.id, item.path, item.sizeBytes) {
            value =
                withContext(Dispatchers.IO) {
                    if (item.kind == AssetKind.AUDIO) {
                        val signal =
                            DecoderSignal(0, 0, item.sampleRate, 0, DemodMode.NFM, audioOnly = true)
                        recordingDecoderIds(item.kind).filter {
                            DecoderEligibility.match(it, signal).eligible
                        }
                    } else {
                        try {
                            openRecordedIq(repository.playable(item.id)).use { source ->
                                decoderOrder.filter { id ->
                                    val settings =
                                        source.playbackSettings(id, ReceiverSettings.DEFAULT)
                                    decoderMatch(
                                            id,
                                            source.playbackTuning(settings),
                                            if (id == "ACARS") RadioService.radio.acars.planId
                                            else null,
                                        )
                                        .eligible
                                }
                            }
                        } catch (e: kotlinx.coroutines.CancellationException) {
                            throw e
                        } catch (e: java.io.IOException) {
                            emptyList()
                        } catch (e: IllegalArgumentException) {
                            emptyList()
                        } catch (e: IllegalStateException) {
                            emptyList()
                        }
                    }
                }
        }
    return choices
}
