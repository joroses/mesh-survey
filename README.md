# Mesh Survey

Mesh Survey is a modified fork of [Meshtastic-Android](https://github.com/meshtastic/Meshtastic-Android) that works with Meshtastic® nodes. It adds a **signal survey**: while a survey runs, the app records every LoRa packet the connected node hears, with the phone's GPS position, and can export each session as CSV or upload it to a [SigSleuth](feature/survey/README.md) server. See [`feature/survey/README.md`](feature/survey/README.md) for how it works and which upstream files it changes.

<p align="center">
  <img src="feature/survey/docs/signal-survey.png" alt="The Signal survey screen: a Start button, and fields for a SigSleuth server's URL, user and password with automatic upload" width="300"/>
</p>

- **Modified work.** This fork has been modified from the upstream project since 2026-09: the signal survey, the app name, application ID and icons, and the source link on the About screen. The [commit history](https://github.com/joroses/mesh-survey/commits/feature/signal-survey) shows every change and its date.
- **Not affiliated.** Mesh Survey is not affiliated with, sponsored by or endorsed by Meshtastic LLC or the Meshtastic project. Please report problems with this fork [here](https://github.com/joroses/mesh-survey/issues), not to the Meshtastic project.
- **Trademark.** Meshtastic® is a registered trademark of Meshtastic LLC.
- **License.** Like the upstream project, this fork is licensed under the [GNU General Public License v3.0 or later](LICENSE). The source of every release is the tagged commit it was built from.

## Privacy

A signal survey is a record of where you were and when. Read this before you start one.

**What is recorded.** Nothing is recorded until you press Start in Settings → Advanced → Signal survey. While a survey runs, the app reads the phone's GPS once a second and, for every LoRa packet your node hears, saves a row in a database on the phone. Each row holds:

- the time to the millisecond
- your position: latitude, longitude, the fix's accuracy and age
- the signal: SNR, RSSI, hop counts and relay byte
- the packet's sender node, recipient node and packet ID. These are other people's node numbers.

Each session also saves your node's number and long name, and the radio settings. A busy mesh can produce several rows a second, so a session is a detailed track of your movements. A quiet mesh may produce none for minutes. Packets relayed over MQTT and packets from your own node are not recorded, and the app records nothing while the radio is disconnected.

**Where it goes.** The rows stay on the phone until you delete a session.

- **Upload:** only to a server whose address you enter yourself. Uploading is off until you enter one. Once you do, "Upload automatically" is on by default: everything recorded goes to that server every minute while you record, and again when a session ends. Uploads go over HTTPS, with the password in a header, never in the address.
- **CSV export:** goes wherever you choose to share the file.

The app has no server of its own: neither the author of this fork nor the Meshtastic project receives any survey data.

**The rest of the app** behaves like the upstream `fdroid` build. There is no analytics or crash reporting. It talks to your radio, to Meshtastic's servers (for example for firmware and device lists) and to the map tile providers you use, and to MQTT only if you enable it.

**If you run a server that others upload to,** you are collecting their location history. Tell them what you keep, for how long and who can see it. Where the GDPR applies, you need a lawful basis and a privacy notice of your own.

## Install

Mesh Survey isn't on Google Play or F-Droid. Download an APK from [Releases](https://github.com/joroses/mesh-survey/releases):

- **`arm64-v8a`:** almost every phone from the last several years.
- **`universal`:** if you're not sure. It's bigger, but runs on any phone.

It installs as its own app, next to the official Meshtastic app, and doesn't touch its data. It needs Android 8.0 or newer.

### On the phone

1. Open the downloaded APK, from the browser's downloads or a file manager.
2. Android asks you to allow that app to install apps. Tap **Settings**, turn on **Allow from this source**, and go back. The setting is called "Install unknown apps", under Settings → Apps → Special app access. You can turn it off again after installing.
3. Tap **Install**. Google Play Protect may warn that it doesn't recognise the app, because it isn't from Play. Tap **More details → Install anyway**.

### With ADB from a computer

1. Turn on **Developer options**: tap **Build number** in Settings → About phone seven times. Xiaomi phones use **MIUI version** or **OS version** instead.
2. In Developer options, turn on **USB debugging**. On Xiaomi phones, also turn on **Install via USB**, which needs a signed-in Xiaomi account.
3. Connect the phone, accept the prompt on its screen, and run:
   ```bash
   adb install androidApp-fdroid-arm64-v8a-release.apk
   ```

### Check the APK (optional)

The certificate's SHA-256 is at the end of [Build a release APK](#build-a-release-apk). Compare it with what [AppVerifier](https://github.com/soupslurpr/AppVerifier) shows on the phone, or `apksigner verify --print-certs` on a computer. If it doesn't match, don't install the APK.

### Updates

Install the newer APK over the old one, the same way: your sessions and settings stay. To be notified of new versions, add `https://github.com/joroses/mesh-survey` to [Obtainium](https://github.com/ImranR98/Obtainium). Android won't install an older version over a newer one, or an APK signed with a different key. Uninstalling deletes every survey session on the phone, so export or upload them first.

### Before a long survey

- Allow **precise** location. With approximate location only, a survey won't start.
- Allow notifications, so the survey's ongoing notification and its Stop button show.
- Phones that kill background apps can stop a survey while the screen is off. Under Settings → Apps → Mesh Survey → Battery, choose **Unrestricted** (on Xiaomi phones, **No restrictions**). On Xiaomi phones, also turn on **Autostart**.

## Build a release APK

You need the Android SDK (with `ANDROID_HOME` pointing at it) and any JDK 17 or newer to start Gradle. Gradle downloads the JDK 25 the build uses by itself.

1. **Create a signing key** once, and back it up together with its password. Without it, nobody can install an update over your app.
   ```bash
   mkdir -m 700 ~/keys
   keytool -genkeypair -v -keystore ~/keys/release.jks -alias release \
     -keyalg RSA -keysize 4096 -validity 10000 -dname "CN=your-name"
   ```
2. **Point the build at it** in `keystore.properties` at the repo root. Git ignores this file. Without it, the release build is unsigned and won't install.
   ```properties
   storeFile=/home/you/keys/release.jks
   storePassword=…
   keyAlias=release
   keyPassword=…
   ```
3. **Build the `fdroid` flavor.** First raise the `-survey.N` number in `VERSION_NAME_BASE` (`config.properties`) if this is a new release, so the About screen and bug reports show which build someone has; the official app never carries that suffix. The build needs no Google services. The `google` flavor adds Firebase and Google Maps, which only work with your own `google-services.json` and Maps API key.
   ```bash
   ./gradlew :androidApp:assembleFdroidRelease
   ```
   The APKs land in `androidApp/build/outputs/apk/fdroid/release/`: `universal` runs on any phone, while `arm64-v8a` and `armeabi-v7a` are smaller. On a machine with less than 16 GB of RAM, add `--max-workers=2 -Dorg.gradle.jvmargs=-Xmx3g`.
4. **Check the signature** before you share the APK:
   ```bash
   $ANDROID_HOME/build-tools/<version>/apksigner verify --print-certs \
     androidApp/build/outputs/apk/fdroid/release/androidApp-fdroid-universal-release.apk
   ```

Your build installs next to the official Meshtastic app, as a separate app. If you share a build of your own, also change `APPLICATION_ID` in `config.properties`. Android refuses an update signed with a different key, so two builds with the same ID and different keys can't replace each other on a phone. Releases from this repository are signed with a certificate whose SHA-256 is `9D:FC:DF:B6:38:50:56:A8:99:E1:FF:5D:4A:B5:F0:0F:B3:B0:D8:51:8D:4F:C0:10:1E:28:BD:AE:F2:14:84:94`.

The rest of this README is the upstream project's own and describes the official Meshtastic app.

---

The Meshtastic client for Android and Compose Desktop — an app for communicating over open-source mesh radios. For more information see [meshtastic.org](https://www.meshtastic.org). The device-side code lives in the [firmware repository](https://github.com/meshtastic/firmware).

## Features

Highlights of the 2.8 line:

- **Mesh network discovery** to surface nodes and channels around you, with **Mesh Beacon** invitations for joining nearby meshes.
- **Waypoint geofences** — draw zones on the map and get alerts when nodes cross them.
- **Secure key backup** — encrypted backup, restore, and delete for your device security keys.
- **NFC sharing** — write shared contacts and channels to NFC tags.
- **XEdDSA packet signing** indicators in the node and messaging UI.
- **Air-quality telemetry** — PM1.0, PM2.5, PM10, and CO₂ readings from supported sensors.
- **App Functions / system-AI integration** so on-device assistants can trigger common workflows.

## Get Meshtastic

The fastest way to get releases is [GitHub releases](https://github.com/meshtastic/Meshtastic-Android/releases); pair them with [Obtainium](https://github.com/ImranR98/Obtainium) for automatic updates.

With Obtainium installed, tap a link below on your phone to set it up with everything pre-configured. The `google` flavor adds Google Maps, Firebase Crashlytics, Datadog and the Google AI features; `fdroid` has none of them.

<!-- BEGIN GENERATED LINKS: obtainium/generate-links.py -->

| Channel | `google` flavor | `fdroid` flavor |
|---|---|---|
| **Latest release** | [Add](https://apps.obtainium.imranr.dev/redirect.html?r=obtainium%3A%2F%2Fapp/%7B%22id%22%3A%22com.geeksville.mesh%22%2C%22url%22%3A%22https%3A%2F%2Fgithub.com%2Fmeshtastic%2FMeshtastic-Android%22%2C%22author%22%3A%22meshtastic%22%2C%22name%22%3A%22Meshtastic%22%2C%22additionalSettings%22%3A%22%7B%5C%22apkFilterRegEx%5C%22%3A%5C%22google-release%5C%5C%5C%5C.apk%24%5C%22%2C%5C%22appName%5C%22%3A%5C%22Meshtastic%5C%22%7D%22%7D) | [Add](https://apps.obtainium.imranr.dev/redirect.html?r=obtainium%3A%2F%2Fapp/%7B%22id%22%3A%22com.geeksville.mesh%22%2C%22url%22%3A%22https%3A%2F%2Fgithub.com%2Fmeshtastic%2FMeshtastic-Android%22%2C%22author%22%3A%22meshtastic%22%2C%22name%22%3A%22Meshtastic%22%2C%22additionalSettings%22%3A%22%7B%5C%22apkFilterRegEx%5C%22%3A%5C%22fdroid-.%2A-release%5C%5C%5C%5C.apk%24%5C%22%2C%5C%22autoApkFilterByArch%5C%22%3Atrue%2C%5C%22appName%5C%22%3A%5C%22Meshtastic%5C%22%7D%22%7D) |
| **Open beta** | [Add](https://apps.obtainium.imranr.dev/redirect.html?r=obtainium%3A%2F%2Fapp/%7B%22id%22%3A%22com.geeksville.mesh%22%2C%22url%22%3A%22https%3A%2F%2Fgithub.com%2Fmeshtastic%2FMeshtastic-Android%22%2C%22author%22%3A%22meshtastic%22%2C%22name%22%3A%22Meshtastic%20Beta%22%2C%22additionalSettings%22%3A%22%7B%5C%22includePrereleases%5C%22%3Atrue%2C%5C%22filterReleaseTitlesByRegEx%5C%22%3A%5C%22-open%5C%22%2C%5C%22apkFilterRegEx%5C%22%3A%5C%22google-release%5C%5C%5C%5C.apk%24%5C%22%2C%5C%22appName%5C%22%3A%5C%22Meshtastic%20Beta%5C%22%7D%22%7D) | [Add](https://apps.obtainium.imranr.dev/redirect.html?r=obtainium%3A%2F%2Fapp/%7B%22id%22%3A%22com.geeksville.mesh%22%2C%22url%22%3A%22https%3A%2F%2Fgithub.com%2Fmeshtastic%2FMeshtastic-Android%22%2C%22author%22%3A%22meshtastic%22%2C%22name%22%3A%22Meshtastic%20Beta%22%2C%22additionalSettings%22%3A%22%7B%5C%22includePrereleases%5C%22%3Atrue%2C%5C%22filterReleaseTitlesByRegEx%5C%22%3A%5C%22-open%5C%22%2C%5C%22apkFilterRegEx%5C%22%3A%5C%22fdroid-.%2A-release%5C%5C%5C%5C.apk%24%5C%22%2C%5C%22autoApkFilterByArch%5C%22%3Atrue%2C%5C%22appName%5C%22%3A%5C%22Meshtastic%20Beta%5C%22%7D%22%7D) |

<!-- END GENERATED LINKS -->

What those two channels point at right now:

<!-- BEGIN GENERATED STATUS: obtainium/generate-links.py --refresh -->

| Channel | Currently | Released |
|---|---|---|
| **Latest release** | `v2.8.4` | 2026-11-04 |
| **Open beta** | `v2.8.5-open.2` | 2026-11-26 |

<!-- END GENERATED STATUS -->

Closed-beta and per-commit snapshot channels, importable config files, and the setup details are in [Test Builds & Obtainium](docs/en/developer/test-builds.md). These links, files and the table above are generated — see [`obtainium/`](obtainium/).

These providers are also available but may update more slowly.

[<img src="https://fdroid.gitlab.io/artwork/badge/get-it-on.png"
alt="Get it on F-Droid"
width="24%">](https://f-droid.org/packages/com.geeksville.mesh/)
[<img src="https://gitlab.com/IzzyOnDroid/repo/-/raw/master/assets/IzzyOnDroid.png"
alt="Get it on IzzyOnDroid"
width="24%">](https://apt.izzysoft.de/fdroid/index/apk/com.geeksville.mesh)
[<img src="https://github.com/machiav3lli/oandbackupx/blob/034b226cea5c1b30eb4f6a6f313e4dadcbb0ece4/badge_github.png"
alt="Get it on GitHub"
width="24%">](https://github.com/meshtastic/Meshtastic-Android/releases)
[<img src="https://play.google.com/intl/en_us/badges/static/images/badges/en_badge_web_generic.png"
alt="Get it on Google Play"
width="24%">](https://play.google.com/store/apps/details?id=com.geeksville.mesh&referrer=utm_source%3Dgithub-android-readme)

Google Play is the last of these to update. To [join the Play Store testing program](https://play.google.com/apps/testing/com.geeksville.mesh), opt in to become a tester.
If you encounter any problems or have questions, [ask us on the discord](https://discord.gg/meshtastic), [create an issue](https://github.com/meshtastic/Meshtastic-Android/issues), or [post in the forum](https://github.com/orgs/meshtastic/discussions) and we'll help as we can.

### Desktop

**Meshtastic Desktop** installers (macOS DMG, Windows MSI/EXE, Linux DEB/RPM/AppImage) are available from [GitHub Releases](https://github.com/meshtastic/Meshtastic-Android/releases). A Flatpak is available on [Flathub](https://flathub.org/apps/org.meshtastic.MeshtasticDesktop) (packaging repo: [flathub/org.meshtastic.MeshtasticDesktop](https://github.com/flathub/org.meshtastic.MeshtasticDesktop)).

## Documentation

Both sites are published to GitHub Pages. The site root carries the docs of the latest production release, `/main/` is rebuilt from `main` whenever a push changes the docs, and `/api/` is rebuilt from `main` daily and on each production release.

| Site | URL | Contents |
|---|---|---|
| **User & Developer Docs** | [meshtastic.github.io/Meshtastic-Android](https://meshtastic.github.io/Meshtastic-Android/) | Jekyll site with the user and developer guides |
| **API Reference** | [meshtastic.github.io/Meshtastic-Android/api](https://meshtastic.github.io/Meshtastic-Android/api/) | Dokka-generated KDoc for all public APIs |

### Generating Locally

**User & Developer Docs (Jekyll):**
```shell
./gradlew publishDocsSite -Pdocs.channel=root
BUNDLE_GEMFILE=docs/Gemfile bundle exec jekyll serve \
  --source build/_site --baseurl ""
```

**API Reference (Dokka):**
```shell
./gradlew :dokkaGeneratePublicationHtml
# Output: build/dokka/html/index.html
```

## Architecture

### Modern Android Development (MAD)
The app follows modern Android development practices, built on top of a shared Kotlin Multiplatform (KMP) Core:
- **KMP Modules:** Business logic (`core:domain`), data sources (`core:data`, `core:database`, `core:datastore`), and communications (`core:network`, `core:ble`) are entirely platform-agnostic, targeting Android and Compose Desktop, plus the opt-in Kotlin/Wasm browser build (`-Pmeshtastic.web=true`).
- **UI:** JetBrains Compose Multiplatform (Material 3) using Compose Multiplatform resources.
- **State Management:** Unidirectional Data Flow (UDF) with ViewModels, Coroutines, and Flow.
- **Dependency Injection:** Koin with Koin Annotations (K2 Compiler Plugin).
- **Navigation:** JetBrains Navigation 3 (Multiplatform routing with RESTful deep linking).
- **Data Layer:** Repository pattern with Room KMP (local DB), DataStore (prefs), and Protobuf (device comms). Protobuf models are consumed from the upstream `org.meshtastic:protobufs` Maven artifact, pinned in `gradle/libs.versions.toml`.

### Bluetooth Low Energy (BLE)
The BLE stack uses a multiplatform interface-driven architecture. Platform-agnostic interfaces live in `commonMain`, utilizing the **Kable** multiplatform BLE library to handle device communication on Android, Desktop and the web build (over Web Bluetooth). See [core/ble/README.md](core/ble/README.md) for details.

### Module Documentation

Most modules have their own README with details on their responsibilities, API surface, and internal design.

| Module | Description |
|---|---|
| [androidApp](androidApp/README.md) | Android application host — activity, manifest, flavors, root Koin graph |
| [desktopApp](desktopApp/README.md) | Compose Desktop host — window, transports, packaging |
| [webApp](webApp/README.md) | Kotlin/Wasm browser host, opt-in with `-Pmeshtastic.web=true`: building, running and hosting it |
| [core/domain](core/domain/README.md) | Business-logic use cases (radio config, sessions, exports) |
| [core/repository](core/repository/README.md) | Data & infrastructure contracts (RadioTransport, NodeRepository, ServiceRepository) |
| [core/takserver](core/takserver/README.md) | Meshtastic ↔ TAK (ATAK/iTAK) bridge — CoT server & conversion |
| [core/ble](core/ble/README.md) | Multiplatform BLE transport (Kable) |
| [core/network](core/network/README.md) | Internet comms: firmware metadata, map tiles, radio transports |
| [core/data](core/data/README.md) | Repository layer — orchestrates DB, network, and service data |
| [core/database](core/database/README.md) | Room KMP local persistence |
| [core/datastore](core/datastore/README.md) | DataStore preferences |
| [core/service](core/service/README.md) | Meshtastic Android service abstractions |
| [core/navigation](core/navigation/README.md) | Type-safe Navigation 3 route model |
| [core/resources](core/resources/README.md) | Centralized CMP string & drawable resources |
| [core/model](core/model/README.md) | Shared domain models |
| [core/ui](core/ui/README.md) | Shared UI components |
| [core/common](core/common/README.md) | Common utilities |
| [core/di](core/di/README.md) | Koin DI modules |
| [core/testing](core/testing/README.md) | Shared test fakes & utilities |
| [core/konsist](core/konsist/README.md) | Konsist architecture-rule tests (KMP boundary guards) |
| [core/nfc](core/nfc/README.md) | NFC support |
| [core/prefs](core/prefs/README.md) | Type-safe preferences over multiplatform DataStore |
| [core/barcode](core/barcode/README.md) | Barcode / QR scanning |
| [feature/messaging](feature/messaging/README.md) | Messaging UI feature |
| [feature/map](feature/map/README.md) | Map UI feature — shared state, policy, tile sources and the waypoint editor |
| [feature/map-maplibre](feature/map-maplibre/README.md) | MapLibre map surfaces shared by the `fdroid` flavor and Desktop |
| [feature/map-terrain](feature/map-terrain/README.md) | Offline terrain math (Terrarium decode, hillshade, contours) shared by both map stacks |
| [feature/coverage](feature/coverage/README.md) | Site Planner coverage computed in-process with ITU-R P.1812 (`kp1812`) |
| [feature/node](feature/node/README.md) | Node detail UI feature |
| [feature/settings](feature/settings/README.md) | Settings UI feature |
| [feature/firmware](feature/firmware/README.md) | Firmware update UI feature |
| [feature/intro](feature/intro/README.md) | Onboarding / intro UI feature |
| [feature/wifi-provision](feature/wifi-provision/README.md) | Wi-Fi provisioning UI feature |
| [feature/connections](feature/connections/README.md) | Device discovery & connection management (BLE / USB / TCP / WebSocket) |
| [feature/discovery](feature/discovery/README.md) | Mesh network discovery (scanner, AI summaries, Mesh Beacon) |
| [feature/docs](feature/docs/README.md) | In-app documentation browser with Chirpy AI assistant |
| [feature/widget](feature/widget/README.md) | Android home-screen Glance widget (live mesh stats) |
| [feature/xr](feature/xr/README.md) | Android XR spatial shell (Full Space, orbiter) |
| [baselineprofile](baselineprofile/README.md) | Macrobenchmark Baseline Profile generation for `:androidApp` |

## Translations

You can help translate the app into your native language using [Crowdin](https://crowdin.meshtastic.org/android).

## Integration

The app includes a built-in local TAK server, turned on with **Enable Local TAK Server** under **Settings → Advanced → TAK Server**. It runs a loopback-only TLS (mTLS) server on port 8089 so ATAK on the same device can connect directly and route its traffic over the mesh. See [TAK Integration](docs/en/user/tak.md).

## Building the Android App
> [!WARNING]
> Debug and release builds install side by side to ease development, but don't run both at once — force-quit the one you are not using.

Follow the [Android development guide](https://meshtastic.org/docs/development/android/) to set up your environment.

Note: when building the `google` flavor locally you will need a [Google Maps Android SDK API key](https://developers.google.com/maps/documentation/android-sdk/get-api-key) to use Google Maps. Create `secrets.properties` at the repo root and set `MAPS_API_KEY=…`. Without it the build still succeeds with the placeholder key from `secrets.defaults.properties`, but map tiles will not load. For example:
```properties
# secrets.properties
MAPS_API_KEY=your_google_maps_api_key_here
```

## Contributing guidelines

For detailed instructions on how to contribute, please see our [CONTRIBUTING.md](CONTRIBUTING.md) file.
For details on our release process, see the [RELEASE_PROCESS.md](RELEASE_PROCESS.md) file.
Forking or rebranding the app? Read [Forks and rebrands](CONTRIBUTING.md#forks-and-rebrands) first.

## Repository Statistics

![Alt](https://repobeats.axiom.co/api/embed/1d75239069a6d671fe0b8f80b2e1bf590a98f0eb.svg "Repobeats analytics image")

Copyright 2025-2026, Meshtastic LLC. GPL-3.0 license
