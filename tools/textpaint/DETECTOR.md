# NFM spectrogram text

The opt-in monitor recognizes the tone patterns produced by Zare’s Block and Script audio presets. The receiver copies its existing 64 kHz demodulated PCM tap before volume and squelch into a private bounded queue. The worker filters and decimates to 8 kHz, measures a 256-sample Hann spectrum every 8 ms, and checks changing and recurring rows against each font’s tone grid. Several rows must keep a consistent carrier phase over successive strokes. A sustained note or chord alone provides insufficient evidence.

Three seconds of audio precede each trigger when the channel has been monitored that long. Immediately after arming or an audio gap, the clip begins at the first available sample. The worker continues recording until 1.6 s after the last confirmed pattern, bridging the generator’s 800 ms pauses. The viewer opens 48 ms before the estimated onset, grows its first view to one second, and allows manual browsing. An unusually long silence or fade can split a transmission. The app can hold eight waiting clips plus the open viewer. The pending alerts use private temporary captures.

Radio → ⋮ → Decoders → Spectrogram → **Auto-save spectrogram WAV** also saves the completed capture to Library when enabled before an unlocked detection. It uses the detector’s 8 kHz mono PCM16 audio, including available pre-roll. Each file is finalized before Library can index it. If a source stops or a gap interrupts a message, the WAV ends at the last contiguous sample received. The archive worker holds a reference even after the alert is dismissed. A changed preference applies to the next detection. A WAV carries the tuned frequency and the first-text position across export/import. The ordinary WAV player can replay it, and the file spectrogram opens at the message. An exceptionally long capture is split at the WAV player’s 30-minute limit.

## Validation criteria

Generated Block and Script recordings should trigger once per message, retain
the first letters and bridge the planned pauses. Check closed-squelch JNI replay
and independent speech/music recordings using the corpus below. Measure false
alerts, latency and CPU on the actual source/handset before claiming RF acceptance.

## Reproduce

Use JDK 17, FFmpeg and the repository’s Gradle dependencies. The native check also uses the Linux host JNI toolchain documented in the project. Use fresh temporary output directories.

```sh
export ZARE_DETECT_WAV="$(mktemp -d)"
work="$(mktemp -d)"
./gradlew --rerun-tasks :core:jar :app:testPlayDebugUnitTest --tests '*SpectrogramDetectorSamplesTest' --rerun-tasks
python3 tools/textpaint/detector_replay.py "$work" "$ZARE_DETECT_WAV"/*.wav
python3 tools/signal_id/host.py "$work"
python3 tools/textpaint/detector_replay.py "$work" --nfm "$ZARE_DETECT_WAV"/*.sigmf
./gradlew :app:testPlayDebugUnitTest --tests '*SpectrogramMonitorTest' --tests '*SpectrogramEntryTest' --tests '*PaintAndroidTest'
```

The replay output lists file, seconds, trigger count, first-tone latency in seconds, then trigger, estimated onset and release positions in 8 kHz samples. A release beyond file end is omitted. The Android regression appends quiet time and checks release, three-pass suppression, post-trigger growth and first-letter retention. It also covers successive transmissions, early tap, retune, an audio discontinuity, natural EOF and notification tapping with multiple captures pending.

Use the MUSAN speech and music parquet files `speech/train-00001-of-00014.parquet` and `music/train-00001-of-00010.parquet` from the corypaik/musan mirror. With PyArrow installed, the following commands reproduce the held-out run. The source files range from speech-librivox-0031 through 0051 and music-fma-0066 through 0087. The extractor writes the original recording SHA-256, sample count and local filename for each excerpt. [MUSAN, Snyder, Chen and Povey](https://www.openslr.org/17/) · [Parquet mirror](https://huggingface.co/datasets/corypaik/musan)

```sh
python3 tools/textpaint/detector_corpus.py speech/train-00001-of-00014.parquet music/train-00001-of-00010.parquet "$work/heldout"
python3 tools/textpaint/detector_replay.py "$work" "$work"/heldout/*.s16
```

## Pixel 9a and two-radio acceptance

1. Use the same live NFM channel, SDR source/rate, decoder, recording, screen state and volume for two five-minute runs. Leave detection off for the first, then enable **Radio → ⋮ → Decoders → Spectrogram → Detect spectrogram text** for the second. Use Android Studio CPU Profiler or ADB process CPU sampling to compare Zare’s total CPU across the two runs. Record source, device temperature, mean CPU, and any startup vs. steady-state drops.
2. Export receiver diagnostics while monitoring. In the **Spectrogram text** line compute worker CPU as a percentage of one core from two snapshots using `100 × ΔthreadCpuMs / (1000 × ΔaudioFrames / 64000)`. Check `queueDrops`, recording continuity and active decoder state. The log’s `evidenceToTriggerMs` uses estimated onset. To measure user-visible latency, capture the first received tone and appearance of the alert against the same clock.
3. On the transmitting side, generate a Block W1AW WAV, hold PTT on an analog NFM radio, play the WAV into its microphone or audio input, then release PTT. Monitor the same channel on the receiving radio/SDR connected to Zare. Arm at least three seconds before transmission. Tap during the first pass and confirm the opening letters, the later passes, at least two seconds before the trigger, and one alert. Repeat with Script, a longer phrase, volume at zero and closed squelch. Check a separate transmission after a quiet interval and the notification with Zare in the background.
4. Retune during a message, then stop and restart the source. Each operation disarms the monitor. Re-arm and induce a source gap. Confirm that the new clip contains only post-gap audio. Save both radio models, audio coupling, signal conditions, recording, log and measured CPU/latency with the field result.
