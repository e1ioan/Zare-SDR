# Zare SDR

## A note from the developer

A while back, I was looking for an Android SDR application to receive and decode SSTV images from satellites. I couldn't find what I was looking for in the apps available for such a cool little hobby.

Anyway, I'm happy with how it turned out. I'd rate it as "useful and enjoyable" for myself. I can always have an SDR dongle in my car or backpack and catch a signal.

Zare now supports RTL-SDR, SDRplay RSP1A and RSP1B, with built-in decoders for RDS, APRS/AX.25, AIS, ADS-B/Mode S, ACARS, RS41, ISM (OOK/FSK), DMR, M17, YSF (C4FM), D-STAR DV, SSTV, SSDV, Wenet, Horus Binary v1/v2 and Spectrogram Text.

It also includes signal identification and analysis, satellite tracking, Doppler correction, antenna pointing, channel scanning, IQ recording and playback, and a smooth, intuitive interface.

It's open source, free, and has no ads.

- Google Play: https://play.google.com/store/apps/details?id=dev.carpathian.sdr
- GitHub: https://github.com/e1ioan/Zare-SDR

I hope you enjoy using it as much as I enjoyed building it.

---

**Zare** (ZAH-reh, Romanian for “horizon”) is a free, open-source Android SDR receiver. Connect a supported USB radio to listen, view the spectrum and waterfall, and decode signals. Local recordings can also be played without a receiver.

## Coming from Google Play? Get Zare Voice here

The Google Play edition supports DMR, YSF and D-STAR data and call information, but does not include their voice codecs. You have two free options for listening to supported digital voice.

### Option 1 — Keep Zare from Google Play and install the Voice plugin

