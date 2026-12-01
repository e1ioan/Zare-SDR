# Zare Privacy Policy

<!-- component:foxhunt:begin -->
Effective date: 27 November 2026
<!-- component:foxhunt:end -->
<!-- component:foxhunt:else-begin
Effective date: 22 November 2026
component:foxhunt:else-end -->

Zare is a free, open-source Android software-defined radio (SDR) application developed by Ioan Ghip. This policy applies to the app with package name `dev.carpathian.sdr`.

Privacy contact: [ioanghip@gmail.com](mailto:ioanghip@gmail.com)

Source code and issue tracker: [github.com/e1ioan/Zare-SDR](https://github.com/e1ioan/Zare-SDR)

## The short version

Zare processes radio signals, recordings and decoded results on your device. It has no account system, advertisements, advertising identifiers, analytics SDK or automatic crash-report upload. Zare does not upload received radio audio, IQ samples, decoded messages, DMR or M17 keys, or your saved observer coordinates to the developer.

Optional online features contact external services as described below. Those services receive normal network information, including your IP address. Online map requests can reveal the area being viewed.

## Information used on your device

- Radio reception: Zare accesses a USB SDR receiver that you authorize, or a receiver endpoint you select. It processes IQ samples, audio and decoded information locally. Depending on the received transmission, decoded information may include station or device identifiers, call details, text messages and positions.
- Saved information: settings, channels, zones, favorites, decoder histories, satellite selections, observer coordinates and reminder choices are stored locally as needed for those features. Some histories are bounded or temporary.
- Recordings and files: recordings, decoded images, imported files and exported backups are stored on your device or in a document location you choose. Import and export use Android's file picker. A cloud document provider you choose may transfer files under that provider's own terms.
- DMR and M17 keys: saved keys are encrypted using a key held in Android Keystore. They are excluded from ordinary configuration backups. A separate, explicit password-protected key export is available. Keys and received content are not automatically sent to the developer.
- Optional voice service: if you install the compatible Zare Voice app, the Play edition sends recovered clear DMR, YSF or D-STAR speech units to its local, authenticated codec service and receives decoded PCM. This processing stays on the device. Keys, key identifiers, raw IQ, call identities and positions are kept in the receiver app. The codec service has no internet permission.
- Diagnostics: the app can display or copy technical diagnostics. Zare does not automatically upload them. Review logs, screenshots and recordings before sharing them: they may contain frequencies, identifiers, received information or other details you do not want to disclose.

## Location and device permissions

Approximate location is optional. Choose Use phone location on a map or Use device location in the satellite observer editor to grant access. Maps with permission show the latest approximate phone position while visible and open centered on it. The app releases map location updates when the map leaves the foreground. Zare keeps the map fix in memory and saves only observer coordinates you explicitly confirm. It computes satellite passes and receive Doppler on the device. Android’s location provider may use network services according to your device settings.

Precise location is optional and is requested only from Radio → Fox hunt, while that screen is open, to record where each direction mark was taken. Approximate, denied or offline location still works: you can place your observation point on the map by hand. Zare never requests background location. Fox-hunt marks (direction, time, frequency, level and the position you allowed or placed) are stored only in app-private storage on the phone. They are not uploaded, logged or included in settings backups; you can delete single marks or clear a hunt in the fox-hunt map. <!-- component:foxhunt:line -->

<!-- component:foxhunt:begin -->
The optional compass uses device orientation sensors locally for the sky view, antenna pointing, fox-hunt direction finding and phone direction on maps. USB permission allows access to the selected SDR. Notification and optional exact-alarm permissions support radio controls and satellite reminders. Foreground-service and wake-lock permissions support ongoing reception and playback. Internet permission supports the online features below. Zare does not request access to your contacts, phone SMS inbox or microphone; decoded DMR messages come from radio reception, not your phone's messages.
<!-- component:foxhunt:end -->
<!-- component:foxhunt:else-begin
The optional compass uses device orientation sensors locally for the sky view, antenna pointing and phone direction on maps. USB permission allows access to the selected SDR. Notification and optional exact-alarm permissions support radio controls and satellite reminders. Foreground-service and wake-lock permissions support ongoing reception and playback. Internet permission supports the online features below. Zare does not request access to your contacts, phone SMS inbox or microphone; decoded DMR messages come from radio reception, not your phone's messages.
component:foxhunt:else-end -->

## Network connections and external services

- Satellite orbital data: when an update is requested, or automatic updates are enabled, Zare requests orbital elements from [CelesTrak](https://celestrak.org/). Requests identify the selected satellite by catalogue number and include the app name/version. They do not include saved observer coordinates or received radio content. Automatic orbital updates may run in the background. You can disable automatic updates and import orbital data from a file instead.
- Online maps: when an online basemap is displayed, MapLibre requests map styles, tiles, fonts and related resources from [OpenFreeMap](https://openfreemap.org/) and services referenced by the map style. Providers receive the IP address and requested resources; tile requests indicate the geographic area being viewed. Zare draws received targets and satellite tracks locally rather than uploading them as a target feed. Online basemaps are enabled by default. The shared Map menu offers Online, Offline (downloaded areas only), and No basemap. Offline map downloads are explicit: the requested area, styles, tiles, fonts and icons are fetched from the same providers and saved in app-private storage. Providers can infer the selected area from those requests. Outside an explicit download, Offline and No basemap modes block map network requests. Downloaded areas are shared by all maps, can be deleted under Settings → Offline maps, and are excluded from settings backups.
- Landmark search: submitting a place name in Online map mode sends the text to Android’s geocoding provider, which may use a network service. Zare orders results near the saved observer on the device. Coordinate entry and map taps work without a name lookup.
- Online aircraft information: this optional ADS-B feature is off by default. When enabled and you select an aircraft or open its details, Zare sends that aircraft’s six-character ICAO address to [adsbdb](https://www.adsbdb.com/) to obtain registration, aircraft type, registered owner and country. Opening the details also requests a credited thumbnail from [Airport-Data](https://airport-data.com/) using the aircraft address and, when known, its registration; the thumbnail is loaded from that provider’s image host. Providers receive your IP address and an app name/version header. These requests do not include receiver/observer coordinates, callsigns, raw IQ/audio or your received packet history. Lookup results and a small thumbnail cache remain in memory only and disappear when the process ends. Disabling the feature cancels its pending requests and hides online results; offline reception and local playback continue normally. The on/off setting is stored locally and is included when radio settings are explicitly backed up. Online information does not replace received positions, tracks or packet counts.
- Network receivers: if you select an RTL-TCP receiver or an external driver, Zare connects to that endpoint to receive radio samples and send tuning/control commands. The endpoint operator can see the connection and commands. Only connect to endpoints you trust.
- Links and sharing: opening the project, privacy policy or other external links uses your browser or another app. Those services apply their own privacy policies. Copying information to the clipboard or exporting/sharing a file makes it available to the destination you choose.

External services may process or retain request logs in other countries under their own policies. Zare does not control their logging or retention. Offline USB reception and local playback do not require an online map or orbital download.

## Retention, deletion and security

Local settings and saved data remain until you change or delete them, clear the app's storage, or uninstall it. Temporary histories and caches may be replaced automatically. Moving an item to Trash does not permanently erase its file; use Empty Trash or permanent deletion where available.

Clearing app storage or uninstalling removes app-private data. Files exported to shared storage, a document provider or another app can remain and must be deleted separately. Ordinary Android automatic cloud backup/device transfer is disabled for Zare's app data; explicit user-created backups are separate.

Zare uses Android's app storage protections and the key encryption described above. Ordinary exports and recordings are not automatically encrypted. No storage or network mechanism guarantees absolute security. Keep sensitive recordings, backups and key-export passwords private.

## Support and public contributions

If you email the developer, the email address and information you send are used to respond and investigate the request, and may be retained as correspondence. Ask the privacy contact above to request deletion of correspondence held by the developer. Email providers may retain their own copies under their policies.

GitHub issues, Reddit posts and other public contributions are visible to their audiences and are governed by those platforms. Do not post private keys, personal recordings or sensitive decoded information publicly. The developer does not sell your personal information or use it for targeted advertising.

## Children

Zare is a general-purpose radio tool, not a service directed at children. It has no child account, advertising or analytics system. If you believe personal information about a child has been sent to the developer, contact the address above to request its deletion.

## Changes and contact

This policy may be updated when the app or its data practices change. The current version is published with the source repository and the effective date is shown above. For privacy questions or requests, contact [ioanghip@gmail.com](mailto:ioanghip@gmail.com).
