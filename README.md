<p align="center">
  <img src="art/ic_launcher_512.png" width="128" height="128" alt="LocalSend Legacy icon">
</p>

<h1 align="center">LocalSend Legacy</h1>

<p align="center">
  <a href="https://github.com/mdukasa/localsend-legacy/releases/latest">Download the APK</a> ·
  <a href="https://LSLegacy.vercel.app">Website</a> ·
  Built for Android 2.3 – 4.4 · runs on current Android too
</p>

<p align="center">
  <img src="docs/screenshots/hero.png" width="400" alt="Two Nexus 4 phones running LocalSend Legacy: one asking to accept three incoming files, one receiving them from a Windows PC">
</p>

A LocalSend-compatible file sharing app for old Android phones and tablets that the official app can't
run on: anything from Android 2.3 to 4.4, whatever the CPU. That includes ARMv6 phones like the HTC
Wildfire S, Galaxy Mini and Optimus One, as well as ARMv7, x86 (e.g. Atom-based Motorola and Asus
devices) and MIPS ones.

The official LocalSend is built with Flutter, which needs ARMv7+ and Android 5.0+. This app isn't a
recompile of that codebase. It's a small native Java app that speaks the same
[LocalSend protocol v2](https://github.com/localsend/protocol), so it shows up in, and can send to and
receive from, current LocalSend apps on Windows, macOS, Linux, Android and iOS. It has no native code,
so one APK runs on every CPU architecture.

![LocalSend Legacy on Android 2.3, 4.1 and 4.4](docs/screenshots/versions.png)

## Screenshots

On Android 4.4 (KitKat), with the Holo theme:

![Choosing files, an incoming transfer, a transfer in progress and the receive history on Android 4.4](docs/screenshots/features.png)

On Android 2.3 (Gingerbread):

![Choosing files, the send menu, a transfer in progress and the receive history on Android 2.3](docs/screenshots/features-gingerbread.png)

## Compatibility

| Android | Status |
|---|---|
| 2.3 – 2.3.7 (API 9–10) | Supported. Tested on the 2.3.7 x86 emulator: send file, send text, receive |
| 3.x (API 11–13) | Supported. Tested on the 3.2 ARM emulator: send file, receive |
| 4.0 – 4.3 (API 14–18) | Supported. Tested on an HTC Wildfire S (ARMv6, CM 10.1 / 4.2.2) |
| 4.4 (API 19) | Supported. Tested on the 4.4.2 x86 emulator: send text, receive |
| 5.0 – 17 (API 21–37) | Works, mainly for trying out the retro UI. For everyday use you probably want the [official app](https://localsend.org). Tested on the 5.0.2 and 17 x86 emulators: send file, send text, receive. On Android 6+ it asks for storage access, and on 13+ for notifications |

Specific fixes for old Android versions:
- Android 2.x ships its own, older BouncyCastle library. The app's copy is renamed at build time so the two can't collide.
- Android 4.3 and older can seed `SecureRandom` badly, so the app reads `/dev/urandom` directly for its keys and transfer tokens.
- Many 2.x phones have no app that can pick arbitrary files, so there's a built-in file browser ("Send files from storage").
- Devices on Ethernet or USB tethering (TV boxes, some tablets) work too. The app falls back to those networks when there's no Wi-Fi.

## Features

- Discovery via multicast (224.0.0.167:53317). **Refresh** also scans the subnet over HTTP, for networks that drop multicast
- **Add by IP** for devices discovery can't find: a full address, `address:port`, or just the last
  number (`#20`) for one on your own network
- **Favourites**: long-press a device to add it. Favourites stay in the list and are contacted directly,
  even when discovery can't see them, and their new address is remembered when it changes
- **Require PIN** to receive (Settings), like LocalSend's. Sending to a device that requires a PIN asks
  for it
- Receive files, with an accept/decline prompt or auto-accept. Files go to `Download/LocalSend/`
- Receive text messages
- **History** of the last 30 files and messages received, like LocalSend's. Tap one to open it, or
  long-press to show it in its folder, see its details or remove it. **Open folder** browses
  `Download/LocalSend/`, so phones without a file manager can still reach what they received
- Send files from the built-in file browser, another app's picker, or any app's **Share** menu, and send text.
  Long-press a folder in the file browser to send all of it, sub-folders included
- **Check for updates** in Settings: downloads the newest release from GitHub, checks it against
  GitHub's SHA-256 and opens the installer. It brings its own TLS and root certificates, so it works on
  Android 2.3, and still connects when an old phone's clock has reset to 1980
- Runs in the background as a foreground service, with progress notifications. Its notification has
  a **Stop** button (Android 4.1+), and on Android 14+ swiping it away stops the app too
- A spinning glass orb in the header, a nod to modern LocalSend's receive screen. Its original
  live-drawn version is preserved as a standalone demo in
  [Glass Orb](https://github.com/mdukasa/glass-orb-demo)

<p align="center">
  <img src="docs/orb.webp" width="180" alt="A green glass orb inside a slowly turning ring of glass segments">
</p>

## How it works on old Android

| Problem | What this app does |
|---|---|
| Flutter needs ARMv7 and API 21+ | Plain Java/Dalvik with minSdk 9 and no native libraries |
| LocalSend's HTTPS server only offers AES-GCM / TLS 1.2+, which Android 4.x doesn't have | Bundles BouncyCastle's pure-Java TLS 1.2/1.3 for outgoing connections and prefers ChaCha20, which is faster without AES hardware |
| LocalSend 1.18+ requires a TLS **client certificate** | Generates a self-signed ECDSA P-256 identity on first launch. Its SHA-256 is our fingerprint |
| Serving TLS from a 600 MHz phone is slow | Announces `"protocol": "http"`, so peers send to us over plain HTTP |

When we send to an HTTPS peer whose fingerprint we already know, its server certificate is pinned to
that fingerprint.

Not implemented yet: the browser "share via link" download API, and an HTTPS server mode.

## Build

Requires JDK 17 and the Android SDK (platform 34, build-tools 34).

```
./gradlew assembleRelease
```

The APK is written to `app/build/outputs/apk/release/app-release.apk`. Release builds are signed with
the debug key and shrunk with R8. Without R8, BouncyCastle goes over the 64K-method dex limit.

## License

Apache-2.0, the same license as LocalSend. This is an unofficial project, not affiliated with the
LocalSend team.

## AI Disclaimer

Claude with Opus 5 has been used to help with developing this app.