1. Open the **[Zare downloads (GitHub Releases)](https://github.com/e1ioan/Zare-SDR/releases)** page on your phone.
2. Under **Assets** in the latest compatible official release, download the APK named `Zare-Voice-...apk`.
3. Open the downloaded APK and install it. If Android asks for permission to install apps from your browser or file manager, allow it for this installation.
4. Return to Zare from Google Play. It detects the installed plugin automatically. Reopen Zare if needed.

You do not need to uninstall your Google Play version or change your settings. Keep the Voice plugin updated to a compatible release.

### Option 2 — Install Zare Full instead

Download the `Zare-Full-...apk` from the same [Releases page](https://github.com/e1ioan/Zare-SDR/releases) and install it. Zare Full has the voice codecs built in, so no plugin is required. It can coexist with the Google Play edition and is updated separately through GitHub. You can transfer supported settings using Backup / restore.

M17 voice is already included in the Google Play edition and does not require either option. You can also continue using the Google Play edition without the plugin if you only need reception and data decoding.

**[Download Zare Voice or Zare Full →](https://github.com/e1ioan/Zare-SDR/releases)**

---

## Screenshots

<p>
  <img src="screenshots/01.png" alt="Zare screenshot 01" width="30%">
  <img src="screenshots/02.png" alt="Zare screenshot 02" width="30%">
  <img src="screenshots/03.png" alt="Zare screenshot 03" width="30%">
</p>
<p>
  <img src="screenshots/04.png" alt="Zare screenshot 04" width="30%">
  <img src="screenshots/05.png" alt="Zare screenshot 05" width="30%">
  <img src="screenshots/06.png" alt="Zare screenshot 06" width="30%">
</p>
<p>
  <img src="screenshots/07.png" alt="Zare screenshot 07" width="90%">
</p>
<p>
  <img src="screenshots/08.png" alt="Zare screenshot 08" width="30%">
  <img src="screenshots/09.png" alt="Zare screenshot 09" width="30%">
</p>

## Features

- WFM (mono), NFM, AM and SSB reception with background audio.
- Spectrum and waterfall with selectable colors, zoom and direct tuning.
- Saved channels, zones, favorites and favorites scanning.
- RDS, APRS/AX.25, AIS, ADS-B/Mode S, ACARS, RS41, selected 433/868 MHz OOK and FSK weather sensors, SSTV, Wenet Balloon images and Horus v1/v2 telemetry and M17 voice and packet decoding. YSF and D-STAR DV show calls, messages and supported position reports. DMR receives messages, positions and call metadata, and plays supported clear and keyed voice. Optional ADS-B online aircraft information adds registration, model, owner/country and credited thumbnails for selected received aircraft.
- SigMF IQ and WAV recording, import, playback and export; playback of existing ASDRIQ recordings.
- Satellite pass predictions, reminders, sky/map views, receive Doppler tracking and
  antenna-pointing guidance with offline celestial/landmark calibration.
- Shared offline map downloads with area/detail selection and download management.
- Fox hunt direction finding: sweep a directional antenna, mark bearings from several places and see where they cross on the map, with a tone, Sniffer bar, night mode and close-range gain help. <!-- component:foxhunt:line -->

One decoder is selected at a time. Reception depends on the signal, antenna, receiver and decoder requirements. Aircraft and vessel positions come from received radio signals, not an online tracking feed.

## Requirements and receivers

Android 8.0 (API 26) or newer; ARM64 or x86-64. Live USB reception needs USB host/OTG support, a suitable adapter and a compatible SDR.

- **RTL-SDR:** built-in RTL2832U backend; tested with Nooelec NESDR SMArt v5. Opened receivers report USB identity and tuner-specific frequency limits. Blog V4 HF reception awaits hardware confirmation. Other compatible devices require confirmation. RTL-TCP and the external Android SDR Driver are also supported.
- **RSP1A and RSP1B:** the built-in OpenRSP backend reports the available rates for the connected receiver across 1 kHz–2 GHz. The rate catalogue includes 2.000, 2.048, 5.120, 6.144 and 8.192 MS/s. Sample-rate labels show the resolution delivered over USB. LNA state and IF gain reduction are adjustable. Bias-T is disabled.
- Airspy and other receiver families are not currently implemented.

## Getting started

Connect the receiver, open Zare, press **Start USB** and allow USB access. Tap the frequency to tune and choose the reception mode. Use **Menu → Decoders** for a decoder, or **Menu → Scan favorites** to scan saved favorites. **Quick help** in the Radio menu explains the controls.

Tap the bubble at the top of a saved-channel marker on the spectrum to recall its saved settings, including the decoder.

Use **Settings → Offline maps** or a map menu’s **Download this area** to save a region, then select **Map → Offline**. Downloaded map data is separate from configuration backups.

Use **Settings → Backup / restore** to save your settings and export all recordings. On a new phone, restore settings first and choose **Import recordings from folder** to reconnect titles, notes and saved channel links. Back up keys separately using **Export keys** in the key manager.

Use **Library** to import and play recordings. Satellite reception needs an observer location and orbital data; tuning and Doppler tracking are explicit actions.

## Distributions

- Zare Full (GitHub) includes built-in DMR, YSF and D-STAR voice synthesis.
- Zare (Google Play) includes the same reception, data, maps and key management features without built-in mbelib. M17 voice is built in.
- Zare Voice (GitHub) is an optional separately installed codec service for the Play edition. It receives admitted clear speech units locally and returns PCM. The receiver verifies the plugin signer and the plugin verifies the Play app signer. No keys or raw IQ cross the service boundary.

The Full and Play editions have separate app IDs and can coexist. Use settings backup/restore to move supported settings between them. The encrypted key vault is separate; re-enter keys or use the explicitly encrypted key transfer option. Confirm the codec licensing requirements before redistribution.

## Manual build

Install JDK 17, Android SDK 36, Build Tools 36.0.0, NDK 28.2.13676358 and CMake 3.22.1, then run:

```sh
./gradlew :app:assembleFullDebug :app:assemblePlayDebug :voice-plugin:assembleDebug
```

APK outputs are under the corresponding module's `build/outputs/apk/` directories. Signing keys are not included; a build signed with a different key cannot update your installation.

See [BUILDING.md](BUILDING.md) for tests, optional fixtures, release signing and publication. [CHANGELOG.md](CHANGELOG.md) lists releases.

## Privacy and support

Zare processes reception locally and has no ads or analytics SDK. Online maps, orbital updates, optional aircraft information and selected network receivers make network connections. Read the [privacy policy](PRIVACY.md) for details.

Report bugs through [GitHub Issues](https://github.com/e1ioan/Zare-SDR/issues). Include the app version, Android version, receiver and steps to reproduce. Review diagnostics before sharing and keep private recordings and keys out of public reports.

Contact: [ioanghip@gmail.com](mailto:ioanghip@gmail.com).

## License

Zare is distributed under [GPL-3.0-or-later](LICENSE). Bundled components retain their own licenses. See [NOTICE.md](NOTICE.md), [THIRD_PARTY.md](THIRD_PARTY.md) and [licenses/](licenses/). Redistributed builds must include the required notices and corresponding source.

Official Zare builds are free of charge. If you publish a modified version, please offer a free download as well. This is a voluntary request.
