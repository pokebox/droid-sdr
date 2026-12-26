# droidSDR

[简体中文](README.md) · **English**

A native software-defined radio client for Android: drives HackRF, RSP1, RTL-SDR and PlutoSDR directly over USB OTG, with spectrum/waterfall display, multi-channel demodulation, recording and IQ playback transmission, ADS-B, POCSAG and SSTV decoding, plus a LAN web console.

![Platform](https://img.shields.io/badge/platform-Android%208.0%2B%20%7C%20arm64--v8a-lightgrey)
![Version](https://img.shields.io/badge/version-1.2.7%20(121)-blue)
![Kotlin](https://img.shields.io/badge/Kotlin-Jetpack%20Compose-7F52FF?logo=kotlin&logoColor=white)
![C++](https://img.shields.io/badge/C%2B%2B-17-00599C?logo=cplusplus&logoColor=white)
[![License](https://img.shields.io/badge/license-GPL--3.0-orange)](LICENSE)

[Build & Signing](docs/BUILD.md) · [License](LICENSE) · [Third-party Notices](NOTICE)

![droidSDR receiving 100.8 MHz FM broadcast in landscape on a tablet](docs/img/fm-1008.jpg)

*Tablet in landscape: channel settings on the far left (WFM, 150 kHz bandwidth, single channel); spectrum and waterfall of 100.8 MHz on the right.*

## What it is

droidSDR turns an Android phone into a hardware-connected SDR receiver and signal analysis tool. The UI is built with Kotlin / Jetpack Compose and the engine with C++; DSP and USB drivers run locally with no desktop PC or network source required.

Inspired by the desktop SDR application [SDR++](https://github.com/AlexandreRouma/SDRPlusPlus); some DSP and RDS code is derived from it (GPL-3.0). See [Acknowledgements](#acknowledgements) and [NOTICE](NOTICE).

- **Four USB device families**: HackRF (half-duplex TX/RX), RSP1 / MSi2500 (including third-party clones), RTL-SDR (RTL2832U + R820T / R828D / E4000), PlutoSDR (ADALM-PLUTO / AD9363, IIO-over-USB direct, 1T1R full-duplex TX/RX).
- **8 demodulation modes**: NFM, WFM, AM, DSB, USB, LSB, CW, RAW; up to 50 concurrent VFOs, each with independent frequency, mode, bandwidth, squelch and volume.
- **Extended decoding**: ADS-B (1090 MHz aircraft messages and map), POCSAG paging (including railway train-approach warning parsing), SSTV (14 modes, RX/TX) and band-limited scanning.
- **Recording, playback and transmit**: raw IQ recording, channel audio recording (WAV / OGG Opus), mixer and internal mix recording; HackRF and PlutoSDR support push-to-talk, SSTV over the air and IQ file playback transmission (HackRF half-duplex, PlutoSDR full-duplex).
- **Remote control**: single-port LAN web console (HTTP + WebSocket on port 8090) and a rigctld service (port 4532, for Doppler tracking from [Look4Sat](https://github.com/rt-bishop/Look4Sat) and similar satellite trackers).
- **Multilingual UI**: 14 interface languages built in (简体中文, English, 日本語, Deutsch, Español, Português, Русский, Français, 한국어, Italiano, Polski, ไทย, Türkçe, Bahasa Indonesia); follows the system language by default and switches instantly from the drawer without interrupting reception — see [Interface Languages](#interface-languages).
- **Receive-first**: transmit is off by default and requires enabling the master switch and accepting the in-app safety notice; only devices with a transmit chain (HackRF and PlutoSDR) show transmit entry points. Transmit is for testing and learning only, and only where legally authorized — see [Transmit Features and Disclaimer](#transmit-features-and-disclaimer).

## Download and Installation

Prebuilt APKs are published on the [GitHub Releases](https://github.com/pokebox/droid-sdr/releases) page; download the asset matching your version. You can also build from source: `tools/build_release.sh` produces all four variants in one run:

| Variant | Map | Dependencies | Use case |
|---|---|---|---|
| `droidSDR-<version>-amap-release-<time>.apk` | AMap 3D / OpenStreetMap / lat/lon grid | AMap SDK + your own key | Full version (recommended for daily use) |
| `droidSDR-<version>-grid-release-<time>.apk` | OpenStreetMap / lat/lon grid | None | Open-source version (no key, freely redistributable) |
| `droidSDR-<version>-amap-debug-<time>.apk` | AMap 3D / OpenStreetMap / lat/lon grid | Same as above | Full-version debugging |
| `droidSDR-<version>-grid-debug-<time>.apk` | OpenStreetMap / lat/lon grid | None | Open-source debugging |

Requirements: Android 8.0 (API 26) or later, arm64-v8a. Both variants have identical features and differ only in map backend: `amap` is the full version with the AMap 3D basemap (AMap SDK and key required) and also supports OpenStreetMap tiles and the offline lat/lon grid; `grid` is the open-source version without the AMap SDK, offering OpenStreetMap tiles and the offline lat/lon grid. A "Basemap" dropdown in the map top bar switches at any time: the full version offers AMap / OpenStreetMap / lat/lon grid, the open-source version offers OpenStreetMap / lat/lon grid, and the choice is remembered. OpenStreetMap mode needs no key, fetches tiles on demand and caches them in the app cache directory for 30 days (capped at 256 MB), with usage shown and a clear button under "Map cache" in the drawer; clearing app cache in system settings also removes the map data; it automatically falls back to the self-drawn lat/lon grid when offline. The AMap jar and key are not committed; when missing, the build falls back to the `grid` variant. The AMap SDK is proprietary software, is not part of this repository's source, and is not covered by the project's GPL-3.0 license; the `amap` variant is built by users who obtain the SDK themselves and its binaries are governed by the AMap developer license. The freely redistributable open-source artifact is the `grid` variant without proprietary SDKs.

Installation: copy the APK to the phone, open it with a file manager and allow installation from unknown sources (sideloading). When `keystore.properties` is configured, release and debug builds are signed with the same release key; the app verifies the signing certificate fingerprint at startup and refuses to run if repackaged or re-signed. See [docs/BUILD.md](docs/BUILD.md) for build and signing details.

## Quick Start

1. Connect the device and antenna over OTG, launch droidSDR and grant USB access to the device when prompted.
2. Open the side drawer, pick the detected device under "Device" and tap "Connect".
3. Drag on the spectrum to tune and pinch to zoom; you can also enter a frequency directly (unit suffixes such as `145.5 MHz` or `433920 kHz` are supported).
4. Switch to the "Demodulation" tab to choose mode, bandwidth, squelch and volume; mode and tuning step are auto-matched to the band by default.
5. Tap "+" on the channel strip to add a VFO (up to 50); open the mixer in the top-right corner to adjust per-channel volume, mute, solo and recording.
6. Use the "Record" tab for IQ recording and file management, or start channel audio recording from a channel or the mixer.
7. Extended decoding: for ADS-B, set the sample rate to 2 MS/s first, then enable it in the "ADS-B" tab; the SSTV and POCSAG tabs provide their own switches and outputs.
8. Web control: enable the service under "Web control" in the drawer, then open `http://<phone LAN IP>:8090` in a browser; set up login authentication first.

## Interface Languages

The app follows the system language by default: Chinese-family locales (`zh`, Cantonese `yue`, etc.) show Chinese, locales in the supported list show that language, and all other languages default to English. You can also pin a language under "Language" at the bottom of the side drawer; the change applies instantly without interrupting reception and is kept across restarts.

Supported languages: `简体中文`, `English`, `日本語`, `Deutsch`, `Español`, `Português`, `Русский`, `Français`, `한국어`, `Italiano`, `Polski`, `ไทย`, `Türkçe`, `Bahasa Indonesia`.

UI strings are keyed by the Chinese source text; each language has its own lazily loaded translation table, falling back to English and then to Chinese. Switching languages recomposes the UI in place without recreating the Activity. On non-Chinese locales, ADS-B airline and aircraft type names use the English official names from the offline database.

## Supported Devices

| Device | USB ID | Sample rates | Analog bandwidth | Gain and power | Transmit |
|---|---|---|---|---|---|
| HackRF | `1d50:*` | 2 / 4 / 5 / 8 / 10 / 16 / 20 MS/s | MAX2837, 17 steps + Auto | LNA 0–40 dB (8 dB steps), VGA 0–62 dB (2 dB steps), AMP +14 dB, Bias Tee | Yes, half-duplex |
| RSP1 / MSi2500 (including clones) | `1df7:*` | 1.536 / 2 / 2.4 / 3.2 / 4 / 6 / 8 / 10 MS/s | MSi001, 8 steps (200 kHz–8 MHz) | Baseband 0–59 dB, LNA attenuation −24 dB, mixer attenuation −19 dB | Receive only, no Bias Tee |
| RTL-SDR (RTL2832U) | `0bda:2832` / `0bda:2838` | 1.024 / 1.2 / 1.536 / 2 / 2.048 / 2.4 / 3.2 MS/s | None (set by tuner and sample rate) | Tuner 0–49.6 dB (auto / manual, driver snaps to supported steps), Bias Tee | Receive only |
| PlutoSDR (ADALM-PLUTO) | `0456:b673` | 2.56 / 3.84 / 5.12 / 7.68 / 10.24 / 15.36 / 20.48 / 30.72 / 61.44 MS/s (all valid AD9361 integer divisions of 61.44 MHz) | AD9363 analog low-pass, 6 steps (Auto / 1 / 2 / 4 / 8 / 16 MHz) | Manual hardware gain −10–71 dB, slow_attack auto gain | Yes, full-duplex (TX attenuation 0–89 dB; RX/TX share sample rate and USB 2.0 bandwidth) |

Notes:

- USB OTG direct connection only; network sources such as rtl_tcp, SpyServer, SDR++ server and SoapySDR are not supported.
- RSP1 uses the open-source [libmirisdr](https://github.com/f4exb/libmirisdr-4) driver rather than the official SDRplay API, so it works with clones outside the official whitelist; USB transfers prefer BULK with a 128 KB URB.
- PlutoSDR does not link libiio: the native layer talks to the device's IIO-over-USB interface over libusb and implements the minimal iiod text protocol subset for RX and TX (PRINT / READ / WRITE / OPEN / READBUF / WRITEBUF), parsing the context XML at open time to locate the AD9361 PHY, cf-ad9361-lpc (RX) and cf-ad9361-dds-core-lpc (TX) channels. RX uses pipe 1 and TX uses pipe 2 concurrently for 1T1R full-duplex: TX has its own TX_LO and the RX stream keeps running. AD9361 shares one sampling clock between RX and TX, so PTT/SSTV modulation follows the current RX sample rate and IQ playback temporarily switches to the file rate (and restores it) when they differ. USB is USB 2.0 High Speed with shared RX/TX bandwidth. The AD9361 clock chain only accepts integer divisions of 61.44 MHz with a 25 MHz ADC clock floor, so all valid steps from 2.56 to 61.44 MS/s are exposed with no artificial cap; whether a step runs at full rate depends on the host USB controller and the device-side iiod READBUF throughput (this tablet measures about 6.05 MS/s with 65536-frame blocks and 5.51 MS/s with 32768-frame blocks, so 7.68 MS/s and above underrun here; USB 2.0 theoretical limit is about 10 MS/s ≈ 40 MB/s). Other requests are rejected by the driver (native layer snaps to the nearest valid rate). 2.56–3.84 MS/s is recommended for full-duplex. TX power is controlled by 0–89 dB attenuation (0 = maximum output, default 10 dB).
- The PlutoSDR RFIC is an **AD9363** (1T1R, natively 325–3800 MHz and 20 MHz bandwidth), not an AD9361. On open, the native layer reads `frequency_available` on `altvoltage0` / `altvoltage1` and reports the real tuning range to the controller; drag tuning, step buttons, direct entry and restored channel frequencies are all clamped to that range, so out-of-range RX_LO writes no longer fail with -EINVAL while the UI and engine pretend to have moved (as reported by the device; the tablet test unit reports 70–6000 MHz after the firmware extension and receives 107.5 MHz FM broadcast). If the firmware has been converted to AD9364 using ADI's range-extension procedure (U-Boot: `fw_setenv attr_name compatible; fw_setenv attr_val ad9364; pluto_reboot reset`), the same code reads 70–6000 MHz and unlocks low bands such as FM broadcast; this depends on the firmware and is not performed by the app.
- "Disconnect" does not release the USB handle; it only stops streaming. The device is really closed when the app exits or you switch devices. While droidSDR is running it holds the device and other SDR software cannot open it; see section 5.1 of [docs/BUILD.md](docs/BUILD.md).
- Sample rate steps for all four devices come from the hardware capability table; the UI and the web `/api/state` `source.caps` use the same data.

## Demodulation Modes

| Mode | Default bandwidth | Range | Dedicated controls |
|---|---|---|---|
| NFM | 12.5 kHz | 1–50 kHz | Demod low-pass, de-emphasis, FM IF noise reduction |
| WFM | 150 kHz | 50–250 kHz | Stereo, RDS (PS / RadioText / PI / PTY), de-emphasis, 15 kHz low-pass, 300 Hz high-pass, FM IF noise reduction |
| AM | 10 kHz | 1–15 kHz | Carrier AGC / audio AGC, AGC attack and release |
| DSB | 4.6 kHz | 1–12 kHz | AGC attack and release |
| USB | 2.8 kHz | 0.5–12 kHz | AGC attack and release; reference point at the lower sideband edge |
| LSB | 2.8 kHz | 0.5–12 kHz | AGC attack and release; reference point at the upper sideband edge |
| CW | 200 Hz | 50–500 Hz | Sidetone 250–1250 Hz, AGC |
| RAW | 48 kHz | Fixed | Raw IQ output directly as audio |

Common signal processing and channel parameters:

- **Front end**: decimation 1×–64× (downsampling in the IQ domain to cut CPU and FFT cost), IQ correction (suppresses 0 Hz LO leakage), tuning offset (`±120 MHz`, `±9.75 GHz` presets and custom values for converters / LNBs).
- **Noise reduction and squelch**: noise blanker (impulse noise, strength 1.5–8), four squelch modes (Off / Power / CTCSS mute / CTCSS decode, 51 standard CTCSS tones), FM IF noise reduction (presets NOAA APT, Voice, Narrow Band; NFM / WFM only).
- **Post-demod processing**: de-emphasis 22 / 50 / 75 µs (can be off), AGC attack 1–200 ms and release 1–20 ms (AM / DSB / USB / LSB / CW), CW sidetone.
- **Channel control**: independent tuning step (1 Hz–1 MHz), speaker output delay 10–20000 ms, volume, mute, solo and channel color.

## Extended Decoding

### ADS-B (1090 MHz)

- Sample rate must be at least 2 MS/s; enabling ADS-B occupies the full bandwidth, tunes to 1090 MHz and pauses audio channels (HackRF / RSP1 / RTL-SDR use 2 MS/s, PlutoSDR uses 2.56 MS/s).
- The demodulator subtracts the per-block mean of I and Q, removing residual zero-IF DC offset (LO leakage / ADC mismatch) that would otherwise compress the high-low envelope difference of the PPM pulses.
- The panel offers a three-way "LO offset" control (−500 kHz / Center / +500 kHz): the LO moves 500 kHz away from 1090 MHz so the DC offset no longer sits at the signal centre (the signal shifts 500 kHz the other way in the waterfall); the sample rate automatically rises to the smallest rate that still covers the shifted band (PlutoSDR 3.84 MS/s, HackRF / RSP1 4 MS/s; RTL-SDR has no such rate and hides the option).
- Demodulation and decoding are derived from [dump1090](https://github.com/antirez/dump1090) and handle DF11 / 17 / 18 messages: ICAO address, callsign, altitude, position (global and local CPR decoding), ground speed, trail, vertical rate, squawk and signal strength.
- The target list shows airline, aircraft type, registration, category, signal strength (per-frame smoothed plus peak) and message count; the offline airline and aircraft type databases ship with the app.
- The aircraft map supports the AMap 3D basemap (full version), OpenStreetMap online tiles (no key required, falling back to the self-drawn lat/lon grid offline) and a fully offline lat/lon grid, switchable at any time from the basemap dropdown in the map top bar, altitude-graded trail colors, vertical thinning, an antenna coverage layer, metric / imperial units, and north-up / follow-phone modes.
- Location permission is used only to compute a target's bearing and distance relative to the phone and for local single-frame CPR decoding; without it ADS-B still works, just without distance and bearing.
- With web control enabled, target data is available at `/data/aircraft.json` (field layout matches dump1090-fa's `aircraft.json`).

### POCSAG Paging

- Automatically detects 512 / 1200 / 2400 bps and decodes both numeric and alphanumeric messages.
- The "Railway" view parses train approach warning (LBJ) messages: message type, train number, train class, kilometre post (e.g. `K1176+100`), time synchronization and onboard extension fields.
- NFM with 12.5 kHz bandwidth and de-emphasis off is recommended.

### SSTV (Slow-Scan Television)

- 14 modes: Martin M1 / M2, Scottie S1 / S2 / DX, Robot 36 / 72, PD 50 / 90 / 120 / 160 / 180 / 240 / 290, Wraase SC2-180.
- Receive: source can be a radio channel or the microphone; supports forced-mode decoding, auto-detection, continuous decoding, auto-save, image capture and WAV file decoding.
- Transmit: pick an image and send it over the radio, or through the speaker / loopback for testing; can be saved as WAV. Radio transmission is subject to the master transmit switch and device transmit capability.

### Scanner

- Configure start/end frequency, step, passband ratio, tuning wait, dwell time and absolute level threshold within the currently visible span.
- Stops on a hit and resumes once the level falls below threshold for longer than the dwell time; counts cumulative hits.

## Highlights

- **Spectrum and waterfall**: FFT 1024–65536, refresh rate 10 / 20 / 30 / 60 rows per second, windows Rectangular / Blackman / Nuttall; per-bin peak hold, dB-domain smoothing, auto / manual range, waterfall time axis; four colormaps (Turbo, Viridis, GrayScale, Deep Cold); bookmarks can overlay the top or bottom of the spectrum and jump when tapped.
- **Frequency scale and band plan**: built-in band plan draws colored band strips and auto-matches demodulation mode and tuning step while tuning; the band plan supports CSV import, export and restoring the built-in table; frequency unit can be Auto / Hz / kHz / MHz.
- **Multi-channel and mixer**: up to 50 VFOs demodulated and mixed in parallel; the mixer shows per-channel dBFS level, fader, mute, solo and recording, with the master fader mapped to system media volume, plus master mute and internal mix recording (MIX channel).
- **IQ recording and transmit**: records raw full-bandwidth IQ (1:1, no resampling, WAV with a sidecar storing the frequency); files support rename, move, share and trash undo. HackRF can replay-transmit using the parameters from the file header; reception pauses during transmission and restores previous settings afterwards.
- **Channel audio recording**: WAV (PCM16, selectable sample rate and mono) or OGG (Opus, 48 kHz, requires Android 10+ and a system Opus encoder); supports skipping digital silence, multi-channel parallel recording and a custom save folder (SAF). If the device is unplugged, recording is finalized automatically and reported as "Auto-saved".
- **Push-to-talk (PTT)**: available in NFM / WFM / AM / DSB; supports TX volume auto AGC, NFM deviation (2.5 / 4 / 5 kHz), CTCSS tones, frequency trim, gain / AMP adjustment and a 1 kHz test tone.
- **Master transmit switch**: off by default; must accept the safety notice before enabling; PTT, SSTV over the air and IQ playback share the same switch; RSP1 / RTL-SDR show no transmit entry points. PlutoSDR is full-duplex: reception continues while transmitting, and the UI shows a full-/half-duplex hint per source.
- **Bookmarks and channel groups**: bookmarks support folders, names and notes, and restore mode and bandwidth when applied; JSON import/export, with 5-second undo for deletion and moves. Channel groups save channel sets, view range and hardware center; temporary groups can also be created from the visible range.
- **Web control**: HTTP API and WebSocket on the same port (8090); the built-in console covers channels, devices, display, recording, scanner, groups and the aircraft map (Leaflet, optional AMap or OpenStreetMap online tiles); supports a custom frontend folder and export of the `index.template.html` template; optional authentication (HTTP Basic, `X-Api-Key: base64(user:pass)` or `?api_key=`). The service switch is persisted and restored after app restart; all transmit commands are explicitly rejected.
  Script example: `curl "http://<phone IP>:8090/api/cmd?action=setFreq&hz=145800000"`.
- **rigctld satellite link**: exposes a rigctld service on `0.0.0.0:4532` so [Look4Sat](https://github.com/rt-bishop/Look4Sat) and similar trackers can drive the current channel's frequency and mode; must be enabled manually and is unavailable in ADS-B mode.
- **External input mapping**: keyboard, gamepad and Bluetooth inputs bound to actions (tuning, view, channel, audio, record, mode), with tap / hold ratios, step counts, stick deadzone and max rate, trigger channel arbitration and Bluetooth takeover policy.
- **Appearance and keep-alive**: dark / light themes; keeps running during reception via a foreground service (`mediaPlayback`) and `PARTIAL_WAKE_LOCK`.
- **Integrity check**: compares the signing certificate SHA-256 at startup and blocks re-signed or repackaged builds.
- **License and version**: the drawer footer shows the current version and a `LICENSE` entry; the licenses page lists the app's GPL-3.0 notice, version info, third-party component list and full license texts.

## Building from Source

Environment: JDK 17, Android SDK Platform 35, CMake 3.22.1, Gradle 8.14, ABI arm64-v8a. The repository does not commit the Gradle wrapper; provide Gradle yourself or generate the wrapper first.

```bash
./tools/fetch_amap_sdk.sh          # optional: fetch the AMap SDK (not committed)
./tools/build_release.sh           # {full, open-source} × {release, debug}
./tools/build_release.sh debug     # amap debug only
```

`-PwithNative` must not be omitted (the script already includes it); otherwise `libsdrhost.so` is not bundled into the APK and hardware cannot be opened. See [docs/BUILD.md](docs/BUILD.md) for the AMap key, signing configuration, native dependency rebuilds and common build errors.

## Transmit Features and Disclaimer

> **Warning**: Radio transmission is strictly regulated by law. The transmit features of this app are **for testing and learning only** and only for lawfully authorized scenarios. Do not enable them without authorization, and do not use them for operational communications, commercial operation or any illegal activity. Before enabling the master switch you must read the in-app "Radio Transmission · Safety Notice" and scroll to the bottom to confirm.

- **Scope**: Transmit features are for testing and learning only; they are not an operational communication tool and do not imply that the developers endorse any specific transmit use.
- **Receive by default**: The master transmit switch is off by default; only devices with a transmit chain (HackRF and PlutoSDR) show transmit entry points, while RSP1 / RTL-SDR provide no transmit. PTT, SSTV over the air and IQ playback share the same master switch; turning it off stops any transmission immediately.
- **Legal prerequisites**: Obtain a radio station license and frequency assignment according to law, use type-approved transmitting equipment, and do not alter approved frequency, power, bandwidth or antenna parameters. When using amateur bands, hold the appropriate operator certificate and transmit callsigns as required. Transmit only within the scope authorized to you or to the rights holder.
- **Prohibited conduct**: Do not transmit on, or cause interference to, frequencies allocated to aviation, railways, maritime, police, fire, emergency, power, broadcasting, satellite, radio astronomy or other dedicated services. Do not transmit near sensitive areas such as airports, stations, ports or military zones. Do not interfere with, suppress or impersonate lawful radio services of others, and do not transmit false callsigns or illegal content.
- **Testing advice**: Prefer a dummy load or shielded enclosure; stop transmitting immediately if interference is suspected.

**Disclaimer**

- This app is provided under GPL-3.0 "as is", without any express or implied warranty, including merchantability, fitness for a particular purpose and non-infringement.
- Developers and contributors provide software tools only; they do not apply for or provide radio station licenses, frequency assignments or equipment type approval, and do not participate in, control, review or approve any user's specific transmissions.
- Enabling the master transmit switch or performing any transmission means you have read, understood and agreed that you independently judge the legality and safety of your transmissions and bear all legal responsibility and consequences.
- To the maximum extent permitted by law, developers and contributors are not liable for any direct or indirect loss, radio interference, equipment damage, administrative penalty, civil damages or criminal liability arising from use, misuse or inability to use the transmit features.
- If you do not agree to these terms, do not enable the master transmit switch and stop using the related features.

## Known Limitations

- Android 8.0+ and arm64-v8a only; no desktop, iOS or 32-bit builds.
- USB direct connection to HackRF / RSP1 / RTL-SDR / PlutoSDR only; network SDR protocols (including Pluto's `ip:` network IIO interface) are not supported, and offline "receive" playback from IQ files is not supported (only IQ recording and transmit playback).
- Transmit is supported on HackRF (half-duplex) and PlutoSDR (1T1R full-duplex sharing sample rate and USB 2.0 bandwidth); RSP1 / RTL-SDR are receive-only. Pluto/NanoSDR transmit requires firmware exposing `cf-ad9361-dds-core-lpc` and three iiod USB pipes (default `--nb-pipes 3`, six bulk endpoints); otherwise reception still works.
- ADS-B occupies the full bandwidth and pauses audio channels; only DF11 / 17 / 18 messages are handled. HackRF / RSP1 / RTL-SDR use 2 MS/s; the PlutoSDR clock chain cannot produce exactly 2 MS/s, so it uses 2.56 MS/s with a native demodulator that samples interpolated magnitudes at 0.5 µs symbol centres (no integer decimation required). The demodulator subtracts the per-block IQ mean; the ADS-B panel can additionally apply an LO offset of ±500 kHz (raising the rate to 3.84 / 4 MS/s to keep the shifted sidebands in band), moving residual zero-IF DC away from the signal centre.
- No digital TV or digital voice decoding such as DVB, DMR, P25 or D-STAR; FLEX paging is not supported either.
- The AMap basemap requires your own key (full version only); the OpenStreetMap basemap needs no key but requires network access and caches loaded tiles in the app cache directory, showing the black background with a lat/lon grid when offline; the lat/lon grid basemap works fully offline.
- While the app is running it holds the USB handle of the connected device; "Disconnect" does not release it. It is released only when the app exits or you switch devices, so other SDR software cannot use the device in the meantime.
- Web control is plain HTTP / WebSocket on the LAN with no HTTPS; without authentication, any host on the LAN can read state and change receive parameters (transmit commands are rejected).
- The built-in web console (`assets/web/`) and Chinese-specific data such as railway LBJ messages and locomotive types are currently Chinese-only and do not follow the interface language.

## Privacy and Permissions

- No accounts, ads, analytics or telemetry; by default the app does not access the internet.
- Network access is used only for online map tiles (the AMap or OpenStreetMap basemap in the full version, the OpenStreetMap basemap in the open-source version, and AMap / OpenStreetMap tiles in the built-in web console) and local LAN services; web control (8090) and rigctld (4532) are both enabled by the user.
- Location permission is used only for ADS-B relative bearing and distance calculation and local single-frame CPR decoding; location data is never written to disk or sent over the network.
- Microphone permission is used for push-to-talk and SSTV microphone reception; storage / media audio permissions are used to list recording files in a custom folder and to choose a save location.
- Foreground service, notification and wake lock permissions are used for keep-alive during reception and to show recording status.
- Transmit features are off by default and require explicitly enabling the master switch and accepting the in-app safety notice; see [Transmit Features and Disclaimer](#transmit-features-and-disclaimer) for user compliance obligations and the limits of responsibility.

## License and Third-party Components

droidSDR is released under the GNU General Public License v3.0 (GPL-3.0); the full terms are in [LICENSE](LICENSE) at the repository root, and the in-app copy is `app/src/main/assets/licenses/LICENSE`.

The app contains or links several third-party components; their origins, modifications and licenses are listed in [NOTICE](NOTICE) and `app/src/main/assets/licenses/`. When distributing build artifacts you must comply with GPL-3.0 and each component's license obligations (including providing corresponding source and retaining notices). Open the licenses page in the app via "Menu → LICENSE" to view the app notice, third-party component list and full license texts.

The AMap 3D Map SDK is proprietary software, is not part of this repository's source, and is not covered by the project's GPL-3.0 license. `tools/fetch_amap_sdk.sh` only downloads the SDK for use at build time; `amap` variant APKs and the AMap binaries inside them are governed by the AMap developer license and are not open-source artifacts distributed by this project under GPL-3.0. For open-source builds use the `grid` variant without proprietary dependencies.

| Component | Location | License and notes |
|---|---|---|
| SDR++ DSP / RDS | `app/src/main/cpp/sdrpp/`, `app/src/main/cpp/rds/` | GPL-3.0; derived from SDR++ with modifications, see [NOTICE](NOTICE) |
| dump1090 | `app/src/main/cpp/adsb_demod.cpp`, `core/AdsbDecoder.kt` | BSD-3-Clause; ADS-B demodulation and decoding derived from it |
| libhackrf | `app/src/main/jniLibs/arm64-v8a/libhackrf.so` | GPL-2.0-or-later; AlexandreRouma/hackrf fork with `hackrf_open_by_fd()` added |
| libusb 1.0.27 | `app/src/main/jniLibs/arm64-v8a/libusb-1.0.so` | LGPL-2.1-or-later |
| libmirisdr-4 | `libmirisdr.so`, `tools/patches/libmirisdr-open-fd.patch` | GPL-2.0-or-later; `mirisdr_open_fd()` added |
| rtl-sdr 2.0.2 | `librtlsdr.so`, `tools/patches/librtlsdr-open-fd.patch` | GPL-2.0-or-later; `rtlsdr_open_fd()` added |
| libiio (protocol reference) | `app/src/main/cpp/sdr_source_plutosdr.cpp` | LGPL-2.1-or-later; IIO-over-USB (iiod) command formats reference libiio 0.25/0.26 `usb.c`, `iiod-client.c` and `iiod/parser.y`; no code linked or copied |
| Leaflet 1.9.4 | `app/src/main/assets/web/` | BSD-2-Clause; built-in web map |
| OpenStreetMap tile data | Loaded on demand from `tile.openstreetmap.org` (OSM basemap in both variants) | Map data © OpenStreetMap contributors, ODbL 1.0; follows the OSM tile usage policy, not bundled in the APK |
| SSTV mode parameters and decoder architecture reference | `app/src/main/java/cn/pokebox/droidsdr/core/sstv/` | References J. L. Barber, SSTVEncoder2 (Apache-2.0) and robot36 (0BSD); no code copied |
| AMap 3D Map SDK | Fetched at build time by `tools/fetch_amap_sdk.sh`, not in this repository | Proprietary software, not covered by GPL-3.0; used under the AMap developer license |
| tar1090-db | `tools/build_aircraft_db.py`, `tools/build_airline_db.py` | Data source for the offline aircraft type and airline databases |

## Acknowledgements

**Special thanks to [SDR++](https://github.com/AlexandreRouma/SDRPlusPlus)**: this project was inspired by SDR++, and some DSP and RDS implementations are derived from it (GPL-3.0). Special thanks to SDR++ author Alexandre Rouma and all contributors.

- [dump1090](https://github.com/antirez/dump1090) (Salvatore Sanfilippo): foundation for ADS-B demodulation and decoding.
- [AlexandreRouma/hackrf](https://github.com/AlexandreRouma/hackrf), [libusb](https://github.com/libusb/libusb), [f4exb/libmirisdr-4](https://github.com/f4exb/libmirisdr-4), [osmocom/rtl-sdr](https://gitea.osmocom.org/sdr/rtl-sdr): USB device drivers.
- [libiio](https://github.com/analogdevicesinc/libiio), [plutosdr-fw](https://github.com/analogdevicesinc/plutosdr-fw): IIO-over-USB (iiod) protocol and firmware reference for PlutoSDR.
- [Olga Miller (SSTVEncoder2)](https://github.com/olgamiller/SSTVEncoder2), [Ahmet Inan (robot36)](https://github.com/xdsopl/robot36), [J. L. Barber](http://www.barberdsp.com/downloads/Dayton%20Paper.pdf): SSTV mode parameters and implementation references.
- [Leaflet](https://leafletjs.com): web map rendering.
- [OpenStreetMap](https://www.openstreetmap.org/copyright): free tile data for the ADS-B OSM basemap and the built-in web map (© OpenStreetMap contributors, ODbL).
- [wiedehopf/tar1090-db](https://github.com/wiedehopf/tar1090-db): offline aircraft type and airline database data.

## Donate

If this project is useful to you, feel free to scan the QR code to donate.

![PokeBox donation QR code](docs/img/appreciation-qr.png)
